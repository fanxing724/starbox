package com.fanxing.xbox.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.fanxing.xbox.BuildConfig
import com.fanxing.xbox.drive.Http
import com.fanxing.xbox.store.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** GitHub 上 update.json 的内容 */
data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val notes: String,
    val url: String,
    val mirror: String,
    val size: Long,
    val sha256: String
)

/**
 * 自动更新：版本信息放在仓库根目录的 update.json（GitHub 原始文件）。
 *
 * 为什么不直接读 Release 资产：CI 上没有签名密钥，Release 里只有未签名包，
 * 装不上。所以 update.json 指向正式签名包（共享空间 + Gofile 备份），
 * 版本号仍然由 GitHub 仓库决定 —— 推一次 update.json 就等于发一次更新。
 */
object UpdateChecker {

    private const val MANIFEST =
        "https://raw.githubusercontent.com/fanxing724/starbox/main/update.json"
    private const val MANIFEST_CDN =
        "https://cdn.jsdelivr.net/gh/fanxing724/starbox@main/update.json"

    fun currentVersionCode(): Int = BuildConfig.VERSION_CODE
    fun currentVersionName(): String = BuildConfig.VERSION_NAME

    suspend fun fetch(): UpdateInfo? = withContext(Dispatchers.IO) {
        val body = runCatching { getText(MANIFEST) }.getOrNull()
            ?: runCatching { getText(MANIFEST_CDN) }.getOrNull()
            ?: return@withContext null
        val o = runCatching { JSONObject(body) }.getOrNull() ?: return@withContext null
        UpdateInfo(
            versionCode = o.optInt("versionCode", 0),
            versionName = o.optString("versionName"),
            notes = o.optString("notes"),
            url = o.optString("url"),
            mirror = o.optString("mirror"),
            size = o.optLong("size", 0),
            sha256 = o.optString("sha256")
        )
    }

    fun newer(info: UpdateInfo?): Boolean =
        info != null && info.versionCode > BuildConfig.VERSION_CODE && info.url.isNotBlank()

    /** 下载安装包到缓存目录，校验大小与 sha256；失败会抛异常 */
    suspend fun download(
        ctx: Context,
        info: UpdateInfo,
        onProgress: (Int) -> Unit = {}
    ): File = withContext(Dispatchers.IO) {
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        val out = File(dir, "starbox-${info.versionName.ifBlank { info.versionCode.toString() }}.apk")

        // 已下过且校验通过就直接复用
        if (out.exists() && info.size > 0 && out.length() == info.size &&
            (info.sha256.isBlank() || sha256(out) == info.sha256)
        ) {
            onProgress(100)
            return@withContext out
        }

        val urls = listOf(info.url, info.mirror).filter { it.isNotBlank() }
        var lastErr: Exception? = null
        for (u in urls) {
            try {
                val req = Request.Builder().url(u)
                    .header("User-Agent", "starbox/${BuildConfig.VERSION_NAME}")
                    .build()
                Http.api.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) error("HTTP ${r.code}")
                    val body = r.body ?: error("空响应")
                    val total = if (body.contentLength() > 0) body.contentLength() else info.size
                    val tmp = File(dir, "dl.tmp")
                    body.byteStream().use { input ->
                        tmp.outputStream().use { output ->
                            val buf = ByteArray(64 * 1024)
                            var done = 0L
                            var lastPct = -1
                            var lastTick = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                                done += n
                                val pct = if (total > 0) ((done * 100) / total).toInt() else 0
                                val now = System.currentTimeMillis()
                                if (pct != lastPct && now - lastTick > 120) {
                                    lastPct = pct
                                    lastTick = now
                                    onProgress(pct.coerceIn(0, 99))
                                }
                            }
                        }
                    }
                    if (info.size > 0 && tmp.length() != info.size) {
                        tmp.delete()
                        error("大小不符 ${tmp.length()} != ${info.size}")
                    }
                    if (info.sha256.isNotBlank()) {
                        val got = sha256(tmp)
                        if (!got.equals(info.sha256, true)) {
                            tmp.delete()
                            error("校验失败 sha256=$got")
                        }
                    }
                    if (out.exists()) out.delete()
                    if (!tmp.renameTo(out)) {
                        tmp.copyTo(out, overwrite = true)
                        tmp.delete()
                    }
                    onProgress(100)
                    AppLog.i("Update", "下载完成 ${out.name} ${out.length()}B")
                    return@withContext out
                }
            } catch (e: Exception) {
                lastErr = e
                AppLog.w("Update", "下载失败 ${u.take(60)}：${e.message}")
            }
        }
        throw lastErr ?: IllegalStateException("没有可用的下载地址")
    }

    /** Android 8+ 需要用户允许「安装未知来源应用」 */
    fun canInstall(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || ctx.packageManager.canRequestPackageInstalls()

    fun openInstallPermission(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                ctx.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${ctx.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }

    fun install(ctx: Context, apk: File) {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fp", apk)
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
    }

    private fun getText(url: String): String {
        val req = Request.Builder().url("$url?t=${System.currentTimeMillis()}")
            .header("Accept", "application/json")
            .header("User-Agent", "starbox/${BuildConfig.VERSION_NAME}")
            .build()
        Http.api.newCall(req).execute().use { r ->
            if (!r.isSuccessful) error("HTTP ${r.code}")
            return r.body?.string() ?: ""
        }
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}