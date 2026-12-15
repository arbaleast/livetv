package com.livetv.android.domain.epg

import java.time.Instant

/**
 * CCTV 节目单条目（纯领域模型，无 Android 依赖）。
 *
 * 字段严格限于实测接口存在的三项：标题与 Unix 秒级起止时刻转成的 [Instant] 绝对时刻。
 * 源接口不提供分类、简介、封面，因此这里不建模这些字段——不为不存在的字段留空壳。
 *
 * [startInstant] / [endInstant] 是绝对时刻，不携带时区；节目归属与"正在播"判定完全按
 * 绝对时间比较，与设备时区无关。固定 `Asia/Shanghai` 只在请求日期与展示格式化时使用。
 */
data class CctvEpgProgram(
    val title: String,
    val startInstant: Instant,
    val endInstant: Instant,
) {
    val durationSeconds: Long
        get() = endInstant.epochSecond - startInstant.epochSecond
}
