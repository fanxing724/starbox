package com.fanxing.xbox.download

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.fanxing.xbox.drive.Http
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

enum class State { QUEUED, RUNNING, PAUSED, DONE, ERROR }

class Chunk(
    val index: Int,
    val start: Long,
    val end: Long,
    @Volatile var done: Long = 0,
    /** 当前用第几条源；4xx 被拒时顺延到下一条（主链/镜像/备用线路） */
    @Volatile var srcIdx: Int = 0,
    /** 已换过几次线路；必须有上限，否则所有节点都坏时会无限换下去 */
    @Volatile var switches: Int = 0,
    /** 最近一个测速窗口的速度（字节/秒），用于「相对中位数」判慢 */
    @Volatile var bps: Long = 0,
    /** 因慢/死连接换线的次数，与失败换线分开计数，上限 3 */
    @Volatile var slowSwitches: Int = 0
) {
    val length: Long get() = end - start + 1
    val finished: Boolean get() = done >= length
}

class Task(
    val id: String,
    var name: String,
    var sources: List<String>,
    var headers: Map<String, String>,
    var savePath: String,
    /** 非空表示落盘到 MediaStore（系统 Download），savePath 此时仅作展示 */
    var uri: String? = null,
    /** 线路 -> 失败次数；用于避开返回 5xx 的坏节点（迅雷镜像常见） */
    val badSources: MutableMap<String, Int> = java.util.concurrent.ConcurrentHashMap(),
    var displayPath: String = savePath,
    var size: Long = 0,
    var state: State = State.QUEUED,
    var error: String = "",
    var speed: Long = 0,
    /** 该网盘的并发预算（0 = 不限），来自 Drive.connBudget */
    var connCap: Int = 0,
    /** 该网盘的自动加速保底（0 = 不抬升），来自 Drive.autoConns */
    var autoConnCap: Int = 0
) {
    val chunks = CopyOnWriteArrayList<Chunk>()
    val downloaded: Long get() = chunks.sumOf { it.done }
    val percent: Int
        get() = if (size <= 0) 0 else ((downloaded * 100) / size).toInt().coerceIn(0, 100)
    internal var job: Job? = null
    internal val cancelFlag = java.util.concurrent.atomic.AtomicBoolean(false)
    /** 旧执行是否还在跑（防止快速暂停/继续时两份执行写同一文件） */
    @Volatile internal var running: Boolean = false
    /** 本轮最终失败的分片数与最后见到的 HTTP 码，用于判定是否整体被拒 */
    @Volatile var failCount: Int = 0
    @Volatile var lastHttp: Int = 0
    /** 旧执行未退出时收到的继续请求，等它退出后再入队 */
    @Volatile internal var resumeRequested: Boolean = false
    /** Range 被忽略的容忍窗口（偶发 200 不该直接判死整个任务） */
    internal val rangeGate = RangeGate()
}

/**
 * 下载引擎。
 *
 * 加速原理：网盘限的是「单连接速度」，不是总速度。
 *   1) 把文件切成 N 段，N 条连接同时拉（Range 请求）
 *   2) 有镜像节点时，把直链 host 换成多个 CDN 节点，再各开若干连接
 *   3) 每段独立断点续传，失败只重那一段
 *
 * 注意：这里不需要给 URL 补 "&" 制造唯一性 —— 那是给 IDM/aria2 这类
 * 外部下载器去重用的；本引擎自己发请求，同一 URL 可以并发请求多次。
 */
object Engine {

    @Volatile private lateinit var appCtx: Context
    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        restoreFromDisk()
    }

    /** 统一写入句柄。
     *  MediaStore 走 ParcelFileDescriptor + Os.pwrite（按偏移定位写，天然并发安全）；
     *  旧系统走 RandomAccessFile。每个分片各开一个，互不干扰。 */
    private class Sink(t: Task) : AutoCloseable {
        private val pfd: android.os.ParcelFileDescriptor? = t.uri?.let {
            appCtx.contentResolver.openFileDescriptor(Uri.parse(it), "rw")
        }
        private val raf: RandomAccessFile? =
            if (pfd == null) RandomAccessFile(File(t.savePath), "rw") else null

        fun preallocate(size: Long) {
            if (pfd != null) android.system.Os.ftruncate(pfd.fileDescriptor, size)
            else raf!!.setLength(size)
        }

        fun writeAt(offset: Long, buf: ByteArray, len: Int) {
            if (pfd != null) {
                // pwrite 按偏移定位写，多分片共用一个 fd 也安全
                var done = 0
                while (done < len) {
                    val n = android.system.Os.pwrite(
                        pfd.fileDescriptor,
                        java.nio.ByteBuffer.wrap(buf, done, len - done),
                        offset + done
                    )
                    if (n <= 0) throw DriveErr("写入失败")
                    done += n
                }
            } else {
                // RandomAccessFile 的 seek+write 不是原子的，共用时必须串行
                synchronized(this) {
                    raf!!.seek(offset)
                    raf.write(buf, 0, len)
                }
            }
        }

        fun length(): Long =
            if (pfd != null) android.system.Os.fstat(pfd.fileDescriptor).st_size
            else raf!!.length()

        override fun close() {
            runCatching { raf?.close() }
            runCatching { pfd?.close() }
        }
    }

    private fun metaFile(t: Task): File =
        File(appCtx.filesDir, "meta/${t.id}.json")

    // 分片用的是阻塞式 execute()，Dispatchers.IO 默认只有 64 线程，
    // 开 256 分片时会有 192 个协程卡在等线程，实际并发被锁在 64。
    // 改用专用弹性线程池，让并发真正等于设定值。
    private val dlExecutor = java.util.concurrent.Executors.newCachedThreadPool { r ->
        Thread(r, "xbox-dl").apply { isDaemon = true }
    }
    private val scope = CoroutineScope(
        SupervisorJob() + dlExecutor.asCoroutineDispatcher()
    )
    private val main = Handler(Looper.getMainLooper())
    val tasks = CopyOnWriteArrayList<Task>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val activeTasks = AtomicInteger(0)
    /** 队列领取与状态转换必须串行，否则多个任务同时结束会重复领取 */
    private val queueLock = Any()
    private const val MAX_TOTAL_CONNS = 512

    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }
    private fun notifyUi() = main.post { listeners.forEach { runCatching { it() } } }

    fun submit(t: Task) {
        synchronized(queueLock) {
            tasks.add(t)
            persist(t)
        }
        notifyUi()
        pump()
    }

    fun find(id: String): Task? = tasks.firstOrNull { it.id == id }

    /**
     * 找同名同大小、尚未完成的任务。
     * 重新解析下载时优先续传它，而不是新建任务 + 新建「xxx(1).apk」从零重下。
     */
    fun findUnfinished(name: String, size: Long): Task? = tasks.firstOrNull {
        it.state != State.DONE && it.size == size &&
            (it.name == name || it.name.substringBeforeLast(".") == name.substringBeforeLast("."))
    }

    fun pause(id: String) {
        synchronized(queueLock) {
            val t = find(id) ?: return
            t.cancelFlag.set(true)
            t.resumeRequested = false
            if (!t.running) t.state = State.PAUSED
            t.speed = 0
            persist(t)
        }
        notifyUi()
    }

    fun resume(id: String) {
        synchronized(queueLock) {
            val t = find(id) ?: return
            if (t.state == State.RUNNING && t.running) return
            t.error = ""
            if (t.running) {
                // 旧执行还在收尾（可能卡在网络读），先记下意图，
                // 等它退出并关闭写入句柄后再重新入队，避免两份执行写同一文件
                t.resumeRequested = true
                t.state = State.PAUSED
            } else {
                t.cancelFlag.set(false)
                t.state = State.QUEUED
            }
        }
        notifyUi()
        pump()
    }

    fun remove(id: String) {
        synchronized(queueLock) {
            val t = find(id) ?: return
            t.cancelFlag.set(true)
            t.resumeRequested = false
            runCatching { com.fanxing.xbox.store.Storage.delete(appCtx, t.uri, t.savePath) }
            runCatching { metaFile(t).delete() }
            tasks.remove(t)
        }
        notifyUi()
    }

    private fun pump() {
        synchronized(queueLock) {
            while (activeTasks.get() < com.fanxing.xbox.store.CredsHolder.parallelTasks) {
                val next = tasks.firstOrNull { it.state == State.QUEUED && !it.running } ?: return
                next.state = State.RUNNING
                next.running = true
                next.cancelFlag.set(false)
                activeTasks.incrementAndGet()
                next.job = scope.launch {
                    try {
                        run(next)
                    } catch (e: Exception) {
                        next.state = State.ERROR
                        next.error = e.message ?: e.toString()
                    com.fanxing.xbox.store.AppLog.err("DL", "任务失败 ${next.name}", e)
                    } finally {
                        synchronized(queueLock) {
                            next.running = false
                            activeTasks.decrementAndGet()
                            next.speed = 0
                            if (next.resumeRequested) {
                                next.resumeRequested = false
                                next.cancelFlag.set(false)
                                next.state = State.QUEUED
                            }
                            persist(next)
                        }
                        notifyUi()
                        pump()
                    }
                }
            }
        }
        notifyUi()
    }

    // ---------------- 核心 ----------------

    private suspend fun run(t: Task) {
        // 0) 先剔掉「解析到回环地址 / 根本解析不出来」的镜像节点。
        //    迅雷会把停用的 CDN 节点直接指到 127.0.0.2（阿里 DNS 也一样），
        //    这种节点连 TCP 都建不起来，留着只会白白消耗重试次数。
        t.sources = usableSources(t.sources)
        // 0.1) 镜像节点「活着」不等于「有这个文件」：迅雷很多节点会对该文件回 404。
        //      先用一个 1KB 的 Range 请求逐条验活，只保留真能出数据的线路，
        //      避免 16 个分片开局就撞在没文件的节点上白白消耗重试。
        t.sources = verifiedSources(t)
        if (t.uri == null) File(t.savePath).parentFile?.mkdirs()
        metaFile(t).parentFile?.mkdirs()

        // 1) 探测真实大小：必须用 Range，UC 的 HEAD 返回的 Content-Length 是错的
        com.fanxing.xbox.store.AppLog.i("DL", "开始 ${t.name} 源数=${t.sources.size} 预设大小=${t.size}")
        if (t.size <= 0) t.size = probeSize(t)
        if (t.size <= 0) throw DriveErr("无法获取文件大小（服务器未返回 Content-Range）")

        // 2) 载入/建立分片
        val fromMeta = loadMeta(t)
        if (!fromMeta) buildChunks(t, connectionsFor(t))
        normalizeChunks(t)
        com.fanxing.xbox.store.AppLog.i(
            "DL", "大小=${t.size} 分片数=${t.chunks.size} 来源=${if (fromMeta) "断点恢复" else "新建"} " +
                "已完成=${t.chunks.count { it.finished }} 待下=${t.chunks.count { !it.finished }}"
        )
        if (t.chunks.isEmpty()) throw DriveErr("分片为空，无法下载")

        // 3) 预分配文件；整个任务共用一个写入句柄，避免高并发分片各开一个 fd 撑爆 FD 上限
        val sink = openOrRecreate(t)
        sink.preallocate(t.size)

        // 4) 进度心跳
        val tick = scope.launch {
            var last = t.downloaded
            var beats = 0
            while (isActive && !t.cancelFlag.get()) {
                delay(1000)
                val now = t.downloaded
                t.speed = now - last
                last = now
                // 每 5 秒记一条进度，方便从日志判断是真在下还是卡住
                if (++beats % 5 == 0) {
                    com.fanxing.xbox.store.AppLog.i(
                        "DL", "进度 ${t.percent}% ${now}/${t.size} 速度=${t.speed}B/s " +
                            "完成片=${t.chunks.count { it.finished }}/${t.chunks.size}"
                    )
                }
                persist(t)
                notifyUi()
            }
        }

        try {
            // 5) 并发拉各分片；若全部分片被同一类 4xx 拒绝，降级成单连接再试一次。
            //    预签名直链被拒时，多线程只会把同一条死链撞更多次，没有意义。
            var pass = 0
            while (pass < 2) {
                pass++
                t.failCount = 0
                val jobs = t.chunks.filter { !it.finished }.map { c ->
                    scope.launch {
                        // ★ 必须就地接住：作用域是 SupervisorJob，子协程失败不会取消兄弟，
                        //   而是直接交给默认未捕获处理器 —— 一个分片失败就会让整个 App 闪退。
                        try {
                            fetchChunk(t, c, sink)
                        } catch (ce: Throwable) {
                            if (t.cancelFlag.get()) return@launch   // 用户主动暂停，不算错误
                            t.failCount++
                            com.fanxing.xbox.store.AppLog.e(
                                "DL", "片${c.index} 协程终止：${ce.javaClass.simpleName}: ${ce.message}"
                            )
                        }
                    }
                }
                com.fanxing.xbox.store.AppLog.i(
                    "DL", "第 $pass 轮：派发 ${jobs.size} 个分片协程（共 ${t.chunks.size} 片）"
                )
                jobs.forEach { it.join() }
                com.fanxing.xbox.store.AppLog.i(
                    "DL", "第 $pass 轮结束 完成=${t.chunks.count { it.finished }}/${t.chunks.size} " +
                        "失败片=${t.failCount} 末次HTTP=${t.lastHttp}"
                )

                if (t.cancelFlag.get()) { t.state = State.PAUSED; break }
                if (t.chunks.all { it.finished }) {
                // 完工校验：分片覆盖 + 实际落盘长度都必须等于文件总长
                val covered = t.chunks.sumOf { it.length }
                val actual = runCatching { sink.length() }.getOrDefault(-1L)
                if (!ChunkMath.covers(t.chunks, t.size) || (actual >= 0 && actual != t.size)) {
                    t.state = State.ERROR
                    t.error = "长度校验失败：分片 $covered / 落盘 $actual / 期望 ${t.size}"
                    com.fanxing.xbox.store.AppLog.e("DL", "长度校验失败 分片=$covered 落盘=$actual 期望=${t.size}")
                } else {
                    // 必须发布成功才算完成，否则界面显示完成但文件管理器看不到
                    val published = com.fanxing.xbox.store.Storage.finish(
                        appCtx,
                        com.fanxing.xbox.store.Storage.Target(
                            t.uri?.let { Uri.parse(it) }, null, t.name, t.displayPath
                        )
                    )
                    if (published) {
                        t.state = State.DONE
                        com.fanxing.xbox.store.AppLog.i("DL", "完成 ${t.name} ${t.size}B")
                        metaFile(t).delete()
                    } else {
                        t.state = State.ERROR
                        t.error = "文件已下完，但发布到 Download 失败，请点继续重试"
                        com.fanxing.xbox.store.AppLog.e("DL", "MediaStore 发布失败 ${t.name}")
                    }
                }
                    break
                }

                // 4xx 是服务端明确拒绝，不是网络抖动：
                // 再打一轮只会加重风控。直接失败并给出可执行建议。
                if (pass == 1 && t.chunks.isNotEmpty() &&
                    t.chunks.none { it.finished } && t.lastHttp in 400..499
                ) {
                    com.fanxing.xbox.store.AppLog.w(
                        "DL", "全部分片被 HTTP ${t.lastHttp} 拒绝，停止继续请求以免触发风控"
                    )
                    t.state = State.ERROR
                    t.error = "直链被 CDN 拒绝（HTTP ${t.lastHttp}）。" +
                        "这通常不是网络问题，而是链接失效或触发了服务端限流；" +
                        "建议：① 稍后再试 ② 重新解析下载拿到新链接 ③ 仍不行则改用官方客户端"
                    break
                }

                if (pass >= 2) {
                    t.state = State.ERROR
                    t.error = if (t.failCount > 0 && t.lastHttp > 0)
                        "直链被拒（HTTP ${t.lastHttp}），已尝试 ${t.sources.size} 条线路仍失败。" +
                            "可能链接已失效或账号状态异常，建议删除任务重新解析下载"
                    else "部分分片未完成，点继续可接着下"
                    break
                }
                // 第一轮只是没下完（坏节点已被拉黑），第二轮只补剩下的分片，
                // 已完成的字节一律保留，绝不从头重下。
                val left = t.chunks.count { !it.finished }
                com.fanxing.xbox.store.AppLog.i("DL", "第 1 轮剩 $left 片未完成，进入第 2 轮续传")
                t.chunks.filter { !it.finished }.forEach { it.switches = 0 }
            }
        } finally {
            tick.cancelAndJoin()
            runCatching { sink.close() }
            persist(t)
            notifyUi()
        }
    }

    /**
     * 打开写入句柄；MediaStore 条目已失效时重建。
     * 旧任务恢复后常报 FileNotFoundException: No item at content://media/...
     * （pending 条目被系统清理或用户删了文件）。旧进度对新文件无意义，必须归零。
     */
    private fun openOrRecreate(t: Task): Sink {
        try {
            return Sink(t)
        } catch (e: java.io.FileNotFoundException) {
            com.fanxing.xbox.store.AppLog.w("DL", "落盘目标失效，重建：${e.message}")
            val target = com.fanxing.xbox.store.Storage.create(appCtx, t.name)
            t.uri = target.uri?.toString()
            t.savePath = target.file?.absolutePath ?: target.displayPath
            t.displayPath = target.displayPath
            t.name = target.displayName
            t.chunks.forEach { it.done = 0 }
            persist(t)
            com.fanxing.xbox.store.AppLog.i("DL", "已重建目标 ${t.displayPath}，进度归零重下")
            return Sink(t)
        }
    }

    private fun connectionsFor(t: Task): Int {
        val n = com.fanxing.xbox.store.CredsHolder.connections
        // 按盘预算夹取：迅雷这类盘开太多连接只会换来 503，
        // 用户设的 512 不该原样套到每一家头上。
        // autoConnCap > 0 的盘（如 UC）会自动把线程数抬到保底值，开启多线程加速。
        val eff = ChunkMath.connBudget(n, t.connCap, activeTasks.get(), t.autoConnCap)
            .coerceIn(1, MAX_TOTAL_CONNS)
        if (t.autoConnCap > 0 && eff > n) {
            com.fanxing.xbox.store.AppLog.i("DL", "该盘自动加速：连接数 $n -> $eff")
        }
        return eff
    }

    /**
     * 给分片挑线路。
     *
     * ★ 迅雷这类 CDN 的镜像节点不是等价副本：部分节点返回 503，
     *   而分片原先固定按 c.srcIdx 取源，等于「被分到坏节点就永远出不来」。
     *   这里改成轮转 + 带历史黑名单：某节点连续失败后，新分片优先避开它。
     */
    private fun sourceFor(t: Task, c: Chunk): String {
        val (i, url) = ChunkMath.pickSource(t.sources, t.badSources, c.index, c.switches)
        c.srcIdx = i
        return url
    }

    /** 黑名单按主机名记：重新取链后 URL 签名会变，但坏节点还是那台 */
    private fun hostOf(url: String): String = ChunkMath.hostOf(url)

    private val hostOk = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    private fun hostUsable(url: String): Boolean {
        val host = runCatching { java.net.URI(url).host }.getOrNull() ?: return true
        return hostOk.getOrPut(host) {
            runCatching {
                java.net.InetAddress.getAllByName(host).any {
                    !it.isLoopbackAddress && !it.isAnyLocalAddress
                }
            }.getOrDefault(false)
        }
    }

    private suspend fun usableSources(list: List<String>): List<String> {
        if (list.size <= 1) return list
        val flags = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            list.map { async { hostUsable(it) } }.awaitAll()
        }
        val ok = list.filterIndexed { i, _ -> flags[i] }
        if (ok.size != list.size) {
            com.fanxing.xbox.store.AppLog.i(
                "DL", "剔除不可用节点 ${list.size - ok.size} 个，剩 ${ok.size} 条线路"
            )
        }
        return if (ok.isEmpty()) list else ok
    }

    /** 验活专用客户端：短超时，免得一条死线路拖住整个任务的启动 */
    private val probeClient by lazy {
        Http.api.newBuilder()
            .callTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    private fun probeMirror(t: Task, url: String): Boolean = runCatching {
        val b = okhttp3.Request.Builder().url(url).get().header("Range", "bytes=0-1023")
        t.headers.forEach { (k, v) -> b.header(k, v) }
        probeClient.newCall(b.build()).execute().use { r ->
            // 只读响应头就关闭，绝不把 body 拉下来
            r.code == 206 || r.code == 200
        }
    }.getOrDefault(false)

    private suspend fun verifiedSources(t: Task): List<String> {
        if (t.sources.size <= 1) return t.sources
        val head = t.sources.first()
        val rest = t.sources.drop(1)
        val flags = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            rest.map { async { probeMirror(t, it) } }.awaitAll()
        }
        val ok = rest.filterIndexed { i, _ -> flags[i] }
        if (ok.size != rest.size) {
            com.fanxing.xbox.store.AppLog.i(
                "DL", "线路验活：${ok.size + 1}/${t.sources.size} 条可用（其余无此文件或不可达）"
            )
        }
        return listOf(head) + ok
    }

    /** 单个分片最多换几次线路：够遍历两轮所有节点，又不会死循环 */
    private fun switchLimit(t: Task): Int = minOf(t.sources.size * 2, 24)

    /** 在飞分片的速度中位数，作为「相对判慢」的基准线 */
    private fun medianBps(t: Task): Long =
        ChunkMath.median(t.chunks.filter { !it.finished && it.bps > 0 }.map { it.bps })

    private fun probeSize(t: Task): Long {
        val req = Request.Builder().url(t.sources[0])
            .header("Range", "bytes=0-0")
            .apply { t.headers.forEach { (k, v) -> header(k, v) } }
            .get().build()
        Http.dl.newCall(req).execute().use { r ->
            val cr = r.header("Content-Range")
            if (cr != null && cr.contains("/")) {
                val total = cr.substringAfterLast("/").trim()
                total.toLongOrNull()?.let { if (it > 0) return it }
            }
            if (r.code == 200) {
                r.header("Content-Length")?.toLongOrNull()?.let { if (it > 0) return it }
            }
            com.fanxing.xbox.store.AppLog.e("DL", "探测失败 HTTP ${r.code} CR=${r.header("Content-Range")} CL=${r.header("Content-Length")}")
            throw DriveErr("探测失败 HTTP ${r.code}")
        }
    }

    private fun buildChunks(t: Task, conns: Int) {
        t.chunks.clear()
        t.chunks.addAll(ChunkMath.plan(t.size, conns))
        persist(t)
    }

    private fun normalizeChunks(t: Task) {
        t.chunks.forEach { c -> c.done = ChunkMath.clampDone(c.done, c.length) }
    }

    private suspend fun fetchChunk(t: Task, c: Chunk, sink: Sink) {
        var attempt = 0
        var rangeTries = 0
        var lastErr = ""
        var lastCode = 0
        // 最多 2 次：同一个 URL 连撞多次只会加重服务端风控，没有意义
        while (!c.finished && !t.cancelFlag.get() && attempt < 2) {
            try {
                val from = c.start + c.done
                val req = Request.Builder().url(sourceFor(t, c))
                    .header("Range", "bytes=$from-${c.end}")
                    .apply { t.headers.forEach { (k, v) -> header(k, v) } }
                    .get().build()

                var switched = false
                var slowSwitch = false
                Http.dl.newCall(req).execute().use { r ->
                    if (r.code == 200) {
                        // 服务器忽略了 Range，回的是「整个文件」。
                        // 多分片时每片都会把文件开头写到自己的偏移上 → 静默损坏，必须拒绝。
                        // 但偶发丢 Range 是分钟级抖动，一次就判死太狠：
                        // 60s 窗口内不足 3 次当普通失败短退避重试，超了才认定真不支持。
                        if (from != 0L || t.chunks.size != 1) {
                            if (t.rangeGate.hit(System.currentTimeMillis())) {
                                throw DriveErr("服务器不支持 Range（HTTP 200），无法分片下载")
                            }
                            throw RangeIgnored("服务器偶发忽略 Range（HTTP 200）")
                        }
                    } else if (r.code != 206) {
                        // 4xx 多为「这条链被拒/已失效」。若还有别的源（备用线路），
                        // 先换一条重试，而不是拿死链重复撞。（判断放在 lambda 外，
                        // 否则 continue 在 inline lambda 里属于实验特性）
                        // 5xx（503/502）同样是节点问题，别在同一节点上耗重试次数
                        if (r.code >= 500) {
                            val cur = hostOf(t.sources[c.srcIdx % t.sources.size])
                            t.badSources[cur] = (t.badSources[cur] ?: 0) + 1
                            if (t.sources.size > 1 && c.switches < switchLimit(t)) {
                                c.switches++
                                com.fanxing.xbox.store.AppLog.i(
                                    "DL", "片${c.index} HTTP ${r.code}，换用下一条线路（第 ${c.switches} 次）"
                                )
                                switched = true
                                return@use
                            }
                        }
                        if (r.code == 404 || r.code == 403) {
                            // 该节点没有这个文件 / 拒绝服务：换节点才有意义，直接永久避开
                            val cur = hostOf(t.sources[c.srcIdx % t.sources.size])
                            t.badSources[cur] = 99
                        }
                        if (r.code in 401..499 && t.sources.size > 1 && c.switches < switchLimit(t)) {
                            c.switches++
                            com.fanxing.xbox.store.AppLog.i(
                                "DL", "片${c.index} HTTP ${r.code}，切换线路（第 ${c.switches} 次）"
                            )
                            switched = true
                            return@use   // 不在 inline lambda 里 continue（属实验特性），改由外层处理
                        }
                        // ★ 决定性诊断：把「我发了什么头」和「CDN 回了什么头」都记下来。
                        //   与其继续猜缺哪个头，不如让下一次日志直接给出答案。
                        if (attempt == 1) {
                            val sent = req.headers.names().sorted().joinToString(",")
                            val got = listOf(
                                "Server", "Via", "X-Cache", "X-Ali-Swift-Time", "Content-Type",
                                "WWW-Authenticate", "X-Cs-Request-Id"
                            ).mapNotNull { k -> r.header(k)?.let { "$k=$it" } }
                                .joinToString(" ")
                            val setCookieNames = (r.headers("Set-Cookie"))
                                .map { it.substringBefore('=').trim() }
                                .distinct().joinToString(",")
                            com.fanxing.xbox.store.AppLog.i(
                                "DL", "诊断 已发头={$sent}"
                            )
                            com.fanxing.xbox.store.AppLog.i(
                                "DL", "诊断 CDN回头=[$got] Set-Cookie名=[$setCookieNames]"
                            )
                        }
                        val snippet = runCatching {
                            r.peekBody(900).string()
                        }.getOrDefault("")
                        lastCode = r.code
                        t.lastHttp = r.code
                        com.fanxing.xbox.store.AppLog.e(
                            "DL", "片${c.index} HTTP ${r.code} 源=${c.srcIdx + 1}/${t.sources.size} 响应=${snippet.ifBlank { "(空)" }}"
                        )
                        throw DriveErr("分片 ${c.index} HTTP ${r.code}")
                    } else {
                        // 206 要完整校验区间：起点、终点、总大小
                        val rangeErr = ChunkMath.checkRange(
                            r.header("Content-Range"), from, c.end, t.size
                        )
                        if (rangeErr != null) throw DriveErr("分片 ${c.index} $rangeErr")
                    }
                    if (attempt == 0 && c.done == 0L && t.chunks.size <= 24) {
                        com.fanxing.xbox.store.AppLog.d(
                            "DL", "片${c.index} HTTP ${r.code} CR=${r.header("Content-Range") ?: "无"} CL=${r.header("Content-Length") ?: "无"}"
                        )
                    }
                    val body = r.body ?: throw DriveErr("分片 ${c.index} 空响应")
                    run {
                        var pos = from
                        val buf = ByteArray(64 * 1024)
                        val input = body.byteStream()
                        var winStart = System.currentTimeMillis()
                        var winBytes = 0L
                        while (!t.cancelFlag.get()) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            // 限长写入：服务器多发也不能越过本片边界去踩相邻分片
                            val want = ChunkMath.writable(n, pos, c.end)
                            if (want <= 0) break
                            sink.writeAt(pos, buf, want)
                            pos += want
                            c.done += want
                            winBytes += want
                            // 每 2s 一个测速窗：判慢用「在飞中位数的一半」而不是固定阈值，
                            // 否则服务端整体限速时会把所有片一起判慢、集体重连自伤。
                            val now = System.currentTimeMillis()
                            val elapsed = now - winStart
                            if (elapsed >= 2_000) {
                                c.bps = winBytes * 1000 / elapsed
                                val act = ChunkMath.slowAction(
                                    winBytes, c.bps, medianBps(t), c.length - c.done
                                )
                                winStart = now
                                winBytes = 0
                                if (act != ChunkMath.Slow.KEEP &&
                                    c.slowSwitches < 3 && t.sources.size > 1
                                ) {
                                    c.slowSwitches++
                                    slowSwitch = true
                                    val why = if (act == ChunkMath.Slow.DEAD) "连接僵死"
                                    else "速度 ${c.bps / 1024}KB/s 低于在飞中位数"
                                    com.fanxing.xbox.store.AppLog.i(
                                        "DL", "片${c.index} $why，换线（第 ${c.slowSwitches} 次）"
                                    )
                                    break
                                }
                            }
                            if (want < n || c.finished) break
                        }
                    }
                }
                if (slowSwitch) {
                    // 慢/死连接换线：不消耗正式重试次数，也不退避（换条线马上接着下）
                    c.switches++
                    continue
                }
                if (switched) continue   // 已切到下一条源，重新请求
                if (c.finished) return
                // 连接被提前关闭但没下完 —— 继续续传
                attempt++
            } catch (e: Exception) {
                if (t.cancelFlag.get()) return
                if (e is RangeIgnored) {
                    // 偶发忽略 Range：短退避重试，不占用「同一 URL 最多 2 次」的额度
                    rangeTries++
                    com.fanxing.xbox.store.AppLog.w(
                        "DL", "片${c.index} 偶发忽略 Range，第 $rangeTries 次短退避重试"
                    )
                    delay(minOf(150L * rangeTries, 5_000L))
                    continue
                }
                attempt++
                t.error = e.message ?: "分片重试"
                lastErr = e.message ?: ""
                // 逐片每轮都刷会把日志冲爆（36 片 × 6 轮 ≈ 400 行），
                // 只在第 1 轮详记，后续只累计，耗尽时统一报。
                if (attempt == 1) {
                    com.fanxing.xbox.store.AppLog.w("DL", "分片 ${c.index} 首次失败：${e.message}")
                }
                val backoff = if (attempt <= 1) 3_000L else 8_000L
                val jitter = (Math.random() * 1500).toLong()
                com.fanxing.xbox.store.AppLog.d("DL", "片${c.index} 第 $attempt 次失败，退避 ${backoff / 1000}s 后重试")
                delay(backoff + jitter)
            }
        }
        if (!c.finished && !t.cancelFlag.get()) {
            if (lastCode != 0) t.lastHttp = lastCode
            com.fanxing.xbox.store.AppLog.e(
                "DL", "分片 ${c.index} 重试 $attempt 次后仍失败：${lastErr}"
            )
            throw DriveErr("分片 ${c.index} 重试耗尽")
        }
    }

    // ---------------- 断点续传元数据 ----------------

    private fun persist(t: Task) {
        if (t.size <= 0) return
        // 心跳与暂停可能同时触发，必须串行 + 原子替换，避免写半截 JSON
        synchronized(t) {
            runCatching {
                val arr = JSONArray()
                t.chunks.forEach { c ->
                    arr.put(JSONObject().put("i", c.index).put("s", c.start).put("e", c.end).put("d", c.done))
                }
                val src = JSONArray(); t.sources.forEach { src.put(it) }
                val hdr = JSONObject(); t.headers.forEach { (k, v) -> hdr.put(k, v) }
                val o = JSONObject()
                    .put("size", t.size).put("name", t.name).put("chunks", arr)
                    // 任务描述符：进程重启后据此重建队列
                    .put("id", t.id).put("sources", src).put("headers", hdr)
                    .put("savePath", t.savePath)
                    .put("uri", t.uri ?: "")
                    .put("displayPath", t.displayPath)
                    .put("connCap", t.connCap)
                    .put("autoConnCap", t.autoConnCap)
                val f = metaFile(t)
                f.parentFile?.mkdirs()
                val tmp = File(f.absolutePath + ".tmp")
                tmp.writeText(o.toString())
                if (!tmp.renameTo(f)) { f.writeText(o.toString()); tmp.delete() }
            }
        }
    }

    /** 进程重启后从磁盘重建未完成任务（一律置为暂停，由用户决定何时继续） */
    fun restoreFromDisk() {
        val dir = File(appCtx.filesDir, "meta")
        val files = dir.listFiles { f -> f.name.endsWith(".json") } ?: return
        val restored = ArrayList<Task>()
        files.forEach { f ->
            runCatching {
                val o = JSONObject(f.readText())
                val id = o.optString("id").ifBlank { return@runCatching }
                if (tasks.any { it.id == id }) return@runCatching
                val srcArr = o.optJSONArray("sources") ?: return@runCatching
                val sources = (0 until srcArr.length()).map { srcArr.getString(it) }
                if (sources.isEmpty()) return@runCatching
                val hdrObj = o.optJSONObject("headers") ?: JSONObject()
                val headers = hdrObj.keys().asSequence().associateWith { hdrObj.getString(it) }
                val t = Task(
                    id = id,
                    name = o.optString("name"),
                    sources = sources,
                    headers = headers,
                    savePath = o.optString("savePath"),
                    uri = o.optString("uri").ifBlank { null },
                    displayPath = o.optString("displayPath"),
                    size = o.optLong("size"),
                    state = State.PAUSED,
                    connCap = o.optInt("connCap", 0),
                    autoConnCap = o.optInt("autoConnCap", 0)
                )
                val arr = o.optJSONArray("chunks") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val c = arr.getJSONObject(i)
                    t.chunks.add(Chunk(c.optInt("i", i), c.getLong("s"), c.getLong("e"), c.optLong("d")))
                }
                if (t.chunks.isNotEmpty() && t.chunks.all { it.finished }) {
                    f.delete()   // 已下完的残留元数据，清掉
                } else {
                    restored.add(t)
                    com.fanxing.xbox.store.AppLog.w(
                        "DL",
                        "从断点恢复 ${t.name}（未完成 ${t.chunks.count { !it.finished }} 片）；" +
                            "若直链已失效或返回 401/403/412，请删除后重新解析下载"
                    )
                }
            }
        }
        if (restored.isNotEmpty()) {
            synchronized(queueLock) { tasks.addAll(restored) }
            notifyUi()
        }
    }

    private fun loadMeta(t: Task): Boolean {
        val f = metaFile(t)
        if (!f.exists()) return false
        return runCatching {
            val o = JSONObject(f.readText())
            if (o.optLong("size") != t.size) return false
            val arr = o.optJSONArray("chunks") ?: return false
            t.chunks.clear()
            for (i in 0 until arr.length()) {
                val c = arr.getJSONObject(i)
                t.chunks.add(Chunk(c.optInt("i", i), c.getLong("s"), c.getLong("e"), c.optLong("d")))
            }
            t.chunks.isNotEmpty()
        }.getOrDefault(false)
    }

}

class DriveErr(msg: String) : Exception(msg)
