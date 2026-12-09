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

import com.google.cloud.functions.HttpRequest
import com.google.cloud.functions.HttpResponse
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Optional

/** Minimal [HttpRequest] exposing a fixed binary body; unused accessors return empty defaults. */
class FakeHttpRequest(private val body: ByteArray) : HttpRequest {
  override fun getInputStream(): InputStream = ByteArrayInputStream(body)

  override fun getReader(): BufferedReader = ByteArrayInputStream(body).bufferedReader()

  override fun getMethod(): String = "POST"

  override fun getUri(): String = "/"

  override fun getPath(): String = "/"

  override fun getQuery(): Optional<String> = Optional.empty()

  override fun getQueryParameters(): Map<String, List<String>> = emptyMap()

  override fun getParts(): Map<String, HttpRequest.HttpPart> = emptyMap()

  override fun getContentType(): Optional<String> = Optional.of("application/x-protobuf")

  override fun getContentLength(): Long = body.size.toLong()

  override fun getCharacterEncoding(): Optional<String> = Optional.empty()

  override fun getHeaders(): Map<String, List<String>> = emptyMap()
}

/** Minimal [HttpResponse] capturing status, content type, and written bytes. */
class FakeHttpResponse : HttpResponse {
  var statusCode: Int? = null
    private set

  var contentTypeValue: String? = null
    private set

  private val output = ByteArrayOutputStream()

  val body: ByteArray
    get() = output.toByteArray()

  override fun setStatusCode(code: Int) {
    statusCode = code
  }

  override fun setStatusCode(code: Int, message: String) {
    statusCode = code
  }

  override fun setContentType(contentType: String) {
    contentTypeValue = contentType
  }

  override fun getContentType(): Optional<String> = Optional.ofNullable(contentTypeValue)

  override fun appendHeader(header: String, value: String) {}

  override fun getHeaders(): Map<String, List<String>> = emptyMap()

  override fun getOutputStream(): OutputStream = output

  override fun getWriter(): BufferedWriter = output.bufferedWriter()
}
