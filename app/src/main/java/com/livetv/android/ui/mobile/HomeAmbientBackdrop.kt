package com.livetv.android.ui.mobile

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.TransitionDrawable
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ImageView
import androidx.core.view.doOnLayout
import com.livetv.android.util.HeroFrameVisualPolicy

/**
 * 手机首页「根层氛围光晕」的可复用视图绑定骨架。
 *
 * 本类只接收原生 View 引用（不接收任何 ViewBinding 生成的类型），由调用方
 * （Activity / Adapter）自行把布局里的根容器、实景帧、底部融黑层与渐变底色层
 * 传进来。这样底层裁剪 / 交叉淡入 / 矩阵裁切逻辑可以脱离 Activity 生命周期与
 * RecyclerView ViewHolder 复用池单独复用与测试。
 *
 * 行为对齐 [MobileChannelAdapter.HomeHeroViewHolder] 中已有的 Hero 实景帧链路：
 * - [applyBoundsClip] 用 [ViewOutlineProvider.BOUNDS] 对 RenderNode 做硬裁剪；
 * - [setFrameBitmap] 用 [TransitionDrawable] 做 280ms 交叉淡入；
 * - [applyFrameCrop] 复用 [HeroFrameVisualPolicy.centerCropTransform]（宽屏偏上、
 *   竖屏居中）计算 ImageView.MATRIX。
 *
 * 接入方负责在合适时机（如 onResume / insets 变化 / ViewHolder bind）调用对应方法，
 * 本骨架本身不持有协程、不加载位图、不读偏好设置。
 */
class HomeAmbientBackdrop(
    private val root: ViewGroup,
    private val frame: ImageView,
    private val fade: View,
    private val gradient: View? = null,
) {

    /**
     * 对根层、实景帧、融黑层与（可选的）渐变层统一启用 BOUNDS 轮廓硬裁剪，
     * 并对根容器额外关闭子 View 溢出，防止 centerCrop 位图漫延到状态栏 / 卡片背后。
     */
    fun applyBoundsClip() {
        listOfNotNull<View>(root, frame, fade, gradient).forEach { view ->
            view.outlineProvider = ViewOutlineProvider.BOUNDS
            view.clipToOutline = true
        }
        root.clipChildren = true
        root.clipToPadding = true
    }

    /** 把顶栏收起位移与透明度施加到根层背景容器。 */
    fun applyTransform(translationY: Int, alpha: Float) {
        root.translationY = translationY.toFloat()
        root.alpha = alpha
    }

    /** 设置（或清除）渐变底色层的背景；无渐变层时为空操作。 */
    fun setGradientBackground(drawable: Drawable?) {
        gradient?.background = drawable
    }

    /**
     * 更新实景帧：拿到下一帧位图后，用当前 drawable 作为出帧构造
     * [TransitionDrawable] 做 [durationMs] 交叉淡入；当前没有可用 drawable 时
     * 直接 setImageBitmap（等价于 HomeHeroViewHolder 的首次载入分支）。
     *
     * 位图为空视为清空帧。淡入完成后会同步应用 [applyFrameCrop]。
     */
    fun setFrameBitmap(bitmap: Bitmap?, durationMs: Long = 280L) {
        if (bitmap == null) {
            clearFrame()
            return
        }
        val incoming = BitmapDrawable(frame.resources, bitmap)
        val outgoing = frame.drawable
        if (outgoing != null && outgoing !is ColorDrawable) {
            val crossfade = TransitionDrawable(arrayOf(outgoing, incoming))
            frame.setImageDrawable(crossfade)
            crossfade.startTransition(durationMs.toInt())
        } else {
            frame.setImageBitmap(bitmap)
        }
        frame.alpha = 1f
        frame.visibility = View.VISIBLE
        applyFrameCrop(bitmap)
    }

    /** 清空实景帧并取消进行中的动画，回到只有渐变底的初始态。 */
    fun clearFrame() {
        frame.animate().cancel()
        frame.setImageDrawable(null)
        frame.scaleType = ImageView.ScaleType.CENTER_CROP
        frame.alpha = 0f
        frame.visibility = View.GONE
    }

    /**
     * 复用 [HeroFrameVisualPolicy.centerCropTransform] 计算矩阵：
     * 视图比图片更宽（宽屏扁 Hero）时按偏上锚点裁切，视图更高（竖屏高 Hero）时
     * 水平居中。策略函数本身处理两种分支，这里只负责把结果写进 ImageView.MATRIX。
     * 布局完成前用 doOnLayout 延迟执行，避免拿到 0 尺寸。
     */
    fun applyFrameCrop(bitmap: Bitmap) {
        frame.scaleType = ImageView.ScaleType.MATRIX
        frame.doOnLayout {
            val transform = HeroFrameVisualPolicy.centerCropTransform(
                viewWidth = frame.width,
                viewHeight = frame.height,
                imageWidth = bitmap.width,
                imageHeight = bitmap.height,
            ) ?: return@doOnLayout
            frame.imageMatrix = Matrix().apply {
                setScale(transform.scale, transform.scale)
                postTranslate(transform.dx, transform.dy)
            }
        }
    }
}
