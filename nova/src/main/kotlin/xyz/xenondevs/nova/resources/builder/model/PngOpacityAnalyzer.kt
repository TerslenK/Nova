package xyz.xenondevs.nova.resources.builder.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.joml.Vector4dc
import java.awt.image.DataBuffer
import java.io.ByteArrayInputStream
import java.nio.file.Path
import java.util.BitSet
import javax.imageio.ImageIO
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

private const val UV_BOUNDS_EPS = 1e-5
private const val TEXEL_EPS = 1e-6

/**
 * Opacity analysis result for a PNG texture used during pack-time model face culling.
 */
internal sealed interface TextureOpacity {

    /**
     * Returns whether every texel sampled by [uv] (in Minecraft's `0..16` UV coordinate space)
     * is provably 100% opaque.
     */
    fun isUvOpaque(uv: Vector4dc): Boolean

    /**
     * Every pixel in the texture has full alpha (255 / 65535).
     */
    data object FullyOpaque : TextureOpacity {

        override fun isUvOpaque(uv: Vector4dc): Boolean =
            normalizeUvBounds(uv) != null

    }

    /**
     * The texture contains at least one non-opaque pixel, with per-pixel opacity stored in [opaquePixels].
     */
    class Partial(
        val width: Int,
        val height: Int,
        private val opaquePixels: BitSet,
        val isAnimated: Boolean
    ) : TextureOpacity {

        override fun isUvOpaque(uv: Vector4dc): Boolean {
            if (isAnimated || width <= 0 || height <= 0)
                return false

            val bounds = normalizeUvBounds(uv) ?: return false
            val [uMin, vMin, uMax, vMax] = bounds
            if (uMax - uMin <= UV_BOUNDS_EPS || vMax - vMin <= UV_BOUNDS_EPS)
                return false

            val pxMin = (uMin.coerceIn(0.0, 16.0) / 16.0) * width
            val pxMax = (uMax.coerceIn(0.0, 16.0) / 16.0) * width
            val pyMin = (vMin.coerceIn(0.0, 16.0) / 16.0) * height
            val pyMax = (vMax.coerceIn(0.0, 16.0) / 16.0) * height

            val xStart = floor(pxMin + TEXEL_EPS).toInt().coerceIn(0, width - 1)
            val xEnd = (ceil(pxMax - TEXEL_EPS).toInt() - 1).coerceIn(xStart, width - 1)
            val yStart = floor(pyMin + TEXEL_EPS).toInt().coerceIn(0, height - 1)
            val yEnd = (ceil(pyMax - TEXEL_EPS).toInt() - 1).coerceIn(yStart, height - 1)

            for (y in yStart..yEnd) {
                val rowOffset = y * width
                for (x in xStart..xEnd) {
                    if (!opaquePixels.get(rowOffset + x))
                        return false
                }
            }

            return true
        }

    }

    /**
     * Opacity could not be reliably determined (missing, unreadable, or unsupported PNG encoding).
     */
    data object Unknown : TextureOpacity {
        override fun isUvOpaque(uv: Vector4dc): Boolean = false
    }

}

private data class NormalizedUvBounds(val uMin: Double, val vMin: Double, val uMax: Double, val vMax: Double)

private fun normalizeUvBounds(uv: Vector4dc): NormalizedUvBounds? {
    val u1 = uv.x()
    val v1 = uv.y()
    val u2 = uv.z()
    val v2 = uv.w()
    if (!u1.isFinite() || !v1.isFinite() || !u2.isFinite() || !v2.isFinite())
        return null

    val uMin = min(u1, u2)
    val uMax = max(u1, u2)
    val vMin = min(v1, v2)
    val vMax = max(v1, v2)
    // UVs outside [0, 16] can sample neighboring sprites in Minecraft's texture atlas.
    if (uMin < -UV_BOUNDS_EPS || vMin < -UV_BOUNDS_EPS || uMax > 16.0 + UV_BOUNDS_EPS || vMax > 16.0 + UV_BOUNDS_EPS)
        return null
    return NormalizedUvBounds(uMin, vMin, uMax, vMax)
}

/**
 * Conservative PNG opacity analyzer supporting whole-image fast paths (via PNG chunk headers)
 * and per-texel UV-region opacity checks for texture sheets.
 */
internal object PngOpacityAnalyzer {

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )

    private const val CHUNK_IHDR = 0x49484452
    private const val CHUNK_TRNS = 0x74524E53
    private const val CHUNK_IDAT = 0x49444154
    private const val CHUNK_IEND = 0x49454E44

    private const val COLOR_GRAYSCALE = 0
    private const val COLOR_RGB = 2
    private const val COLOR_INDEXED = 3
    private const val COLOR_GRAYSCALE_ALPHA = 4
    private const val COLOR_RGBA = 6

    /**
     * Analyzes the PNG file at [pngPath]. Returns [TextureOpacity.Unknown] if the file cannot be read or parsed.
     */
    fun analyze(pngPath: Path, isAnimated: Boolean): TextureOpacity {
        val bytes = try {
            pngPath.readBytes()
        } catch (_: Exception) {
            return TextureOpacity.Unknown
        }
        return analyze(bytes, isAnimated)
    }

    /**
     * Analyzes raw PNG [bytes]. Returns [TextureOpacity.Unknown] on any malformed or unsupported PNG.
     */
    fun analyze(bytes: ByteArray, isAnimated: Boolean): TextureOpacity {
        val header = parseHeader(bytes) ?: return TextureOpacity.Unknown

        when (header.colorType) {
            COLOR_GRAYSCALE, COLOR_RGB -> {
                if (!header.hasTrns)
                    return TextureOpacity.FullyOpaque
                // Java's ImageIO does not reliably expose 16-bit color-key tRNS transparency.
                if (header.bitDepth == 16)
                    return TextureOpacity.Unknown
                return analyzeDecoded8Bit(bytes, isAnimated)
            }

            COLOR_INDEXED -> {
                if (!header.hasTrns || !header.trnsHasNonOpaqueEntry)
                    return TextureOpacity.FullyOpaque
                return analyzeDecoded8Bit(bytes, isAnimated)
            }

            COLOR_GRAYSCALE_ALPHA, COLOR_RGBA -> {
                return when (header.bitDepth) {
                    8 -> analyzeDecoded8Bit(bytes, isAnimated)
                    16 -> analyzeDecoded16Bit(bytes, isAnimated)
                    else -> TextureOpacity.Unknown
                }
            }

            else -> return TextureOpacity.Unknown
        }
    }

    /**
     * Checks whether the sibling `.mcmeta` file at [mcmetaPath] declares an animation (or cannot be parsed).
     */
    fun isAnimatedMeta(mcmetaPath: Path): Boolean {
        if (!mcmetaPath.exists())
            return false
        val text = try {
            mcmetaPath.readText()
        } catch (_: Exception) {
            return true
        }
        return isAnimatedMetaContent(text)
    }

    /**
     * Checks whether raw `.mcmeta` JSON [text] declares an `"animation"` section.
     * Returns `true` conservatively if [text] is malformed.
     */
    fun isAnimatedMetaContent(text: String): Boolean {
        return try {
            val element = Json.parseToJsonElement(text)
            element !is JsonObject || "animation" in element
        } catch (_: Exception) {
            true
        }
    }

    private fun analyzeDecoded8Bit(bytes: ByteArray, isAnimated: Boolean): TextureOpacity {
        val image = try {
            ImageIO.read(ByteArrayInputStream(bytes))
        } catch (_: Exception) {
            return TextureOpacity.Unknown
        } ?: return TextureOpacity.Unknown

        if (!image.colorModel.hasAlpha())
            return TextureOpacity.Unknown

        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0)
            return TextureOpacity.Unknown

        var opaquePixels: BitSet? = null
        for (y in 0..<height) {
            val rowOffset = y * width
            for (x in 0..<width) {
                val alpha = image.getRGB(x, y) ushr 24
                if (alpha != 0xFF) {
                    if (opaquePixels == null) {
                        opaquePixels = BitSet(width * height)
                        opaquePixels.set(0, rowOffset + x)
                    }
                } else {
                    opaquePixels?.set(rowOffset + x)
                }
            }
        }

        return if (opaquePixels == null) {
            TextureOpacity.FullyOpaque
        } else {
            TextureOpacity.Partial(width, height, opaquePixels, isAnimated)
        }
    }

    private fun analyzeDecoded16Bit(bytes: ByteArray, isAnimated: Boolean): TextureOpacity {
        val image = try {
            ImageIO.read(ByteArrayInputStream(bytes))
        } catch (_: Exception) {
            return TextureOpacity.Unknown
        } ?: return TextureOpacity.Unknown

        val raster = image.raster
        if (!image.colorModel.hasAlpha() || raster.transferType != DataBuffer.TYPE_USHORT || raster.numBands < 2)
            return TextureOpacity.Unknown

        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0)
            return TextureOpacity.Unknown

        val alphaBand = raster.numBands - 1
        var opaquePixels: BitSet? = null
        for (y in 0..<height) {
            val rowOffset = y * width
            for (x in 0..<width) {
                val alpha = raster.getSample(x, y, alphaBand)
                if (alpha != 0xFFFF) {
                    if (opaquePixels == null) {
                        opaquePixels = BitSet(width * height)
                        opaquePixels.set(0, rowOffset + x)
                    }
                } else {
                    opaquePixels?.set(rowOffset + x)
                }
            }
        }

        return if (opaquePixels == null) {
            TextureOpacity.FullyOpaque
        } else {
            TextureOpacity.Partial(width, height, opaquePixels, isAnimated)
        }
    }

    private fun parseHeader(bytes: ByteArray): PngHeader? {
        if (bytes.size < 33)
            return null
        for (i in PNG_SIGNATURE.indices) {
            if (bytes[i] != PNG_SIGNATURE[i])
                return null
        }

        var offset = 8
        var ihdrSeen = false
        var bitDepth = 0
        var colorType = -1
        var hasTrns = false
        var trnsHasNonOpaqueEntry = false

        while (offset + 12 <= bytes.size) {
            val length = readInt(bytes, offset)
            if (length < 0)
                return null
            val dataStart = offset + 8
            val nextOffset = dataStart.toLong() + length.toLong() + 4L
            if (nextOffset > bytes.size)
                return null

            val type = readInt(bytes, offset + 4)
            if (!ihdrSeen) {
                if (type != CHUNK_IHDR || length != 13)
                    return null
                val width = readInt(bytes, dataStart)
                val height = readInt(bytes, dataStart + 4)
                if (width <= 0 || height <= 0)
                    return null
                bitDepth = bytes[dataStart + 8].toInt() and 0xFF
                colorType = bytes[dataStart + 9].toInt() and 0xFF
                ihdrSeen = true
            } else {
                when (type) {
                    CHUNK_TRNS -> {
                        hasTrns = true
                        if (colorType == COLOR_INDEXED) {
                            for (i in dataStart..<(dataStart + length)) {
                                if ((bytes[i].toInt() and 0xFF) != 0xFF) {
                                    trnsHasNonOpaqueEntry = true
                                    break
                                }
                            }
                        } else {
                            trnsHasNonOpaqueEntry = true
                        }
                    }

                    CHUNK_IDAT -> {
                        return PngHeader(bitDepth, colorType, hasTrns, trnsHasNonOpaqueEntry)
                    }

                    CHUNK_IEND -> return null
                }
            }

            offset = nextOffset.toInt()
        }

        return null
    }

    private fun readInt(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
                (bytes[offset + 3].toInt() and 0xFF)

    private class PngHeader(
        val bitDepth: Int,
        val colorType: Int,
        val hasTrns: Boolean,
        val trnsHasNonOpaqueEntry: Boolean
    )

}
