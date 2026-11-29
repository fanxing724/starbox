package com.fanxing.xbox.drive

/**
 * 迅雷网页通道凭据。
 *
 * 为什么不复用本地算盐：网页的 captcha_sign 盐每天 00:00 失效，
 * 而 App 通道盐也会轮换，靠维护常量必然某天突然全挂。
 * 直接让网页自己去签，把结果取回来 —— 一劳永逸，不随盐轮换失效。
 */
data class WebCred(
    val token: String,
    val deviceId: String,
    val cookie: String,
    /** 毫秒时间戳；短于 30 分钟说明快过期 */
    val expireAt: Long,
    /** 页面实际使用的 client_id（localStorage 键名后缀），必须与请求头一致 */
    val clientId: String = "Xqp0kJBXWhwaTpB6"
) {
    fun usable(): Boolean =
        token.isNotBlank() && deviceId.isNotBlank() && expireAt > System.currentTimeMillis() + 15_000
}

/** 跨组件共享网页凭据（避免每次都开页面） */
object WebCredStore {
    @Volatile var cache: WebCred? = null
    @Volatile var provider: (suspend () -> WebCred?)? = null

    fun cached(): WebCred? = cache?.takeIf { it.usable() }

    /** 取可用凭据；没有就现取（带超时，避免一直挂着） */
    suspend fun obtain(timeoutMs: Long = 15_000): WebCred? {
        cached()?.let { return it }
        val p = provider ?: return null
        val got = runCatching {
            kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { p() }
        }.getOrNull()
        if (got != null && got.usable()) { cache = got; return got }
        return null
    }
}
