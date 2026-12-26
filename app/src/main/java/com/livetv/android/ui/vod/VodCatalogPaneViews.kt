package com.livetv.android.ui.vod

import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.appbar.AppBarLayout
import com.livetv.android.databinding.ViewMobileVodCatalogPaneBinding
import com.livetv.android.databinding.ViewVodCatalogPaneBinding

/**
 * 目录分页视图抽象：TV/独立页复用共享布局，手机首页使用带 AppBar 折叠的独立布局。
 * 控制器只依赖共同视图与可选手机端专属视图，避免改动 TV / Leanback 的布局与滚动结构。
 */
interface VodCatalogPaneViews {
    val root: View
    val vodPaneTopScrim: View
    val vodPaneContent: View
    val vodCategoryScroll: HorizontalScrollView
    val vodCategoryTabs: LinearLayout
    val vodCategoryPager: ViewPager2
    val vodCategoryBottomScrim: View
    val vodCategoryIndicator: View?
    val vodContinueContainer: View?
    val vodContinueRecycler: RecyclerView?
    val vodContinueAll: View?
    val appBarLayout: AppBarLayout?
    val vodStatusBarMask: View?
    val usesAppBarLayout: Boolean

    fun setCategoryBarBackgroundAlpha(alpha: Int)
}

class SharedVodCatalogPaneViews(
    private val binding: ViewVodCatalogPaneBinding,
) : VodCatalogPaneViews {
    override val root: View = binding.root
    override val vodPaneTopScrim: View = binding.vodPaneTopScrim
    override val vodPaneContent: View = binding.vodPaneContent
    override val vodCategoryScroll: HorizontalScrollView = binding.vodCategoryScroll
    override val vodCategoryTabs: LinearLayout = binding.vodCategoryTabs
    override val vodCategoryPager: ViewPager2 = binding.vodCategoryPager
    override val vodCategoryBottomScrim: View = binding.vodCategoryBottomScrim
    override val vodCategoryIndicator: View? = null
    override val vodContinueContainer: View? = null
    override val vodContinueRecycler: RecyclerView? = null
    override val vodContinueAll: View? = null
    override val appBarLayout: AppBarLayout? = null
    override val vodStatusBarMask: View? = null
    override val usesAppBarLayout: Boolean = false

    override fun setCategoryBarBackgroundAlpha(alpha: Int) {
        vodCategoryScroll.background?.alpha = alpha
    }
}

class MobileVodCatalogPaneViews(
    private val binding: ViewMobileVodCatalogPaneBinding,
) : VodCatalogPaneViews {
    override val root: View = binding.root
    override val vodPaneTopScrim: View = binding.vodPaneTopScrim
    override val vodPaneContent: View = binding.vodPaneContent
    override val vodCategoryScroll: HorizontalScrollView = binding.vodCategoryScroll
    override val vodCategoryTabs: LinearLayout = binding.vodCategoryTabs
    override val vodCategoryPager: ViewPager2 = binding.vodCategoryPager
    override val vodCategoryBottomScrim: View = binding.vodCategoryBottomScrim
    override val vodCategoryIndicator: View = binding.vodCategoryIndicator
    override val vodContinueContainer: View = binding.vodContinueContainer
    override val vodContinueRecycler: RecyclerView = binding.vodContinueRecycler
    override val vodContinueAll: View = binding.vodContinueAll
    override val appBarLayout: AppBarLayout = binding.vodAppBar
    override val vodStatusBarMask: View = binding.vodStatusBarMask
    override val usesAppBarLayout: Boolean = true

    override fun setCategoryBarBackgroundAlpha(alpha: Int) = Unit
}
