package com.quickfiles.app.viewer

import coil3.ImageLoader
import coil3.decode.Decoder
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import coil3.svg.SvgDecoder
import com.quickfiles.app.storage.SvgSniff
import okio.BufferedSource
import okio.ByteString.Companion.encodeUtf8

private val SVG_TAG = "<svg".encodeUtf8()

private fun isWhitespaceByte(b: Byte): Boolean = b.toInt().toChar().isWhitespace()

/**
 * Streaming equivalent of [SvgSniff.looksLikeSvg]: peeks at the source without consuming it,
 * rejects non-SVG images on the first byte (JPEG/PNG/WebP/GIF/BMP/HEIC/...), and stops as soon
 * as `<svg` is confirmed, without allocating a 64 KiB array or reading the rest of the file.
 */
internal fun looksLikeSvgSource(source: BufferedSource): Boolean {
    val peek = source.peek()
    val buffer = peek.buffer
    if (!peek.request(1L)) return false
    val first = buffer[0]
    val start: Int = when {
        first == 0xEF.toByte() -> {
            if (!peek.request(3L) || buffer[1] != 0xBB.toByte() || buffer[2] != 0xBF.toByte()) return false
            3
        }
        first == '<'.code.toByte() || isWhitespaceByte(first) -> 0
        else -> return false
    }
    var pos = start
    while (true) {
        if (pos >= SvgSniff.LIMIT) return false
        if (buffer.size <= pos && !peek.request(pos + 1L)) return false
        val b = buffer[pos.toLong()]
        when {
            isWhitespaceByte(b) -> pos++
            b != '<'.code.toByte() -> return false
            else -> break
        }
    }
    var searchFrom = pos
    val tagSize = SVG_TAG.size
    var eof = false
    while (searchFrom + tagSize <= SvgSniff.LIMIT) {
        val need = (searchFrom + tagSize).toLong()
        if (buffer.size < need) {
            if (eof || !peek.request(need)) {
                eof = true
                break
            }
        }
        val found = buffer.indexOf(SVG_TAG, searchFrom.toLong())
        if (found >= 0L) {
            val i = found.toInt()
            val tagEnd = i + tagSize
            if (tagEnd > SvgSniff.LIMIT) return false
            // A tag ending exactly at LIMIT matches the array check's `next == end`.
            if (tagEnd == SvgSniff.LIMIT) return true
            if (buffer.size <= tagEnd) {
                if (eof || !peek.request(tagEnd + 1L)) return true
            }
            val next = buffer[tagEnd.toLong()].toInt().toChar()
            if (next.isWhitespace() || next == '>' || next == '/') return true
            searchFrom = i + 1
            continue
        }
        if (buffer.size >= SvgSniff.LIMIT) return false
        if (eof) return false
        val oldEnd = buffer.size.toInt()
        val nextTarget = minOf(SvgSniff.LIMIT.toLong(), buffer.size + 8192L)
        if (!peek.request(nextTarget)) eof = true
        // Only bytes that could end a tag after the new data need to be re-scanned.
        searchFrom = maxOf(searchFrom, oldEnd - (tagSize - 1))
    }
    return false
}

/** Routes SVG bytes to Coil's SVG decoder using [SvgSniff], ahead of the bitmap decoders that cannot read them. */
class SniffingSvgDecoderFactory : Decoder.Factory {
    override fun create(result: SourceFetchResult, options: Options, imageLoader: ImageLoader): Decoder? {
        if (result.mimeType != "image/svg+xml") {
            if (!looksLikeSvgSource(result.source.source())) return null
        }
        return SvgDecoder(result.source, options)
    }
}
