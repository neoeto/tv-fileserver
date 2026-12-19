package com.tvfileserver.server

import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID

/**
 * Manages safe file storage on disk with atomic staging, deduplication,
 * path traversal protection, and Chinese smart-TV `.apk.1` detection.
 */
class FileRepository(
    baseDirectory: File,
    private val storageLabel: String = "应用内部存储"
) {
    @Volatile
    var baseDir: File = baseDirectory
        private set

    private val tmpDirName = ".tmp"

    init {
        ensureDirs()
        cleanupTempFiles()
    }

    @Synchronized
    fun updateBaseDir(newDir: File, newLabel: String = storageLabel) {
        baseDir = newDir
        ensureDirs()
        cleanupTempFiles()
    }

    private fun ensureDirs() {
        if (!baseDir.exists()) baseDir.mkdirs()
        val tmp = File(baseDir, tmpDirName)
        if (!tmp.exists()) tmp.mkdirs()
    }

    fun cleanupTempFiles() {
        val tmp = File(baseDir, tmpDirName)
        if (tmp.isDirectory) {
            tmp.listFiles()?.forEach { runCatching { it.delete() } }
        }
    }

    fun createTempFile(): File {
        ensureDirs()
        return File(File(baseDir, tmpDirName), "${UUID.randomUUID()}.part")
    }

    fun resolveSafeExistingFile(rawName: String): File? {
        val safe = sanitizeFileName(rawName) ?: return null
        if (safe != rawName.trim()) return null
        val target = File(baseDir, safe)
        if (!isDirectChild(target)) return null
        return if (target.exists() && target.isFile) target else null
    }

    @Synchronized
    fun commitTempFile(tempFile: File, desiredName: String): File {
        ensureDirs()
        val safeName = sanitizeFileName(desiredName) ?: "upload_${System.currentTimeMillis()}"
        val target = allocateUniqueFile(safeName)
        if (!isDirectChild(target)) {
            tempFile.delete()
            throw SecurityException("Illegal destination path")
        }
        if (!tempFile.renameTo(target)) {
            // Fallback copy if cross-device move fails
            try {
                tempFile.inputStream().use { input ->
                    target.outputStream().use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                }
            } catch (e: IOException) {
                target.delete()
                throw e
            } finally {
                tempFile.delete()
            }
        }
        target.setLastModified(System.currentTimeMillis())
        return target
    }

    @Synchronized
    fun renameFile(oldName: String, requestedNewName: String): Result<File> {
        val source = resolveSafeExistingFile(oldName)
            ?: return Result.failure(NoSuchFileException(File(baseDir, oldName), reason = "文件不存在"))
        val safeNew = sanitizeFileName(requestedNewName)
            ?: return Result.failure(IllegalArgumentException("文件名包含非法字符或为空"))
        if (source.name == safeNew) return Result.success(source)

        val candidate = File(baseDir, safeNew)
        if (!isDirectChild(candidate)) {
            return Result.failure(SecurityException("非法目标路径"))
        }
        if (candidate.exists()) {
            return Result.failure(IllegalStateException("目标文件名已存在: $safeNew"))
        }
        return if (source.renameTo(candidate)) {
            Result.success(candidate)
        } else {
            Result.failure(IOException("重命名失败"))
        }
    }

    @Synchronized
    fun deleteFile(name: String): Boolean {
        val target = resolveSafeExistingFile(name) ?: return false
        return target.delete()
    }

    fun listFiles(apkInspector: ((File) -> ApkMeta?)? = null): List<StoredFile> {
        ensureDirs()
        val files = baseDir.listFiles() ?: return emptyList()
        return files
            .filter { it.isFile && !it.name.startsWith(".") }
            .map { toStoredFile(it, apkInspector) }
            .sortedWith(
                compareByDescending<StoredFile> { it.category == "apk" || it.needsApkRename }
                    .thenByDescending { it.lastModifiedMs }
            )
    }

    fun toStoredFile(file: File, apkInspector: ((File) -> ApkMeta?)? = null): StoredFile {
        val name = file.name
        val lower = name.lowercase(Locale.ROOT)
        val ext = extractExtension(lower)
        val suggestedApk = detectMisnamedApkTarget(name)
        val needsRename = suggestedApk != null
        val isApk = ext == "apk"
        val category = classifyCategory(ext, needsRename)
        val apkMeta = if ((isApk || needsRename) && apkInspector != null) {
            runCatching { apkInspector(file) }.getOrNull()
        } else {
            null
        }
        return StoredFile(
            name = name,
            sizeBytes = file.length(),
            lastModifiedMs = file.lastModified(),
            extension = ext,
            category = category,
            needsApkRename = needsRename,
            suggestedApkName = suggestedApk,
            apkMeta = apkMeta
        )
    }

    fun getStorageStats(): StorageStats {
        ensureDirs()
        val total = baseDir.totalSpace.coerceAtLeast(0L)
        val free = baseDir.usableSpace.coerceAtLeast(0L)
        val used = (total - free).coerceAtLeast(0L)
        return StorageStats(
            totalBytes = total,
            freeBytes = free,
            usedBytes = used,
            storagePath = baseDir.absolutePath,
            storageLabel = storageLabel
        )
    }

    fun allocateUniqueFile(safeName: String): File {
        val direct = File(baseDir, safeName)
        if (!direct.exists()) return direct

        val (stem, suffix) = splitStemAndSuffix(safeName)
        var index = 1
        while (index < 10_000) {
            val candidate = File(baseDir, "$stem ($index)$suffix")
            if (!candidate.exists()) return candidate
            index++
        }
        return File(baseDir, "${stem}_${System.currentTimeMillis()}$suffix")
    }

    private fun isDirectChild(candidate: File): Boolean {
        return try {
            val baseCanonical = baseDir.canonicalFile
            val parentCanonical = candidate.canonicalFile.parentFile ?: return false
            parentCanonical == baseCanonical
        } catch (_: IOException) {
            false
        }
    }

    companion object {
        private val APK_MISNAMED_REGEX = Regex("""(?i)^(.+\.apk)(\.\d+|\.bak|\.txt|\.bin|\.rename)$""")

        fun sanitizeFileName(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            // Strip any path prefix sent by legacy browsers or malicious clients
            var name = raw.replace('\\', '/').substringAfterLast('/').trim()
            // Remove control chars, null bytes, and filesystem reserved chars
            val cleaned = buildString(name.length) {
                for (ch in name) {
                    if (ch.code < 0x20 || ch == '\u007F') continue
                    if (ch in charArrayOf(':', '*', '?', '"', '<', '>', '|', '/', '\\')) continue
                    append(ch)
                }
            }.trim().trimStart('.')

            if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return null
            if (cleaned.contains("..")) {
                // Keep legitimate names like "a..b.apk"? Safer to collapse double dots
                name = cleaned.replace(Regex("""\.{2,}"""), ".")
                if (name.isEmpty() || name == ".") return null
                return limitLength(name)
            }
            return limitLength(cleaned)
        }

        private fun limitLength(name: String, maxChars: Int = 180): String {
            if (name.length <= maxChars) return name
            val (stem, suffix) = splitStemAndSuffix(name)
            val keep = (maxChars - suffix.length).coerceAtLeast(16)
            return stem.take(keep) + suffix
        }

        fun detectMisnamedApkTarget(fileName: String): String? {
            val match = APK_MISNAMED_REGEX.matchEntire(fileName) ?: return null
            return match.groupValues[1]
        }

        fun splitStemAndSuffix(name: String): Pair<String, String> {
            val lower = name.lowercase(Locale.ROOT)
            val misnamed = APK_MISNAMED_REGEX.matchEntire(name)
            if (misnamed != null) {
                val baseApk = misnamed.groupValues[1]
                val extra = misnamed.groupValues[2]
                return baseApk.removeSuffix(".apk").removeSuffix(".APK") to (".apk$extra")
            }
            val dot = lower.lastIndexOf('.')
            return if (dot > 0) {
                name.substring(0, dot) to name.substring(dot)
            } else {
                name to ""
            }
        }

        private fun extractExtension(lowerName: String): String {
            val dot = lowerName.lastIndexOf('.')
            return if (dot in 1 until lowerName.length - 1) {
                lowerName.substring(dot + 1)
            } else {
                ""
            }
        }

        private fun classifyCategory(ext: String, needsApkRename: Boolean): String {
            if (ext == "apk" || ext == "xapk" || ext == "apks" || needsApkRename) return "apk"
            return when (ext) {
                "mp4", "mkv", "avi", "mov", "wmv", "flv", "webm", "ts", "m3u8" -> "video"
                "jpg", "jpeg", "png", "gif", "webp", "bmp", "svg" -> "image"
                "mp3", "flac", "wav", "aac", "ogg", "m4a" -> "audio"
                "zip", "rar", "7z", "tar", "gz" -> "archive"
                "txt", "md", "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "json", "xml", "log" -> "doc"
                else -> "other"
            }
        }
    }
}
