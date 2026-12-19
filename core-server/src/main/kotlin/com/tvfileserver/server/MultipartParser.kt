package com.tvfileserver.server

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Streaming multipart/form-data parser that writes uploaded file parts directly
 * to disk with a fixed buffer so large APK/video uploads never exhaust TV RAM.
 */
object MultipartParser {
    data class UploadedPart(
        val tempFile: File,
        val originalFileName: String,
        val bytesWritten: Long
    )

    fun parseFilesSafe(
        input: InputStream,
        boundary: String,
        totalRequestBytes: Long,
        createTempFile: () -> File,
        onProgress: (fileName: String, transferred: Long, total: Long) -> Unit
    ): List<UploadedPart> {
        val stream = BufferedPushbackStream(input)
        val openBoundary = "--$boundary".toByteArray(Charsets.ISO_8859_1)
        val delimBoundary = "\r\n--$boundary".toByteArray(Charsets.ISO_8859_1)
        val results = ArrayList<UploadedPart>()

        if (!discardUntilExact(stream, openBoundary)) {
            throw IOException("Multipart boundary not found")
        }

        while (true) {
            val b1 = stream.readByte()
            val b2 = stream.readByte()
            if (b1 == -1 || b2 == -1) break
            if (b1 == '-'.code && b2 == '-'.code) break
            if (b1 == '\r'.code && b2 == '\n'.code) {
                // OK
            } else if (b1 == '\n'.code) {
                stream.unread(b2.toByte())
            } else {
                throw IOException("Malformed multipart boundary line ending")
            }

            val headers = readPartHeaders(stream) ?: break
            val disposition = headers["content-disposition"] ?: ""
            val fileName = HttpParser.extractContentDispositionFilename(disposition)

            if (!fileName.isNullOrBlank()) {
                val tempFile = createTempFile()
                var lastReportMs = 0L
                try {
                    val written = FileOutputStream(tempFile).use { fos ->
                        streamUntilBoundaryBuffered(stream, delimBoundary, fos) { totalSoFar ->
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 120L) {
                                lastReportMs = now
                                onProgress(fileName, totalSoFar, totalRequestBytes)
                            }
                        }
                    }
                    results.add(UploadedPart(tempFile, fileName, written))
                } catch (e: Exception) {
                    tempFile.delete()
                    throw e
                }
            } else {
                streamUntilBoundaryBuffered(stream, delimBoundary, NullOutputStream) { }
            }
        }
        return results
    }

    private fun readPartHeaders(input: InputStream): Map<String, String>? {
        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readHeaderLine(input) ?: return null
            if (line.isEmpty()) return headers
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
        }
    }

    private fun readHeaderLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream(128)
        var any = false
        while (true) {
            val b = input.read()
            if (b == -1) return if (any) baos.toString("UTF-8") else null
            any = true
            if (b == '\n'.code) break
            if (b == '\r'.code) continue
            if (baos.size() > 16 * 1024) throw IOException("Multipart header too long")
            baos.write(b)
        }
        return baos.toString("UTF-8")
    }

    private fun discardUntilExact(input: InputStream, pattern: ByteArray): Boolean {
        val lps = buildLps(pattern)
        var matched = 0
        while (true) {
            val b = input.read()
            if (b == -1) return false
            val byteVal = b.toByte()
            while (matched > 0 && pattern[matched] != byteVal) {
                matched = lps[matched - 1]
            }
            if (pattern[matched] == byteVal) {
                matched++
                if (matched == pattern.size) return true
            }
        }
    }

    private fun streamUntilBoundaryBuffered(
        stream: BufferedPushbackStream,
        boundary: ByteArray,
        output: OutputStream,
        onBytes: (Long) -> Unit
    ): Long {
        val lps = buildLps(boundary)
        val readBuf = ByteArray(64 * 1024)
        val outBuf = ByteArray(64 * 1024)
        var outLen = 0
        var matched = 0
        var writtenTotal = 0L

        fun flushOut() {
            if (outLen > 0) {
                output.write(outBuf, 0, outLen)
                writtenTotal += outLen.toLong()
                outLen = 0
            }
        }

        fun emitByte(b: Byte) {
            outBuf[outLen++] = b
            if (outLen == outBuf.size) {
                flushOut()
                onBytes(writtenTotal)
            }
        }

        while (true) {
            val n = stream.read(readBuf, 0, readBuf.size)
            if (n == -1) {
                for (i in 0 until matched) emitByte(boundary[i])
                flushOut()
                throw IOException("Unexpected EOF before closing multipart boundary")
            }
            var restarted = false
            for (i in 0 until n) {
                if (restarted) break
                val cur = readBuf[i]
                var handled = false
                while (!handled) {
                    if (cur == boundary[matched]) {
                        matched++
                        handled = true
                        if (matched == boundary.size) {
                            // In RFC 2046, a boundary is valid only when followed by CRLF, LF, or "--"
                            val unreadStart = i + 1
                            if (unreadStart < n) {
                                stream.unreadRange(readBuf, unreadStart, n - unreadStart)
                            }
                            val s1 = stream.readByte()
                            val s2 = stream.readByte()
                            val isClosing = (s1 == '-'.code && s2 == '-'.code)
                            val isCrlf = (s1 == '\r'.code && s2 == '\n'.code)
                            val isLf = (s1 == '\n'.code)
                            if (s2 != -1) stream.unread(s2.toByte())
                            if (s1 != -1) stream.unread(s1.toByte())

                            if (isClosing || isCrlf || isLf || s1 == -1) {
                                flushOut()
                                onBytes(writtenTotal)
                                return writtenTotal
                            } else {
                                // False boundary prefix inside binary/text payload: emit it and keep scanning
                                for (j in boundary.indices) emitByte(boundary[j])
                                matched = 0
                                restarted = true
                            }
                        }
                    } else if (matched > 0) {
                        val fallback = lps[matched - 1]
                        val emitCount = matched - fallback
                        for (j in 0 until emitCount) emitByte(boundary[j])
                        matched = fallback
                    } else {
                        emitByte(cur)
                        handled = true
                    }
                }
            }
        }
    }

    private fun buildLps(pattern: ByteArray): IntArray {
        val lps = IntArray(pattern.size)
        var len = 0
        var i = 1
        while (i < pattern.size) {
            if (pattern[i] == pattern[len]) {
                len++
                lps[i] = len
                i++
            } else if (len != 0) {
                len = lps[len - 1]
            } else {
                lps[i] = 0
                i++
            }
        }
        return lps
    }

    private object NullOutputStream : OutputStream() {
        override fun write(b: Int) {}
        override fun write(b: ByteArray, off: Int, len: Int) {}
    }

    private class BufferedPushbackStream(private val delegate: InputStream) : InputStream() {
        private var pushBuf = ByteArray(0)
        private var pushPos = 0

        fun readByte(): Int {
            if (pushPos < pushBuf.size) {
                return pushBuf[pushPos++].toInt() and 0xFF
            }
            return delegate.read()
        }

        fun unread(b: Byte) {
            unreadRange(byteArrayOf(b), 0, 1)
        }

        fun unreadRange(src: ByteArray, off: Int, len: Int) {
            val remaining = pushBuf.size - pushPos
            val next = ByteArray(len + remaining)
            System.arraycopy(src, off, next, 0, len)
            if (remaining > 0) {
                System.arraycopy(pushBuf, pushPos, next, len, remaining)
            }
            pushBuf = next
            pushPos = 0
        }

        override fun read(): Int = readByte()

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (pushPos < pushBuf.size) {
                val copyLen = len.coerceAtMost(pushBuf.size - pushPos)
                System.arraycopy(pushBuf, pushPos, b, off, copyLen)
                pushPos += copyLen
                return copyLen
            }
            return delegate.read(b, off, len)
        }
    }
}
