package com.fanxing.xbox.download

/**
 * 分片与 Range 的纯计算逻辑，不依赖 Android，可直接 JVM 单测。
 * 从 Engine 抽出，避免这类最容易出错的边界逻辑只能靠真机验证。
 */
object ChunkMath {

    /**
     * 把 [0, size) 切成最多 conns 段。
     * 保证：无缝隙、无重叠、总覆盖 == size；小文件不会产出空段。
     */
    fun plan(size: Long, conns: Int): List<Chunk> {
        if (size <= 0) return emptyList()
        val n = conns.coerceAtLeast(1)
        // 段数不能超过字节数，否则会出现 start>end 的空段
        val parts = minOf(n.toLong(), size).toInt()
        val per = size / parts
        val rem = size % parts
        val out = ArrayList<Chunk>(parts)
        var cursor = 0L
        for (i in 0 until parts) {
            // 余数摊到前 rem 段，避免最后一段吞掉全部余数
            val len = per + if (i < rem) 1 else 0
            out.add(Chunk(i, cursor, cursor + len - 1))
            cursor += len
        }
        return out
    }

    /** 分片覆盖是否恰好等于文件长度（无缝隙、无重叠） */
    fun covers(chunks: List<Chunk>, size: Long): Boolean {
        if (chunks.isEmpty()) return size == 0L
        val sorted = chunks.sortedBy { it.start }
        if (sorted.first().start != 0L) return false
        if (sorted.last().end != size - 1) return false
        for (i in 1 until sorted.size) {
            if (sorted[i].start != sorted[i - 1].end + 1) return false
        }
        return sorted.sumOf { it.length } == size
    }

    data class Range(val start: Long, val end: Long, val total: Long?)

    /** 解析 Content-Range: bytes s-e/total（total 可为 *） */
    fun parseContentRange(header: String?): Range? {
        if (header.isNullOrBlank()) return null
        val m = Regex("bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)").find(header) ?: return null
        return Range(
            m.groupValues[1].toLong(),
            m.groupValues[2].toLong(),
            m.groupValues[3].takeIf { it != "*" }?.toLong()
        )
    }

    /** 校验响应区间是否与请求一致；返回错误描述，null 表示通过 */
    fun checkRange(
        header: String?, wantStart: Long, chunkEnd: Long, fileSize: Long
    ): String? {
        val r = parseContentRange(header) ?: return null   // 没有该头就不强判
        if (r.start != wantStart) return "起点错位：期望 $wantStart 实得 ${r.start}"
        if (r.end > chunkEnd) return "响应区间超出请求范围"
        if (r.total != null && r.total != fileSize) return "文件大小不符：期望 $fileSize 实得 ${r.total}"
        return null
    }

    /**
     * 本次最多能写多少字节：不能越过本片边界。
     * 服务器多发时必须截断，否则会踩到相邻分片。
     */
    fun writable(read: Int, pos: Long, chunkEnd: Long): Int {
        val remain = chunkEnd - pos + 1
        if (remain <= 0 || read <= 0) return 0
        return minOf(read.toLong(), remain).toInt()
    }

    /** 把已下字节数夹到合法区间，防止损坏的 meta 让进度越界 */
    fun clampDone(done: Long, length: Long): Long =
        when {
            done < 0 -> 0
            done > length -> length
            else -> done
        }

    /**
     * 给分片挑线路：按 (index + switches) 轮转，跳过失败 >=2 次的坏节点。
     *
     * 返回 (下标, 完整URL)。★ 必须返回完整 URL，不能返回主机名 ——
     * 黑名单是按主机名记的，曾经误把 key 当成 URL 返回，导致所有分片
     * 报 "no scheme was found"。这里独立成纯函数就是为了能被单测钉住。
     * 全部被拉黑时清空黑名单重来，避免死锁。
     */
    fun pickSource(
        sources: List<String>,
        bad: MutableMap<String, Int>,
        index: Int,
        switches: Int
    ): Pair<Int, String> {
        require(sources.isNotEmpty()) { "sources 不能为空" }
        val n = sources.size
        if (n == 1) return 0 to sources[0]
        val start = ((index + switches) % n + n) % n
        for (k in 0 until n) {
            val i = (start + k) % n
            val key = hostOf(sources[i])
            if ((bad[key] ?: 0) < 2) return i to sources[i]
        }
        bad.clear()
        return start to sources[start]
    }

    fun hostOf(url: String): String =
        runCatching { java.net.URI(url).host }.getOrNull() ?: url

    // ---------------- 并发与慢连接策略 ----------------
    // 以下三个纯函数参考 GeZi-downloader（AGPL-3.0）的 PanConnBudget / SlowWatchdog 思路，
    // 见 docs/REFERENCE.md。数值按 starbox 自己的场景取，不照抄它的桌面端参数。

    /**
     * 本次任务实际开多少连接。
     *
     * 各家服务端拐点不同（迅雷超过十几条就开始 503），全局一个并发值必然顾此失彼，
     * 所以按盘给预算 [cap]（0 = 该盘未设预算），再与用户设置取小。
     * 多任务并行时按 `预算/任务数×2` 给软上限（允许超售，因为不会同时满载），
     * 但保底 16 条，避免「两个迅雷任务各分 8 条」直接假死。
     *
     * [auto] 是该盘的自动加速保底：用户设置低于它就抬到它（仍受 [cap] 约束）。
     */
    fun connBudget(user: Int, cap: Int, tasks: Int, auto: Int = 0): Int {
        val u = user.coerceAtLeast(1)
        // 自动加速：把用户设置抬到保底值；保底本身也不能超过盘预算
        val eff = if (auto > 0) {
            val floorCap = if (cap > 0) minOf(auto, cap) else auto
            maxOf(u, floorCap)
        } else u
        if (cap <= 0) return eff
        val n = tasks.coerceAtLeast(1)
        val soft = minOf(cap / n * 2, cap).coerceAtLeast(1)
        val ceiling = minOf(eff, soft)
        return maxOf(ceiling, minOf(16, cap, eff))
    }

    /** 在飞连接速度的中位数；空列表返回 0 */
    fun median(values: List<Long>): Long {
        if (values.isEmpty()) return 0
        val s = values.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2
    }

    enum class Slow { KEEP, SWITCH, DEAD }

    /**
     * 慢连接判定：用「相对中位数」而不是固定阈值。
     *
     * 固定阈值（比如 16KB/s）在服务端整体限速时会把所有连接一起判慢，
     * 每轮上千次重连纯属自伤。这里以在飞速度中位数的一半为线，
     * 再兜一个 4KB/s 的死亡底线；整窗 0 字节视为死连接，立即换。
     *
     * 换线本身有握手成本：只有「剩余字节 / 当前速度」大于这个成本才值得换，
     * 收尾阶段（剩余 <= 1MB）把成本抬到 5s，让小尾巴老实下完。
     */
    fun slowAction(
        windowBytes: Long,
        bps: Long,
        medianBps: Long,
        remaining: Long
    ): Slow {
        if (windowBytes <= 0) return Slow.DEAD
        val line = maxOf(medianBps / 2, 4L * 1024)
        if (bps >= line) return Slow.KEEP
        val costSec = if (remaining <= 1024 * 1024) 5 else 1
        val secondsLeft = remaining.toDouble() / maxOf(bps, 1L)
        return if (secondsLeft > costSec) Slow.SWITCH else Slow.KEEP
    }

}
