package com.livetv.android.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.leanback.app.BrowseSupportFragment
import androidx.lifecycle.lifecycleScope
import androidx.leanback.widget.ArrayObjectAdapter
import androidx.leanback.widget.FocusHighlight
import androidx.leanback.widget.HeaderItem
import androidx.leanback.widget.ImageCardView
import androidx.leanback.widget.ListRow
import androidx.leanback.widget.ListRowPresenter
import androidx.leanback.widget.OnItemViewClickedListener
import androidx.leanback.widget.OnItemViewSelectedListener
import androidx.leanback.widget.Presenter
import androidx.leanback.widget.Row
import androidx.leanback.widget.RowHeaderPresenter
import androidx.leanback.widget.RowPresenter
import androidx.leanback.widget.SinglePresenterSelector
import com.livetv.android.BuildConfig
import com.livetv.android.LiveTvApplication
import com.livetv.android.R
import com.livetv.android.data.update.AppUpdateManifest
import com.livetv.android.domain.model.Channel
import com.livetv.android.data.vod.VodDiscoveryEntryState
import com.livetv.android.ui.vod.VodCatalogActivity
import com.livetv.android.ui.vod.VodHostWiring
import com.livetv.android.ui.vod.VodMetadataSettingsDialog
import com.livetv.android.ui.mobile.MobileChannelList
import com.livetv.android.ui.shared.PlayerUiPreferences
import com.livetv.android.ui.shared.update.AppUpdateFlowController
import com.livetv.android.ui.shared.update.AppUpdateInstallGateway
import com.livetv.android.ui.shared.update.AppUpdateInstallResult
import com.livetv.android.ui.shared.update.AppUpdateToast
import com.livetv.android.ui.player.NativePlayerHostActivity
import com.livetv.android.ui.tv.TvPlayerActivity
import com.livetv.android.ui.tv.TvUpdateDialog
import com.livetv.android.util.ApkInstaller
import com.livetv.android.util.FocusRestorePolicy
import com.livetv.android.util.TvChannelRouteAction
import com.livetv.android.util.TvChannelRoutePolicy
import java.io.File
import kotlin.math.roundToInt

class MainBrowseFragment : BrowseSupportFragment() {

    private val app: LiveTvApplication
        get() = requireActivity().application as LiveTvApplication

    private var catalogLoading = false

    /** 当前焦点行的标识（分类名 / 「设置与订阅」行名），刷新后用它恢复焦点。 */
    private var selectedRowKey: String? = null

    /** 当前焦点项的标识（频道 id / 设置动作），用于恢复行内位置。 */
    private var selectedItemKey: String? = null

    /** 本轮列表里所有承载「刷新」动作卡片的分组，用于刷新期间更新副标题。 */
    private val refreshActionAdapters = mutableListOf<ArrayObjectAdapter>()
    private val channelCardPresenters = mutableListOf<ChannelCardPresenter>()
    private var lastKnownFavorites: Set<String> = emptySet()
    private var lastKnownLastPlayedChannelId: String? = null
    private var tvUpdateDialog: TvUpdateDialog? = null
    private var categoryHeaderPresenter: TvCategoryHeaderPresenter? = null

    private val installPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        updateFlow.onHostResumed()
    }

    private val updateFlow: AppUpdateFlowController by lazy {
        AppUpdateFlowController(
            coordinator = app.appUpdateCoordinator,
            currentVersionName = BuildConfig.VERSION_NAME,
            installGateway = object : AppUpdateInstallGateway {
                override fun resolvePendingApk(path: String?): File? =
                    context?.let { ApkInstaller.resolvePendingApkInUpdatesDir(it, path) }

                override fun canRequestPackageInstalls(): Boolean =
                    context?.let { ApkInstaller.canRequestPackageInstalls(it) } == true

                override fun installApk(apkFile: File): Boolean =
                    context?.let { ApkInstaller.installApk(it, apkFile) } == true

                override fun installOrRequestPermission(apkFile: File): AppUpdateInstallResult {
                    val ctx = context ?: return AppUpdateInstallResult.FAILED
                    return when (ApkInstaller.installOrRequestPermission(
                        context = ctx,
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
                }
            },
            showDialog = { manifest, onInstallReady, _ ->
                showTvUpdateDialog(manifest, onInstallReady)
            },
            dismissDialog = {
                tvUpdateDialog?.dismiss()
                tvUpdateDialog = null
            },
            showToast = { event -> showUpdateToast(event) },
            isHostAlive = { isAdded && view != null },
            renderDialogState = { state -> tvUpdateDialog?.renderState(state) },
            showSignatureMismatch = { tvUpdateDialog?.renderSignatureMismatch() },
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        updateFlow.restorePendingInstall(savedInstanceState?.getString(KEY_PENDING_INSTALL_APK_PATH))
        updateFlow.attach(lifecycleScope)
        setupUi()
        loadRows(preserveFocus = false)
        setupEventListeners()
        if (app.catalogStore.isEmpty()) {
            reloadCatalogs(preserveFocus = false)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_PENDING_INSTALL_APK_PATH, updateFlow.pendingInstallApkPath())
    }

    override fun onResume() {
        super.onResume()
        val currentFavorites = context?.let { PlayerUiPreferences.getFavoriteChannelIds(it) }.orEmpty()
        val currentLastPlayed = context?.let { PlayerUiPreferences.getLastPlayedChannelId(it) }
        if (currentFavorites != lastKnownFavorites) {
            loadRows(preserveFocus = true)
        } else if (currentLastPlayed != lastKnownLastPlayedChannelId) {
            refreshLastPlayedCards(currentLastPlayed)
        }
        updateFlow.onHostResumed()
        view?.post { updateFlow.checkAutoIfNeeded() }
    }

    private fun setupUi() {
        title = getString(R.string.browse_title)
        headersState = HEADERS_ENABLED
        isHeadersTransitionOnBackEnabled = true
        // TV 首页画布走中立 Token；左轨背景与搜索 orb 由中性 header presenter / theme 决定。
        brandColor = ContextCompat.getColor(requireContext(), R.color.tv_canvas)
        categoryHeaderPresenter = TvCategoryHeaderPresenter(requireContext()) { selectedRowKey }.also {
            setHeaderPresenterSelector(SinglePresenterSelector(it))
        }
    }

    private fun loadRows(preserveFocus: Boolean) {
        val previousSelectedRow = if (preserveFocus) selectedPosition else -1
        val previousRowKey = if (preserveFocus) selectedRowKey else null
        val previousItemKey = if (preserveFocus) selectedItemKey else null
        refreshActionAdapters.clear()
        channelCardPresenters.clear()

        val listRowPresenter = object : ListRowPresenter(FocusHighlight.ZOOM_FACTOR_NONE) {
            override fun initializeRowViewHolder(holder: RowPresenter.ViewHolder) {
                super.initializeRowViewHolder(holder)
                val rowHolder = holder as? ListRowPresenter.ViewHolder ?: return
                rowHolder.gridView.clipChildren = false
                rowHolder.gridView.clipToPadding = false
                (rowHolder.view as? ViewGroup)?.let { container ->
                    container.clipChildren = false
                    container.clipToPadding = false
                }
            }
        }.apply {
            shadowEnabled = false
        }
        val rowsAdapter = ArrayObjectAdapter(listRowPresenter)
        val baseCategories = app.catalogStore.getAllCategories().filter { it.channels.isNotEmpty() }
        val favoriteIds = context?.let { PlayerUiPreferences.getFavoriteChannelIds(it) }.orEmpty()
        lastKnownFavorites = favoriteIds
        val lastPlayedChannelId = context?.let { PlayerUiPreferences.getLastPlayedChannelId(it) }
        lastKnownLastPlayedChannelId = lastPlayedChannelId
        val categories = MobileChannelList.prependFavoritesCategory(baseCategories, favoriteIds)

        if (categories.isEmpty()) {
            val emptyAdapter = ArrayObjectAdapter(TvActionCardPresenter()).apply {
                val idleSubtitle = getString(R.string.tv_empty_channels_desc)
                add(
                    TvActionItem(
                        action = TvAction.REFRESH,
                        title = getString(R.string.tv_empty_channels),
                        subtitle = if (catalogLoading) getString(R.string.tv_action_refreshing) else idleSubtitle,
                        idleSubtitle = idleSubtitle,
                    ),
                )
            }
            refreshActionAdapters += emptyAdapter
            rowsAdapter.add(ListRow(HeaderItem(getString(R.string.browse_title)), emptyAdapter))
        } else {
            categories.forEach { category ->
                val presenter = ChannelCardPresenter(category.name, lastPlayedChannelId)
                channelCardPresenters += presenter
                val channelAdapter = ArrayObjectAdapter(presenter).apply {
                    addAll(0, category.channels)
                }
                rowsAdapter.add(ListRow(HeaderItem(category.name), channelAdapter))
            }

            // TV 端遥控器可达的「重新加载频道」入口（纯 D-Pad + OK，无需触屏）
            val settingsAdapter = ArrayObjectAdapter(TvActionCardPresenter()).apply {
                add(
                    TvActionItem(
                        action = TvAction.REFRESH,
                        title = getString(R.string.tv_action_refresh),
                        subtitle = refreshActionSubtitle(),
                        idleSubtitle = getString(R.string.tv_action_refresh_desc),
                    ),
                )
                add(
                    TvActionItem(
                        action = TvAction.CHECK_UPDATE,
                        title = getString(R.string.tv_action_check_update),
                        subtitle = getString(R.string.tv_action_check_update_desc, BuildConfig.VERSION_NAME),
                    ),
                )
                add(
                    TvActionItem(
                        action = TvAction.AUTO_CHECK_UPDATE,
                        title = getString(R.string.tv_action_auto_check_update),
                        subtitle = autoCheckUpdateSubtitle(),
                    ),
                )
                add(
                    TvActionItem(
                        action = TvAction.VOD_SETTINGS,
                        title = getString(R.string.vod_settings_title),
                        subtitle = getString(R.string.vod_settings_desc),
                    ),
                )
                if (vodEntryVisible()) {
                    add(
                        TvActionItem(
                            action = TvAction.VOD,
                            title = getString(R.string.vod_entry_title),
                            subtitle = getString(R.string.vod_entry_desc),
                        ),
                    )
                }
            }
            refreshActionAdapters += settingsAdapter
            rowsAdapter.add(ListRow(HeaderItem(getString(R.string.tv_row_settings)), settingsAdapter))
        }

        adapter = rowsAdapter
        categoryHeaderPresenter?.setSelectedHeader(selectedRowKey)

        // 遵循 TV-INTERACTION.md §2.2：先按行标识恢复，再按行号兜底，最后才落回首行
        restoreFocus(
            previousRowKey = previousRowKey,
            previousItemKey = previousItemKey,
            fallbackRow = previousSelectedRow,
            rowCount = rowsAdapter.size(),
        )
    }

    /** 刷新卡片副标题：刷新中给出可见的加载态文案，结束后恢复说明文字。 */
    private fun refreshActionSubtitle(): String = getString(
        if (catalogLoading) R.string.tv_action_refreshing else R.string.tv_action_refresh_desc,
    )

    /**
     * TV 影视点播入口门控：由元数据配置三态驱动（未配置隐藏，断网有缓存展示，无缓存可重试）。
     */
    private fun vodEntryVisible(): Boolean =
        VodHostWiring.resolveEntryState(requireContext(), isOnline = true) !=
            VodDiscoveryEntryState.HIDDEN_UNCONFIGURED

    /**
     * 上次播放频道变化时只更新受影响卡片，不重建整棵 rowsAdapter。
     *
     * 收藏行与普通分类行可能同时出现同一频道，遍历全部已有行覆盖重复项；
     * 仅对旧/新频道所在位置触发重绑，已获焦卡片在 onBind 中按 card.isFocused 恢复白框与缩放。
     */
    private fun refreshLastPlayedCards(newLastPlayedId: String?) {
        val oldLastPlayedId = lastKnownLastPlayedChannelId
        if (oldLastPlayedId == newLastPlayedId) return
        lastKnownLastPlayedChannelId = newLastPlayedId
        channelCardPresenters.forEach { it.updateLastPlayedChannelId(newLastPlayedId) }
        val rowsAdapter = adapter as? ArrayObjectAdapter ?: return
        for (rowIndex in 0 until rowsAdapter.size()) {
            val rowAdapter = (rowsAdapter.get(rowIndex) as? ListRow)?.adapter as? ArrayObjectAdapter ?: continue
            for (itemIndex in 0 until rowAdapter.size()) {
                val channel = rowAdapter.get(itemIndex) as? Channel ?: continue
                if (channel.id == oldLastPlayedId || channel.id == newLastPlayedId) {
                    rowAdapter.notifyArrayItemRangeChanged(itemIndex, 1)
                }
            }
        }
    }

    private fun updateRefreshActionCards() {
        val busySubtitle = getString(R.string.tv_action_refreshing)
        refreshActionAdapters.forEach { rowAdapter ->
            for (index in 0 until rowAdapter.size()) {
                val item = rowAdapter.get(index) as? TvActionItem ?: continue
                if (item.action != TvAction.REFRESH) continue
                val target = if (catalogLoading) busySubtitle else item.idleSubtitle
                if (item.subtitle != target) {
                    rowAdapter.replace(index, item.copy(subtitle = target))
                }
            }
        }
    }

    /**
     * 刷新 / 目录变化后恢复焦点。
     *
     * 优先按**行标识**（分类名 / 「设置与订阅」）找回原来的行，因为分类增删会让行号整体偏移；
     * 标识找不到时退回原来的行号（有界），再不行就交给 Leanback 默认落回首行。
     * 行标识恢复成功且行内条目仍在时，再把行内焦点恢复到原来的频道/动作卡片上。
     */
    private fun restoreFocus(
        previousRowKey: String?,
        previousItemKey: String?,
        fallbackRow: Int,
        rowCount: Int,
    ) {
        if (rowCount <= 0) return
        val rowKeys = (0 until rowCount).map { rowHeaderName(it) }
        val target = FocusRestorePolicy.resolveRowIndex(rowKeys, previousRowKey, fallbackRow) ?: return
        selectedPosition = target
        val restoredByKey = previousRowKey != null && rowKeys.getOrNull(target) == previousRowKey
        if (restoredByKey && previousItemKey != null) {
            restoreChildSelection(target, previousItemKey)
        }
    }

    private fun rowHeaderName(index: Int): String? =
        ((adapter as? ArrayObjectAdapter)?.get(index) as? ListRow)
            ?.headerItem
            ?.name
            ?.toString()

    private fun restoreChildSelection(rowIndex: Int, itemKey: String) {
        val rowsAdapter = adapter as? ArrayObjectAdapter ?: return
        val row = rowsAdapter.get(rowIndex) as? ListRow ?: return
        val rowAdapter = row.adapter as? ArrayObjectAdapter ?: return
        val itemIndex = (0 until rowAdapter.size()).firstOrNull { position ->
            itemKeyFor(rowAdapter.get(position)) == itemKey
        } ?: return
        if (!isAdded || view == null) return
        val rowsFragment = getRowsSupportFragment()
        rowsFragment.view?.post {
            if (!isAdded) return@post
            val currentRowCount = adapter?.size() ?: 0
            if (rowIndex >= currentRowCount) return@post
            val holder = rowsFragment.getRowViewHolder(rowIndex) as? ListRowPresenter.ViewHolder
                ?: return@post
            val gridItemCount = holder.gridView.adapter?.itemCount ?: 0
            if (itemIndex in 0 until gridItemCount) {
                holder.gridView.setSelectedPosition(itemIndex)
            }
        }
    }

    private fun itemKeyFor(item: Any?): String? = when (item) {
        is Channel -> "channel:${item.id}"
        is TvActionItem -> "action:${item.action.name}"
        else -> null
    }

    private fun setupEventListeners() {
        // 记录焦点所在的行标识与行内条目标识，供刷新后按标识恢复（TV-INTERACTION.md §2.2）
        onItemViewSelectedListener = OnItemViewSelectedListener { _, item, _, row ->
            val headerName = (row as? ListRow)?.headerItem?.name?.toString()
            if (headerName != null) {
                selectedRowKey = headerName
                selectedItemKey = itemKeyFor(item)
                categoryHeaderPresenter?.setSelectedHeader(headerName)
            }
        }
        onItemViewClickedListener =
            OnItemViewClickedListener { _: Presenter.ViewHolder?, item: Any?, _: RowPresenter.ViewHolder?, _: Row? ->
                when (item) {
                    is Channel -> handleChannelClick(item)
                    is TvActionItem -> handleActionClick(item.action)
                }
            }
    }

    private fun handleChannelClick(channel: Channel) {
        when (TvChannelRoutePolicy.decide(channel)) {
            TvChannelRouteAction.UnsupportedCctv -> {
                Toast.makeText(
                    requireContext(),
                    getString(R.string.tv_cctv_unsupported),
                    Toast.LENGTH_SHORT,
                ).show()
            }

            TvChannelRouteAction.PlayNative -> {
                startActivity(Intent(requireContext(), TvPlayerActivity::class.java).apply {
                    putExtra(NativePlayerHostActivity.EXTRA_CHANNEL_ID, channel.id)
                    putExtra(NativePlayerHostActivity.EXTRA_CHANNEL_NAME, channel.name)
                    putExtra(NativePlayerHostActivity.EXTRA_STREAM_URL, channel.streamUrl)
                })
            }

            TvChannelRouteAction.NoStreamUrl -> {
                Toast.makeText(
                    requireContext(),
                    getString(R.string.channel_no_stream_url, channel.name),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    /** 重新加载频道目录（CCTV + MGTV 分槽合并）；失败时保留旧列表与焦点。 */
    private fun reloadCatalogs(preserveFocus: Boolean) {
        if (catalogLoading) return
        catalogLoading = true
        updateRefreshActionCards()
        app.compositeCatalogCoordinator.refresh {
            catalogLoading = false
            if (!isAdded || view == null) return@refresh
            loadRows(preserveFocus = preserveFocus)
            updateRefreshActionCards()
        }
    }

    private fun handleActionClick(action: TvAction) {
        when (action) {
            TvAction.REFRESH -> reloadCatalogs(preserveFocus = true)
            TvAction.CHECK_UPDATE -> updateFlow.checkManual()
            TvAction.AUTO_CHECK_UPDATE -> toggleAutoCheckUpdate()
            TvAction.VOD -> startActivity(
                VodCatalogActivity.createIntent(requireContext()),
            )
            TvAction.VOD_SETTINGS -> VodMetadataSettingsDialog.show(requireActivity()) {
                loadRows(preserveFocus = true)
            }
        }
    }

    private fun autoCheckUpdateSubtitle(): String = getString(
        if (PlayerUiPreferences.isAutoCheckUpdateEnabled(requireContext())) {
            R.string.tv_action_auto_check_update_on
        } else {
            R.string.tv_action_auto_check_update_off
        },
    )

    private fun toggleAutoCheckUpdate() {
        val ctx = context ?: return
        val next = !PlayerUiPreferences.isAutoCheckUpdateEnabled(ctx)
        PlayerUiPreferences.setAutoCheckUpdateEnabled(ctx, next)
        val subtitle = getString(
            if (next) {
                R.string.tv_action_auto_check_update_on
            } else {
                R.string.tv_action_auto_check_update_off
            },
        )
        refreshActionAdapters.forEach { rowAdapter ->
            for (index in 0 until rowAdapter.size()) {
                val item = rowAdapter.get(index) as? TvActionItem ?: continue
                if (item.action != TvAction.AUTO_CHECK_UPDATE) continue
                if (item.subtitle != subtitle) {
                    rowAdapter.replace(index, item.copy(subtitle = subtitle))
                }
            }
        }
    }

    private fun showUpdateToast(event: AppUpdateToast) {
        val ctx = context ?: return
        when (event) {
            AppUpdateToast.Checking ->
                Toast.makeText(ctx, R.string.update_checking, Toast.LENGTH_SHORT).show()
            is AppUpdateToast.UpToDate ->
                Toast.makeText(
                    ctx,
                    getString(R.string.update_up_to_date, event.versionName),
                    Toast.LENGTH_SHORT,
                ).show()
            AppUpdateToast.NotConfigured ->
                Toast.makeText(ctx, R.string.update_url_not_configured, Toast.LENGTH_SHORT).show()
            is AppUpdateToast.CheckFailed ->
                Toast.makeText(
                    ctx,
                    getString(R.string.update_check_failed, event.reason),
                    Toast.LENGTH_LONG,
                ).show()
            AppUpdateToast.InstallPermissionRequired ->
                Toast.makeText(ctx, R.string.update_install_permission_hint, Toast.LENGTH_LONG).show()
            AppUpdateToast.InstallFailed ->
                Toast.makeText(ctx, R.string.update_install_failed_hint, Toast.LENGTH_LONG).show()
        }
    }

    private fun showTvUpdateDialog(manifest: AppUpdateManifest, onInstallReady: (File) -> Unit) {
        val ctx = context ?: return
        tvUpdateDialog?.dismiss()
        lateinit var dlg: TvUpdateDialog
        dlg = TvUpdateDialog(
            context = ctx,
            manifest = manifest,
            currentVersionName = BuildConfig.VERSION_NAME,
            onStartDownload = {
                app.appUpdateCoordinator.startDownload(manifest) { state ->
                    if (isAdded && view != null) {
                        dlg.renderState(state)
                    }
                }
            },
            onCancelDownload = { app.appUpdateCoordinator.cancelDownload() },
            onIgnoreVersion = { ver -> app.appUpdateCoordinator.ignoreVersion(ver) },
            onReadyToInstall = onInstallReady,
            onExitApp = { activity?.finishAffinity() },
            onDismiss = { restoreFocusAfterUpdateDialog() },
        )
        tvUpdateDialog = dlg
        dlg.show()
    }

    /**
     * 升级弹窗消隐后把焦点还给主浏览列表。
     *
     * 归还前统一走 [FocusRestorePolicy] 守卫：宿主已 detach / 视图已销毁，或存在抽屉、
     * 错误卡这类仍存活的高优先级视图时，不抢焦点，避免落在不可见控件上。
     * 主页本身没有抽屉与错误卡，故两者固定为 false；宿主存活以 `isAdded && view != null` 判定。
     */
    private fun restoreFocusAfterUpdateDialog() {
        if (!FocusRestorePolicy.shouldRestoreFocusAfterDialogDismiss(
                hostAlive = isAdded && view != null,
                drawerOpen = false,
                errorPanelVisible = false,
            )
        ) return
        view?.post {
            if (!isAdded || view == null) return@post
            getRowsSupportFragment().view?.requestFocus()
        }
    }

    override fun onDestroyView() {
        updateFlow.onHostDestroyed()
        channelCardPresenters.clear()
        super.onDestroyView()
    }

    private companion object {
        const val KEY_PENDING_INSTALL_APK_PATH = "pending_install_apk_path"
    }

    private enum class TvAction {
        REFRESH,
        CHECK_UPDATE,
        AUTO_CHECK_UPDATE,
        VOD,
        VOD_SETTINGS,
    }

    private data class TvActionItem(
        val action: TvAction,
        val title: String,
        val subtitle: String,
        /** 非刷新态的默认副标题，用于刷新结束后恢复。 */
        val idleSubtitle: String = subtitle,
    )

    private class TvActionCardPresenter : Presenter() {

        override fun onCreateViewHolder(parent: ViewGroup): ViewHolder {
            val density = parent.resources.displayMetrics.density
            val card = ImageCardView(parent.context).apply {
                isFocusable = true
                isFocusableInTouchMode = true
                clipChildren = false
                clipToPadding = false
                setMainImageDimensions((240 * density).roundToInt(), (120 * density).roundToInt())
                setInfoAreaBackgroundColor(ContextCompat.getColor(context, R.color.tv_canvas))
                background = null
                foreground = ContextCompat.getDrawable(context, R.drawable.bg_tv_card_normal)
                setOnFocusChangeListener { view, hasFocus ->
                    applyFocusState(view as ImageCardView, hasFocus)
                }
            }
            return ViewHolder(card)
        }

        override fun onBindViewHolder(viewHolder: ViewHolder, item: Any?) {
            val actionItem = item as TvActionItem
            val card = viewHolder.view as ImageCardView
            applyFocusState(card, card.isFocused)
            card.titleText = actionItem.title
            card.contentText = actionItem.subtitle
            card.mainImage = TvActionCardDrawable(
                action = actionItem.action,
                // 搜索/刷新/检查更新等辅助卡片不再使用品牌蓝。
                accentColor = ContextCompat.getColor(card.context, R.color.tv_action_focused),
                bgColor = ContextCompat.getColor(card.context, R.color.tv_canvas),
                density = card.resources.displayMetrics.density,
            )
        }

        override fun onUnbindViewHolder(viewHolder: ViewHolder) {
            val card = viewHolder.view as ImageCardView
            card.badgeImage = null
            card.mainImage = null
        }

        private fun applyFocusState(card: ImageCardView, focused: Boolean) {
            card.background = null
            card.foreground = ContextCompat.getDrawable(
                card.context,
                if (focused) R.drawable.bg_tv_card_focused else R.drawable.bg_tv_card_normal,
            )
        }
    }

    /**
     * TV 端设置操作卡片的自绘矢量图标 Drawable（零 Bitmap 分配，解绑即释放）。
     */
    private class TvActionCardDrawable(
        private val action: TvAction,
        private val accentColor: Int,
        private val bgColor: Int,
        private val density: Float,
    ) : Drawable() {


        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = bgColor
            style = Paint.Style.FILL
        }
        private val circleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(46, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
            style = Paint.Style.FILL
        }
        private val circleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(165, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
        }
        private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            style = Paint.Style.STROKE
            strokeWidth = 2.6f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            style = Paint.Style.FILL
        }
        private val arcRect = RectF()
        private val arrowPath = Path()

        override fun draw(canvas: Canvas) {
            val b = bounds
            canvas.drawRect(b, bgPaint)

            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val badgeRadius = 28f * density
            canvas.drawCircle(cx, cy, badgeRadius, circleFillPaint)
            canvas.drawCircle(cx, cy, badgeRadius, circleStrokePaint)

            when (action) {
                TvAction.REFRESH -> drawRefreshIcon(canvas, cx, cy)
                TvAction.CHECK_UPDATE -> drawUpdateIcon(canvas, cx, cy)
                TvAction.AUTO_CHECK_UPDATE -> drawRefreshIcon(canvas, cx, cy)
                TvAction.VOD -> drawVodIcon(canvas, cx, cy)
                TvAction.VOD_SETTINGS -> drawSettingsIcon(canvas, cx, cy)
            }
        }

        private fun drawSettingsIcon(canvas: Canvas, cx: Float, cy: Float) {
            val outerR = 11f * density
            val innerR = 5f * density
            canvas.drawCircle(cx, cy, outerR, iconStrokePaint)
            canvas.drawCircle(cx, cy, innerR, iconStrokePaint)
        }

        private fun drawVodIcon(canvas: Canvas, cx: Float, cy: Float) {
            // 播放三角：右侧收敛的三角形，沿用强调色填充。
            val r = 11f * density
            arrowPath.reset()
            arrowPath.moveTo(cx - r * 0.55f, cy - r)
            arrowPath.lineTo(cx + r, cy)
            arrowPath.lineTo(cx - r * 0.55f, cy + r)
            arrowPath.close()
            canvas.drawPath(arrowPath, iconFillPaint)
        }

        private fun drawUpdateIcon(canvas: Canvas, cx: Float, cy: Float) {
            val len = 10f * density
            canvas.drawLine(cx, cy + len, cx, cy - len, iconStrokePaint)
            canvas.drawLine(cx - 6f * density, cy - len + 6f * density, cx, cy - len, iconStrokePaint)
            canvas.drawLine(cx + 6f * density, cy - len + 6f * density, cx, cy - len, iconStrokePaint)
        }

        private fun drawRefreshIcon(canvas: Canvas, cx: Float, cy: Float) {
            val r = 12f * density
            arcRect.set(cx - r, cy - r, cx + r, cy + r)
            canvas.drawArc(arcRect, -55f, 285f, false, iconStrokePaint)

            // 右上方顺时针箭头
            val tipX = cx + r * 0.72f
            val tipY = cy - r * 0.78f
            val wing = 5f * density
            arrowPath.reset()
            arrowPath.moveTo(tipX + wing * 0.35f, tipY + wing * 0.25f)
            arrowPath.lineTo(tipX - wing * 0.9f, tipY + wing * 0.1f)
            arrowPath.lineTo(tipX + wing * 0.1f, tipY - wing * 0.9f)
            arrowPath.close()
            canvas.drawPath(arrowPath, iconFillPaint)
        }

        override fun setAlpha(alpha: Int) {
            bgPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            bgPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.OPAQUE
    }
}

/**
 * TV 首页左侧分类轨的轻量状态 Presenter。
 *
 * 只负责绘制三态，不触碰焦点回调、nextFocus 与 requestFocus：
 * - 普通未选中：透明底 + 柔和浅灰字；
 * - 选中但失焦：`state_activated` 走 [R.color.tv_drawer_selected_surface] + 纯白字；
 * - D-Pad 聚焦：`state_selected` 走纯白胶囊 + 深字 [R.color.tv_drawer_focus_text]。
 * 三组 Drawable / ColorStateList 在构造时各分配一次，滚动与按键切换时只改 view state。
 */
private class TvCategoryHeaderPresenter(
    context: Context,
    private val selectedHeader: () -> String?,
) : RowHeaderPresenter() {

    private val res = context.resources
    private val cornerRadius = res.getDimension(R.dimen.stage_radius_pill)
    private val focusStrokeWidth = res.getDimension(R.dimen.stage_focus_stroke_width)
    private val selectedStrokeWidth = res.getDimension(R.dimen.stage_stroke_thin)

    private val normalBackground = ColorDrawable(Color.TRANSPARENT)
    private val selectedBackground = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = this@TvCategoryHeaderPresenter.cornerRadius
        setColor(ContextCompat.getColor(context, R.color.tv_drawer_selected_surface))
        setStroke(selectedStrokeWidth.roundToInt(), ContextCompat.getColor(context, R.color.tv_focus_outline))
    }
    private val focusBackground = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = this@TvCategoryHeaderPresenter.cornerRadius
        setColor(ContextCompat.getColor(context, R.color.tv_drawer_focus_surface))
        setStroke(focusStrokeWidth.roundToInt(), ContextCompat.getColor(context, R.color.tv_focus_outline))
    }
    private val backgroundStates = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_selected), focusBackground)
        addState(intArrayOf(android.R.attr.state_activated), selectedBackground)
        addState(intArrayOf(), normalBackground)
    }

    private val textColors = ColorStateList(
        arrayOf(
            intArrayOf(android.R.attr.state_selected),
            intArrayOf(android.R.attr.state_activated),
            intArrayOf(),
        ),
        intArrayOf(
            ContextCompat.getColor(context, R.color.tv_drawer_focus_text),
            ContextCompat.getColor(context, R.color.tv_drawer_playing_text),
            ContextCompat.getColor(context, R.color.tv_text_secondary),
        ),
    )

    /** 复用的 ViewHolder 映射：只存 header 名，onUnbind 时清掉引用。 */
    private val headerNames = mutableMapOf<Presenter.ViewHolder, String?>()

    override fun onCreateViewHolder(parent: ViewGroup): RowHeaderPresenter.ViewHolder {
        val holder = super.onCreateViewHolder(parent) as RowHeaderPresenter.ViewHolder
        holder.view.background = backgroundStates
        applyTextColors(holder.view)
        return holder
    }

    override fun onBindViewHolder(holder: Presenter.ViewHolder, item: Any?) {
        super.onBindViewHolder(holder, item)
        val headerHolder = holder as? RowHeaderPresenter.ViewHolder ?: return
        val name = (item as? Row)?.headerItem?.name?.toString()
        headerNames[holder] = name
        headerHolder.view.isActivated = name != null && name == selectedHeader()
        headerHolder.view.refreshDrawableState()
    }

    override fun onUnbindViewHolder(holder: Presenter.ViewHolder) {
        headerNames.remove(holder)
        (holder as? RowHeaderPresenter.ViewHolder)?.view?.isActivated = false
        super.onUnbindViewHolder(holder)
    }

    override fun onSelectLevelChanged(holder: RowHeaderPresenter.ViewHolder) {
        // Leanback 的默认 alpha 衰减会与状态色叠加；这里只保留状态色，不改焦点动画本身。
        holder.view.alpha = 1f
    }

    /** 行焦点变化后原地刷新 activated 状态，不重建 adapter、不抢焦点。 */
    fun setSelectedHeader(name: String?) {
        headerNames.forEach { (holder, headerName) ->
            holder.view.isActivated = headerName != null && headerName == name
            holder.view.refreshDrawableState()
        }
    }

    private fun applyTextColors(view: View) {
        if (view is TextView) {
            view.setTextColor(textColors)
        }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                applyTextColors(view.getChildAt(index))
            }
        }
    }
}
