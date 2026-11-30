package com.fanxing.xbox.download

/**
 * 「服务器忽略 Range、回了 200」的容忍闸门。
 *
 * 以前一次 200 就判整个任务失败，但 CDN 偶发丢 Range 头是分钟级的抖动，
 * 直接判死等于把能下的任务也毙了。这里按滑动窗口计数：
 * 窗口内不足 [limit] 次当作普通失败重试，超了才认定「真不支持 Range」。
 *
 * 参考 GeZi-downloader（AGPL-3.0）的 RangeDowngradeGate，见 docs/REFERENCE.md。
 * 纯逻辑、时间由外部注入，可直接 JVM 单测。
 */
class RangeGate(
    private val windowMs: Long = 60_000,
    private val limit: Int = 3
) {
    private var windowStart = -1L
    private var count = 0

    /** 记一次 200；返回 true 表示窗口内已达上限，应判定为真不支持 Range */
    @Synchronized
    fun hit(nowMs: Long): Boolean {
        if (windowStart < 0 || nowMs - windowStart > windowMs) {
            windowStart = nowMs
            count = 0
        }
        count++
        return count >= limit
    }

    @Synchronized
    fun reset() {
        windowStart = -1
        count = 0
    }
}

/** 偶发的 Range 被忽略：走短退避重试，不消耗分片的正式重试次数 */
class RangeIgnored(message: String) : Exception(message)
