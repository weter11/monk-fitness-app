package com.monkfitness.app.character

import java.util.zip.Inflater

/**
 * A PNG decoder for the two maps an authored garment or eye ships inside its GLB.
 *
 * The wardrobe's assets come with their own base-colour, normal and roughness images, and the app
 * owns the materials that draw them, so something has to turn a PNG bufferView into texels: gltfio
 * decodes images only for assets it loads itself. The decoder covers what our exporter writes —
 * 8-bit greyscale, RGB or RGBA, no interlace — and refuses anything else by name rather than
 * decoding garbage.
 */
internal class CharacterImage(
    val width: Int,
    val height: Int,
    /** `width * height * 4`, RGBA8. */
    val rgba: ByteArray
) {

    companion object {
        private val SIGNATURE = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)

        fun decode(bytes: ByteArray): CharacterImage {
            require(bytes.size > 8 && SIGNATURE.indices.all { bytes[it] == SIGNATURE[it] }) {
                "not a PNG (bad signature)"
            }
            var offset = 8
            var width = 0
            var height = 0
            var colourType = 0
            var bitDepth = 0
            var interlace = 0
            val idat = java.io.ByteArrayOutputStream(bytes.size)
            while (offset + 8 <= bytes.size) {
                val length = readInt(bytes, offset)
                val type = String(bytes, offset + 4, 4, Charsets.US_ASCII)
                val data = offset + 8
                require(data + length <= bytes.size) { "chunk $type overruns the file" }
                when (type) {
                    "IHDR" -> {
                        width = readInt(bytes, data)
                        height = readInt(bytes, data + 4)
                        bitDepth = bytes[data + 8].toInt() and 0xFF
                        colourType = bytes[data + 9].toInt() and 0xFF
                        interlace = bytes[data + 12].toInt() and 0xFF
                    }
                    "IDAT" -> idat.write(bytes, data, length)
                    "IEND" -> break
                }
                offset = data + length + 4
            }
            require(width > 0 && height > 0) { "PNG has no IHDR" }
            require(bitDepth == 8) { "PNG bit depth $bitDepth is not supported" }
            require(interlace == 0) { "interlaced PNG is not supported" }
            val channels = when (colourType) {
                0 -> 1
                2 -> 3
                4 -> 2
                6 -> 4
                else -> error("PNG colour type $colourType is not supported")
            }
            val raw = inflate(idat.toByteArray(), height * (width * channels + 1))
            val stride = width * channels
            val out = ByteArray(width * height * 4)
            val line = ByteArray(stride)
            val previous = ByteArray(stride)
            var source = 0
            for (y in 0 until height) {
                val filter = raw[source++].toInt() and 0xFF
                System.arraycopy(raw, source, line, 0, stride)
                source += stride
                unfilter(filter, line, previous, channels)
                for (x in 0 until width) {
                    val at = (y * width + x) * 4
                    val from = x * channels
                    when (channels) {
                        1 -> {
                            val g = line[from]
                            out[at] = g; out[at + 1] = g; out[at + 2] = g; out[at + 3] = -1
                        }
                        2 -> {
                            val g = line[from]
                            out[at] = g; out[at + 1] = g; out[at + 2] = g; out[at + 3] = line[from + 1]
                        }
                        3 -> {
                            out[at] = line[from]; out[at + 1] = line[from + 1]
                            out[at + 2] = line[from + 2]; out[at + 3] = -1
                        }
                        else -> {
                            out[at] = line[from]; out[at + 1] = line[from + 1]
                            out[at + 2] = line[from + 2]; out[at + 3] = line[from + 3]
                        }
                    }
                }
                System.arraycopy(line, 0, previous, 0, stride)
            }
            return CharacterImage(width, height, out)
        }

        private fun readInt(bytes: ByteArray, at: Int): Int =
            ((bytes[at].toInt() and 0xFF) shl 24) or ((bytes[at + 1].toInt() and 0xFF) shl 16) or
                ((bytes[at + 2].toInt() and 0xFF) shl 8) or (bytes[at + 3].toInt() and 0xFF)

        private fun inflate(compressed: ByteArray, expected: Int): ByteArray {
            val inflater = Inflater()
            try {
                inflater.setInput(compressed)
                val out = ByteArray(expected)
                var written = 0
                while (written < expected) {
                    val read = inflater.inflate(out, written, expected - written)
                    if (read == 0) {
                        require(inflater.finished() || inflater.needsInput()) { "PNG data stream stalls" }
                        break
                    }
                    written += read
                }
                require(written == expected) { "PNG holds $written bytes, expected $expected" }
                return out
            } finally {
                inflater.end()
            }
        }

        /** The five row filters of the PNG specification, applied in place. */
        private fun unfilter(filter: Int, line: ByteArray, previous: ByteArray, bpp: Int) {
            when (filter) {
                0 -> Unit
                1 -> for (i in bpp until line.size) {
                    line[i] = (line[i] + line[i - bpp]).toByte()
                }
                2 -> for (i in line.indices) {
                    line[i] = (line[i] + previous[i]).toByte()
                }
                3 -> for (i in line.indices) {
                    val left = if (i >= bpp) line[i - bpp].toInt() and 0xFF else 0
                    line[i] = (line[i] + ((left + (previous[i].toInt() and 0xFF)) shr 1)).toByte()
                }
                4 -> for (i in line.indices) {
                    val a = if (i >= bpp) line[i - bpp].toInt() and 0xFF else 0
                    val b = previous[i].toInt() and 0xFF
                    val c = if (i >= bpp) previous[i - bpp].toInt() and 0xFF else 0
                    line[i] = (line[i] + paeth(a, b, c)).toByte()
                }
                else -> error("PNG row filter $filter is not defined")
            }
        }

        private fun paeth(a: Int, b: Int, c: Int): Int {
            val p = a + b - c
            val pa = kotlin.math.abs(p - a)
            val pb = kotlin.math.abs(p - b)
            val pc = kotlin.math.abs(p - c)
            return if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
        }
    }
}
