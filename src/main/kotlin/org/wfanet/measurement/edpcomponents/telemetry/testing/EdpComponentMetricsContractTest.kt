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

package org.wfanet.measurement.edpcomponents.telemetry.testing

import com.google.common.truth.Truth.assertWithMessage
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.metrics.Meter
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader
import org.junit.Test
import org.wfanet.measurement.edpcomponents.telemetry.EdpComponentMetrics

/**
 * Contract that every edp-components function's metrics must meet, so that the shared EDP Component
 * Functions dashboard can show the function. Each function's test extends this class, has the
 * function record its metrics with [meter], and sends one request that succeeds and one that fails.
 */
abstract class EdpComponentMetricsContractTest {
  private val metricReader: InMemoryMetricReader = InMemoryMetricReader.create()

  /** Meter the function under test must record its metrics with. */
  protected val meter: Meter =
    SdkMeterProvider.builder().registerMetricReader(metricReader).build().get("contract-test")

  /** `DataProvider` resource name the function under test is configured with. */
  protected abstract val dataProviderName: String

  /** [EdpComponentMetrics.COMPONENT] the function reports. */
  protected abstract val component: String

  /** [EdpComponentMetrics.FUNCTION] the function reports. */
  protected abstract val function: String

  /**
   * Sends the function one request it answers normally, returning the [EdpComponentMetrics.OUTCOME]
   * it should record.
   */
  protected abstract fun sendSuccessfulRequest(): String

  /**
   * Sends the function one request that fails, returning the [EdpComponentMetrics.OUTCOME] it
   * should record.
   */
  protected abstract fun sendFailedRequest(): String

  @Test
  fun `a successful request is counted and timed with the shared labels`() {
    val outcome = sendSuccessfulRequest()

    assertRequestRecorded(EdpComponentMetrics.Status.SUCCESS, outcome)
  }

  @Test
  fun `a failed request is counted and timed with the shared labels`() {
    val outcome = sendFailedRequest()

    assertRequestRecorded(EdpComponentMetrics.Status.FAILED, outcome)
  }

  private fun assertRequestRecorded(status: EdpComponentMetrics.Status, outcome: String) {
    val metrics = metricReader.collectAllMetrics()
    val counts = metrics.filter { it.name == REQUESTS }.flatMap { it.longSumData.points }
    val durations =
      metrics.filter { it.name == REQUEST_DURATION }.flatMap { it.histogramData.points }

    assertWithMessage(REQUESTS).that(counts.map { it.value }).containsExactly(1L)
    assertSharedLabels(REQUESTS, counts.single().attributes, status, outcome)
    assertWithMessage(REQUEST_DURATION).that(durations.map { it.count }).containsExactly(1L)
    assertSharedLabels(REQUEST_DURATION, durations.single().attributes, status, outcome)
  }

  private fun assertSharedLabels(
    metric: String,
    attributes: Attributes,
    status: EdpComponentMetrics.Status,
    outcome: String,
  ) {
    assertWithMessage(metric)
      .that(attributes.get(EdpComponentMetrics.DATA_PROVIDER_NAME))
      .isEqualTo(dataProviderName)
    assertWithMessage(metric)
      .that(attributes.get(EdpComponentMetrics.COMPONENT))
      .isEqualTo(component)
    assertWithMessage(metric).that(attributes.get(EdpComponentMetrics.FUNCTION)).isEqualTo(function)
    assertWithMessage(metric)
      .that(attributes.get(EdpComponentMetrics.STATUS))
      .isEqualTo(status.label)
    assertWithMessage(metric).that(attributes.get(EdpComponentMetrics.OUTCOME)).isEqualTo(outcome)
  }

  companion object {
    private const val REQUESTS = "edp_component.requests"
    private const val REQUEST_DURATION = "edp_component.request.duration"
  }
}
