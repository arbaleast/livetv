package com.livetv.android.ui.shared.playerloading

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** 分层骨架所需的透明 WebP 位图；女仆款额外包含左右耳部件。 */
class WhaleRigBitmaps(
    val characterStyle: LoadingCharacterStyle,
    val base: Bitmap,
    val expressionHappy: Bitmap,
    val expressionEat: Bitmap,
    val expressionChew: Bitmap,
    val expressionBlink: Bitmap,
    val arm: Bitmap,
    val rice: Bitmap,
    val tail: Bitmap,
    val ahoge: Bitmap,
    val earLeft: Bitmap? = null,
    val earRight: Bitmap? = null,
) {
    /** 由主线程显式回收全部位图；重复调用安全。 */
    fun recycle() {
        recycle(base)
        recycle(expressionHappy)
        recycle(expressionEat)
        recycle(expressionChew)
        recycle(expressionBlink)
        recycle(arm)
        recycle(rice)
        recycle(tail)
        recycle(ahoge)
        earLeft?.let(::recycle)
        earRight?.let(::recycle)
    }

    private fun recycle(bitmap: Bitmap) {
        if (!bitmap.isRecycled) bitmap.recycle()
    }
}

/**
 * 分层骨架的自定义绘制视图，供卫衣款与女仆款共用。
 *
 * 在 512 × 512 逻辑舞台上按固定 Z 轴顺序绘制尾巴、（女仆款左右耳）、底图、呆毛、表情、米饭与手臂；
 * 使用单个 `ValueAnimator` 驱动对应风格的时间轴，热路径 `onDraw` 复用 Paint、Canvas 变换与姿态对象，
 * 不产生堆分配。不可见、窗口隐藏或离屏时暂停，重新满足条件后恢复。
 */
class WhaleRigView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val pose = WhaleRigPose()
    private var assets: WhaleRigBitmaps? = null
    private var animator: ValueAnimator? = null
    private var progress = 0f
    private var playRequested = false

    init {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
    }

    /** 绑定新素材；旧素材由本视图负责回收。传 `null` 时停止动画并释放旧位图。 */
    fun setAssets(newAssets: WhaleRigBitmaps?) {
        if (assets === newAssets) return
        val old = assets
        assets = newAssets
        if (newAssets == null) {
            stop()
        } else {
            pauseAnimator()
            invalidate()
            resumeIfPossible()
        }
        old?.recycle()
    }

    fun hasAssets(): Boolean = assets != null

    /** 返回当前已绑定素材的角色风格；尚未绑定或已释放时为 `null`。 */
    fun characterStyle(): LoadingCharacterStyle? = assets?.characterStyle

    /** 请求播放；仅在 attached、可见且系统允许动画时真正启动。 */
    fun play() {
        playRequested = true
        resumeIfPossible()
    }

    /** 停止播放并回到首帧开心默认态，保留已解码素材供再次播放复用。 */
    fun stop() {
        playRequested = false
        animator?.removeAllUpdateListeners()
        animator?.cancel()
        animator = null
        if (progress != 0f) {
            progress = 0f
            invalidate()
        }
    }

    /** 暂停当前播放并保留进度与素材；重新可见后由 [play] 恢复。 */
    fun pause() {
        pauseAnimator()
    }

    private fun resumeIfPossible() {
        if (!playRequested || assets == null || !isAttachedToWindow || !isShown ||
            windowVisibility != View.VISIBLE
        ) {
            return
        }
        if (!ValueAnimator.areAnimatorsEnabled()) {
            if (progress != 0f) {
                progress = 0f
                invalidate()
            }
            return
        }
        val running = animator ?: ValueAnimator.ofFloat(0f, 1f).apply {
            duration = WhaleRigPoseEvaluator.CYCLE_DURATION_MS
            interpolator = LinearInterpolator()
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            addUpdateListener { animation ->
                progress = animation.animatedValue as Float
                invalidate()
            }
        }.also { animator = it }
        if (running.isPaused) {
            running.resume()
        } else if (!running.isStarted) {
            running.start()
        }
    }

    private fun pauseAnimator() {
        val running = animator ?: return
        if (running.isStarted && !running.isPaused) running.pause()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val current = assets ?: return
        val viewWidth = width
        val viewHeight = height
        if (viewWidth <= 0 || viewHeight <= 0) return

        val isMaid = current.characterStyle == LoadingCharacterStyle.MAID
        if (isMaid) {
            WhaleMaidRigPoseEvaluator.evaluateInto(progress, pose)
        } else {
            WhaleRigPoseEvaluator.evaluateInto(progress, pose)
        }
        val scale = min(viewWidth, viewHeight) / WhaleRigSpec.STAGE_SIZE
        val left = (viewWidth - WhaleRigSpec.STAGE_SIZE * scale) * 0.5f
        val top = (viewHeight - WhaleRigSpec.STAGE_SIZE * scale) * 0.5f

        canvas.save()
        canvas.translate(left, top)
        canvas.scale(scale, scale)
        canvas.save()
        canvas.translate(WhaleRigSpec.BASE_ANCHOR_X, WhaleRigSpec.BASE_ANCHOR_Y)
        canvas.scale(1f, pose.bodyScaleY)
        canvas.translate(-WhaleRigSpec.BASE_ANCHOR_X, -WhaleRigSpec.BASE_ANCHOR_Y)

        drawPart(
            canvas,
            current.tail,
            if (isMaid) WhaleMaidRigSpec.TAIL_PIVOT_X else WhaleRigSpec.TAIL_PIVOT_X,
            if (isMaid) WhaleMaidRigSpec.TAIL_PIVOT_Y else WhaleRigSpec.TAIL_PIVOT_Y,
            if (isMaid) WhaleMaidRigSpec.TAIL_ANCHOR_X else WhaleRigSpec.TAIL_ANCHOR_X,
            if (isMaid) WhaleMaidRigSpec.TAIL_ANCHOR_Y else WhaleRigSpec.TAIL_ANCHOR_Y,
            pose.tailDeg,
        )

        if (isMaid) {
            current.earLeft?.let { ear ->
                drawPart(
                    canvas,
                    ear,
                    WhaleMaidRigSpec.EAR_LEFT_PIVOT_X,
                    WhaleMaidRigSpec.EAR_LEFT_PIVOT_Y,
                    WhaleMaidRigSpec.EAR_LEFT_ANCHOR_X,
                    WhaleMaidRigSpec.EAR_LEFT_ANCHOR_Y,
                    pose.earLeftDeg,
                )
            }
            current.earRight?.let { ear ->
                drawPart(
                    canvas,
                    ear,
                    WhaleMaidRigSpec.EAR_RIGHT_PIVOT_X,
                    WhaleMaidRigSpec.EAR_RIGHT_PIVOT_Y,
                    WhaleMaidRigSpec.EAR_RIGHT_ANCHOR_X,
                    WhaleMaidRigSpec.EAR_RIGHT_ANCHOR_Y,
                    pose.earRightDeg,
                )
            }
        }

        canvas.drawBitmap(current.base, 0f, 0f, paint)

        drawPart(
            canvas,
            current.ahoge,
            if (isMaid) WhaleMaidRigSpec.AHOGE_PIVOT_X else WhaleRigSpec.AHOGE_PIVOT_X,
            if (isMaid) WhaleMaidRigSpec.AHOGE_PIVOT_Y else WhaleRigSpec.AHOGE_PIVOT_Y,
            if (isMaid) WhaleMaidRigSpec.AHOGE_ANCHOR_X else WhaleRigSpec.AHOGE_ANCHOR_X,
            if (isMaid) WhaleMaidRigSpec.AHOGE_ANCHOR_Y else WhaleRigSpec.AHOGE_ANCHOR_Y,
            pose.ahogeDeg,
        )

        canvas.drawBitmap(
            expressionBitmap(current, pose.expression),
            if (isMaid) WhaleMaidRigSpec.EXPR_LEFT else WhaleRigSpec.EXPR_LEFT,
            if (isMaid) WhaleMaidRigSpec.EXPR_TOP else WhaleRigSpec.EXPR_TOP,
            paint,
        )

        val armAnchorX = (if (isMaid) WhaleMaidRigSpec.ARM_ANCHOR_X else WhaleRigSpec.ARM_ANCHOR_X) +
            pose.armOffsetX
        val armAnchorY = (if (isMaid) WhaleMaidRigSpec.ARM_ANCHOR_Y else WhaleRigSpec.ARM_ANCHOR_Y) +
            pose.armOffsetY
        if (pose.showRice) {
            val radians = pose.armDeg * DEG_TO_RAD
            val cosA = cos(radians)
            val sinA = sin(radians)
            val offsetX = (
                if (isMaid) {
                    WhaleMaidRigSpec.ARM_CHOPSTICK_TIP_X - WhaleMaidRigSpec.ARM_PIVOT_X
                } else {
                    WhaleRigSpec.ARM_CHOPSTICK_TIP_X - WhaleRigSpec.ARM_PIVOT_X
                }
                ) + (if (isMaid) WhaleMaidRigSpec.RICE_TIP_OFFSET_X else WhaleRigSpec.RICE_TIP_OFFSET_X)
            val offsetY = (
                if (isMaid) {
                    WhaleMaidRigSpec.ARM_CHOPSTICK_TIP_Y - WhaleMaidRigSpec.ARM_PIVOT_Y
                } else {
                    WhaleRigSpec.ARM_CHOPSTICK_TIP_Y - WhaleRigSpec.ARM_PIVOT_Y
                }
                ) + (if (isMaid) WhaleMaidRigSpec.RICE_TIP_OFFSET_Y else WhaleRigSpec.RICE_TIP_OFFSET_Y)
            val riceX = armAnchorX + offsetX * cosA - offsetY * sinA
            val riceY = armAnchorY + offsetX * sinA + offsetY * cosA
            drawPart(
                canvas,
                current.rice,
                if (isMaid) WhaleMaidRigSpec.RICE_PIVOT_X else WhaleRigSpec.RICE_PIVOT_X,
                if (isMaid) WhaleMaidRigSpec.RICE_PIVOT_Y else WhaleRigSpec.RICE_PIVOT_Y,
                riceX,
                riceY,
                pose.armDeg * if (isMaid) {
                    WhaleMaidRigSpec.RICE_ROTATION_RATIO
                } else {
                    WhaleRigSpec.RICE_ROTATION_RATIO
                },
            )
        }

        drawPart(
            canvas,
            current.arm,
            if (isMaid) WhaleMaidRigSpec.ARM_PIVOT_X else WhaleRigSpec.ARM_PIVOT_X,
            if (isMaid) WhaleMaidRigSpec.ARM_PIVOT_Y else WhaleRigSpec.ARM_PIVOT_Y,
            armAnchorX,
            armAnchorY,
            pose.armDeg,
        )
        canvas.restore()
        canvas.restore()
    }

    private fun drawPart(
        canvas: Canvas,
        bitmap: Bitmap,
        pivotX: Float,
        pivotY: Float,
        anchorX: Float,
        anchorY: Float,
        degrees: Float,
    ) {
        canvas.save()
        canvas.translate(anchorX, anchorY)
        canvas.rotate(degrees)
        canvas.translate(-pivotX, -pivotY)
        canvas.drawBitmap(bitmap, 0f, 0f, paint)
        canvas.restore()
    }

    private fun expressionBitmap(current: WhaleRigBitmaps, expression: WhaleRigExpression): Bitmap =
        when (expression) {
            WhaleRigExpression.HAPPY -> current.expressionHappy
            WhaleRigExpression.EAT -> current.expressionEat
            WhaleRigExpression.CHEW -> current.expressionChew
            WhaleRigExpression.BLINK -> current.expressionBlink
        }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        resumeIfPossible()
    }

    override fun onDetachedFromWindow() {
        pauseAnimator()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == View.VISIBLE) resumeIfPossible() else pauseAnimator()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == View.VISIBLE) resumeIfPossible() else pauseAnimator()
    }

    private companion object {
        const val DEG_TO_RAD = (Math.PI / 180.0).toFloat()
    }
}
