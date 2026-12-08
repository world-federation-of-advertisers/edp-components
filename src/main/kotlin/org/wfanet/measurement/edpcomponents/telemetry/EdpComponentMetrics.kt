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

package org.wfanet.measurement.edpcomponents.telemetry

import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.metrics.DoubleHistogram
import io.opentelemetry.api.metrics.LongCounter
import io.opentelemetry.api.metrics.Meter
import io.opentelemetry.api.metrics.ObservableLongGauge
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Provider-neutral metrics shared by every edp-components Cloud Function, so that one dashboard can
 * monitor them all.
 *
 * Every metric carries [DATA_PROVIDER_NAME], [COMPONENT] and [FUNCTION]:
 * - `edp_component.requests`, one per request, keyed by [STATUS] and [OUTCOME] plus any attributes
 *   the function adds.
 * - `edp_component.request.duration`, each request's duration in seconds, keyed by [STATUS] and
 *   [OUTCOME].
 * - `edp_component.account_access.last_observed`, a gauge holding when each ([ACCOUNT_ID],
 *   [RESULT]) pair was last observed, in seconds since the epoch. An account's current access is
 *   the result with the latest time. Only functions that query an account emit it.
 * - `edp_component.account_lookups`, one per lookup of the account behind an entity, keyed by
 *   [OUTCOME]. Only functions that look accounts up emit it.
 *
 * The names and attributes are also used by the EDP Component Functions dashboard in
 * cross-media-measurement (`edp_component_functions_dashboard.json`); change both together.
 *
 * @param dataProviderName resource name of the `DataProvider` the function serves
 * @param component the component the function belongs to, such as `meta`
 * @param function the function within [component], such as `impression_query`
 */
class EdpComponentMetrics(
  meter: Meter,
  dataProviderName: String,
  component: String,
  function: String,
) {
  private val baseAttributes: Attributes =
    Attributes.of(DATA_PROVIDER_NAME, dataProviderName, COMPONENT, component, FUNCTION, function)

  private val requests: LongCounter =
    meter
      .counterBuilder("edp_component.requests")
      .setDescription("Requests to an edp-components function, by outcome")
      .setUnit("{request}")
      .build()

  private val requestDuration: DoubleHistogram =
    meter
      .histogramBuilder("edp_component.request.duration")
      .setDescription("Duration of requests to an edp-components function, by outcome")
      .setUnit("s")
      .setExplicitBucketBoundariesAdvice(REQUEST_DURATION_BUCKETS_SECONDS)
      .build()

  private val accountLookups: LongCounter =
    meter
      .counterBuilder("edp_component.account_lookups")
      .setDescription("Lookups of the account behind an entity, by outcome")
      .setUnit("{lookup}")
      .build()

  /**
   * Latest observation, in epoch seconds, of each ([ACCOUNT_ID], [RESULT]) pair. Kept as a maximum
   * so that a slower concurrent request cannot replace a newer time with an older one.
   */
  private val lastObservedSeconds = ConcurrentHashMap<Attributes, Long>()

  @Suppress("unused") // Kept so the callback stays registered.
  private val accountAccessLastObserved: ObservableLongGauge =
    meter
      .gaugeBuilder("edp_component.account_access.last_observed")
      .ofLongs()
      .setDescription("When each account access result was last observed")
      .setUnit("s")
      .buildWithCallback { measurement ->
        lastObservedSeconds.forEach { (attributes, seconds) ->
          measurement.record(seconds, attributes)
        }
      }

  /**
   * Records one request that ended with [status] and [outcome] after [duration]. [attributes] are
   * added to the request count only, so they do not multiply the duration histogram's series. The
   * shared labels are added after [attributes], so [attributes] cannot override them.
   */
  fun recordRequest(
    status: Status,
    outcome: String,
    duration: Duration,
    attributes: Attributes = Attributes.empty(),
  ) {
    val outcomeAttributes =
      baseAttributes.toBuilder().put(STATUS, status.label).put(OUTCOME, outcome).build()
    requests.add(1, attributes.toBuilder().putAll(outcomeAttributes).build())
    requestDuration.record(duration.toNanos() / NANOS_PER_SECOND, outcomeAttributes)
  }

  /** Records that a request observed [result] for the account [accountId] at [observedAt]. */
  fun recordAccountAccess(accountId: String, result: String, observedAt: Instant) {
    lastObservedSeconds.merge(
      baseAttributes.toBuilder().put(ACCOUNT_ID, accountId).put(RESULT, result).build(),
      observedAt.epochSecond,
      ::maxOf,
    )
  }

  /** Records one lookup of the account behind an entity that ended with [outcome]. */
  fun recordAccountLookup(outcome: String) {
    accountLookups.add(1, baseAttributes.toBuilder().put(OUTCOME, outcome).build())
  }

  /**
   * Whether a request got a normal answer, with the label it is recorded under. Lets one dashboard
   * chart failures for every function, whatever its [OUTCOME]s.
   */
  enum class Status(val label: String) {
    /** The function answered normally, even if the answer reports that it could not help. */
    SUCCESS("success"),
    /** The function did not answer normally, for example with an HTTP 4xx or 5xx status. */
    FAILED("failed"),
  }

  companion object {
    /** Resource name of the `DataProvider` the function serves, such as `dataProviders/123`. */
    val DATA_PROVIDER_NAME: AttributeKey<String> = AttributeKey.stringKey("data_provider_name")
    /** Component the function belongs to, such as `meta`. */
    val COMPONENT: AttributeKey<String> = AttributeKey.stringKey("component")
    /** Function within the component, such as `impression_query`. */
    val FUNCTION: AttributeKey<String> = AttributeKey.stringKey("function")
    /** [Status.label] of a request. */
    val STATUS: AttributeKey<String> = AttributeKey.stringKey("status")
    /** How a request or lookup ended, in detail. The function defines the values. */
    val OUTCOME: AttributeKey<String> = AttributeKey.stringKey("outcome")
    /** The account, in the provider's own format. */
    val ACCOUNT_ID: AttributeKey<String> = AttributeKey.stringKey("account_id")
    /** Access to an account that a request observed. The function defines the values. */
    val RESULT: AttributeKey<String> = AttributeKey.stringKey("result")

    /** Environment variable through which the deployment supplies [DATA_PROVIDER_NAME]. */
    const val DATA_PROVIDER_NAME_ENV_VAR = "DATA_PROVIDER_NAME"

    /**
     * The `DataProvider` resource name from [DATA_PROVIDER_NAME_ENV_VAR]. It is required, so that
     * metrics from a misconfigured deployment are never combined under a placeholder label.
     *
     * @param getenv reads an environment variable; replaced in tests
     * @throws IllegalStateException if [DATA_PROVIDER_NAME_ENV_VAR] is unset or blank
     */
    fun dataProviderNameFromEnvironment(getenv: (String) -> String? = System::getenv): String =
      getenv(DATA_PROVIDER_NAME_ENV_VAR)?.ifBlank { null }
        ?: error(
          "$DATA_PROVIDER_NAME_ENV_VAR not set (the resource name of the DataProvider the " +
            "function serves, such as dataProviders/123)"
        )

    private const val NANOS_PER_SECOND = 1e9

    /** Up to the longest Cloud Function request timeout a function is deployed with, 25 seconds. */
    private val REQUEST_DURATION_BUCKETS_SECONDS: List<Double> =
      listOf(0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0, 25.0)
  }
}
