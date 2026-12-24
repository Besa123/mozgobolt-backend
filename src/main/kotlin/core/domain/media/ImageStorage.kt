/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.domain.media

/** Maximum accepted length for an image storage key. */
const val IMAGE_STORAGE_KEY_MAX_LENGTH = 128

/** Thrown when the backing object storage service is unreachable, timed out, or circuit-broken. */
class ImageStorageUnavailableException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/** Validates that [key] is a safe, bounded, relative storage key without traversal segments. */
fun validateImageStorageKey(key: String) {
    require(key.length <= IMAGE_STORAGE_KEY_MAX_LENGTH && key.isSafeStorageKey()) {
        "Refusing to resolve an unsafe storage key"
    }
}

private fun String.isSafeStorageKey(): Boolean =
    isNotEmpty() &&
        split('/').all { segment ->
            segment.isNotEmpty() && segment.all(Char::isSafeStorageKeyCharacter)
        }

private fun Char.isSafeStorageKeyCharacter(): Boolean =
    this in 'a'..'z' ||
        this in 'A'..'Z' ||
        this in '0'..'9' ||
        this == '_' ||
        this == '-'

/** Stores private image bytes under application-generated storage keys. */
interface ImageStorage {
    /** Stores [bytes] under [key], replacing any existing object with that key. */
    suspend fun store(
        key: String,
        bytes: ByteArray,
    )

    /** Reads the object at [key], or returns `null` when it does not exist. */
    suspend fun read(key: String): ByteArray?

    /**
     * Deletes [keys] from storage and returns the subset of keys that failed to delete.
     * Throws on total transport, timeout, or circuit-breaker failure so callers can retry.
     */
    suspend fun deleteKeys(keys: List<String>): Set<String>

    /** Attempts to delete each supplied key without failing the caller on cleanup errors. */
    suspend fun deleteBestEffort(keys: List<String>)
}
