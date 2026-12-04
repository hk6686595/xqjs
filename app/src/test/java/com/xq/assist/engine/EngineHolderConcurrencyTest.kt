package com.xq.assist.engine

import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 引擎单例的并发重建语义。
 *
 * 现场故障（2026-12-04 真机）：打了几盘后出现「引擎进程已退出」，
 * 但过一会儿又能继续分析。日志显示问题发生时 5 秒内起了 5–7 个
 * pikafish/newgg 进程，输出流互相串。
 *
 * 根因是 EngineHolder 用两个独立的 @Volatile 字段（engine / config）保存
 * 「实例」与「它对应的配置」。无锁快路径可能读到撕裂的组合：旧 engine 配
 * 新 config，判定「配置没变」，于是把一个正在被销毁的实例返回出去；调用方
 * 拿它去 analyse，又触发重建，如此反复堆积进程。
 *
 * 修复后二者合成一个不可变对象（Held），一次读取拿到完整配对。
 * 这里锁住「并发访问不会死锁、状态始终干净」这两点。
 */
class EngineHolderConcurrencyTest {

    @Test
    fun `并发 close 与 current 不会死锁`() {
        val threads = 8
        val done = CountDownLatch(threads)
        val failures = AtomicInteger(0)
        repeat(threads) { i ->
            Thread {
                runCatching {
                    if (i % 2 == 0) EngineHolder.close() else EngineHolder.current
                }.onFailure { failures.incrementAndGet() }
                done.countDown()
            }.start()
        }
        val ok = done.await(5, TimeUnit.SECONDS)
        EngineHolder.close()
        org.junit.Assert.assertTrue("并发访问应在 5 秒内全部返回，否则说明有锁竞争", ok)
        org.junit.Assert.assertEquals("并发 close/current 不应抛异常", 0, failures.get())
    }

    @Test
    fun `未创建引擎时 current 为 null`() {
        EngineHolder.close()
        assertNull(EngineHolder.current)
    }

    @Test
    fun `close 幂等`() {
        EngineHolder.close()
        EngineHolder.close()
        EngineHolder.close()
        assertNull(EngineHolder.current)
    }
}
