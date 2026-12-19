package com.tvfileserver.service

import android.os.Handler
import android.os.Looper
import com.tvfileserver.server.StoredFile
import com.tvfileserver.server.UploadProgress
import java.util.concurrent.CopyOnWriteArraySet

object ServerEventBus {
    interface Listener {
        fun onServerStateChanged(running: Boolean, port: Int, error: String?)
        fun onUploadProgress(progress: UploadProgress)
        fun onFilesChanged()
        fun onApkInstallPrompt(filePath: String, fileName: String, autoPrompt: Boolean)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    var activePort: Int = 0
        private set

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    var isUiVisible: Boolean = false

    fun addListener(listener: Listener) {
        listeners.add(listener)
        mainHandler.post { listener.onServerStateChanged(isRunning, activePort, lastError) }
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun postServerState(running: Boolean, port: Int, error: String? = null) {
        isRunning = running
        activePort = port
        lastError = error
        mainHandler.post {
            listeners.forEach { it.onServerStateChanged(running, port, error) }
        }
    }

    fun postUploadProgress(progress: UploadProgress) {
        mainHandler.post {
            listeners.forEach { it.onUploadProgress(progress) }
        }
    }

    fun postFilesChanged() {
        mainHandler.post {
            listeners.forEach { it.onFilesChanged() }
        }
    }

    fun postApkInstallPrompt(filePath: String, fileName: String, autoPrompt: Boolean) {
        mainHandler.post {
            listeners.forEach { it.onApkInstallPrompt(filePath, fileName, autoPrompt) }
        }
    }

    fun postApkUploaded(storedFile: StoredFile, filePath: String, shouldAutoPrompt: Boolean) {
        if (shouldAutoPrompt && (storedFile.extension == "apk" || storedFile.needsApkRename)) {
            postApkInstallPrompt(filePath, storedFile.name, true)
        }
    }
}
