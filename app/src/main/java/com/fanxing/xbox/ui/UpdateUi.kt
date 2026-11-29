package com.fanxing.xbox.ui

import android.app.Activity
import android.content.Context
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.fanxing.xbox.BuildConfig
import com.fanxing.xbox.store.Creds
import com.fanxing.xbox.update.UpdateChecker
import com.fanxing.xbox.update.UpdateInfo
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** 更新检查与安装的全部界面流程 */
object UpdateUi {

    @Volatile private var autoChecked = false

    /** 每次冷启动最多自动查一次 */
    fun autoCheckOnce(a: FragmentActivity) {
        if (autoChecked) return
        autoChecked = true
        check(a, silent = true)
    }

    fun check(a: FragmentActivity, silent: Boolean = false) {
        a.lifecycleScope.launch {
            val info = UpdateChecker.fetch()
            if (info == null) {
                if (!silent) toast(a, "检查更新失败，请检查网络后重试")
                return@launch
            }
            if (!UpdateChecker.newer(info)) {
                if (!silent) toast(a, "已是最新版本 v${BuildConfig.VERSION_NAME}")
                return@launch
            }
            val it = info ?: return@launch
            if (silent && Creds.get(a).skippedUpdate == it.versionCode) return@launch
            showDialog(a, it)
        }
    }

    private fun showDialog(a: FragmentActivity, info: UpdateInfo) {
        val notes = info.notes.ifBlank { "修复已知问题，优化下载体验。" }
        val size = if (info.size > 0) " · %.1f MB".format(info.size / 1024.0 / 1024.0) else ""
        AlertDialog.Builder(a)
            .setTitle("发现新版本 ${info.versionName}$size")
            .setMessage("当前版本 v${BuildConfig.VERSION_NAME}\n\n$notes")
            .setPositiveButton("立即更新") { _, _ -> startDownload(a, info) }
            .setNegativeButton("稍后") { _, _ ->
                Creds.get(a).skippedUpdate = info.versionCode
            }
            .show()
    }

    private fun startDownload(a: FragmentActivity, info: UpdateInfo) {
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(a, 24), dp(a, 18), dp(a, 24), dp(a, 6))
        }
        val bar = ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val tip = TextView(a).apply {
            text = "0%"
            textSize = 12f
            setPadding(0, dp(a, 8), 0, 0)
        }
        box.addView(bar)
        box.addView(tip)

        var job: Job? = null
        val dlg = AlertDialog.Builder(a)
            .setTitle("正在下载 ${info.versionName}")
            .setView(box)
            .setNegativeButton("取消", null)
            .setCancelable(false)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                job?.cancel()
                dlg.dismiss()
            }
        }
        dlg.show()

        job = a.lifecycleScope.launch {
            try {
                val f = UpdateChecker.download(a.applicationContext, info) { p ->
                    a.runOnUiThread {
                        bar.progress = p
                        tip.text = "$p%"
                    }
                }
                dlg.dismiss()
                if (!UpdateChecker.canInstall(a)) {
                    AlertDialog.Builder(a)
                        .setTitle("需要允许安装")
                        .setMessage("系统要求先允许 starbox 安装应用。开启后回到应用再点一次「立即更新」。")
                        .setPositiveButton("去开启") { _, _ -> UpdateChecker.openInstallPermission(a) }
                        .setNegativeButton("取消", null)
                        .show()
                } else {
                    UpdateChecker.install(a, f)
                }
            } catch (e: Exception) {
                dlg.dismiss()
                if (e is kotlinx.coroutines.CancellationException) return@launch
                AlertDialog.Builder(a)
                    .setTitle("更新失败")
                    .setMessage(e.message ?: "未知错误")
                    .setPositiveButton("知道了", null)
                    .show()
            }
        }
    }

    private fun toast(a: Activity, s: String) =
        android.widget.Toast.makeText(a, s, android.widget.Toast.LENGTH_SHORT).show()

    private fun dp(c: Context, v: Int): Int = (v * c.resources.displayMetrics.density).toInt()
}