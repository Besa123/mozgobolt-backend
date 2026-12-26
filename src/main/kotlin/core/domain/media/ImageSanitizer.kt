/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.domain.media

import com.mozgobolt.core.domain.AppResult
import java.nio.file.Path

/** A bounded, re-encoded image ready for safe storage and delivery. */
data class SanitizedImage(
    /** Re-encoded image bytes. */
    val bytes: ByteArray,
    /** Width of the sanitized image in pixels. */
    val width: Int,
    /** Height of the sanitized image in pixels. */
    val height: Int,
    /** MIME type of the sanitized image bytes. */
    val contentType: String,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SanitizedImage) return false
        return bytes.contentEquals(other.bytes) &&
            width == other.width &&
            height == other.height &&
            contentType == other.contentType
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + contentType.hashCode()
        return result
    }
}

/** Expected failures returned by image sanitization. */
enum class ImageSanitizationError {
    /** The supplied image format is not supported. */
    UNSUPPORTED_FORMAT,

    /** The image bytes could not be decoded. */
    CORRUPT,

    /** The decoded image exceeds a configured size limit. */
    DIMENSIONS_TOO_LARGE,
}

/** Validates image content and re-encodes accepted images into a bounded format. */
interface ImageSanitizer {
    /** Sanitizes [file] or returns an expected validation error. */
    suspend fun sanitize(file: Path): AppResult<SanitizedImage, ImageSanitizationError>
}
