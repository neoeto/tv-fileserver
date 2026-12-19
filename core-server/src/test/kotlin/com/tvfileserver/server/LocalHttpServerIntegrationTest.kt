package com.tvfileserver.server

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.net.URLEncoder
import java.nio.file.Files
import java.util.Random

class LocalHttpServerIntegrationTest {
    private lateinit var storageDir: File
    private lateinit var server: LocalHttpServer
    private lateinit var pinAuth: PinAuth
    private var installCalls = ArrayList<Triple<String, String, Boolean>>()
    private var lastPort = 0

    private val callbacks = object : ServerCallbacks {
        override fun getDeviceInfo(port: Int, storage: StorageStats) = DeviceInfo(
            deviceName = "测试电视",
            manufacturer = "TestBrand",
            model = "TV-X1",
            androidVersion = "12",
            sdkInt = 31,
            appVersion = "1.0.0",
            port = port,
            addresses = listOf("127.0.0.1"),
            canInstallPackages = true,
            storage = storage
        )

        override fun getStaticAsset(path: String): StaticAsset? =
            if (path == "index.html") {
                val bytes = "<h1>TvFileServer</h1>".toByteArray(Charsets.UTF_8)
                StaticAsset("text/html; charset=utf-8", ByteArrayInputStream(bytes), bytes.size.toLong())
            } else null

        override fun inspectApk(filePath: String, fileName: String, lastModifiedMs: Long, sizeBytes: Long) =
            if (fileName.lowercase().endsWith(".apk") || fileName.lowercase().endsWith(".apk.1")) {
                ApkMeta("示例应用", "com.example.demo", "2.1.0", 21L, false)
            } else null

        override fun getApkIconPng(filePath: String, fileName: String, lastModifiedMs: Long, sizeBytes: Long): ByteArray? = null

        override fun onUploadProgress(progress: UploadProgress) {}

        override fun onFileUploaded(storedFile: StoredFile, filePath: String) {}

        override fun onFilesChanged() {}

        override fun onInstallRequested(filePath: String, fileName: String, autoRenamed: Boolean): InstallRequestResult {
            installCalls.add(Triple(filePath, fileName, autoRenamed))
            return InstallRequestResult(true, true, "已调起安装", fileName)
        }
    }

    @Before
    fun setUp() {
        storageDir = Files.createTempDirectory("tvfs-http-test").toFile()
        installCalls.clear()
        pinAuth = PinAuth(enabled = false, pinCode = "2468")
        server = LocalHttpServer(FileRepository(storageDir), pinAuth, callbacks)
        lastPort = server.start(preferredPort = 0)
    }

    @After
    fun tearDown() {
        server.stop()
        storageDir.deleteRecursively()
    }

    @Test
    fun servesStaticIndexAndDeviceInfo() {
        val (htmlStatus, htmlBody) = get("/").let { it.first to it.second.toString(Charsets.UTF_8) }
        assertEquals(200, htmlStatus)
        assertTrue(htmlBody.contains("TvFileServer"))

        val (infoStatus, infoBody) = get("/api/info")
        assertEquals(200, infoStatus)
        val json = JsonCodec.parseObject(infoBody.toString(Charsets.UTF_8))!!
        assertEquals(true, json["ok"])
        assertEquals(false, json["pinRequired"])
    }

    @Test
    fun uploadsRawStreamWithChineseFilenameAndDownloadsWithRange() {
        val payload = ByteArray(256 * 1024 + 13)
        Random(42).nextBytes(payload)
        val fileName = "客厅视频 测试.mp4"
        val encodedName = URLEncoder.encode(fileName, "UTF-8")

        val conn = open("/api/upload?name=$encodedName", "POST")
        conn.doOutput = true
        conn.setFixedLengthStreamingMode(payload.size)
        conn.setRequestProperty("Content-Type", "application/octet-stream")
        conn.outputStream.use { it.write(payload) }
        assertEquals(201, conn.responseCode)

        // Full download
        val (dlStatus, dlBytes) = get("/api/files/download?name=$encodedName")
        assertEquals(200, dlStatus)
        assertArrayEquals(payload, dlBytes)

        // Partial Range download
        val rangeConn = open("/api/files/download?name=$encodedName", "GET")
        rangeConn.setRequestProperty("Range", "bytes=100-199")
        assertEquals(206, rangeConn.responseCode)
        val slice = rangeConn.inputStream.readBytes()
        assertArrayEquals(payload.copyOfRange(100, 200), slice)
    }

    @Test
    fun uploadsMultipartFormDataWithBinaryBoundaryEdgeCase() {
        val boundary = "----TvFsBoundaryTest123"
        val fileBytes = ("line1\r\n--$boundary-not-end\r\n" + "X".repeat(70_000) + "\r\nend").toByteArray(Charsets.UTF_8)

        val baos = ByteArrayOutputStream()
        fun writeAscii(s: String) = baos.write(s.toByteArray(Charsets.UTF_8))
        writeAscii("--$boundary\r\n")
        writeAscii("Content-Disposition: form-data; name=\"note\"\r\n\r\nhello\r\n")
        writeAscii("--$boundary\r\n")
        writeAscii("Content-Disposition: form-data; name=\"file\"; filename=\"中文应用.apk.1\"\r\n")
        writeAscii("Content-Type: application/octet-stream\r\n\r\n")
        baos.write(fileBytes)
        writeAscii("\r\n--$boundary--\r\n")
        val body = baos.toByteArray()

        val conn = open("/api/upload", "POST")
        conn.doOutput = true
        conn.setFixedLengthStreamingMode(body.size)
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        conn.outputStream.use { it.write(body) }
        assertEquals(201, conn.responseCode)

        val saved = File(storageDir, "中文应用.apk.1")
        assertTrue(saved.exists())
        assertArrayEquals(fileBytes, saved.readBytes())

        // Install with fixExtension=true should auto-rename to .apk and trigger callback
        val installJson = JsonCodec.stringify(mapOf("name" to "中文应用.apk.1", "fixExtension" to true))
        val (instStatus, instResp) = postJson("/api/files/install", installJson)
        assertEquals(200, instStatus)
        val parsed = JsonCodec.parseObject(instResp)!!
        assertEquals("中文应用.apk", parsed["finalFileName"])
        assertEquals(1, installCalls.size)
        assertTrue(installCalls[0].third)
    }

    @Test
    fun enforcesPinAuthWhenEnabled() {
        pinAuth.updateConfig(enabled = true, newPin = "9527")

        val (unauthStatus, _) = get("/api/files")
        assertEquals(401, unauthStatus)

        val (badLogin, _) = postJson("/api/auth/login", JsonCodec.stringify(mapOf("pin" to "0000")))
        assertEquals(401, badLogin)

        val (okLogin, okBody) = postJson("/api/auth/login", JsonCodec.stringify(mapOf("pin" to "9527")))
        assertEquals(200, okLogin)
        val token = JsonCodec.parseObject(okBody)!!["token"].toString()

        val conn = open("/api/files", "GET")
        conn.setRequestProperty("X-Auth-Token", token)
        assertEquals(200, conn.responseCode)
    }

    @Test
    fun fallsBackWhenPreferredPortIsOccupied() {
        val blocker = ServerSocket(0)
        val occupiedPort = blocker.localPort
        val tempServer = LocalHttpServer(FileRepository(storageDir), PinAuth(false), callbacks)
        try {
            val actualPort = tempServer.start(preferredPort = occupiedPort, maxPortFallback = 5)
            assertNotEquals(occupiedPort, actualPort)
            assertTrue(actualPort in (occupiedPort + 1)..(occupiedPort + 5))
        } finally {
            tempServer.stop()
            blocker.close()
        }
    }

    private fun open(path: String, method: String): HttpURLConnection {
        val conn = URI("http://127.0.0.1:$lastPort$path").toURL().openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 5000
        conn.readTimeout = 5000
        return conn
    }

    private fun get(path: String): Pair<Int, ByteArray> {
        val conn = open(path, "GET")
        val code = conn.responseCode
        val stream = if (code >= 400) conn.errorStream else conn.inputStream
        return code to (stream?.readBytes() ?: ByteArray(0))
    }

    private fun postJson(path: String, body: String): Pair<Int, String> {
        val conn = open(path, "POST")
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        val bytes = body.toByteArray(Charsets.UTF_8)
        conn.setFixedLengthStreamingMode(bytes.size)
        conn.outputStream.use { it.write(bytes) }
        val code = conn.responseCode
        val stream = if (code >= 400) conn.errorStream else conn.inputStream
        return code to (stream?.readBytes()?.toString(Charsets.UTF_8) ?: "")
    }
}
