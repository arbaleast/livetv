package com.livetv.android.domain.epg

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * CCTV EPG 的时间工具（纯 Kotlin）。
 *
 * 固定 `Asia/Shanghai` 用于计算请求日期 `d`、把 [Instant] 格式化成界面时刻，
 * 以及截断手机端当日节目单到自然日末。
 * 节目归属与「正在播」判定走绝对时刻比较（见 [CctvEpgSchedule]），绝不经过这里，
 * 因此设备时区变更、夏令时或境外设备都不会影响对位结果。
 */
object CctvEpgTime {

    /** 节目源与展示使用的固定时区，不随系统时区漂移。 */
    val ZONE_SHANGHAI: ZoneId = ZoneId.of("Asia/Shanghai")

    private val DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd")
    private val CLOCK_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

    /** 请求参数 `d`：`yyyyMMdd`，按北京时间归属。 */
    fun dateD(now: Instant): String =
        now.atZone(ZONE_SHANGHAI).toLocalDate().format(DATE_FORMATTER)

    /** 界面展示用的本地时刻 `HH:mm`，按北京时间格式化。 */
    fun formatClock(instant: Instant): String =
        instant.atZone(ZONE_SHANGHAI).toLocalTime().format(CLOCK_FORMATTER)

    /** 完整的本地日期时间（仅用于调试与日志，业务不用）。 */
    fun formatDateTime(instant: Instant): String =
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)
            .withZone(ZONE_SHANGHAI)
            .format(instant)
}
