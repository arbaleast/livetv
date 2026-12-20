package com.livetv.android.data.update

import java.net.URL
import java.util.Locale

/**
 * 更新源镜像候选链策略（纯 Kotlin/JVM，零 Android 依赖）。
 *
 * - 清单：默认主源走「自有域名 -> 三个公共代理 + GitHub canonical -> canonical 直连」；
 *   任何人工覆写（含 localhost / 127.0.0.1）只返回覆写值，绝不混入公共代理。
 * - APK：保留清单原生顺序，规范化重复代理前缀，并从识别到的 canonical GitHub
 *   Release asset 追加代理与直连候选；只有本地地址时不得生成公网候选。
 */
object ReleaseMirrorPolicy {

    const val PRIMARY_MANIFEST_URL: String = "https://release.arbaleast.top/update.json"
    const val CANONICAL_LATEST_MANIFEST_URL: String =
        "https://github.com/arbaleast/livetv/releases/latest/download/update.json"

    val DEFAULT_PUBLIC_MIRROR_PREFIXES: List<String> = listOf(
        "https://gh-proxy.com/",
        "https://ghfast.top/",
        "https://ghproxy.net/",
    )

    private val CANONICAL_ASSET_PREFIXES: List<String> = listOf(
        "https://github.com/arbaleast/livetv/releases/download/",
        "https://github.com/arbaleast/livetv/releases/latest/download/",
    )

    /**
     * 清单候选地址：空白返回空；非默认主源视为人工覆写原样返回；
     * 默认主源返回 [PRIMARY, 代理1+CANONICAL, 代理2+CANONICAL, 代理3+CANONICAL, CANONICAL] 去重链。
     */
    fun buildManifestCandidateUrls(primaryUrl: String): List<String> {
        val trimmed = primaryUrl.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (trimmed != PRIMARY_MANIFEST_URL) return listOf(trimmed)

        val candidates = ArrayList<String>(2 + DEFAULT_PUBLIC_MIRROR_PREFIXES.size * 2)
        candidates.add(PRIMARY_MANIFEST_URL)
        for (prefix in DEFAULT_PUBLIC_MIRROR_PREFIXES) {
            candidates.add(prefix + CANONICAL_LATEST_MANIFEST_URL)
        }
        candidates.add(CANONICAL_LATEST_MANIFEST_URL)
        return candidates.distinct()
    }

    /**
     * APK 候选地址：
     * - 含本地测试源时保留清单原生顺序，仅去重和折叠重复代理前缀；
     * - 公网场景先放自定义非 GitHub 直连源，再放内置代理与清单已有加速源，
     *   裸 GitHub 直连统一压到末尾兜底。
     */
    fun buildApkCandidateUrls(manifestCandidateUrls: List<String>): List<String> {
        val normalized = ArrayList<String>(manifestCandidateUrls.size)
        for (raw in manifestCandidateUrls) {
            val url = stripRepeatedProxyPrefixes(raw.trim())
            if (url.isNotEmpty()) normalized.add(url)
        }

        if (normalized.any { isLocalUrl(it) }) {
            return normalized.distinct()
        }

        val customDirect = ArrayList<String>()
        val manifestAccelerators = ArrayList<String>()
        val canonicalAssets = ArrayList<String>()
        val builtInAccelerators = ArrayList<String>()
        for (url in normalized) {
            val canonical = stripAllProxyPrefixes(url)
            when {
                isCanonicalAssetUrl(canonical) -> addDistinct(canonicalAssets, canonical)
                isKnownProxyUrl(url) -> addDistinct(manifestAccelerators, url)
                else -> addDistinct(customDirect, url)
            }
        }

        val result = ArrayList<String>(
            normalized.size + canonicalAssets.size * (DEFAULT_PUBLIC_MIRROR_PREFIXES.size + 1),
        )
        result.addAll(customDirect)
        for (canonical in canonicalAssets) {
            for (prefix in DEFAULT_PUBLIC_MIRROR_PREFIXES) {
                addDistinct(builtInAccelerators, prefix + canonical)
            }
        }
        result.addAll(builtInAccelerators)
        result.addAll(manifestAccelerators)
        for (canonical in canonicalAssets) {
            addDistinct(result, canonical)
        }
        return result.distinct()
    }

    private fun addDistinct(target: MutableList<String>, value: String) {
        if (!target.contains(value)) target.add(value)
    }

    private fun isKnownProxyUrl(url: String): Boolean =
        DEFAULT_PUBLIC_MIRROR_PREFIXES.any { url.startsWith(it, ignoreCase = true) }

    /** 反复折叠「代理前缀 + 代理前缀」的叠加，保留最外层代理，绝不双层拼接。 */
    private fun stripRepeatedProxyPrefixes(url: String): String {
        var current = url
        while (true) {
            var collapsed = false
            for (prefix in DEFAULT_PUBLIC_MIRROR_PREFIXES) {
                if (!current.startsWith(prefix, ignoreCase = true)) continue
                val rest = current.substring(prefix.length)
                val nested = DEFAULT_PUBLIC_MIRROR_PREFIXES.firstOrNull {
                    rest.startsWith(it, ignoreCase = true)
                } ?: continue
                current = prefix + rest.substring(nested.length)
                collapsed = true
                break
            }
            if (!collapsed) return current
        }
    }

    /** 识别 canonical 时剥掉全部代理前缀，使代理形式清单也能得到直连兜底候选。 */
    private fun stripAllProxyPrefixes(url: String): String {
        var current = url
        while (true) {
            val prefix = DEFAULT_PUBLIC_MIRROR_PREFIXES.firstOrNull {
                current.startsWith(it, ignoreCase = true)
            } ?: return current
            current = current.substring(prefix.length)
        }
    }

    private fun isCanonicalAssetUrl(url: String): Boolean {
        return CANONICAL_ASSET_PREFIXES.any { prefix ->
            url.length > prefix.length && url.startsWith(prefix, ignoreCase = true)
        }
    }

    private fun isLocalUrl(url: String): Boolean {
        val host = runCatching { URL(url).host }.getOrNull()?.lowercase(Locale.ROOT) ?: return false
        return host == "127.0.0.1" || host == "localhost"
    }
}
