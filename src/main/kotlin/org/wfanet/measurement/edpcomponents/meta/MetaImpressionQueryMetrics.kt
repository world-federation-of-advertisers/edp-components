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

import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.metrics.Meter
import java.time.Duration
import java.time.Instant
import org.wfanet.measurement.edpcomponents.telemetry.EdpComponentMetrics

/**
 * Records [MetaImpressionQueryFunction]'s metrics through the shared [EdpComponentMetrics], as
 * component [COMPONENT] and function [FUNCTION]:
 * - each query as a request, with its [Outcome] and, on the request count, its [ENTITY_TYPE];
 * - the [AccountAccess] each query observed to an ad account;
 * - each lookup of the ad account in a refused entity's `EventGroup`, with its [LookupOutcome].
 *
 * @param dataProviderName resource name of Meta's `DataProvider`
 */
class MetaImpressionQueryMetrics(meter: Meter, dataProviderName: String) {
  private val metrics = EdpComponentMetrics(meter, dataProviderName, COMPONENT, FUNCTION)

  /** Records one query with [outcome] for entities of [entityType] that took [duration]. */
  fun recordQuery(outcome: Outcome, entityType: String, duration: Duration) {
    metrics.recordRequest(
      outcome.status,
      outcome.label,
      duration,
      Attributes.of(ENTITY_TYPE, entityType),
    )
  }

  /** Records that a query observed [access] to the ad account [adAccountId] at [observedAt]. */
  fun recordAccountAccess(adAccountId: String, access: AccountAccess, observedAt: Instant) {
    metrics.recordAccountAccess(adAccountId.removePrefix(ACCOUNT_PREFIX), access.label, observedAt)
  }

  /** Records one lookup of an ad account in an `EventGroup` that ended with [outcome]. */
  fun recordAdAccountLookup(outcome: LookupOutcome) {
    metrics.recordAccountLookup(outcome.label)
  }

  /**
   * How an impression query ended, with the label it is recorded under and its [status]. A skip
   * because the filter is not supported or the entity was not found is a normal answer; an HTTP
   * error status, or a skip because the Meta query itself failed, is a failure.
   */
  enum class Outcome(val label: String, val status: EdpComponentMetrics.Status) {
    /** Answered with an impression count. */
    SUCCESS("success", EdpComponentMetrics.Status.SUCCESS),
    /** Skipped with `FILTER_NOT_SUPPORTED`. */
    FILTER_NOT_SUPPORTED("filter_not_supported", EdpComponentMetrics.Status.SUCCESS),
    /** Skipped with `ENTITY_NOT_FOUND`: the entity is missing or the token cannot see it. */
    ENTITY_NOT_FOUND("entity_not_found", EdpComponentMetrics.Status.SUCCESS),
    /**
     * Skipped with `API_ERROR`: the Meta query failed, for example in transport or while parsing
     * the response, so it is a failure although the function answers with a skip.
     */
    API_ERROR("api_error", EdpComponentMetrics.Status.FAILED),
    /** HTTP 403: the token is valid but has not been granted the ad account. */
    PERMISSION_DENIED("permission_denied", EdpComponentMetrics.Status.FAILED),
    /** HTTP 429: Meta throttled the query. */
    RATE_LIMITED("rate_limited", EdpComponentMetrics.Status.FAILED),
    /** HTTP 502: Meta rejected the credentials. */
    AUTH_FAILED("auth_failed", EdpComponentMetrics.Status.FAILED),
    /** Any other failure, such as a malformed request; answered with HTTP 500. */
    ERROR("error", EdpComponentMetrics.Status.FAILED),
  }

  /** Access to an ad account observed by a query, with the label it is recorded under. */
  enum class AccountAccess(val label: String) {
    /** Meta answered the query. */
    ACCESSIBLE("accessible"),
    /** Error `code` 10 or 200–299: the token is valid but has not been granted the account. */
    PERMISSION_DENIED("permission_denied"),
    /**
     * Error `code` 100 with subcode 33, or HTTP 404: missing or hidden from the token. Meta answers
     * the same way for an ad account that has not been shared with us.
     */
    INACCESSIBLE("inaccessible"),
  }

  /**
   * How a lookup of an ad account in an `EventGroup` ended, with the label it is recorded under.
   */
  enum class LookupOutcome(val label: String) {
    /** The `EventGroup` named the entity's ad account. */
    RESOLVED("resolved"),
    /**
     * The `EventGroup` names no ad account or is for another entity, or it belongs to another
     * `DataProvider`, so it was not looked up. Each is logged with the `EventGroup`'s name, since
     * it points at `EventGroup` metadata or a request to fix.
     */
    UNRESOLVED("unresolved"),
    /** The lookup failed, for example because the Kingdom was unreachable. */
    FAILED("failed"),
  }

  companion object {
    /** [EdpComponentMetrics.COMPONENT] of this function. */
    const val COMPONENT = "meta"
    /** [EdpComponentMetrics.FUNCTION] of this function. */
    const val FUNCTION = "impression_query"

    /**
     * Meta node level the request's entities are queried at (`campaign`, `adset`, `ad` or
     * `account`), `mixed` for several levels, `unsupported` for an unrecognized `entity_type`, or
     * `unknown` when the request could not be read or names no entities. Recorded on the request
     * count only.
     */
    val ENTITY_TYPE: AttributeKey<String> = AttributeKey.stringKey("entity_type")

    private const val ACCOUNT_PREFIX = "act_"
  }
}
