package com.tvfileserver.server

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.util.Locale

/**
 * Lightweight HTTP/1.1 request parser supporting Content-Length,
 * Transfer-Encoding: chunked, UTF-8 query decoding, and Range requests.
 */
object HttpParser {
    private const val MAX_HEADER_LINE_BYTES = 16 * 1024
    private const val MAX_HEADER_COUNT = 128

    fun parseRequest(rawIn: InputStream): HttpRequest? {
        val input = if (rawIn is BufferedInputStream) rawIn else BufferedInputStream(rawIn, 16 * 1024)
        val requestLine = readLine(input) ?: return null
        if (requestLine.isEmpty()) return null

        val parts = requestLine.split(' ')
        if (parts.size < 2) throw IllegalArgumentException("Malformed request line")

        val method = HttpMethod.parse(parts[0])
        val rawTarget = parts[1]
        val qIdx = rawTarget.indexOf('?')
        val rawPath = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val rawQuery = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""
        val decodedPath = decodePath(rawPath)
        val queryParams = parseQueryString(rawQuery)

        val headers = LinkedHashMap<String, String>()
        var count = 0
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            if (++count > MAX_HEADER_COUNT) throw IllegalArgumentException("Too many headers")
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                val value = line.substring(colon + 1).trim()
                headers[key] = if (headers.containsKey(key)) "${headers[key]}, $value" else value
            }
        }

        val isChunked = headers["transfer-encoding"]?.lowercase(Locale.ROOT)?.contains("chunked") == true
        val contentLength = headers["content-length"]?.trim()?.toLongOrNull()?.takeIf { it >= 0L } ?: -1L
        val bodyStream: InputStream = when {
            isChunked -> ChunkedInputStream(input)
            contentLength >= 0L -> BoundedInputStream(input, contentLength)
            else -> BoundedInputStream(input, 0L)
        }

        return HttpRequest(
            method = method,
            rawTarget = rawTarget,
            path = decodedPath,
            queryParams = queryParams,
            headers = headers,
            bodyStream = bodyStream
        )
    }

    private fun readLine(input: InputStream): String? {
        val out = ByteArrayOutputStream(128)
        var readAny = false
        while (true) {
            val b = input.read()
            if (b == -1) {
                if (!readAny) return null
                break
            }
            readAny = true
            if (b == '\n'.code) break
            if (b == '\r'.code) continue
            if (out.size() >= MAX_HEADER_LINE_BYTES) {
                throw IllegalArgumentException("Header line too long")
            }
            out.write(b)
        }
        return out.toString(Charsets.ISO_8859_1.name())
    }

    private fun decodePath(rawPath: String): String {
        return try {
            // Preserve '+' in paths (do not convert '+' to space like query strings)
            URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8")
        } catch (_: Exception) {
            rawPath
        }.ifEmpty { "/" }
    }

    fun parseQueryString(rawQuery: String): Map<String, String> {
        if (rawQuery.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key = if (eq >= 0) urlDecode(pair.substring(0, eq)) else urlDecode(pair)
            val value = if (eq >= 0) urlDecode(pair.substring(eq + 1)) else ""
            if (key.isNotEmpty()) {
                result[key] = value
            }
        }
        return result
    }

    fun urlDecode(value: String): String = try {
        URLDecoder.decode(value, "UTF-8")
    } catch (_: Exception) {
        value
    }

    fun parseRangeHeader(header: String?, totalLength: Long): ByteRange? {
        if (header.isNullOrBlank() || totalLength <= 0L) return null
        val trimmed = header.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) return null
        // Support first single range only
        val spec = trimmed.substring(6).substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return null

        val startStr = spec.substring(0, dash).trim()
        val endStr = spec.substring(dash + 1).trim()

        return if (startStr.isEmpty()) {
            // Suffix range: bytes=-500
            val suffix = endStr.toLongOrNull() ?: return null
            if (suffix <= 0L) return null
            val start = (totalLength - suffix).coerceAtLeast(0L)
            ByteRange(start, totalLength - 1L)
        } else {
            val start = startStr.toLongOrNull() ?: return null
            if (start < 0L || start >= totalLength) return null
            val end = if (endStr.isEmpty()) {
                totalLength - 1L
            } else {
                (endStr.toLongOrNull() ?: return null).coerceAtMost(totalLength - 1L)
            }
            if (end < start) return null
            ByteRange(start, end)
        }
    }

    fun extractBoundary(contentType: String?): String? {
        if (contentType.isNullOrBlank()) return null
        if (!contentType.contains("multipart/form-data", ignoreCase = true)) return null
        val match = Regex("""boundary=(?:"([^"]+)"|([^;\s]+))""", RegexOption.IGNORE_CASE)
            .find(contentType) ?: return null
        return match.groupValues[1].ifEmpty { match.groupValues[2] }.takeIf { it.isNotEmpty() }
    }

    fun extractContentDispositionFilename(disposition: String): String? {
        // Prefer RFC 5987 filename*=UTF-8''...
        val starMatch = Regex("""filename\*\s*=\s*(?:UTF-8|utf-8)''([^;\r\n]+)""")
            .find(disposition)
        if (starMatch != null) {
            return urlDecode(starMatch.groupValues[1].trim().trim('"'))
        }
        val match = Regex("""filename\s*=\s*(?:"([^"]*)"|([^;\r\n]+))""", RegexOption.IGNORE_CASE)
            .find(disposition) ?: return null
        return match.groupValues[1].ifEmpty { match.groupValues[2].trim() }
    }

    class BoundedInputStream(
        private val delegate: InputStream,
        private var remaining: Long
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0L) return -1
            val b = delegate.read()
            if (b != -1) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val toRead = len.toLong().coerceAtMost(remaining).toInt()
            val n = delegate.read(b, off, toRead)
            if (n > 0) remaining -= n.toLong()
            return n
        }
    }

    class ChunkedInputStream(private val delegate: InputStream) : InputStream() {
        private var chunkRemaining = 0L
        private var finished = false

        override fun read(): Int {
            val single = ByteArray(1)
            val n = read(single, 0, 1)
            return if (n == -1) -1 else single[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (finished) return -1
            if (chunkRemaining == 0L) {
                val sizeLine = readAsciiLine() ?: run {
                    finished = true
                    return -1
                }
                val clean = sizeLine.substringBefore(';').trim()
                val size = clean.toLongOrNull(16)
                    ?: throw IOException("Invalid chunk size: $clean")
                if (size == 0L) {
                    // Drain trailer lines up to blank line
                    while (true) {
                        val trailer = readAsciiLine() ?: break
                        if (trailer.isEmpty()) break
                    }
                    finished = true
                    return -1
                }
                chunkRemaining = size
            }
            val toRead = len.toLong().coerceAtMost(chunkRemaining).toInt()
            val n = delegate.read(b, off, toRead)
            if (n == -1) throw EOFException("Unexpected EOF in chunked body")
            chunkRemaining -= n.toLong()
            if (chunkRemaining == 0L) {
                // Consume trailing CRLF
                val cr = delegate.read()
                if (cr == '\r'.code) {
                    delegate.read() // '\n'
                }
            }
            return n
        }

        private fun readAsciiLine(): String? {
            val out = ByteArrayOutputStream(32)
            var any = false
            while (true) {
                val c = delegate.read()
                if (c == -1) return if (any) out.toString("ISO-8859-1") else null
                any = true
                if (c == '\n'.code) break
                if (c == '\r'.code) continue
                out.write(c)
            }
            return out.toString("ISO-8859-1")
        }
    }
}
