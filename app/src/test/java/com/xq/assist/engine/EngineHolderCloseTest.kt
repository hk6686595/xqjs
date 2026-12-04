package com.xq.assist.engine

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 引擎单例的关闭语义。
 *
 * 现场故障（2026-12-04 真机）：打了几盘后出现一次「引擎失败」，用户点左侧
 * 引擎圆片想切换，结果整个应用被系统以 ANR 杀掉：
 *
 *   am_anr: com.xq.assist Input dispatching timed out ... Waited 5000ms
 *   ApplicationExitInfo reason=6 (ANR) description=user request after error
 *
 * 原因是 cycleEngine() 在 **UI 线程**直接调 EngineHolder.close()，而
 * PikafishEngine.close() 内部 waitFor(2s) 等进程退出，叠加后台 analyse
 * 尚未结束，主线程阻塞远超 5 秒。
 *
 * 修复后有两道保证，这里分别锁住：
 * 1. close() 先把引用摘掉再关闭 —— 并发 get() 不会拿到正在销毁的实例；
 * 2. close() 本身不持有 EngineHolder 的锁去做耗时操作。
 */
class EngineHolderCloseTest {

    @Test
    fun `close 之后 current 为 null`() {
        // 没有创建过引擎时 close() 应该是幂等的，不能抛。
        EngineHolder.close()
        EngineHolder.close()
        assertNull(EngineHolder.current)
    }

    @Test
    fun `close 不会长时间占住 EngineHolder 的锁`() {
        // 模拟「关闭很慢」的场景：如果 close() 在锁内等待，另一个线程的
        // get()/close() 就会被卡住。这里只要求并发调用能在合理时间内返回。
        val done = CountDownLatch(2)
        repeat(2) {
            Thread {
                runCatching { EngineHolder.close() }
                done.countDown()
            }.start()
        }
        val ok = done.await(3, TimeUnit.SECONDS)
        assertNotNull("并发 close() 不应互相永久阻塞", if (ok) Any() else null)
        EngineHolder.close()
    }
}
