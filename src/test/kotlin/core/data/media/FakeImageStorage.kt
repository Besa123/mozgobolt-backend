/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.media

import com.mozgobolt.core.domain.media.ImageStorage
import com.mozgobolt.core.domain.media.validateImageStorageKey

class FakeImageStorage : ImageStorage {
    val stored = mutableMapOf<String, ByteArray>()
    val deletedKeys = mutableListOf<String>()
    var failNextStore: Boolean = false
    var failNextRead: Boolean = false

    override suspend fun store(
        key: String,
        bytes: ByteArray,
    ) {
        validateImageStorageKey(key)
        if (failNextStore) {
            failNextStore = false
            throw SimulatedStorageFailure()
        }
        stored[key] = bytes.copyOf()
    }

    override suspend fun read(key: String): ByteArray? {
        validateImageStorageKey(key)
        if (failNextRead) {
            failNextRead = false
            throw SimulatedStorageFailure()
        }
        return stored[key]?.copyOf()
    }

    override suspend fun deleteKeys(keys: List<String>): Set<String> {
        keys.forEach(::validateImageStorageKey)
        deletedKeys += keys
        keys.forEach { stored.remove(it) }
        return emptySet()
    }

    override suspend fun deleteBestEffort(keys: List<String>) {
        keys.forEach(::validateImageStorageKey)
        deleteKeys(keys)
    }

    class SimulatedStorageFailure : RuntimeException("storage backend unreachable")
}
