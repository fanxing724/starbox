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
    @Volatile private var staleReloaded = false
    @Volatile private var errCount = 0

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

                /**
                 * 关键：迅雷服务端按 sec-ch-ua-mobile 等请求头返回不同 HTML。
                 * 安卓 WebView 的客户端提示永远是 mobile，光改 UA 字符串没用，
                 * 页面会走手机分支、永远不签 captcha 令牌。
                 * 这里把主文档拦下来，用桌面请求头自己取一份桌面版 HTML 再回注。
                 */
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: android.webkit.WebResourceRequest?
                ): android.webkit.WebResourceResponse? {
                    val u = request?.url?.toString() ?: return null
                    if (request.isForMainFrame && request.method == "GET" &&
                        u.startsWith("https://pan.xunlei.com")
                    ) {
                        return desktopDocument(u)
                    }
                    return null
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    runCatching { cm.flush() }
                    AppLog.i("Xunlei", "令牌页加载完成 ${url ?: ""}")
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: android.webkit.WebResourceRequest?,
                    error: android.webkit.WebResourceError?
                ) {
                    val u = request?.url?.toString() ?: ""
                    if (request?.isForMainFrame == true) {
                        AppLog.w("Xunlei", "令牌页主文档失败 ${error?.description ?: ""} $u")
                    } else if (errCount < 5) {
                        errCount++
                        AppLog.w("Xunlei", "子资源失败 ${error?.description ?: ""} ${u.take(120)}")
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: android.webkit.WebResourceRequest?,
                    errorResponse: android.webkit.WebResourceResponse?
                ) {
                    if (errCount < 5) {
                        errCount++
                        AppLog.w(
                            "Xunlei",
                            "HTTP ${errorResponse?.statusCode ?: 0} ${request?.url?.toString()?.take(120) ?: ""}"
                        )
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
                    errCount = 0
                    staleReloaded = false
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
                if (lastDiag.isNotBlank()) AppLog.w("Xunlei", "页面状态 $lastDiag")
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
                  var out={href:location.href,ready:document.readyState};
                  function pick(st){
                    var keys=[];
                    try{ for(var i=0;i<st.length;i++){keys.push(st.key(i));} }catch(e){}
                    var k=null,raw=null;
                    if(keys.indexOf('$LOCAL_KEY')>=0){ k='$LOCAL_KEY'; raw=st.getItem(k); }
                    if(!raw){
                      for(var j=0;j<keys.length;j++){
                        if(/^captcha_/.test(keys[j])){ k=keys[j]; raw=st.getItem(k); break; }
                      }
                    }
                    return {keys:keys,k:k,raw:raw};
                  }
                  try{
                    out.ua=navigator.userAgent;
                    out.title=document.title;
                    out.bodyLen=document.body?document.body.innerText.length:-1;
                    var r=pick(localStorage);
                    out.keys=r.keys.slice(0,25);
                    if(!r.raw){
                      var s2=pick(sessionStorage);
                      out.skeys=s2.keys.slice(0,25);
                      if(s2.raw){ r=s2; }
                    }
                    if(r.raw){
                      var c=JSON.parse(r.raw);
                      if(c&&c.token){
                        var e=Date.parse(c.expires_at);
                        out.ok=1; out.t=c.token; out.e=isNaN(e)?0:e; out.k=r.k;
                        out.d=localStorage.getItem('deviceid')||sessionStorage.getItem('deviceid')||'';
                      }
                    }
                  }catch(x){ out.err=String(x); }
                  return JSON.stringify(out);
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

    @Volatile private var lastDiag: String = ""

    private fun handle(raw: String?, done: (WebCred?) -> Unit) {
        if (raw.isNullOrBlank() || raw == "null") return
        val s = if (raw.startsWith("\"") && raw.endsWith("\"")) {
            raw.substring(1, raw.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
        } else raw
        val j = runCatching { JSONObject(s) }.getOrNull() ?: return
        if (!j.has("ok")) {
            // 只记结构信息，不落 token
            lastDiag = j.toString().take(600)
            return
        }
        val tk = j.optString("t")
        val dev = j.optString("d")
        val exp = j.optLong("e")
        if (tk.isBlank() || dev.isBlank()) return
        // 页面会把上一次的令牌留在 localStorage，读到过期的必须重载页面重签。
        // 只 reload 不够：页面看到键还在、还没到期（它自己的判断口径不同）就不会重签，
        // 所以先把 captcha_* 键删掉，逼它重新走一次签发。
        if (exp <= System.currentTimeMillis() + 20_000) {
            if (!staleReloaded) {
                staleReloaded = true
                AppLog.i("Xunlei", "页面里是过期令牌，删键后重载重签")
                runCatching {
                    web?.evaluateJavascript(
                        "try{Object.keys(localStorage)" +
                            ".filter(function(k){return k.indexOf('captcha_')===0;})" +
                            ".forEach(function(k){localStorage.removeItem(k);});}catch(e){}",
                        null
                    )
                }
                runCatching { web?.loadUrl(PAGE) }
            }
            return
        }
        val cookie = runCatching { CookieManager.getInstance().getCookie(PAGE) ?: "" }
            .getOrDefault("")
        val key = j.optString("k")
        val cid = key.removePrefix("captcha_").ifBlank { "Xqp0kJBXWhwaTpB6" }
        AppLog.i("Xunlei", "页面令牌键=$key clientId=$cid")
        done(WebCred(tk, dev, cookie, exp, cid))
    }

    /** 用桌面请求头取一份 HTML，并注入运行时环境补丁 */
    private fun desktopDocument(url: String): android.webkit.WebResourceResponse? = runCatching {
        val b = okhttp3.Request.Builder().url(url)
            .header("User-Agent", UA)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .header("sec-ch-ua", "\"Chromium\";v=\"131\", \"Google Chrome\";v=\"131\", \"Not_A Brand\";v=\"24\"")
            .header("sec-ch-ua-mobile", "?0")
            .header("sec-ch-ua-platform", "\"Windows\"")
            .header("Upgrade-Insecure-Requests", "1")
        CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotBlank() }
            ?.let { b.header("Cookie", it) }

        Http.api.newCall(b.build()).execute().use { r ->
            if (!r.isSuccessful) {
                AppLog.w("Xunlei", "桌面文档取回失败 HTTP ${r.code}")
                return@runCatching null
            }
            val bytes = r.body?.bytes() ?: return@runCatching null
            r.headers.values("Set-Cookie").forEach { v ->
                runCatching { CookieManager.getInstance().setCookie(url, v) }
            }
            val html = injectRuntimePatch(String(bytes, Charsets.UTF_8))
            val h = HashMap<String, String>()
            h["Content-Type"] = "text/html; charset=utf-8"
            h["Cache-Control"] = "no-store"
            android.webkit.WebResourceResponse(
                "text/html", "utf-8", 200, "OK", h,
                java.io.ByteArrayInputStream(html.toByteArray(Charsets.UTF_8))
            )
        }
    }.getOrNull()

    private fun injectRuntimePatch(html: String): String {
        // 页面自带 CSP 会挡住内联脚本，先摘掉
        var s = html.replace(Regex("(?is)<meta[^>]+Content-Security-Policy[^>]*>"), "")
        val tag = "<script>$PATCH_JS</script>"
        val head = Regex("(?is)<head[^>]*>").find(s)
        s = if (head != null) {
            val at = head.range.last + 1
            s.substring(0, at) + tag + s.substring(at)
        } else tag + s
        return s
    }

    /**
     * 页面在运行时还会查 navigator.userAgentData / 触摸能力来决定走手机分支，
     * 所以除了请求头，还得在页面脚本执行前把浏览器环境伪装成桌面。
     */
    private val PATCH_JS = """
        (function(){try{
         var brands=[{brand:"Chromium",version:"131"},{brand:"Google Chrome",version:"131"},{brand:"Not_A Brand",version:"24"}];
         var uad={brands:brands,mobile:false,platform:"Windows",
           getHighEntropyValues:function(){return Promise.resolve({brands:brands,mobile:false,platform:"Windows",platformVersion:"15.0.0",architecture:"x86",model:"",uaFullVersion:"131.0.0.0",fullVersionList:brands,bitness:"64",wow64:false});},
           toJSON:function(){return {brands:brands,mobile:false,platform:"Windows"};}};
         Object.defineProperty(Navigator.prototype,"userAgentData",{get:function(){return uad},configurable:true});
         Object.defineProperty(Navigator.prototype,"maxTouchPoints",{get:function(){return 0},configurable:true});
         Object.defineProperty(Navigator.prototype,"platform",{get:function(){return "Win32"},configurable:true});
         var mm=window.matchMedia.bind(window);
         window.matchMedia=function(q){
           if(/pointer:\s*coarse|hover:\s*none|any-pointer:\s*coarse/.test(q))
             return {matches:false,media:q,onchange:null,addListener:function(){},removeListener:function(){},addEventListener:function(){},removeEventListener:function(){},dispatchEvent:function(){return false;}};
           return mm(q);
         };
        }catch(e){}})();
    """.trimIndent()

}