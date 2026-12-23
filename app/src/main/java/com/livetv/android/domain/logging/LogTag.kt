package com.livetv.android.domain.logging

/**
 * 统一分模块日志 Tag 定义（纯 Kotlin，长度均控制在 Android 23 字符限制内）。
 */
enum class LogTag(val tag: String) {
    PLAYER("LTV.Player"),
    HTTP("LTV.Http"),
    MGTV("LTV.Mgtv"),
    CCTV("LTV.Cctv"),
    CCTV_WEB("LTV.CctvWeb"),
    WEB_CACHE("LTV.WebCache"),
    AD_KWS("LTV.AdKws"),
    UI_TV("LTV.UiTv"),
    UI_MOBILE("LTV.UiMobile"),
    VOD("LTV.Vod"),
}
