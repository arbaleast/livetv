package com.livetv.android.domain.vod

/**
 * 作品外部身份映射（纯 Kotlin，零 Android / JSON 依赖）。
 *
 * 仅用于通过已验证外部 ID（TMDB / 豆瓣 / IMDb）建立跨源作品身份关联；
 * 未验证（[verified] == false）记录绝不参与自动归并，也不允许仅凭中文片名自动合卡。
 */
data class VodExternalId(
    val workId: String,
    val tmdbId: String? = null,
    val doubanId: String? = null,
    val imdbId: String? = null,
    val verified: Boolean = false,
) {
    init {
        require(workId.isNotBlank()) { "workId must not be blank" }
        require(tmdbId == null || tmdbId.isNotBlank()) { "tmdbId must not be blank when provided" }
        require(doubanId == null || doubanId.isNotBlank()) { "doubanId must not be blank when provided" }
        require(imdbId == null || imdbId.isNotBlank()) { "imdbId must not be blank when provided" }
    }

    /** 规范化后的全部非空外部 ID 键（带命名空间前缀，防跨平台数字 ID 碰撞）。 */
    fun normalizedKeys(): Set<String> = buildSet {
        tmdbId?.trim()?.takeIf { it.isNotEmpty() }?.let { add("tmdb:$it") }
        doubanId?.trim()?.takeIf { it.isNotEmpty() }?.let { add("douban:$it") }
        imdbId?.trim()?.takeIf { it.isNotEmpty() }?.let { add("imdb:${it.lowercase()}") }
    }
}

enum class VodExternalIdRejectReason {
    UNVERIFIED_MAPPING,
    NO_EXTERNAL_ID,
    CONFLICTING_EXTERNAL_ID,
    CONFLICTING_WORK_ID,
}

data class VodExternalIdRejection(
    val entry: VodExternalId,
    val reason: VodExternalIdRejectReason,
)

data class VodExternalIdMergeResult(
    val acceptedByWorkId: Map<String, VodExternalId>,
    val rejections: List<VodExternalIdRejection>,
)

/**
 * 外部身份映射纯函数归并/校验器。
 *
 * 硬约束：
 * 1. 仅接受 [VodExternalId.verified] == true 且至少含一个外部 ID 的映射；
 * 2. 严禁因中文标题相同自动合并未建立映射的作品；
 * 3. 单一外部 ID（如 `tmdb:123`）不得同时指向多个冲突的 `workId`，命中即拒绝冲突条目。
 */
object VodExternalIdMerger {

    /** 判定两条映射是否允许归并到同一 `workId`。 */
    fun canMerge(existing: VodExternalId, incoming: VodExternalId): Boolean {
        if (!existing.verified || !incoming.verified) return false
        if (existing.workId != incoming.workId) return false
        val existingKeys = existing.normalizedKeys()
        val incomingKeys = incoming.normalizedKeys()
        if (existingKeys.isEmpty() || incomingKeys.isEmpty()) return false
        if (hasFieldConflict(existing.tmdbId, incoming.tmdbId)) return false
        if (hasFieldConflict(existing.doubanId, incoming.doubanId)) return false
        if (hasFieldConflict(existing.imdbId?.lowercase(), incoming.imdbId?.lowercase())) return false
        return existingKeys.any { it in incomingKeys }
    }

    /** 校验并归并一批外部 ID 映射；冲突与未验证条目全部进入 [VodExternalIdMergeResult.rejections]。 */
    fun mergeAll(entries: List<VodExternalId>): VodExternalIdMergeResult {
        val accepted = LinkedHashMap<String, VodExternalId>()
        val ownerByExternalKey = HashMap<String, String>()
        val rejections = mutableListOf<VodExternalIdRejection>()

        for (entry in entries) {
            if (!entry.verified) {
                rejections += VodExternalIdRejection(entry, VodExternalIdRejectReason.UNVERIFIED_MAPPING)
                continue
            }
            val keys = entry.normalizedKeys()
            if (keys.isEmpty()) {
                rejections += VodExternalIdRejection(entry, VodExternalIdRejectReason.NO_EXTERNAL_ID)
                continue
            }
            val conflictingOwner = keys.firstOrNull { key ->
                val owner = ownerByExternalKey[key]
                owner != null && owner != entry.workId
            }
            if (conflictingOwner != null) {
                rejections += VodExternalIdRejection(entry, VodExternalIdRejectReason.CONFLICTING_WORK_ID)
                continue
            }
            val current = accepted[entry.workId]
            if (current == null) {
                accepted[entry.workId] = entry
                keys.forEach { ownerByExternalKey[it] = entry.workId }
            } else {
                if (hasFieldConflict(current.tmdbId, entry.tmdbId) ||
                    hasFieldConflict(current.doubanId, entry.doubanId) ||
                    hasFieldConflict(current.imdbId?.lowercase(), entry.imdbId?.lowercase())
                ) {
                    rejections += VodExternalIdRejection(entry, VodExternalIdRejectReason.CONFLICTING_EXTERNAL_ID)
                    continue
                }
                val merged = VodExternalId(
                    workId = current.workId,
                    tmdbId = current.tmdbId ?: entry.tmdbId,
                    doubanId = current.doubanId ?: entry.doubanId,
                    imdbId = current.imdbId ?: entry.imdbId,
                    verified = true,
                )
                accepted[entry.workId] = merged
                merged.normalizedKeys().forEach { ownerByExternalKey[it] = merged.workId }
            }
        }
        return VodExternalIdMergeResult(
            acceptedByWorkId = accepted,
            rejections = rejections,
        )
    }

    private fun hasFieldConflict(a: String?, b: String?): Boolean {
        val left = a?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val right = b?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return left != right
    }
}
