package com.livetv.android.player

import com.livetv.android.domain.vod.VodControlCancellation
import com.livetv.android.domain.vod.VodPreparationToken
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Fix 2 回归单测：验证 PlayerManager.Decision.ReResolve 绑定取消作用域、Future 管理与关闭钩子触发。 */
class PlayerManagerReResolveCancellationTest {

    @Test
    fun `Decision ReResolve binds VodPreparationToken, VodControlCancellation scope, and vodResolutionExecutor submit`() {
        val playerManager = File("src/main/java/com/livetv/android/player/PlayerManager.kt")
            .readText(Charsets.UTF_8)
        val start = playerManager.indexOf("is VodSessionController.Decision.ReResolve ->")
        val end = playerManager.indexOf("is VodSessionController.Decision.Fatal ->", startIndex = start)
        assertTrue("ReResolve 分支必须存在", start > 0 && end > start)
        val branch = playerManager.substring(start, end)

        assertTrue("ReResolve 必须先取消旧 token", branch.contains("activeVodResolveToken?.cancel()"))
        assertTrue("ReResolve 必须先取消旧 future", branch.contains("activeVodResolveFuture?.cancel(true)"))
        assertTrue("ReResolve 必须提交到 vodResolutionExecutor.submit", branch.contains("activeVodResolveFuture = vodResolutionExecutor.submit"))
        assertTrue("ReResolve 必须绑定 VodControlCancellation.withScope", branch.contains("VodControlCancellation.withScope"))
        assertTrue("ReResolve 必须恢复 InterruptedException 中断位", branch.contains("Thread.currentThread().interrupt()"))
        assertFalse("ReResolve 不得再使用丢弃句柄的 resolutionExecutor.execute", branch.contains("resolutionExecutor.execute"))
    }

    @Test
    fun `cancelling in-flight ReResolve token immediately fires registerClose hook`() {
        val entered = CountDownLatch(1)
        val closed = AtomicBoolean(false)
        val token = VodPreparationToken()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit {
                VodControlCancellation.withScope(VodControlCancellation.Scope(token = token)) {
                    VodControlCancellation.current()?.token?.registerClose {
                        closed.set(true)
                    }
                    entered.countDown()
                    try {
                        Thread.sleep(5_000L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            token.cancel()
            future.cancel(true)
            assertTrue("取消 token 必须立即触发 registerClose 钩子", closed.get())
            assertTrue(token.isCancelled)
        } finally {
            executor.shutdownNow()
        }
    }
}
