package com.livetv.android.ui.mobile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 首页顶栏图标按钮焦点守卫：
 * `focusableInTouchMode=true` 会让首次触摸只执行 requestFocus 而不回调 click，
 * 必须保持 clickable/focusable，但移除 focusableInTouchMode。
 */
class MobileHomeHeaderFocusTest {

    private fun layout(path: String): String =
        File("src/main/res/$path").also { assertTrue("缺少 $path", it.isFile) }.readText(Charsets.UTF_8)

    @Test
    fun `header search and refresh keep clickable focusable but not focusableInTouchMode`() {
        listOf(
            "layout/activity_mobile_main.xml",
            "layout-w600dp/activity_mobile_main.xml",
        ).forEach { path ->
            val xml = layout(path)
            listOf("mobile_search", "mobile_refresh").forEach { id ->
                val element = Regex("""<ImageView[^>]*@\+id/$id[^>]*/>""")
                    .find(xml)?.value
                assertTrue("$path 缺少 ImageView $id", element != null)
                assertTrue(
                    "$path 的 $id 必须保持可点击可聚焦",
                    element!!.contains("android:clickable=\"true\"") &&
                        element.contains("android:focusable=\"true\""),
                )
                assertFalse(
                    "$path 的 $id 不得带 focusableInTouchMode，否则首击只拿焦点不触发 click",
                    element.contains("focusableInTouchMode"),
                )
            }
            assertFalse(
                "$path 顶栏不应再出现 focusableInTouchMode=\"true\"",
                xml.contains("focusableInTouchMode=\"true\""),
            )
        }
    }

    @Test
    fun `portrait dock action buttons keep clickable focusable but not focusableInTouchMode`() {
        val xml = layout("layout/activity_mobile_main.xml")
        listOf("mobile_dock_search", "mobile_dock_settings").forEach { id ->
            val element = Regex("""<ImageView[^>]*@\+id/$id[^>]*/>""")
                .find(xml)?.value
            assertTrue("竖屏 Dock 缺少 ImageView $id", element != null)
            assertTrue(
                "竖屏 Dock 的 $id 必须保持可点击可聚焦",
                element!!.contains("android:clickable=\"true\"") &&
                    element.contains("android:focusable=\"true\""),
            )
            assertFalse(
                "竖屏 Dock 的 $id 不得带 focusableInTouchMode",
                element.contains("focusableInTouchMode"),
            )
        }
    }
}
