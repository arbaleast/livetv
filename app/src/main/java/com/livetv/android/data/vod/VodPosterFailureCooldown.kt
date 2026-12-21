package com.livetv.android.data.vod

/**
 * 海报拉取失败的会话内短冷却（纯 JVM 可测）。
 *
 * 命中 `403`、`410` 或解码异常后，同一规范化地址在 [cooldownMs] 内不再回源，
 * 防止滚动与重绑定把失效地址反复打到源站形成死循环。只存内存，进程重启即清空。
 */
class VodPosterFailureCooldown(
    private val cooldownMs: Long,
    private val clockMs: () -> Long,
) {
    private val failedAt = HashMap<String, Long>()

    @Synchronized
    fun markFailed(key: String) {
        failedAt[key] = clockMs()
    }

    @Synchronized
    fun isCoolingDown(key: String): Boolean {
        val at = failedAt[key] ?: return false
        val elapsed = clockMs() - at
        if (elapsed in 0 until cooldownMs) return true
        failedAt.remove(key)
        return false
    }

    @Synchronized
    fun clear() {
        failedAt.clear()
    }
}
