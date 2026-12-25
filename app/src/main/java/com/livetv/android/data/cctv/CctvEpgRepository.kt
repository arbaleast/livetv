package com.livetv.android.data.cctv

import com.livetv.android.domain.epg.CctvEpgProgram
import com.livetv.android.domain.epg.CctvEpgResolution
import com.livetv.android.domain.epg.CctvEpgSchedule
import com.livetv.android.domain.epg.CctvEpgTime
import java.time.Instant
import java.util.LinkedHashSet
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * CCTV EPG 仓储：协调抓取窗口、按频道 in-flight 单飞合并、剥壳解析与缓存更新矩阵（纯 Kotlin）。
 *
 * 职责边界（R06 / R07）：
 * - 负责请求协调：按北京时间判断抓取窗口、同频道请求单飞合并，跨频道各自入队不吞请求，在单线程后台执行器串行抓取、不阻塞主线程；抓取结果转 [CctvEpgProgram] 列表；
 * - 不持有世代、不写界面、不碰磁盘——世代由 UI 侧持有，缓存由 [CctvEpgStore] 负责；
 * - 任何失败都归类为「未命中」，不抛异常、不污染缓存、不阻塞调用线程。
 *
 * 抓取窗口（常态省流量、边界补数据）：
 * - 白天：只取当日；
 * - 北京时间晚间 [NEXT_DAY_HOUR] 点后：补拉次日一档；
 * - 凌晨 [EARLY_MORNING_END_HOUR] 点前且当前没有正在播节目：懒补前一日一档。
 */
class CctvEpgRepository(
    private val fetcher: CctvEpgFetcher,
    private val store: CctvEpgStore,
    private val nowProvider: () -> Instant = { Instant.now() },
    private val executor: Executor = DEFAULT_EXECUTOR,
) {

    /** 按规范化 epgId 隔离的在途请求回调表：同频道请求单飞合并，跨频道各自入队不吞请求，在单线程后台执行器串行抓取、不阻塞主线程。 */
    private val inFlightLock = Any()
    private val inFlightCallbacks = HashMap<String, MutableList<((CctvEpgResolution) -> Unit)?>>()

    /** 当前有效节目列表（同步读缓存，零 IO），未命中返回空列表。 */
    fun currentPrograms(epgId: String): List<CctvEpgProgram> =
        store.programs(CctvEpgEndpoints.normalizeEpgId(epgId))

    /** 按当前时刻定位正在播 / 接下来播；未命中由 UI 侧隐藏。 */
    fun resolveNow(epgId: String, now: Instant = nowProvider()): CctvEpgResolution =
        CctvEpgSchedule.resolveNow(currentPrograms(epgId), now)

    /**
     * 异步刷新：把抓取与解析放到 [executor]，主线程不阻塞。
     *
     * 同频道的并发刷新按 [id] 单飞合并并在完成后统一回调，跨频道切台各自入队互不吞请求；
     * 完成回调在 [executor] 线程上执行，需要回主线程的调用方应自行用 Handler 包装。
     */
    fun refreshAsync(epgId: String, onComplete: ((CctvEpgResolution) -> Unit)? = null) {
        val id = CctvEpgEndpoints.normalizeEpgId(epgId)
        if (id.isEmpty() || id == SKIP_EPG_ID) {
            onComplete?.invoke(resolveNow(id))
            return
        }
        // 未过期的进程内缓存直接用：常态下一次直播窗口内只抓一回，省流量。
        if (store.get(id) != null) {
            onComplete?.invoke(resolveNow(id))
            return
        }
        val shouldSchedule = synchronized(inFlightLock) {
            val waiting = inFlightCallbacks[id]
            if (waiting != null) {
                waiting.add(onComplete)
                false
            } else {
                inFlightCallbacks[id] = mutableListOf(onComplete)
                true
            }
        }
        if (!shouldSchedule) return

        executor.execute {
            val callbacks = try {
                refreshSync(id)
                synchronized(inFlightLock) { inFlightCallbacks.remove(id).orEmpty() }
            } catch (_: Throwable) {
                synchronized(inFlightLock) { inFlightCallbacks.remove(id).orEmpty() }
            }
            val resolution = resolveNow(id)
            callbacks.forEach { callback ->
                runCatching { callback?.invoke(resolution) }
            }
        }
    }

    /**
     * 同步刷新（供单测与后台调用）；按抓取窗口逐日抓取、剥壳、解析并按矩阵落缓存。
     * 任何异常都被吞掉并归类为未命中，保证 EPG 失败不影响播放主链路。
     */
    internal fun refreshSync(epgId: String) {
        val id = CctvEpgEndpoints.normalizeEpgId(epgId)
        if (id.isEmpty() || id == SKIP_EPG_ID) return
        val now = nowProvider()
        val merged = mutableListOf<CctvEpgProgram>()
        var sawEmptySuccess = false
        var sawFailure = false
        for (date in datesToFetch(id, now)) {
            val result = runCatching {
                fetcher.fetch(
                    url = CctvEpgEndpoints.epgUrl(id, date),
                    headers = CctvEpgEndpoints.requestHeaders(id),
                )
            }.getOrNull()
            if (result == null) {
                sawFailure = true
                continue
            }

            when (result) {
                is CctvEpgFetchResult.Success -> {
                    val stripped = stripJsonp(result.body)
                    val programs = CctvEpgParser.parse(stripped, id)
                    if (programs.isNotEmpty()) {
                        merged += programs
                    } else {
                        sawEmptySuccess = true
                    }
                }

                // 任一日期失败：本次结果视为不完整，既不覆写有效缓存，也不写负缓存。
                is CctvEpgFetchResult.HttpError,
                is CctvEpgFetchResult.NetworkError,
                CctvEpgFetchResult.Timeout,
                CctvEpgFetchResult.ResponseTooLarge,
                -> sawFailure = true
            }
        }
        // 任一日期失败时保留仍有效的缓存；若没有有效缓存，仍把已成功日期的节目写入，
        // 避免缓存过期后遇到部分失败导致节目单长期为空。失败情形不写负缓存。
        val hasValidCache = store.get(id) != null
        if (sawFailure && hasValidCache) {
            return
        }
        if (merged.isNotEmpty()) {
            val combined = merged
                .distinctBy { it.startInstant to it.endInstant }
                .sortedBy { it.startInstant }
            store.putValid(id, combined)
        } else if (!sawFailure && sawEmptySuccess) {
            // 业务空（含剥壳失败 / 缺频道节点）：不覆盖有效缓存。
            store.recordEmptyIfAbsent(id)
        }
    }

    /**
     * 按北京时间决定本次要抓哪些日期 `yyyyMMdd`。
     *
     * 抓取窗口只看北京小时与「当前有没有正在播节目」，避免白天每次冷启都并发拉两档：
     * - 有正在播节目（常态白天）：只取当日；
     * - 晚间（[NEXT_DAY_HOUR] 点后）：当日 + 次日（跨夜节目常落在次日接口）；
     * - 凌晨（[EARLY_MORNING_END_HOUR] 点前）且当前未命中：前一日 + 当日。
     *
     * 结果去重并保持顺序（前一日 → 当日 → 次日）。
     */
    internal fun datesToFetch(epgId: String, now: Instant = nowProvider()): List<String> {
        val today = CctvEpgTime.dateD(now)
        val hour = now.atZone(CctvEpgTime.ZONE_SHANGHAI).hour
        val hasPlaying = resolveNow(epgId, now) is CctvEpgResolution.Playing

        val dates = LinkedHashSet<String>()
        if (!hasPlaying && hour < EARLY_MORNING_END_HOUR) {
            dates.add(CctvEpgTime.dateD(now.minusSeconds(SECONDS_PER_DAY)))
        }
        dates.add(today)
        if (hour >= NEXT_DAY_HOUR) {
            dates.add(CctvEpgTime.dateD(now.plusSeconds(SECONDS_PER_DAY)))
        }
        return dates.toList()
    }

    companion object {
        /** 点播轮播频道，无节目单，直接跳过。 */
        const val SKIP_EPG_ID = "cctv4k"

        /** 北京时间晚间补拉次日的起始小时。 */
        const val NEXT_DAY_HOUR = 21

        /** 凌晨（此小时之前）跨日空档懒补前一日。 */
        const val EARLY_MORNING_END_HOUR = 5

        private const val SECONDS_PER_DAY = 24L * 60L * 60L

        private val DEFAULT_EXECUTOR: Executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "cctv-epg-io").apply { isDaemon = true }
        }
    }
}
