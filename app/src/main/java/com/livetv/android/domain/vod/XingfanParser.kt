package com.livetv.android.domain.vod

/**
 * xingfan.cc 模板纯解析器（方案 B V1，P5-2A-1）。
 *
 * 本文件只做字符串解析与纯策略，零 Android、零 JSON 库依赖：`org.json` 解包严格留在
 * `data/vod` 层，解包后的线路条目以 [XingfanLineEntry] 形式喂给 [selectLines]。
 *
 * 解析对象来自脱敏合成 HTML：列表卡片 `proto-rim group`、详情选集链接、播放页内联
 * `zanpiancms_player`。所有地址由调用方按 [VodUrlSafetyPolicy] 校验，本文件不信任
 * 任何输入 URL 的合法性，只负责结构化提取。
 */
object XingfanParser {

    /** 已解包的一条线路。`signed`/`challengeUrl` 由数据层从 resolve 响应填入。 */
    data class XingfanLineEntry(
        val url: String,
        val cleanUrl: String,
        val smartUrl: String = "",
        val priority: Int,
        val skipCleaner: Boolean,
        val groupCode: String,
        val signed: Boolean,
    )

    private val CARD_SPLIT_RE = Regex("""class="[^"]*proto-rim[^"]*""")
    private val CARD_LINK_RE = Regex(
        """<a[^>]+href="([^"]+)"[^>]*>(.*?)</a>""",
        RegexOption.DOT_MATCHES_ALL,
    )
    private val IMG_SRC_RE = Regex("""<(?:img|data)[^>]+(?:src|data-original)="([^"]+)"[^>]*>""")
    private val TITLE_ATTR_RE = Regex("""title="([^"]+)"""")
    private val PAGING_RE = Regex("""index-(\d+)\.html""")
    private val DESC_RE = Regex(
        """(?:class="[^"]*(?:desc|intro|content)[^"]*"[^>]*>)(.*?)</(?:div|p)>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    // 真实详情页模板：标题在首个 h1；简介锚定「剧情简介」小标题后的首个 p；
    // 主海报取 og:image 或带 object-cover 的 img，避免误取侧边栏推荐缩略图。
    private val H1_RE = Regex(
        """<h1[^>]*>(.*?)</h1>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    private val SYNOPSIS_ANCHOR_RE = Regex(
        """剧情简介\s*</h[1-6]>\s*<p[^>]*>(.*?)</p>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    private val META_RE = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val OG_IMAGE_CONTENT_RE = Regex("""content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val COVER_IMG_RE = Regex(
        """<img[^>]*class="[^"]*object-cover[^"]*"[^>]*>""",
        RegexOption.IGNORE_CASE,
    )
    private val EPISODE_RE = Regex(
        """<a[^>]+href="([^"]+\.html)"[^>]*>(.*?)</a>""",
        RegexOption.DOT_MATCHES_ALL,
    )
    private val ZANPIAN_RE = Regex(
        """var\s+zanpiancms_player\s*=\s*(\{.*?\})\s*;""",
        RegexOption.DOT_MATCHES_ALL,
    )
    private val JSON_URL_RE = Regex(""""url"\s*:\s*"([^"]+)"""")

    private val TAG_RE = Regex("<[^>]+>")
    private val SLUG_RE = Regex("""/([a-zA-Z0-9_-]+)/?$""")
    private val EPISODE_ID_RE = Regex("""(\d+)-(\d+)\.html""")

    /** 分类页：解析卡片与分页链接；字段名缺失或残缺卡片跳过，不抛异常。 */
    fun parseCategoryPage(
        html: String,
        siteKey: String,
        categoryId: String,
        page: Int,
    ): VodPageResult {
        val works = LinkedHashMap<String, VodWorkSummary>()
        val starts = CARD_SPLIT_RE.findAll(html).mapNotNull { it.range.first }.toList()
        for (index in starts.indices) {
            val from = starts[index]
            val to = starts.getOrNull(index + 1) ?: html.length
            if (to <= from) continue
            val card = html.substring(from, to)
            val link = CARD_LINK_RE.find(card) ?: continue
            val detailPath = link.g(1)
            val workId = detailPath.toWorkId() ?: continue
            val attrTitle = TITLE_ATTR_RE.find(link.value)?.g(1)?.let { cleanText(it) }
            val inlineTitle = cleanText(link.g(2))
            val title = if (!attrTitle.isNullOrBlank()) attrTitle else inlineTitle
            if (title.isBlank()) continue
            val poster = IMG_SRC_RE.find(card)?.g(1).orEmpty()
            val detailUrl = detailPath.toAbsolute(siteKey)
            works.putIfAbsent(
                workId,
                VodWorkSummary(siteKey, workId, categoryId, title, poster, detailUrl),
            )
        }
        val maxPaging = PAGING_RE.findAll(html).mapNotNull { it.g(1).toIntOrNull() }.maxOrNull()
        val hasMore = maxPaging != null && maxPaging > page
        return VodPageResult.Success(page, works.values.toList(), hasMore)
    }

    /** 详情页：解析简介、海报、选集与带 slug 的播放页定位，产出 VodWorkDetail。 */
    fun parseDetailPage(
        html: String,
        siteKey: String,
        workId: String,
        detailPageUrl: String,
    ): VodDetailResult {
        val title = extractTitle(html)
        if (title.isBlank()) return VodDetailResult.Failure(VodLoadError.PARSE)
        val poster = extractPoster(html)
        val synopsis = extractSynopsis(html)

        val episodes = LinkedHashMap<String, VodEpisode>()
        for (link in EPISODE_RE.findAll(html)) {
            val path = link.g(1)
            if (!path.endsWith(".html")) continue
            val epMatch = EPISODE_ID_RE.find(path) ?: continue
            val episodeId = "${epMatch.g(1)}-${epMatch.g(2)}"
            val label = cleanText(link.g(2))
            if (label.isBlank()) continue
            val ref = VodEpisodeRef(
                siteKey = siteKey,
                workId = workId,
                sourceId = epMatch.groupValues[1],
                episodeId = episodeId,
                playPageUrl = path.toAbsolute(siteKey),
            )
            episodes.putIfAbsent(episodeId, VodEpisode(label, ref))
        }
        return VodDetailResult.Success(
            VodWorkDetail(siteKey, workId, title, poster, synopsis, episodes.values.toList()),
        )
    }

    /** 播放页：提取内联 `zanpiancms_player` 的聚合 id；缺失或非法返回 null。 */
    fun parseAggregateId(html: String): String? {
        val obj = ZANPIAN_RE.find(html)?.g(1) ?: return null
        return JSON_URL_RE.find(obj)?.g(1)?.takeIf { it.isNotBlank() }
    }

    /**
     * 详情标题：真实模板取首个 h1；兼容旧模板的 `desc/intro/content` 容器。
     * h1 命中但内容为空时继续回退，避免空标题误判为解析失败。
     */
    private fun extractTitle(html: String): String {
        val fromH1 = H1_RE.findAll(html).map { cleanText(it.g(1)) }.firstOrNull { it.isNotBlank() }
        if (!fromH1.isNullOrBlank()) return fromH1
        return DESC_RE.find(html)?.let { cleanText(it.g(1)) }.orEmpty()
    }

    /**
     * 详情简介：真实模板锚定「剧情简介」小标题后的首个 p，兼容多行、嵌套标签、
     * HTML 实体与空白；缺省或过短时回退旧模板 DESC_RE。清洗后不保留任何标签。
     */
    private fun extractSynopsis(html: String): String {
        val anchored = SYNOPSIS_ANCHOR_RE.find(html)?.let { cleanText(it.g(1)) }
        if (!anchored.isNullOrBlank() && anchored.length >= 8) return anchored
        return DESC_RE.findAll(html).map { cleanText(it.g(1)) }
            .firstOrNull { it.length >= 8 }.orEmpty()
    }

    /**
     * 详情主海报：优先 og:image，其次带 `object-cover` 的主图，最后回退首个 img。
     * 真实模板首个 img 是侧边栏推荐缩略图，直接取首个会拿错海报。
     */
    private fun extractPoster(html: String): String {
        val og = META_RE.findAll(html)
            .firstOrNull { it.value.contains("og:image", ignoreCase = true) }
            ?.let { OG_IMAGE_CONTENT_RE.find(it.value)?.g(1) }
        if (!og.isNullOrBlank()) return og
        val cover = COVER_IMG_RE.find(html)?.let { IMG_SRC_RE.find(it.value)?.g(1) }
        if (!cover.isNullOrBlank()) return cover
        return IMG_SRC_RE.find(html)?.g(1).orEmpty()
    }

    /** groupValues 非空分组访问器：避免 MatchResult 可空链上直接下标访问。 */
    private fun MatchResult.g(index: Int): String = groupValues[index]

    /**
     * 线路选择纯策略。只接收已解包条目：
     * - 过滤 signed（需客户端 JS 签名的组），不参与选择；
     * - cleanUrl 一律不作为播放地址（其指向 back.playerla.com 挑战路径），本阶段只取
     *   `lines[].url` 直连；即便 cleanUrl 为空也不影响直连选择；
     * - 忽略 smartUrl（本阶段不接入）；
     * - 仅保留通过 [VodUrlSafetyPolicy] 的 HTTPS `url`，按 priority 降序稳定排序；
     * - skipCleaner 仅作兼容标记，不改变直连选择。
     *
     * 挑战路径过滤体现在“地址只取 url 字段、永不取 cleanUrl/smartUrl”，而不是丢弃整条
     * 线路——样本内每条线路的 cleanUrl 都指向挑战主机，按 cleanUrl 丢弃将得到空列表。
     */
    fun selectLines(entries: List<XingfanLineEntry>): List<VodLineCandidate> =
        entries.asSequence()
            .filterNot { it.signed }
            .filter { VodUrlSafetyPolicy.classify(it.url) == UrlSafetyState.VALIDATED_HTTPS }
            .sortedByDescending { it.priority }
            .map { entry ->
                VodLineCandidate(
                    url = entry.url,
                    priority = entry.priority,
                    headers = emptyMap(),
                    allowedHeaderHosts = emptySet(),
                    mimeType = null,
                    urlSafety = UrlSafetyState.VALIDATED_HTTPS,
                )
            }
            .toList()

    private fun cleanText(raw: String): String =
        TAG_RE.replace(raw, " ")
            .replace("&nbsp;", " ")
            .replace("&ldquo;", "“")
            .replace("&rdquo;", "”")
            .replace("&quot;", "\"")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&hellip;", "…")
            .replace("&#39;", "'")
            .replace("&amp;", "&")
            .trim()
            .replace(Regex("\\s+"), " ")

    private fun String.toWorkId(): String? =
        SLUG_RE.find(substringBefore("?"))?.g(1)?.takeIf { it.isNotBlank() }

    private fun String.toAbsolute(siteKey: String): String =
        if (startsWith("http://") || startsWith("https://")) this
        else "https://www.xingfan.cc" + if (startsWith("/")) this else "/$this"
}
