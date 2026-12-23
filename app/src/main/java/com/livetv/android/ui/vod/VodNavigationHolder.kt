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
)

object VodNavigationHolder {

    private data class DetailContext(val work: VodWorkSummary)

    private val seq = AtomicLong(0L)
    private val details = ConcurrentHashMap<Long, DetailContext>()
    private val players = ConcurrentHashMap<Long, VodPlayerNavContext>()

    fun storeDetail(work: VodWorkSummary): Long {
        val token = seq.incrementAndGet()
        details[token] = DetailContext(work)
        return token
    }

    fun takeDetail(token: Long): VodWorkSummary? = details.remove(token)?.work

    fun storePlayer(
        work: VodWorkSummary,
        ordered: List<VodEpisode>,
        selectedRef: VodEpisodeRef?,
        seasonNumber: Int = 1,
        clickAtMs: Long = 0L,
        titleLogoUrl: String? = null,
    ): Long {
        val token = seq.incrementAndGet()
        players[token] = VodPlayerNavContext(
            work,
            ordered.toList(),
            selectedRef,
            seasonNumber,
            clickAtMs,
            titleLogoUrl,
        )
        return token
    }

    fun takePlayer(token: Long): VodPlayerNavContext? = players.remove(token)
}
