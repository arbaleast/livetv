package com.livetv.android.ui.shared.playerloading

/**
 * 播放器加载场景的统一抽象。状态与防抖策略层为纯 Kotlin，不依赖 Android 框架。
 */
enum class PlayerLoadingState {
    IDLE,
    INITIAL_LOAD,
    CHANNEL_SWITCH,
    BUFFERING,
    RECONNECTING,
}

/** 可插拔的中央视觉样式，供后续设置页切换。 */
enum class LoadingStyle {
    WHALE_ANIMATION,
    MINIMAL_SPINNER,
}

/** 加载动图角色风格，双端共用同一偏好与资源集（默认 [MAID]）。 */
enum class LoadingCharacterStyle(val storageValue: String) {
    MAID("maid"),
    HOODIE("hoodie");

    companion object {
        fun fromStorageValue(value: String?): LoadingCharacterStyle =
            entries.firstOrNull { it.storageValue == value } ?: MAID
    }
}

/** 设备形态声明：布局显式指定或由视图按系统界面模式推导。 */
enum class LoadingVisualVariant {
    AUTO,
    PHONE,
    TV,
}

/**
 * 按容器实际尺寸推导的视觉档位，与设备形态判断解耦。
 *
 * @property whaleSizeDp 动图边长；[PIP] 档不展示动图，取 0
 * @property captionSizeSp 主文案字号
 * @property gapDp 动图与主文案的间距
 * @property cornerRadiusDp 柔和圆角裁切与播中缓冲衬底圆角
 */
enum class LoadingVisualTier(
    val whaleSizeDp: Int,
    val captionSizeSp: Float,
    val gapDp: Int,
    val cornerRadiusDp: Float,
) {
    PIP(0, 11f, 4, 0f),
    COMPACT(76, 12f, 6, 16f),
    FULL(110, 13f, 8, 20f),
    TV(144, 16f, 12, 24f),
}

/** 一次加载渲染请求：动态主文案与左下角日志插槽相互独立。 */
data class PlayerLoadingRequest(
    val scene: PlayerLoadingState = PlayerLoadingState.IDLE,
    val primaryText: String = "",
    val debugLogs: List<String> = emptyList(),
    /** 背后是否已有视频画面：起播 / 切台为 false，播中缓冲为 true。 */
    val backgroundLit: Boolean = false,
    val style: LoadingStyle = LoadingStyle.WHALE_ANIMATION,
    /** 跳过播中缓冲延迟确认，用于起播、切台等需要立即展示的场景。 */
    val immediate: Boolean = false,
)

/**
 * 按设备变体与容器实际宽高（dp）推导视觉档位：
 * - 高度小于 180 dp 视为极小窗 / PiP，仅保留极简加载文字；
 * - `tv` 变体且高度不小于 180 dp 落在 TV 大屏档；
 * - 手机全屏（高度不小于 420 dp，或高度不小于 300 dp 且宽高比不小于 1.7）落在 FULL 档；
 * - 其余手机半屏小窗落在 COMPACT 档。
 */
fun resolveLoadingVisualTier(
    heightDp: Float,
    widthDp: Float,
    variant: LoadingVisualVariant = LoadingVisualVariant.AUTO,
): LoadingVisualTier = when {
    heightDp < 180f -> LoadingVisualTier.PIP
    variant == LoadingVisualVariant.TV -> LoadingVisualTier.TV
    heightDp >= 420f || (heightDp >= 300f && widthDp / heightDp.coerceAtLeast(1f) >= 1.7f) -> LoadingVisualTier.FULL
    else -> LoadingVisualTier.COMPACT
}
