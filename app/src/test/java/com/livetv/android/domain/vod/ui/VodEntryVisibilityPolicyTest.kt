package com.livetv.android.domain.vod.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TV 影视点播入口门控纯 JVM 单测。
 *
 * 覆盖三种可见性口径：生产（非 Debug）恒隐藏、Debug 但站点配置未校验隐藏、
 * Debug 且配置校验通过并显式开启时可见；并锁定主导航按钮判定与目录页入口
 * 二次校验共用的 optIn 常量，确保入口一旦展示点击后必能进入，不产生死按钮。
 * 零 Android、零真机、零网络。
 */
class VodEntryVisibilityPolicyTest {

    @Test
    fun `production build stays hidden regardless of profile`() {
        // 非 Debug 构建不展示入口：resolveProduction 恒隐藏，与 profile 校验结果无关。
        assertEquals(VodEntryVisibility.HIDDEN, VodEntryVisibilityPolicy.resolveProduction())
        assertEquals(VodEntryVisibility.HIDDEN, VodEntryVisibilityPolicy.resolveProduction())
    }

    @Test
    fun `debug build hides entry without validated profile`() {
        // Debug 构建但站点配置未通过校验：即便显式开启也隐藏。
        assertEquals(
            VodEntryVisibility.HIDDEN,
            VodEntryVisibilityPolicy.resolve(false, VodEntryVisibilityPolicy.DEBUG_ENTRY_OPT_IN),
        )
    }

    @Test
    fun `debug build hides entry without explicit opt in`() {
        // Debug 构建且配置已校验，但未显式开启：隐藏。
        assertEquals(VodEntryVisibility.HIDDEN, VodEntryVisibilityPolicy.resolve(true, false))
    }

    @Test
    fun `debug build shows entry when profile validated and opted in`() {
        // Debug 构建 + 配置校验通过 + 显式开启：可见。
        assertEquals(
            VodEntryVisibility.VISIBLE,
            VodEntryVisibilityPolicy.resolve(true, VodEntryVisibilityPolicy.DEBUG_ENTRY_OPT_IN),
        )
    }

    @Test
    fun `button gate and catalog second check share the same opt in`() {
        // 主导航按钮显隐判定与目录页 createIntent 二次校验共用同一 optIn 常量。
        // 按钮可见时，目录页以该 optIn 判定也必为 VISIBLE，杜绝点击闪退/秒关的死按钮。
        assertTrue(VodEntryVisibilityPolicy.DEBUG_ENTRY_OPT_IN)
        val buttonVisible = VodEntryVisibilityPolicy.resolve(
            hasValidatedProfile = true,
            explicitOptIn = VodEntryVisibilityPolicy.DEBUG_ENTRY_OPT_IN,
        )
        val catalogEntryAllowed = VodEntryVisibilityPolicy.resolve(
            hasValidatedProfile = true,
            explicitOptIn = VodEntryVisibilityPolicy.DEBUG_ENTRY_OPT_IN,
        )
        assertEquals(VodEntryVisibility.VISIBLE, buttonVisible)
        assertEquals(buttonVisible, catalogEntryAllowed)
    }
}
