/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.media

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.media.ImageSanitizationError
import com.mozgobolt.core.domain.media.ImageSanitizer
import com.mozgobolt.core.domain.media.SanitizedImage
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.utility.functions.bracket
import com.mozgobolt.core.utility.functions.runSyncCatching
import com.mozgobolt.core.utility.functions.runWithCleanup
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import net.coobird.thumbnailator.Thumbnails
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageReader
import javax.imageio.ImageWriteParam
import javax.imageio.stream.FileImageInputStream
import javax.imageio.stream.ImageInputStream
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream
import kotlin.math.roundToInt

private val logger = KotlinLogging.logger {}

private val ALLOWED_FORMATS = setOf("JPEG", "PNG")
private const val MAX_SINGLE_DIMENSION_PIXELS = 16_384

class JavaImageSanitizer(
    private val config: AppConfig.Media,
    private val processingDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ImageSanitizer {
    init {
        require(config.maxImageDimensionPixels > 0) { "maxImageDimensionPixels must be positive" }
        require(config.maxImagePixelCount > 0L) { "maxImagePixelCount must be positive" }
        require(config.jpegQuality.isFinite() && config.jpegQuality > 0.0f && config.jpegQuality <= 1.0f) {
            "jpegQuality must be in (0.0, 1.0]"
        }
    }

    override suspend fun sanitize(file: Path): AppResult<SanitizedImage, ImageSanitizationError> =
        withContext(processingDispatcher) {
            if (!Files.isRegularFile(file)) {
                return@withContext AppResult.Error(ImageSanitizationError.CORRUPT)
            }
            val ioFile =
                try {
                    file.toFile()
                } catch (_: UnsupportedOperationException) {
                    null
                }
            if (ioFile != null) {
                FileImageInputStream(ioFile).use { stream -> sanitizeImageInputStream(stream) }
            } else {
                Files.newInputStream(file).buffered().use { input ->
                    MemoryCacheImageInputStream(input).use { stream -> sanitizeImageInputStream(stream) }
                }
            }
        }

    private suspend fun sanitizeImageInputStream(
        stream: ImageInputStream,
    ): AppResult<SanitizedImage, ImageSanitizationError> =
        openImageReader(stream).flatMap { reader ->
            runWithCleanup(cleanup = reader::dispose) {
                sanitizeWithReader(reader)
            }
        }

    private fun openImageReader(stream: ImageInputStream): AppResult<ImageReader, ImageSanitizationError> {
        var reader: ImageReader? = null
        return runSyncCatching {
            val found =
                ImageIO.getImageReaders(stream).asSequence().firstOrNull()
                    ?: return@runSyncCatching AppResult.Error(ImageSanitizationError.UNSUPPORTED_FORMAT)
            reader = found
            found.setInput(stream, true, true)
            AppResult.Success(found)
        }.fold(
            onSuccess = { result -> result },
            onError = { failure ->
                reader?.dispose()
                logger.debug(failure) { "Failed to open image reader — treating as corrupt" }
                AppResult.Error(ImageSanitizationError.CORRUPT)
            },
        )
    }

    @Suppress("RedundantSuspendModifier") // currentCoroutineContext() is a suspend intrinsic missed by Detekt K1.
    private suspend fun sanitizeWithReader(reader: ImageReader): AppResult<SanitizedImage, ImageSanitizationError> {
        val formatName =
            runSyncCatching { reader.formatName.uppercase() }.fold(
                onSuccess = { name -> name },
                onError = { failure ->
                    logger.debug(failure) { "Failed to read image format name — treating as corrupt" }
                    return AppResult.Error(ImageSanitizationError.CORRUPT)
                },
            )
        if (formatName !in ALLOWED_FORMATS) {
            return AppResult.Error(ImageSanitizationError.UNSUPPORTED_FORMAT)
        }

        return when (val decoded = decodeWithinBudget(reader)) {
            is AppResult.Error -> {
                decoded
            }

            is AppResult.Success -> {
                currentCoroutineContext().ensureActive()
                reencodeSafely(decoded.data)
            }
        }
    }

    private fun reencodeSafely(decoded: BufferedImage): AppResult<SanitizedImage, ImageSanitizationError> =
        runSyncCatching { reencode(decoded) }.fold(
            onSuccess = { sanitized -> AppResult.Success(sanitized) },
            onError = { failure ->
                logger.debug(failure) { "Failed to re-encode image — treating as corrupt" }
                AppResult.Error(ImageSanitizationError.CORRUPT)
            },
        )

    private fun decodeWithinBudget(reader: ImageReader): AppResult<BufferedImage, ImageSanitizationError> {
        val (width, height) =
            runSyncCatching { reader.getWidth(0) to reader.getHeight(0) }.fold(
                onSuccess = { dimensions -> dimensions },
                onError = { failure ->
                    logger.debug(failure) { "Failed to read image dimensions — treating as corrupt" }
                    return AppResult.Error(ImageSanitizationError.CORRUPT)
                },
            )

        return when {
            width <= 0 || height <= 0 -> {
                AppResult.Error(ImageSanitizationError.CORRUPT)
            }

            maxOf(width, height) > MAX_SINGLE_DIMENSION_PIXELS -> {
                AppResult.Error(ImageSanitizationError.DIMENSIONS_TOO_LARGE)
            }

            width.toLong() * height.toLong() > config.maxImagePixelCount -> {
                AppResult.Error(ImageSanitizationError.DIMENSIONS_TOO_LARGE)
            }

            else -> {
                readSubsampled(reader, width, height)
            }
        }
    }

    private fun readSubsampled(
        reader: ImageReader,
        width: Int,
        height: Int,
    ): AppResult<BufferedImage, ImageSanitizationError> =
        runSyncCatching {
            val maxDecodeDimension = config.maxImageDimensionPixels.coerceAtLeast(1).toLong() * 2
            val longestEdge = maxOf(width, height).toLong()
            val sourceSubsampling =
                ((longestEdge + maxDecodeDimension - 1) / maxDecodeDimension)
                    .coerceAtLeast(1)
                    .toInt()
            val readParameters =
                reader.defaultReadParam.apply {
                    setSourceSubsampling(sourceSubsampling, sourceSubsampling, 0, 0)
                }

            reader.read(0, readParameters)
        }.fold(
            onSuccess = { decoded -> AppResult.Success(decoded) },
            onError = { failure ->
                logger.debug(failure) { "Failed to decode image — treating as corrupt" }
                AppResult.Error(ImageSanitizationError.CORRUPT)
            },
        )

    private fun reencode(decoded: BufferedImage): SanitizedImage {
        val longestEdge = maxOf(decoded.width, decoded.height)
        val scale =
            if (longestEdge > config.maxImageDimensionPixels) {
                config.maxImageDimensionPixels.toDouble() / longestEdge
            } else {
                1.0
            }
        val targetWidth = (decoded.width * scale).roundToInt().coerceAtLeast(1)
        val targetHeight = (decoded.height * scale).roundToInt().coerceAtLeast(1)

        return runWithCleanup(cleanup = decoded::flush) {
            bracket(
                acquire = {
                    Thumbnails
                        .of(decoded)
                        .size(targetWidth, targetHeight)
                        .asBufferedImage()
                },
                release = { resized -> if (resized !== decoded) resized.flush() },
            ) { resized ->
                if (resized !== decoded) decoded.flush()
                encodeNormalizedImage(resized)
            }
        }
    }

    private fun encodeNormalizedImage(resized: BufferedImage): SanitizedImage =
        bracket(
            acquire = { flattenToOpaqueRgb(resized) },
            release = { normalized -> if (normalized !== resized) normalized.flush() },
        ) { normalized ->
            SanitizedImage(
                bytes = encodeAsJpeg(normalized, config.jpegQuality),
                width = normalized.width,
                height = normalized.height,
                contentType = "image/jpeg",
            )
        }

    private fun encodeAsJpeg(
        image: BufferedImage,
        quality: Float,
    ): ByteArray {
        val output = ByteArrayOutputStream()
        bracket(
            acquire = { ImageIO.getImageWritersByFormatName("jpg").next() },
            release = { writer -> writer.dispose() },
        ) { writer ->
            val writeParam =
                writer.defaultWriteParam.apply {
                    compressionMode = ImageWriteParam.MODE_EXPLICIT
                    compressionQuality = quality
                }
            MemoryCacheImageOutputStream(output).use { imageOutputStream ->
                writer.output = imageOutputStream
                writer.write(null, IIOImage(image, null, null), writeParam)
            }
        }
        return output.toByteArray()
    }

    private fun flattenToOpaqueRgb(image: BufferedImage): BufferedImage {
        if (image.type == BufferedImage.TYPE_INT_RGB && !image.colorModel.hasAlpha()) return image

        val flattened = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
        bracket(
            acquire = flattened::createGraphics,
            release = { graphics -> graphics.dispose() },
        ) { graphics ->
            graphics.color = Color.WHITE
            graphics.fillRect(0, 0, image.width, image.height)
            graphics.drawImage(image, 0, 0, null)
        }
        return flattened
    }
}
