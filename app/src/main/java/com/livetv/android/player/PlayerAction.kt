package com.livetv.android.player

import com.livetv.android.domain.model.Channel
import com.livetv.android.util.VideoEnhanceMode

/**
 * 播放控制**意图**（纯 Kotlin，零 Android / Media3 依赖）。
 *
 * 这是 UI（遥控器按键、触控浮层、手势、共享外框）与播放器桥接层之间**唯一**的控制词汇表：
 * - 意图只描述"用户想干什么"，不携带 `ExoPlayer` / `View` / `Context` 等框架类型；
 * - 同一个意图在 TV 与手机端走同一条路径，设备形态差异留在宿主里。
 *
 * 分流约定（见 [PlayerActionRouter]）：
 * - **桥接层可执行**：[PlayPause] / [SelectChannel] / [Reload] / [SetVideoEnhance] /
 *   [SetAdAutoMute] / [NotifyUserVolumeOverride] → 交给 `PlayerManager.dispatch()`；
 * - **宿主执行**：[SwitchChannel]（要查 `ChannelNavigator` 与路由策略）与
 *   [ToggleFavorite]（要读写收藏偏好）由 UI 层先消费，不下发到 `PlayerManager`。
 */
sealed interface PlayerAction {

    /** 播放 / 暂停切换。 */
    data object PlayPause : PlayerAction

    /** 按方向切台：`direction > 0` 下一台，否则上一台。 */
    data class SwitchChannel(val direction: Int) : PlayerAction

    /** 直接切到指定频道。 */
    data class SelectChannel(val channel: Channel) : PlayerAction

    /** 收藏 / 取消收藏当前频道（偏好存储，由 UI 层执行）。 */
    data object ToggleFavorite : PlayerAction

    /** 手动重试 / 重新加载当前源（回到主源、计数归零）。 */
    data object Reload : PlayerAction

    /** 设置超分档位。 */
    data class SetVideoEnhance(val mode: VideoEnhanceMode) : PlayerAction

    /** 开关广告语音自动静音。 */
    data class SetAdAutoMute(val enabled: Boolean) : PlayerAction

    /** 用户手动接管音量（取消广告静音并进入冷却期）。 */
    data object NotifyUserVolumeOverride : PlayerAction
}

/**
 * [PlayerAction] → `PlayerManager` 既有能力的**纯转发器**。
 *
 * 只做 `when` 分派，不含任何业务判断（重试阈值、切源顺序、错误映射仍留在
 * `RetryPolicy` / `PlayerManager` 原处）。抽成纯 Kotlin 类是为了让
 * `PlayerActionDispatchTest` 能用记录型 [Controls] 在纯 JVM 上验证"action → 方法调用"，
 * 无需 Robolectric 或真机。
 */
class PlayerActionRouter(private val controls: Controls) {

    /** 桥接层实际能力集（由 `PlayerManager` 实现，测试里替换为记录桩）。 */
    interface Controls {
        fun togglePlayPause()
        fun selectChannel(channel: Channel)
        fun reload()
        fun setVideoEnhanceMode(mode: VideoEnhanceMode)
        fun setAdAutoMuteEnabled(enabled: Boolean)
        fun notifyUserVolumeOverride()
    }

    fun dispatch(action: PlayerAction) {
        when (action) {
            PlayerAction.PlayPause -> controls.togglePlayPause()
            is PlayerAction.SelectChannel -> controls.selectChannel(action.channel)
            PlayerAction.Reload -> controls.reload()
            is PlayerAction.SetVideoEnhance -> controls.setVideoEnhanceMode(action.mode)
            is PlayerAction.SetAdAutoMute -> controls.setAdAutoMuteEnabled(action.enabled)
            PlayerAction.NotifyUserVolumeOverride -> controls.notifyUserVolumeOverride()
            // 宿主层意图：切台要过 ChannelNavigator、收藏要写偏好，桥接层不做任何事。
            is PlayerAction.SwitchChannel, PlayerAction.ToggleFavorite -> Unit
        }
    }
}
