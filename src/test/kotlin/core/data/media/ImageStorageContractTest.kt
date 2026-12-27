/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.media

import com.mozgobolt.core.domain.media.ImageStorage
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Shared Design-by-Contract LSP suite verifying every [ImageStorage] implementation honors the same port contract. */
abstract class ImageStorageContractTest {
    protected abstract fun createStorage(): ImageStorage

    @Test
    fun `store and read round-trip bytes with defensive copy isolation`() =
        runBlocking {
            val storage = createStorage()
            val key = "vehicles/${UUID.randomUUID()}"
            val original = byteArrayOf(1, 2, 3, 4)
            val input = original.copyOf()

            storage.store(key, input)
            input[0] = 99

            val readBack = storage.read(key)
            assertContentEquals(original, readBack)

            readBack?.set(1, 88)
            assertContentEquals(original, storage.read(key))
        }

    @Test
    fun `reading a missing key returns null and overwriting replaces previous bytes`() =
        runBlocking {
            val storage = createStorage()
            val key = "vehicles/${UUID.randomUUID()}"

            assertNull(storage.read(key))

            storage.store(key, byteArrayOf(10, 20))
            storage.store(key, byteArrayOf(30, 40, 50))

            assertContentEquals(byteArrayOf(30, 40, 50), storage.read(key))
        }

    @Test
    fun `deleteKeys removes stored keys, tolerates missing keys, and handles empty lists`() =
        runBlocking {
            val storage = createStorage()
            val existingKey = "vehicles/${UUID.randomUUID()}"
            val missingKey = "vehicles/${UUID.randomUUID()}"
            storage.store(existingKey, byteArrayOf(5, 6))

            assertTrue(storage.deleteKeys(emptyList()).isEmpty())
            val failed = storage.deleteKeys(listOf(existingKey, missingKey))

            assertEquals(emptySet(), failed)
            assertNull(storage.read(existingKey))
        }

    @Test
    fun `unsafe keys are rejected consistently across store, read, deleteKeys, and deleteBestEffort`() {
        runBlocking {
            val storage = createStorage()

            assertFailsWith<IllegalArgumentException> { storage.store("../escape", byteArrayOf(1)) }
            assertFailsWith<IllegalArgumentException> { storage.read("../escape") }
            assertFailsWith<IllegalArgumentException> { storage.deleteKeys(listOf("../escape")) }
            assertFailsWith<IllegalArgumentException> { storage.deleteBestEffort(listOf("../escape")) }
        }
    }
}

class LocalDiskImageStorageContractTest : ImageStorageContractTest() {
    override fun createStorage(): ImageStorage =
        LocalDiskImageStorage(Files.createTempDirectory("image-storage-contract").toString())
}

class FakeImageStorageContractTest : ImageStorageContractTest() {
    override fun createStorage(): ImageStorage = FakeImageStorage()
}
