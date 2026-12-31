package com.livetv.android.domain.vod

import java.util.concurrent.CopyOnWriteArrayList

/** 中止信号与阻塞资源关闭钩子，由准备层的令牌实现。 */
interface VodCancellationHandle {
    val isCancelled: Boolean
    fun registerClose(handler: () -> Unit)
    fun unregisterClose(handler: () -> Unit) = Unit
}

/** 单次准备/解析令牌；取消后在途工作必须尽快停止且不提交结果。 */
class VodPreparationToken : VodCancellationHandle {
    @Volatile
    override var isCancelled: Boolean = false
        private set

    private val closeHandlers = CopyOnWriteArrayList<() -> Unit>()

    fun cancel() {
        if (isCancelled) return
        isCancelled = true
        closeHandlers.forEach { runCatching { it() } }
        closeHandlers.clear()
    }

    /** 注册阻塞资源关闭钩子；令牌已取消时立即执行。 */
    override fun registerClose(handler: () -> Unit) {
        if (isCancelled) {
            runCatching { handler() }
        } else {
            closeHandlers.add(handler)
            if (isCancelled && closeHandlers.remove(handler)) {
                runCatching { handler() }
            }
        }
    }

    override fun unregisterClose(handler: () -> Unit) {
        closeHandlers.remove(handler)
    }

    /** 仅供同模块单测观察滞留句柄数；不对外暴露为业务 API。 */
    internal fun activeCloseHandlerCountForTest(): Int = closeHandlers.size
}

/**
 * 控制面在途请求的会话归属与取消绑定。
 *
 * 在提交到工作线程前绑定当前 `(sessionId, generation)` 与 [VodCancellationHandle]，
 * 线程内通过 [current] 读取，避免异步回调隐式落入 [VodTraceRecorder] 的全局活跃会话，
 * 也避免旧会话 30s 超时污染新世代。
 */
object VodControlCancellation {
    data class Scope(
        val token: VodCancellationHandle? = null,
        val trace: VodTraceContext? = null,
    ) {
        val isCancelled: Boolean get() = token?.isCancelled == true
    }

    private val scopeRef = ThreadLocal<Scope>()

    fun bind(scope: Scope?) {
        if (scope == null) scopeRef.remove() else scopeRef.set(scope)
    }

    /**
     * 在当前线程作用域内临时绑定 [scope]，并在 `finally` 中恢复之前的 [Scope]（而非直接清空），
     * 防止嵌套绑定被内层清空或线程池复用时残留已取消的令牌。
     */
    inline fun <T> withScope(scope: Scope?, block: () -> T): T {
        val previous = current()
        bind(scope)
        return try {
            block()
        } finally {
            bind(previous)
        }
    }

    fun current(): Scope? = scopeRef.get()

    fun currentTrace(): VodTraceContext? = scopeRef.get()?.trace

    fun isCancelled(): Boolean = scopeRef.get()?.isCancelled == true
}
