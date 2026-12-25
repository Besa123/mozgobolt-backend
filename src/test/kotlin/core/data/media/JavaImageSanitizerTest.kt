/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.media

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.media.ImageSanitizationError
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.RuntimeCapacityConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.CRC32
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.TimeSource

class JavaImageSanitizerTest {
    private fun config(
        maxImageDimensionPixels: Int = 2048,
        maxImagePixelCount: Long = 16_000_000L,
    ) = AppConfig.Media(
        localStorageDirectory = "unused",
        maxImageDimensionPixels = maxImageDimensionPixels,
        maxImagePixelCount = maxImagePixelCount,
        jpegQuality = 0.85f,
    )

    private suspend fun <T> withTempFile(
        bytes: ByteArray,
        block: suspend (Path) -> T,
    ): T {
        val file = Files.createTempFile("image-sanitizer-test-", ".tmp")
        return try {
            Files.write(file, bytes)
            block(file)
        } finally {
            Files.deleteIfExists(file)
        }
    }

    private fun pngHeaderOnly(
        width: Int,
        height: Int,
    ): ByteArray {
        val signature = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val ihdrPayload =
            ByteBuffer
                .allocate(17)
                .apply {
                    put("IHDR".toByteArray(StandardCharsets.US_ASCII))
                    putInt(width)
                    putInt(height)
                    put(8)
                    put(2)
                    put(0)
                    put(0)
                    put(0)
                }.array()
        val crc = CRC32().apply { update(ihdrPayload) }.value.toInt()
        val iend = byteArrayOf(0, 0, 0, 0, 0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte())
        return ByteBuffer
            .allocate(signature.size + 4 + ihdrPayload.size + 4 + iend.size)
            .apply {
                put(signature)
                putInt(13)
                put(ihdrPayload)
                putInt(crc)
                put(iend)
            }.array()
    }

    private fun imageIoTempFilesSnapshot(): Set<Path> {
        val tempDir = Path.of(System.getProperty("java.io.tmpdir"))
        return Files.newDirectoryStream(tempDir, "imageio*.tmp").use { stream ->
            stream.toSet()
        }
    }

    private fun encodedImage(
        format: String,
        width: Int,
        height: Int,
        type: Int = BufferedImage.TYPE_INT_RGB,
    ): ByteArray {
        val image = BufferedImage(width, height, type)
        val graphics = image.createGraphics()
        graphics.color = Color.RED
        graphics.fillRect(0, 0, width, height)
        graphics.dispose()
        val output = ByteArrayOutputStream()
        ImageIO.write(image, format, output)
        return output.toByteArray()
    }

    @Test
    fun `a valid JPEG is accepted and re-encoded as JPEG`() {
        runBlocking {
            val sanitizer = JavaImageSanitizer(config())

            val result = withTempFile(encodedImage("jpg", 100, 50)) { file -> sanitizer.sanitize(file) }

            val sanitized = (result as? AppResult.Success)?.data ?: fail("expected success but got $result")
            assertEquals("image/jpeg", sanitized.contentType)
            assertEquals(100, sanitized.width)
            assertEquals(50, sanitized.height)
            assertTrue(sanitized.bytes.isNotEmpty())
        }
    }

    @Test
    fun `a valid PNG is accepted and re-encoded as JPEG`() {
        runBlocking {
            val sanitizer = JavaImageSanitizer(config())

            val result = withTempFile(encodedImage("png", 60, 40)) { file -> sanitizer.sanitize(file) }

            val sanitized = (result as? AppResult.Success)?.data ?: fail("expected success but got $result")
            assertEquals("image/jpeg", sanitized.contentType)
        }
    }

    @Test
    fun `an image larger than the configured max dimension is downscaled proportionally`() {
        runBlocking {
            val sanitizer = JavaImageSanitizer(config(maxImageDimensionPixels = 50))

            val result = withTempFile(encodedImage("png", 200, 100)) { file -> sanitizer.sanitize(file) }

            val sanitized = (result as? AppResult.Success)?.data ?: fail("expected success but got $result")
            assertEquals(50, sanitized.width)
            assertEquals(25, sanitized.height)
        }
    }

    @Test
    fun `an image within the max dimension is never upscaled`() {
        runBlocking {
            val sanitizer = JavaImageSanitizer(config(maxImageDimensionPixels = 2048))

            val result = withTempFile(encodedImage("png", 20, 10)) { file -> sanitizer.sanitize(file) }

            val sanitized = (result as? AppResult.Success)?.data ?: fail("expected success but got $result")
            assertEquals(20, sanitized.width)
            assertEquals(10, sanitized.height)
        }
    }

    @Test
    fun `an image exceeding the pixel budget is rejected before decoding`() {
        runBlocking {
            // 20x20 = 400 pixels, comfortably over a budget of 100 — this only works as a cheap unit
            // test because the rejection happens from the header alone, before any full decode.
            val sanitizer = JavaImageSanitizer(config(maxImagePixelCount = 100))

            val result = withTempFile(encodedImage("png", 20, 20)) { file -> sanitizer.sanitize(file) }

            assertEquals(AppResult.Error(ImageSanitizationError.DIMENSIONS_TOO_LARGE), result)
        }
    }

    @Test
    fun `an image header exceeding the default 16M pixel cap is rejected before decoding the raster`() {
        runBlocking {
            val sanitizer = JavaImageSanitizer(AppConfig.Media())

            val overLimit =
                withTempFile(pngHeaderOnly(width = 4001, height = 4000)) { file -> sanitizer.sanitize(file) }
            val atLimit =
                withTempFile(pngHeaderOnly(width = 4000, height = 4000)) { file -> sanitizer.sanitize(file) }

            assertEquals(AppResult.Error(ImageSanitizationError.DIMENSIONS_TOO_LARGE), overLimit)
            assertEquals(AppResult.Error(ImageSanitizationError.CORRUPT), atLimit)
        }
    }

    @Test
    fun `non-image bytes are rejected as unsupported format, not a crash`() {
        runBlocking {
            val sanitizer = JavaImageSanitizer(config())

            val result = withTempFile("definitely not an image".toByteArray()) { file -> sanitizer.sanitize(file) }

            assertEquals(AppResult.Error(ImageSanitizationError.UNSUPPORTED_FORMAT), result)
        }
    }

    @Test
    fun `a truncated image file is rejected as corrupt, not a crash`() {
        runBlocking {
            val sanitizer = JavaImageSanitizer(config())
            val validBytes = encodedImage("jpg", 50, 50)

            val result = withTempFile(validBytes.copyOf(40)) { file -> sanitizer.sanitize(file) }

            assertTrue(result is AppResult.Error)
        }
    }

    @Test
    fun `the reported width and height always match what was actually encoded, for an awkward aspect ratio`() {
        runBlocking {
            val sanitizer = JavaImageSanitizer(config(maxImageDimensionPixels = 777))

            val result = withTempFile(encodedImage("png", 1000, 333)) { file -> sanitizer.sanitize(file) }

            val sanitized = (result as? AppResult.Success)?.data ?: fail("expected success but got $result")
            val actual = ImageIO.read(ByteArrayInputStream(sanitized.bytes))
            assertEquals(actual.width, sanitized.width, "reported width must match the actual encoded image")
            assertEquals(actual.height, sanitized.height, "reported height must match the actual encoded image")
        }
    }

    @Test
    fun `a transparent PNG is flattened onto an opaque background without error`() {
        runBlocking {
            val sanitizer = JavaImageSanitizer(config())
            val image = BufferedImage(30, 30, BufferedImage.TYPE_INT_ARGB)
            val graphics = image.createGraphics()
            graphics.color = Color.RED
            graphics.fillRect(0, 0, 15, 30)
            graphics.dispose()
            val input = ByteArrayOutputStream()
            ImageIO.write(image, "png", input)

            val result = withTempFile(input.toByteArray()) { file -> sanitizer.sanitize(file) }

            val sanitized = (result as? AppResult.Success)?.data ?: fail("expected success but got $result")
            val decoded = ImageIO.read(ByteArrayInputStream(sanitized.bytes))
            val whitePixel = Color(decoded.getRGB(25, 15))
            assertTrue(whitePixel.red > 240)
            assertTrue(whitePixel.green > 240)
            assertTrue(whitePixel.blue > 240)
        }
    }

    @Test
    fun `sanitizing valid JPEG and PNG files creates zero imageio temp files`() {
        runBlocking {
            val sanitizer = JavaImageSanitizer(config())
            val jpegBytes = encodedImage("jpg", 80, 60)
            val pngBytes = encodedImage("png", 60, 40)
            val before = imageIoTempFilesSnapshot()
            val previousUseCache = ImageIO.getUseCache()
            val previousCacheDir = ImageIO.getCacheDirectory()
            val sentinelCacheDir = Files.createTempDirectory("imageio-sentinel-cache-")
            ImageIO.setUseCache(true)
            ImageIO.setCacheDirectory(sentinelCacheDir.toFile())
            Files.delete(sentinelCacheDir)

            try {
                val jpegResult = withTempFile(jpegBytes) { file -> sanitizer.sanitize(file) }
                val pngResult = withTempFile(pngBytes) { file -> sanitizer.sanitize(file) }

                assertTrue(jpegResult is AppResult.Success, "expected JPEG success but got $jpegResult")
                assertTrue(pngResult is AppResult.Success, "expected PNG success but got $pngResult")
                assertEquals(emptySet(), imageIoTempFilesSnapshot() - before)
            } finally {
                ImageIO.setUseCache(previousUseCache)
                ImageIO.setCacheDirectory(previousCacheDir?.takeIf { dir -> dir.isDirectory })
                Files.deleteIfExists(sentinelCacheDir)
            }
        }
    }

    @Test
    fun `a non-regular path or zero-dimension header is rejected as corrupt`() {
        runBlocking {
            val sanitizer = JavaImageSanitizer(config())
            val directory = Files.createTempDirectory("image-sanitizer-dir-")

            try {
                val dirResult = sanitizer.sanitize(directory)
                val missingResult = sanitizer.sanitize(directory.resolve("missing.png"))
                val zeroWidthResult =
                    withTempFile(pngHeaderOnly(width = 0, height = 10)) { file ->
                        sanitizer.sanitize(file)
                    }

                assertEquals(AppResult.Error(ImageSanitizationError.CORRUPT), dirResult)
                assertEquals(AppResult.Error(ImageSanitizationError.CORRUPT), missingResult)
                assertEquals(AppResult.Error(ImageSanitizationError.CORRUPT), zeroWidthResult)
            } finally {
                Files.deleteIfExists(directory)
            }
        }
    }

    @Test
    fun `a valid image on a non-default NIO filesystem uses memory-cached input and succeeds`() {
        runBlocking {
            val sanitizer = JavaImageSanitizer(config())
            val pngBytes = encodedImage("png", 40, 30)
            val tempDir = Files.createTempDirectory("image-sanitizer-zip-")
            val zipPath = tempDir.resolve("images.zip")
            val zipUri = URI.create("jar:${zipPath.toUri()}")
            val before = imageIoTempFilesSnapshot()

            try {
                val result =
                    FileSystems.newFileSystem(zipUri, mapOf("create" to "true")).use { zipFs ->
                        val entry = zipFs.getPath("/sample.png")
                        Files.write(entry, pngBytes)
                        sanitizer.sanitize(entry)
                    }

                val sanitized = (result as? AppResult.Success)?.data ?: fail("expected success but got $result")
                assertEquals(40, sanitized.width)
                assertEquals(30, sanitized.height)
                assertEquals(emptySet(), imageIoTempFilesSnapshot() - before)
            } finally {
                Files.deleteIfExists(zipPath)
                Files.deleteIfExists(tempDir)
            }
        }
    }

    @Test
    fun `a single-axis dimension bomb within pixel budget is rejected before decoding`() {
        runBlocking {
            val sanitizer = JavaImageSanitizer(config(maxImagePixelCount = 16_000_000L))

            val result = withTempFile(pngHeaderOnly(width = 1, height = 20_000)) { file -> sanitizer.sanitize(file) }

            assertEquals(AppResult.Error(ImageSanitizationError.DIMENSIONS_TOO_LARGE), result)
        }
    }

    @Test
    fun `an opaque grayscale image normalizes cleanly to sRGB JPEG`() {
        runBlocking {
            val sanitizer = JavaImageSanitizer(config())
            val grayBytes = encodedImage("png", 40, 30, type = BufferedImage.TYPE_BYTE_GRAY)

            val result = withTempFile(grayBytes) { file -> sanitizer.sanitize(file) }

            val sanitized = (result as? AppResult.Success)?.data ?: fail("expected success but got $result")
            assertEquals("image/jpeg", sanitized.contentType)
            val decoded = ImageIO.read(ByteArrayInputStream(sanitized.bytes))
            assertEquals(40, decoded.width)
            assertEquals(30, decoded.height)
        }
    }

    @Test
    fun `an indexed-color and 16-bit grayscale PNG normalize cleanly to sRGB JPEG`() {
        runBlocking {
            val sanitizer = JavaImageSanitizer(config())
            val indexedBytes = encodedImage("png", 36, 24, type = BufferedImage.TYPE_BYTE_INDEXED)
            val ushortGrayBytes = encodedImage("png", 36, 24, type = BufferedImage.TYPE_USHORT_GRAY)

            val indexedResult = withTempFile(indexedBytes) { file -> sanitizer.sanitize(file) }
            val ushortGrayResult = withTempFile(ushortGrayBytes) { file -> sanitizer.sanitize(file) }

            val indexedSanitized =
                (indexedResult as? AppResult.Success)?.data ?: fail("expected indexed success, got $indexedResult")
            val ushortGraySanitized =
                (ushortGrayResult as? AppResult.Success)?.data
                    ?: fail("expected ushort-gray success, got $ushortGrayResult")
            assertEquals("image/jpeg", indexedSanitized.contentType)
            assertEquals(36, indexedSanitized.width)
            assertEquals(24, indexedSanitized.height)
            assertEquals("image/jpeg", ushortGraySanitized.contentType)
            assertEquals(36, ushortGraySanitized.width)
            assertEquals(24, ushortGraySanitized.height)
        }
    }

    @Test
    fun `corrupt PNG with valid IHDR dimensions returns CORRUPT without throwing`() {
        runBlocking {
            val sanitizer = JavaImageSanitizer(config())

            val result = withTempFile(pngHeaderOnly(width = 100, height = 100)) { file -> sanitizer.sanitize(file) }

            assertEquals(AppResult.Error(ImageSanitizationError.CORRUPT), result)
        }
    }

    @Test
    fun `PNG text metadata is stripped from sanitized JPEG output`() {
        runBlocking {
            val sanitizer = JavaImageSanitizer(config())
            val pngBytes = encodedImage("png", 32, 32)
            val marker = "SENSITIVE_EXIF_COMMENT_PAYLOAD".toByteArray(StandardCharsets.US_ASCII)
            val pngWithText = injectPngTextChunk(pngBytes, "Comment", marker)

            val result = withTempFile(pngWithText) { file -> sanitizer.sanitize(file) }

            val sanitized = (result as? AppResult.Success)?.data ?: fail("expected success but got $result")
            val outputText = sanitized.bytes.toString(StandardCharsets.ISO_8859_1)
            assertTrue(!outputText.contains("SENSITIVE_EXIF_COMMENT_PAYLOAD"))
        }
    }

    private fun injectPngTextChunk(
        pngBytes: ByteArray,
        keyword: String,
        valueBytes: ByteArray,
    ): ByteArray {
        val iendOffset = pngBytes.size - 12
        val payload = keyword.toByteArray(StandardCharsets.US_ASCII) + byteArrayOf(0) + valueBytes
        val typeAndPayload = "tEXt".toByteArray(StandardCharsets.US_ASCII) + payload
        val crc = CRC32().apply { update(typeAndPayload) }.value.toInt()
        return ByteBuffer
            .allocate(pngBytes.size + 12 + payload.size)
            .apply {
                put(pngBytes, 0, iendOffset)
                putInt(payload.size)
                put(typeAndPayload)
                putInt(crc)
                put(pngBytes, iendOffset, 12)
            }.array()
    }

    @Test
    fun `measures full resolution image sanitization at bounded concurrency`() {
        runBlocking {
            val input = encodedImage("jpg", 4096, 3072)
            val defaultConcurrency = RuntimeCapacityConfig.DEFAULT_CPU_BOUND_CONCURRENCY

            withTempFile(input) { inputFile ->
                listOf(2, defaultConcurrency).distinct().forEach { concurrency ->
                    val sanitizer =
                        JavaImageSanitizer(
                            config(),
                            Dispatchers.Default.limitedParallelism(concurrency),
                        )
                    val samples =
                        (1..3)
                            .map {
                                val started = TimeSource.Monotonic.markNow()
                                val results =
                                    coroutineScope {
                                        (1..4).map { async { sanitizer.sanitize(inputFile) } }.awaitAll()
                                    }
                                results.forEach { result ->
                                    val sanitized =
                                        (result as? AppResult.Success)?.data
                                            ?: fail("expected sanitized image but got $result")
                                    assertEquals(2048, sanitized.width)
                                    assertEquals(1536, sanitized.height)
                                }
                                started.elapsedNow()
                            }.sorted()

                    println(
                        "MEDIA_PERF workload=4k-jpeg batch_size=4 concurrency=$concurrency samples=${samples.size} " +
                            "p50_ms=${samples[samples.size / 2].inWholeMilliseconds} " +
                            "p95_ms=${samples.last().inWholeMilliseconds}",
                    )
                }
            }
        }
    }
}
