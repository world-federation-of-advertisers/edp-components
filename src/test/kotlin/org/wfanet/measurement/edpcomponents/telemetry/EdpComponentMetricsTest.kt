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

import com.google.common.truth.Truth.assertThat
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.metrics.data.MetricData
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader
import java.time.Duration
import java.time.Instant
import kotlin.test.assertFailsWith
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class EdpComponentMetricsTest {
  private val metricReader = InMemoryMetricReader.create()
  private val metrics =
    EdpComponentMetrics(
      SdkMeterProvider.builder().registerMetricReader(metricReader).build().get("test"),
      DATA_PROVIDER_NAME,
      COMPONENT,
      FUNCTION,
    )

  private fun collect(name: String): MetricData =
    metricReader.collectAllMetrics().single { it.name == name }

  @Test
  fun `recordRequest counts the request with its status, outcome, and attributes`() {
    metrics.recordRequest(
      EdpComponentMetrics.Status.FAILED,
      "rate_limited",
      Duration.ofMillis(300),
      Attributes.of(EXTRA, "campaign"),
    )

    val point = collect("edp_component.requests").longSumData.points.single()
    assertThat(point.value).isEqualTo(1L)
    assertThat(point.attributes.asMap())
      .containsExactly(
        EdpComponentMetrics.DATA_PROVIDER_NAME,
        DATA_PROVIDER_NAME,
        EdpComponentMetrics.COMPONENT,
        COMPONENT,
        EdpComponentMetrics.FUNCTION,
        FUNCTION,
        EdpComponentMetrics.STATUS,
        "failed",
        EdpComponentMetrics.OUTCOME,
        "rate_limited",
        EXTRA,
        "campaign",
      )
  }

  @Test
  fun `recordRequest does not let function attributes override the shared labels`() {
    metrics.recordRequest(
      EdpComponentMetrics.Status.FAILED,
      "rate_limited",
      Duration.ofMillis(300),
      Attributes.builder()
        .put(EdpComponentMetrics.DATA_PROVIDER_NAME, "dataProviders/other")
        .put(EdpComponentMetrics.COMPONENT, "other_component")
        .put(EdpComponentMetrics.FUNCTION, "other_function")
        .put(EdpComponentMetrics.STATUS, "success")
        .put(EdpComponentMetrics.OUTCOME, "success")
        .build(),
    )

    val attributes = collect("edp_component.requests").longSumData.points.single().attributes
    assertThat(attributes.get(EdpComponentMetrics.DATA_PROVIDER_NAME)).isEqualTo(DATA_PROVIDER_NAME)
    assertThat(attributes.get(EdpComponentMetrics.COMPONENT)).isEqualTo(COMPONENT)
    assertThat(attributes.get(EdpComponentMetrics.FUNCTION)).isEqualTo(FUNCTION)
    assertThat(attributes.get(EdpComponentMetrics.STATUS)).isEqualTo("failed")
    assertThat(attributes.get(EdpComponentMetrics.OUTCOME)).isEqualTo("rate_limited")
  }

  @Test
  fun `recordRequest records the duration in seconds without the extra attributes`() {
    metrics.recordRequest(
      EdpComponentMetrics.Status.SUCCESS,
      "success",
      Duration.ofMillis(300),
      Attributes.of(EXTRA, "campaign"),
    )

    val point = collect("edp_component.request.duration").histogramData.points.single()
    assertThat(point.count).isEqualTo(1L)
    assertThat(point.sum).isWithin(1e-9).of(0.3)
    assertThat(point.attributes.asMap())
      .containsExactly(
        EdpComponentMetrics.DATA_PROVIDER_NAME,
        DATA_PROVIDER_NAME,
        EdpComponentMetrics.COMPONENT,
        COMPONENT,
        EdpComponentMetrics.FUNCTION,
        FUNCTION,
        EdpComponentMetrics.STATUS,
        "success",
        EdpComponentMetrics.OUTCOME,
        "success",
      )
  }

  @Test
  fun `recordAccountAccess keeps the latest time for each account and result`() {
    metrics.recordAccountAccess("111", "accessible", Instant.ofEpochSecond(NOW_SECONDS))
    // A slower concurrent request that observed the account earlier finishes afterwards.
    metrics.recordAccountAccess("111", "accessible", Instant.ofEpochSecond(NOW_SECONDS - 60))
    metrics.recordAccountAccess("111", "inaccessible", Instant.ofEpochSecond(NOW_SECONDS - 120))

    val points = collect("edp_component.account_access.last_observed").longGaugeData.points
    assertThat(points.associate { it.attributes.get(EdpComponentMetrics.RESULT) to it.value })
      .containsExactly("accessible", NOW_SECONDS, "inaccessible", NOW_SECONDS - 120)
    for (point in points) {
      assertThat(point.attributes.get(EdpComponentMetrics.ACCOUNT_ID)).isEqualTo("111")
      assertThat(point.attributes.get(EdpComponentMetrics.DATA_PROVIDER_NAME))
        .isEqualTo(DATA_PROVIDER_NAME)
      assertThat(point.attributes.get(EdpComponentMetrics.COMPONENT)).isEqualTo(COMPONENT)
      assertThat(point.attributes.get(EdpComponentMetrics.FUNCTION)).isEqualTo(FUNCTION)
    }
  }

  @Test
  fun `recordAccountLookup counts lookups by outcome`() {
    metrics.recordAccountLookup("resolved")
    metrics.recordAccountLookup("resolved")
    metrics.recordAccountLookup("failed")

    val points = collect("edp_component.account_lookups").longSumData.points
    assertThat(points.associate { it.attributes.get(EdpComponentMetrics.OUTCOME) to it.value })
      .containsExactly("resolved", 2L, "failed", 1L)
    for (point in points) {
      assertThat(point.attributes.get(EdpComponentMetrics.DATA_PROVIDER_NAME))
        .isEqualTo(DATA_PROVIDER_NAME)
      assertThat(point.attributes.get(EdpComponentMetrics.COMPONENT)).isEqualTo(COMPONENT)
      assertThat(point.attributes.get(EdpComponentMetrics.FUNCTION)).isEqualTo(FUNCTION)
    }
  }

  @Test
  fun `dataProviderNameFromEnvironment returns the configured DataProvider`() {
    val name =
      EdpComponentMetrics.dataProviderNameFromEnvironment(
        mapOf("DATA_PROVIDER_NAME" to DATA_PROVIDER_NAME)::get
      )

    assertThat(name).isEqualTo(DATA_PROVIDER_NAME)
  }

  @Test
  fun `dataProviderNameFromEnvironment throws when the variable is unset or blank`() {
    assertFailsWith<IllegalStateException> {
      EdpComponentMetrics.dataProviderNameFromEnvironment { null }
    }
    assertFailsWith<IllegalStateException> {
      EdpComponentMetrics.dataProviderNameFromEnvironment { " " }
    }
  }

  companion object {
    private const val DATA_PROVIDER_NAME = "dataProviders/edp-meta"
    private const val COMPONENT = "test_component"
    private const val FUNCTION = "test_function"
    private const val NOW_SECONDS = 1_760_000_000L
    private val EXTRA: AttributeKey<String> = AttributeKey.stringKey("extra")
  }
}
