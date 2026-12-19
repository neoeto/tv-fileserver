package com.tvfileserver.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.tvfileserver.BuildConfig
import com.tvfileserver.R
import com.tvfileserver.TvFileServerApp
import com.tvfileserver.server.ApkMeta
import com.tvfileserver.server.ApiRouter
import com.tvfileserver.server.DeviceInfo
import com.tvfileserver.server.FileRepository
import com.tvfileserver.server.InstallRequestResult
import com.tvfileserver.server.LocalHttpServer
import com.tvfileserver.server.PinAuth
import com.tvfileserver.server.ServerCallbacks
import com.tvfileserver.server.StaticAsset
import com.tvfileserver.server.StorageStats
import com.tvfileserver.server.StoredFile
import com.tvfileserver.server.UploadProgress
import com.tvfileserver.ui.MainActivity
import com.tvfileserver.util.ApkHelper
import com.tvfileserver.util.NetworkUtils
import java.io.File

class FileServerService : Service() {
    private var httpServer: LocalHttpServer? = null
    private var fileRepository: FileRepository? = null
    private var pinAuth: PinAuth? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopHttpServer()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RELOAD_CONFIG -> {
                applyLiveConfig()
                return START_STICKY
            }
            else -> {
                startInForeground("正在启动局域网文件服务…")
                startHttpServer()
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        stopHttpServer()
        releaseWifiLock()
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun getFileRepository(): FileRepository? = fileRepository

    private fun startHttpServer() {
        val app = application as TvFileServerApp
        val cfg = app.config
        val (storageDir, label) = cfg.resolveStorageDir()

        val existing = httpServer
        if (existing != null && existing.isRunning()) {
            applyLiveConfig()
            ServerEventBus.postServerState(true, existing.boundPort)
            updateForegroundNotification(existing.boundPort)
            return
        }

        val repo = FileRepository(storageDir, label)
        val auth = PinAuth(enabled = cfg.pinEnabled, pinCode = cfg.pinCode)
        fileRepository = repo
        pinAuth = auth

        val server = LocalHttpServer(repo, auth, buildCallbacks())
        httpServer = server

        Thread {
            try {
                acquireWifiLock()
                val bound = server.start(preferredPort = cfg.preferredPort, maxPortFallback = 15)
                ServerEventBus.postServerState(true, bound, null)
                updateForegroundNotification(bound)
            } catch (e: Exception) {
                releaseWifiLock()
                ServerEventBus.postServerState(false, 0, e.message ?: "启动 HTTP 服务失败")
                stopForegroundCompat()
                stopSelf()
            }
        }.start()
    }

    private fun applyLiveConfig() {
        val cfg = (application as TvFileServerApp).config
        val (dir, label) = cfg.resolveStorageDir()
        fileRepository?.updateBaseDir(dir, label)
        pinAuth?.updateConfig(cfg.pinEnabled, cfg.pinCode)
        ServerEventBus.postFilesChanged()
    }

    private fun stopHttpServer() {
        runCatching { httpServer?.stop() }
        httpServer = null
        releaseWifiLock()
        ServerEventBus.postServerState(false, 0, null)
    }

    private fun buildCallbacks(): ServerCallbacks = object : ServerCallbacks {
        override fun getDeviceInfo(port: Int, storage: StorageStats): DeviceInfo {
            val addresses = NetworkUtils.getLanIpv4Addresses().map { it.ip }
            val model = Build.MODEL ?: "Android TV"
            val manufacturer = Build.MANUFACTURER ?: ""
            val title = if (manufacturer.isNotBlank() && !model.startsWith(manufacturer, ignoreCase = true)) {
                "$manufacturer $model"
            } else {
                model
            }
            return DeviceInfo(
                deviceName = title,
                manufacturer = manufacturer,
                model = model,
                androidVersion = Build.VERSION.RELEASE ?: "",
                sdkInt = Build.VERSION.SDK_INT,
                appVersion = BuildConfig.VERSION_NAME,
                port = port,
                addresses = addresses.ifEmpty { listOf("127.0.0.1") },
                canInstallPackages = ApkHelper.canRequestPackageInstalls(this@FileServerService),
                storage = storage
            )
        }

        override fun getStaticAsset(path: String): StaticAsset? {
            return try {
                val assetPath = "web/$path"
                val stream = assets.open(assetPath)
                val length = runCatching { assets.openFd(assetPath).use { it.length } }.getOrDefault(-1L)
                StaticAsset(ApiRouter.guessContentType(path), stream, length)
            } catch (_: Exception) {
                null
            }
        }

        override fun inspectApk(filePath: String, fileName: String, lastModifiedMs: Long, sizeBytes: Long): ApkMeta? {
            return ApkHelper.inspectApk(this@FileServerService, filePath, lastModifiedMs, sizeBytes)
        }

        override fun getApkIconPng(filePath: String, fileName: String, lastModifiedMs: Long, sizeBytes: Long): ByteArray? {
            return ApkHelper.getIconPngBytes(this@FileServerService, filePath, fileName, lastModifiedMs, sizeBytes)
        }

        override fun onUploadProgress(progress: UploadProgress) {
            ServerEventBus.postUploadProgress(progress)
        }

        override fun onFileUploaded(storedFile: StoredFile, filePath: String) {
            val cfg = (application as TvFileServerApp).config
            val isApk = storedFile.extension == "apk" || storedFile.needsApkRename
            if (isApk && cfg.autoPromptInstall) {
                if (ServerEventBus.isUiVisible) {
                    ServerEventBus.postApkUploaded(storedFile, filePath, true)
                } else {
                    postInstallNotification(filePath, storedFile.name, "收到新安装包，点击返回电视安装")
                }
            }
        }

        override fun onFilesChanged() {
            ServerEventBus.postFilesChanged()
        }

        override fun onInstallRequested(filePath: String, fileName: String, autoRenamed: Boolean): InstallRequestResult {
            return if (ServerEventBus.isUiVisible) {
                ServerEventBus.postApkInstallPrompt(filePath, fileName, false)
                val msg = if (autoRenamed) {
                    "已自动修复后缀为 .apk，请在电视上确认安装"
                } else {
                    "已在电视上调起安装界面，请使用遥控器确认"
                }
                InstallRequestResult(true, true, msg, fileName)
            } else {
                postInstallNotification(filePath, fileName, "网页请求安装 $fileName，点击打开")
                val msg = if (autoRenamed) {
                    "已修复后缀并发送通知到电视，返回应用即可安装"
                } else {
                    "已发送安装提醒到电视，请返回「电视文件服务」确认安装"
                }
                InstallRequestResult(true, false, msg, fileName)
            }
        }
    }

    private fun acquireWifiLock() {
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            if (wifiLock == null) {
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "TvFileServer:HttpLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) wifiLock?.acquire()
        } catch (_: Exception) {
        }
    }

    private fun releaseWifiLock() {
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val serviceChannel = NotificationChannel(
                CHANNEL_SERVICE,
                getString(R.string.notification_channel_service),
                NotificationManager.IMPORTANCE_LOW
            )
            val installChannel = NotificationChannel(
                CHANNEL_INSTALL,
                getString(R.string.notification_channel_install),
                NotificationManager.IMPORTANCE_HIGH
            )
            nm.createNotificationChannel(serviceChannel)
            nm.createNotificationChannel(installChannel)
        }
    }

    private fun buildServiceNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val contentPi = PendingIntent.getActivity(this, 0, openIntent, piFlags)

        return NotificationCompat.Builder(this, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_app_logo)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentPi)
            .build()
    }

    private fun startInForeground(text: String) {
        val notification = buildServiceNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_SERVICE_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_SERVICE_ID, notification)
        }
    }

    private fun updateForegroundNotification(port: Int) {
        val ip = NetworkUtils.getLanIpv4Addresses().firstOrNull()?.ip ?: "127.0.0.1"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_SERVICE_ID, buildServiceNotification("访问地址：http://$ip:$port"))
    }

    private fun postInstallNotification(filePath: String, fileName: String, text: String) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_INSTALL_PATH, filePath)
            putExtra(MainActivity.EXTRA_INSTALL_NAME, fileName)
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val pi = PendingIntent.getActivity(this, filePath.hashCode(), openIntent, piFlags)

        val notification = NotificationCompat.Builder(this, CHANNEL_INSTALL)
            .setSmallIcon(R.drawable.ic_app_logo)
            .setContentTitle("APK 已就绪：$fileName")
            .setContentText(text)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pi)
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_INSTALL_BASE_ID + (File(filePath).name.hashCode() and 0x7FF), notification)
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    companion object {
        const val ACTION_START = "com.tvfileserver.action.START"
        const val ACTION_STOP = "com.tvfileserver.action.STOP"
        const val ACTION_RELOAD_CONFIG = "com.tvfileserver.action.RELOAD_CONFIG"
        private const val CHANNEL_SERVICE = "tvfs_service"
        private const val CHANNEL_INSTALL = "tvfs_install"
        private const val NOTIF_SERVICE_ID = 1001
        private const val NOTIF_INSTALL_BASE_ID = 2000

        @Volatile
        var instance: FileServerService? = null
            private set

        fun start(context: Context) {
            val intent = Intent(context, FileServerService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, FileServerService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }

        fun reloadConfig(context: Context) {
            if (instance != null) {
                val intent = Intent(context, FileServerService::class.java).setAction(ACTION_RELOAD_CONFIG)
                context.startService(intent)
            }
        }
    }
}
