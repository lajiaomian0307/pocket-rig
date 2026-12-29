package com.gameconnector.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.gameconnector.companion.UpdateCheck
import com.gameconnector.gamepad.dialog
import com.limelight.BuildConfig
import java.io.File

internal class UpdateDialog(private val activity: AppCompatActivity, private val model: HomeModel) {
    private var dialog: AlertDialog? = null
    private var displayed: UpdateUi = UpdateUi.Hidden
    private var progress: ProgressBar? = null
    private var progressText: TextView? = null
    private val version = "当前版本 v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
    private val permission = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val ready = model.updates.value as? UpdateUi.Ready
        if (ready != null && canInstall()) install(ready.file)
    }

    fun render(state: UpdateUi) {
        if (state is UpdateUi.Downloading && displayed is UpdateUi.Downloading) {
            updateProgress(state)
            return
        }
        if (state == displayed) return
        clear()
        displayed = state
        if (state == UpdateUi.Hidden) return

        val builder = activity.dialog().setTitle("检查更新")
        when (state) {
            UpdateUi.Hidden -> return
            UpdateUi.Checking -> builder.setMessage("$version\n正在检查…")
                .setNegativeButton("取消") { _, _ -> model.dismissUpdate() }
            is UpdateUi.Checked -> when (val result = state.result) {
                UpdateCheck.Current -> builder.setMessage("$version\n已是最新版本")
                    .setPositiveButton("关闭") { _, _ -> model.dismissUpdate() }
                is UpdateCheck.Error -> builder.setMessage("$version\n${result.reason}")
                    .setPositiveButton("关闭") { _, _ -> model.dismissUpdate() }
                is UpdateCheck.Available -> {
                    val manifest = result.manifest
                    builder.setMessage(listOf(version, "发现新版本 v${manifest.versionName}",
                        manifest.releaseNotes).filter { it.isNotBlank() }.joinToString("\n\n"))
                        .setPositiveButton("下载更新") { _, _ -> model.downloadUpdate(manifest) }
                        .setNegativeButton("稍后") { _, _ -> model.dismissUpdate() }
                        .setNeutralButton("跳过此版本") { _, _ -> model.skipUpdate(manifest.versionCode) }
                }
                UpdateCheck.Silent -> return
            }
            is UpdateUi.Downloading -> {
                val inset = ConnectorDesign.dp(activity, 24)
                val body = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(inset, inset, inset, 0)
                    progressText = TextView(activity).apply {
                        setTextColor(ConnectorDesign.TEXT_PRIMARY)
                        textSize = 14f
                        setPadding(0, 0, 0, inset / 2)
                    }.also { addView(it) }
                    progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                        progressTintList = ColorStateList.valueOf(ConnectorDesign.ACCENT_BLUE)
                        progressBackgroundTintList = ColorStateList.valueOf(ConnectorDesign.BG_SURFACE_ACTIVE)
                    }.also { addView(it) }
                }
                updateProgress(state)
                builder.setTitle("正在下载更新").setView(body)
                    .setNegativeButton("取消下载") { _, _ -> model.dismissUpdate() }
            }
            is UpdateUi.Ready -> builder.setTitle("安装更新")
                .setMessage(if (canInstall()) "APK 已验证，可以安装更新。"
                    else "APK 已验证。请在系统设置中允许 Game Connector 安装应用。")
                .setPositiveButton(if (canInstall()) "安装" else "前往设置", null)
                .setNegativeButton("关闭") { _, _ -> model.dismissUpdate() }
        }

        dialog = builder.setOnCancelListener { model.dismissUpdate() }.show().also { shown ->
            if (state is UpdateUi.Ready) shown.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                install(state.file)
            }
        }
    }

    fun clear() {
        dialog?.dismiss()
        dialog = null
        progress = null
        progressText = null
        displayed = UpdateUi.Hidden
    }

    private fun updateProgress(state: UpdateUi.Downloading) {
        val percent = (state.written * 100 / state.total).toInt()
        progress?.progress = percent
        progressText?.text = "$percent% · ${state.written} / ${state.total} 字节"
    }

    private fun canInstall(): Boolean =
        Build.VERSION.SDK_INT < 26 || activity.packageManager.canRequestPackageInstalls()

    private fun install(file: File) {
        try {
            if (!canInstall()) {
                permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${BuildConfig.APPLICATION_ID}")))
                return
            }
            val uri = FileProvider.getUriForFile(activity, "${BuildConfig.APPLICATION_ID}.fileprovider", file)
            activity.startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            model.dismissUpdate()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(activity, "系统安装程序不可用", Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            Toast.makeText(activity, "系统未授予安装权限", Toast.LENGTH_LONG).show()
        }
    }
}
