package com.tvfileserver.server

import java.io.InputStream

enum class HttpMethod {
    GET, POST, PUT, DELETE, HEAD, OPTIONS, UNKNOWN;

    companion object {
        fun parse(raw: String): HttpMethod = when (raw.uppercase()) {
            "GET" -> GET
            "POST" -> POST
            "PUT" -> PUT
            "DELETE" -> DELETE
            "HEAD" -> HEAD
            "OPTIONS" -> OPTIONS
            else -> UNKNOWN
        }
    }
}

data class HttpRequest(
    val method: HttpMethod,
    val rawTarget: String,
    val path: String,
    val queryParams: Map<String, String>,
    val headers: Map<String, String>,
    val bodyStream: InputStream
) {
    fun header(name: String): String? = headers[name.lowercase()]

    fun contentLength(): Long =
        header("content-length")?.trim()?.toLongOrNull()?.takeIf { it >= 0L } ?: -1L

    fun isChunked(): Boolean =
        header("transfer-encoding")?.lowercase()?.contains("chunked") == true

    fun cookie(name: String): String? {
        val raw = header("cookie") ?: return null
        return raw.split(';')
            .map { it.trim() }
            .firstOrNull { it.startsWith("$name=") }
            ?.substringAfter('=')
            ?.trim()
    }
}

data class HttpResponse(
    val statusCode: Int,
    val reasonPhrase: String,
    val contentType: String,
    val bodyBytes: ByteArray? = null,
    val bodyStream: InputStream? = null,
    val contentLength: Long = bodyBytes?.size?.toLong() ?: -1L,
    val headers: Map<String, String> = emptyMap(),
    val closeStreamAfterSend: Boolean = true
) {
    companion object {
        fun text(status: Int, reason: String, text: String, contentType: String = "text/plain; charset=utf-8"): HttpResponse =
            HttpResponse(
                statusCode = status,
                reasonPhrase = reason,
                contentType = contentType,
                bodyBytes = text.toByteArray(Charsets.UTF_8)
            )

        fun json(status: Int, jsonBody: String, extraHeaders: Map<String, String> = emptyMap()): HttpResponse =
            HttpResponse(
                statusCode = status,
                reasonPhrase = reasonFor(status),
                contentType = "application/json; charset=utf-8",
                bodyBytes = jsonBody.toByteArray(Charsets.UTF_8),
                headers = extraHeaders
            )

        fun empty(status: Int, extraHeaders: Map<String, String> = emptyMap()): HttpResponse =
            HttpResponse(
                statusCode = status,
                reasonPhrase = reasonFor(status),
                contentType = "text/plain; charset=utf-8",
                bodyBytes = ByteArray(0),
                contentLength = 0L,
                headers = extraHeaders
            )

        fun error(status: Int, message: String): HttpResponse =
            json(status, JsonCodec.stringify(mapOf("ok" to false, "error" to message)))

        fun reasonFor(code: Int): String = when (code) {
            200 -> "OK"
            201 -> "Created"
            204 -> "No Content"
            206 -> "Partial Content"
            304 -> "Not Modified"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            409 -> "Conflict"
            411 -> "Length Required"
            413 -> "Payload Too Large"
            416 -> "Range Not Satisfiable"
            500 -> "Internal Server Error"
            else -> "Status"
        }
    }
}

data class ByteRange(
    val start: Long,
    val endInclusive: Long
) {
    val length: Long get() = endInclusive - start + 1L
}

data class UploadProgress(
    val fileName: String,
    val bytesTransferred: Long,
    val totalBytes: Long,
    val bytesPerSecond: Long,
    val completed: Boolean = false,
    val failed: Boolean = false,
    val errorMessage: String? = null
)

data class StorageStats(
    val totalBytes: Long,
    val freeBytes: Long,
    val usedBytes: Long,
    val storagePath: String,
    val storageLabel: String
)

data class ApkMeta(
    val appName: String,
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val hasIcon: Boolean
)

data class StoredFile(
    val name: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val extension: String,
    val category: String,
    val needsApkRename: Boolean,
    val suggestedApkName: String? = null,
    val apkMeta: ApkMeta? = null
)

data class DeviceInfo(
    val deviceName: String,
    val manufacturer: String,
    val model: String,
    val androidVersion: String,
    val sdkInt: Int,
    val appVersion: String,
    val port: Int,
    val addresses: List<String>,
    val canInstallPackages: Boolean,
    val storage: StorageStats
)

data class InstallRequestResult(
    val accepted: Boolean,
    val dispatchedImmediately: Boolean,
    val message: String,
    val finalFileName: String? = null
)
