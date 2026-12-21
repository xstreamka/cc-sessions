package dev.xstreamka.ccsessions.core

import java.awt.Image
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID
import java.util.zip.CRC32
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream
import org.junit.Assert.*
import org.junit.Test

class ChatImageEncoderTest {
    private val png = DataFlavor("image/png;class=java.io.InputStream")
    private val jpeg = DataFlavor("image/jpeg;class=java.io.InputStream")
    private val image = BufferedImage(480, 240, BufferedImage.TYPE_INT_ARGB).apply {
        setRGB(5, 6, 0x7fabcdef)
    }

    private fun source(flavor: DataFlavor, value: () -> Any) = object : Transferable {
        override fun getTransferDataFlavors() = arrayOf(flavor)
        override fun isDataFlavorSupported(f: DataFlavor) = f == flavor
        override fun getTransferData(f: DataFlavor): Any {
            assertEquals(flavor, f)
            return value()
        }
    }

    private fun bytes(format: String = "png", input: BufferedImage = image): ByteArray {
        val out = ByteArrayOutputStream()
        MemoryCacheImageOutputStream(out).use { assertTrue(ImageIO.write(input, format, it)) }
        return out.toByteArray()
    }

    private fun read(data: ByteArray?): BufferedImage {
        val raw = requireNotNull(data)
        assertArrayEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10), raw.copyOf(8))
        return ImageIO.read(MemoryCacheImageInputStream(raw.inputStream()))
    }

    @Test fun onlyInspectsFlavors() {
        for (f in listOf(png, jpeg, DataFlavor.imageFlavor)) {
            assertTrue(ChatImageEncoder.supports(source(f) { error("Запрос данных") }))
        }
        for (f in listOf(DataFlavor.stringFlavor, DataFlavor.javaFileListFlavor,
            DataFlavor("text/uri-list"), DataFlavor("image/gif"), DataFlavor("image/*"),
            DataFlavor("image/png;class=java.lang.String"))) {
            val unsupported = source(f) { error("Запрос данных") }
            assertFalse(ChatImageEncoder.supports(unsupported))
            assertThrows(IllegalArgumentException::class.java) { ChatImageEncoder.encode(unsupported) }
        }
    }

    @Test fun preservesPixelsAndAlphaAndScalesHistory() {
        for (input in listOf(source(DataFlavor.imageFlavor) { image }, source(png) { bytes().inputStream() })) {
            val result = ChatImageEncoder.encode(input)
            val full = read(Base64.getDecoder().decode(result.data))
            assertEquals(480, full.width)
            assertEquals(240, full.height)
            assertEquals(0x7fabcdef, full.getRGB(5, 6))
            val replay = ChatImageEncoder.replay("image/png", result.data)
            assertNotEquals(result.thumbnail.id, replay.id)
            for (thumb in listOf(result.thumbnail, replay)) {
                assertEquals(4, UUID.fromString(thumb.id).version())
                assertTrue(thumb.hasOriginal)
                assertSame(result.data, thumb.original?.data)
                assertFalse(thumb.toString().contains(result.data))
                val opened = requireNotNull(ChatImageEncoder.open(thumb))
                assertEquals(480, opened.width)
                assertEquals(240, opened.height)
                assertEquals(0x7fabcdef, opened.getRGB(5, 6))
                val small = read(thumb.png)
                assertEquals(160, small.width)
                assertEquals(80, small.height)
                assertEquals(0, small.getRGB(0, 0))
            }
        }
    }

    @Test fun acceptsLazyAwtImageWithoutUpscaling() {
        val lazy = image.getScaledInstance(12, 6, Image.SCALE_FAST)
        assertFalse(lazy is BufferedImage)
        val result = ChatImageEncoder.encode(source(DataFlavor.imageFlavor) { lazy })
        assertEquals(12, read(Base64.getDecoder().decode(result.data)).width)
        assertEquals(6, read(result.thumbnail.png).height)
    }

    @Test fun convertsJpegAndRegeneratesReplayPng() {
        val raw = bytes("jpeg", BufferedImage(1, 400, BufferedImage.TYPE_INT_RGB))
        val result = ChatImageEncoder.encode(source(jpeg) { raw.inputStream() })
        assertEquals(400, read(Base64.getDecoder().decode(result.data)).height)
        val replay = ChatImageEncoder.replay("IMAGE/JPEG", Base64.getEncoder().encodeToString(raw))
        assertEquals(400, ChatImageEncoder.open(result.thumbnail)?.height)
        assertEquals(400, ChatImageEncoder.open(replay)?.height)
        val thumb = read(replay.png)
        assertEquals(1, thumb.width)
        assertEquals(160, thumb.height)
    }

    @Test fun opensOnlyAvailablePngWhenOriginalIsAbsent() {
        val preview = ChatThumbnail(ChatImageEncoder.encode(source(DataFlavor.imageFlavor) { image }).thumbnail.png)
        assertFalse(preview.hasOriginal)
        assertEquals(160, ChatImageEncoder.open(preview)?.width)
        assertNull(ChatImageEncoder.open(ChatThumbnail(null)))
        assertNull(ChatImageEncoder.open(ChatThumbnail(byteArrayOf(1, 2))))
        assertNull(ChatImageEncoder.open(ChatThumbnail(preview.png!!.copyOf(256 * 1024 + 1))))
        val wrongType = bytes("jpeg", BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB))
        assertNull(ChatImageEncoder.open(ChatThumbnail(wrongType)))
    }

    @Test fun rejectsBadDataAndMismatchedTypes() {
        val data = Base64.getEncoder().encodeToString(bytes())
        for (mime in listOf(null, "image/jpeg", "image/gif", "text/plain")) {
            val invalid = ChatImageEncoder.replay(mime, data)
            assertNull(invalid.png)
            assertFalse(invalid.hasOriginal)
            assertNull(ChatImageEncoder.open(invalid))
        }
        for (bad in listOf(null, "", "!", "AA==", "data:image/png;base64,$data", "A".repeat(ChatImage.MAX_BASE64 + 1))) {
            assertNull(ChatImageEncoder.replay("image/png", bad).png)
        }
        assertThrows(Exception::class.java) { ChatImageEncoder.encode(source(jpeg) { bytes().inputStream() }) }
    }

    @Test fun rejectsExcessiveDimensionsBeforeReadingPixels() {
        val raw = bytes()
        val buffer = ByteBuffer.wrap(raw)
        buffer.putInt(16, 200_000)
        buffer.putInt(29, CRC32().apply { update(raw, 12, 17) }.value.toInt())
        assertTooLarge(source(png) { raw.inputStream() })
        assertNull(ChatImageEncoder.open(ChatThumbnail(raw)))
        assertNull(ChatImageEncoder.replay("image/png", Base64.getEncoder().encodeToString(raw)).png)
    }

    @Test fun stopsAndClosesOversizedStream() {
        var closed = false
        val stream = object : InputStream() {
            override fun read() = 0
            override fun read(b: ByteArray, off: Int, len: Int) = len
            override fun close() { closed = true }
        }
        assertTooLarge(source(png) { stream })
        assertTrue(closed)
    }

    @Test fun limitsEncodedPngEvenForAwtInput() {
        val noise = BufferedImage(2400, 2400, BufferedImage.TYPE_INT_ARGB)
        val pixels = (noise.raster.dataBuffer as java.awt.image.DataBufferInt).data
        val random = java.util.Random(1)
        for (i in pixels.indices) pixels[i] = random.nextInt()
        assertTooLarge(source(DataFlavor.imageFlavor) { noise })
    }

    private fun assertTooLarge(input: Transferable) {
        val ex = assertThrows(IllegalArgumentException::class.java) { ChatImageEncoder.encode(input) }
        assertEquals(I18n.msg("chat.image.tooLarge"), ex.message)
    }
}
