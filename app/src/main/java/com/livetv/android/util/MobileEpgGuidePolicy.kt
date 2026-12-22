package com.livetv.android.util

import com.livetv.android.domain.epg.CctvEpgProgram
import com.livetv.android.domain.epg.CctvEpgSchedule
import com.livetv.android.domain.epg.CctvEpgTime
import java.time.Instant

/** 频道号角标：从 epgId 数字段派生两位数字与后缀（plus / 4k 等），与频道名并列显示。 */
data class EpgChannelBadge(val number: String, val suffix: String?)

/**
 * 手机端完整节目流面板的纯策略（无 Android 依赖，可纯 JVM 单测）。
 *
 * 与电视端 [TvEpgGuidePolicy] 分工：进度与时钟周期共享同一权威；电视端快速预览保持 6 档上限，
 * 手机端当日节目单按北京时间自然日独立截取，不复用电视端窗口上限。
 * 卡片宽度与面板高度是**手机端独立尺寸**，改由调用方从横竖屏 dimens 传入间距与内边距，
 * 本对象只做尺寸分配与纯派生计算，不持有任何几何坐标状态。
 *
 * 时间几何已改为「分段对齐标尺 + 钳制宽度顺序卡片」：刻度严格对齐到卡片左边界，
 * 当前指针只在当前档卡片内部移动，不再有贯穿全窗的线性时间轴与每秒像素。
 *
 * 视觉（半透明容器、渐变遮罩、淡入淡出）与视图绑定不入此对象。
 */
object MobileEpgGuidePolicy {

    /** 横屏展开态 EPG 面板自身最大高度占视口高度的比例（≤35%，把画面留给视频）。 */
    const val PANEL_MAX_HEIGHT_RATIO = 0.35f

    /**
     * 横屏「底部控制条 + EPG 面板」组合区最大高度占视口高度的比例（≤48%）。
     *
     * 面板上限还要被组合区上限二次约束，避免面板 35% 叠加底栏与顶栏后吃掉过多画面。
     */
    const val COMBINED_MAX_HEIGHT_RATIO = 0.48f

    /** 横屏一屏预设可见档数（紧凑，约三到四档）。 */
    const val LANDSCAPE_VISIBLE_CARDS = 3

    /** 竖屏窄屏一屏预设可见档数（约一到两档，靠横滑浏览后续）。 */
    const val PORTRAIT_VISIBLE_CARDS = 2

    /** 手机端当日节目单窗口的防御上限，避免异常数据无限膨胀列表。 */
    const val MAX_DAILY_PROGRAMS = 64

    /** 按横竖屏选预设可见档数。 */
    fun visibleCards(isLandscape: Boolean): Int =
        if (isLandscape) LANDSCAPE_VISIBLE_CARDS else PORTRAIT_VISIBLE_CARDS

    /**
     * 按视口宽度与预设可见档数分配单卡宽度（px）。
     *
     * 从视口宽度扣掉左右内边距与卡片间距后均分，最少 1px；视口或档数非正时返回 0，
     * 调用方据此判定「无法布局」并隐藏面板，不画负宽卡片。
     */
    fun cardWidthPx(
        viewportWidthPx: Int,
        visibleCards: Int,
        spacingPx: Int,
        horizontalPaddingPx: Int,
    ): Int {
        if (viewportWidthPx <= 0 || visibleCards <= 0) return 0
        val available = viewportWidthPx - horizontalPaddingPx * 2 - spacingPx * (visibleCards - 1)
        return (available / visibleCards).coerceAtLeast(1)
    }

    /**
     * 按节目时长比例分配单卡宽度，再做最小 / 最大钳制（px）。
     *
     * 以「可见档数均分得到的基准宽度」与「当前档时长」为参照，按时长线性缩放：
     * 5 分钟短节目被最小宽度兜住可读，120 分钟赛事被最大宽度兜住不霸屏。
     * 基准时长或时长非正时直接返回基准宽度；最大宽度小于最小宽度时以最小宽度为准。
     */
    fun cardWidthForDurationPx(
        durationSeconds: Long,
        baseWidthPx: Int,
        baseDurationSeconds: Long,
        minWidthPx: Int,
        maxWidthPx: Int,
    ): Int {
        val lower = minWidthPx.coerceAtLeast(1)
        val upper = maxOf(maxWidthPx, lower)
        if (baseDurationSeconds <= 0 || durationSeconds <= 0 || baseWidthPx <= 0) {
            return baseWidthPx.coerceIn(lower, upper)
        }
        val scaled = baseWidthPx.toFloat() * durationSeconds.toFloat() / baseDurationSeconds.toFloat()
        return scaled.toInt().coerceIn(lower, upper)
    }

    /** EPG 面板自身高度上限（px）：视口高度乘 [PANEL_MAX_HEIGHT_RATIO] 向下取整。 */
    fun panelMaxHeightPx(viewportHeightPx: Int): Int =
        (viewportHeightPx * PANEL_MAX_HEIGHT_RATIO).toInt().coerceAtLeast(0)

    /**
     * 底部组合区（控制条 + EPG 面板）高度上限（px）。
     *
     * 调用方先算组合区上限，扣除底栏实测高度后得到面板可用高度，再与
     * [panelMaxHeightPx] 取较小值，保证「组合区 ≤48% 且面板自身 ≤35%」双重封顶。
     */
    fun combinedMaxHeightPx(viewportHeightPx: Int): Int =
        (viewportHeightPx * COMBINED_MAX_HEIGHT_RATIO).toInt().coerceAtLeast(0)

    /**
     * 在组合区上限内，扣除底栏高度后求面板实际可用高度上限（px）。
     *
     * 同时接受面板自身上限，返回两者较小值；底栏已占满或超出组合区时返回 0，
     * 调用方据 0 判定面板不可展示，不画负高面板。
     */
    fun panelHeightWithinCombined(
        viewportHeightPx: Int,
        bottomBarHeightPx: Int,
    ): Int {
        val room = combinedMaxHeightPx(viewportHeightPx) - bottomBarHeightPx.coerceAtLeast(0)
        return room.coerceAtLeast(0).coerceAtMost(panelMaxHeightPx(viewportHeightPx))
    }

    /**
     * 面板纵向分配方案：横屏预算紧张时逐级精简可选信息行，把有限高度优先留给卡片与标尺。
     *
     * 精简顺序按信息价值从低到高：先隐藏进度文案（进度条与时段已表达进度），再隐藏时段行。
     * 卡片高度取预算扣掉必留信息区与标尺后的余量，下限 [minCardPx] 保证至少一档可读；
     * 预算再小也不画负高卡片，而是返回下限让调用方横向裁切浏览。纯计算，可 JVM 单测。
     */
    data class EpgPanelLayoutPlan(
        val showTimeRange: Boolean,
        val showProgressText: Boolean,
        val cardHeightPx: Int,
    )

    /**
     * 在面板高度预算内分配纵向空间。
     *
     * [infoFixedPx] 为必留信息区（头部 + 节目名 + 进度条 + 内边距 + 各段间距），
     * [timeRangePx] / [progressTextPx] 为可精简的两行，[rulerPx] 为标尺高度。
     * 依次尝试「两行都留 → 只隐藏进度文案 → 只隐藏时段 → 两行都隐藏」，
     * 取第一个能让卡片区达到 [minCardPx] 的方案；都不满足时两行都隐藏、卡片给下限。
     */
    fun allocatePanelHeight(
        budgetPx: Int,
        infoFixedPx: Int,
        timeRangePx: Int,
        progressTextPx: Int,
        rulerPx: Int,
        minCardPx: Int,
    ): EpgPanelLayoutPlan {
        val guaranteed = infoFixedPx.coerceAtLeast(0) + rulerPx.coerceAtLeast(0)
        val room = budgetPx - guaranteed
        val minimum = minCardPx.coerceAtLeast(1)
        if (room - timeRangePx - progressTextPx >= minimum) {
            return EpgPanelLayoutPlan(true, true, room - timeRangePx - progressTextPx)
        }
        if (room - progressTextPx >= minimum) {
            return EpgPanelLayoutPlan(true, false, room - progressTextPx)
        }
        if (room - timeRangePx >= minimum) {
            return EpgPanelLayoutPlan(false, true, room - timeRangePx)
        }
        return EpgPanelLayoutPlan(false, false, maxOf(room, minimum))
    }

    /**
     * 时钟 tick 运行条件：面板处于可见态（展开或浏览）、应用前台、非画中画三者同时满足。
     *
     * 任一条件不满足都不启动或立即撤销 tick，避免后台空转与 PiP 下错误刷新。
     * 这里只判定「面板可见」；3.5s 自动隐藏倒计时的冻结 / 重置由状态机单独管理。
     */
    fun shouldRunClock(panelVisible: Boolean, foreground: Boolean, inPip: Boolean): Boolean =
        panelVisible && foreground && !inPip

    /**
     * 当前档是否变化，决定 tick 重算窗口后是否整块刷新面板。
     *
     * 用标题与开始时刻双字段判定：[CctvEpgProgram] 无 id，仅标题可能在相邻档重复，
     * 叠加开始时刻可唯一区分同一频道的不同节目档。
     */
    fun currentProgramChanged(previous: CctvEpgProgram?, next: CctvEpgProgram?): Boolean = when {
        previous == null && next == null -> false
        previous == null || next == null -> true
        else -> previous.title != next.title || previous.startInstant != next.startInstant
    }

    /**
     * 取手机端当日节目单窗口：从当前节目起到当日末档，按北京时间自然日截断，
     * 次日起播的节目不纳入；最多 [MAX_DAILY_PROGRAMS] 档做防御。
     *
     * 找不到当前节目（空列表或跨夜空档）返回空窗口，调用方据此自动收起面板，
     * 不把下一档提升为当前。
     */
    fun windowFromNow(
        programs: List<CctvEpgProgram>,
        now: Instant,
    ): List<CctvEpgProgram> {
        val window = CctvEpgSchedule.windowFromNow(programs, now, MAX_DAILY_PROGRAMS)
        if (window.isEmpty()) return emptyList()
        val dayEndExclusive = now.atZone(CctvEpgTime.ZONE_SHANGHAI)
            .toLocalDate()
            .plusDays(1)
            .atStartOfDay(CctvEpgTime.ZONE_SHANGHAI)
            .toInstant()
        return window.takeWhile { it.startInstant < dayEndExclusive }
    }

    /**
     * 从 epgId 的数字段派生频道号角标，不查写死映射表。
     *
     * 数字段取连续数字并补零到两位（`cctv1`→`01`、`cctv13`→`13`）；
     * 数字后的字母段作为后缀（`cctv4k`→suffix `k`、`cctv5plus`→`plus`）；
     * 无数字段返回 null，调用方隐藏角标只显示频道名。
     */
    fun channelBadge(epgId: String): EpgChannelBadge? {
        val id = epgId.trim().lowercase()
        val firstDigit = id.indexOfFirst { it in '0'..'9' }
        if (firstDigit < 0) return null
        var digitEnd = firstDigit
        while (digitEnd < id.length && id[digitEnd] in '0'..'9') digitEnd++
        val number = id.substring(firstDigit, digitEnd).padStart(2, '0')
        val suffix = id.substring(digitEnd).takeIf { it.isNotEmpty() && it.all { ch -> ch in 'a'..'z' } }
        return EpgChannelBadge(number, suffix)
    }
}
