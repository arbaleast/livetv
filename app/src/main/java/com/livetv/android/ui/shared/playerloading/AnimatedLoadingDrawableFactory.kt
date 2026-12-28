package com.livetv.android.ui.shared.playerloading

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import com.livetv.android.R

/**
 * 在后台线程解码加载动画素材，不可用时返回 null 由视图降级为原生转圈。
 *
 * 解码线程为全应用共享的单例守护线程，避免反复创建线程与主线程大图解码卡顿。
 * 女仆款读取十三张透明 WebP 分层（三张手臂槽位与左右耳），卫衣款读取十一张透明 WebP 分层，
 * 供 Canvas 骨架绘制。
 * 两类素材都不经过 GIF 调色板解码，因此不存在黑底噪点或帧缓冲残留。
 */
object AnimatedLoadingDrawableFactory {

    val HOODIE_RIG_DRAWABLE_RES_IDS: IntArray = intArrayOf(
        R.drawable.whale_rig_base,
        R.drawable.whale_rig_expr_happy,
        R.drawable.whale_rig_expr_eat,
        R.drawable.whale_rig_expr_chew,
        R.drawable.whale_rig_expr_blink,
        WhaleRigSpec.armSpec(ArmSlot.REST).resId,
        R.drawable.whale_rig_rice,
        R.drawable.whale_rig_tail,
        R.drawable.whale_rig_ahoge,
        WhaleRigSpec.armSpec(ArmSlot.DIP).resId,
        WhaleRigSpec.armSpec(ArmSlot.EAT).resId,
    )

    val MAID_RIG_DRAWABLE_RES_IDS: IntArray = intArrayOf(
        R.drawable.whale_maid_base,
        R.drawable.whale_maid_expr_happy,
        R.drawable.whale_maid_expr_eat,
        R.drawable.whale_maid_expr_chew,
        R.drawable.whale_maid_expr_blink,
        WhaleMaidRigSpec.armSpec(ArmSlot.REST).resId,
        R.drawable.whale_maid_rice,
        R.drawable.whale_maid_tail,
        R.drawable.whale_maid_ahoge,
        R.drawable.whale_maid_ear_left,
        R.drawable.whale_maid_ear_right,
        WhaleMaidRigSpec.armSpec(ArmSlot.DIP).resId,
        WhaleMaidRigSpec.armSpec(ArmSlot.EAT).resId,
    )

    fun rigResIdsFor(characterStyle: LoadingCharacterStyle): IntArray = when (characterStyle) {
        LoadingCharacterStyle.MAID -> MAID_RIG_DRAWABLE_RES_IDS
        LoadingCharacterStyle.HOODIE -> HOODIE_RIG_DRAWABLE_RES_IDS
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val decodeThread by lazy {
        HandlerThread("whale-loading-decode", Process.THREAD_PRIORITY_BACKGROUND).apply {
            isDaemon = true
            start()
        }
    }
    private val decodeHandler by lazy { Handler(decodeThread.looper) }

    fun isLowRamDevice(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE)
        (manager as? ActivityManager)?.isLowRamDevice == true
    }.getOrDefault(false)

    fun decodeRigAsync(
        context: Context,
        characterStyle: LoadingCharacterStyle,
        onDecoded: (WhaleRigBitmaps?) -> Unit,
    ) {
        if (isLowRamDevice(context)) {
            mainHandler.post { onDecoded(null) }
            return
        }
        val appContext = context.applicationContext
        decodeHandler.post {
            val bitmaps = decodeRig(appContext, characterStyle)
            mainHandler.post { onDecoded(bitmaps) }
        }
    }

    private fun decodeRig(context: Context, characterStyle: LoadingCharacterStyle): WhaleRigBitmaps? {
        val options = BitmapFactory.Options().apply {
            inScaled = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val resIds = rigResIdsFor(characterStyle)
        val decoded = ArrayList<Bitmap>(resIds.size)
        val result = try {
            for (resId in resIds) {
                val bitmap = BitmapFactory.decodeResource(context.resources, resId, options)
                    ?: error("decodeResource returned null for $resId")
                decoded += bitmap
            }
            if (decoded.size != resIds.size) {
                error("Expected ${resIds.size} rig bitmaps for $characterStyle, got ${decoded.size}")
            }
            val isMaid = characterStyle == LoadingCharacterStyle.MAID
            WhaleRigBitmaps(
                characterStyle = characterStyle,
                base = decoded[0],
                expressionHappy = decoded[1],
                expressionEat = decoded[2],
                expressionChew = decoded[3],
                expressionBlink = decoded[4],
                armRest = decoded[5],
                rice = decoded[6],
                tail = decoded[7],
                ahoge = decoded[8],
                earLeft = if (isMaid) decoded[9] else null,
                earRight = if (isMaid) decoded[10] else null,
                armDip = if (isMaid) decoded[11] else decoded[9],
                armEat = if (isMaid) decoded[12] else decoded[10],
            )
        } catch (_: Throwable) {
            null
        }
        if (result == null) {
            for (bitmap in decoded) {
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }
        return result
    }
}
