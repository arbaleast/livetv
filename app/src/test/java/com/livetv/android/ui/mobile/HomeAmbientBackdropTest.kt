package com.livetv.android.ui.mobile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * [HomeAmbientBackdrop] 的纯静态契约守卫。
 *
 * 该类直接依赖 Android View / ImageView，本地 JVM 单测不含 android.jar 运行时与
 * Robolectric，因此这里沿用仓库已有的「源码扫描」守卫风格（参考
 * MobileHomeLayoutGuardTest / PlayerLayerPurityTest）：只读源文件文本，断言骨架
 * 暴露的构造签名与关键行为片段存在，不实例化任何 Android 类型、不调用 Android API。
 */
class HomeAmbientBackdropTest {

    private fun source(): String {
        val file = File("src/main/java/com/livetv/android/ui/mobile/HomeAmbientBackdrop.kt")
        assertTrue("缺少 HomeAmbientBackdrop.kt", file.isFile)
        return file.readText(Charsets.UTF_8)
    }

    @Test
    fun `backdrop exposes the agreed constructor and method signatures`() {
        val src = source()
        assertTrue("缺少 HomeAmbientBackdrop 类", src.contains("class HomeAmbientBackdrop("))
        assertTrue(src.contains("root: ViewGroup"))
        assertTrue(src.contains("frame: ImageView"))
        assertTrue(src.contains("fade: View"))
        assertTrue("gradient 必须可选且默认 null", src.contains("gradient: View? = null"))

        listOf(
            "fun applyBoundsClip()",
            "fun applyTransform(translationY: Int, alpha: Float)",
            "fun setGradientBackground(drawable: Drawable?)",
            "fun setFrameBitmap(bitmap: Bitmap?, durationMs: Long = 280L)",
            "fun clearFrame()",
            "fun applyFrameCrop(bitmap: Bitmap)",
        ).forEach { signature ->
            assertTrue("缺少方法签名: $signature", src.contains(signature))
        }
    }

    @Test
    fun `backdrop uses bounds outline and hard clipping`() {
        val src = source()
        assertTrue("必须使用 BOUNDS 轮廓", src.contains("ViewOutlineProvider.BOUNDS"))
        assertTrue("必须 clipToOutline", src.contains("clipToOutline = true"))
        assertTrue("根层必须 clipChildren", src.contains("root.clipChildren = true"))
        assertTrue("根层必须 clipToPadding", src.contains("root.clipToPadding = true"))
        assertTrue("根层变换须设置 translationY", src.contains("root.translationY = translationY.toFloat()"))
        assertTrue("根层变换须设置 alpha", src.contains("root.alpha = alpha"))
        assertTrue("渐变层背景须可空设置", src.contains("gradient?.background = drawable"))
    }

    @Test
    fun `backdrop crossfades frames with TransitionDrawable`() {
        val src = source()
        assertTrue("必须使用 TransitionDrawable", src.contains("TransitionDrawable"))
        assertTrue("必须 BitmapDrawable 承接位图", src.contains("BitmapDrawable(frame.resources, bitmap)"))
        assertTrue("必须复用当前 drawable 作为出帧", src.contains("val outgoing = frame.drawable"))
        assertTrue("必须启动交叉淡入", src.contains("crossfade.startTransition(durationMs.toInt())"))
        assertTrue("空 drawable 分支须直接 setImageBitmap", src.contains("frame.setImageBitmap(bitmap)"))
        assertTrue("必须过滤 ColorDrawable 起始帧", src.contains("outgoing !is ColorDrawable"))
    }

    @Test
    fun `backdrop crop delegates to HeroFrameVisualPolicy matrix`() {
        val src = source()
        assertTrue(
            "裁切须复用 HeroFrameVisualPolicy",
            src.contains("HeroFrameVisualPolicy.centerCropTransform"),
        )
        assertTrue("视图尺寸须来自 frame", src.contains("viewWidth = frame.width") && src.contains("viewHeight = frame.height"))
        assertTrue("位图尺寸须来自 bitmap", src.contains("imageWidth = bitmap.width") && src.contains("imageHeight = bitmap.height"))
        assertTrue("矩阵模式须为 MATRIX", src.contains("ImageView.ScaleType.MATRIX"))
        assertTrue("清空帧须回到 CENTER_CROP", src.contains("ImageView.ScaleType.CENTER_CROP"))
        assertTrue("布局后再量尺寸", src.contains("frame.doOnLayout"))
        assertTrue("须写入 imageMatrix", src.contains("frame.imageMatrix = Matrix()"))
        assertTrue("须按策略缩放", src.contains("setScale(transform.scale, transform.scale)"))
        assertTrue("须按策略平移", src.contains("postTranslate(transform.dx, transform.dy)"))
    }

    @Test
    fun `backdrop clears frame animation and stays view binding free`() {
        val src = source()
        assertTrue("清空帧须取消动画", src.contains("frame.animate().cancel()"))
        assertTrue("清空帧须置空 drawable", src.contains("frame.setImageDrawable(null)"))
        assertTrue("清空帧须隐藏", src.contains("frame.visibility = View.GONE"))
        assertFalse("不得依赖 ViewBinding", src.contains("databinding"))
        assertFalse("不得依赖 Robolectric", src.contains("Robolectric"))
    }
}
