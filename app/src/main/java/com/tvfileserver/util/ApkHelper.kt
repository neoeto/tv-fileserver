package com.tvfileserver.util

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.tvfileserver.server.ApkMeta
import com.tvfileserver.server.FileRepository
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

object ApkHelper {
    private const val APK_MIME = "application/vnd.android.package-archive"

    fun canRequestPackageInstalls(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun openInstallPermissionSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
                .onFailure {
                    runCatching {
                        context.startActivity(
                            Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }
        }
    }

    fun inspectApk(context: Context, filePath: String, lastModifiedMs: Long, sizeBytes: Long): ApkMeta? {
        val file = File(filePath)
        if (!file.exists() || !file.isFile) return null
        return try {
            val pm = context.packageManager
            @Suppress("DEPRECATION")
            val pkgInfo = pm.getPackageArchiveInfo(filePath, 0) ?: return null
            val appInfo = pkgInfo.applicationInfo ?: return null
            // Crucial fix for Chinese smart TV ROMs: without sourceDir/publicSourceDir, label & icon fail to resolve
            appInfo.sourceDir = filePath
            appInfo.publicSourceDir = filePath

            val appName = runCatching { pm.getApplicationLabel(appInfo)?.toString() }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: file.name
            val versionName = pkgInfo.versionName ?: ""
            @Suppress("DEPRECATION")
            val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode
            } else {
                pkgInfo.versionCode.toLong()
            }

            val iconFile = iconCacheFile(context, file.name, lastModifiedMs, sizeBytes)
            val hasIcon = if (iconFile.exists() && iconFile.length() > 0L) {
                true
            } else {
                extractAndCacheIcon(pm, appInfo, iconFile)
            }

            ApkMeta(
                appName = appName,
                packageName = pkgInfo.packageName ?: "",
                versionName = versionName,
                versionCode = versionCode,
                hasIcon = hasIcon
            )
        } catch (_: Exception) {
            null
        }
    }

    fun getIconPngBytes(context: Context, filePath: String, fileName: String, lastModifiedMs: Long, sizeBytes: Long): ByteArray? {
        val iconFile = iconCacheFile(context, fileName, lastModifiedMs, sizeBytes)
        if (iconFile.exists() && iconFile.length() > 0L) {
            return runCatching { iconFile.readBytes() }.getOrNull()
        }
        inspectApk(context, filePath, lastModifiedMs, sizeBytes)
        return if (iconFile.exists() && iconFile.length() > 0L) {
            runCatching { iconFile.readBytes() }.getOrNull()
        } else null
    }

    fun getCachedIconFile(context: Context, fileName: String, lastModifiedMs: Long, sizeBytes: Long): File? {
        val f = iconCacheFile(context, fileName, lastModifiedMs, sizeBytes)
        return if (f.exists() && f.length() > 0L) f else null
    }

    fun launchApkInstall(context: Context, apkFile: File): Result<Unit> {
        if (!apkFile.exists()) return Result.failure(IllegalArgumentException("安装包不存在"))
        if (!canRequestPackageInstalls(context)) {
            openInstallPermissionSettings(context)
            return Result.failure(IllegalStateException("请先在系统设置中开启「允许安装未知应用」"))
        }
        return try {
            val uri: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
            } else {
                Uri.fromFile(apkFile)
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, APK_MIME)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun buildInstallIntentOrNull(context: Context, apkFile: File): Intent? {
        return try {
            val uri: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
            } else {
                Uri.fromFile(apkFile)
            }
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, APK_MIME)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun isApkLike(fileName: String): Boolean {
        return fileName.lowercase().endsWith(".apk") ||
            FileRepository.detectMisnamedApkTarget(fileName) != null
    }

    private fun iconCacheFile(context: Context, fileName: String, lastModifiedMs: Long, sizeBytes: Long): File {
        val dir = File(context.cacheDir, "apk_icons").apply { mkdirs() }
        val key = "${fileName}_${lastModifiedMs}_${sizeBytes}".hashCode().toUInt().toString(16)
        return File(dir, "$key.png")
    }

    private fun extractAndCacheIcon(
        pm: PackageManager,
        appInfo: android.content.pm.ApplicationInfo,
        target: File
    ): Boolean {
        return try {
            val drawable = pm.getApplicationIcon(appInfo)
            val bitmap = drawableToBitmap(drawable, 96)
            val baos = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 90, baos)
            FileOutputStream(target).use { it.write(baos.toByteArray()) }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun drawableToBitmap(drawable: Drawable, targetSize: Int): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return Bitmap.createScaledBitmap(drawable.bitmap, targetSize, targetSize, true)
        }
        val bitmap = Bitmap.createBitmap(targetSize, targetSize, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bitmap
    }
}
