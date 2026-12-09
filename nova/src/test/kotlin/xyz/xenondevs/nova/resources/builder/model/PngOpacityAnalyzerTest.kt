package xyz.xenondevs.nova.resources.builder.model

import org.joml.Vector4d
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import javax.imageio.ImageIO

class PngOpacityAnalyzerTest {

    @Test
    fun `8-bit RGB png without tRNS is fully opaque via header fast path`() {
        val img = BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB)
        val bytes = encodeImageIoPng(img)

        val opacity = PngOpacityAnalyzer.analyze(bytes, isAnimated = false)
        assertEquals(TextureOpacity.FullyOpaque, opacity)
        assertTrue(opacity.isUvOpaque(Vector4d(0.0, 0.0, 16.0, 16.0)))
        assertTrue(opacity.isUvOpaque(Vector4d(4.0, 4.0, 4.0, 4.0)))
        // Out-of-bounds UV could bleed outside sprite in atlas
        assertFalse(opacity.isUvOpaque(Vector4d(-1.0, 0.0, 16.0, 16.0)))
        assertFalse(opacity.isUvOpaque(Vector4d(0.0, 0.0, 17.0, 16.0)))
    }

    @Test
    fun `8-bit RGBA png with all opaque pixels is fully opaque even when animated`() {
        val img = BufferedImage(16, 32, BufferedImage.TYPE_INT_ARGB)
        for (y in 0..<32) {
            for (x in 0..<16) {
                img.setRGB(x, y, 0xFF336699.toInt())
            }
        }
        val bytes = encodeImageIoPng(img)

        val opacity = PngOpacityAnalyzer.analyze(bytes, isAnimated = true)
        assertEquals(TextureOpacity.FullyOpaque, opacity)
        assertTrue(opacity.isUvOpaque(Vector4d(0.0, 0.0, 16.0, 16.0)))
    }

    @Test
    fun `8-bit RGBA png with transparent quadrant supports UV sub-region opacity checks`() {
        val img = BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB)
        for (y in 0..<16) {
            for (x in 0..<16) {
                val argb = if (x < 8 && y < 8) 0xFFFF0000.toInt() else 0x00000000
                img.setRGB(x, y, argb)
            }
        }
        val bytes = encodeImageIoPng(img)

        val opacity = PngOpacityAnalyzer.analyze(bytes, isAnimated = false)
        assertInstanceOf(TextureOpacity.Partial::class.java, opacity)

        // Opaque top-left quadrant (normal and flipped UVs)
        assertTrue(opacity.isUvOpaque(Vector4d(0.0, 0.0, 8.0, 8.0)))
        assertTrue(opacity.isUvOpaque(Vector4d(8.0, 8.0, 0.0, 0.0)))
        assertTrue(opacity.isUvOpaque(Vector4d(1.0, 2.0, 7.0, 6.0)))

        // Transparent regions & overlapping regions
        assertFalse(opacity.isUvOpaque(Vector4d(8.0, 8.0, 16.0, 16.0)))
        assertFalse(opacity.isUvOpaque(Vector4d(0.0, 0.0, 16.0, 16.0)))
        assertFalse(opacity.isUvOpaque(Vector4d(7.0, 0.0, 9.0, 8.0)))

        // Degenerate zero-area UV on partial texture is rejected conservatively
        assertFalse(opacity.isUvOpaque(Vector4d(4.0, 4.0, 4.0, 8.0)))
    }

    @Test
    fun `semi-transparent pixel (alpha 254) is detected as non-opaque`() {
        val img = BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB)
        for (y in 0..<16) {
            for (x in 0..<16) {
                img.setRGB(x, y, 0xFFFFFFFF.toInt())
            }
        }
        img.setRGB(10, 10, 0xFEFFFFFF.toInt())
        val bytes = encodeImageIoPng(img)

        val opacity = PngOpacityAnalyzer.analyze(bytes, isAnimated = false)
        assertInstanceOf(TextureOpacity.Partial::class.java, opacity)
        assertTrue(opacity.isUvOpaque(Vector4d(0.0, 0.0, 8.0, 8.0)))
        assertFalse(opacity.isUvOpaque(Vector4d(8.0, 8.0, 16.0, 16.0)))
    }

    @Test
    fun `animated partial texture never reports UV sub-region as opaque`() {
        val img = BufferedImage(16, 32, BufferedImage.TYPE_INT_ARGB)
        for (y in 0..<16) {
            for (x in 0..<16) {
                img.setRGB(x, y, 0xFFFFFFFF.toInt())
            }
        }
        // Second frame has transparency
        for (y in 16..<32) {
            for (x in 0..<16) {
                img.setRGB(x, y, 0x00000000)
            }
        }
        val bytes = encodeImageIoPng(img)

        val opacity = PngOpacityAnalyzer.analyze(bytes, isAnimated = true)
        assertInstanceOf(TextureOpacity.Partial::class.java, opacity)
        assertFalse(opacity.isUvOpaque(Vector4d(0.0, 0.0, 16.0, 8.0)))
    }

    @Test
    fun `indexed palette png without tRNS or with all-255 tRNS is fully opaque`() {
        val noTrns = buildRawPng(
            width = 2,
            height = 2,
            bitDepth = 8,
            colorType = 3,
            extraChunks = listOf("PLTE" to byteArrayOf(255.toByte(), 0, 0, 0, 255.toByte(), 0)),
            rawScanlines = byteArrayOf(0, 0, 1, 0, 1, 0)
        )
        assertEquals(TextureOpacity.FullyOpaque, PngOpacityAnalyzer.analyze(noTrns, isAnimated = false))

        val opaqueTrns = buildRawPng(
            width = 2,
            height = 2,
            bitDepth = 8,
            colorType = 3,
            extraChunks = listOf(
                "PLTE" to byteArrayOf(255.toByte(), 0, 0, 0, 255.toByte(), 0),
                "tRNS" to byteArrayOf(0xFF.toByte(), 0xFF.toByte())
            ),
            rawScanlines = byteArrayOf(0, 0, 1, 0, 1, 0)
        )
        assertEquals(TextureOpacity.FullyOpaque, PngOpacityAnalyzer.analyze(opaqueTrns, isAnimated = false))
    }

    @Test
    fun `indexed palette png with transparent tRNS entry detects transparency`() {
        val transparentTrns = buildRawPng(
            width = 2,
            height = 2,
            bitDepth = 8,
            colorType = 3,
            extraChunks = listOf(
                "PLTE" to byteArrayOf(255.toByte(), 0, 0, 0, 255.toByte(), 0),
                "tRNS" to byteArrayOf(0xFF.toByte(), 0x00)
            ),
            // Row 0: pixel 0 opaque (idx 0), pixel 1 transparent (idx 1)
            // Row 1: pixel 0 opaque (idx 0), pixel 1 transparent (idx 1)
            rawScanlines = byteArrayOf(0, 0, 1, 0, 0, 1)
        )
        val opacity = PngOpacityAnalyzer.analyze(transparentTrns, isAnimated = false)
        assertNotEquals(TextureOpacity.FullyOpaque, opacity)
        assertFalse(opacity.isUvOpaque(Vector4d(8.0, 0.0, 16.0, 16.0)))
    }

    @Test
    fun `grayscale png with and without tRNS`() {
        val opaqueGray = buildRawPng(
            width = 2,
            height = 2,
            bitDepth = 8,
            colorType = 0,
            extraChunks = emptyList(),
            rawScanlines = byteArrayOf(0, 10, 20, 0, 30, 40)
        )
        assertEquals(TextureOpacity.FullyOpaque, PngOpacityAnalyzer.analyze(opaqueGray, isAnimated = false))

        val trnsGray = buildRawPng(
            width = 2,
            height = 2,
            bitDepth = 8,
            colorType = 0,
            extraChunks = listOf("tRNS" to byteArrayOf(0x00, 10)),
            rawScanlines = byteArrayOf(0, 10, 20, 0, 30, 40)
        )
        val opacity = PngOpacityAnalyzer.analyze(trnsGray, isAnimated = false)
        assertNotEquals(TextureOpacity.FullyOpaque, opacity)
        assertFalse(opacity.isUvOpaque(Vector4d(0.0, 0.0, 8.0, 8.0)))
    }

    @Test
    fun `16-bit RGBA png with 0xFFFE alpha is never treated as opaque`() {
        // 1x1 16-bit RGBA pixel: R=0xFFFF, G=0xFFFF, B=0xFFFF, A=0xFFFE
        val scanline = byteArrayOf(
            0, // filter type 0
            0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFE.toByte()
        )
        val png16 = buildRawPng(
            width = 1,
            height = 1,
            bitDepth = 16,
            colorType = 6,
            extraChunks = emptyList(),
            rawScanlines = scanline
        )
        val opacity = PngOpacityAnalyzer.analyze(png16, isAnimated = false)
        assertNotEquals(TextureOpacity.FullyOpaque, opacity)
        assertFalse(opacity.isUvOpaque(Vector4d(0.0, 0.0, 16.0, 16.0)))
    }

    @Test
    fun `malformed or truncated bytes return Unknown`() {
        assertEquals(TextureOpacity.Unknown, PngOpacityAnalyzer.analyze(ByteArray(0), isAnimated = false))
        assertEquals(TextureOpacity.Unknown, PngOpacityAnalyzer.analyze("not a png".toByteArray(), isAnimated = false))
        assertEquals(TextureOpacity.Unknown, PngOpacityAnalyzer.analyze(ByteArray(64), isAnimated = false))
    }

    @Test
    fun `mcmeta animation detection`() {
        assertFalse(PngOpacityAnalyzer.isAnimatedMetaContent("""{"texture":{"blur":true,"clamp":false}}"""))
        assertTrue(PngOpacityAnalyzer.isAnimatedMetaContent("""{"animation":{"frametime":2}}"""))
        assertTrue(PngOpacityAnalyzer.isAnimatedMetaContent("""{"animation":{}}"""))
        assertTrue(PngOpacityAnalyzer.isAnimatedMetaContent("not valid json"))
    }

    private fun encodeImageIoPng(image: BufferedImage): ByteArray {
        val baos = ByteArrayOutputStream()
        ImageIO.write(image, "PNG", baos)
        return baos.toByteArray()
    }

    private fun buildRawPng(
        width: Int,
        height: Int,
        bitDepth: Int,
        colorType: Int,
        extraChunks: List<Pair<String, ByteArray>>,
        rawScanlines: ByteArray
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val dos = DataOutputStream(out)
        dos.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))

        val ihdr = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(width)
                writeInt(height)
                writeByte(bitDepth)
                writeByte(colorType)
                writeByte(0) // compression
                writeByte(0) // filter
                writeByte(0) // interlace
            }
        }.toByteArray()
        writeChunk(dos, "IHDR", ihdr)

        for ([type, data] in extraChunks) {
            writeChunk(dos, type, data)
        }

        val deflater = Deflater()
        deflater.setInput(rawScanlines)
        deflater.finish()
        val compressed = ByteArrayOutputStream()
        val buf = ByteArray(256)
        while (!deflater.finished()) {
            val count = deflater.deflate(buf)
            compressed.write(buf, 0, count)
        }
        deflater.end()
        writeChunk(dos, "IDAT", compressed.toByteArray())
        writeChunk(dos, "IEND", ByteArray(0))

        dos.flush()
        return out.toByteArray()
    }

    private fun writeChunk(dos: DataOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        dos.writeInt(data.size)
        dos.write(typeBytes)
        dos.write(data)
        val crc = CRC32()
        crc.update(typeBytes)
        crc.update(data)
        dos.writeInt(crc.value.toInt())
    }

}
