package com.fanxing.xbox

import com.fanxing.xbox.download.ChunkMath
import com.fanxing.xbox.download.RangeGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 并发预算 / 相对判慢 / Range 容忍闸门的纯函数测试。
 * 这三块以前只能靠真机撞，现在钉死在 JVM 上。
 */
class EnginePolicyTest {

    // ---------------- 按盘连接预算 ----------------

    @Test
    fun `未设预算时沿用用户设置`() {
        assertEquals(300, ChunkMath.connBudget(300, 0, 1))
        assertEquals(1, ChunkMath.connBudget(1, 0, 3))
    }

    @Test
    fun `用户设置大于盘预算时夹到预算`() {
        assertEquals(16, ChunkMath.connBudget(512, 16, 1))
        assertEquals(64, ChunkMath.connBudget(512, 64, 1))
    }

    @Test
    fun `用户设置小于盘预算时尊重用户`() {
        assertEquals(8, ChunkMath.connBudget(8, 512, 1))
    }

    @Test
    fun `多任务按预算除任务数乘二给软上限`() {
        // 夸克 512，3 个任务并行：512/3*2 = 340
        assertEquals(340, ChunkMath.connBudget(512, 512, 3))
    }

    @Test
    fun `小预算多任务有保底不会假死`() {
        // 迅雷 16、2 个任务：16/2*2=16；5 个任务时软上限 6，但保底 16
        assertEquals(16, ChunkMath.connBudget(512, 16, 2))
        assertEquals(16, ChunkMath.connBudget(512, 16, 5))
    }

    @Test
    fun `保底不会超过用户设置或盘预算`() {
        assertEquals(4, ChunkMath.connBudget(4, 16, 5))
        assertEquals(8, ChunkMath.connBudget(512, 8, 5))
    }

    @Test
    fun `非法入参不会产出零或负连接`() {
        assertTrue(ChunkMath.connBudget(0, 0, 0) >= 1)
        assertTrue(ChunkMath.connBudget(-5, 16, -1) >= 1)
    }

    @Test
    fun `自动加速把低于保底的用户设置抬到保底`() {
        // UC：预算 256，保底 32；用户默认 16 → 自动抬到 32
        assertEquals(32, ChunkMath.connBudget(16, 256, 1, 32))
        assertEquals(32, ChunkMath.connBudget(8, 256, 1, 32))
        // 多任务也保持保底
        assertEquals(32, ChunkMath.connBudget(16, 256, 3, 32))
    }

    @Test
    fun `自动加速不越预算也不压用户的高设置`() {
        // 保底 32 但盘预算只有 16 → 夹到 16
        assertEquals(16, ChunkMath.connBudget(16, 16, 1, 32))
        // 用户已经设得比保底高 → 尊重用户
        assertEquals(64, ChunkMath.connBudget(64, 256, 1, 32))
    }

    // ---------------- 中位数 ----------------

    @Test
    fun `中位数取中间值不受极端值影响`() {
        assertEquals(0, ChunkMath.median(emptyList()))
        assertEquals(50, ChunkMath.median(listOf(10, 50, 9000)))
        assertEquals(30, ChunkMath.median(listOf(10, 20, 40, 5000)))
    }

    // ---------------- 相对判慢 ----------------

    @Test
    fun `整窗零字节判为死连接`() {
        assertEquals(
            ChunkMath.Slow.DEAD,
            ChunkMath.slowAction(0, 0, 1_000_000, 10L * 1024 * 1024)
        )
    }

    @Test
    fun `全体被限速时不误判`() {
        // 在飞中位数 8KB/s，本片 6KB/s > 8KB/s 的一半 → 不该换线
        assertEquals(
            ChunkMath.Slow.KEEP,
            ChunkMath.slowAction(12_000, 6 * 1024, 8 * 1024, 10L * 1024 * 1024)
        )
    }

    @Test
    fun `明显掉队且剩余很多才换线`() {
        assertEquals(
            ChunkMath.Slow.SWITCH,
            ChunkMath.slowAction(2_000, 1024, 1_000_000, 50L * 1024 * 1024)
        )
    }

    @Test
    fun `收尾小尾巴不值得换线`() {
        // 剩余 20KB、速度 5KB/s → 4s 就能下完，小于收尾阶段 5s 的换线成本
        assertEquals(
            ChunkMath.Slow.KEEP,
            ChunkMath.slowAction(10_000, 5 * 1024, 1_000_000, 20 * 1024)
        )
    }

    @Test
    fun `死亡底线兜住中位数极低的情况`() {
        // 中位数只有 1KB/s 时，线取 4KB/s 底线；2KB/s 仍算慢
        assertEquals(
            ChunkMath.Slow.SWITCH,
            ChunkMath.slowAction(4_000, 2 * 1024, 1024, 50L * 1024 * 1024)
        )
    }

    // ---------------- Range 容忍闸门 ----------------

    @Test
    fun `窗口内不足三次不判死`() {
        val g = RangeGate()
        assertFalse(g.hit(1_000))
        assertFalse(g.hit(2_000))
    }

    @Test
    fun `窗口内第三次判定真不支持`() {
        val g = RangeGate()
        g.hit(1_000)
        g.hit(2_000)
        assertTrue(g.hit(3_000))
    }

    @Test
    fun `窗口过期后重新计数`() {
        val g = RangeGate()
        g.hit(0)
        g.hit(1_000)
        // 距窗口起点超过 60s，计数清零，这次只算第 1 次
        assertFalse(g.hit(61_000))
        assertFalse(g.hit(62_000))
        assertTrue(g.hit(63_000))
    }
}
