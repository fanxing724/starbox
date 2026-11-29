package com.fanxing.xbox

import com.fanxing.xbox.download.ChunkMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SourcePickTest {

    private val urls = listOf(
        "https://a.example.com/f?sig=1",
        "https://b.example.com/f?sig=1",
        "https://c.example.com/f?sig=1"
    )

    @Test
    fun `返回的必须是完整URL而不是主机名`() {
        val bad = HashMap<String, Int>()
        for (i in 0 until 3) {
            for (sw in 0 until 4) {
                val (idx, url) = ChunkMath.pickSource(urls, bad, i, sw)
                assertTrue("必须带 scheme: $url", url.startsWith("https://"))
                assertEquals(urls[idx], url)
            }
        }
    }

    @Test
    fun `坏节点会被跳过`() {
        val bad = HashMap<String, Int>()
        bad["a.example.com"] = 99
        val (_, url) = ChunkMath.pickSource(urls, bad, 0, 0)
        assertTrue(url.contains("b.example.com"))
    }

    @Test
    fun `全部拉黑时清空重来不死循环`() {
        val bad = HashMap<String, Int>()
        urls.forEach { bad[ChunkMath.hostOf(it)] = 99 }
        val (idx, url) = ChunkMath.pickSource(urls, bad, 1, 0)
        assertEquals(urls[idx], url)
        assertTrue(bad.isEmpty())
    }

    @Test
    fun `单源直接返回`() {
        val one = listOf("https://only.example.com/x")
        val (idx, url) = ChunkMath.pickSource(one, HashMap(), 5, 3)
        assertEquals(0, idx)
        assertEquals(one[0], url)
    }
}
