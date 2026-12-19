package com.tvfileserver.ui

import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.tvfileserver.R
import com.tvfileserver.server.StoredFile
import com.tvfileserver.util.ApkHelper
import com.tvfileserver.util.FormatUtils

class FileListAdapter(
    private val onItemClick: (StoredFile) -> Unit
) : RecyclerView.Adapter<FileListAdapter.FileViewHolder>() {

    private val items = ArrayList<StoredFile>()

    fun submitList(newItems: List<StoredFile>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FileViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_file, parent, false)
        return FileViewHolder(view)
    }

    override fun onBindViewHolder(holder: FileViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class FileViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val ivIcon: ImageView = itemView.findViewById(R.id.ivFileIcon)
        private val tvTitle: TextView = itemView.findViewById(R.id.tvItemTitle)
        private val tvBadge: TextView = itemView.findViewById(R.id.tvItemBadge)
        private val tvSubtitle: TextView = itemView.findViewById(R.id.tvItemSubtitle)
        private val tvAction: TextView = itemView.findViewById(R.id.tvItemAction)

        init {
            // Subtle D-pad focus scale animation for crisp TV feedback
            itemView.setOnFocusChangeListener { v, hasFocus ->
                val scale = if (hasFocus) 1.015f else 1.0f
                v.animate().scaleX(scale).scaleY(scale).setDuration(110).start()
            }
        }

        fun bind(file: StoredFile) {
            val ctx = itemView.context
            val apk = file.apkMeta
            tvTitle.text = apk?.appName?.takeIf { it.isNotBlank() } ?: file.name

            when {
                file.needsApkRename -> {
                    tvBadge.visibility = View.VISIBLE
                    tvBadge.text = "待修复后缀"
                    tvBadge.setBackgroundResource(R.drawable.bg_badge_warn)
                    tvBadge.setTextColor(0xFFFDE68A.toInt())
                    tvAction.text = "修复并安装 ›"
                    tvAction.setTextColor(0xFFFBBF24.toInt())
                }
                file.extension == "apk" -> {
                    tvBadge.visibility = View.VISIBLE
                    tvBadge.text = "APK"
                    tvBadge.setBackgroundResource(R.drawable.bg_badge_apk)
                    tvBadge.setTextColor(0xFF6EE7B7.toInt())
                    tvAction.text = "安装 ›"
                    tvAction.setTextColor(0xFF34D399.toInt())
                }
                else -> {
                    tvBadge.visibility = View.GONE
                    tvAction.text = "管理 ›"
                    tvAction.setTextColor(0xFF60A5FA.toInt())
                }
            }

            val subParts = ArrayList<String>()
            if (apk != null) {
                if (apk.versionName.isNotBlank()) subParts.add("v${apk.versionName}")
                if (apk.packageName.isNotBlank()) subParts.add(apk.packageName)
            }
            subParts.add(FormatUtils.formatBytes(file.sizeBytes))
            val timeStr = FormatUtils.formatTime(file.lastModifiedMs)
            if (timeStr.isNotEmpty()) subParts.add(timeStr)
            tvSubtitle.text = subParts.joinToString(" · ")

            val cachedIcon = if (apk?.hasIcon == true) {
                ApkHelper.getCachedIconFile(ctx, file.name, file.lastModifiedMs, file.sizeBytes)
            } else null

            if (cachedIcon != null) {
                val bmp = BitmapFactory.decodeFile(cachedIcon.absolutePath)
                if (bmp != null) {
                    ivIcon.setImageBitmap(bmp)
                    ivIcon.setPadding(0, 0, 0, 0)
                    ivIcon.scaleType = ImageView.ScaleType.CENTER_CROP
                } else {
                    showGenericIcon()
                }
            } else {
                showGenericIcon()
            }

            itemView.setOnClickListener { onItemClick(file) }
        }

        private fun showGenericIcon() {
            val pad = (itemView.resources.displayMetrics.density * 7).toInt()
            ivIcon.setPadding(pad, pad, pad, pad)
            ivIcon.scaleType = ImageView.ScaleType.CENTER_INSIDE
            ivIcon.setImageResource(R.drawable.ic_file_generic)
        }
    }
}
