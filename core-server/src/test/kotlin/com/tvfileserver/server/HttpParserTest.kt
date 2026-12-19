package com.tvfileserver.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream

class HttpParserTest {

    @Test
    fun parsesUtf8QueryAndHeaders() {
        val raw = (
            "POST /api/upload?name=%E7%94%B5%E8%A7%86%E5%AE%B6%20v3.apk&flag=1 HTTP/1.1\r\n" +
                "Host: 192.168.1.10:8080\r\n" +
                "Content-Length: 5\r\n" +
                "X-Auth-Token: abc123\r\n" +
                "\r\n" +
                "hello"
            ).toByteArray(Charsets.UTF_8)

        val req = HttpParser.parseRequest(ByteArrayInputStream(raw))
        assertNotNull(req)
        req!!
        assertEquals(HttpMethod.POST, req.method)
        assertEquals("/api/upload", req.path)
        assertEquals("电视家 v3.apk", req.queryParams["name"])
        assertEquals("1", req.queryParams["flag"])
        assertEquals(5L, req.contentLength())
        assertEquals("abc123", req.header("x-auth-token"))
        assertEquals("hello", req.bodyStream.readBytes().toString(Charsets.UTF_8))
    }

    @Test
    fun parsesChunkedBody() {
        val raw = (
            "POST /api/upload?name=test.txt HTTP/1.1\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "\r\n" +
                "5\r\nhello\r\n" +
                "6\r\n world\r\n" +
                "0\r\n\r\n"
            ).toByteArray(Charsets.ISO_8859_1)

        val req = HttpParser.parseRequest(ByteArrayInputStream(raw))!!
        assertEquals("hello world", req.bodyStream.readBytes().toString(Charsets.UTF_8))
    }

    @Test
    fun parsesByteRangeHeader() {
        assertEquals(ByteRange(0, 99), HttpParser.parseRangeHeader("bytes=0-99", 1000))
        assertEquals(ByteRange(500, 999), HttpParser.parseRangeHeader("bytes=500-", 1000))
        assertEquals(ByteRange(900, 999), HttpParser.parseRangeHeader("bytes=-100", 1000))
        assertEquals(ByteRange(0, 999), HttpParser.parseRangeHeader("bytes=0-9999", 1000))
        assertNull(HttpParser.parseRangeHeader("bytes=1000-1200", 1000))
        assertNull(HttpParser.parseRangeHeader("bytes=500-200", 1000))
        assertNull(HttpParser.parseRangeHeader("items=0-10", 1000))
    }

    @Test
    fun extractsContentDispositionFilename() {
        assertEquals(
            "demo.apk",
            HttpParser.extractContentDispositionFilename("form-data; name=\"file\"; filename=\"demo.apk\"")
        )
        assertEquals(
            "我的应用.apk",
            HttpParser.extractContentDispositionFilename(
                "form-data; name=\"file\"; filename=\"fallback.apk\"; filename*=UTF-8''%E6%88%91%E7%9A%84%E5%BA%94%E7%94%A8.apk"
            )
        )
    }

    @Test
    fun jsonCodecRoundTripsUnicodeAndEscapes() {
        val input = linkedMapOf<String, Any?>(
            "name" to "腾讯视频\n\"TV版\"\\v1",
            "size" to 123456L,
            "ok" to true,
            "empty" to null,
            "items" to listOf("a", "b")
        )
        val encoded = JsonCodec.stringify(input)
        val decoded = JsonCodec.parseObject(encoded)
        assertNotNull(decoded)
        assertEquals("腾讯视频\n\"TV版\"\\v1", decoded!!["name"])
        assertEquals(123456L, decoded["size"])
        assertEquals(true, decoded["ok"])
        assertNull(decoded["empty"])
    }
}
