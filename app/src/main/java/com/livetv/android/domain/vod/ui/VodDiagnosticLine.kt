package com.livetv.android.domain.vod.ui

/** 诊断日志的语义色调，由界面层映射为具体颜色。 */
enum class VodDiagnosticTone {
    NORMAL,
    SUCCESS,
    ERROR,
}

/** 一行脱敏后的诊断文案及其展示色调。 */
data class VodDiagnosticLine(
    val text: String,
    val tone: VodDiagnosticTone = VodDiagnosticTone.NORMAL,
)
