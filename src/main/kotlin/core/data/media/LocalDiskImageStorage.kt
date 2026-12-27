/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.media

import com.mozgobolt.core.domain.media.ImageStorage
import com.mozgobolt.core.domain.media.validateImageStorageKey
import com.mozgobolt.core.utility.functions.bracket
import com.mozgobolt.core.utility.functions.runSuspendCatching
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

private val logger = KotlinLogging.logger {}
private val OWNER_ONLY_DIR_PERMISSIONS = PosixFilePermissions.fromString("rwx------")
private val OWNER_ONLY_FILE_PERMISSIONS = PosixFilePermissions.fromString("rw-------")

class LocalDiskImageStorage(
    rootDirectory: String,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ImageStorage {
    private val root: Path

    init {
        @Suppress("PathTraversal") // Root directory is operator-supplied configuration, normalized before use.
        val created = Files.createDirectories(Path.of(rootDirectory).toAbsolutePath().normalize())
        applyPosixPermissionsBestEffort(created, OWNER_ONLY_DIR_PERMISSIONS)
        root = created.toRealPath()
    }

    override suspend fun store(
        key: String,
        bytes: ByteArray,
    ) {
        val target = resolveWithinRoot(key)
        withContext(ioDispatcher) {
            val createdParent = Files.createDirectories(target.parent)
            applyPosixPermissionsBestEffort(createdParent, OWNER_ONLY_DIR_PERMISSIONS)
            check(createdParent.toRealPath().startsWith(root)) { "Resolved storage parent escaped the storage root" }
            check(!Files.isSymbolicLink(target)) { "Refusing to overwrite symbolic link in image storage" }
            bracket(
                acquire = { Files.createTempFile(root, "upload-", ".tmp") },
                release = { tempFile -> Files.deleteIfExists(tempFile) },
            ) { tempFile ->
                applyPosixPermissionsBestEffort(tempFile, OWNER_ONLY_FILE_PERMISSIONS)
                Files.write(tempFile, bytes)
                Files.move(tempFile, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    private fun applyPosixPermissionsBestEffort(
        path: Path,
        permissions: Set<PosixFilePermission>,
    ) {
        try {
            Files.setPosixFilePermissions(path, permissions)
        } catch (_: UnsupportedOperationException) {
            // Non-POSIX filesystems (e.g., Windows) do not support POSIX permission bits.
        } catch (ex: IOException) {
            logger.debug(ex) { "Could not set POSIX permissions on $path" }
        }
    }

    override suspend fun read(key: String): ByteArray? {
        val target = resolveWithinRoot(key)
        return withContext(ioDispatcher) {
            try {
                val realTarget = target.toRealPath(LinkOption.NOFOLLOW_LINKS)
                check(realTarget.startsWith(root)) { "Resolved storage path escaped the storage root" }
                check(Files.isRegularFile(realTarget, LinkOption.NOFOLLOW_LINKS)) {
                    "Refusing to read non-regular file in image storage"
                }
                Files.newInputStream(realTarget, LinkOption.NOFOLLOW_LINKS).use { it.readAllBytes() }
            } catch (e: NoSuchFileException) {
                logger.debug(e) { "No image for key=$key — treating as absent" }
                null
            }
        }
    }

    // Each key's delete is fully independent (its own file, its own try/catch, its own log line
    // on failure) — no shared state or ordering between them, so they run concurrently rather
    // than paying for N sequential IO round-trips.
    override suspend fun deleteKeys(keys: List<String>): Set<String> {
        keys.forEach(::validateImageStorageKey)
        if (keys.isEmpty()) return emptySet()

        return coroutineScope {
            keys
                .map { key -> async { deleteOneOrNullFailedKey(key) } }
                .awaitAll()
                .filterNotNullTo(HashSet())
        }
    }

    override suspend fun deleteBestEffort(keys: List<String>) {
        keys.forEach(::validateImageStorageKey)
        if (keys.isEmpty()) return
        runSuspendCatching {
            deleteKeys(keys)
        }.onError { error ->
            logger.warn(error) { "Local disk image-object cleanup failed; requested objects may remain" }
        }
    }

    @Suppress("RedundantSuspendModifier") // Detekt K1 does not resolve withContext(ioDispatcher).
    private suspend fun deleteOneOrNullFailedKey(key: String): String? =
        withContext(ioDispatcher) {
            val target = resolveWithinRoot(key)
            val parent = target.parent
            val isParentEscapingRoot =
                parent != null &&
                    Files.exists(parent, LinkOption.NOFOLLOW_LINKS) &&
                    !parent.toRealPath().startsWith(root)
            if (isParentEscapingRoot || Files.isSymbolicLink(target)) {
                logger.warn { "Refusing to remove unsafe or symlinked image path for key=$key" }
                return@withContext key
            }
            runSuspendCatching {
                Files.deleteIfExists(target)
            }.fold(
                onSuccess = { null },
                onError = { error ->
                    logger.warn(error) { "Failed to remove orphaned image file for key=$key — leaving it in place" }
                    key
                },
            )
        }

    @Suppress("PathTraversal") // Key is validated by validateImageStorageKey and checked against root.
    private fun resolveWithinRoot(key: String): Path {
        validateImageStorageKey(key)
        val resolved = root.resolve(key).normalize()
        check(resolved.startsWith(root)) { "Resolved storage path escaped the storage root" }
        return resolved
    }
}
