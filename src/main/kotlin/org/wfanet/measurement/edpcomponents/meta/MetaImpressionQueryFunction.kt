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

import com.google.cloud.functions.HttpFunction
import com.google.cloud.functions.HttpRequest
import com.google.cloud.functions.HttpResponse
import java.time.Clock
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.time.TimeSource
import kotlin.time.toJavaDuration
import kotlinx.coroutines.runBlocking
import org.wfanet.measurement.api.v2alpha.DataProviderImpressionQueryRequest
import org.wfanet.measurement.api.v2alpha.DataProviderImpressionQueryResponse
import org.wfanet.measurement.api.v2alpha.DataProviderImpressionQueryResponse.SkipDetail.SkipReason
import org.wfanet.measurement.api.v2alpha.DataProviderImpressionQueryResponseKt.impressionCount
import org.wfanet.measurement.api.v2alpha.DataProviderImpressionQueryResponseKt.skipDetail
import org.wfanet.measurement.api.v2alpha.ImpressionQuery
import org.wfanet.measurement.api.v2alpha.dataProviderImpressionQueryResponse
import org.wfanet.measurement.edpcomponents.telemetry.EdpComponentMetrics
import org.wfanet.measurement.edpcomponents.telemetry.EdpComponentTelemetry

/**
 * Meta's implementation of the `DataProviderImpressionQuery` cloud function (Cloud Functions Gen
 * 2).
 *
 * A **dumb publisher-API adapter** (design doc §7): it parses a
 * [DataProviderImpressionQueryRequest] (binary proto), routes each entity key to a Meta Insights
 * target by its `entity_type` (via [MetaEntityLevels]), translates the CEL filter to a Meta
 * demographic breakdown, queries the Marketing API Insights endpoint for the raw impression count
 * over the interval, and returns a [DataProviderImpressionQueryResponse]. It performs no
 * comparison, no verdict, and no callback — that all lives in Results Fulfiller's
 * `EdpValidationPostProcessor`.
 *
 * Results Fulfiller authenticates to this function with a GCP OIDC ID token (handled by the
 * platform / the `ValidationCloudFunctionClient`); Meta credentials live only in this function's
 * environment (Secret Manager) and never reach Results Fulfiller.
 *
 * Each query also records the access it observed to the ad accounts involved (see
 * [MetaImpressionQueryMetrics.recordAccountAccess]), so onboarding gaps show per account without a
 * separate check. An account is known from an account-level entity, once the client has resolved
 * the entity's account, or, for an entity Meta hides from the token, from the `ad_account_id` in
 * the entity's `EventGroup`, looked up with `GetEventGroup` (see [MetaAdAccountResolver]). Refusals
 * are never cached: a denied account is queried again on its next report, so newly granted access
 * is observed.
 */
class MetaImpressionQueryFunction(
  private val insightsClient: MetaInsightsClient,
  private val metrics: MetaImpressionQueryMetrics,
  private val flushTelemetry: () -> Unit,
  private val clock: Clock,
  private val adAccountResolver: MetaAdAccountResolver?,
  private val mediaEventTemplates: Set<String> = emptySet(),
) : HttpFunction {

  /**
   * Builds the function from its environment, as the Functions Framework does. See
   * [MetaEnvironment.marketingApiClient] for the Meta credentials and
   * [MetaEnvironment.cmmsAdAccountResolver] for the optional CMMS connection, and
   * [MetaEnvironment.mediaEventTemplates] for the filter that admits every media type. Metrics are
   * labeled with the `DataProvider` named by the required `DATA_PROVIDER_NAME` (see
   * [EdpComponentMetrics.dataProviderNameFromEnvironment]).
   */
  constructor() :
    this(
      insightsClient = MetaEnvironment.marketingApiClient(),
      metrics =
        MetaImpressionQueryMetrics(
          EdpComponentTelemetry.meter,
          EdpComponentMetrics.dataProviderNameFromEnvironment(),
        ),
      flushTelemetry = { EdpComponentTelemetry.flush() },
      clock = Clock.systemUTC(),
      adAccountResolver = MetaEnvironment.cmmsAdAccountResolver(),
      mediaEventTemplates = MetaEnvironment.mediaEventTemplates(),
    )

  override fun service(request: HttpRequest, response: HttpResponse) {
    // Catch everything here so a failure (proto parse, an unroutable entity, etc.) is logged on the
    // Meta side and surfaced as an HTTP 500, rather than propagating with no local trace. Mirrors
    // the cloud functions in cross-media-measurement.
    val started = TimeSource.Monotonic.markNow()
    var outcome = MetaImpressionQueryMetrics.Outcome.ERROR
    var entityType = UNKNOWN_ENTITY_TYPE
    try {
      val queryRequest =
        request.inputStream.use { DataProviderImpressionQueryRequest.parseFrom(it) }
      entityType = entityTypeLabel(queryRequest)
      val queryResponse = handle(queryRequest)
      outcome = outcomeOf(queryResponse)
      response.setContentType(PROTOBUF_CONTENT_TYPE)
      response.outputStream.use { queryResponse.writeTo(it) }
    } catch (e: MetaRateLimitException) {
      // A skip would tell the caller we looked and found nothing. We could not look. Answering
      // with a status instead means the caller records `http_429` rather than folding a transient
      // throttle in with malformed requests.
      logger.log(Level.WARNING, "Meta throttled the impression query", e)
      outcome = MetaImpressionQueryMetrics.Outcome.RATE_LIMITED
      response.setStatusCode(HTTP_TOO_MANY_REQUESTS)
    } catch (e: MetaAuthException) {
      // Distinct from a throttle: no amount of waiting fixes a revoked credential, and as a skip
      // it would disable validation indefinitely without failing anything.
      logger.log(Level.SEVERE, "Meta rejected the configured credentials", e)
      outcome = MetaImpressionQueryMetrics.Outcome.AUTH_FAILED
      response.setStatusCode(HTTP_BAD_GATEWAY)
    } catch (e: MetaPermissionDeniedException) {
      // Distinct from a rejected token: the credentials work but lack this ad account, which is
      // routine while accounts are onboarded and must not look like a credential outage.
      logger.log(Level.WARNING, "Meta denied access to the requested ad account", e)
      outcome = MetaImpressionQueryMetrics.Outcome.PERMISSION_DENIED
      response.setStatusCode(HTTP_FORBIDDEN)
    } catch (e: Exception) {
      logger.log(Level.SEVERE, "Impression query failed", e)
      outcome = MetaImpressionQueryMetrics.Outcome.ERROR
      response.setStatusCode(HTTP_INTERNAL_SERVER_ERROR)
    } finally {
      metrics.recordQuery(outcome, entityType, started.elapsedNow().toJavaDuration())
      flushTelemetry()
    }
  }

  /** Request → response, free of servlet types so it can be unit-tested directly. */
  fun handle(request: DataProviderImpressionQueryRequest): DataProviderImpressionQueryResponse {
    val demographics =
      translateFilter(request.query.filter.expression)
        ?: return skip(
          request.requestId,
          SkipReason.FILTER_NOT_SUPPORTED,
          "CEL filter cannot be expressed via Meta age/gender breakdowns: " +
            request.query.filter.expression,
        )

    // Route each entity to its Meta Insights target by entity_type. An unsupported type skips the
    // whole request: a partial sum over only the supported entities would be a wrong number, not a
    // valid smaller one.
    val targets = ArrayList<MetaInsightsTarget>(request.query.entitiesCount)
    for (entity in request.query.entitiesList) {
      val entityKey = entity.entityKey
      val entityLevel =
        MetaEntityLevels[entityKey.entityType]
          ?: return skip(
            request.requestId,
            SkipReason.FILTER_NOT_SUPPORTED,
            "unsupported entity_type: ${entityKey.entityType}",
          )
      targets +=
        MetaInsightsTarget(
          nodeId = "${entityLevel.nodeIdPrefix}${entityKey.entityId}",
          level = entityLevel.level,
        )
    }
    // Targets are queried one at a time, as the client does anyway, so that a failure for one ad
    // account still records the accounts whose targets succeeded.
    val succeeded = ArrayList<MetaInsightsTarget>(targets.size)
    return try {
      var count = 0L
      for (target in targets) {
        count +=
          insightsClient.queryImpressions(listOf(target), request.query.timeInterval, demographics)
        succeeded += target
      }
      dataProviderImpressionQueryResponse {
        requestId = request.requestId
        result = impressionCount { value = count }
      }
    } catch (e: MetaIntervalNotSupportedException) {
      skip(
        request.requestId,
        SkipReason.FILTER_NOT_SUPPORTED,
        e.message ?: "interval not supported",
      )
    } catch (e: MetaEntityNotFoundException) {
      // Meta reports an account that has not been shared with us the same way as a missing one,
      // so this is often an advertiser not yet onboarded.
      logger.log(Level.WARNING, "Meta entity not found for request ${request.requestId}", e)
      recordRefusal(
        request.dataProvider,
        request.query.entitiesList.getOrNull(succeeded.size),
        targets.getOrNull(succeeded.size),
        MetaImpressionQueryMetrics.AccountAccess.INACCESSIBLE,
        e.nodeId,
      )
      skip(request.requestId, SkipReason.ENTITY_NOT_FOUND, e.message ?: "entity not found")
    } catch (e: MetaRateLimitException) {
      // Rethrown rather than skipped so service() can answer with a status; see there.
      throw e
    } catch (e: MetaAuthException) {
      throw e
    } catch (e: MetaPermissionDeniedException) {
      recordRefusal(
        request.dataProvider,
        request.query.entitiesList.getOrNull(succeeded.size),
        targets.getOrNull(succeeded.size),
        MetaImpressionQueryMetrics.AccountAccess.PERMISSION_DENIED,
        e.nodeId,
      )
      throw e
    } catch (e: MetaApiException) {
      logger.log(Level.WARNING, "Marketing API error for request ${request.requestId}", e)
      skip(request.requestId, SkipReason.API_ERROR, e.message ?: "Marketing API error")
    } finally {
      recordAccessible(succeeded, failed = targets.getOrNull(succeeded.size))
    }
  }

  /**
   * Translates the CEL [expression] to a Meta demographic breakdown, or returns null if it cannot
   * be expressed (→ `FILTER_NOT_SUPPORTED`). An empty expression — or the trivially-true `true`
   * tautology — means "no filter" (all impressions). So does a filter that admits every one of the
   * [mediaEventTemplates] and nothing else, such as the AMI impression qualification filter, since
   * every impression sets one of them (see [MediaTemplateFilter]).
   *
   * Demographic terms are not translated: the age and gender on the `DataProvider`'s labeled
   * impressions come from the VID model, while Meta Insights breaks impressions down by Meta's own
   * age and gender, so the two counts would differ even when nothing is wrong. They skip with
   * `FILTER_NOT_SUPPORTED`, which the post-processor treats as a skip rather than a failure.
   */
  private fun translateFilter(expression: String): MetaDemographicFilter? =
    when {
      expression.isEmpty() || expression.trim() == "true" -> MetaDemographicFilter.UNFILTERED
      MediaTemplateFilter.admitsEveryMediaTemplate(expression, mediaEventTemplates) ->
        MetaDemographicFilter.UNFILTERED
      else -> null
    }

  /**
   * Records as accessible the known ad accounts of the [succeeded] targets, except the account of
   * [failed], the target being queried when the request stopped, whose state its failure decides.
   */
  private fun recordAccessible(succeeded: List<MetaInsightsTarget>, failed: MetaInsightsTarget?) {
    val failedAccountId = failed?.let { insightsClient.knownAdAccountId(it) }
    val accountIds =
      succeeded.mapNotNull { insightsClient.knownAdAccountId(it) }.toSet() -
        setOfNotNull(failedAccountId)
    recordAccountAccess(accountIds, MetaImpressionQueryMetrics.AccountAccess.ACCESSIBLE)
  }

  /**
   * Records [access] for the ad account Meta refused: the account named by [refusedNodeId] if it is
   * an ad account, otherwise the known account of the [failed] target, otherwise the account in the
   * `EventGroup` of [failedEntity], which is how an entity Meta hides from the token is attributed.
   * Nothing is recorded when the account cannot be determined.
   */
  private fun recordRefusal(
    dataProvider: String,
    failedEntity: ImpressionQuery.Entity?,
    failed: MetaInsightsTarget?,
    access: MetaImpressionQueryMetrics.AccountAccess,
    refusedNodeId: String,
  ) {
    val accountId =
      if (refusedNodeId.startsWith(ACCOUNT_PREFIX)) refusedNodeId.removePrefix(ACCOUNT_PREFIX)
      else
        failed?.let { insightsClient.knownAdAccountId(it) }
          ?: failedEntity?.let { eventGroupAdAccountId(dataProvider, it) }
    recordAccountAccess(setOfNotNull(accountId), access)
  }

  /**
   * Returns the ad account recorded in [entity]'s `EventGroup`, or null if it names none, no
   * resolver is configured, the `EventGroup` does not belong to [dataProvider], or the lookup
   * fails. Each lookup is counted with [MetaImpressionQueryMetrics.recordAdAccountLookup].
   */
  private fun eventGroupAdAccountId(dataProvider: String, entity: ImpressionQuery.Entity): String? {
    if (adAccountResolver == null || entity.eventGroup.isEmpty()) {
      return null
    }
    // The Kingdom lets a DataProvider read only its own EventGroups.
    if (!entity.eventGroup.startsWith("$dataProvider/eventGroups/")) {
      logger.warning("EventGroup ${entity.eventGroup} does not belong to $dataProvider")
      metrics.recordAdAccountLookup(MetaImpressionQueryMetrics.LookupOutcome.UNRESOLVED)
      return null
    }
    val adAccountId =
      try {
        runBlocking { adAccountResolver.adAccountIdOf(entity.eventGroup, entity.entityKey) }
      } catch (e: Exception) {
        // Any failure, not only an RPC error, is contained: attribution is best effort and must
        // never fail the query.
        logger.log(Level.WARNING, "Could not resolve the ad account of ${entity.eventGroup}", e)
        metrics.recordAdAccountLookup(MetaImpressionQueryMetrics.LookupOutcome.FAILED)
        return null
      }
    metrics.recordAdAccountLookup(
      if (adAccountId == null) MetaImpressionQueryMetrics.LookupOutcome.UNRESOLVED
      else MetaImpressionQueryMetrics.LookupOutcome.RESOLVED
    )
    return adAccountId
  }

  private fun recordAccountAccess(
    accountIds: Set<String>,
    access: MetaImpressionQueryMetrics.AccountAccess,
  ) {
    val observedAt = clock.instant()
    for (accountId in accountIds) {
      metrics.recordAccountAccess(accountId, access, observedAt)
    }
  }

  /** The [MetaImpressionQueryMetrics.ENTITY_TYPE] label for [request]'s entities. */
  private fun entityTypeLabel(request: DataProviderImpressionQueryRequest): String {
    val levels =
      request.query.entitiesList
        .map { MetaEntityLevels[it.entityKey.entityType]?.level ?: UNSUPPORTED_ENTITY_TYPE }
        .distinct()
    return when {
      levels.isEmpty() -> UNKNOWN_ENTITY_TYPE
      UNSUPPORTED_ENTITY_TYPE in levels -> UNSUPPORTED_ENTITY_TYPE
      levels.size > 1 -> MIXED_ENTITY_TYPE
      else -> levels.single()
    }
  }

  private fun outcomeOf(response: DataProviderImpressionQueryResponse) =
    if (!response.hasSkipped()) MetaImpressionQueryMetrics.Outcome.SUCCESS
    else
      when (response.skipped.reason) {
        SkipReason.FILTER_NOT_SUPPORTED -> MetaImpressionQueryMetrics.Outcome.FILTER_NOT_SUPPORTED
        SkipReason.ENTITY_NOT_FOUND -> MetaImpressionQueryMetrics.Outcome.ENTITY_NOT_FOUND
        SkipReason.API_ERROR -> MetaImpressionQueryMetrics.Outcome.API_ERROR
        SkipReason.SKIP_REASON_UNSPECIFIED,
        SkipReason.UNRECOGNIZED -> MetaImpressionQueryMetrics.Outcome.ERROR
      }

  private fun skip(requestId: String, reason: SkipReason, detail: String) =
    dataProviderImpressionQueryResponse {
      this.requestId = requestId
      skipped = skipDetail {
        this.reason = reason
        this.detail = detail
      }
    }

  companion object {
    private val logger = Logger.getLogger(MetaImpressionQueryFunction::class.java.name)
    private const val PROTOBUF_CONTENT_TYPE = "application/x-protobuf"
    private const val UNKNOWN_ENTITY_TYPE = "unknown"
    private const val ACCOUNT_PREFIX = "act_"
    private const val UNSUPPORTED_ENTITY_TYPE = "unsupported"
    private const val MIXED_ENTITY_TYPE = "mixed"

    private const val HTTP_INTERNAL_SERVER_ERROR = 500
    private const val HTTP_BAD_GATEWAY = 502
    private const val HTTP_FORBIDDEN = 403
    private const val HTTP_TOO_MANY_REQUESTS = 429
  }
}
