/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import io.ktor.client.request.delete
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.contentLength
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Serializable
private data class DummyRequest(
    val value: String = "ok",
) : ValidatedRequest {
    override fun validateIssues() =
        if (value.isBlank()) {
            listOf(ValidationIssue(pointer = "/value", code = ValidationCodes.REQUIRED, detail = "value is required"))
        } else {
            emptyList()
        }
}

class RouteBuildersTest {
    @Test
    fun `validated helpers use their default body limits and timeouts`() =
        testApplication {
            application { installValidatedRoute() }
            val requestBody = """{"value":"default options"}"""

            val post =
                client.post("/default-post-test") {
                    contentType(ContentType.Application.Json)
                    setBody(requestBody)
                }
            val put =
                client.put("/default-put-test") {
                    contentType(ContentType.Application.Json)
                    setBody(requestBody)
                }
            val patch =
                client.patch("/default-patch-test") {
                    contentType(ContentType.Application.Json)
                    setBody(requestBody)
                }

            assertEquals(HttpStatusCode.OK, post.status)
            assertEquals(HttpStatusCode.OK, put.status)
            assertEquals(HttpStatusCode.OK, patch.status)
        }

    @Test
    fun `validatedPut deserializes, validates, and reaches the handler on success`() =
        testApplication {
            application { installValidatedRoute() }

            val response =
                client.put("/put-test") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"value":"hello"}""")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("hello", response.bodyAsText())
        }

    @Test
    fun `validatedPut rejects an invalid body before the handler runs`() =
        testApplication {
            application { installValidatedRoute() }

            val response =
                client.put("/put-test") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"value":""}""")
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
        }

    @Test
    fun `validatedPut enforces the body limit passed to it`() =
        testApplication {
            application { installValidatedRoute() }
            val oversized = "a".repeat(2 * 1024)

            val response =
                client.put("/put-test") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"value":"$oversized"}""")
                }

            assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
        }

    @Test
    fun `validatedPatch deserializes, validates, and reaches the handler on success`() =
        testApplication {
            application { installValidatedRoute() }

            val response =
                client.patch("/patch-test") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"value":"hello"}""")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("hello", response.bodyAsText())
        }

    @Test
    fun `validatedPatch rejects an invalid body before the handler runs`() =
        testApplication {
            application { installValidatedRoute() }

            val response =
                client.patch("/patch-test") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"value":""}""")
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
        }

    @Test
    fun `validatedPost deserializes, validates, and reaches the handler on success`() =
        testApplication {
            application { installValidatedRoute() }

            val response =
                client.post("/post-test") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"value":"hello"}""")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("hello", response.bodyAsText())
        }

    @Test
    fun `validatedPost rejects an invalid body before the handler runs`() =
        testApplication {
            application { installValidatedRoute() }

            val response =
                client.post("/post-test") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"value":""}""")
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
        }

    @Test
    fun `validatedPost enforces the body limit passed to it`() =
        testApplication {
            application { installValidatedRoute() }
            val oversized = "a".repeat(2 * 1024)

            val response =
                client.post("/post-test") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"value":"$oversized"}""")
                }

            assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
        }

    @Test
    fun `chunked JSON bodies are bounded by the route limit`() =
        testApplication {
            application { installValidatedRoute() }

            val withinLimit =
                client.post("/post-test") {
                    setBody(ChunkedJsonContent(jsonBodyOfSize(BodyLimit.TINY.bytes.toInt())))
                }
            val overLimit =
                client.post("/post-test") {
                    setBody(ChunkedJsonContent(jsonBodyOfSize(BodyLimit.TINY.bytes.toInt() + 1)))
                }

            assertEquals(HttpStatusCode.OK, withinLimit.status)
            assertEquals(HttpStatusCode.PayloadTooLarge, overLimit.status)
            assertTrue(overLimit.bodyAsText().contains("PAYLOAD_TOO_LARGE"))
        }

    @Test
    fun `validated route timeout covers receiving the request body`() =
        testApplication {
            application { installValidatedRoute() }

            val response =
                client.post("/slow-body-test") {
                    setBody(SlowChunkedJsonContent())
                }

            assertEquals(HttpStatusCode.GatewayTimeout, response.status)
            assertTrue(response.bodyAsText().contains("REQUEST_TIMEOUT"))
        }

    @Test
    fun `chunked bodies on routes without a specialized builder are bounded globally`() =
        testApplication {
            application { installValidatedRoute() }

            val response =
                client.post("/global-body-limit-test") {
                    setBody(ChunkedBinaryContent(ByteArray(BodyLimit.GLOBAL.bytes.toInt() + 1)))
                }

            assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
            assertTrue(response.bodyAsText().contains("PAYLOAD_TOO_LARGE"))
        }

    @Test
    fun `the same path can have different body-limited HTTP methods`() =
        testApplication {
            application { installValidatedRoute() }

            val post = client.post("/same-body-limit-path")
            val delete = client.delete("/same-body-limit-path")

            assertEquals(HttpStatusCode.OK, post.status)
            assertEquals(HttpStatusCode.NoContent, delete.status)
        }

    @Test
    fun `limitedPost reaches the handler when the body is within the limit`() =
        testApplication {
            application { installValidatedRoute() }

            val response = client.post("/limited-post-test") { setBody("ok") }

            assertEquals(HttpStatusCode.OK, response.status)
        }

    @Test
    fun `limitedPost rejects a body over its limit before the handler runs`() =
        testApplication {
            application { installValidatedRoute() }
            val oversized = "a".repeat(2 * 1024)

            val response = client.post("/limited-post-test") { setBody(oversized) }

            assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
        }

    @Test
    fun `limitedDelete reaches the handler for a body-less request`() =
        testApplication {
            application { installValidatedRoute() }

            val response = client.delete("/limited-delete-test")

            assertEquals(HttpStatusCode.NoContent, response.status)
        }

    @Test
    fun `limitedDelete rejects an oversized body before the handler runs`() =
        testApplication {
            application { installValidatedRoute() }
            val oversized = "a".repeat(2 * 1024)

            val response = client.delete("/limited-delete-test") { setBody(oversized) }

            assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
        }

    @Test
    fun `limitedFileUploadPost forwards a bounded file part to the handler`() =
        testApplication {
            application { installValidatedRoute() }

            val response =
                client.submitFormWithBinaryData(
                    url = "/file-post-test",
                    formData =
                        formData {
                            append(
                                "file",
                                byteArrayOf(1, 2, 3),
                                Headers.build { append(HttpHeaders.ContentDisposition, "filename=test.jpg") },
                            )
                        },
                )

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("3", response.bodyAsText())
        }

    @Test
    fun `limitedFileUploadPut accepts a bounded file part`() =
        testApplication {
            application { installValidatedRoute() }

            val response =
                client.put("/file-put-test") {
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append(
                                    "file",
                                    byteArrayOf(1, 2),
                                    Headers.build { append(HttpHeaders.ContentDisposition, "filename=test.jpg") },
                                )
                            },
                        ),
                    )
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("2", response.bodyAsText())
        }

    @Test
    fun `file upload helpers reject a missing file part and an oversized request`() =
        testApplication {
            application { installValidatedRoute() }

            val missing =
                client.submitFormWithBinaryData(
                    url = "/file-post-test",
                    formData = formData { append("not-a-file", "text") },
                )
            val oversized =
                client.submitFormWithBinaryData(
                    url = "/file-post-test",
                    formData =
                        formData {
                            append(
                                "file",
                                ByteArray(BodyLimit.TINY.bytes.toInt() + 1),
                                Headers.build { append(HttpHeaders.ContentDisposition, "filename=large.jpg") },
                            )
                        },
                )
            val oversizedPut =
                client.put("/file-put-test") {
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append(
                                    "file",
                                    ByteArray(BodyLimit.TINY.bytes.toInt() + 1),
                                    Headers.build { append(HttpHeaders.ContentDisposition, "filename=large.jpg") },
                                )
                            },
                        ),
                    )
                }

            assertEquals(HttpStatusCode.BadRequest, missing.status)
            assertTrue(missing.bodyAsText().contains("MISSING_FILE"))
            assertEquals(HttpStatusCode.PayloadTooLarge, oversized.status)
            assertEquals(HttpStatusCode.PayloadTooLarge, oversizedPut.status)
        }

    @Test
    fun `chunked upload enforces the cumulative file byte limit`() =
        testApplication {
            application { installValidatedRoute() }
            val content =
                ChunkedMultipartContent(
                    listOf(
                        ByteArray(600) { 'a'.code.toByte() },
                        ByteArray(600) { 'b'.code.toByte() },
                    ),
                )

            val lengthCheck =
                client.post("/content-length-check") {
                    setBody(content)
                }
            val response =
                client.post("/file-post-test") {
                    setBody(content)
                }

            assertEquals("none", lengthCheck.bodyAsText())
            assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
        }

    @Test
    fun `chunked upload counts text fields toward the body limit`() =
        testApplication {
            application { installValidatedRoute() }
            val content =
                ChunkedMultipartContent(
                    files = listOf(byteArrayOf(1)),
                    fields = listOf(ByteArray(BodyLimit.TINY.bytes.toInt()) { 'x'.code.toByte() }),
                )

            val response =
                client.post("/file-post-test") {
                    setBody(content)
                }

            assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
        }

    @Test
    fun `a single-file upload rejects multiple file parts`() =
        testApplication {
            application { installValidatedRoute() }
            val before = uploadTempFilesSnapshot()
            val content =
                ChunkedMultipartContent(
                    files = listOf(byteArrayOf(1), byteArrayOf(2)),
                )

            val response =
                client.post("/file-post-test") {
                    setBody(content)
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertTrue(response.bodyAsText().contains("MULTIPLE_FILES"))
            assertEquals(emptySet(), uploadTempFilesSnapshot() - before)
        }

    @Test
    fun `limitedFileUploadPost creates an owner-only 0600 temp file and deletes it on success`() =
        testApplication {
            var capturedFile: Path? = null
            var existedInHandler = false
            var observedBytes: ByteArray? = null
            val before = uploadTempFilesSnapshot()
            application {
                install(ContentNegotiation) { json() }
                configureStatusPages()
                routing {
                    installGlobalRequestBodyLimit()
                    limitedFileUploadPost("/perm-test", BodyLimit.TINY) { file ->
                        capturedFile = file
                        existedInHandler = Files.exists(file)
                        observedBytes = Files.readAllBytes(file)
                        assertOwnerOnlyPermissionsIfPosix(file)
                        call.respond(HttpStatusCode.OK)
                    }
                }
            }

            val response =
                client.submitFormWithBinaryData(
                    url = "/perm-test",
                    formData =
                        formData {
                            append(
                                "file",
                                byteArrayOf(7, 8, 9),
                                Headers.build { append(HttpHeaders.ContentDisposition, "filename=test.jpg") },
                            )
                        },
                )

            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(existedInHandler)
            assertContentEquals(byteArrayOf(7, 8, 9), observedBytes)
            assertFalse(Files.exists(assertNotNull(capturedFile)))
            assertEquals(emptySet(), uploadTempFilesSnapshot() - before)
        }

    @Test
    fun `multiple file parts create at most one temp file and delete it before MULTIPLE_FILES`() =
        testApplication {
            val before = uploadTempFilesSnapshot()
            val observedTempFiles = ConcurrentHashMap.newKeySet<Path>()
            application {
                install(ContentNegotiation) { json() }
                configureStatusPages()
                routing {
                    installGlobalRequestBodyLimit()
                    limitedFileUploadPost(
                        path = "/multi-file-tracking-test",
                        limit = BodyLimit.TINY,
                        ioDispatcher = trackingIoDispatcher(before, observedTempFiles),
                    ) { file ->
                        call.respondText(Files.size(file).toString())
                    }
                }
            }
            val content =
                ChunkedMultipartContent(
                    files = List(5) { index -> byteArrayOf((index + 1).toByte()) },
                )

            val response =
                client.post("/multi-file-tracking-test") {
                    setBody(content)
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertTrue(response.bodyAsText().contains("MULTIPLE_FILES"))
            assertEquals(1, observedTempFiles.size)
            assertEquals(emptySet(), uploadTempFilesSnapshot() - before)
        }

    @Test
    fun `limitedFileUploadPost deletes temp file on RequestTimeout`() =
        testApplication {
            val before = uploadTempFilesSnapshot()
            var capturedFile: Path? = null
            application {
                install(ContentNegotiation) { json() }
                configureStatusPages()
                routing {
                    installGlobalRequestBodyLimit()
                    limitedFileUploadPost(
                        path = "/slow-file-test",
                        limit = BodyLimit.TINY,
                        timeout = RequestTimeout.FAST,
                    ) { file ->
                        capturedFile = file
                        assertTrue(Files.exists(file))
                        delay(RequestTimeout.FAST.duration.inWholeMilliseconds + 1_000)
                        call.respondText(Files.size(file).toString())
                    }
                }
            }

            val response =
                client.post("/slow-file-test") {
                    setBody(ChunkedMultipartContent(files = listOf(byteArrayOf(1, 2, 3))))
                }

            assertEquals(HttpStatusCode.GatewayTimeout, response.status)
            assertTrue(response.bodyAsText().contains("REQUEST_TIMEOUT"))
            assertFalse(Files.exists(assertNotNull(capturedFile)))
            assertEquals(emptySet(), uploadTempFilesSnapshot() - before)
        }

    @Test
    fun `limitedFileUploadPost deletes temp files on TooLarge rejection across parts`() =
        testApplication {
            application { installValidatedRoute() }
            val before = uploadTempFilesSnapshot()

            val multiFileTooLarge =
                client.post("/file-post-test") {
                    setBody(
                        ChunkedMultipartContent(
                            files =
                                listOf(
                                    ByteArray(600) { 'a'.code.toByte() },
                                    ByteArray(600) { 'b'.code.toByte() },
                                ),
                        ),
                    )
                }
            val fileThenLargeField =
                client.post("/file-post-test") {
                    setBody(
                        ChunkedMultipartContent(
                            files = listOf(ByteArray(200) { 'a'.code.toByte() }),
                            fields = listOf(ByteArray(BodyLimit.TINY.bytes.toInt()) { 'x'.code.toByte() }),
                        ),
                    )
                }

            assertEquals(HttpStatusCode.PayloadTooLarge, multiFileTooLarge.status)
            assertEquals(HttpStatusCode.PayloadTooLarge, fileThenLargeField.status)
            assertEquals(emptySet(), uploadTempFilesSnapshot() - before)
        }

    @Test
    fun `limitedFileUploadPost deletes temp file when handler throws or is cancelled`() =
        testApplication {
            var thrownHandlerFile: Path? = null
            var cancelledHandlerFile: Path? = null
            val before = uploadTempFilesSnapshot()
            application {
                install(ContentNegotiation) { json() }
                configureStatusPages()
                routing {
                    installGlobalRequestBodyLimit()
                    limitedFileUploadPost("/throws-test", BodyLimit.TINY) { file ->
                        thrownHandlerFile = file
                        error("simulated handler failure")
                    }
                    limitedFileUploadPost("/cancel-test", BodyLimit.TINY) { file ->
                        cancelledHandlerFile = file
                        coroutineContext.cancel()
                        throw CancellationException("simulated client disconnect")
                    }
                }
            }

            val thrownResponse =
                client.submitFormWithBinaryData(
                    url = "/throws-test",
                    formData =
                        formData {
                            append(
                                "file",
                                byteArrayOf(1, 2, 3),
                                Headers.build { append(HttpHeaders.ContentDisposition, "filename=test.jpg") },
                            )
                        },
                )
            try {
                client.submitFormWithBinaryData(
                    url = "/cancel-test",
                    formData =
                        formData {
                            append(
                                "file",
                                byteArrayOf(4, 5, 6),
                                Headers.build { append(HttpHeaders.ContentDisposition, "filename=test.jpg") },
                            )
                        },
                )
            } catch (_: CancellationException) {
                // Expected when the upload handler cancels its coroutine.
            } catch (_: IOException) {
                // Expected if the test engine closes the channel on cancellation.
            }

            assertEquals(HttpStatusCode.InternalServerError, thrownResponse.status)
            assertFalse(Files.exists(assertNotNull(thrownHandlerFile)))
            assertFalse(Files.exists(assertNotNull(cancelledHandlerFile)))
            assertEquals(emptySet(), uploadTempFilesSnapshot() - before)
        }

    private fun assertOwnerOnlyPermissionsIfPosix(file: Path) {
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            val permissions = Files.getPosixFilePermissions(file)
            assertEquals("rw-------", PosixFilePermissions.toString(permissions))
        }
    }

    private fun trackingIoDispatcher(
        before: Set<Path>,
        observedTempFiles: MutableSet<Path>,
    ): CoroutineDispatcher =
        object : CoroutineDispatcher() {
            override fun dispatch(
                context: CoroutineContext,
                block: Runnable,
            ) {
                Dispatchers.IO.dispatch(context) {
                    block.run()
                    observedTempFiles.addAll(uploadTempFilesSnapshot() - before)
                }
            }
        }

    private fun uploadTempFilesSnapshot(): Set<Path> {
        val tempDir = Path.of(System.getProperty("java.io.tmpdir"))
        return Files.newDirectoryStream(tempDir, "mozgobolt-upload-*.tmp").use { stream ->
            stream.toSet()
        }
    }

    private fun Application.installValidatedRoute() {
        install(ContentNegotiation) { json() }
        configureRequestValidation()
        configureStatusPages()
        routing {
            installGlobalRequestBodyLimit()
            validatedPut<DummyRequest>("/put-test", BodyLimit.TINY) { request ->
                call.respondText(request.value)
            }
            validatedPatch<DummyRequest>("/patch-test", BodyLimit.TINY) { request ->
                call.respondText(request.value)
            }
            validatedPost<DummyRequest>("/post-test", BodyLimit.TINY) { request ->
                call.respondText(request.value)
            }
            validatedPost<DummyRequest>(
                "/slow-body-test",
                BodyLimit.TINY,
                RequestTimeout.FAST,
            ) { request ->
                call.respondText(request.value)
            }
            validatedPost<DummyRequest>("/default-post-test") { request ->
                call.respondText(request.value)
            }
            validatedPut<DummyRequest>("/default-put-test") { request ->
                call.respondText(request.value)
            }
            validatedPatch<DummyRequest>("/default-patch-test") { request ->
                call.respondText(request.value)
            }
            limitedPost("/limited-post-test", BodyLimit.TINY) {
                call.respond(HttpStatusCode.OK)
            }
            limitedDelete("/limited-delete-test", BodyLimit.TINY) {
                call.respond(HttpStatusCode.NoContent)
            }
            limitedPost("/same-body-limit-path", BodyLimit.TINY) {
                call.respond(HttpStatusCode.OK)
            }
            limitedDelete("/same-body-limit-path", BodyLimit.TINY) {
                call.respond(HttpStatusCode.NoContent)
            }
            limitedFileUploadPost("/file-post-test", BodyLimit.TINY) { file ->
                call.respondText(Files.size(file).toString())
            }
            limitedFileUploadPut("/file-put-test", BodyLimit.TINY) { file ->
                call.respondText(Files.size(file).toString())
            }
            post("/content-length-check") {
                call.respondText(call.request.contentLength()?.toString() ?: "none")
            }
            post("/global-body-limit-test") {
                call.receive<ByteArray>()
                call.respond(HttpStatusCode.OK)
            }
        }
    }

    private fun jsonBodyOfSize(size: Int): String {
        val prefix = """{"value":""" + "\""
        val suffix = "\"}"
        return prefix + "x".repeat(size - prefix.length - suffix.length) + suffix
    }

    private class ChunkedJsonContent(
        private val body: String,
    ) : OutgoingContent.ReadChannelContent() {
        override val contentType = ContentType.Application.Json
        override val contentLength: Long? = null

        override fun readFrom() = ByteReadChannel(body)
    }

    private class ChunkedBinaryContent(
        private val body: ByteArray,
    ) : OutgoingContent.ReadChannelContent() {
        override val contentType = ContentType.Application.OctetStream
        override val contentLength: Long? = null

        override fun readFrom() = ByteReadChannel(body)
    }

    private class SlowChunkedJsonContent : OutgoingContent.WriteChannelContent() {
        override val contentType = ContentType.Application.Json
        override val contentLength: Long? = null

        override suspend fun writeTo(channel: ByteWriteChannel) {
            channel.writeStringUtf8("""{"value":""" + '"')
            channel.flush()
            delay(RequestTimeout.FAST.duration.inWholeMilliseconds + 1_000)
            channel.writeStringUtf8("""slow"}""")
        }
    }

    private class ChunkedMultipartContent(
        files: List<ByteArray>,
        fields: List<ByteArray> = emptyList(),
    ) : OutgoingContent.ReadChannelContent() {
        private val boundary = "route-builder-test-boundary"
        private val body =
            ByteArrayOutputStream()
                .apply {
                    fields.forEachIndexed { index, bytes ->
                        writeCrlfLine(this, "--$boundary")
                        writeCrlfLine(this, """Content-Disposition: form-data; name="field-$index"""")
                        writeCrlfLine(this, "Content-Type: text/plain; charset=UTF-8")
                        write('\r'.code)
                        write('\n'.code)
                        write(bytes)
                        write('\r'.code)
                        write('\n'.code)
                    }
                    files.forEachIndexed { index, bytes ->
                        writeCrlfLine(this, "--$boundary")
                        writeCrlfLine(
                            this,
                            """Content-Disposition: form-data; name="file"; filename="file-$index.jpg"""",
                        )
                        writeCrlfLine(this, "Content-Type: application/octet-stream")
                        write('\r'.code)
                        write('\n'.code)
                        write(bytes)
                        write('\r'.code)
                        write('\n'.code)
                    }
                    writeCrlfLine(this, "--$boundary--")
                }.toByteArray()

        override val contentType = ContentType.MultiPart.FormData.withParameter("boundary", boundary)
        override val contentLength: Long? = null

        override fun readFrom() = ByteReadChannel(body)

        private fun writeCrlfLine(
            output: ByteArrayOutputStream,
            value: String,
        ) {
            output.write(value.toByteArray(StandardCharsets.UTF_8))
            output.write('\r'.code)
            output.write('\n'.code)
        }
    }

    @Test
    fun `limitedFileUploadPost runs preCheck before buffering multipart upload to temp directory`() =
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                routing {
                    limitedFileUploadPost(
                        "/precheck-upload",
                        BodyLimit.SMALL,
                        preCheck = {
                            call.respond(HttpStatusCode.Forbidden)
                            false
                        },
                    ) { _ ->
                        call.respond(HttpStatusCode.OK)
                    }
                }
            }
            val tempDir = Path.of(System.getProperty("java.io.tmpdir"))
            val before =
                Files.newDirectoryStream(tempDir, "mozgobolt-upload-*.tmp").use { it.toSet() }

            val response =
                client.submitFormWithBinaryData(
                    url = "/precheck-upload",
                    formData =
                        formData {
                            append(
                                "file",
                                byteArrayOf(1, 2, 3),
                                Headers.build { append(HttpHeaders.ContentDisposition, "filename=test.jpg") },
                            )
                        },
                )

            assertEquals(HttpStatusCode.Forbidden, response.status)
            val after =
                Files.newDirectoryStream(tempDir, "mozgobolt-upload-*.tmp").use { it.toSet() }
            assertEquals(emptySet(), after - before)
        }
}
