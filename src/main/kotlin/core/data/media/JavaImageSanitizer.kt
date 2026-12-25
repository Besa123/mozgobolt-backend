/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.media

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.media.ImageSanitizationError
import com.mozgobolt.core.domain.media.ImageSanitizer
import com.mozgobolt.core.domain.media.SanitizedImage
import com.mozgobolt.core.modules.AppConfig
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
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

@Suppress("TooGenericExceptionCaught")
class JavaImageSanitizer(
    private val config: AppConfig.Media,
    private val processingDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ImageSanitizer {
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
    ): AppResult<SanitizedImage, ImageSanitizationError> {
        val readerResult = openImageReader(stream)
        if (readerResult is AppResult.Error) return readerResult
        val reader = (readerResult as AppResult.Success).data
        return try {
            sanitizeWithReader(reader)
        } finally {
            reader.dispose()
        }
    }

    private fun openImageReader(stream: ImageInputStream): AppResult<ImageReader, ImageSanitizationError> {
        var reader: ImageReader? = null
        return try {
            reader = ImageIO.getImageReaders(stream).asSequence().firstOrNull()
            if (reader == null) {
                AppResult.Error(ImageSanitizationError.UNSUPPORTED_FORMAT)
            } else {
                reader.setInput(stream, true, true)
                AppResult.Success(reader)
            }
        } catch (e: CancellationException) {
            reader?.dispose()
            throw e
        } catch (e: Exception) {
            reader?.dispose()
            logger.debug(e) { "Failed to open image reader — treating as corrupt" }
            AppResult.Error(ImageSanitizationError.CORRUPT)
        }
    }

    @Suppress("RedundantSuspendModifier") // currentCoroutineContext() is a suspend intrinsic missed by Detekt K1.
    private suspend fun sanitizeWithReader(reader: ImageReader): AppResult<SanitizedImage, ImageSanitizationError> {
        val formatName =
            try {
                reader.formatName.uppercase()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.debug(e) { "Failed to read image format name — treating as corrupt" }
                return AppResult.Error(ImageSanitizationError.CORRUPT)
            }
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
        try {
            AppResult.Success(reencode(decoded))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.debug(e) { "Failed to re-encode image — treating as corrupt" }
            AppResult.Error(ImageSanitizationError.CORRUPT)
        }

    private fun decodeWithinBudget(reader: ImageReader): AppResult<BufferedImage, ImageSanitizationError> {
        val (width, height) =
            try {
                reader.getWidth(0) to reader.getHeight(0)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.debug(e) { "Failed to read image dimensions — treating as corrupt" }
                return AppResult.Error(ImageSanitizationError.CORRUPT)
            }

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
        try {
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

            AppResult.Success(reader.read(0, readParameters))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.debug(e) { "Failed to decode image — treating as corrupt" }
            AppResult.Error(ImageSanitizationError.CORRUPT)
        }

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

        var resized: BufferedImage? = null
        var normalized: BufferedImage? = null
        return try {
            resized =
                Thumbnails
                    .of(decoded)
                    .size(targetWidth, targetHeight)
                    .asBufferedImage()
            if (resized !== decoded) decoded.flush()
            normalized = flattenToOpaqueRgb(resized)
            SanitizedImage(
                bytes = encodeAsJpeg(normalized, config.jpegQuality),
                width = normalized.width,
                height = normalized.height,
                contentType = "image/jpeg",
            )
        } finally {
            if (normalized != null && normalized !== resized) normalized.flush()
            if (resized != null && resized !== decoded) resized.flush()
            decoded.flush()
        }
    }

    private fun encodeAsJpeg(
        image: BufferedImage,
        quality: Float,
    ): ByteArray {
        val writer = ImageIO.getImageWritersByFormatName("jpg").next()
        val writeParam =
            writer.defaultWriteParam.apply {
                compressionMode = ImageWriteParam.MODE_EXPLICIT
                compressionQuality = quality
            }

        val output = ByteArrayOutputStream()
        try {
            MemoryCacheImageOutputStream(output).use { imageOutputStream ->
                writer.output = imageOutputStream
                writer.write(null, IIOImage(image, null, null), writeParam)
            }
        } finally {
            writer.dispose()
        }
        return output.toByteArray()
    }

    private fun flattenToOpaqueRgb(image: BufferedImage): BufferedImage {
        if (image.type == BufferedImage.TYPE_INT_RGB && !image.colorModel.hasAlpha()) return image

        val flattened = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
        val graphics = flattened.createGraphics()
        try {
            graphics.color = Color.WHITE
            graphics.fillRect(0, 0, image.width, image.height)
            graphics.drawImage(image, 0, 0, null)
        } finally {
            graphics.dispose()
        }
        return flattened
    }
}
