package com.tvfileserver.ui

import android.content.Context
import android.view.LayoutInflater
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.tvfileserver.R
import com.tvfileserver.model.AppConfig
import com.tvfileserver.server.PinAuth

object SettingsDialog {
    fun show(
        context: Context,
        config: AppConfig,
        onSaved: (portChanged: Boolean) -> Unit
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_settings, null)
        val etPort = view.findViewById<EditText>(R.id.etPort)
        val cbPinEnabled = view.findViewById<CheckBox>(R.id.cbPinEnabled)
        val tvCurrentPin = view.findViewById<TextView>(R.id.tvCurrentPin)
        val btnRegenPin = view.findViewById<Button>(R.id.btnRegenPin)
        val cbAutoPrompt = view.findViewById<CheckBox>(R.id.cbAutoPromptInstall)
        val cbPublicDownload = view.findViewById<CheckBox>(R.id.cbPublicDownload)

        val oldPort = config.preferredPort
        var draftPin = config.pinCode

        etPort.setText(oldPort.toString())
        cbPinEnabled.isChecked = config.pinEnabled
        tvCurrentPin.text = "当前口令：$draftPin"
        cbAutoPrompt.isChecked = config.autoPromptInstall
        cbPublicDownload.isChecked = config.usePublicDownloadDir

        btnRegenPin.setOnClickListener {
            draftPin = PinAuth.generatePin()
            tvCurrentPin.text = "当前口令：$draftPin"
        }

        AlertDialog.Builder(context, R.style.Theme_TvFileServer_Dialog)
            .setTitle("服务设置")
            .setView(view)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val newPort = etPort.text.toString().toIntOrNull()
                if (newPort == null || newPort !in 1024..65535) {
                    Toast.makeText(context, "端口范围需在 1024~65535 之间", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                config.preferredPort = newPort
                config.pinEnabled = cbPinEnabled.isChecked
                config.pinCode = draftPin
                config.autoPromptInstall = cbAutoPrompt.isChecked
                config.usePublicDownloadDir = cbPublicDownload.isChecked
                onSaved(newPort != oldPort)
            }
            .show()
    }
}
