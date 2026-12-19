package com.tvfileserver.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.tvfileserver.R
import com.tvfileserver.TvFileServerApp
import com.tvfileserver.server.FileRepository
import com.tvfileserver.server.StoredFile
import com.tvfileserver.server.UploadProgress
import com.tvfileserver.service.FileServerService
import com.tvfileserver.service.ServerEventBus
import com.tvfileserver.util.ApkHelper
import com.tvfileserver.util.FormatUtils
import com.tvfileserver.util.NetworkUtils
import com.tvfileserver.util.QrCodeGenerator
import java.io.File
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity(), ServerEventBus.Listener {
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val uiHandler = Handler(Looper.getMainLooper())

    private lateinit var statusDot: View
    private lateinit var tvStatus: TextView
    private lateinit var ivQrCode: ImageView
    private lateinit var tvServerUrl: TextView
    private lateinit var tvPinBadge: TextView
    private lateinit var btnSwitchIp: TextView
    private lateinit var btnToggleServer: TextView
    private lateinit var btnSettings: TextView
    private lateinit var btnInstallPerm: TextView

    private lateinit var tvFilesTitle: TextView
    private lateinit var tvStorage: TextView
    private lateinit var btnRefresh: TextView
    private lateinit var uploadBanner: LinearLayout
    private lateinit var tvUploadName: TextView
    private lateinit var tvUploadStats: TextView
    private lateinit var pbUpload: ProgressBar
    private lateinit var rvFiles: RecyclerView
    private lateinit var tvEmpty: TextView

    private lateinit var adapter: FileListAdapter
    private var lanAddresses: List<NetworkUtils.LanAddress> = emptyList()
    private var selectedIpIndex = 0
    private var lastRenderedUrl: String? = null
    private var currentPort = 8080
    private var serverRunning = false

    private val hideBannerRunnable = Runnable {
        uploadBanner.visibility = View.GONE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        setupListeners()
        requestNotificationPermissionIfNeeded()

        ServerEventBus.addListener(this)
        FileServerService.start(this)
        refreshNetworkAndUrl()
        refreshFiles()
        handleInstallIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleInstallIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        ServerEventBus.isUiVisible = true
        updateInstallPermissionBanner()
        updatePinBadge()
        refreshNetworkAndUrl()
        refreshFiles()
    }

    override fun onPause() {
        ServerEventBus.isUiVisible = false
        super.onPause()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(hideBannerRunnable)
        ServerEventBus.removeListener(this)
        bgExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun bindViews() {
        statusDot = findViewById(R.id.statusDot)
        tvStatus = findViewById(R.id.tvStatus)
        ivQrCode = findViewById(R.id.ivQrCode)
        tvServerUrl = findViewById(R.id.tvServerUrl)
        tvPinBadge = findViewById(R.id.tvPinBadge)
        btnSwitchIp = findViewById(R.id.btnSwitchIp)
        btnToggleServer = findViewById(R.id.btnToggleServer)
        btnSettings = findViewById(R.id.btnSettings)
        btnInstallPerm = findViewById(R.id.btnInstallPerm)

        tvFilesTitle = findViewById(R.id.tvFilesTitle)
        tvStorage = findViewById(R.id.tvStorage)
        btnRefresh = findViewById(R.id.btnRefresh)
        uploadBanner = findViewById(R.id.uploadBanner)
        tvUploadName = findViewById(R.id.tvUploadName)
        tvUploadStats = findViewById(R.id.tvUploadStats)
        pbUpload = findViewById(R.id.pbUpload)
        rvFiles = findViewById(R.id.rvFiles)
        tvEmpty = findViewById(R.id.tvEmpty)

        adapter = FileListAdapter { storedFile ->
            val repo = activeRepo()
            FileActionDialog.show(this, repo, storedFile) { refreshFiles() }
        }
        rvFiles.layoutManager = LinearLayoutManager(this)
        rvFiles.adapter = adapter
    }

    private fun setupListeners() {
        btnSwitchIp.setOnClickListener {
            if (lanAddresses.size > 1) {
                selectedIpIndex = (selectedIpIndex + 1) % lanAddresses.size
                refreshNetworkAndUrl(forceRescan = false)
            }
        }

        btnToggleServer.setOnClickListener {
            if (serverRunning) {
                FileServerService.stop(this)
            } else {
                FileServerService.start(this)
            }
        }

        btnSettings.setOnClickListener {
            val cfg = (application as TvFileServerApp).config
            SettingsDialog.show(this, cfg) { portChanged ->
                updatePinBadge()
                FileServerService.reloadConfig(this)
                if (portChanged && serverRunning) {
                    FileServerService.stop(this)
                    uiHandler.postDelayed({ FileServerService.start(this) }, 350)
                    Toast.makeText(this, "正在切换端口并重启服务…", Toast.LENGTH_SHORT).show()
                } else {
                    refreshFiles()
                    Toast.makeText(this, "设置已保存", Toast.LENGTH_SHORT).show()
                }
            }
        }

        btnInstallPerm.setOnClickListener {
            ApkHelper.openInstallPermissionSettings(this)
        }

        btnRefresh.setOnClickListener {
            refreshNetworkAndUrl()
            refreshFiles()
            Toast.makeText(this, "已刷新", Toast.LENGTH_SHORT).show()
        }
    }

    private fun activeRepo(): FileRepository {
        FileServerService.instance?.getFileRepository()?.let { return it }
        val (dir, label) = (application as TvFileServerApp).config.resolveStorageDir()
        return FileRepository(dir, label)
    }

    private fun updateInstallPermissionBanner() {
        val canInstall = ApkHelper.canRequestPackageInstalls(this)
        btnInstallPerm.visibility = if (canInstall) View.GONE else View.VISIBLE
    }

    private fun updatePinBadge() {
        val cfg = (application as TvFileServerApp).config
        if (cfg.pinEnabled) {
            tvPinBadge.visibility = View.VISIBLE
            tvPinBadge.text = "访问口令 PIN：${cfg.pinCode}"
        } else {
            tvPinBadge.visibility = View.GONE
        }
    }

    private fun refreshNetworkAndUrl(forceRescan: Boolean = true) {
        if (forceRescan || lanAddresses.isEmpty()) {
            lanAddresses = NetworkUtils.getLanIpv4Addresses()
            if (selectedIpIndex >= lanAddresses.size) selectedIpIndex = 0
        }
        btnSwitchIp.visibility = if (lanAddresses.size > 1) View.VISIBLE else View.GONE
        if (lanAddresses.size > 1) {
            btnSwitchIp.text = "切换地址 (${selectedIpIndex + 1}/${lanAddresses.size}) · ${lanAddresses[selectedIpIndex].interfaceName}"
        }

        val port = if (currentPort > 0) currentPort else (application as TvFileServerApp).config.preferredPort
        val ip = lanAddresses.getOrNull(selectedIpIndex)?.ip ?: "未连接局域网"
        val url = if (lanAddresses.isNotEmpty()) "http://$ip:$port" else "请检查电视网络连接"
        tvServerUrl.text = url

        if (lanAddresses.isNotEmpty() && url != lastRenderedUrl) {
            lastRenderedUrl = url
            bgExecutor.execute {
                val bmp = QrCodeGenerator.generate(url, 420)
                uiHandler.post {
                    if (bmp != null) ivQrCode.setImageBitmap(bmp)
                }
            }
        }
    }

    private fun refreshFiles() {
        bgExecutor.execute {
            val repo = activeRepo()
            val stats = repo.getStorageStats()
            val files: List<StoredFile> = repo.listFiles { file ->
                ApkHelper.inspectApk(this, file.absolutePath, file.lastModified(), file.length())
            }
            uiHandler.post {
                tvFilesTitle.text = "已接收文件 (${files.size})"
                tvStorage.text = "可用 ${FormatUtils.formatBytes(stats.freeBytes)}"
                adapter.submitList(files)
                val empty = files.isEmpty()
                tvEmpty.visibility = if (empty) View.VISIBLE else View.GONE
                rvFiles.visibility = if (empty) View.GONE else View.VISIBLE
            }
        }
    }

    private fun handleInstallIntent(intent: Intent?) {
        val path = intent?.getStringExtra(EXTRA_INSTALL_PATH) ?: return
        val name = intent.getStringExtra(EXTRA_INSTALL_NAME) ?: File(path).name
        intent.removeExtra(EXTRA_INSTALL_PATH)
        intent.removeExtra(EXTRA_INSTALL_NAME)
        showInstallConfirmDialog(path, name)
    }

    private fun showInstallConfirmDialog(filePath: String, fileName: String) {
        if (isFinishing || isDestroyed) return
        val file = File(filePath)
        if (!file.exists()) return
        val needsRename = FileRepository.detectMisnamedApkTarget(file.name) != null
        val msg = if (needsRename) {
            "收到疑似误改后缀的安装包「$fileName」，是否自动修复为 .apk 并立即安装？"
        } else {
            "是否立即安装「$fileName」？"
        }
        AlertDialog.Builder(this, R.style.Theme_TvFileServer_Dialog)
            .setTitle("安装 APK")
            .setMessage(msg)
            .setNegativeButton("稍后", null)
            .setPositiveButton("立即安装") { _, _ ->
                var target = file
                if (needsRename) {
                    val repo = activeRepo()
                    val suggested = FileRepository.detectMisnamedApkTarget(file.name)!!
                    val unique = repo.allocateUniqueFile(suggested).name
                    repo.renameFile(file.name, unique).onSuccess {
                        target = it
                        refreshFiles()
                    }
                }
                FileActionDialog.installWithFeedback(this, target)
            }
            .show()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
            }
        }
    }

    // ServerEventBus.Listener
    override fun onServerStateChanged(running: Boolean, port: Int, error: String?) {
        serverRunning = running
        if (port > 0) currentPort = port
        statusDot.setBackgroundResource(if (running) R.drawable.dot_online else R.drawable.dot_offline)
        tvStatus.text = when {
            running -> "${getString(R.string.status_running)} · 端口 $port"
            error != null -> "启动失败：$error"
            else -> getString(R.string.status_stopped)
        }
        btnToggleServer.text = getString(if (running) R.string.btn_stop_server else R.string.btn_start_server)
        refreshNetworkAndUrl(forceRescan = true)
    }

    override fun onUploadProgress(progress: UploadProgress) {
        uiHandler.removeCallbacks(hideBannerRunnable)
        uploadBanner.visibility = View.VISIBLE
        if (progress.failed) {
            tvUploadName.text = "接收失败：${progress.fileName}"
            tvUploadStats.text = progress.errorMessage ?: "中断"
            uiHandler.postDelayed(hideBannerRunnable, 3000)
            return
        }
        if (progress.completed) {
            tvUploadName.text = "已接收：${progress.fileName}"
            tvUploadStats.text = "100% · ${FormatUtils.formatBytes(progress.bytesTransferred)}"
            pbUpload.isIndeterminate = false
            pbUpload.progress = 100
            uiHandler.postDelayed(hideBannerRunnable, 2200)
            return
        }
        tvUploadName.text = "正在接收：${progress.fileName}"
        if (progress.totalBytes > 0L) {
            val pct = ((progress.bytesTransferred * 100L) / progress.totalBytes).toInt().coerceIn(0, 100)
            pbUpload.isIndeterminate = false
            pbUpload.progress = pct
            tvUploadStats.text = "$pct% · ${FormatUtils.formatBytes(progress.bytesPerSecond)}/s"
        } else {
            pbUpload.isIndeterminate = true
            tvUploadStats.text = FormatUtils.formatBytes(progress.bytesTransferred)
        }
    }

    override fun onFilesChanged() {
        refreshFiles()
    }

    override fun onApkInstallPrompt(filePath: String, fileName: String, autoPrompt: Boolean) {
        if (autoPrompt) {
            showInstallConfirmDialog(filePath, fileName)
        } else {
            // Remote explicit click from Web UI: attempt direct launch if foreground & valid .apk
            val file = File(filePath)
            if (file.exists() && file.name.lowercase().endsWith(".apk") && ApkHelper.canRequestPackageInstalls(this)) {
                FileActionDialog.installWithFeedback(this, file)
            } else {
                showInstallConfirmDialog(filePath, fileName)
            }
        }
    }

    companion object {
        const val EXTRA_INSTALL_PATH = "extra_install_path"
        const val EXTRA_INSTALL_NAME = "extra_install_name"
    }
}
