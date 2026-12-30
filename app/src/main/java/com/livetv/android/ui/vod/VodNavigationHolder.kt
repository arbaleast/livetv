package com.livetv.android.ui.vod

import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodWorkSummary
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 进程内导航上下文（ui/vod，方案 B，P5-2A-2）。
 *
 * VOD 的内容实体是纯 Kotlin data class，不是 Parcelable；设计又明确 L2→L3 的选集上下文
 * 只在进程内传递、不跨进程恢复。因此用单调递增的 token 把上下文暂存在进程级 holder，
 * Intent 只携带 token。这不是第二份播放状态：播放会话事实始终由 P1/P3 的会话控制器持有，
 * 这里只暂存页面跳转所需的不可变内容引用。
 */
/** L2→L3 的不可变选集上下文载体，供 L3 宿主在同一模块内读取。 */
data class VodPlayerNavContext(
    val work: VodWorkSummary,
    val ordered: List<VodEpisode>,
    val selectedRef: VodEpisodeRef?,
    val seasonNumber: Int = 1,
    val clickAtMs: Long = 0L,
    val titleLogoUrl: String? = null,
    val seasonAirYear: Int? = null,
    val verifiedAliases: List<String> = emptyList(),
    val startPositionMs: Long? = null,
    val seasonTitle: String? = null,
)

/** L2 作品详情导航载荷：配置变更重建期间可重复读取。 */
data class VodDetailPayload(val work: VodWorkSummary)

object VodNavigationHolder {

    private const val MAX_PLAYER_ENTRIES: Int = 16
    private val seq = AtomicLong(0L)
    private val details = ConcurrentHashMap<Long, VodDetailPayload>()
    private val players = ConcurrentHashMap<Long, VodPlayerNavContext>()

    fun storeDetail(work: VodWorkSummary): Long {
        val token = seq.incrementAndGet()
        details[token] = VodDetailPayload(work)
        return token
    }

    fun takeDetail(token: Long): VodWorkSummary? = details.remove(token)?.work

    /** 存活期读取详情载荷（不移除），供配置变更重建时复用。 */
    fun peekDetail(token: Long): VodDetailPayload? = details[token]

    /** 仅在 Activity 真正退出（非配置变更重建）时释放，防内存 Map 泄漏。 */
    fun releaseDetail(token: Long) {
        details.remove(token)
    }

    fun storePlayer(
        work: VodWorkSummary,
        ordered: List<VodEpisode>,
        selectedRef: VodEpisodeRef?,
        seasonNumber: Int = 1,
        clickAtMs: Long = 0L,
        titleLogoUrl: String? = null,
        seasonAirYear: Int? = null,
        verifiedAliases: List<String> = emptyList(),
        startPositionMs: Long? = null,
        seasonTitle: String? = null,
    ): Long {
        val token = seq.incrementAndGet()
        players[token] = VodPlayerNavContext(
            work,
            ordered.toList(),
            selectedRef,
            seasonNumber,
            clickAtMs,
            titleLogoUrl,
            seasonAirYear,
            verifiedAliases,
            startPositionMs,
            seasonTitle,
        )
        trimPlayersIfNeeded()
        return token
    }

    /** 存活期读取上下文（不移除），供配置变更重建时复用。 */
    fun peekPlayer(token: Long): VodPlayerNavContext? = players[token]

    /** 仅在 Activity 真正退出（非配置变更重建）时释放，防内存泄漏。 */
    fun releasePlayer(token: Long) {
        players.remove(token)
    }

    fun takePlayer(token: Long): VodPlayerNavContext? = players.remove(token)

    private fun trimPlayersIfNeeded() {
        while (players.size > MAX_PLAYER_ENTRIES) {
            val oldest = players.keys.minOrNull() ?: break
            players.remove(oldest)
        }
    }
}
