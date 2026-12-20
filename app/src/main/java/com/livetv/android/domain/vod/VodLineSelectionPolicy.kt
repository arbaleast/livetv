package com.livetv.android.domain.vod

/**
 * 线路选择纯策略（P1 冻结）。
 *
 * `priority` 数值越大优先级越高；同优先级保持输入顺序，即稳定排序。
 * 只保留通过安全校验的 HTTPS 候选；`REJECTED` 一律过滤。
 */
object VodLineSelectionPolicy {

    fun ordered(candidates: List<VodLineCandidate>): List<VodLineCandidate> =
        candidates
            .filter { it.urlSafety == UrlSafetyState.VALIDATED_HTTPS }
            .sortedByDescending { it.priority }

    fun addressOf(candidate: VodLineCandidate): String? =
        candidate.url.takeIf {
            it.isNotBlank() && candidate.urlSafety == UrlSafetyState.VALIDATED_HTTPS
        }

    /** 有序候选为空时（输入为空或全部 `REJECTED`）按 `UNSUPPORTED_SOURCE` 快速失败。 */
    fun isEmptyAfterFilter(candidates: List<VodLineCandidate>): Boolean =
        ordered(candidates).isEmpty()
}
