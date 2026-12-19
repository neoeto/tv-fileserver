package com.tvfileserver.server

import java.io.File
import java.io.FileInputStream
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Standalone JVM runner to preview and verify the embedded Web UI locally.
 */
fun main(args: Array<String>) {
    val port = args.getOrNull(0)?.toIntOrNull() ?: 18080
    val webDir = File(args.getOrNull(1) ?: "app/src/main/assets/web")
    val uploadDir = File(args.getOrNull(2) ?: "build/dev-uploads").apply { mkdirs() }

    val pinAuth = PinAuth(enabled = false, pinCode = "1234")
    val repo = FileRepository(uploadDir, "开发测试目录")

    val callbacks = object : ServerCallbacks {
        override fun getDeviceInfo(port: Int, storage: StorageStats): DeviceInfo {
            val ips = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .map { it.hostAddress }
                .ifEmpty { listOf("127.0.0.1") }
            return DeviceInfo(
                deviceName = "客厅电视 (Dev 模拟)",
                manufacturer = "LocalTest",
                model = "SmartTV-Pro",
                androidVersion = "12",
                sdkInt = 31,
                appVersion = "1.0.0",
                port = port,
                addresses = ips,
                canInstallPackages = true,
                storage = storage
            )
        }

        override fun getStaticAsset(path: String): StaticAsset? {
            val target = File(webDir, path).canonicalFile
            if (!target.path.startsWith(webDir.canonicalPath) || !target.isFile) return null
            return StaticAsset(
                contentType = ApiRouter.guessContentType(target.name),
                stream = FileInputStream(target),
                contentLength = target.length()
            )
        }

        override fun inspectApk(filePath: String, fileName: String, lastModifiedMs: Long, sizeBytes: Long): ApkMeta? {
            val lower = fileName.lowercase()
            return if (lower.endsWith(".apk") || lower.endsWith(".apk.1")) {
                ApkMeta(
                    appName = fileName.substringBefore(".apk").ifEmpty { "测试应用" },
                    packageName = "com.demo.tvapp",
                    versionName = "1.2.3",
                    versionCode = 123L,
                    hasIcon = false
                )
            } else null
        }

        override fun getApkIconPng(filePath: String, fileName: String, lastModifiedMs: Long, sizeBytes: Long): ByteArray? = null

        override fun onUploadProgress(progress: UploadProgress) {
            if (progress.completed || progress.failed) {
                println("[UPLOAD] ${progress.fileName}: done=${progress.completed} fail=${progress.failed} bytes=${progress.bytesTransferred}")
            }
        }

        override fun onFileUploaded(storedFile: StoredFile, filePath: String) {
            println("[SAVED] $filePath (${storedFile.sizeBytes} bytes)")
        }

        override fun onFilesChanged() {
            println("[FILES] changed")
        }

        override fun onInstallRequested(filePath: String, fileName: String, autoRenamed: Boolean): InstallRequestResult {
            println("[INSTALL] $fileName (autoRenamed=$autoRenamed)")
            return InstallRequestResult(true, true, "已模拟向电视推送安装：$fileName", fileName)
        }
    }

    val server = LocalHttpServer(repo, pinAuth, callbacks)
    val bound = server.start(preferredPort = port)
    println("TvFileServer dev server running at http://127.0.0.1:$bound (webDir=${webDir.absolutePath}, uploads=${uploadDir.absolutePath})")
    Thread.currentThread().join()
}
