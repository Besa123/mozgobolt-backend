/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.utility.functions.bracketSuspend
import com.mozgobolt.core.utility.functions.runSuspendWithCleanup
import com.mozgobolt.core.utility.functions.runWithCleanup
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.server.request.contentLength
import io.ktor.server.request.receive
import io.ktor.server.request.receiveMultipart
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}

private const val UPLOAD_READ_CHUNK_SIZE = 8192
private val CLEANUP_TIMEOUT = 2.seconds
private const val UPLOAD_TEMP_FILE_PREFIX = "mozgobolt-upload-"
private const val UPLOAD_TEMP_FILE_SUFFIX = ".tmp"
private const val OWNER_READ_WRITE_PERMISSIONS = "rw-------"

inline fun <reified T : ValidatedRequest> Route.validatedPost(
    path: String,
    limit: BodyLimit = BodyLimit.MEDIUM,
    timeout: RequestTimeout = RequestTimeout.STANDARD,
    crossinline handler: suspend RoutingContext.(T) -> Unit,
) {
    withRequestBodyLimit(path, HttpMethod.Post, limit) {
        withTimeout(timeout.duration) {
            if (exceedsLimit(limit)) return@withTimeout
            val request = call.receive<T>()
            handler(request)
        }
    }
}

inline fun <reified T : ValidatedRequest> Route.validatedPut(
    path: String,
    limit: BodyLimit = BodyLimit.MEDIUM,
    timeout: RequestTimeout = RequestTimeout.STANDARD,
    crossinline handler: suspend RoutingContext.(T) -> Unit,
) {
    withRequestBodyLimit(path, HttpMethod.Put, limit) {
        withTimeout(timeout.duration) {
            if (exceedsLimit(limit)) return@withTimeout
            val request = call.receive<T>()
            handler(request)
        }
    }
}

inline fun <reified T : ValidatedRequest> Route.validatedPatch(
    path: String,
    limit: BodyLimit = BodyLimit.MEDIUM,
    timeout: RequestTimeout = RequestTimeout.STANDARD,
    crossinline handler: suspend RoutingContext.(T) -> Unit,
) {
    withRequestBodyLimit(path, HttpMethod.Patch, limit) {
        withTimeout(timeout.duration) {
            if (exceedsLimit(limit)) return@withTimeout
            val request = call.receive<T>()
            handler(request)
        }
    }
}

fun Route.limitedPost(
    path: String,
    limit: BodyLimit = BodyLimit.TINY,
    timeout: RequestTimeout = RequestTimeout.STANDARD,
    body: suspend RoutingContext.() -> Unit,
) {
    withRequestBodyLimit(path, HttpMethod.Post, limit) {
        if (exceedsLimit(limit)) return@withRequestBodyLimit
        withTimeout(timeout.duration) { body() }
    }
}

fun Route.limitedDelete(
    path: String,
    limit: BodyLimit = BodyLimit.TINY,
    timeout: RequestTimeout = RequestTimeout.FAST,
    body: suspend RoutingContext.() -> Unit,
) {
    withRequestBodyLimit(path, HttpMethod.Delete, limit) {
        if (exceedsLimit(limit)) return@withRequestBodyLimit
        withTimeout(timeout.duration) { body() }
    }
}

suspend fun RoutingContext.exceedsLimit(limit: BodyLimit): Boolean {
    val contentLength = call.request.contentLength()
    if (contentLength != null && contentLength > limit.bytes) {
        call.respondPayloadTooLarge()
        return true
    }
    return false
}

fun Route.limitedFileUploadPost(
    path: String,
    limit: BodyLimit,
    timeout: RequestTimeout = RequestTimeout.UPLOAD,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    preCheck: (suspend RoutingContext.() -> Boolean)? = null,
    body: suspend RoutingContext.(file: Path) -> Unit,
) {
    withRequestBodyLimit(path, HttpMethod.Post, limit) {
        if (exceedsLimit(limit)) return@withRequestBodyLimit
        withTimeout(timeout.duration) {
            if (preCheck != null && !preCheck()) return@withTimeout
            handleFileUpload(limit, ioDispatcher, body)
        }
    }
}

fun Route.limitedFileUploadPut(
    path: String,
    limit: BodyLimit,
    timeout: RequestTimeout = RequestTimeout.UPLOAD,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    preCheck: (suspend RoutingContext.() -> Boolean)? = null,
    body: suspend RoutingContext.(file: Path) -> Unit,
) {
    withRequestBodyLimit(path, HttpMethod.Put, limit) {
        if (exceedsLimit(limit)) return@withRequestBodyLimit
        withTimeout(timeout.duration) {
            if (preCheck != null && !preCheck()) return@withTimeout
            handleFileUpload(limit, ioDispatcher, body)
        }
    }
}

private suspend fun RoutingContext.handleFileUpload(
    limit: BodyLimit,
    ioDispatcher: CoroutineDispatcher,
    body: suspend RoutingContext.(file: Path) -> Unit,
) {
    val state = MultipartUploadState(limit.bytes, ioDispatcher)
    runSuspendWithCleanup(
        cleanupTimeout = CLEANUP_TIMEOUT,
        onCleanupTimeout = { logger.warn { "Timed out deleting temporary upload files after $CLEANUP_TIMEOUT" } },
        cleanup = { withContext(ioDispatcher) { state.cleanupTempFiles() } },
    ) {
        when (val result = receiveSingleFilePart(state)) {
            is FilePartResult.Ok -> {
                body(result.file)
            }

            FilePartResult.TooLarge -> {
                call.respondPayloadTooLarge()
            }

            FilePartResult.Missing -> {
                call.respondProblem(status = HttpStatusCode.BadRequest, code = "MISSING_FILE")
            }

            FilePartResult.Multiple -> {
                call.respondProblem(status = HttpStatusCode.BadRequest, code = "MULTIPLE_FILES")
            }
        }
    }
}

private sealed interface FilePartResult {
    data class Ok(
        val file: Path,
    ) : FilePartResult

    data object TooLarge : FilePartResult

    data object Missing : FilePartResult

    data object Multiple : FilePartResult
}

private class MultipartUploadState(
    private val limitBytes: Long,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private val tempFiles = mutableListOf<Path>()
    var result: FilePartResult = FilePartResult.Missing
        private set
    private var totalRead = 0L

    suspend fun accept(part: PartData) {
        if (result is FilePartResult.TooLarge) return
        when (part) {
            is PartData.FormItem -> acceptFormItem(part)
            is PartData.FileItem -> acceptFileItem(part)
            is PartData.BinaryItem, is PartData.BinaryChannelItem -> Unit
        }
    }

    fun cleanupTempFiles() {
        tempFiles.forEach { file ->
            try {
                Files.deleteIfExists(file)
            } catch (e: IOException) {
                logger.warn(e) { "Failed to delete temporary upload file" }
            }
        }
    }

    private fun acceptFormItem(part: PartData.FormItem) {
        totalRead += part.value.toByteArray(StandardCharsets.UTF_8).size
        if (totalRead > limitBytes) result = FilePartResult.TooLarge
    }

    private suspend fun acceptFileItem(part: PartData.FileItem) {
        if (result !is FilePartResult.Missing) {
            val drained = countBoundedFilePart(part = part, remaining = limitBytes - totalRead)
            if (drained == null) {
                result = FilePartResult.TooLarge
            } else {
                totalRead += drained
                result = FilePartResult.Multiple
            }
            return
        }

        val tempFile = createTrackedTempFile()
        val written =
            streamBoundedFilePart(
                part = part,
                remaining = limitBytes - totalRead,
                tempFile = tempFile,
                ioDispatcher = ioDispatcher,
            )
        if (written == null) {
            result = FilePartResult.TooLarge
        } else {
            totalRead += written
            result = FilePartResult.Ok(tempFile)
        }
    }

    @Suppress("RedundantSuspendModifier") // ByteReadChannel.readAvailable suspends while draining the part.
    private suspend fun countBoundedFilePart(
        part: PartData.FileItem,
        remaining: Long,
    ): Long? {
        val channel = part.provider()
        val discard = ByteArray(UPLOAD_READ_CHUNK_SIZE)
        var bytesRead = 0L
        var read = channel.readAvailable(discard, 0, discard.size)
        while (read != -1 && bytesRead + read <= remaining) {
            bytesRead += read
            read = channel.readAvailable(discard, 0, discard.size)
        }
        return if (read != -1) null else bytesRead
    }

    @Suppress("RedundantSuspendModifier") // withContext suspends while creating the temp file on ioDispatcher.
    private suspend fun createTrackedTempFile(): Path =
        withContext(ioDispatcher) {
            val file = createRestrictedTempFile()
            tempFiles.add(file)
            file
        }

    private fun createRestrictedTempFile(): Path =
        try {
            Files.createTempFile(
                UPLOAD_TEMP_FILE_PREFIX,
                UPLOAD_TEMP_FILE_SUFFIX,
                PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString(OWNER_READ_WRITE_PERMISSIONS),
                ),
            )
        } catch (_: UnsupportedOperationException) {
            Files.createTempFile(UPLOAD_TEMP_FILE_PREFIX, UPLOAD_TEMP_FILE_SUFFIX)
        }
}

private suspend fun RoutingContext.receiveSingleFilePart(state: MultipartUploadState): FilePartResult {
    call.receiveMultipart().forEachPart { part ->
        runWithCleanup(cleanup = { part.release() }) {
            state.accept(part)
        }
    }

    return state.result
}

@Suppress("RedundantSuspendModifier") // ByteReadChannel.readAvailable and withContext suspend during streaming.
private suspend fun streamBoundedFilePart(
    part: PartData.FileItem,
    remaining: Long,
    tempFile: Path,
    ioDispatcher: CoroutineDispatcher,
): Long? {
    val channel = part.provider()
    val chunk = ByteArray(UPLOAD_READ_CHUNK_SIZE)
    return bracketSuspend(
        acquire = { withContext(ioDispatcher) { Files.newOutputStream(tempFile).buffered() } },
        release = { stream -> withContext(ioDispatcher) { stream.close() } },
        cleanupTimeout = CLEANUP_TIMEOUT,
        onCleanupTimeout = { logger.warn { "Timed out closing temporary upload stream after $CLEANUP_TIMEOUT" } },
    ) { stream ->
        var bytesWritten = 0L
        var read = channel.readAvailable(chunk, 0, chunk.size)
        while (read != -1 && bytesWritten + read <= remaining) {
            withContext(ioDispatcher) { stream.write(chunk, 0, read) }
            bytesWritten += read
            read = channel.readAvailable(chunk, 0, chunk.size)
        }
        if (read != -1) return@bracketSuspend null
        withContext(ioDispatcher) { stream.flush() }
        bytesWritten
    }
}
