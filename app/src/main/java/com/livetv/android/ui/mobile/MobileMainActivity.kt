package com.livetv.android.ui.mobile

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.graphics.drawable.GradientDrawable
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.transition.ChangeBounds
import android.transition.Fade
import android.transition.TransitionManager
import android.transition.TransitionSet
import android.view.MotionEvent
import android.view.RoundedCorner
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.lifecycle.lifecycleScope
import com.livetv.android.ui.shared.SpringMotionHelper
import com.livetv.android.ui.shared.TopRoundedCornerGeometry
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import androidx.annotation.RequiresApi
import com.livetv.android.BuildConfig
import com.livetv.android.LiveTvApplication
import com.livetv.android.R
import com.livetv.android.data.update.AppUpdateManifest
import com.livetv.android.databinding.ActivityMobileMainBinding
import com.livetv.android.databinding.ItemVodChipBinding
import com.livetv.android.databinding.ViewMobileVodCatalogPaneBinding
import com.livetv.android.domain.model.Channel
import com.livetv.android.domain.vod.VodCategory
import com.livetv.android.domain.vod.ui.VodPortraitDockExpandState
import com.livetv.android.domain.vod.ui.VodPortraitDockPolicy
import com.livetv.android.domain.epg.CctvEpgResolution
import com.livetv.android.data.cctv.CctvEpgRepository
import com.livetv.android.domain.model.ChannelCategory
import com.livetv.android.domain.stream.RoutingStreamResolver
import com.livetv.android.domain.perf.PerfFaultPlan
import com.livetv.android.data.vod.VodDiscoveryEntryState
import com.livetv.android.ui.vod.VodCatalogPaneController
import com.livetv.android.ui.vod.MobileVodCatalogPaneViews
import com.livetv.android.ui.vod.VodHostWiring
import com.livetv.android.ui.vod.VodSearchActivity
import com.livetv.android.ui.player.NativePlayerHostActivity
import com.livetv.android.ui.shared.ChannelCategoryPolicy
import com.livetv.android.ui.shared.DefaultHomePage
import com.livetv.android.ui.shared.HomeModeSwitchAction
import com.livetv.android.ui.shared.HomeModeSwitchPolicy
import com.livetv.android.ui.shared.HomeModeSwitchState
import com.livetv.android.ui.shared.PlayerTransitionAndPipPolicy
import com.livetv.android.ui.shared.PlayerTransitionHelper
import com.livetv.android.ui.shared.PlayerUiPreferences
import com.livetv.android.ui.shared.update.AppUpdateFlowController
import com.livetv.android.ui.shared.update.AppUpdateInstallGateway
import com.livetv.android.ui.shared.update.AppUpdateInstallResult
import com.livetv.android.ui.shared.update.AppUpdateToast
import com.livetv.android.ui.shared.update.AppUpdateUiPolicy
import com.livetv.android.util.ApkInstaller
import com.livetv.android.webplayer.CctvWebChannel
import com.livetv.android.webplayer.CctvWebPlayerActivity
import com.livetv.android.webplayer.CctvWebWarmup
import com.livetv.android.util.HeaderAutoHidePolicy
import com.livetv.android.util.HomeAmbientScrollPolicy
import com.livetv.android.util.HomeHeaderScrollPolicy
import com.livetv.android.util.paletteFor

/**
 * 手机 / 平板端的主界面：响应式分类导航 + 实时搜索 + 本地收藏 + 自适应触控网格。
 *
 * - **所有宽度**：顶部横向分类胶囊条 + 全幅 Hero + 自适应频道砖网格（不按横竖屏切换导航）；
 * - **紧凑屏（`< 600dp`）**：Hero 约 42% 屏高、2 列频道砖；**`w600dp` 宽屏**：克制横幅、3 列频道砖；
 * - 数据统一来自应用级 [com.livetv.android.domain.repository.ChannelCatalogStore]（订阅/缓存 + MGTV 目录）；
 * - 上次播放频道与收藏列表通过 [PlayerUiPreferences] 与 `MobileNativePlayerActivity` 双向同步。
 */
class MobileMainActivity : AppCompatActivity() {
    private val heroFrameCache: HeroFrameCache by lazy { HeroFrameCache(applicationContext) }
    private lateinit var ambientBackdrop: HomeAmbientBackdrop
    private var ambientFrameJob: Job? = null

    companion object {
        private const val STATE_SELECTED_CATEGORY_ID = "selected_category_id"
        private const val STATE_LAST_PLAYED_ID = "last_played_channel_id"

        /** 列表首个可见位置与偏移：旋转 / 分屏重建后恢复滚动位置（重整布局管理器会清空滚动状态）。 */
        private const val STATE_SCROLL_POSITION = "scroll_position"
        private const val STATE_SCROLL_OFFSET = "scroll_offset"
        private const val KEY_PENDING_INSTALL_APK_PATH = "pending_install_apk_path"
        private const val KEY_PENDING_EXPORT_APK_PATH = "pending_export_apk_path"

        /** 滚动多少像素后才收起顶栏（防抖）。 */
        private const val HEADER_HIDE_THRESHOLD_PX = 24

        /** 顶栏收起/展开动画时长。 */

        /** 首页滚动流内 Hero 与分类胶囊固定占据前两行。 */
        private const val HERO_POSITION = 0
        private const val CATEGORY_RAIL_POSITION = 1

        /** 单宿主水平分页索引与恢复状态键。 */
        private const val PAGE_LIVE = 0
        private const val PAGE_VOD = 1
        private const val STATE_ACTIVE_PAGE = "home_active_page"
        private const val STATE_VOD_CATEGORY_ID = "vod_selected_category_id"

        /** 显式指定首页落点的 Intent Extra（live / vod）。 */
        const val EXTRA_START_HOME_PAGE = "home_start_page"
    }

    private lateinit var binding: ActivityMobileMainBinding
    private lateinit var channelAdapter: MobileChannelAdapter

    /** 物理窗口安全区；只施加到顶栏与列表内容层，Hero 背景仍铺满物理窗口。 */
    private var safeLeftPx = 0
    private var safeTopPx = 0
    private var safeRightPx = 0
    private var safeBottomPx = 0

    private var navigationMode = MobileChannelList.NavigationMode.TOP_BAR
    private var categories: List<ChannelCategory> = emptyList()
    private var displayCategories: List<ChannelCategory> = emptyList()
    private var currentRows: List<MobileRow> = emptyList()
    private var currentSpanCount = 2
    private var selectedCategoryId: String? = null
    private var catalogLoading = false

    /** 上次播放的频道 id（用于卡片高亮与蓝点标识）；与播放页双向同步。 */
    private var lastPlayedChannelId: String? = null

    /** 本地收藏频道 id 集合；与播放页双向同步。 */
    private var favoriteIds: Set<String> = emptySet()

    private var updateDialog: MobileUpdateDialog? = null
    private var pendingExportApk: File? = null

    private val installPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        updateFlow.onHostResumed()
    }

    private val exportApkLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument(ApkInstaller.APK_MIME_TYPE),
    ) { uri ->
        val apk = pendingExportApk
        pendingExportApk = null
        if (uri != null && apk != null) {
            exportUpdateApkToUri(apk, uri)
        }
    }

    private val updateFlow: AppUpdateFlowController by lazy {
        AppUpdateFlowController(
            coordinator = app.appUpdateCoordinator,
            currentVersionName = BuildConfig.VERSION_NAME,
            installGateway = object : AppUpdateInstallGateway {
                override fun resolvePendingApk(path: String?): File? =
                    ApkInstaller.resolvePendingApkInUpdatesDir(this@MobileMainActivity, path)

                override fun canRequestPackageInstalls(): Boolean =
                    ApkInstaller.canRequestPackageInstalls(this@MobileMainActivity)

                override fun installApk(apkFile: File): Boolean =
                    ApkInstaller.installApk(this@MobileMainActivity, apkFile)

                override fun installOrRequestPermission(apkFile: File): AppUpdateInstallResult =
                    when (ApkInstaller.installOrRequestPermission(
                        context = this@MobileMainActivity,
                        apkFile = apkFile,
                        launchPermissionSettings = { intent -> installPermissionLauncher.launch(intent) },
                    )) {
                        ApkInstaller.InstallActionResult.LAUNCHED_INSTALLER ->
                            AppUpdateInstallResult.LAUNCHED_INSTALLER
                        ApkInstaller.InstallActionResult.REQUESTED_PERMISSION ->
                            AppUpdateInstallResult.REQUESTED_PERMISSION
                        ApkInstaller.InstallActionResult.SIGNATURE_MISMATCH ->
                            AppUpdateInstallResult.SIGNATURE_MISMATCH
                        ApkInstaller.InstallActionResult.FAILED ->
                            AppUpdateInstallResult.FAILED
                    }
            },
            showDialog = { manifest, onInstallReady, _ ->
                showMobileUpdateDialog(manifest, onInstallReady)
            },
            dismissDialog = {
                updateDialog?.dismiss()
                updateDialog = null
            },
            showToast = { event -> showUpdateToast(event) },
            isHostAlive = { !isFinishing && !isDestroyed },
            renderDialogState = { state -> updateDialog?.renderState(state) },
            showSignatureMismatch = { apk -> updateDialog?.renderSignatureMismatch(apk) },
        )
    }

    private val settingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == RESULT_OK &&
            result.data?.getBooleanExtra(MobileSettingsActivity.EXTRA_TMDB_CONFIG_CHANGED, false) == true
        ) {
            refreshVodEntryState()
        }
    }

    /** 内联实时搜索状态。 */
    private var isSearchMode = false
    private var searchQuery = ""

    /** 待恢复的列表滚动锚点（重建/改变列数时使用）；`NO_POSITION` 表示不需要恢复。 */
    private var pendingScrollPosition = RecyclerView.NO_POSITION
    private var pendingScrollOffset = 0

    /** 顶栏组合容器总高度（像素，用于滚动收起动画）。 */
    private var headerHeightPx = 0

    /** 顶部挖孔水平占用范围，用于影视页分类栏提升到屏幕顶端后的横向避让。 */
    private var topCutoutSpans: List<VodCatalogPaneController.TopCutoutSpan> = emptyList()

    /** 顶栏是否处于收起态。 */
    private var headerHidden = false

    private var accumulatedDy = 0
    private var ambientScrollY = 0
    private var lastOpenChannelElapsedMs = 0L

    /** 单宿主水平分页状态：门控关闭时恒锁定 PAGE_LIVE 且零实例化 VOD。 */
    private var vodEnabled = false
    private var currentHomePage = PAGE_LIVE
    private var initialHomePage = DefaultHomePage.LIVE
    private var currentPagerProgress = 0f
    private var pendingModePillAnimation = false
    private var headerSpring: SpringAnimation? = null
    private var modePillIconSpring: SpringAnimation? = null
    private var modePillScaleSprings: List<SpringAnimation> = emptyList()
    private var portraitDockExpandAnimator: ValueAnimator? = null
    private var portraitDockSearchAnimator: ValueAnimator? = null
    private val portraitDockExpandState = VodPortraitDockExpandState()
    private var portraitDockSearchProgress = 0f
    private var lastHeaderScrollTimeMs = 0L
    private var headerScrollVelocityPxPerSec = 0f
    private var homePagerCallback: ViewPager2.OnPageChangeCallback? = null
    private var savedVodCategoryId: String? = null
    private var vodPageSlot: FrameLayout? = null
    private var vodPaneController: VodCatalogPaneController? = null
    private var landscapeVodSubtabsSignature: List<String>? = null

    private val homePageBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            val effectiveDefault = MobileHomePagePolicy.resolveEffectiveDefaultPage(
                PlayerUiPreferences.getDefaultHomePage(this@MobileMainActivity),
                vodEnabled,
            )
            when (
                MobileHomePagePolicy.resolveBackAction(
                    currentPage = pagerPageToDefaultHomePage(currentHomePage),
                    effectiveDefaultPage = effectiveDefault,
                )
            ) {
                HomeBackAction.SWITCH_TO_LIVE -> switchHomePage(PAGE_LIVE)
                HomeBackAction.SWITCH_TO_VOD -> switchHomePage(PAGE_VOD)
                HomeBackAction.EXIT -> Unit
            }
        }
    }

    private val searchBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            closeSearchMode()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.requestFeature(Window.FEATURE_ACTIVITY_TRANSITIONS)
        navigationMode = MobileChannelList.resolveNavigationMode(resources.configuration.screenWidthDp)
        binding = ActivityMobileMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        onBackPressedDispatcher.addCallback(this, homePageBackCallback)
        onBackPressedDispatcher.addCallback(this, searchBackCallback)

        applyImmersiveSystemBars()
        applyCutoutSafeInsets()

        selectedCategoryId = savedInstanceState?.getString(STATE_SELECTED_CATEGORY_ID)
        savedVodCategoryId = savedInstanceState?.getString(STATE_VOD_CATEGORY_ID)
        lastPlayedChannelId = savedInstanceState?.getString(STATE_LAST_PLAYED_ID)
            ?: PlayerUiPreferences.getLastPlayedChannelId(this)
        favoriteIds = PlayerUiPreferences.getFavoriteChannelIds(this)
        isSearchMode = false
        searchQuery = ""
        pendingScrollPosition = savedInstanceState?.getInt(STATE_SCROLL_POSITION, RecyclerView.NO_POSITION)
            ?: RecyclerView.NO_POSITION
        pendingScrollOffset = savedInstanceState?.getInt(STATE_SCROLL_OFFSET, 0) ?: 0
        updateFlow.restorePendingInstall(savedInstanceState?.getString(KEY_PENDING_INSTALL_APK_PATH))
        pendingExportApk = ApkInstaller.resolvePendingApkInUpdatesDir(
            this,
            savedInstanceState?.getString(KEY_PENDING_EXPORT_APK_PATH),
        )
        updateFlow.attach(lifecycleScope)

        setupList()
        ambientBackdrop = HomeAmbientBackdrop(
            root = binding.homeAmbientBackdrop,
            frame = binding.homeAmbientFrame,
            fade = binding.homeAmbientFade,
            gradient = binding.homeAmbientGradient,
        ).also { it.applyBoundsClip() }
        setupHeaderActions()
        initialHomePage = resolveInitialHomePage(intent, savedInstanceState)
        setupHomePager()
        setupDebugEntries()
        setupSearchActions()
        loadChannels()
        restorePendingScrollIfNeeded()
        window.decorView.post { updateFlow.checkAutoIfNeeded() }
    }

    override fun onResume() {
        super.onResume()
        // 从弹窗/播放页返回时收起状态栏，并同步播放页内最新的切台与收藏变更
        applyImmersiveSystemBars()
        syncPreferencesFromPlayer()
        syncHomePageBackCallback()
        channelAdapter.refreshHeroFrame()
        refreshAmbientBackdrop()
        updateFlow.onHostResumed()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveSystemBars()
    }

    private fun syncPreferencesFromPlayer() {
        val latestPlayed = PlayerUiPreferences.getLastPlayedChannelId(this)
        if (latestPlayed != lastPlayedChannelId) {
            lastPlayedChannelId = latestPlayed
            channelAdapter.setLastPlayedChannelId(latestPlayed)
            applyFilter()
        }
        val latestFavorites = PlayerUiPreferences.getFavoriteChannelIds(this)
        if (latestFavorites != favoriteIds) {
            favoriteIds = latestFavorites
            channelAdapter.setFavoriteChannelIds(latestFavorites)
            applyCategories()
        }
    }

    private fun applyImmersiveSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowCompat.getInsetsController(window, binding.root)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.statusBars())
    }

    private fun applyCutoutSafeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.mobileRoot) { _, insets ->
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            safeLeftPx = maxOf(cutout.left, bars.left)
            safeRightPx = maxOf(cutout.right, bars.right)
            safeTopPx = maxOf(cutout.top, bars.top)
            safeBottomPx = maxOf(cutout.bottom, bars.bottom)
            val cornerInsets = topRoundedCornerHorizontalInsets(insets)
            safeLeftPx = maxOf(safeLeftPx, cornerInsets.leftPx)
            safeRightPx = maxOf(safeRightPx, cornerInsets.rightPx)
            topCutoutSpans = insets.displayCutout?.boundingRects.orEmpty().map { rect ->
                VodCatalogPaneController.TopCutoutSpan(
                    left = rect.left,
                    top = rect.top,
                    right = rect.right,
                    bottom = rect.bottom,
                )
            }

            // 根容器保持零 padding，Hero 背景才能覆盖状态栏与挖孔区。
            binding.mobileRoot.setPadding(0, 0, 0, 0)
            applyTopHeaderPadding()
            syncPortraitDockHorizontalPadding()
            syncLiveListPadding()
            syncAdapterContentInsets()
            syncVodPaneInsets()
            insets
        }
        ViewCompat.requestApplyInsets(binding.mobileRoot)
    }

    /** 竖屏双页（直播 / 影视）统一采用紧凑贴顶顶栏，只保留系统圆角避让呼吸区。 */
    private fun isPortraitFlushTop(): Boolean =
        resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT

    /**
     * 竖屏贴顶后仍保留少量呼吸区，避免顶栏胶囊与系统圆角（RoundedCorner)相交。
     */
    private fun flushTopPaddingPx(): Int =
        resources.getDimensionPixelSize(R.dimen.mobile_home_top_header_breathing)

    /**
     * 物理屏幕圆角在顶栏顶部行所需的水平避让。
     *
     * API 31+ 直接读取 WindowInsets 的左右上角 RoundedCorner 半径并做圆弧几何计算；
     * API 28–30 没有该查询接口，竖屏贴顶时使用保守水平安全内边距兜底。
     */
    private fun topRoundedCornerHorizontalInsets(insets: WindowInsetsCompat): TopRoundedCornerGeometry.HorizontalInsets {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val platformInsets = insets.toWindowInsets() ?: return TopRoundedCornerGeometry.HorizontalInsets(0, 0)
            val radii = topRoundedCornerRadiiPx(platformInsets)
            return TopRoundedCornerGeometry.horizontalInsets(
                topLeftRadiusPx = radii.first,
                topRightRadiusPx = radii.second,
                contentTopPx = headerTopPaddingPx(),
            )
        }
        if (!isPortraitFlushTop()) return TopRoundedCornerGeometry.HorizontalInsets(0, 0)
        val fallback = resources.getDimensionPixelSize(
            R.dimen.mobile_home_rounded_corner_fallback_inset,
        )
        return TopRoundedCornerGeometry.HorizontalInsets(fallback, fallback)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun topRoundedCornerRadiiPx(insets: WindowInsets): Pair<Int, Int> =
        (insets.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius ?: 0) to
            (insets.getRoundedCorner(RoundedCorner.POSITION_TOP_RIGHT)?.radius ?: 0)

    private fun headerTopPaddingPx(): Int =
        if (isPortraitFlushTop()) {
            flushTopPaddingPx()
        } else {
            safeTopPx + resources.getDimensionPixelSize(R.dimen.mobile_home_top_header_breathing)
        }

    private fun applyTopHeaderPadding() {
        binding.layoutTopHeaderContainer.setPadding(
            safeLeftPx,
            headerTopPaddingPx(),
            safeRightPx,
            0,
        )
    }

    private fun headerInsetPx(): Int =
        if (isPortraitDockActive()) {
            safeTopPx + dp(8)
        } else if (headerHeightPx > 0) {
            headerHeightPx
        } else if (isPortraitFlushTop()) {
            flushTopPaddingPx() +
                resources.getDimensionPixelSize(R.dimen.mobile_home_touch_target_min)
        } else {
            safeTopPx +
                resources.getDimensionPixelSize(R.dimen.mobile_home_top_header_breathing) +
                resources.getDimensionPixelSize(R.dimen.mobile_home_touch_target_min)
        }

    private fun effectiveContentBottomInsetPx(): Int =
        if (isPortraitDockActive()) {
            VodPortraitDockPolicy.computeContentBottomPaddingPx(
                dockHeightPx = resources.getDimensionPixelSize(R.dimen.vod_portrait_dock_height),
                dockBottomMarginPx = resources.getDimensionPixelSize(R.dimen.vod_portrait_dock_bottom_margin),
                navBarInsetPx = safeBottomPx,
                extraClearancePx = resources.getDimensionPixelSize(R.dimen.vod_portrait_dock_extra_clearance),
            )
        } else {
            safeBottomPx
        }

    private fun syncLiveListPadding() {
        val bottomPad = if (isPortraitDockActive()) {
            effectiveContentBottomInsetPx()
        } else {
            resources.getDimensionPixelSize(R.dimen.mobile_home_grid_bottom_padding) + safeBottomPx
        }
        binding.rvChannels.setPadding(
            0,
            headerInsetPx(),
            0,
            bottomPad,
        )
    }

    private fun syncAdapterContentInsets() {
        if (!::channelAdapter.isInitialized) return
        channelAdapter.updateContentInsets(
            safeLeftPx,
            0,
            safeRightPx,
            safeBottomPx,
        )
    }

    private fun syncVodPaneInsets() {
        val controller = vodPaneController ?: return
        // 竖屏 Dock 模式下外置顶栏整体隐藏，影视极简文字 Tab 改为紧贴状态栏下方 6dp。
        val vodHeaderTotalHeightPx = if (isPortraitDockActive()) {
            safeTopPx + resources.getDimensionPixelSize(R.dimen.mobile_vod_top_tab_top_offset)
        } else {
            headerInsetPx()
        }
        controller.applyInsets(
            safeLeftPx = safeLeftPx,
            safeTopPx = safeTopPx,
            safeRightPx = safeRightPx,
            safeBottomPx = effectiveContentBottomInsetPx(),
            headerTotalHeightPx = vodHeaderTotalHeightPx,
            topCutoutSpans = topCutoutSpans,
        )
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SELECTED_CATEGORY_ID, selectedCategoryId)
        outState.putInt(STATE_ACTIVE_PAGE, currentHomePage)
        outState.putString(STATE_VOD_CATEGORY_ID, vodPaneController?.selectedCategoryId ?: savedVodCategoryId)
        outState.putString(STATE_LAST_PLAYED_ID, lastPlayedChannelId)
        outState.putString(KEY_PENDING_INSTALL_APK_PATH, updateFlow.pendingInstallApkPath())
        outState.putString(KEY_PENDING_EXPORT_APK_PATH, pendingExportApk?.absolutePath)

        val layoutManager = binding.rvChannels.layoutManager as? LinearLayoutManager
        val firstVisible = layoutManager?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
        outState.putInt(STATE_SCROLL_POSITION, firstVisible)
        outState.putInt(
            STATE_SCROLL_OFFSET,
            if (firstVisible != RecyclerView.NO_POSITION) {
                layoutManager?.findViewByPosition(firstVisible)?.top ?: 0
            } else {
                0
            },
        )
    }

    override fun onStart() {
        super.onStart()
        if (currentHomePage == PAGE_VOD) {
            vodPaneController?.resumeVisiblePosterLoads()
        }
    }

    override fun onStop() {
        vodPaneController?.pausePosterLoads(keepUrl = null)
        super.onStop()
    }

    override fun onDestroy() {
        // 规范要求：动效必须在 onDestroy 清理，避免视图销毁后仍持有动画实例
        homePagerCallback?.let { binding.homePager.unregisterOnPageChangeCallback(it) }
        homePagerCallback = null
        headerSpring?.cancel()
        headerSpring = null
        modePillIconSpring?.cancel()
        modePillIconSpring = null
        modePillScaleSprings.forEach { it.cancel() }
        modePillScaleSprings = emptyList()
        binding.layoutTopHeaderContainer.animate().cancel()
        binding.mobileModeSwitchPill.animate().cancel()
        binding.mobileModeSwitchLabel.animate().cancel()
        binding.mobileModeSwitchIcon.animate().cancel()
        vodPaneController?.release()
        vodPaneController = null
        updateFlow.onHostDestroyed()
        super.onDestroy()
    }

    private val app: LiveTvApplication
        get() = application as LiveTvApplication

    /** 仅 Debug 构建可见：长按标题或「直播」一级标签打开 Debug 菜单（Release 不挂任何入口）。 */
    private fun setupDebugEntries() {
        if (!BuildConfig.DEBUG) return
        val openDebug = View.OnLongClickListener {
            showDebugMenuDialog()
            true
        }
        binding.topTitle.setOnLongClickListener(openDebug)
        binding.mobileModeSwitchPill.setOnLongClickListener(openDebug)
    }

    private fun showDebugMenuDialog() {
        if (!BuildConfig.DEBUG || isFinishing || isDestroyed) return
        val items = arrayOf(
            "打开 CCTV WebView 原型",
            "设置 / 清除加载文案 URL",
            "立即强制刷新加载文案",
            "清空加载文案本地缓存",
            "查看加载文案缓存状态",
            "设置 / 清除 update.json 测试 URL",
            "立即强制检查应用更新",
            "清空更新缓存与忽略记录",
            "性能 HUD：开 / 关",
            "下一次切台强制 WebView",
            "故障注入（仅当前会话）",
            "导出会话性能日志",
        )
        AlertDialog.Builder(this)
            .setTitle("Debug 工具")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> startActivity(Intent(this, CctvWebPlayerActivity::class.java))
                    1 -> showDebugLoadingCopyUrlDialog()
                    2 -> {
                        val url = app.loadingCopyRepository.effectiveUrl()
                        if (url.isEmpty()) {
                            toast("未设置覆盖 URL，跳过刷新")
                        } else {
                            app.loadingCopyRepository.refreshIfNeededAsync(force = true) { updated ->
                                runOnUiThread {
                                    if (!isFinishing && !isDestroyed) {
                                        toast(if (updated) "加载文案已更新" else "加载文案刷新未变更或失败")
                                    }
                                }
                            }
                        }
                    }
                    3 -> {
                        app.loadingCopyRepository.clearCache()
                        toast("已清空加载文案本地缓存")
                    }
                    4 -> showDebugLoadingCopyStatusDialog()
                    5 -> showDebugUpdateUrlDialog()
                    6 -> updateFlow.checkManual()
                    7 -> {
                        app.appUpdateCoordinator.clearCache()
                        toast("已清空更新缓存与忽略记录")
                    }
                    8 -> {
                        val bridge = app.perfDebugBridge
                        val next = !bridge.isHudEnabled()
                        bridge.setHudEnabled(next)
                        toast(if (next) "性能 HUD 已开启" else "性能 HUD 已关闭")
                    }
                    9 -> {
                        app.perfDebugBridge.requestForceWebView()
                        toast("下一次切台将强制走 WebView")
                    }
                    10 -> showFaultInjectMenu()
                    11 -> exportPerfLog()
                }
            }
            .show()
    }

    /** 故障注入子菜单：选择仅当前会话有效的故障计划。 */
    private fun showFaultInjectMenu() {
        val plans = PerfFaultPlan.entries
        val labels = arrayOf("无注入", "HTTP 403", "HTTP 429", "超时", "空 EPG")
        AlertDialog.Builder(this)
            .setTitle("故障注入（仅当前会话）")
            .setItems(labels) { _, idx ->
                app.perfDebugBridge.setFaultPlan(plans[idx])
                toast("故障注入：${labels[idx]}")
            }
            .show()
    }

    /** 导出最近的结构化性能日志到应用私有文件（显式点击才写）。 */
    private fun exportPerfLog() {
        val lines = app.perfDebugBridge.recentLogLines()
        if (lines.isEmpty()) {
            toast("暂无可导出的性能日志")
            return
        }
        val file = File(filesDir, "perf_session_log.txt")
        file.writeText(lines.joinToString("\n"))
        toast("已导出 ${lines.size} 条日志到应用私有目录")
    }

    private fun showDebugLoadingCopyUrlDialog() {
        val input = EditText(this).apply {
            hint = "https://.../loading-tips.json（留空则清除）"
            setText(PlayerUiPreferences.getLoadingCopyOverrideUrl(this@MobileMainActivity).orEmpty())
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("设置加载文案 URL")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val next = input.text?.toString()?.trim().orEmpty()
                PlayerUiPreferences.setLoadingCopyOverrideUrl(this, next)
                toast(if (next.isEmpty()) "已清除覆盖 URL" else "已保存覆盖 URL")
            }
            .setNeutralButton("清除") { _, _ ->
                PlayerUiPreferences.setLoadingCopyOverrideUrl(this, null)
                toast("已清除覆盖 URL")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showDebugLoadingCopyStatusDialog() {
        val snap = app.loadingCopyRepository.currentSnapshot()
        val cfg = snap.config
        val tipCount = if (cfg == null) {
            0
        } else {
            cfg.tips.switch.size +
                cfg.tips.cold.size +
                cfg.tips.crossEngine.size +
                cfg.tips.rapidSwitch.size +
                cfg.tips.reconnect.size +
                cfg.tips.byCategory.values.sumOf { it.size } +
                cfg.tips.byTimeSlot.values.sumOf { it.size } +
                cfg.seasonal.sumOf { it.tips.size }
        }
        val fetchedText = if (snap.fetchedAtMs > 0L) {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(snap.fetchedAtMs))
        } else {
            "-"
        }
        val url = app.loadingCopyRepository.effectiveUrl().ifEmpty { "(未配置)" }
        val message = buildString {
            appendLine("来源: ${snap.source}")
            appendLine("有效条数: $tipCount")
            appendLine("ETag: ${snap.etag ?: "-"}")
            appendLine("更新时间: $fetchedText")
            appendLine("TTL: ${snap.ttlSeconds}s")
            append("URL: $url")
        }
        AlertDialog.Builder(this)
            .setTitle("加载文案缓存状态")
            .setMessage(message)
            .setPositiveButton("确定", null)
            .show()
    }

    private fun showDebugUpdateUrlDialog() {
        val input = EditText(this).apply {
            hint = "https://.../update.json（留空则清除）"
            setText(PlayerUiPreferences.getUpdateManifestOverrideUrl(this@MobileMainActivity).orEmpty())
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("设置 update.json URL")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val next = input.text?.toString()?.trim().orEmpty()
                PlayerUiPreferences.setUpdateManifestOverrideUrl(this, next)
                toast(if (next.isEmpty()) "已清除更新测试 URL" else "已保存更新测试 URL")
            }
            .setNeutralButton("清除") { _, _ ->
                PlayerUiPreferences.setUpdateManifestOverrideUrl(this, null)
                toast("已清除更新测试 URL")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showUpdateToast(event: AppUpdateToast) {
        when (event) {
            AppUpdateToast.Checking -> toast(getString(R.string.update_checking))
            is AppUpdateToast.UpToDate ->
                toast(getString(R.string.update_up_to_date, event.versionName))
            AppUpdateToast.NotConfigured -> toast(getString(R.string.update_url_not_configured))
            is AppUpdateToast.CheckFailed ->
                toast(getString(R.string.update_check_failed, event.reason), longDuration = true)
            AppUpdateToast.InstallPermissionRequired ->
                toast(getString(R.string.update_install_permission_hint), longDuration = true)
            AppUpdateToast.InstallFailed ->
                toast(getString(R.string.update_install_failed_hint), longDuration = true)
        }
    }

    private fun showMobileUpdateDialog(manifest: AppUpdateManifest, onInstallReady: (File) -> Unit) {
        updateDialog?.dismiss()
        lateinit var dlg: MobileUpdateDialog
        dlg = MobileUpdateDialog(
            context = this,
            manifest = manifest,
            currentVersionName = BuildConfig.VERSION_NAME,
            onStartDownload = {
                app.appUpdateCoordinator.startDownload(manifest) { state ->
                    if (!isFinishing && !isDestroyed) {
                        dlg.renderState(state)
                    }
                }
            },
            onCancelDownload = { app.appUpdateCoordinator.cancelDownload() },
            onIgnoreVersion = { ver -> app.appUpdateCoordinator.ignoreVersion(ver) },
            onReadyToInstall = onInstallReady,
            onExitApp = { finishAffinity() },
            onShareApk = { apk -> shareUpdateApk(apk, manifest) },
            onExportApk = { apk -> requestExportUpdateApk(apk, manifest) },
            onBackgroundDownload = {
                toast(getString(R.string.update_background_download_hint))
            },
        )
        updateDialog = dlg
        dlg.show()
    }

    private fun shareUpdateApk(apkFile: File, manifest: AppUpdateManifest) {
        val displayName = AppUpdateUiPolicy.exportFileName(manifest.versionName)
        val intent = ApkInstaller.createShareIntent(this, apkFile, displayName)
        if (intent == null) {
            toast(getString(R.string.update_share_unavailable), longDuration = true)
            return
        }
        startActivity(Intent.createChooser(intent, getString(R.string.update_action_share_package)))
    }

    private fun requestExportUpdateApk(apkFile: File, manifest: AppUpdateManifest) {
        pendingExportApk = apkFile
        exportApkLauncher.launch(AppUpdateUiPolicy.exportFileName(manifest.versionName))
    }

    private fun exportUpdateApkToUri(apkFile: File, targetUri: Uri) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                ApkInstaller.exportApkToUri(this@MobileMainActivity, apkFile, targetUri)
            }
            if (isFinishing || isDestroyed) return@launch
            val success = result == ApkInstaller.ExportResult.SUCCESS
            toast(
                getString(if (success) R.string.update_export_success else R.string.update_export_failed),
                longDuration = !success,
            )
        }
    }

    private fun setupHeaderActions() {
        binding.mobileRefresh.setOnClickListener {
            if (currentHomePage == PAGE_VOD && vodEnabled) {
                ensureVodPaneAttached()
                vodPaneController?.refreshCurrentCategory(userInitiated = true)
            } else {
                reloadCatalogs()
            }
        }
        binding.btnEmptyRetry.setOnClickListener { reloadCatalogs() }

        val expandHeaderOnFocus = View.OnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                showTopHeader(animate = true)
            }
        }
        binding.mobileSearch.onFocusChangeListener = expandHeaderOnFocus
        binding.mobileRefresh.onFocusChangeListener = expandHeaderOnFocus
        binding.mobileModeSwitchPill.onFocusChangeListener = expandHeaderOnFocus
        setupVodEntry()
    }

    /**
     * Mobile 顶栏单胶囊模式入口：显隐门控与 TV 端同源，Release 恒退化纯 LiveTV。
     *
     * 常态只展示当前模式与切换图标；单击直接切换单宿主 `ViewPager`。
     * 元数据未配置时保留静态直播胶囊，隐藏切换图标并禁用点击。
     */
    private fun setupVodEntry() {
        binding.mobileSettings.setOnClickListener {
            settingsLauncher.launch(MobileSettingsActivity.createIntent(this))
        }
        val visible = vodEntryVisible()
        vodEnabled = visible
        binding.topTitle.visibility = View.GONE
        binding.mobileModeSwitchPill.visibility = View.VISIBLE
        if (visible) {
            binding.mobileModeSwitchPill.setOnClickListener {
                if (!vodEnabled) return@setOnClickListener
                if (isSearchMode) closeSearchMode(restoreFocusToSearchButton = false)
                val state = HomeModeSwitchPolicy.resolveState(vodEnabled, currentHomePage == PAGE_VOD)
                when (HomeModeSwitchPolicy.onPillClick(state)) {
                    HomeModeSwitchAction.TOGGLE_TO_VOD -> {
                        triggerModePillPress()
                        switchHomePage(PAGE_VOD)
                    }

                    HomeModeSwitchAction.TOGGLE_TO_LIVE -> {
                        triggerModePillPress()
                        switchHomePage(PAGE_LIVE)
                    }

                    HomeModeSwitchAction.NONE -> Unit
                }
            }
            binding.mobileModeSwitchLabel.setOnClickListener {
                if (isSearchMode) closeSearchMode(restoreFocusToSearchButton = false)
                if (binding.homePager.currentItem != PAGE_LIVE) {
                    triggerModePillPress()
                    switchHomePage(PAGE_LIVE)
                }
            }
            binding.mobileModeSwitchVodLabel?.setOnClickListener {
                if (!vodEnabled) return@setOnClickListener
                if (isSearchMode) closeSearchMode(restoreFocusToSearchButton = false)
                if (binding.homePager.currentItem != PAGE_VOD) {
                    triggerModePillPress()
                    switchHomePage(PAGE_VOD)
                }
            }
        } else {
            binding.mobileModeSwitchPill.setOnClickListener(null)
            binding.mobileModeSwitchLabel.setOnClickListener(null)
            binding.mobileModeSwitchVodLabel?.setOnClickListener(null)
        }
        binding.mobileModeSwitchPill.isClickable = visible
        binding.mobileModeSwitchPill.isFocusable = visible
        binding.mobileModeSwitchPill.isEnabled = visible
        binding.mobileModeSwitchLabel.isClickable = visible
        binding.mobileModeSwitchLabel.isFocusable = visible
        binding.mobileModeSwitchVodLabel?.isClickable = visible
        binding.mobileModeSwitchVodLabel?.isFocusable = visible
        applyModeSwitchPill(currentHomePage, animate = false)
    }

    private fun switchHomePage(targetPage: Int) {
        if (targetPage == currentHomePage) {
            if (targetPage == PAGE_VOD) {
                vodPaneController?.scrollToTop()
            } else {
                showTopHeader(animate = true)
                binding.rvChannels.smoothScrollToPosition(0)
            }
            return
        }
        pendingModePillAnimation = true
        binding.homePager.setCurrentItem(targetPage, true)
    }

    private fun triggerModePillPress() {
        if (!vodEnabled) return
        modePillScaleSprings.forEach { it.cancel() }
        modePillScaleSprings = SpringMotionHelper.pressBounce(binding.mobileModeSwitchPill)
    }

    /**
     * 单宿主水平分页装配与真实懒加载契约：
     * - `ViewPager2` 禁用手势，仅允许点击顶栏模式胶囊切换；
     * - 门控关闭时只有直播页，不创建影视占位容器、零实例化 VOD 类；
     * - 门控开启时影视页先放轻量空占位，首次选中后才实例化播放数据面板。
     */
    private fun setupHomePager(targetHomePage: DefaultHomePage = initialHomePage) {
        homePagerCallback?.let { binding.homePager.unregisterOnPageChangeCallback(it) }
        homePagerCallback = null
        binding.homePager.isUserInputEnabled = false
        val livePage = binding.layoutContent
        (livePage.parent as? ViewGroup)?.removeView(livePage)
        val allowVod = vodEnabled
        binding.homePager.adapter = HomePagerAdapter(allowVod)

        // 内联搜台态锁住横向切页手势，避免在搜索结果上误滑切到影视页。
        binding.rvChannels.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                if (isSearchMode) {
                    binding.homePager.requestDisallowInterceptTouchEvent(true)
                }
                return false
            }
        })
        binding.emptyContainer.setOnTouchListener { _, _ ->
            if (isSearchMode) {
                binding.homePager.requestDisallowInterceptTouchEvent(true)
            }
            false
        }

        val callback = object : ViewPager2.OnPageChangeCallback() {
            override fun onPageScrolled(
                position: Int,
                positionOffset: Float,
                positionOffsetPixels: Int,
            ) {
                val progress = if (position == PAGE_LIVE) positionOffset.coerceIn(0f, 1f) else 1f
                currentPagerProgress = progress
                applyAmbientScrollTransform()
            }

            override fun onPageSelected(position: Int) {
                if (HomeHeaderScrollPolicy.onCategoryOrPageChanged(headerHidden).action ==
                    HeaderAutoHidePolicy.Action.SHOW
                ) {
                    showTopHeader(animate = true)
                } else {
                    accumulatedDy = 0
                }
                if (position == PAGE_VOD && isSearchMode) {
                    closeSearchMode(restoreFocusToSearchButton = false)
                }
                val animatePill = pendingModePillAnimation
                pendingModePillAnimation = false
                syncTargetPageEntry(position, animatePill = animatePill)
            }

            override fun onPageScrollStateChanged(state: Int) {
                if (state == ViewPager2.SCROLL_STATE_DRAGGING) {
                    showTopHeader(animate = true)
                }
            }
        }
        homePagerCallback = callback
        binding.homePager.registerOnPageChangeCallback(callback)

        val safeTargetHomePage = if (targetHomePage == DefaultHomePage.VOD && !vodEnabled) {
            DefaultHomePage.LIVE
        } else {
            targetHomePage
        }
        val targetPage = if (isSearchMode) PAGE_LIVE else defaultHomePageToPagerPage(safeTargetHomePage)
        if (targetPage == PAGE_VOD) {
            binding.homePager.setCurrentItem(PAGE_VOD, false)
        }
        syncTargetPageEntry(targetPage, animatePill = false)
    }

    /**
     * 幂等的目标页进入同步：显式完成懒加载面板挂载、宿主激活、底部 Dock / 顶栏动作区落位，
     * 不依赖 setCurrentItem/onPageSelected 的隐式回调。
     */
    private fun syncTargetPageEntry(targetPage: Int, animatePill: Boolean) {
        currentHomePage = targetPage
        applyTopHeaderPadding()
        currentPagerProgress = if (targetPage == PAGE_VOD) 1f else 0f
        syncHomePageBackCallback(targetPage)
        if (targetPage == PAGE_VOD) {
            ensureVodPaneAttached()
            vodPaneController?.setHostActive(true)
            vodPaneController?.resumeVisiblePosterLoads()
        } else {
            // 离开 VOD 页切到直播页：暂停在途取图，避免隐藏页继续占用队列。
            vodPaneController?.setHostActive(false)
            vodPaneController?.pausePosterLoads(keepUrl = null)
            // 冷启动默认页为影视时此前未预热；首次真正切到直播页后按空闲时机补触发。
            CctvWebWarmup.scheduleOnIdle()
        }
        syncLandscapeHeaderCategories()
        applyAmbientScrollTransform()
        applyModeSwitchPill(targetPage, animate = animatePill)
    }

    private fun resolveInitialHomePage(intent: Intent?, savedInstanceState: Bundle?): DefaultHomePage {
        // 显式 Intent 只用于首次进入；旋转/重建优先恢复 saved 当前 Tab。
        val explicitPage = if (savedInstanceState == null) {
            when (intent?.getStringExtra(EXTRA_START_HOME_PAGE)?.lowercase(Locale.ROOT)) {
                DefaultHomePage.LIVE.storageValue -> DefaultHomePage.LIVE
                DefaultHomePage.VOD.storageValue -> DefaultHomePage.VOD
                else -> null
            }
        } else {
            null
        }
        val savedPage = savedInstanceState
            ?.takeIf { it.containsKey(STATE_ACTIVE_PAGE) }
            ?.getInt(STATE_ACTIVE_PAGE)
            ?.let { pagerPageToDefaultHomePage(it) }
        return MobileHomePagePolicy.resolveInitialPage(
            explicitStartPage = explicitPage,
            savedPage = savedPage,
            effectiveDefaultPage = MobileHomePagePolicy.resolveEffectiveDefaultPage(
                PlayerUiPreferences.getDefaultHomePage(this),
                vodEnabled,
            ),
            vodEnabled = vodEnabled,
        )
    }

    private fun syncHomePageBackCallback(position: Int = currentHomePage) {
        val action = MobileHomePagePolicy.resolveBackAction(
            currentPage = pagerPageToDefaultHomePage(position),
            effectiveDefaultPage = MobileHomePagePolicy.resolveEffectiveDefaultPage(
                PlayerUiPreferences.getDefaultHomePage(this),
                vodEnabled,
            ),
        )
        homePageBackCallback.isEnabled = action != HomeBackAction.EXIT
    }

    private fun defaultHomePageToPagerPage(page: DefaultHomePage): Int =
        if (page == DefaultHomePage.VOD) PAGE_VOD else PAGE_LIVE

    private fun pagerPageToDefaultHomePage(page: Int): DefaultHomePage =
        if (page == PAGE_VOD) DefaultHomePage.VOD else DefaultHomePage.LIVE

    private inner class HomePagerAdapter(
        private val allowVodPages: Boolean,
    ) : RecyclerView.Adapter<HomePageViewHolder>() {
        override fun getItemCount(): Int = if (allowVodPages) 2 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HomePageViewHolder {
            val container = FrameLayout(parent.context)
            container.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            return HomePageViewHolder(container)
        }

        override fun onBindViewHolder(holder: HomePageViewHolder, position: Int) {
            val pageView: View = if (position == PAGE_LIVE) {
                binding.layoutContent
            } else {
                vodPageSlot ?: FrameLayout(holder.container.context).also { vodPageSlot = it }
            }
            if (pageView.parent !== holder.container) {
                (pageView.parent as? ViewGroup)?.removeView(pageView)
                holder.container.addView(
                    pageView,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
            }
            pageView.visibility = View.VISIBLE
            if (position == PAGE_VOD) ensureVodPaneAttached()
        }

        override fun onViewRecycled(holder: HomePageViewHolder) {
            holder.container.removeAllViews()
        }
    }

    private class HomePageViewHolder(val container: FrameLayout) : RecyclerView.ViewHolder(container)

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun ensureVodPaneAttached() {
        if (!vodEnabled || vodPaneController != null) return
        val slot = vodPageSlot ?: return
        val paneBinding = ViewMobileVodCatalogPaneBinding.inflate(layoutInflater, slot, true)
        val controller = VodCatalogPaneController(
            hostActivity = this,
            binding = MobileVodCatalogPaneViews(paneBinding),
            initialCategoryId = savedVodCategoryId,
            showTopScrim = true,
            // 继续观看 Hero 横幅仅面向手机窄屏；平板（sw >= 600dp）与 TV 端保持隔离。
            enableContinueWatching = resources.configuration.smallestScreenWidthDp < 600,
            onVerticalScroll = ::handleVodVerticalScroll,
            onCategoryStateChanged = { cats, selectedIdx, isLocked, canScroll ->
                renderLandscapeVodSubtabs(cats, selectedIdx)
                if (HomeHeaderScrollPolicy.isHeaderLockedVisible(
                        HomeHeaderScrollPolicy.LockContext(
                            isEmptyOrLoadingOrError = isLocked,
                            canScrollVertically = canScroll,
                            isSearchMode = isSearchMode,
                        ),
                    )
                ) {
                    showTopHeader(animate = true)
                }
            },
        )
        vodPaneController = controller
        syncLandscapeHeaderCategories()
        syncVodPaneInsets()
        controller.attachAndLoad()
        window.decorView.post {
            com.livetv.android.media.VodMediaCache.warmUpAsync(this)
        }
    }

    private fun isLandscapeVodHeader(): Boolean =
        vodEnabled && currentHomePage == PAGE_VOD &&
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private fun isLandscapeLiveHeader(): Boolean =
        currentHomePage == PAGE_LIVE &&
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private fun syncLandscapeHeaderCategories() {
        val showVod = isLandscapeVodHeader()
        val showLive = isLandscapeLiveHeader()
        binding.hsvHomeVodSubtabs.visibility = if (showVod) View.VISIBLE else View.GONE
        binding.hsvHomeLiveSubtabs.visibility = if (showLive) View.VISIBLE else View.GONE
        binding.headerSpacer.visibility = if (showVod || showLive) View.GONE else View.VISIBLE
        vodPaneController?.setInlineCategoryBarVisible(!showVod)
        if (showLive) renderLandscapeLiveSubtabs()
        if (showVod) {
            vodPaneController?.let { controller ->
                renderLandscapeVodSubtabs(controller.categories, controller.selectedCategoryIndex)
            }
        }
    }

    private fun renderLandscapeLiveSubtabs() {
        binding.layoutHomeLiveSubtabs.removeAllViews()
        val railItems = MobileChannelList.buildHomeCategoryCapsules(
            categories = categories,
            favoriteIds = favoriteIds,
            selectedCategoryId = selectedCategoryId,
        )
        railItems.forEach { item ->
            val chipBinding = ItemVodChipBinding.inflate(
                layoutInflater,
                binding.layoutHomeLiveSubtabs,
                false,
            )
            chipBinding.vodChipText.text = item.name
            chipBinding.vodChipRoot.isSelected = item.selected
            chipBinding.vodChipRoot.setOnClickListener {
                if (isSearchMode) closeSearchMode(restoreFocusToSearchButton = false)
                selectCategory(item.id)
                showTopHeader(animate = true)
            }
            binding.layoutHomeLiveSubtabs.addView(chipBinding.root)
        }
    }

    private fun renderLandscapeVodSubtabs(categories: List<VodCategory>, selectedIndex: Int) {
        val signature = categories.map { it.siteKey + "|" + it.categoryId + "|" + it.name }
        if (landscapeVodSubtabsSignature == signature && binding.layoutHomeVodSubtabs.childCount == categories.size) {
            for (i in 0 until binding.layoutHomeVodSubtabs.childCount) {
                binding.layoutHomeVodSubtabs.getChildAt(i).isSelected = i == selectedIndex
            }
            return
        }
        binding.layoutHomeVodSubtabs.removeAllViews()
        landscapeVodSubtabsSignature = signature
        categories.forEachIndexed { idx, category ->
            val chipBinding = ItemVodChipBinding.inflate(
                layoutInflater,
                binding.layoutHomeVodSubtabs,
                false,
            )
            chipBinding.vodChipText.text = category.name
            chipBinding.vodChipRoot.isSelected = idx == selectedIndex
            chipBinding.vodChipRoot.setOnClickListener {
                if (HomeHeaderScrollPolicy.onCategoryOrPageChanged(headerHidden).action ==
                    HeaderAutoHidePolicy.Action.SHOW
                ) {
                    showTopHeader(animate = true)
                } else {
                    accumulatedDy = 0
                }
                vodPaneController?.selectCategoryAt(idx)
            }
            binding.layoutHomeVodSubtabs.addView(chipBinding.root)
        }
        binding.layoutHomeVodSubtabs.post { binding.layoutHomeVodSubtabs.requestLayout() }
    }

    private fun handleVodVerticalScroll(
        dy: Int,
        canScrollVertically: Boolean,
        isLockedState: Boolean,
    ) {
        if (currentHomePage != PAGE_VOD || headerHeightPx <= 0) return
        if (dy != 0) updateHeaderScrollVelocity(dy)
        val result = HomeHeaderScrollPolicy.onScroll(
            accumulatedDy = accumulatedDy,
            dy = dy,
            headerHidden = headerHidden,
            thresholdPx = HEADER_HIDE_THRESHOLD_PX,
            lockContext = HomeHeaderScrollPolicy.LockContext(
                isEmptyOrLoadingOrError = isLockedState,
                canScrollVertically = canScrollVertically,
                isSearchMode = isSearchMode,
            ),
        )
        accumulatedDy = result.accumulatedDy
        when (result.action) {
            HeaderAutoHidePolicy.Action.HIDE ->
                hideTopHeader(velocityY = -headerScrollVelocityPxPerSec)

            HeaderAutoHidePolicy.Action.SHOW ->
                showTopHeader(animate = true, velocityY = -headerScrollVelocityPxPerSec)

            HeaderAutoHidePolicy.Action.NONE -> Unit
        }
    }

    /**
     * 单胶囊模式切换：宽度由 TransitionManager/ChangeBounds 承接，
     * 文字交叉淡入淡出，切换图标由弹簧旋转。
     */
    private fun applyModeSwitchPill(page: Int, animate: Boolean) {
        val state = HomeModeSwitchPolicy.resolveState(vodEnabled, page == PAGE_VOD)
        val visual = HomeModeSwitchPolicy.visual(state)
        val pill = binding.mobileModeSwitchPill
        val liveLabel = binding.mobileModeSwitchLabel
        val vodLabel = binding.mobileModeSwitchVodLabel
        val slider = binding.mobileModeSwitchSlider
        val divider = binding.mobileModeDivider
        val icon = binding.mobileModeSwitchIcon
        val animationsEnabled = animate && SpringMotionHelper.animationsEnabled(this)

        val clickable = visual.clickTarget != null
        pill.isClickable = clickable
        pill.isFocusable = clickable
        pill.isEnabled = clickable
        pill.contentDescription = getString(visual.contentDescriptionRes)
        icon.visibility = View.GONE
        vodLabel?.visibility = if (vodEnabled) View.VISIBLE else View.GONE
        divider?.visibility = if (vodEnabled) View.VISIBLE else View.GONE

        val activeColor = androidx.core.content.ContextCompat.getColor(this, R.color.cb_on_dark_text)
        val inactiveColor = androidx.core.content.ContextCompat.getColor(this, R.color.cb_drawer_text_secondary)
        val isVod = state == HomeModeSwitchState.VOD
        liveLabel.text = getString(R.string.mobile_home_tab_live)
        liveLabel.setTextColor(if (isVod) inactiveColor else activeColor)
        vodLabel?.setTextColor(if (isVod) activeColor else inactiveColor)

        val segmentWidthPx = if (liveLabel.width > 0) liveLabel.width.toFloat() else dp(56).toFloat()
        val targetX = if (isVod && vodEnabled) segmentWidthPx else 0f
        slider?.animate()?.cancel()
        if (!animationsEnabled) {
            slider?.translationX = targetX
            syncPortraitDock(isVod, animationsEnabled = false)
            return
        }
        slider?.animate()
            ?.translationX(targetX)
            ?.setDuration(200L)
            ?.setInterpolator(android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f))
            ?.start()
        syncPortraitDock(isVod, animationsEnabled)
    }

    private fun isPortraitDockActive(): Boolean =
        VodPortraitDockPolicy.shouldUsePortraitDock(
            isPortrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT,
            smallestScreenWidthDp = resources.configuration.smallestScreenWidthDp,
            vodEnabled = vodEnabled,
        )

    /** 搜索入口只在影视页开放；直播页隐藏按钮且不保留内联搜台态。 */
    private fun shouldShowSearchEntry(): Boolean =
        vodEnabled && currentHomePage == PAGE_VOD

    private fun syncPortraitDock(isVod: Boolean, animationsEnabled: Boolean) {
        // w600dp 横屏布局不含竖屏 Dock，必须在空 Dock 早退前同步顶栏搜索入口显隐。
        binding.mobileSearch.visibility = if (shouldShowSearchEntry()) View.VISIBLE else View.GONE
        val dock = binding.mobilePortraitDockContainer ?: return
        val scrim = binding.mobilePortraitDockScrim
        val active = isPortraitDockActive()
        val wasDockVisible = dock.visibility == View.VISIBLE
        dock.visibility = if (active) View.VISIBLE else View.GONE
        binding.mobileDockActionsPill?.clipToOutline = true
        // 不铺全宽底部黑幕，海报全出血透到底边，由哑光浮岛底 + 1dp 描边 + 轻投影保证对比度
        scrim?.visibility = View.GONE
        if (active) {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                window.isNavigationBarContrastEnforced = false
            }
            syncPortraitDockHorizontalPadding()
            (dock.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.let { lp ->
                val targetBottom = resources.getDimensionPixelSize(R.dimen.vod_portrait_dock_bottom_margin) + safeBottomPx
                if (lp.bottomMargin != targetBottom) {
                    lp.bottomMargin = targetBottom
                    dock.layoutParams = lp
                }
            }
            binding.layoutTopHeader.visibility = View.GONE
            binding.mobileModeSwitchPill.visibility = View.GONE
            binding.mobileModeDivider?.visibility = View.GONE
            binding.mobileSearch.visibility = View.GONE
            binding.mobileRefresh.visibility = View.GONE
            binding.mobileSettings.visibility = View.GONE
            binding.mobileDockSearch?.visibility = View.VISIBLE
            syncLiveListPadding()
            syncVodPaneInsets()
            binding.mobileDockLiveLabel?.setOnClickListener {
                if (binding.homePager.currentItem != PAGE_LIVE) {
                    pendingModePillAnimation = true
                    binding.homePager.setCurrentItem(PAGE_LIVE, false)
                }
            }
            binding.mobileDockVodLabel?.setOnClickListener {
                if (vodEnabled && binding.homePager.currentItem != PAGE_VOD) {
                    pendingModePillAnimation = true
                    binding.homePager.setCurrentItem(PAGE_VOD, false)
                }
            }
            binding.mobileDockSearch?.setOnClickListener { binding.mobileSearch.performClick() }
            binding.mobileDockSettings?.setOnClickListener { binding.mobileSettings.performClick() }

            val activeColor = androidx.core.content.ContextCompat.getColor(this, R.color.cb_on_dark_text)
            val inactiveColor = androidx.core.content.ContextCompat.getColor(this, R.color.cb_drawer_text_secondary)
            binding.mobileDockLiveLabel?.setTextColor(if (isVod) inactiveColor else activeColor)
            binding.mobileDockVodLabel?.setTextColor(if (isVod) activeColor else inactiveColor)
            val segW = binding.mobileDockLiveLabel?.width?.takeIf { it > 0 }?.toFloat() ?: dp(64).toFloat()
            val targetX = if (isVod) segW else 0f
            val dockSlider = binding.mobileDockModeSlider
            dockSlider?.animate()?.cancel()
            if (!animationsEnabled) {
                dockSlider?.translationX = targetX
            } else {
                dockSlider?.animate()
                    ?.translationX(targetX)
                    ?.setDuration(200L)
                    ?.setInterpolator(android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f))
                    ?.start()
            }
            if (wasDockVisible && animationsEnabled) {
                animatePortraitDock(isVod)
            } else {
                snapPortraitDock(isVod)
            }
        } else {
            cancelPortraitDockAnimations()
            if (binding.layoutSearchBar.visibility != View.VISIBLE) {
                binding.layoutTopHeader.visibility = View.VISIBLE
            }
            binding.mobileModeSwitchPill.visibility = View.VISIBLE
            binding.mobileModeDivider?.visibility = if (vodEnabled) View.VISIBLE else View.GONE
            binding.mobileSearch.visibility = if (shouldShowSearchEntry()) View.VISIBLE else View.GONE
            binding.mobileRefresh.visibility = View.VISIBLE
            binding.mobileSettings.visibility = View.VISIBLE
            syncLiveListPadding()
            syncVodPaneInsets()
        }
    }

    private fun syncPortraitDockHorizontalPadding() {
        val dock = binding.mobilePortraitDockContainer ?: return
        val edge = resources.getDimensionPixelSize(R.dimen.mobile_home_grid_content_edge)
        val targetLeft = safeLeftPx + edge
        val targetRight = safeRightPx + edge
        if (dock.paddingLeft != targetLeft || dock.paddingRight != targetRight) {
            dock.setPadding(targetLeft, dock.paddingTop, targetRight, dock.paddingBottom)
        }
    }

    private fun snapPortraitDock(isVod: Boolean) {
        cancelPortraitDockAnimations()
        portraitDockExpandState.snapTo(isVod)
        portraitDockSearchProgress = if (isVod) 1f else 0f
        applyPortraitDockVisuals()
    }

    private fun animatePortraitDock(isVod: Boolean) {
        val policy = VodPortraitDockPolicy
        val target = policy.resolveExpandTarget(isVod)
        val currentWidthProgress = portraitDockExpandState.retarget(isVod)
        cancelPortraitDockExpandAnimator()
        applyPortraitDockVisuals()
        if (currentWidthProgress != target) {
            val animator = ValueAnimator.ofFloat(currentWidthProgress, target).apply {
                duration = policy.EXPAND_DURATION_MS
                interpolator = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
                addUpdateListener { animation ->
                    portraitDockExpandState.applyProgress(animation.animatedValue as Float)
                    applyPortraitDockVisuals()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (portraitDockExpandAnimator === animation) {
                            portraitDockExpandState.applyProgress(target)
                            applyPortraitDockVisuals()
                            portraitDockExpandAnimator = null
                        }
                    }
                })
            }
            portraitDockExpandAnimator = animator
            animator.start()
        } else {
            applyPortraitDockVisuals()
        }
        animatePortraitDockSearch(isVod)
    }

    private fun animatePortraitDockSearch(isVod: Boolean) {
        val policy = VodPortraitDockPolicy
        val target = policy.resolveExpandTarget(isVod)
        val current = policy.clampDockProgress(portraitDockSearchProgress)
        cancelPortraitDockSearchAnimator()
        if (current == target) {
            portraitDockSearchProgress = target
            applyPortraitDockVisuals()
            return
        }
        val duration = if (isVod) {
            policy.SEARCH_FADE_IN_DURATION_MS
        } else {
            policy.SEARCH_FADE_OUT_DURATION_MS
        }
        val startDelay = if (isVod && current == 0f) {
            policy.searchRevealStartDelayMs()
        } else {
            0L
        }
        val animator = ValueAnimator.ofFloat(current, target).apply {
            this.duration = duration
            this.startDelay = startDelay
            interpolator = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener { animation ->
                portraitDockSearchProgress = animation.animatedValue as Float
                applyPortraitDockVisuals()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (portraitDockSearchAnimator === animation) {
                        portraitDockSearchProgress = target
                        applyPortraitDockVisuals()
                        portraitDockSearchAnimator = null
                    }
                }
            })
        }
        portraitDockSearchAnimator = animator
        animator.start()
    }

    private fun applyPortraitDockVisuals() {
        val actionsPill = binding.mobileDockActionsPill ?: return
        val policy = VodPortraitDockPolicy
        val widthPx = policy.computeActionWidthPx(
            collapsedWidthPx = resources.getDimensionPixelSize(R.dimen.vod_portrait_dock_height),
            expandedWidthPx = resources.getDimensionPixelSize(R.dimen.vod_portrait_dock_actions_expanded_width),
            progress = portraitDockExpandState.progress,
        )
        val lp = actionsPill.layoutParams
        if (lp.width != widthPx) {
            lp.width = widthPx
            actionsPill.layoutParams = lp
        }
        val search = binding.mobileDockSearch ?: return
        val searchProgress = policy.clampDockProgress(portraitDockSearchProgress)
        search.alpha = policy.searchAlpha(searchProgress)
        search.translationX = policy.searchTranslationXPx(
            progress = searchProgress,
            maxTranslationPx = dp(policy.SEARCH_TRANSLATION_DP),
        ).toFloat()
        val searchScale = policy.searchScale(searchProgress)
        search.scaleX = searchScale
        search.scaleY = searchScale
        val interactive = policy.shouldSearchBeInteractive(
            isVodTarget = portraitDockExpandState.targetIsVod,
            progress = portraitDockExpandState.progress,
        )
        search.isClickable = interactive
        search.isFocusable = interactive
        search.isEnabled = interactive
        search.importantForAccessibility = if (interactive) {
            View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        } else {
            View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        if (!interactive && search.hasFocus()) {
            search.clearFocus()
        }
    }

    private fun cancelPortraitDockExpandAnimator() {
        val animator = portraitDockExpandAnimator
        portraitDockExpandAnimator = null
        animator?.cancel()
    }

    private fun cancelPortraitDockSearchAnimator() {
        val animator = portraitDockSearchAnimator
        portraitDockSearchAnimator = null
        animator?.cancel()
    }

    private fun cancelPortraitDockAnimations() {
        cancelPortraitDockExpandAnimator()
        cancelPortraitDockSearchAnimator()
    }

    /** 元数据配置变更后立即刷新首页点播入口显隐与分页状态，无需冷启 App。 */
    private fun refreshVodEntryState() {
        val visible = vodEntryVisible()
        if (!visible) {
            vodPaneController?.release()
            vodPaneController = null
            vodPageSlot?.removeAllViews()
            currentHomePage = PAGE_LIVE
            currentPagerProgress = 0f
        }
        setupVodEntry()
        setupHomePager(pagerPageToDefaultHomePage(currentHomePage))
        if (visible && vodPaneController != null) {
            vodPaneController?.refreshCurrentCategory(userInitiated = false)
        }
    }

    /** 双端共用的 VOD 入口门控：由元数据配置三态驱动（未配置隐藏，断网有缓存展示，无缓存可重试）。 */
    private fun vodEntryVisible(): Boolean =
        VodHostWiring.resolveEntryState(applicationContext, isOnline = true) !=
            VodDiscoveryEntryState.HIDDEN_UNCONFIGURED

    // ---------------- 内联实时搜索 ----------------

    private fun setupSearchActions() {
        binding.mobileSearch.setOnClickListener {
            if (shouldShowSearchEntry()) {
                startActivity(VodSearchActivity.createIntent(this))
            }
        }
        binding.btnSearchClear.setOnClickListener {
            binding.editSearch.setText("")
            binding.editSearch.requestFocus()
        }
        binding.btnSearchClose.setOnClickListener { closeSearchMode() }
        binding.editSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val next = s?.toString().orEmpty()
                if (next == searchQuery) return
                searchQuery = next
                binding.btnSearchClear.visibility = if (next.isNotEmpty()) View.VISIBLE else View.GONE
                applyFilter()
            }
        })
    }

    /**
     * 退出内联搜索。
     *
     * @param restoreFocusToSearchButton 关闭后是否把焦点还给顶栏「搜索」按钮。
     *   点「取消」/返回键时为 `true`（避免方向键用户丢失焦点）；
     *   点分类胶囊导致关闭时为 `false`（不能抢走用户刚点的分类项焦点）。
     */
    private fun closeSearchMode(restoreFocusToSearchButton: Boolean = true) {
        isSearchMode = false
        searchBackCallback.isEnabled = false
        searchQuery = ""
        binding.editSearch.setText("")
        binding.layoutSearchBar.visibility = View.GONE
        binding.layoutTopHeader.visibility = View.VISIBLE
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.editSearch.windowToken, 0)
        applyFilter()
        if (restoreFocusToSearchButton) {
            if (binding.mobileSearch.visibility == View.VISIBLE) {
                binding.mobileSearch.requestFocus()
            }
        }
    }

    // ---------------- 频道目录刷新（MGTV） ----------------

    private fun setReloadingState(reloading: Boolean) {
        binding.mobileRefresh.isEnabled = !reloading
        binding.mobileRefresh.alpha = if (reloading) 0.5f else 1f
        binding.mobileRefresh.contentDescription = getString(
            if (reloading) R.string.mobile_action_refreshing else R.string.mobile_action_refresh,
        )
    }

    /** 重新加载频道目录（CCTV + MGTV 分槽合并）；失败时保留旧列表。 */
    private fun reloadCatalogs(silent: Boolean = false) {
        if (catalogLoading) {
            if (!silent) toast(getString(R.string.mobile_refresh_busy))
            return
        }
        catalogLoading = true
        setReloadingState(true)
        app.compositeCatalogCoordinator.refresh {
            catalogLoading = false
            if (isFinishing || isDestroyed) return@refresh
            setReloadingState(false)
            categories = ChannelCategoryPolicy.merge(app.catalogStore.getAllCategories())
            applyCategories()
            app.loadingCopyRepository.refreshIfNeededAsync()
            if (!silent) {
                val total = categories.sumOf { it.channels.size }
                if (total > 0) {
                    toast(getString(R.string.mobile_refresh_remote, total))
                } else {
                    toast(getString(R.string.mobile_refresh_failed))
                }
            }
        }
    }

    private fun toast(message: String, longDuration: Boolean = false) {
        val duration = if (longDuration) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
        Toast.makeText(this, message, duration).show()
    }

    private fun isFloatingHeaderMode(): Boolean =
        navigationMode == MobileChannelList.NavigationMode.LEFT_RAIL

    // ---------------- 列表与网格 ----------------

    private fun setupList() {
        val wide = isFloatingHeaderMode()
        val heroHeightDp = MobileChannelList.homeHeroHeightDp(
            resources.configuration.screenHeightDp,
            wide,
        )
        channelAdapter = MobileChannelAdapter(
            rows = emptyList(),
            heroHeightDp = heroHeightDp,
            wideHero = isFloatingHeaderMode(),
            onHeroClick = { openHeroChannel() },
            onCategoryClick = ::selectCategory,
            onChannelClick = ::openChannel,
            lastPlayedChannelId = lastPlayedChannelId,
            favoriteChannelIds = favoriteIds,
            onChannelLongClick = ::toggleFavoriteChannel,
            onDpadUp = { position ->
                if (!binding.rvChannels.canScrollVertically(-1) &&
                    MobileChannelList.isInTopGridRow(currentRows, position, currentSpanCount)
                ) {
                    showTopHeader(animate = true)
                    focusCategoryRail()
                    true
                } else {
                    false
                }
            },
        )
        binding.rvChannels.adapter = channelAdapter
        binding.rvChannels.itemAnimator = null
        binding.rvChannels.addItemDecoration(GridSpacingDecoration { safeLeftPx to safeRightPx })
        setGridLayoutManager(currentSpanCount)
        binding.rvChannels.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (isSearchMode && newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.hideSoftInputFromWindow(binding.editSearch.windowToken, 0)
                }
            }
        })
        binding.rvChannels.addOnScrollListener(headerHideOnScrollListener())
        binding.rvChannels.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                ambientScrollY = maxOf(0, recyclerView.computeVerticalScrollOffset())
                applyAmbientScrollTransform()
            }
        })
        binding.layoutTopHeaderContainer.post {
            // 顶栏容器与顶部安全区留白一起位移；Hero 内容区与影视目录页同步避开顶栏。
            headerHeightPx = maxOf(
                binding.layoutTopHeaderContainer.height,
                binding.layoutTopHeader.height,
            )
            syncLiveListPadding()
            syncAdapterContentInsets()
            syncVodPaneInsets()
            syncHiddenHeaderPositionIfNeeded()
        }
        binding.layoutTopHeaderContainer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val measured = maxOf(
                binding.layoutTopHeaderContainer.height,
                binding.layoutTopHeader.height,
            )
            if (measured > 0 && measured != headerHeightPx) {
                headerHeightPx = measured
                syncLiveListPadding()
                syncAdapterContentInsets()
                syncVodPaneInsets()
                syncHiddenHeaderPositionIfNeeded()
            }
        }
        applyGridSpanCount()

        binding.rvChannels.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            binding.rvChannels.post { applyGridSpanCount() }
        }

    }

    /** D-Pad 从首排卡片向上时把焦点交给滚动流内的分类胶囊行。 */
    private fun focusCategoryRail() {
        if (isLandscapeLiveHeader()) {
            binding.hsvHomeLiveSubtabs.requestFocus()
            return
        }
        binding.rvChannels.scrollToPosition(CATEGORY_RAIL_POSITION)
        binding.rvChannels.post {
            ((binding.rvChannels.layoutManager as? LinearLayoutManager)
                ?.findViewByPosition(CATEGORY_RAIL_POSITION)
                ?.findViewById<RecyclerView>(R.id.rv_categories))
                ?.requestFocus()
        }
    }

    private fun openHeroChannel() {
        val hero = MobileChannelList.resolveHomeHero(
            categories = categories,
            selectedCategoryId = selectedCategoryId,
            favoriteIds = favoriteIds,
            lastPlayedChannelId = lastPlayedChannelId,
        ) ?: return
        openChannel(hero.targetChannel)
    }

    /** 根层氛围背板：跟随当前 Hero 频道切换渐变与尾帧，切台返回时做 280ms Crossfade。 */
    private fun refreshAmbientBackdrop() {
        if (!::ambientBackdrop.isInitialized) return
        ambientFrameJob?.cancel()
        val hero = currentRows.firstOrNull { it is MobileRow.HomeHeroRow }
            ?.let { (it as MobileRow.HomeHeroRow).hero }
        if (hero == null) {
            ambientBackdrop.setGradientBackground(
                GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(
                        paletteFor("", "", "").startColorArgb,
                        paletteFor("", "", "").endColorArgb,
                    ),
                ),
            )
            ambientBackdrop.clearFrame()
            return
        }
        val palette = paletteFor(hero.targetChannel.id, hero.targetChannel.name, hero.categoryName)
        ambientBackdrop.setGradientBackground(
            GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(palette.startColorArgb, palette.endColorArgb),
            ),
        )
        val channelId = hero.targetChannel.id
        ambientFrameJob = lifecycleScope.launch {
            val bitmap = heroFrameCache.loadAmbient(channelId)
            if (!isActive) return@launch
            ambientBackdrop.setFrameBitmap(bitmap)
        }
    }

    private fun applyAmbientScrollTransform() {
        if (!::ambientBackdrop.isInitialized) return
        val density = resources.displayMetrics.density
        val heroHeightPx = (MobileChannelList.homeHeroHeightDp(
            resources.configuration.screenHeightDp,
            isFloatingHeaderMode(),
        ) * density).roundToInt()
        val firstFoldPx = heroHeightPx + (resources.displayMetrics.heightPixels * 0.35f).roundToInt()
        val transform = HomeAmbientScrollPolicy.transform(
            scrollY = ambientScrollY,
            heroHeightPx = heroHeightPx,
            firstFoldPx = firstFoldPx,
        )
        val pagerLiveFactor = (1f - currentPagerProgress).coerceIn(0f, 1f)
        if (transform == null) {
            ambientBackdrop.applyTransform(0, pagerLiveFactor)
        } else {
            ambientBackdrop.applyTransform(transform.translationY, transform.alpha * pagerLiveFactor)
        }
    }

    private fun applyGridSpanCount() {
        val widthPx = binding.rvChannels.width
        if (widthPx <= 0) return
        val density = resources.displayMetrics.density
        val availableWidthPx = widthPx - safeLeftPx - safeRightPx
        val widthDp = MobileChannelList.pxToDp(availableWidthPx, density)
        val spanCount = MobileChannelList.homeGridSpanCount(widthDp)
        val current = (binding.rvChannels.layoutManager as? GridLayoutManager)?.spanCount
        if (current == spanCount) return

        setGridLayoutManager(spanCount)
    }

    private fun setGridLayoutManager(spanCount: Int) {
        // 换 LayoutManager 会丢掉 RecyclerView 的滚动锚点（旋转/分屏改变列数时尤其明显）：
        // 先记录当前首个可见项与偏移，装好新管理器后立刻回到同一位置。
        val oldLayoutManager = binding.rvChannels.layoutManager as? LinearLayoutManager
        // 适配器还没数据时先不消费待恢复锚点：空表布局会把 LinearLayoutManager 的 pending position 清掉
        val savedPosition = pendingScrollPosition
            .takeIf { it != RecyclerView.NO_POSITION && channelAdapter.itemCount > 0 }
        val anchorPosition = savedPosition
            ?: oldLayoutManager?.findFirstVisibleItemPosition()?.takeIf { it != RecyclerView.NO_POSITION }
        val anchorOffset = if (savedPosition != null) {
            pendingScrollOffset
        } else {
            anchorPosition?.let { oldLayoutManager?.findViewByPosition(it)?.top } ?: 0
        }

        currentSpanCount = spanCount
        val layoutManager = GridLayoutManager(this, spanCount)
        layoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                val viewType = channelAdapter.getItemViewType(position)
                return when (viewType) {
                    MobileChannelAdapter.TYPE_HOME_HERO,
                    MobileChannelAdapter.TYPE_CATEGORY_RAIL,
                    MobileChannelAdapter.TYPE_HEADER,
                    -> spanCount

                    else -> 1
                }
            }
        }
        binding.rvChannels.layoutManager = layoutManager
        if (anchorPosition != null) {
            layoutManager.scrollToPositionWithOffset(anchorPosition, anchorOffset)
        }
        if (savedPosition != null) {
            pendingScrollPosition = RecyclerView.NO_POSITION
            pendingScrollOffset = 0
        }
    }

    /**
     * 旋转 / 分屏重建后恢复频道网格的滚动位置。
     *
     * 必须等适配器有数据后再调用：空表时的布局会清掉 `LinearLayoutManager` 的待滚动位置。
     */
    private fun restorePendingScrollIfNeeded() {
        if (pendingScrollPosition == RecyclerView.NO_POSITION) return
        if (channelAdapter.itemCount == 0) return
        val layoutManager = binding.rvChannels.layoutManager as? LinearLayoutManager
        layoutManager?.scrollToPositionWithOffset(pendingScrollPosition, pendingScrollOffset)
        pendingScrollPosition = RecyclerView.NO_POSITION
        pendingScrollOffset = 0
    }

    private fun headerHideOnScrollListener() = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
            if (currentHomePage != PAGE_LIVE || isSearchMode || headerHeightPx <= 0) return
            if (dy != 0) updateHeaderScrollVelocity(dy)
            val result = HeaderAutoHidePolicy.onScroll(
                accumulatedDy = accumulatedDy,
                dy = dy,
                headerHidden = headerHidden,
                thresholdPx = HEADER_HIDE_THRESHOLD_PX,
            )
            accumulatedDy = result.accumulatedDy
            when (result.action) {
                HeaderAutoHidePolicy.Action.HIDE ->
                    if (canScroll()) {
                        hideTopHeader(velocityY = -headerScrollVelocityPxPerSec)
                    } else {
                        accumulatedDy = 0
                    }

                HeaderAutoHidePolicy.Action.SHOW ->
                    showTopHeader(animate = true, velocityY = -headerScrollVelocityPxPerSec)

                HeaderAutoHidePolicy.Action.NONE -> {
                    // 已经滚到顶部时无条件展开，避免"停在顶部但顶栏还在屏幕外"
                    if (!recyclerView.canScrollVertically(-1)) {
                        accumulatedDy = 0
                        if (headerHidden) {
                            showTopHeader(animate = true, velocityY = -headerScrollVelocityPxPerSec)
                        }
                    }
                }
            }
        }
    }

    private fun canScroll(): Boolean = binding.rvChannels.canScrollVertically(1)

    private fun updateHeaderScrollVelocity(dy: Int) {
        val now = SystemClock.uptimeMillis()
        val elapsedMs = now - lastHeaderScrollTimeMs
        lastHeaderScrollTimeMs = now
        if (elapsedMs in 1..100) {
            headerScrollVelocityPxPerSec =
                (dy * 1000f / elapsedMs).coerceIn(-12_000f, 12_000f)
        }
    }

    private fun hideTopHeader(velocityY: Float = 0f) {
        if (isSearchMode || headerHidden || headerHeightPx <= 0) return
        headerHidden = true
        // 顶栏与下缘渐变遮罩在同一个垂直容器里，整体上移即可同时隐藏，避免遮罩单独留在屏幕上。
        headerSpring?.cancel()
        headerSpring = SpringMotionHelper.springTranslationY(
            binding.layoutTopHeaderContainer,
            -headerHeightPx.toFloat(),
            velocityY,
        )
        setVodPaneHeaderCollapsed(
            collapsed = true,
            collapseOffsetPx = collapsedHeaderOffsetPx(),
            animate = true,
        )
    }

    /**
     * 手机端影视极简文字顶栏始终悬浮在列表之上，仅竖屏 Dock 模式（外置顶栏已整体隐藏）时
     * 跳过外层顶栏收起联动，避免把整页内容错误上移。
     */
    private fun setVodPaneHeaderCollapsed(collapsed: Boolean, collapseOffsetPx: Int, animate: Boolean) {
        if (isPortraitDockActive()) return
        vodPaneController?.setHeaderCollapsed(collapsed, collapseOffsetPx, animate)
    }

    private fun collapsedHeaderOffsetPx(): Int =
        if (isPortraitFlushTop()) {
            (headerHeightPx - flushTopPaddingPx()).coerceAtLeast(0)
        } else {
            (headerHeightPx - safeTopPx).coerceAtLeast(0)
        }

    /** 顶栏高度动态变化时，已隐藏状态需同步复位位移，避免残留错位。 */
    private fun syncHiddenHeaderPositionIfNeeded() {
        if (!headerHidden || headerHeightPx <= 0) return
        headerSpring?.cancel()
        binding.layoutTopHeaderContainer.translationY = -headerHeightPx.toFloat()
        setVodPaneHeaderCollapsed(
            collapsed = true,
            collapseOffsetPx = collapsedHeaderOffsetPx(),
            animate = false,
        )
    }

    private fun showTopHeader(animate: Boolean, velocityY: Float = 0f) {
        if (headerHeightPx <= 0) return
        headerHidden = false
        accumulatedDy = 0
        headerSpring?.cancel()
        if (animate) {
            headerSpring = SpringMotionHelper.springTranslationY(
                binding.layoutTopHeaderContainer,
                0f,
                velocityY,
            )
            setVodPaneHeaderCollapsed(collapsed = false, collapseOffsetPx = 0, animate = true)
        } else {
            headerSpring = null
            binding.layoutTopHeaderContainer.translationY = 0f
            setVodPaneHeaderCollapsed(collapsed = false, collapseOffsetPx = 0, animate = false)
        }
    }

    private inner class GridSpacingDecoration(
        private val horizontalInsets: () -> Pair<Int, Int>,
    ) : RecyclerView.ItemDecoration() {
        private val contentEdge =
            resources.getDimensionPixelSize(R.dimen.mobile_home_grid_content_edge)

        override fun getItemOffsets(
            outRect: Rect,
            view: View,
            parent: RecyclerView,
            state: RecyclerView.State,
        ) {
            val (safeLeft, safeRight) = horizontalInsets()
            val gapDp = MobileChannelList.homeGridSpacingDp(
                MobileChannelList.pxToDp(
                    parent.width - safeLeft - safeRight,
                    resources.displayMetrics.density,
                ),
            )
            val halfGap = (gapDp * resources.displayMetrics.density / 2f).roundToInt()
            val params = view.layoutParams as? GridLayoutManager.LayoutParams
            val position = parent.getChildAdapterPosition(view)
            val viewType = if (position != RecyclerView.NO_POSITION && position < channelAdapter.itemCount) {
                channelAdapter.getItemViewType(position)
            } else {
                -1
            }
            // Hero 与分类条自身管理精确语义间距，不叠加额外网格 halfGap；
            // 其余全宽行（如分类标题）保留垂直 halfGap。
            if (viewType == MobileChannelAdapter.TYPE_HOME_HERO ||
                viewType == MobileChannelAdapter.TYPE_CATEGORY_RAIL
            ) {
                outRect.set(0, 0, 0, 0)
                return
            }
            if (params == null || params.spanSize >= currentSpanCount) {
                outRect.set(0, halfGap, 0, halfGap)
                return
            }
            val leftEdge = safeLeft + contentEdge
            val rightEdge = safeRight + contentEdge
            val (left, right) = MobileChannelList.homeGridColumnInsets(
                spanIndex = params.spanIndex,
                spanCount = currentSpanCount,
                leftEdge = leftEdge,
                rightEdge = rightEdge,
                gap = halfGap * 2,
            )
            // 首排卡片紧贴 48dp 分类胶囊（内含 7dp 底部触控余白），顶部取 4dp 让视觉间距落在 11dp（10–12dp 目标区间）。
            val isFirstRowBelowRail = position != RecyclerView.NO_POSITION &&
                currentRows.any { it is MobileRow.CategoryRailRow } &&
                MobileChannelList.isInTopGridRow(currentRows, position, currentSpanCount)
            val topOffset = if (isFirstRowBelowRail) dp(4) else halfGap
            outRect.set(left, topOffset, right, halfGap)
        }
    }

    private fun loadChannels() {
        categories = ChannelCategoryPolicy.merge(app.catalogStore.getAllCategories())
        val needsLoad = categories.isEmpty() && !catalogLoading
        if (needsLoad) {
            catalogLoading = true
            setReloadingState(true)
        }
        applyCategories()
        if (needsLoad) {
            app.compositeCatalogCoordinator.refresh {
                catalogLoading = false
                if (isFinishing || isDestroyed) return@refresh
                setReloadingState(false)
                categories = ChannelCategoryPolicy.merge(app.catalogStore.getAllCategories())
                applyCategories()
            }
        }
    }

    private fun applyCategories() {
        displayCategories = MobileChannelList.prependFavoritesCategory(categories, favoriteIds)
        selectedCategoryId = MobileChannelList.resolveHomeCategorySelection(categories, selectedCategoryId)
        applyFilter()
    }

    private fun selectCategory(categoryId: String?) {
        selectedCategoryId = categoryId
        if (isSearchMode) {
            // 用户主动点了分类：焦点跟随分类项，不要把焦点抢回搜索按钮
            closeSearchMode(restoreFocusToSearchButton = false)
        }
        applyFilter()
        resetAmbientScrollState()
        showTopHeader(animate = true)
        binding.rvChannels.smoothScrollToPosition(0)
    }

    private fun applyFilter() {
        val trimmedQuery = searchQuery.trim()
        val channelRows = if (isSearchMode && trimmedQuery.isNotEmpty()) {
            MobileChannelList.searchRows(categories, trimmedQuery)
        } else {
            // Phase 3A：首页统一平铺频道砖墙（全部 / 收藏 / 指定大类）
            MobileChannelList.buildWallRows(categories, favoriteIds, selectedCategoryId)
        }
        // 搜索态只展示结果；常态首页由 Hero + 分类胶囊 + 频道砖共用一个滚动流。
        val rows = if (isSearchMode && trimmedQuery.isNotEmpty()) {
            channelRows
        } else {
            MobileChannelList.buildHomeRows(
                categories = categories,
                favoriteIds = favoriteIds,
                selectedCategoryId = selectedCategoryId,
                lastPlayedChannelId = lastPlayedChannelId,
                wide = isFloatingHeaderMode(),
                currentProgramOf = ::resolveHeroCurrentProgram,
                includeCategoryRail = !isLandscapeLiveHeader(),
            )
        }
        currentRows = rows

        if (rows.isEmpty()) {
            binding.rvChannels.visibility = View.GONE
            val showLoading = !isSearchMode && catalogLoading && categories.isEmpty()
            binding.loadingView.visibility = if (showLoading) View.VISIBLE else View.GONE
            binding.emptyContainer.visibility = if (showLoading) View.GONE else View.VISIBLE
            val isSearchEmpty = isSearchMode && trimmedQuery.isNotEmpty()
            val isFavoritesEmpty =
                selectedCategoryId == MobileChannelList.FAVORITE_CATEGORY_ID && categories.isNotEmpty()
            binding.emptyView.text = when {
                isSearchEmpty -> getString(R.string.mobile_search_empty, trimmedQuery)
                isFavoritesEmpty -> getString(R.string.mobile_favorites_empty)
                else -> getString(R.string.mobile_empty_channels)
            }
            binding.btnEmptyRetry.visibility =
                if (!showLoading && !isSearchEmpty && !isFavoritesEmpty) View.VISIBLE else View.GONE
            showTopHeader(animate = false)
            return
        }

        binding.loadingView.visibility = View.GONE
        binding.emptyContainer.visibility = View.GONE
        binding.rvChannels.visibility = View.VISIBLE
        channelAdapter.updateRows(rows)
        refreshAmbientBackdrop()
        binding.rvChannels.post {
            if (!canScroll()) showTopHeader(animate = true)
        }
    }

    private fun resetAmbientScrollState() {
        ambientScrollY = 0
        applyAmbientScrollTransform()
    }

    /** 只读内存 EPG 当前节目，不触发刷新或网络请求；无缓存时 Hero 副标题回落到频道分类。 */
    private fun resolveHeroCurrentProgram(channel: Channel): String? {
        val epgId = channel.epgId.trim()
        if (epgId.isEmpty() || epgId == CctvEpgRepository.SKIP_EPG_ID) return null
        val resolution = app.cctvEpgRepository.resolveNow(epgId)
        return (resolution as? CctvEpgResolution.Playing)?.program?.title?.trim().takeUnless { it.isNullOrEmpty() }
    }

    private fun toggleFavoriteChannel(channel: Channel) {
        val nowFavorite = PlayerUiPreferences.toggleFavoriteChannel(this, channel.id)
        favoriteIds = PlayerUiPreferences.getFavoriteChannelIds(this)
        channelAdapter.setFavoriteChannelIds(favoriteIds)
        applyCategories()
        toast(
            getString(
                if (nowFavorite) R.string.mobile_favorite_added else R.string.mobile_favorite_removed,
                channel.name,
            ),
        )
    }

    private fun openChannel(channel: Channel) {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (nowMs - lastOpenChannelElapsedMs < 500L) return
        lastOpenChannelElapsedMs = nowMs
        // Debug 单次强制 WebView：仅对受支持的 cctv 频道消费一次性标记；
        // 若当前频道不是 cctv，标记留给下一次切台，避免被无效消费。
        val forcedWebView = CctvWebChannel.isSupported(channel.id) &&
            (application as? LiveTvApplication)?.perfDebugBridge?.consumeForceWebView() == true
        if (forcedWebView || RoutingStreamResolver.isCctvWebViewFallback(channel.id)) {
            // cctv4k 当前因原生 wasm 解密 trap 回退 WebView；cctv8k 等无原生解析能力的 cctv 频道同样走兜底；
            // Debug 强制标记下，原生可播的 cctv 频道本次也走 WebView。
            PlayerTransitionHelper.dismissOtherEngineBeforeLaunch(CctvWebPlayerActivity::class.java)
            startActivity(
                Intent(this, CctvWebPlayerActivity::class.java)
                    .putExtra(CctvWebPlayerActivity.EXTRA_CHANNEL_ID, channel.id),
            )
            return
        }
        val isDynamicSource = RoutingStreamResolver.isDynamicChannel(channel.id)
        if (channel.streamUrl.isEmpty() && !isDynamicSource) {
            toast(getString(R.string.channel_no_stream_url, channel.name))
            return
        }
        rememberLastPlayed(channel.id)
        PlayerTransitionHelper.dismissOtherEngineBeforeLaunch(MobileNativePlayerActivity::class.java)
        startActivity(
            Intent(this, MobileNativePlayerActivity::class.java)
                .putExtra(NativePlayerHostActivity.EXTRA_CHANNEL_ID, channel.id)
                .putExtra(NativePlayerHostActivity.EXTRA_CHANNEL_NAME, channel.name)
                .putExtra(NativePlayerHostActivity.EXTRA_STREAM_URL, channel.streamUrl),
        )
    }

    private fun rememberLastPlayed(channelId: String) {
        lastPlayedChannelId = channelId
        channelAdapter.setLastPlayedChannelId(channelId)
        PlayerUiPreferences.setLastPlayedChannelId(this, channelId)
        applyFilter()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
