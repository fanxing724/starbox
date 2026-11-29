package com.fanxing.xbox.drive

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import com.fanxing.xbox.App
import com.fanxing.xbox.store.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * 迅雷网页通道令牌。
 *
 * 早期做法是开一个全屏透明 Activity 里放 WebView —— 那个窗口会吞掉所有触摸事件，
 * 一旦令牌取不到就要干等 35 秒，用户看到的就是「整个 app 卡死」。
 *
 * 现在改成：在主界面的布局里挂一个 1×1、不可点击、不可聚焦的隐藏 WebView，
 * 页面在后台正常跑 JS，令牌从 localStorage 里读。
 *  - 不弹任何窗口，不挡输入；
 *  - 解析在 IO 线程等，界面照常响应；
 *  - 失败最多等 12 秒就抛错，不会一直卡着。
 */
object XlToken {

    private const val PAGE = "https://pan.xunlei.com/"
    private const val LOCAL_KEY = "captcha_Xqp0kJBXWhwaTpB6"

    /** 必须用电脑版 UA：手机 UA 会被导到下载页，页面根本不会签令牌 */
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val lock = Mutex()
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var web: WebView? = null
    @Volatile private var parent: ViewGroup? = null
    @Volatile private var loading = false

    /** 挂到主界面布局里；重复调用无副作用 */
    fun attach(container: ViewGroup) {
        parent = container
        main.post {
            runCatching {
                val w = ensure() ?: return@runCatching
                // 转屏/重建后要把 WebView 挪到新布局上，否则它挂在已销毁的层级里不再跑 JS
                if (w.parent !== container) {
                    (w.parent as? ViewGroup)?.removeView(w)
                    container.addView(w, ViewGroup.LayoutParams(1, 1))
                }
            }
        }
    }

    /** 提前预热，避免第一次解析才现取；快过期也顺手换一份 */
    fun warmUp() {
        main.postDelayed({
            val c = WebCredStore.cached()
            if (c == null || c.expireAt - System.currentTimeMillis() < 60_000) {
                Thread {
                    runCatching { kotlinx.coroutines.runBlocking { obtain(12_000) } }
                }.start()
            }
        }, 600)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensure(): WebView? {
        web?.let { return it }
        return try {
            val ctx = App.get()
            val w = WebView(ctx)
            w.settings.javaScriptEnabled = true
            w.settings.domStorageEnabled = true
            w.settings.databaseEnabled = true
            w.settings.userAgentString = UA
            w.settings.cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
            w.settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            w.isClickable = false
            w.isFocusable = false
            w.isEnabled = false
            w.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            w.alpha = 0.02f

            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            runCatching { cm.setAcceptThirdPartyCookies(w, true) }

            w.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    runCatching { cm.flush() }
                    AppLog.i("Xunlei", "令牌页加载完成 ${url ?: ""}")
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: android.webkit.WebResourceRequest?,
                    error: android.webkit.WebResourceError?
                ) {
                    if (request?.isForMainFrame == true) {
                        AppLog.w("Xunlei", "令牌页主文档失败：${error?.description ?: ""}")
                    }
                }
            }

            // 1×1 挂在内容区，肉眼不可见，也不参与触摸（attach 时统一挂载）
            web = w
            AppLog.i("Xunlei", "隐藏令牌页已创建")
            w
        } catch (t: Throwable) {
            AppLog.err("Xunlei", "WebView 初始化失败", t as? Exception)
            null
        }
    }

    /** 取可用令牌；有缓存直接回，没有就加载页面现读 */
    suspend fun obtain(timeoutMs: Long = 12_000): WebCred? {
        WebCredStore.cached()?.let { return it }
        return lock.withLock {
            WebCredStore.cached()?.let { return@withLock it }
            val w = withContext(Dispatchers.Main) { ensure() } ?: return@withLock null
            val cred = withContext(Dispatchers.Main) {
                runCatching {
                    loading = true
                    w.loadUrl(PAGE)
                }.isSuccess
                readFromPage(w, timeoutMs)
            }
            if (cred != null) {
                WebCredStore.cache = cred
                val left = (cred.expireAt - System.currentTimeMillis()) / 1000
                AppLog.i("Xunlei", "令牌获取成功，剩余 ${left}s")
            } else {
                AppLog.w("Xunlei", "令牌获取超时（${timeoutMs}ms）")
            }
            cred
        }
    }

    private suspend fun readFromPage(w: WebView, timeoutMs: Long): WebCred? =
        suspendCancellableCoroutine { cont ->
            val started = SystemClock.uptimeMillis()
            val token = Any()
            var done = false

            fun stop() {
                done = true
                loading = false
                main.removeCallbacksAndMessages(token)
            }

            fun finish(cred: WebCred?) {
                if (done) return
                stop()
                if (cont.isActive) cont.resume(cred)
            }

            val js = """
                (function(){
                  try{
                    var c=JSON.parse(localStorage.getItem('$LOCAL_KEY')||'null');
                    if(!c||!c.token) return 'null';
                    var e=Date.parse(c.expires_at);
                    return JSON.stringify({t:c.token,e:isNaN(e)?0:e,d:localStorage.getItem('deviceid')||''});
                  }catch(x){return 'null';}
                })()
            """.trimIndent()

            fun poll() {
                if (done) return
                if (SystemClock.uptimeMillis() - started > timeoutMs) {
                    finish(null)
                    return
                }
                runCatching {
                    w.evaluateJavascript(js) { raw -> handle(raw, ::finish) }
                }
                main.postAtTime({ poll() }, token, SystemClock.uptimeMillis() + 350)
            }

            cont.invokeOnCancellation { stop() }
            poll()
        }

    private fun handle(raw: String?, done: (WebCred?) -> Unit) {
        if (raw.isNullOrBlank() || raw == "null") return
        val s = if (raw.startsWith("\"") && raw.endsWith("\"")) {
            raw.substring(1, raw.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
        } else raw
        val j = runCatching { JSONObject(s) }.getOrNull() ?: return
        val tk = j.optString("t")
        val dev = j.optString("d")
        val exp = j.optLong("e")
        if (tk.isBlank() || dev.isBlank()) return
        val cookie = runCatching { CookieManager.getInstance().getCookie(PAGE) ?: "" }
            .getOrDefault("")
        done(WebCred(tk, dev, cookie, exp))
    }
}