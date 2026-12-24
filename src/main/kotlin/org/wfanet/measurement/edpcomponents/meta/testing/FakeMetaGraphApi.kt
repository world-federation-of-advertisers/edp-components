/*
 * Copyright 2026 The Cross-Media Measurement Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.wfanet.measurement.edpcomponents.meta.testing

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Fake Meta Graph API on a local port, for testing the Meta impression-query function and its
 * Marketing API client without contacting Meta.
 *
 * Point the function at it with `META_GRAPH_API_BASE` set to [baseUri]. It answers:
 * * `/<version>/<node>/insights`: [insightsResponses] in order, then [defaultInsightsResponse]
 * * `?fields=account_id`: [accountIdBody]
 * * `?fields=timezone_name`: [timezoneBody]
 *
 * If [responseToEveryRequest] is set, every request gets it instead.
 *
 * Callers that only need the impression-query contract should use [servingImpressions] or
 * [failingWith], the [Response] constants, [baseUri], [requests] and [close]. These are the stable
 * surface of the published testing artifact. The other properties exist for this repository's own
 * Marketing API client tests and may change without notice.
 *
 * Thread-safe; the server is started on construction and stopped by [close].
 */
class FakeMetaGraphApi : AutoCloseable {
  /** An HTTP [status] and JSON [body] served for a Graph API request. */
  data class Response(val status: Int, val body: String) {
    companion object {
      /**
       * A single Insights page with [count] impressions in one demographic bucket, age 25-34 and
       * gender female.
       *
       * It answers whole-day Insights queries only. The function splits an interval that is not
       * made of whole days in the ad account's timezone into segments, asks for hourly breakdowns
       * for partial days, and fails on this page because it has no hourly values. Each whole-day
       * segment gets this page, so an interval of several segments counts [count] once per segment.
       */
      fun impressions(count: Long): Response =
        Response(200, """{"data":[{"impressions":"$count","age":"25-34","gender":"female"}]}""")

      /** Meta's error for an entity the token cannot see, as for a missing one. */
      val ENTITY_NOT_FOUND =
        Response(
          400,
          """{"error":{"message":"Unsupported get request","type":"GraphMethodException",""" +
            """"code":100,"error_subcode":33}}""",
        )

      /** Meta's error for a rejected access token. */
      val INVALID_ACCESS_TOKEN =
        Response(
          400,
          """{"error":{"message":"Error validating access token","type":"OAuthException",""" +
            """"code":190,"error_subcode":463}}""",
        )

      /** Meta's error for a token without permission to read the ad account. */
      val PERMISSION_DENIED =
        Response(
          400,
          """{"error":{"message":"(#200) Requires ads_read permission","type":"OAuthException",""" +
            """"code":200}}""",
        )

      internal val NO_CANNED_INSIGHTS_RESPONSE =
        Response(500, """{"error":{"message":"no canned insights response","code":0}}""")
      internal val UNEXPECTED_REQUEST =
        Response(500, """{"error":{"message":"unexpected request","code":1}}""")
    }
  }

  private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
  private val receivedRequests = CopyOnWriteArrayList<URI>()
  private val lock = Any()
  private var insightsIndex = 0

  /**
   * Insights responses served to successive Insights requests. Setting it restarts the sequence.
   */
  var insightsResponses: List<Response> = emptyList()
    get() = synchronized(lock) { field.toList() }
    set(value) {
      synchronized(lock) {
        field = value.toList()
        insightsIndex = 0
      }
    }

  /** Response to Insights requests after [insightsResponses] runs out, or null for a 500 error. */
  @Volatile var defaultInsightsResponse: Response? = null

  /** Body served, with status 200, for an ad account lookup. */
  @Volatile
  var accountIdBody: String = """{"account_id":"$AD_ACCOUNT_ID","id":"$CAMPAIGN_NODE_ID"}"""

  /** Body served, with status 200, for an ad account timezone lookup. Defaults to UTC. */
  @Volatile var timezoneBody: String = """{"timezone_name":"Etc/UTC","id":"act_$AD_ACCOUNT_ID"}"""

  /** If set, the response to every request, whatever its path. */
  @Volatile var responseToEveryRequest: Response? = null

  /** Value served as `x-business-use-case-usage`, or null to omit the header. */
  @Volatile var businessUseCaseUsageHeader: String? = null

  /** Value served as `x-fb-ads-insights-throttle`, or null to omit the header. */
  @Volatile var adsInsightsThrottleHeader: String? = null

  /** URIs of the requests received, in order. */
  val requests: List<URI>
    get() = receivedRequests.toList()

  /** URIs of the Insights requests received, in order. */
  val insightsRequests: List<URI>
    get() = requests.filter { it.path.endsWith("/insights") }

  /** Base URI to use as the Graph API base, without a trailing slash. */
  val baseUri: String
    get() = "http://127.0.0.1:${server.address.port}"

  init {
    server.createContext("/") { exchange -> exchange.use { handle(it) } }
    server.start()
  }

  /** Forgets the requests received so far. */
  fun clearRequests() {
    receivedRequests.clear()
  }

  override fun close() {
    server.stop(0)
  }

  private fun handle(exchange: HttpExchange) {
    val uri = exchange.requestURI
    receivedRequests += uri
    val query = uri.rawQuery.orEmpty()
    val response =
      responseToEveryRequest
        ?: when {
          uri.path.endsWith("/insights") -> nextInsightsResponse()
          "fields=account_id" in query -> Response(200, accountIdBody)
          "fields=timezone_name" in query -> Response(200, timezoneBody)
          else -> Response.UNEXPECTED_REQUEST
        }
    businessUseCaseUsageHeader?.let {
      exchange.responseHeaders.add("x-business-use-case-usage", it)
    }
    adsInsightsThrottleHeader?.let {
      exchange.responseHeaders.add("x-fb-ads-insights-throttle", it)
    }
    val bytes = response.body.toByteArray(StandardCharsets.UTF_8)
    exchange.sendResponseHeaders(response.status, bytes.size.toLong())
    exchange.responseBody.write(bytes)
  }

  private fun nextInsightsResponse(): Response =
    synchronized(lock) {
      insightsResponses.getOrNull(insightsIndex++)
        ?: defaultInsightsResponse
        ?: Response.NO_CANNED_INSIGHTS_RESPONSE
    }

  companion object {
    /** The ad account ID served for an account lookup by default. */
    const val AD_ACCOUNT_ID = "999"

    /** The node ID echoed by the default account lookup. */
    private const val CAMPAIGN_NODE_ID = "111"

    /**
     * A fake answering every Insights request with [count] impressions, in a UTC ad account.
     *
     * Use whole UTC days for the query interval; see [Response.impressions].
     */
    fun servingImpressions(count: Long): FakeMetaGraphApi =
      FakeMetaGraphApi().apply { defaultInsightsResponse = Response.impressions(count) }

    /**
     * A fake answering every Insights request with [response]. The ad account and timezone lookups
     * still succeed, so the function reaches Insights before it sees the error.
     */
    fun failingWith(response: Response): FakeMetaGraphApi =
      FakeMetaGraphApi().apply { defaultInsightsResponse = response }
  }
}
