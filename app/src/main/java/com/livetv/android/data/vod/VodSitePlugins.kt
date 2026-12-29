package com.livetv.android.data.vod

import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.vod.VodSiteProfileValidator
import com.livetv.android.domain.vod.VodSiteRegistration
import com.livetv.android.data.vod.xifang.XifangCatalogLoader
import com.livetv.android.data.vod.xifang.XifangPinnedHttpFetcher
import com.livetv.android.data.vod.xifang.XifangSiteProfile
import com.livetv.android.data.vod.xifang.XifangSourceAdapter
import com.livetv.android.data.vod.jisuzhuiju.JisuzhuijuCatalogLoader
import com.livetv.android.data.vod.jisuzhuiju.JisuzhuijuPinnedHttpFetcher
import com.livetv.android.data.vod.jisuzhuiju.JisuzhuijuSiteProfile
import com.livetv.android.data.vod.jisuzhuiju.JisuzhuijuSourceAdapter
import com.livetv.android.data.vod.lxyy.LxyyCatalogLoader
import com.livetv.android.data.vod.lxyy.LxyyPinnedHttpFetcher
import com.livetv.android.data.vod.lxyy.LxyySiteProfile
import com.livetv.android.data.vod.lxyy.LxyySourceAdapter

/** 内置站点有序清单：列表顺序即默认优先级（ikanbot → ncat22 → xingfan → xifang → jisuzhuiju → lxyy）。 */
object VodBuiltinSitePlugins {
    val all: List<VodSitePlugin> = listOf(
        IkanbotSitePlugin(),
        Ncat22SitePlugin(),
        XingfanSitePlugin(),
        XifangSitePlugin(),
        JisuzhuijuSitePlugin(),
        LxyySitePlugin(),
    )
}

class IkanbotSitePlugin : VodSitePlugin {
    override val siteKey: String = IkanbotSiteProfile.SITE_KEY

    override fun registration(): VodSiteRegistration = IkanbotSiteProfile.createRegistration()

    override fun validatorRegistry(): VodSiteProfileValidator.Registry = IkanbotSiteProfile.registry()

    override fun createRuntime(deps: VodSitePluginDependencies): VodSiteRuntime {
        val sharedLoader = IkanbotCatalogLoader(
            client = deps.httpFetcher,
            clockMs = deps.clockMs,
        )
        return VodSiteRuntime(
            catalogLoader = IkanbotCatalogLoaderAdapter(sharedLoader),
            sourceAdapter = IkanbotSourceAdapter(loader = sharedLoader, clockMs = deps.clockMs),
        )
    }
}

class Ncat22SitePlugin : VodSitePlugin {
    override val siteKey: String = Ncat22SiteProfile.SITE_KEY

    override fun registration(): VodSiteRegistration = Ncat22SiteProfile.createRegistration()

    override fun validatorRegistry(): VodSiteProfileValidator.Registry = Ncat22SiteProfile.registry()

    override fun createRuntime(deps: VodSitePluginDependencies): VodSiteRuntime {
        val sharedLoader = Ncat22CatalogLoader(client = deps.httpFetcher)
        return VodSiteRuntime(
            catalogLoader = Ncat22CatalogLoaderAdapter(sharedLoader),
            sourceAdapter = Ncat22SourceAdapter(loader = sharedLoader, clockMs = deps.clockMs),
        )
    }
}

class XingfanSitePlugin(
    private val logSink: LogSink = NoOpLogSink,
) : VodSitePlugin {
    override val siteKey: String = XingfanSiteProfile.SITE_KEY

    override fun registration(): VodSiteRegistration = XingfanSiteProfile.createRegistration()

    override fun validatorRegistry(): VodSiteProfileValidator.Registry = XingfanSiteProfile.registry()

    override fun createRuntime(deps: VodSitePluginDependencies): VodSiteRuntime {
        val fetcher = XingfanPinnedHttpFetcher(client = deps.httpFetcher)
        val catalogLoader = XingfanCatalogLoader(fetcher = fetcher, logSink = logSink)
        val sourceAdapter = XingfanSourceAdapter(fetcher = fetcher, logSink = logSink)
        return VodSiteRuntime(
            catalogLoader = XingfanCatalogLoaderAdapter(catalogLoader),
            sourceAdapter = sourceAdapter,
        )
    }
}

class XifangSitePlugin(
    private val logSink: LogSink = NoOpLogSink,
) : VodSitePlugin {
    override val siteKey: String = XifangSiteProfile.SITE_KEY

    override fun registration(): VodSiteRegistration = XifangSiteProfile.createRegistration()

    override fun validatorRegistry(): VodSiteProfileValidator.Registry = XifangSiteProfile.registry()

    override fun createRuntime(deps: VodSitePluginDependencies): VodSiteRuntime {
        val fetcher = XifangPinnedHttpFetcher(client = deps.httpFetcher)
        val catalogLoader = XifangCatalogLoader(fetcher = fetcher, logSink = logSink)
        val sourceAdapter = XifangSourceAdapter(
            fetcher = fetcher,
            logSink = logSink,
            clockMs = deps.clockMs,
        )
        return VodSiteRuntime(
            catalogLoader = XifangCatalogLoaderAdapter(catalogLoader),
            sourceAdapter = sourceAdapter,
        )
    }
}

class JisuzhuijuSitePlugin(
    private val logSink: LogSink = NoOpLogSink,
) : VodSitePlugin {
    override val siteKey: String = JisuzhuijuSiteProfile.SITE_KEY

    override fun registration(): VodSiteRegistration = JisuzhuijuSiteProfile.createRegistration()

    override fun validatorRegistry(): VodSiteProfileValidator.Registry = JisuzhuijuSiteProfile.registry()

    override fun createRuntime(deps: VodSitePluginDependencies): VodSiteRuntime {
        val fetcher = JisuzhuijuPinnedHttpFetcher(client = deps.httpFetcher)
        val catalogLoader = JisuzhuijuCatalogLoader(fetcher = fetcher, logSink = logSink)
        val sourceAdapter = JisuzhuijuSourceAdapter(
            fetcher = fetcher,
            logSink = logSink,
            clockMs = deps.clockMs,
        )
        return VodSiteRuntime(
            catalogLoader = JisuzhuijuCatalogLoaderAdapter(catalogLoader),
            sourceAdapter = sourceAdapter,
        )
    }
}

class LxyySitePlugin(
    private val logSink: LogSink = NoOpLogSink,
) : VodSitePlugin {
    override val siteKey: String = LxyySiteProfile.SITE_KEY

    override fun registration(): VodSiteRegistration = LxyySiteProfile.createRegistration()

    override fun validatorRegistry(): VodSiteProfileValidator.Registry = LxyySiteProfile.registry()

    override fun createRuntime(deps: VodSitePluginDependencies): VodSiteRuntime {
        val fetcher = LxyyPinnedHttpFetcher(client = deps.httpFetcher)
        val catalogLoader = LxyyCatalogLoader(
            fetcher = fetcher,
            logSink = logSink,
            clockMs = deps.clockMs,
        )
        val sourceAdapter = LxyySourceAdapter(
            fetcher = fetcher,
            logSink = logSink,
            clockMs = deps.clockMs,
        )
        return VodSiteRuntime(
            catalogLoader = LxyyCatalogLoaderAdapter(catalogLoader),
            sourceAdapter = sourceAdapter,
        )
    }
}
