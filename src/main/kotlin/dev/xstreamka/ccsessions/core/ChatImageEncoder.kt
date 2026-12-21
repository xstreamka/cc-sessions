package dev.xstreamka.ccsessions.core

import java.awt.AlphaComposite
import java.awt.Image
import java.awt.RenderingHints
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.awt.image.ImageObserver
import java.awt.image.PixelGrabber
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream
import kotlin.math.roundToInt

internal object ChatImageEncoder {
    private const val MAX_PIXELS = 32_000_000L
    private const val MAX_BYTES = ChatImage.MAX_BASE64 / 4 * 3
    private const val SIDE = 160
    private val types = listOf("image/png", "image/jpeg")

    private val DataFlavor.type get() = "$primaryType/$subType".lowercase()

    // В буфере браузера вместе с картинкой бывает адрес. Вставляем только саму картинку.
    private fun flavor(flavors: Array<DataFlavor>): DataFlavor? {
        return flavors.firstOrNull { it == DataFlavor.imageFlavor && it.type == DataFlavor.imageFlavor.type }
            ?: flavors.firstOrNull { it.isRepresentationClassInputStream && it.type in types }
    }

    fun supports(source: Transferable): Boolean = supports(source.transferDataFlavors)

    fun supports(flavors: Array<DataFlavor>): Boolean = flavor(flavors) != null

    fun encode(source: Transferable): ChatImage {
        val flavor = requireNotNull(flavor(source.transferDataFlavors))
        val value = source.getTransferData(flavor)
        val image = if (!flavor.isRepresentationClassInputStream) {
            raster(value as Image)
        } else {
            val raw = (value as InputStream).use { it.readNBytes(MAX_BYTES + 1) }
            checkSize(raw.size <= MAX_BYTES)
            decode(flavor.type, raw)
        }
        val data = Base64.getEncoder().encodeToString(png(image))
        val original = ChatThumbnail.Original("image/png", data)
        return ChatImage(data, ChatThumbnail(thumbnail(image), original))
    }

    fun replay(mimeType: String?, data: String?): ChatThumbnail {
        val type = types.firstOrNull { it.equals(mimeType, ignoreCase = true) } ?: return ChatThumbnail(null)
        if (data.isNullOrEmpty()) return ChatThumbnail(null)
        val original = ChatThumbnail.Original(type, data)
        return try {
            ChatThumbnail(thumbnail(decode(original)), original)
        } catch (_: Exception) {
            ChatThumbnail(null)
        }
    }

    /** Вызывать вне EDT. Оригинал может быть вытеснен между кликом и открытием. */
    fun open(thumbnail: ChatThumbnail): BufferedImage? = open(thumbnail.original, thumbnail.png)

    fun open(original: ChatThumbnail.Original?, preview: ByteArray?): BufferedImage? {
        return try {
            if (original != null) return decode(original)
            val png = preview ?: return null
            if (png.size > ChatThumbnail.MAX_PNG_BYTES) return null
            decode("image/png", png)
        } catch (_: Exception) {
            null
        }
    }

    private fun checkSize(valid: Boolean) = require(valid) { I18n.msg("chat.image.tooLarge") }

    private fun dimensions(width: Int, height: Int) {
        require(width > 0 && height > 0)
        checkSize(width.toLong() * height <= MAX_PIXELS)
    }

    private fun decode(original: ChatThumbnail.Original): BufferedImage {
        require(original.mimeType in types && original.data.length <= ChatImage.MAX_BASE64)
        return decode(original.mimeType, Base64.getDecoder().decode(original.data))
    }

    private fun decode(type: String, raw: ByteArray): BufferedImage =
        MemoryCacheImageInputStream(raw.inputStream()).use { input ->
            val reader = ImageIO.getImageReadersByMIMEType(type).next()
            try {
                require(reader.originatingProvider.canDecodeInput(input))
                reader.setInput(input, true, true)
                dimensions(reader.getWidth(0), reader.getHeight(0))
                reader.read(0)
            } finally {
                reader.dispose()
            }
        }

    private fun raster(image: Image): BufferedImage {
        if (image is BufferedImage) {
            dimensions(image.width, image.height)
            return image
        }
        // У ленивого AWT Image размеры могут появиться асинхронно.
        val ready = CountDownLatch(1)
        val observer = ImageObserver { img, flags, _, _, _, _ ->
            val done = flags and (ImageObserver.ERROR or ImageObserver.ABORT) != 0 ||
                (img.getWidth(null) > 0 && img.getHeight(null) > 0)
            if (done) ready.countDown()
            !done
        }
        val w = image.getWidth(observer)
        val h = image.getHeight(observer)
        if (w < 0 || h < 0) require(ready.await(10, TimeUnit.SECONDS))
        val width = image.getWidth(null)
        val height = image.getHeight(null)
        dimensions(width, height)
        val result = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val pixels = (result.raster.dataBuffer as DataBufferInt).data
        val grabber = PixelGrabber(image, 0, 0, width, height, pixels, 0, width)
        require(grabber.grabPixels(10_000))
        return result
    }

    private fun thumbnail(image: BufferedImage): ByteArray {
        val scale = minOf(1.0, SIDE.toDouble() / maxOf(image.width, image.height))
        val small = BufferedImage(
            (image.width * scale).roundToInt().coerceAtLeast(1),
            (image.height * scale).roundToInt().coerceAtLeast(1),
            BufferedImage.TYPE_INT_ARGB
        )
        val graphics = small.createGraphics()
        try {
            graphics.composite = AlphaComposite.Src
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            graphics.drawImage(image, 0, 0, small.width, small.height, null)
        } finally {
            graphics.dispose()
        }
        return png(small)
    }

    private fun png(image: BufferedImage): ByteArray {
        val out = ByteArrayOutputStream()
        // Ограничиваем PNG уже при записи, до выделения памяти под Base64.
        val stream = object : MemoryCacheImageOutputStream(out) {
            override fun write(b: Int) {
                checkSize(streamPosition < MAX_BYTES)
                super.write(b)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                checkSize(streamPosition + len <= MAX_BYTES)
                super.write(b, off, len)
            }
        }
        stream.use { check(ImageIO.write(image, "png", it)) }
        return out.toByteArray()
    }
}
