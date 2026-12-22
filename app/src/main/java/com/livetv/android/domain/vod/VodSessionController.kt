package com.livetv.android.domain.vod

import com.livetv.android.domain.stream.StreamResolveError

/**
 * VOD 单集播放会话控制器（P1 冻结，纯 Kotlin，无 Android / Media3 依赖）。
 *
 * 每个 `playVod` 建一个实例。它唯一负责候选列表的游标、失败地址去重、切线与终态裁决；
 * 同一线路的退避阶梯与重试次数由播放层的 `RetryPolicy` 负责，两者不重复管理游标。
 *
 * 两个世代：
 * - 会话世代 [sessionGeneration]：切集或 stop 时由播放层销毁旧控制器并新建，丢弃其全部回调；
 * - 加载世代 [loadGeneration]：同集切线或重解析时递增，播放层用它校验异步回包是否过期。
 */
class VodSessionController(
    candidates: List<VodLineCandidate>,
    val sessionGeneration: Long = 0L,
) {

    /** 当前生效的有序候选（安全候选在前，已失败地址会从游标推进中跳过）。 */
    private var activeCandidates: MutableList<VodLineCandidate> =
        VodLineSelectionPolicy.ordered(candidates).toMutableList()

    private val failedUrls = LinkedHashSet<String>()
    private var cursor = 0
    private var reResolveBudget = DEFAULT_RESOLVE_BUDGET

    /** 当前在播候选 URL；用于防止异常传入空 failedUrl 时重复选中同一线路。 */
    private var currentUrl: String? = null

    /** 切线/重解析前采样的续播位置；null 表示没有采样值。 */
    var resumePositionMs: Long? = null
        private set

    /** 同集内的加载世代，切线与重解析时递增。 */
    var loadGeneration: Long = 0L
        private set

    /** 是否仍有未失败、可播放的候选。 */
    val hasPlayableCandidate: Boolean
        get() = activeCandidates.any { addressOf(it) != null && it.url !in failedUrls }

    /** 失败地址快照（供单测与日志断言）。 */
    fun failedUrlsSnapshot(): Set<String> = failedUrls.toSet()

    /**
     * 当前有序且未失败的候选线路快照（供 L3 线路抽屉展示）。
     * 已失败地址与未通过安全校验的候选不返回；顺序与播放层一致（优先级降序）。
     */
    fun candidatesSnapshot(): List<VodLineCandidate> =
        activeCandidates.filter { addressOf(it) != null && it.url !in failedUrls }

    /** 当前在播线路在 [candidatesSnapshot] 中的索引；未起播或已失效返回 -1。 */
    fun currentIndex(): Int {
        val url = currentUrl ?: return -1
        return candidatesSnapshot().indexOfFirst { it.url == url }
    }

    /**
     * 手动切到指定地址的候选线路（同集、单次切线，不重建会话世代）。
     *
     * 目标必须在当前有序未失败候选内；采样续播位置后递增加载世代，产出 [Decision.PlayLine]
     * 交给播放层执行。目标无效时返回 null，调用方零动作——这是「多线才显示线路入口、
     * 无有效候选不产生可点按钮」在领域侧的保证。
     */
    fun switchTo(url: String): Decision? {
        if (url.isBlank()) return null
        val target = activeCandidates.firstOrNull {
            it.url == url && addressOf(it) != null && it.url !in failedUrls
        } ?: return null
        cursor = activeCandidates.indexOfFirst { it.url == url }.coerceAtLeast(0)
        loadGeneration++
        currentUrl = addressOf(target)
        return Decision.PlayLine(target, resumePositionMs, loadGeneration, sessionGeneration)
    }

    /** 异步回包是否属于当前加载世代。 */
    fun isLoadCurrent(generation: Long): Boolean = generation == loadGeneration

    /** 会话决策：播放层只负责执行，不再自行裁决线路。 */
    sealed interface Decision {
        data class PlayLine(
            val candidate: VodLineCandidate,
            val startPositionMs: Long?,
            val loadGeneration: Long,
            val sessionGeneration: Long,
        ) : Decision

        data class ReResolve(
            val loadGeneration: Long,
            val sessionGeneration: Long,
        ) : Decision

        data class Fatal(val error: StreamResolveError) : Decision

        /** 正常播完：不重试、不切线、不进入自动连播。 */
        data object Ended : Decision
    }

    /** 首次起播：选第一条可用候选，用调用方给定的起播位置（负值归一为 0）。 */
    fun initial(startPositionMs: Long? = null): Decision {
        val normalized = startPositionMs?.coerceAtLeast(0L)
        if (normalized != null) notePosition(normalized)
        val first = nextUntried() ?: return Decision.Fatal(StreamResolveError.UNSUPPORTED_SOURCE)
        loadGeneration++
        currentUrl = addressOf(first)
        return Decision.PlayLine(first, normalized, loadGeneration, sessionGeneration)
    }

    /** 采样当前播放位置，作为下一次切线/重解析的续播点。非法负值忽略。 */
    fun notePosition(positionMs: Long) {
        if (positionMs >= 0L) resumePositionMs = positionMs
    }

    /**
     * 同一线路重试耗尽或遇到 404 / SourceParsing 等不可重试的单线失败。
     * 记入失败地址后沿游标切入下一条未试候选；全部耗尽才 [Decision.Fatal]。
     */
    fun onLineFailure(failedUrl: String, error: StreamResolveError): Decision {
        // 空 failedUrl（如 activeSession 尚未就绪）不能记入失败集合导致游标停在原线路死循环，
        // 回退到当前在播 URL 才能推进游标。
        failedUrls += failedUrl.ifBlank { currentUrl ?: failedUrl }
        return advanceOrFatal(error)
    }

    /**
     * 401 / 403 / 410：记入失败地址，预算未耗尽时触发一次 `forceRefresh` 重解析。
     *
     * 403 统一经 [classifyHttp403] 判定：首次签名失败归类为 `SignedUrlExpired` 并消耗一次
     * 重取预算；预算耗尽后归类为 `GeoOrRoleBlocked` 或 `HttpStatus(403, MEDIA)`，两者都不
     * 再重取。404/TLS 不进入本方法，由调用方直接切线。
     */
    fun onForbidden(
        failedUrl: String,
        isSignedUrl: Boolean = true,
        alreadyRefetched: Boolean = reResolveBudget <= 0,
    ): Decision {
        failedUrls += failedUrl.ifBlank { currentUrl ?: failedUrl }
        val classified = classifyHttp403(
            stage = VodRequestStage.MEDIA,
            isSignedUrl = isSignedUrl,
            alreadyRefetched = alreadyRefetched,
        )
        return when (classified) {
            VodSiteError.SignedUrlExpired -> if (reResolveBudget > 0) {
                reResolveBudget--
                loadGeneration++
                Decision.ReResolve(loadGeneration, sessionGeneration)
            } else {
                advanceOrFatal(StreamResolveError.HTTP_FORBIDDEN)
            }
            VodSiteError.GeoOrRoleBlocked,
            is VodSiteError.HttpStatus,
            -> advanceOrFatal(StreamResolveError.HTTP_FORBIDDEN)
            else -> advanceOrFatal(StreamResolveError.UNSUPPORTED_SOURCE)
        }
    }

    /** 429：直接快速失败，不重解析、不切线。 */
    fun onRateLimited(): Decision = Decision.Fatal(StreamResolveError.HTTP_RATE_LIMITED)

    /**
     * 消费一次重解析结果：把新地址（过滤失败地址后）置于候选最前并切入恢复位置；
     * 重解析失败或新地址全部命中失败地址时，沿原游标尝试下一条未试候选。
     */
    fun onReResolveResult(result: VodResolveResult): Decision {
        if (result is VodResolveResult.Success) {
            val fresh = VodLineSelectionPolicy.ordered(result.session.candidates)
                .filter { addressOf(it) != null && it.url !in failedUrls }
            if (fresh.isNotEmpty()) {
                val oldUntried = activeCandidates.drop(cursor)
                    .filter { addressOf(it) != null && it.url !in failedUrls }
                // 按 URL 去重（不是 data class 全字段）：同一 URL 不同 priority/headers 视为同一线路，
                // 新地址优先，旧未试线路作为后备保留。
                activeCandidates = (fresh + oldUntried).distinctBy { it.url }.toMutableList()
                cursor = 0
            }
        }
        val fallback = if (result is VodResolveResult.Failure) result.error
            else StreamResolveError.UNSUPPORTED_SOURCE
        return advanceOrFatal(fallback)
    }

    /** 播放成功：复位单次重解析预算，长播后再次失败仍可刷新一次。 */
    fun markRecovered() {
        reResolveBudget = DEFAULT_RESOLVE_BUDGET
    }

    /** 正常播完：不重试、不切线。 */
    fun onEnded(): Decision = Decision.Ended

    /** 沿游标找下一条未失败候选并切入；无可用候选则终态失败。 */
    private fun advanceOrFatal(error: StreamResolveError): Decision {
        val next = nextUntried() ?: return Decision.Fatal(error)
        loadGeneration++
        currentUrl = addressOf(next)
        return Decision.PlayLine(next, resumePositionMs, loadGeneration, sessionGeneration)
    }

    private fun nextUntried(): VodLineCandidate? {
        while (cursor < activeCandidates.size) {
            val candidate = activeCandidates[cursor]
            if (addressOf(candidate) != null && candidate.url !in failedUrls) return candidate
            cursor++
        }
        return null
    }

    private fun addressOf(candidate: VodLineCandidate): String? =
        VodLineSelectionPolicy.addressOf(candidate)

    companion object {
        /** 单次会话的重解析预算，与 `StreamRefreshCoordinator` 的 403 单次刷新语义一致。 */
        const val DEFAULT_RESOLVE_BUDGET = 1

        /**
         * 续播位置越界保护：时长未知（null）或非正值时不做减法，但至少夹到非负；
         * 只有时长已知且有效才夹到 `[0, durationMs]`。
         *
         * 未知时长用可空表达，不使用任何 Long 哨兵——Media3 的 `C.TIME_UNSET`
         * 是 `Long.MIN_VALUE + 1`、`C.TIME_END_OF_SOURCE` 是 `Long.MIN_VALUE`，
         * 桥接层应先把两者归一成 null 再传入此处，避免哨兵错位导致无效减法。
         */
        fun clampResumePosition(positionMs: Long, durationMs: Long?): Long {
            if (durationMs == null || durationMs <= 0L) return positionMs.coerceAtLeast(0L)
            return positionMs.coerceIn(0L, durationMs)
        }
    }
}
