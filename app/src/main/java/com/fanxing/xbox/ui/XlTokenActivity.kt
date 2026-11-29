package com.fanxing.xbox.ui

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import com.fanxing.xbox.drive.WebCred
import com.fanxing.xbox.drive.WebCredStore

/**
 * 打开迅雷网页、取回网页通道的 captcha_token。
 *
 * 迅雷的 captcha_sign 盐每天都在换，本地算盐必然失效（已实测 client_id not match）。
 * 这里让官方页面自己去签，我们只把 localStorage 里的 token / deviceid / Cookie 拿回来，
 * 之后所有 pan 请求带上它们 + X-Client-Id/X-Client-Version 即可（已实测 HTTP 200）。
 *
 * 界面完全透明，取到就自动结束，用户基本无感。
 */
class XlTokenActivity : AppCompatActivity() {

    private var web: WebView? = null
    private var done = false
    private val startedAt = System.currentTimeMillis()
    private val timeoutMs = 35_000L

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val wv = WebView(this)
        web = wv
        wv.layoutParams = ViewGroup.LayoutParams(1, 1)
        setContentView(wv)

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(wv, true)

        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = true
        wv.webViewClient = object : android.webkit.WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                cm.flush()
                poll()
            }
        }
        wv.loadUrl("https://pan.xunlei.com/")

        // 超时兜底
        window.decorView.postDelayed({ if (!done) finishWith(null) }, timeoutMs)
    }

    private fun poll() {
        if (done) return
        if (System.currentTimeMillis() - startedAt > timeoutMs) { finishWith(null); return }

        val js = """
            (function(){
              try{
                var c=null;
                c=JSON.parse(localStorage.getItem('captcha_Xqp0kJBXWhwaTpB6')||'null');
                if(!c||!c.token) return JSON.stringify({ok:false});
                var exp=Date.parse(c.expires_at);
                return JSON.stringify({
                  ok:true,
                  token:c.token,
                  exp:isNaN(exp)?0:exp,
                  dev:localStorage.getItem('deviceid')||''
                });
              }catch(e){return JSON.stringify({ok:false});}
            })()
        """.trimIndent()

        runCatching { web?.evaluateJavascript(js) { raw -> handle(raw) } }
        if (!done) window.decorView.postDelayed({ poll() }, 700)
    }

    private fun handle(raw: String?) {
        if (done) return
        val s = raw?.let {
            if (it.startsWith("\"") && it.endsWith("\""))
                it.substring(1, it.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
            else it
        } ?: return
        val j = runCatching { org.json.JSONObject(s) }.getOrNull() ?: return
        if (!j.optBoolean("ok")) return
        val token = j.optString("token")
        val exp = j.optLong("exp")
        val dev = j.optString("dev")
        if (token.isBlank() || dev.isBlank()) return
        val cookie = runCatching { CookieManager.getInstance().getCookie("https://pan.xunlei.com") ?: "" }
            .getOrDefault("")
        finishWith(WebCred(token, dev, cookie, exp))
    }

    private fun finishWith(cred: WebCred?) {
        if (done) return
        done = true
        if (cred != null && cred.usable()) WebCredStore.cache = cred
        setResult(if (cred != null) RESULT_OK else RESULT_CANCELED)
        finish()
    }

    override fun onDestroy() {
        runCatching { web?.destroy() }
        web = null
        super.onDestroy()
    }
}
