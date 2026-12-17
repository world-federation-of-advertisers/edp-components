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

package org.wfanet.measurement.edpcomponents.meta

import com.google.cloud.functions.HttpResponse
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.google.protobuf.timestamp
import com.google.type.Interval
import com.google.type.interval
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader
import java.io.BufferedWriter
import java.io.OutputStream
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import org.wfanet.measurement.api.v2alpha.DataProviderImpressionQueryResponse
import org.wfanet.measurement.api.v2alpha.DataProviderImpressionQueryResponse.SkipDetail.SkipReason
import org.wfanet.measurement.api.v2alpha.EventGroup
import org.wfanet.measurement.api.v2alpha.EventGroupKt.entityKey
import org.wfanet.measurement.api.v2alpha.ImpressionQueryKt.entity
import org.wfanet.measurement.api.v2alpha.ImpressionQueryKt.eventFilter
import org.wfanet.measurement.api.v2alpha.copy
import org.wfanet.measurement.api.v2alpha.dataProviderImpressionQueryRequest
import org.wfanet.measurement.api.v2alpha.impressionQuery
import org.wfanet.measurement.edpcomponents.telemetry.EdpComponentMetrics

@RunWith(JUnit4::class)
class MetaImpressionQueryFunctionTest {
  private val metricReader = InMemoryMetricReader.create()
  private val metrics =
    MetaImpressionQueryMetrics(
      SdkMeterProvider.builder().registerMetricReader(metricReader).build().get("test"),
      DATA_PROVIDER_NAME,
    )
  private var flushes = 0

  /** Resolver the function under test uses for `EventGroup` accounts; null means none. */
  private var adAccountResolver: MetaAdAccountResolver? = null

  private fun newFunction(
    insightsClient: MetaInsightsClient,
    mediaEventTemplates: Set<String> = emptySet(),
  ) =
    MetaImpressionQueryFunction(
      insightsClient,
      metrics,
      { flushes++ },
      CLOCK,
      adAccountResolver,
      mediaEventTemplates,
    )

  /** Query counts recorded, by (outcome, entity type). */
  private fun recordedQueries(): Map<Pair<String?, String?>, Long> =
    metricReader
      .collectAllMetrics()
      .filter { it.name == "edp_component.requests" }
      .flatMap { it.longSumData.points }
      .associate { point ->
        Pair(
          point.attributes.get(EdpComponentMetrics.OUTCOME),
          point.attributes.get(MetaImpressionQueryMetrics.ENTITY_TYPE),
        ) to point.value
      }

  /** Ad account lookups recorded, by outcome. */
  private fun recordedLookups(): Map<String?, Long> =
    metricReader
      .collectAllMetrics()
      .filter { it.name == "edp_component.account_lookups" }
      .flatMap { it.longSumData.points }
      .associate { point -> point.attributes.get(EdpComponentMetrics.OUTCOME) to point.value }

  /** Last-observed times recorded, in epoch seconds, by (account ID, result). */
  private fun recordedAccountAccess(): Map<Pair<String?, String?>, Long> =
    metricReader
      .collectAllMetrics()
      .filter { it.name == "edp_component.account_access.last_observed" }
      .flatMap { it.longGaugeData.points }
      .associate { point ->
        Pair(
          point.attributes.get(EdpComponentMetrics.ACCOUNT_ID),
          point.attributes.get(EdpComponentMetrics.RESULT),
        ) to point.value
      }

  private fun serve(insightsClient: MetaInsightsClient, body: ByteArray): FakeHttpResponse {
    val httpResponse = FakeHttpResponse()
    newFunction(insightsClient).service(FakeHttpRequest(body), httpResponse)
    return httpResponse
  }

  /**
   * [MetaInsightsClient] that returns [result] per query or throws [throwable], and records the
   * targets it saw.
   */
  private class FakeMetaInsightsClient(
    private val result: Long = 0L,
    private val throwable: Throwable? = null,
  ) : MetaInsightsClient {
    private val queriedTargets = mutableListOf<MetaInsightsTarget>()

    /** Ad account the client has resolved, by node ID. */
    val knownAdAccounts = mutableMapOf<String, String>()

    /** Node whose query throws [throwable]; null means every query does. */
    var throwingNodeId: String? = null

    /** Demographic filter of the last query, or null if none. */
    var lastDemographics: MetaDemographicFilter? = null
      private set

    /** Targets queried so far, across queries, or null if none. */
    val lastTargets: List<MetaInsightsTarget>?
      get() = queriedTargets.toList().ifEmpty { null }

    override fun queryImpressions(
      targets: List<MetaInsightsTarget>,
      timeInterval: Interval,
      demographics: MetaDemographicFilter,
    ): Long {
      queriedTargets += targets
      lastDemographics = demographics
      if (
        throwable != null && (throwingNodeId == null || targets.any { it.nodeId == throwingNodeId })
      ) {
        throw throwable
      }
      return result
    }

    override fun knownAdAccountId(target: MetaInsightsTarget): String? =
      if (target.level == "account") target.nodeId.removePrefix("act_")
      else knownAdAccounts[target.nodeId]
  }

  private data class RoutingCase(
    val entityType: String,
    val expectedNodeId: String,
    val expectedLevel: String,
  )

  @Test
  fun `service parses the request, sets the protobuf content type, and writes the response bytes`() {
    val fake = FakeMetaInsightsClient(result = 999L)
    val httpResponse = FakeHttpResponse()

    newFunction(fake)
      .service(FakeHttpRequest(request(entityIds = listOf("111")).toByteArray()), httpResponse)

    assertThat(httpResponse.contentTypeValue).isEqualTo("application/x-protobuf")
    val parsed = DataProviderImpressionQueryResponse.parseFrom(httpResponse.body)
    assertThat(parsed.requestId).isEqualTo(REQUEST_ID)
    assertThat(parsed.result.value).isEqualTo(999L)
  }

  @Test
  fun `service returns 500 on a malformed request body`() {
    val httpResponse = FakeHttpResponse()

    // First byte 0x6E ('n') decodes to an invalid protobuf wire type, so parseFrom throws.
    newFunction(FakeMetaInsightsClient())
      .service(FakeHttpRequest("not a valid proto".toByteArray()), httpResponse)

    assertThat(httpResponse.statusCode).isEqualTo(500)
  }

  @Test
  fun `service returns 429 when Meta throttles`() {
    // A skip would tell the caller we looked and found nothing; we could not look. A status makes
    // EdpValidationPostProcessor record http_429 rather than treating a transient throttle as an
    // ordinary skipped row.
    val httpResponse = FakeHttpResponse()

    newFunction(FakeMetaInsightsClient(throwable = MetaRateLimitException("throttled")))
      .service(FakeHttpRequest(request(entityIds = listOf("111")).toByteArray()), httpResponse)

    assertThat(httpResponse.statusCode).isEqualTo(429)
  }

  @Test
  fun `service returns 502 when Meta rejects the credentials`() {
    // Distinct from a throttle: waiting does not fix a revoked token, and as a skip it would
    // disable validation indefinitely without failing anything.
    val httpResponse = FakeHttpResponse()

    newFunction(FakeMetaInsightsClient(throwable = MetaAuthException("expired")))
      .service(FakeHttpRequest(request(entityIds = listOf("111")).toByteArray()), httpResponse)

    assertThat(httpResponse.statusCode).isEqualTo(502)
  }

  @Test
  fun `service returns 403 when Meta denies access to the ad account`() {
    // Distinct from a rejected token: one account missing its grant is routine during onboarding
    // and must not read as a credential outage.
    val httpResponse = FakeHttpResponse()

    newFunction(
        FakeMetaInsightsClient(throwable = MetaPermissionDeniedException("no access", "act_999"))
      )
      .service(FakeHttpRequest(request(entityIds = listOf("111")).toByteArray()), httpResponse)

    assertThat(httpResponse.statusCode).isEqualTo(403)
  }

  @Test
  fun `returns the impression count and routes campaign entities to campaign-level targets`() {
    val fake = FakeMetaInsightsClient(result = 12_345L)

    val response = newFunction(fake).handle(request(entityIds = listOf("111", "222")))

    assertThat(response.requestId).isEqualTo(REQUEST_ID)
    assertThat(response.hasResult()).isTrue()
    // Summed across the two targets, each answered with 12,345.
    assertThat(response.result.value).isEqualTo(24_690L)
    assertThat(fake.lastTargets)
      .containsExactly(
        MetaInsightsTarget(nodeId = "111", level = "campaign"),
        MetaInsightsTarget(nodeId = "222", level = "campaign"),
      )
      .inOrder()
  }

  @Test
  fun `routes supported entity types to their Meta Insights level`() {
    // Accounts prefix "act_".
    val cases =
      listOf(
        RoutingCase("campaign", expectedNodeId = "111", expectedLevel = "campaign"),
        RoutingCase("ad", expectedNodeId = "111", expectedLevel = "ad"),
        RoutingCase("creative", expectedNodeId = "111", expectedLevel = "ad"),
        RoutingCase("ad_set", expectedNodeId = "111", expectedLevel = "adset"),
        RoutingCase("adset", expectedNodeId = "111", expectedLevel = "adset"),
        RoutingCase("account", expectedNodeId = "act_111", expectedLevel = "account"),
        RoutingCase("ad_account", expectedNodeId = "act_111", expectedLevel = "account"),
      )
    for ((entityType, expectedNodeId, expectedLevel) in cases) {
      val fake = FakeMetaInsightsClient(result = 1L)

      newFunction(fake).handle(request(entityType = entityType, entityIds = listOf("111")))

      assertThat(fake.lastTargets)
        .containsExactly(MetaInsightsTarget(nodeId = expectedNodeId, level = expectedLevel))
    }
  }

  @Test
  fun `skips with FILTER_NOT_SUPPORTED for a non-empty filter`() {
    val response =
      newFunction(FakeMetaInsightsClient(result = 1L))
        .handle(request(filter = "person.age_group == 1", entityIds = listOf("111")))

    assertThat(response.hasSkipped()).isTrue()
    assertThat(response.skipped.reason).isEqualTo(SkipReason.FILTER_NOT_SUPPORTED)
  }

  @Test
  fun `answers a filter that admits every media event template as an unfiltered count`() {
    val filters =
      listOf(
        ALL_MEDIA_TEMPLATES_FILTER,
        "(($ALL_MEDIA_TEMPLATES_FILTER))",
        "video != null || display != null || other != null",
      )
    for (filter in filters) {
      val fake = FakeMetaInsightsClient(result = 12_345L)

      val response =
        newFunction(fake, MEDIA_EVENT_TEMPLATES)
          .handle(request(filter = filter, entityIds = listOf("111")))

      assertWithMessage(filter).that(response.hasResult()).isTrue()
      assertWithMessage(filter).that(response.result.value).isEqualTo(12_345L)
      assertWithMessage(filter)
        .that(fake.lastDemographics)
        .isEqualTo(MetaDemographicFilter.UNFILTERED)
    }
  }

  @Test
  fun `skips a filter that admits every media event template when none are configured`() {
    val fake = FakeMetaInsightsClient(result = 1L)

    val response =
      newFunction(fake)
        .handle(request(filter = ALL_MEDIA_TEMPLATES_FILTER, entityIds = listOf("111")))

    assertThat(response.skipped.reason).isEqualTo(SkipReason.FILTER_NOT_SUPPORTED)
    assertThat(fake.lastTargets).isNull()
  }

  @Test
  fun `skips with FILTER_NOT_SUPPORTED for a filter narrower than every media event template`() {
    val filters =
      listOf(
        // Only some media types.
        "(display != null) || (video != null)",
        "video != null",
        // Every media type, further restricted by demographics.
        "($ALL_MEDIA_TEMPLATES_FILTER) && (person.age_group == 1 && person.gender == 1)",
        // Viewability.
        "display != null && (display.viewable_fraction == 0.5 || display.viewable_fraction == 1.0)",
        // A term other than a template presence check.
        "(display != null) || (other != null) || (video.completed_fraction == 1.0)",
        // A template that is not configured.
        "(banner_ad != null) || (other != null) || (video != null)",
        // Unbalanced parentheses.
        "(($ALL_MEDIA_TEMPLATES_FILTER)",
        "($ALL_MEDIA_TEMPLATES_FILTER))",
      )
    for (filter in filters) {
      val fake = FakeMetaInsightsClient(result = 1L)

      val response =
        newFunction(fake, MEDIA_EVENT_TEMPLATES)
          .handle(request(filter = filter, entityIds = listOf("111")))

      assertWithMessage(filter).that(response.hasSkipped()).isTrue()
      assertWithMessage(filter)
        .that(response.skipped.reason)
        .isEqualTo(SkipReason.FILTER_NOT_SUPPORTED)
      assertWithMessage(filter).that(fake.lastTargets).isNull()
    }
  }

  @Test
  fun `skips with FILTER_NOT_SUPPORTED for an unsupported entity_type without calling the client`() {
    val fake = FakeMetaInsightsClient(result = 1L)

    val response =
      newFunction(fake).handle(request(entityType = "playlist", entityIds = listOf("111")))

    assertThat(response.hasSkipped()).isTrue()
    assertThat(response.skipped.reason).isEqualTo(SkipReason.FILTER_NOT_SUPPORTED)
    assertThat(response.skipped.detail).contains("playlist")
    assertThat(fake.lastTargets).isNull()
  }

  @Test
  fun `skips with FILTER_NOT_SUPPORTED when the interval cannot be a Meta time_range`() {
    val response =
      newFunction(
          FakeMetaInsightsClient(throwable = MetaIntervalNotSupportedException("not day-aligned"))
        )
        .handle(request(entityIds = listOf("111")))

    assertThat(response.hasSkipped()).isTrue()
    assertThat(response.skipped.reason).isEqualTo(SkipReason.FILTER_NOT_SUPPORTED)
  }

  @Test
  fun `skips with ENTITY_NOT_FOUND when the client cannot find the entity`() {
    val response =
      newFunction(FakeMetaInsightsClient(throwable = MetaEntityNotFoundException("nope", "111")))
        .handle(request(entityIds = listOf("111")))

    assertThat(response.hasSkipped()).isTrue()
    assertThat(response.skipped.reason).isEqualTo(SkipReason.ENTITY_NOT_FOUND)
  }

  @Test
  fun `skips with API_ERROR on a Marketing API failure`() {
    val response =
      newFunction(FakeMetaInsightsClient(throwable = MetaApiException("boom")))
        .handle(request(entityIds = listOf("111")))

    assertThat(response.hasSkipped()).isTrue()
    assertThat(response.skipped.reason).isEqualTo(SkipReason.API_ERROR)
  }

  @Test
  fun `service records a successful query with its entity type`() {
    serve(FakeMetaInsightsClient(result = 1L), request(entityIds = listOf("111")).toByteArray())

    assertThat(recordedQueries()).containsExactly(Pair("success", "campaign"), 1L)
    assertThat(flushes).isEqualTo(1)
  }

  @Test
  fun `service records an entity Meta cannot find or the token cannot see`() {
    serve(
      FakeMetaInsightsClient(throwable = MetaEntityNotFoundException("nope", "111")),
      request(entityType = "ad_set", entityIds = listOf("111")).toByteArray(),
    )

    assertThat(recordedQueries()).containsExactly(Pair("entity_not_found", "adset"), 1L)
    // Meta hid the entity, so its account is unknown and no account access is recorded.
    assertThat(recordedAccountAccess()).isEmpty()
  }

  @Test
  fun `service records an ad account Meta reports as not found`() {
    serve(
      FakeMetaInsightsClient(throwable = MetaEntityNotFoundException("nope", "act_999")),
      request(entityIds = listOf("111")).toByteArray(),
    )

    assertThat(recordedAccountAccess()).containsExactly(Pair("999", "inaccessible"), NOW_SECONDS)
  }

  @Test
  fun `service records a query refused for lack of permission`() {
    val httpResponse =
      serve(
        FakeMetaInsightsClient(throwable = MetaPermissionDeniedException("no access", "act_999")),
        request(entityIds = listOf("111")).toByteArray(),
      )

    assertThat(httpResponse.statusCode).isEqualTo(403)
    assertThat(recordedQueries()).containsExactly(Pair("permission_denied", "campaign"), 1L)
    assertThat(recordedAccountAccess())
      .containsExactly(Pair("999", "permission_denied"), NOW_SECONDS)
    assertThat(flushes).isEqualTo(1)
  }

  @Test
  fun `service records the known account of a refused entity`() {
    serve(
      FakeMetaInsightsClient(throwable = MetaPermissionDeniedException("no access", "111")).apply {
        knownAdAccounts["111"] = "999"
      },
      request(entityIds = listOf("111")).toByteArray(),
    )

    assertThat(recordedAccountAccess())
      .containsExactly(Pair("999", "permission_denied"), NOW_SECONDS)
  }

  @Test
  fun `service records each known account as accessible on success`() {
    val twoAccounts =
      request(entityIds = listOf("111"))
        .toBuilder()
        .apply {
          queryBuilder.addEntities(
            entity {
              entityKey = entityKey {
                entityType = "ad_account"
                entityId = "888"
              }
            }
          )
        }
        .build()

    serve(
      FakeMetaInsightsClient(result = 1L).apply { knownAdAccounts["111"] = "999" },
      twoAccounts.toByteArray(),
    )

    assertThat(recordedAccountAccess())
      .containsExactly(
        Pair("999", "accessible"),
        NOW_SECONDS,
        Pair("888", "accessible"),
        NOW_SECONDS,
      )
  }

  @Test
  fun `service records the accounts that succeeded when another account is refused`() {
    val fake =
      FakeMetaInsightsClient(result = 1L, throwable = MetaPermissionDeniedException("no", "222"))
        .apply {
          knownAdAccounts["111"] = "999"
          knownAdAccounts["222"] = "888"
          throwingNodeId = "222"
        }

    val httpResponse = serve(fake, request(entityIds = listOf("111", "222")).toByteArray())

    // The request still fails as a whole, but the account whose campaign succeeded is recorded.
    assertThat(httpResponse.statusCode).isEqualTo(403)
    assertThat(recordedAccountAccess())
      .containsExactly(
        Pair("999", "accessible"),
        NOW_SECONDS,
        Pair("888", "permission_denied"),
        NOW_SECONDS,
      )
  }

  @Test
  fun `service records the accounts that succeeded before Meta throttled`() {
    val fake =
      FakeMetaInsightsClient(result = 1L, throwable = MetaRateLimitException("throttled")).apply {
        knownAdAccounts["111"] = "999"
        knownAdAccounts["222"] = "888"
        throwingNodeId = "222"
      }

    val httpResponse = serve(fake, request(entityIds = listOf("111", "222")).toByteArray())

    // A throttle says nothing about the throttled account, so only the succeeded one is recorded.
    assertThat(httpResponse.statusCode).isEqualTo(429)
    assertThat(recordedAccountAccess()).containsExactly(Pair("999", "accessible"), NOW_SECONDS)
  }

  @Test
  fun `service records the EventGroup account of an entity Meta hides`() {
    val lookups = mutableListOf<Pair<String, EventGroup.EntityKey>>()
    adAccountResolver = MetaAdAccountResolver { eventGroup, entityKey ->
      lookups += eventGroup to entityKey
      "999"
    }

    serve(
      FakeMetaInsightsClient(throwable = MetaEntityNotFoundException("nope", "111")),
      requestWithEventGroups(mapOf("111" to EVENT_GROUP_NAME)).toByteArray(),
    )

    assertThat(recordedQueries()).containsExactly(Pair("entity_not_found", "campaign"), 1L)
    assertThat(recordedAccountAccess()).containsExactly(Pair("999", "inaccessible"), NOW_SECONDS)
    assertThat(recordedLookups()).containsExactly("resolved", 1L)
    assertThat(lookups)
      .containsExactly(
        EVENT_GROUP_NAME to
          entityKey {
            entityType = "campaign"
            entityId = "111"
          }
      )
  }

  @Test
  fun `service prefers the account the client resolved over a lookup`() {
    var lookedUp = false
    adAccountResolver = MetaAdAccountResolver { _, _ ->
      lookedUp = true
      "777"
    }

    serve(
      FakeMetaInsightsClient(throwable = MetaPermissionDeniedException("no access", "111")).apply {
        knownAdAccounts["111"] = "999"
      },
      requestWithEventGroups(mapOf("111" to EVENT_GROUP_NAME)).toByteArray(),
    )

    assertThat(recordedAccountAccess())
      .containsExactly(Pair("999", "permission_denied"), NOW_SECONDS)
    assertThat(lookedUp).isFalse()
  }

  @Test
  fun `service still skips when the EventGroup lookup fails`() {
    adAccountResolver = MetaAdAccountResolver { _, _ -> throw IllegalStateException("unreachable") }

    val response =
      newFunction(FakeMetaInsightsClient(throwable = MetaEntityNotFoundException("nope", "111")))
        .handle(requestWithEventGroups(mapOf("111" to EVENT_GROUP_NAME)))

    assertThat(response.skipped.reason).isEqualTo(SkipReason.ENTITY_NOT_FOUND)
    assertThat(recordedAccountAccess()).isEmpty()
    assertThat(recordedLookups()).containsExactly("failed", 1L)
  }

  @Test
  fun `service records the EventGroup account of the hidden entity among several`() {
    val lookups = mutableListOf<Pair<String, EventGroup.EntityKey>>()
    adAccountResolver = MetaAdAccountResolver { eventGroup, entityKey ->
      lookups += eventGroup to entityKey
      "888"
    }
    val fake =
      FakeMetaInsightsClient(
          result = 1L,
          throwable = MetaPermissionDeniedException("no access", "222"),
        )
        .apply {
          knownAdAccounts["111"] = "999"
          throwingNodeId = "222"
        }

    serve(
      fake,
      requestWithEventGroups(mapOf("111" to EVENT_GROUP_NAME, "222" to OTHER_EVENT_GROUP_NAME))
        .toByteArray(),
    )

    assertThat(lookups)
      .containsExactly(
        OTHER_EVENT_GROUP_NAME to
          entityKey {
            entityType = "campaign"
            entityId = "222"
          }
      )
    assertThat(recordedAccountAccess())
      .containsExactly(
        Pair("999", "accessible"),
        NOW_SECONDS,
        Pair("888", "permission_denied"),
        NOW_SECONDS,
      )
  }

  @Test
  fun `service records the EventGroup account of a hidden entity Meta denies`() {
    adAccountResolver = MetaAdAccountResolver { _, _ -> "999" }

    val httpResponse =
      serve(
        FakeMetaInsightsClient(throwable = MetaPermissionDeniedException("no access", "111")),
        requestWithEventGroups(mapOf("111" to EVENT_GROUP_NAME)).toByteArray(),
      )

    assertThat(httpResponse.statusCode).isEqualTo(403)
    assertThat(recordedAccountAccess())
      .containsExactly(Pair("999", "permission_denied"), NOW_SECONDS)
  }

  @Test
  fun `service records an unresolved lookup when the EventGroup names no account`() {
    adAccountResolver = MetaAdAccountResolver { _, _ -> null }

    serve(
      FakeMetaInsightsClient(throwable = MetaEntityNotFoundException("nope", "111")),
      requestWithEventGroups(mapOf("111" to EVENT_GROUP_NAME)).toByteArray(),
    )

    assertThat(recordedAccountAccess()).isEmpty()
    assertThat(recordedLookups()).containsExactly("unresolved", 1L)
  }

  @Test
  fun `service does not look up an EventGroup of another DataProvider`() {
    var lookedUp = false
    adAccountResolver = MetaAdAccountResolver { _, _ ->
      lookedUp = true
      "999"
    }

    serve(
      FakeMetaInsightsClient(throwable = MetaEntityNotFoundException("nope", "111")),
      requestWithEventGroups(mapOf("111" to "measurementConsumers/mc-1/eventGroups/eg-111"))
        .toByteArray(),
    )

    assertThat(lookedUp).isFalse()
    assertThat(recordedAccountAccess()).isEmpty()
    assertThat(recordedLookups()).containsExactly("unresolved", 1L)
  }

  @Test
  fun `service does not look up an EventGroup when Meta names the refused ad account`() {
    var lookedUp = false
    adAccountResolver = MetaAdAccountResolver { _, _ ->
      lookedUp = true
      "777"
    }

    serve(
      FakeMetaInsightsClient(throwable = MetaEntityNotFoundException("nope", "act_999")),
      requestWithEventGroups(mapOf("111" to EVENT_GROUP_NAME)).toByteArray(),
    )

    assertThat(lookedUp).isFalse()
    assertThat(recordedAccountAccess()).containsExactly(Pair("999", "inaccessible"), NOW_SECONDS)
    assertThat(recordedLookups()).isEmpty()
  }

  @Test
  fun `service does not look up an entity that names no EventGroup`() {
    var lookedUp = false
    adAccountResolver = MetaAdAccountResolver { _, _ ->
      lookedUp = true
      "999"
    }

    serve(
      FakeMetaInsightsClient(throwable = MetaEntityNotFoundException("nope", "111")),
      request(entityIds = listOf("111")).toByteArray(),
    )

    assertThat(lookedUp).isFalse()
    assertThat(recordedAccountAccess()).isEmpty()
    assertThat(recordedLookups()).isEmpty()
  }

  @Test
  fun `recordAccountAccess keeps the latest time when an older observation arrives later`() {
    metrics.recordAccountAccess(
      "999",
      MetaImpressionQueryMetrics.AccountAccess.ACCESSIBLE,
      Instant.ofEpochSecond(NOW_SECONDS),
    )
    // A slower concurrent request that observed the account earlier finishes afterwards.
    metrics.recordAccountAccess(
      "act_999",
      MetaImpressionQueryMetrics.AccountAccess.ACCESSIBLE,
      Instant.ofEpochSecond(NOW_SECONDS - 60),
    )

    assertThat(recordedAccountAccess()).containsExactly(Pair("999", "accessible"), NOW_SECONDS)
  }

  @Test
  fun `service records an unsupported entity type`() {
    serve(
      FakeMetaInsightsClient(result = 1L),
      request(entityType = "playlist", entityIds = listOf("111")).toByteArray(),
    )

    assertThat(recordedQueries()).containsExactly(Pair("filter_not_supported", "unsupported"), 1L)
  }

  @Test
  fun `service labels every metric with the DataProvider, component, and function`() {
    adAccountResolver = MetaAdAccountResolver { _, _ -> "999" }

    serve(
      FakeMetaInsightsClient(throwable = MetaEntityNotFoundException("nope", "111")),
      requestWithEventGroups(mapOf("111" to EVENT_GROUP_NAME)).toByteArray(),
    )

    val points =
      metricReader.collectAllMetrics().flatMap { metric ->
        metric.data.points.map { metric.name to it.attributes }
      }
    assertThat(points.map { it.first })
      .containsAtLeast(
        "edp_component.requests",
        "edp_component.request.duration",
        "edp_component.account_access.last_observed",
        "edp_component.account_lookups",
      )
    for ((name, attributes) in points) {
      assertWithMessage(name)
        .that(attributes.get(EdpComponentMetrics.DATA_PROVIDER_NAME))
        .isEqualTo(DATA_PROVIDER_NAME)
      assertWithMessage(name).that(attributes.get(EdpComponentMetrics.COMPONENT)).isEqualTo("meta")
      assertWithMessage(name)
        .that(attributes.get(EdpComponentMetrics.FUNCTION))
        .isEqualTo("impression_query")
    }
  }

  @Test
  fun `service records each query's duration by outcome`() {
    serve(FakeMetaInsightsClient(result = 1L), request(entityIds = listOf("111")).toByteArray())

    val durations =
      metricReader
        .collectAllMetrics()
        .filter { it.name == "edp_component.request.duration" }
        .flatMap { it.histogramData.points }
    assertThat(durations.map { it.attributes.get(EdpComponentMetrics.OUTCOME) to it.count })
      .containsExactly("success" to 1L)
    // The entity type labels only the request count.
    assertThat(durations.single().attributes.get(MetaImpressionQueryMetrics.ENTITY_TYPE)).isNull()
  }

  @Test
  fun `service records a normal skip as a success and a failed query as a failure`() {
    serve(
      FakeMetaInsightsClient(throwable = MetaEntityNotFoundException("nope", "111")),
      request(entityIds = listOf("111")).toByteArray(),
    )
    serve(
      FakeMetaInsightsClient(throwable = MetaRateLimitException("slow down")),
      request(entityIds = listOf("111")).toByteArray(),
    )
    serve(
      FakeMetaInsightsClient(throwable = MetaApiException("boom")),
      request(entityIds = listOf("111")).toByteArray(),
    )

    val statusByOutcome =
      metricReader
        .collectAllMetrics()
        .filter { it.name == "edp_component.requests" }
        .flatMap { it.longSumData.points }
        .associate {
          it.attributes.get(EdpComponentMetrics.OUTCOME) to
            it.attributes.get(EdpComponentMetrics.STATUS)
        }
    assertThat(statusByOutcome)
      .containsExactly(
        "entity_not_found",
        "success",
        "rate_limited",
        "failed",
        "api_error",
        "failed",
      )
  }

  @Test
  fun `service records a malformed request as an error of unknown entity type`() {
    serve(FakeMetaInsightsClient(), "not a valid proto".toByteArray())

    assertThat(recordedQueries()).containsExactly(Pair("error", "unknown"), 1L)
    assertThat(flushes).isEqualTo(1)
  }

  @Test
  fun `service records a throttled query`() {
    serve(
      FakeMetaInsightsClient(throwable = MetaRateLimitException("throttled")),
      request(entityIds = listOf("111")).toByteArray(),
    )

    assertThat(recordedQueries()).containsExactly(Pair("rate_limited", "campaign"), 1L)
    // A throttle says nothing about the account, so its last-observed access is unchanged.
    assertThat(recordedAccountAccess()).isEmpty()
    assertThat(flushes).isEqualTo(1)
  }

  @Test
  fun `service records a query whose credentials Meta rejected`() {
    serve(
      FakeMetaInsightsClient(throwable = MetaAuthException("expired")).apply {
        knownAdAccounts["111"] = "999"
      },
      request(entityIds = listOf("111")).toByteArray(),
    )

    assertThat(recordedQueries()).containsExactly(Pair("auth_failed", "campaign"), 1L)
    assertThat(recordedAccountAccess()).isEmpty()
    assertThat(flushes).isEqualTo(1)
  }

  @Test
  fun `service records a Marketing API failure`() {
    serve(
      FakeMetaInsightsClient(throwable = MetaApiException("boom")).apply {
        knownAdAccounts["111"] = "999"
      },
      request(entityIds = listOf("111")).toByteArray(),
    )

    assertThat(recordedQueries()).containsExactly(Pair("api_error", "campaign"), 1L)
    assertThat(recordedAccountAccess()).isEmpty()
  }

  @Test
  fun `service records entities at several levels as mixed`() {
    val mixed =
      request(entityIds = listOf("111")).copy {
        query =
          query.copy {
            entities += entity {
              entityKey = entityKey {
                entityType = "ad_set"
                entityId = "222"
              }
            }
          }
      }

    serve(FakeMetaInsightsClient(result = 1L), mixed.toByteArray())

    assertThat(recordedQueries()).containsExactly(Pair("success", "mixed"), 1L)
  }

  @Test
  fun `service records a request naming no entities as unknown`() {
    serve(FakeMetaInsightsClient(result = 1L), request(entityIds = emptyList()).toByteArray())

    assertThat(recordedQueries()).containsExactly(Pair("success", "unknown"), 1L)
  }

  @Test
  fun `service records an error when writing the response fails`() {
    val httpResponse = UnwritableHttpResponse()

    newFunction(FakeMetaInsightsClient(result = 1L))
      .service(FakeHttpRequest(request(entityIds = listOf("111")).toByteArray()), httpResponse)

    assertThat(httpResponse.statusCode).isEqualTo(500)
    assertThat(recordedQueries()).containsExactly(Pair("error", "campaign"), 1L)
    assertThat(flushes).isEqualTo(1)
  }

  /** [HttpResponse] whose body cannot be written; captures the status. */
  private class UnwritableHttpResponse : HttpResponse {
    var statusCode: Int? = null
      private set

    override fun setStatusCode(code: Int) {
      statusCode = code
    }

    override fun setStatusCode(code: Int, message: String) {
      statusCode = code
    }

    override fun setContentType(contentType: String) {}

    override fun getContentType(): Optional<String> = Optional.empty()

    override fun appendHeader(header: String, value: String) {}

    override fun getHeaders(): Map<String, List<String>> = emptyMap()

    override fun getOutputStream(): OutputStream = throw java.io.IOException("connection reset")

    override fun getWriter(): BufferedWriter = throw java.io.IOException("connection reset")
  }

  private fun request(
    filter: String = "",
    entityType: String = "campaign",
    entityIds: List<String>,
  ) = dataProviderImpressionQueryRequest {
    requestId = REQUEST_ID
    dataProvider = DATA_PROVIDER_NAME
    query = impressionQuery {
      for (id in entityIds) {
        entities += entity {
          entityKey = entityKey {
            this.entityType = entityType
            entityId = id
          }
        }
      }
      timeInterval = interval {
        startTime = timestamp { seconds = 1_700_000_000 }
        endTime = timestamp { seconds = 1_700_086_400 }
      }
      this.filter = eventFilter { expression = filter }
    }
  }

  /** A request for the campaigns in [eventGroupByEntityId], each naming its `EventGroup`. */
  private fun requestWithEventGroups(eventGroupByEntityId: Map<String, String>) =
    request(entityIds = eventGroupByEntityId.keys.toList()).copy {
      query =
        query.copy {
          val named =
            entities.map {
              it.copy { eventGroup = eventGroupByEntityId.getValue(entityKey.entityId) }
            }
          entities.clear()
          entities += named
        }
    }

  companion object {
    private val MEDIA_EVENT_TEMPLATES = setOf("display", "other", "video")
    private const val ALL_MEDIA_TEMPLATES_FILTER =
      "(display != null) || (other != null) || (video != null)"

    private const val DATA_PROVIDER_NAME = "dataProviders/edp-meta"
    private const val EVENT_GROUP_NAME = "$DATA_PROVIDER_NAME/eventGroups/eg-111"
    private const val OTHER_EVENT_GROUP_NAME = "$DATA_PROVIDER_NAME/eventGroups/eg-222"
    private const val REQUEST_ID = "f47ac10b-58cc-4372-a567-0e02b2c3d479"
    private const val NOW_SECONDS = 1_760_000_000L
    private val CLOCK: Clock = Clock.fixed(Instant.ofEpochSecond(NOW_SECONDS), ZoneOffset.UTC)
  }
}
