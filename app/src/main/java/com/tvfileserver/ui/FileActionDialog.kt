package com.tvfileserver.ui

import android.content.Context
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.tvfileserver.R
import com.tvfileserver.server.FileRepository
import com.tvfileserver.server.StoredFile
import com.tvfileserver.util.ApkHelper
import com.tvfileserver.util.FormatUtils
import java.io.File

object FileActionDialog {
    fun show(
        context: Context,
        repo: FileRepository,
        storedFile: StoredFile,
        onChanged: () -> Unit
    ) {
        val rawFile = File(repo.baseDir, storedFile.name)
        val actions = ArrayList<Pair<String, () -> Unit>>()

        if (storedFile.needsApkRename && storedFile.suggestedApkName != null) {
            actions.add("修复后缀为 .apk 并安装" to {
                val targetName = repo.allocateUniqueFile(storedFile.suggestedApkName!!).name
                val res = repo.renameFile(storedFile.name, targetName)
                res.onSuccess { renamed ->
                    onChanged()
                    installWithFeedback(context, renamed)
                }.onFailure { err ->
                    Toast.makeText(context, err.message ?: "重命名失败", Toast.LENGTH_LONG).show()
                }
            })
        } else if (storedFile.extension == "apk") {
            actions.add("安装此 APK" to {
                installWithFeedback(context, rawFile)
            })
        }

        actions.add("重命名" to {
            showRenameDialog(context, repo, storedFile, onChanged)
        })

        actions.add("查看详情" to {
            val detail = buildString {
                append("文件名：").append(storedFile.name).append('\n')
                storedFile.apkMeta?.let {
                    append("应用名：").append(it.appName).append('\n')
                    append("包名：").append(it.packageName).append('\n')
                    append("版本：").append(it.versionName).append(" (").append(it.versionCode).append(")\n")
                }
                append("大小：").append(FormatUtils.formatBytes(storedFile.sizeBytes)).append('\n')
                append("路径：").append(rawFile.absolutePath)
            }
            AlertDialog.Builder(context, R.style.Theme_TvFileServer_Dialog)
                .setTitle("文件详情")
                .setMessage(detail)
                .setPositiveButton("确定", null)
                .show()
        })

        actions.add("删除文件" to {
            AlertDialog.Builder(context, R.style.Theme_TvFileServer_Dialog)
                .setTitle("确认删除")
                .setMessage("确定删除「${storedFile.name}」吗？")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除") { _, _ ->
                    if (repo.deleteFile(storedFile.name)) {
                        Toast.makeText(context, "已删除", Toast.LENGTH_SHORT).show()
                        onChanged()
                    } else {
                        Toast.makeText(context, "删除失败", Toast.LENGTH_SHORT).show()
                    }
                }
                .show()
        })

        val labels = actions.map { it.first }.toTypedArray()
        AlertDialog.Builder(context, R.style.Theme_TvFileServer_Dialog)
            .setTitle(storedFile.apkMeta?.appName ?: storedFile.name)
            .setItems(labels) { _, which -> actions[which].second() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showRenameDialog(
        context: Context,
        repo: FileRepository,
        file: StoredFile,
        onChanged: () -> Unit
    ) {
        val input = EditText(context).apply {
            setText(file.name)
            setTextColor(0xFFF1F5FF.toInt())
            setSelection(file.name.length)
            setPadding(36, 28, 36, 28)
        }
        AlertDialog.Builder(context, R.style.Theme_TvFileServer_Dialog)
            .setTitle("重命名")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val newName = input.text.toString().trim()
                val res = repo.renameFile(file.name, newName)
                res.onSuccess {
                    Toast.makeText(context, "已重命名", Toast.LENGTH_SHORT).show()
                    onChanged()
                }.onFailure { err ->
                    Toast.makeText(context, err.message ?: "重命名失败", Toast.LENGTH_LONG).show()
                }
            }
            .show()
    }

    fun installWithFeedback(context: Context, apkFile: File) {
        val res = ApkHelper.launchApkInstall(context, apkFile)
        res.onFailure { err ->
            Toast.makeText(context, err.message ?: "无法调起安装器", Toast.LENGTH_LONG).show()
        }
    }
}
