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

import com.google.type.Interval
import java.time.Clock
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import org.wfanet.measurement.api.v2alpha.EventGroupKt.entityKey
import org.wfanet.measurement.api.v2alpha.ImpressionQueryKt.entity
import org.wfanet.measurement.api.v2alpha.dataProviderImpressionQueryRequest
import org.wfanet.measurement.api.v2alpha.impressionQuery
import org.wfanet.measurement.edpcomponents.telemetry.testing.EdpComponentMetricsContractTest

/** Checks that [MetaImpressionQueryFunction]'s metrics meet the shared contract. */
@RunWith(JUnit4::class)
class MetaImpressionQueryFunctionMetricsContractTest : EdpComponentMetricsContractTest() {
  override val dataProviderName = DATA_PROVIDER_NAME
  override val component = "meta"
  override val function = "impression_query"

  override fun sendSuccessfulRequest(): String {
    serve(InsightsClient { 1L })
    return "success"
  }

  override fun sendFailedRequest(): String {
    serve(InsightsClient { throw MetaRateLimitException("throttled") })
    return "rate_limited"
  }

  private fun serve(insightsClient: MetaInsightsClient) {
    val function =
      MetaImpressionQueryFunction(
        insightsClient,
        MetaImpressionQueryMetrics(meter, DATA_PROVIDER_NAME),
        flushTelemetry = {},
        clock = Clock.systemUTC(),
        adAccountResolver = null,
      )
    function.service(FakeHttpRequest(REQUEST.toByteArray()), FakeHttpResponse())
  }

  /** [MetaInsightsClient] that answers every query with [query]. */
  private class InsightsClient(private val query: () -> Long) : MetaInsightsClient {
    override fun queryImpressions(
      targets: List<MetaInsightsTarget>,
      timeInterval: Interval,
      demographics: MetaDemographicFilter,
    ): Long = query()

    override fun knownAdAccountId(target: MetaInsightsTarget): String? = null
  }

  companion object {
    private const val DATA_PROVIDER_NAME = "dataProviders/edp-meta"

    private val REQUEST = dataProviderImpressionQueryRequest {
      requestId = "contract-test"
      dataProvider = DATA_PROVIDER_NAME
      query = impressionQuery {
        entities += entity {
          entityKey = entityKey {
            entityType = "campaign"
            entityId = "111"
          }
        }
      }
    }
  }
}
