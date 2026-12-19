package com.tvfileserver.model

import android.content.Context
import android.os.Environment
import com.tvfileserver.server.PinAuth
import java.io.File

class AppConfig(private val context: Context) {
    private val prefs = context.getSharedPreferences("tv_file_server_prefs", Context.MODE_PRIVATE)

    var preferredPort: Int
        get() = prefs.getInt(KEY_PORT, DEFAULT_PORT).coerceIn(1024, 65535)
        set(value) {
            prefs.edit().putInt(KEY_PORT, value.coerceIn(1024, 65535)).apply()
        }

    var pinEnabled: Boolean
        get() = prefs.getBoolean(KEY_PIN_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_PIN_ENABLED, value).apply()
        }

    var pinCode: String
        get() {
            val saved = prefs.getString(KEY_PIN_CODE, null)
            if (saved != null && saved.matches(Regex("^\\d{4,6}$"))) return saved
            val generated = PinAuth.generatePin()
            prefs.edit().putString(KEY_PIN_CODE, generated).apply()
            return generated
        }
        set(value) {
            prefs.edit().putString(KEY_PIN_CODE, value).apply()
        }

    var autoPromptInstall: Boolean
        get() = prefs.getBoolean(KEY_AUTO_PROMPT_INSTALL, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_PROMPT_INSTALL, value).apply()
        }

    var usePublicDownloadDir: Boolean
        get() = prefs.getBoolean(KEY_PUBLIC_DOWNLOAD, false)
        set(value) {
            prefs.edit().putBoolean(KEY_PUBLIC_DOWNLOAD, value).apply()
        }

    fun resolveStorageDir(): Pair<File, String> {
        if (usePublicDownloadDir) {
            @Suppress("DEPRECATION")
            val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (downloads != null) {
                val target = File(downloads, "TvFileServer")
                if (target.exists() || target.mkdirs()) {
                    if (target.canWrite()) {
                        return target to "公共 Download/TvFileServer"
                    }
                }
            }
        }
        val ext = context.getExternalFilesDir("uploads")
        if (ext != null && (ext.exists() || ext.mkdirs())) {
            return ext to "应用专属目录"
        }
        val internal = File(context.filesDir, "uploads").apply { mkdirs() }
        return internal to "应用内部存储"
    }

    companion object {
        const val DEFAULT_PORT = 8080
        private const val KEY_PORT = "preferred_port"
        private const val KEY_PIN_ENABLED = "pin_enabled"
        private const val KEY_PIN_CODE = "pin_code"
        private const val KEY_AUTO_PROMPT_INSTALL = "auto_prompt_install"
        private const val KEY_PUBLIC_DOWNLOAD = "use_public_download"
    }
}
