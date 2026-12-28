package com.livetv.android.ui.shared.playerloading

/**
 * 分层加载动画的手臂动作槽位。
 *
 * 各槽位使用独立透明贴图，绘制时仍以同一个肩部锚点旋转，避免单张手臂贴图为了覆盖
 * 夹饭与喂嘴两个动作而作夸张的大角度转动。
 */
enum class ArmSlot {
    REST,
    DIP,
    EAT,
}

/**
 * 单个手臂槽位的资源与 512 × 512 逻辑舞台几何。
 *
 * [pivotX]、[pivotY] 是该槽位贴图内的肩部旋转中心，[tipX]、[tipY] 是贴图内的筷尖位置；
 * 两者都在导出时与统一手臂画布对齐，绘制阶段不再叠加临时平移补偿。
 */
data class ArmSlotSpec(
    val resId: Int,
    val pivotX: Float,
    val pivotY: Float,
    val tipX: Float,
    val tipY: Float,
)
