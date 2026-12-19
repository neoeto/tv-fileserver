package com.tvfileserver.server

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale

/**
 * Routes REST API requests and serves embedded offline Web UI assets.
 */
class ApiRouter(
    private val fileRepository: FileRepository,
    private val pinAuth: PinAuth,
    private val callbacks: ServerCallbacks,
    private val portProvider: () -> Int
) {
    fun route(request: HttpRequest): HttpResponse {
        if (request.method == HttpMethod.OPTIONS) {
            return HttpResponse.empty(204, corsHeaders())
        }

        val response = when {
            request.path == "/api/info" && request.method == HttpMethod.GET -> handleInfo(request)
            request.path == "/api/auth/login" && request.method == HttpMethod.POST -> handleLogin(request)
            request.path.startsWith("/api/") -> {
                if (!pinAuth.isAuthorized(request)) {
                    HttpResponse.error(401, "需要输入访问口令 (PIN)")
                } else {
                    routeAuthorizedApi(request)
                }
            }
            request.method == HttpMethod.GET || request.method == HttpMethod.HEAD -> handleStatic(request)
            else -> HttpResponse.error(405, "不支持的请求方法")
        }

        // Attach standard security + CORS headers
        val mergedHeaders = LinkedHashMap<String, String>()
        mergedHeaders.putAll(corsHeaders())
        mergedHeaders["X-Content-Type-Options"] = "nosniff"
        mergedHeaders["Cache-Control"] = if (request.path.startsWith("/api/")) "no-store" else "no-cache"
        mergedHeaders.putAll(response.headers)
        return response.copy(headers = mergedHeaders)
    }

    private fun routeAuthorizedApi(request: HttpRequest): HttpResponse {
        return when (request.path) {
            "/api/files" -> when (request.method) {
                HttpMethod.GET -> handleListFiles()
                else -> HttpResponse.error(405, "Method Not Allowed")
            }
            "/api/upload" -> when (request.method) {
                HttpMethod.POST, HttpMethod.PUT -> handleUpload(request)
                else -> HttpResponse.error(405, "Method Not Allowed")
            }
            "/api/files/download" -> when (request.method) {
                HttpMethod.GET, HttpMethod.HEAD -> handleDownload(request)
                else -> HttpResponse.error(405, "Method Not Allowed")
            }
            "/api/files/icon" -> when (request.method) {
                HttpMethod.GET -> handleApkIcon(request)
                else -> HttpResponse.error(405, "Method Not Allowed")
            }
            "/api/files/rename" -> when (request.method) {
                HttpMethod.POST -> handleRename(request)
                else -> HttpResponse.error(405, "Method Not Allowed")
            }
            "/api/files/delete" -> when (request.method) {
                HttpMethod.POST, HttpMethod.DELETE -> handleDelete(request)
                else -> HttpResponse.error(405, "Method Not Allowed")
            }
            "/api/files/install" -> when (request.method) {
                HttpMethod.POST -> handleInstall(request)
                else -> HttpResponse.error(405, "Method Not Allowed")
            }
            else -> HttpResponse.error(404, "接口不存在")
        }
    }

    private fun handleInfo(request: HttpRequest): HttpResponse {
        val authorized = pinAuth.isAuthorized(request)
        val storage = fileRepository.getStorageStats()
        val info = callbacks.getDeviceInfo(portProvider(), storage)
        val payload = linkedMapOf<String, Any?>(
            "ok" to true,
            "pinRequired" to pinAuth.enabled,
            "authorized" to authorized,
            "device" to linkedMapOf(
                "deviceName" to info.deviceName,
                "manufacturer" to info.manufacturer,
                "model" to info.model,
                "androidVersion" to info.androidVersion,
                "sdkInt" to info.sdkInt,
                "appVersion" to info.appVersion,
                "port" to info.port,
                "addresses" to info.addresses,
                "canInstallPackages" to info.canInstallPackages
            ),
            "storage" to linkedMapOf(
                "totalBytes" to storage.totalBytes,
                "freeBytes" to storage.freeBytes,
                "usedBytes" to storage.usedBytes,
                "storageLabel" to storage.storageLabel,
                "storagePath" to if (authorized) storage.storagePath else ""
            )
        )
        return HttpResponse.json(200, JsonCodec.stringify(payload))
    }

    private fun handleLogin(request: HttpRequest): HttpResponse {
        val body = readBodyJson(request) ?: return HttpResponse.error(400, "无效的 JSON 请求体")
        val pin = body["pin"]?.toString()?.trim() ?: ""
        val token = pinAuth.login(pin)
            ?: return HttpResponse.error(401, "访问口令 (PIN) 不正确")

        val cookie = "${PinAuth.COOKIE_NAME}=$token; Path=/; Max-Age=43200; SameSite=Lax"
        return HttpResponse.json(
            200,
            JsonCodec.stringify(mapOf("ok" to true, "token" to token)),
            extraHeaders = mapOf("Set-Cookie" to cookie)
        )
    }

    private fun handleListFiles(): HttpResponse {
        val files = fileRepository.listFiles { file ->
            callbacks.inspectApk(file.absolutePath, file.name, file.lastModified(), file.length())
        }
        val storage = fileRepository.getStorageStats()
        val payload = linkedMapOf<String, Any?>(
            "ok" to true,
            "files" to files.map { fileToMap(it) },
            "storage" to linkedMapOf(
                "totalBytes" to storage.totalBytes,
                "freeBytes" to storage.freeBytes,
                "usedBytes" to storage.usedBytes,
                "storageLabel" to storage.storageLabel
            )
        )
        return HttpResponse.json(200, JsonCodec.stringify(payload))
    }

    private fun handleUpload(request: HttpRequest): HttpResponse {
        val contentType = request.header("content-type") ?: ""
        val boundary = HttpParser.extractBoundary(contentType)
        val totalLen = request.contentLength()
        val uploaded = ArrayList<StoredFile>()
        val startedAt = System.currentTimeMillis()

        try {
            if (boundary != null) {
                val parts = MultipartParser.parseFilesSafe(
                    input = request.bodyStream,
                    boundary = boundary,
                    totalRequestBytes = totalLen,
                    createTempFile = { fileRepository.createTempFile() },
                    onProgress = { fileName, transferred, total ->
                        val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                        val speed = (transferred * 1000L) / elapsed
                        callbacks.onUploadProgress(
                            UploadProgress(fileName, transferred, total, speed)
                        )
                    }
                )
                if (parts.isEmpty()) {
                    return HttpResponse.error(400, "未在表单中找到上传文件")
                }
                for (part in parts) {
                    val saved = fileRepository.commitTempFile(part.tempFile, part.originalFileName)
                    val meta = fileRepository.toStoredFile(saved) { f ->
                        callbacks.inspectApk(f.absolutePath, f.name, f.lastModified(), f.length())
                    }
                    uploaded.add(meta)
                    callbacks.onUploadProgress(
                        UploadProgress(saved.name, saved.length(), saved.length(), calcSpeed(saved.length(), startedAt), completed = true)
                    )
                    callbacks.onFileUploaded(meta, saved.absolutePath)
                }
            } else {
                // Raw binary stream upload (default for Web UI with accurate progress)
                val rawName = request.queryParams["name"]
                    ?: request.header("x-file-name")?.let { HttpParser.urlDecode(it) }
                    ?: return HttpResponse.error(400, "缺少文件名参数 name")
                val safeDisplayName = FileRepository.sanitizeFileName(rawName)
                    ?: return HttpResponse.error(400, "文件名不合法")

                val tempFile = fileRepository.createTempFile()
                var bytesWritten = 0L
                var lastReportMs = 0L
                try {
                    FileOutputStream(tempFile).use { fos ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = request.bodyStream.read(buf)
                            if (n == -1) break
                            fos.write(buf, 0, n)
                            bytesWritten += n.toLong()
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 100L) {
                                lastReportMs = now
                                callbacks.onUploadProgress(
                                    UploadProgress(
                                        fileName = safeDisplayName,
                                        bytesTransferred = bytesWritten,
                                        totalBytes = totalLen,
                                        bytesPerSecond = calcSpeed(bytesWritten, startedAt)
                                    )
                                )
                            }
                        }
                    }
                    if (totalLen >= 0L && bytesWritten != totalLen) {
                        tempFile.delete()
                        callbacks.onUploadProgress(
                            UploadProgress(safeDisplayName, bytesWritten, totalLen, 0L, failed = true, errorMessage = "上传中断")
                        )
                        return HttpResponse.error(400, "上传数据不完整（连接已断开）")
                    }
                } catch (e: Exception) {
                    tempFile.delete()
                    callbacks.onUploadProgress(
                        UploadProgress(safeDisplayName, bytesWritten, totalLen, 0L, failed = true, errorMessage = e.message)
                    )
                    throw e
                }

                val saved = fileRepository.commitTempFile(tempFile, safeDisplayName)
                val meta = fileRepository.toStoredFile(saved) { f ->
                    callbacks.inspectApk(f.absolutePath, f.name, f.lastModified(), f.length())
                }
                uploaded.add(meta)
                callbacks.onUploadProgress(
                    UploadProgress(saved.name, saved.length(), saved.length(), calcSpeed(saved.length(), startedAt), completed = true)
                )
                callbacks.onFileUploaded(meta, saved.absolutePath)
            }

            callbacks.onFilesChanged()
            return HttpResponse.json(
                201,
                JsonCodec.stringify(
                    mapOf(
                        "ok" to true,
                        "files" to uploaded.map { fileToMap(it) }
                    )
                )
            )
        } catch (e: SecurityException) {
            return HttpResponse.error(403, e.message ?: "禁止访问")
        } catch (e: IOException) {
            return HttpResponse.error(500, "保存文件失败: ${e.message ?: "I/O 错误"}")
        }
    }

    private fun handleDownload(request: HttpRequest): HttpResponse {
        val name = request.queryParams["name"] ?: return HttpResponse.error(400, "缺少文件名参数")
        val file = fileRepository.resolveSafeExistingFile(name)
            ?: return HttpResponse.error(404, "文件不存在")

        val totalLen = file.length()
        val encoded = URLEncoder.encode(file.name, "UTF-8").replace("+", "%20")
        val range = HttpParser.parseRangeHeader(request.header("range"), totalLen)
        val headers = LinkedHashMap<String, String>()
        headers["Accept-Ranges"] = "bytes"
        headers["Content-Disposition"] = "attachment; filename*=UTF-8''$encoded"

        val contentType = guessContentType(file.name)
        if (request.method == HttpMethod.HEAD) {
            return HttpResponse(
                statusCode = 200,
                reasonPhrase = "OK",
                contentType = contentType,
                bodyBytes = ByteArray(0),
                contentLength = totalLen,
                headers = headers
            )
        }

        if (request.header("range") != null && range == null && totalLen > 0L) {
            return HttpResponse.empty(416, mapOf("Content-Range" to "bytes */$totalLen"))
        }

        val fis = FileInputStream(file)
        return if (range != null) {
            if (range.start > 0L) {
                var skipped = 0L
                while (skipped < range.start) {
                    val s = fis.skip(range.start - skipped)
                    if (s <= 0L) break
                    skipped += s
                }
            }
            headers["Content-Range"] = "bytes ${range.start}-${range.endInclusive}/$totalLen"
            HttpResponse(
                statusCode = 206,
                reasonPhrase = "Partial Content",
                contentType = contentType,
                bodyStream = HttpParser.BoundedInputStream(fis, range.length),
                contentLength = range.length,
                headers = headers
            )
        } else {
            HttpResponse(
                statusCode = 200,
                reasonPhrase = "OK",
                contentType = contentType,
                bodyStream = fis,
                contentLength = totalLen,
                headers = headers
            )
        }
    }

    private fun handleApkIcon(request: HttpRequest): HttpResponse {
        val name = request.queryParams["name"] ?: return HttpResponse.error(400, "缺少文件名参数")
        val file = fileRepository.resolveSafeExistingFile(name)
            ?: return HttpResponse.error(404, "文件不存在")
        val icon = callbacks.getApkIconPng(file.absolutePath, file.name, file.lastModified(), file.length())
            ?: return HttpResponse.error(404, "无可用图标")
        return HttpResponse(
            statusCode = 200,
            reasonPhrase = "OK",
            contentType = "image/png",
            bodyBytes = icon,
            headers = mapOf("Cache-Control" to "private, max-age=3600")
        )
    }

    private fun handleRename(request: HttpRequest): HttpResponse {
        val body = readBodyJson(request) ?: return HttpResponse.error(400, "无效的 JSON 请求体")
        val oldName = body["oldName"]?.toString() ?: return HttpResponse.error(400, "缺少 oldName")
        val newName = body["newName"]?.toString() ?: return HttpResponse.error(400, "缺少 newName")

        val res = fileRepository.renameFile(oldName, newName)
        return res.fold(
            onSuccess = { renamed ->
                callbacks.onFilesChanged()
                val stored = fileRepository.toStoredFile(renamed) { f ->
                    callbacks.inspectApk(f.absolutePath, f.name, f.lastModified(), f.length())
                }
                HttpResponse.json(200, JsonCodec.stringify(mapOf("ok" to true, "file" to fileToMap(stored))))
            },
            onFailure = { err ->
                val status = when (err) {
                    is NoSuchFileException -> 404
                    is IllegalStateException -> 409
                    is SecurityException -> 403
                    else -> 400
                }
                HttpResponse.error(status, err.message ?: "重命名失败")
            }
        )
    }

    private fun handleDelete(request: HttpRequest): HttpResponse {
        val name = request.queryParams["name"]
            ?: readBodyJson(request)?.get("name")?.toString()
            ?: return HttpResponse.error(400, "缺少文件名参数")

        val deleted = fileRepository.deleteFile(name)
        if (!deleted) return HttpResponse.error(404, "文件不存在或无法删除")
        callbacks.onFilesChanged()
        return HttpResponse.json(200, JsonCodec.stringify(mapOf("ok" to true)))
    }

    private fun handleInstall(request: HttpRequest): HttpResponse {
        val body = readBodyJson(request) ?: return HttpResponse.error(400, "无效的 JSON 请求体")
        val name = body["name"]?.toString() ?: return HttpResponse.error(400, "缺少 name")
        val fixExtension = body["fixExtension"] == true

        var file = fileRepository.resolveSafeExistingFile(name)
            ?: return HttpResponse.error(404, "文件不存在")
        var autoRenamed = false

        val suggested = FileRepository.detectMisnamedApkTarget(file.name)
        if (suggested != null && fixExtension) {
            val targetUnique = fileRepository.allocateUniqueFile(suggested).name
            val renamed = fileRepository.renameFile(file.name, targetUnique)
            if (renamed.isSuccess) {
                file = renamed.getOrThrow()
                autoRenamed = true
                callbacks.onFilesChanged()
            } else {
                return HttpResponse.error(500, "重命名 .apk 失败: ${renamed.exceptionOrNull()?.message}")
            }
        } else if (!file.name.lowercase(Locale.ROOT).endsWith(".apk")) {
            return HttpResponse.error(400, "仅支持直接安装 .apk 文件，如为 .apk.1 请先修复后缀")
        }

        val result = callbacks.onInstallRequested(file.absolutePath, file.name, autoRenamed)
        val payload = linkedMapOf<String, Any?>(
            "ok" to result.accepted,
            "dispatchedImmediately" to result.dispatchedImmediately,
            "message" to result.message,
            "finalFileName" to (result.finalFileName ?: file.name)
        )
        return HttpResponse.json(if (result.accepted) 200 else 400, JsonCodec.stringify(payload))
    }

    private fun handleStatic(request: HttpRequest): HttpResponse {
        val cleanPath = when (request.path) {
            "/", "/index.html" -> "index.html"
            else -> request.path.trimStart('/')
        }
        if (cleanPath.contains("..") || cleanPath.contains('\\')) {
            return HttpResponse.error(403, "Forbidden")
        }
        val asset = callbacks.getStaticAsset(cleanPath)
            ?: return HttpResponse.error(404, "Not Found")
        if (request.method == HttpMethod.HEAD) {
            asset.stream.close()
            return HttpResponse(200, "OK", asset.contentType, ByteArray(0), contentLength = asset.contentLength)
        }
        return HttpResponse(
            statusCode = 200,
            reasonPhrase = "OK",
            contentType = asset.contentType,
            bodyStream = asset.stream,
            contentLength = asset.contentLength
        )
    }

    private fun fileToMap(file: StoredFile): Map<String, Any?> {
        val map = linkedMapOf<String, Any?>(
            "name" to file.name,
            "sizeBytes" to file.sizeBytes,
            "lastModifiedMs" to file.lastModifiedMs,
            "extension" to file.extension,
            "category" to file.category,
            "needsApkRename" to file.needsApkRename,
            "suggestedApkName" to file.suggestedApkName
        )
        file.apkMeta?.let { meta ->
            val encodedName = URLEncoder.encode(file.name, "UTF-8")
            map["apk"] = linkedMapOf(
                "appName" to meta.appName,
                "packageName" to meta.packageName,
                "versionName" to meta.versionName,
                "versionCode" to meta.versionCode,
                "iconUrl" to if (meta.hasIcon) "/api/files/icon?name=$encodedName&t=${file.lastModifiedMs}" else null
            )
        }
        return map
    }

    private fun readBodyJson(request: HttpRequest): Map<String, Any?>? {
        val maxJsonBytes = 64 * 1024
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (true) {
            val n = request.bodyStream.read(buf)
            if (n == -1) break
            if (out.size() + n > maxJsonBytes) return null
            out.write(buf, 0, n)
        }
        val text = out.toString("UTF-8")
        if (text.isBlank()) return emptyMap()
        return JsonCodec.parseObject(text)
    }

    private fun calcSpeed(bytes: Long, startedAtMs: Long): Long {
        val elapsed = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(1L)
        return (bytes * 1000L) / elapsed
    }

    private fun corsHeaders(): Map<String, String> = mapOf(
        "Access-Control-Allow-Origin" to "*",
        "Access-Control-Allow-Methods" to "GET, POST, PUT, DELETE, HEAD, OPTIONS",
        "Access-Control-Allow-Headers" to "Content-Type, X-Auth-Token, X-File-Name, Range"
    )

    companion object {
        fun guessContentType(fileName: String): String {
            return when (fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
                "html", "htm" -> "text/html; charset=utf-8"
                "css" -> "text/css; charset=utf-8"
                "js" -> "application/javascript; charset=utf-8"
                "json" -> "application/json; charset=utf-8"
                "svg" -> "image/svg+xml"
                "png" -> "image/png"
                "jpg", "jpeg" -> "image/jpeg"
                "gif" -> "image/gif"
                "webp" -> "image/webp"
                "apk" -> "application/vnd.android.package-archive"
                "mp4" -> "video/mp4"
                "mkv" -> "video/x-matroska"
                "mp3" -> "audio/mpeg"
                "pdf" -> "application/pdf"
                "txt", "log", "md" -> "text/plain; charset=utf-8"
                "zip" -> "application/zip"
                else -> "application/octet-stream"
            }
        }
    }
}
