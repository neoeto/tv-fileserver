package com.tvfileserver.server

import java.io.InputStream

/**
 * Platform bridge implemented by Android (or a JVM test harness).
 */
interface ServerCallbacks {
    fun getDeviceInfo(port: Int, storage: StorageStats): DeviceInfo

    fun getStaticAsset(path: String): StaticAsset?

    fun inspectApk(filePath: String, fileName: String, lastModifiedMs: Long, sizeBytes: Long): ApkMeta?

    fun getApkIconPng(filePath: String, fileName: String, lastModifiedMs: Long, sizeBytes: Long): ByteArray?

    fun onUploadProgress(progress: UploadProgress)

    fun onFileUploaded(storedFile: StoredFile, filePath: String)

    fun onFilesChanged()

    fun onInstallRequested(filePath: String, fileName: String, autoRenamed: Boolean): InstallRequestResult

    fun onServerStarted(port: Int) {}

    fun onServerStopped() {}
}

data class StaticAsset(
    val contentType: String,
    val stream: InputStream,
    val contentLength: Long = -1L
)
