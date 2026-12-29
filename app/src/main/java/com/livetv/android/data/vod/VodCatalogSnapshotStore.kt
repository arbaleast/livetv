package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodWorkSummary
import java.io.File
import java.io.IOException

/**
 * 磁盘兜底快照内容：仅首页的作品摘要、不透明页游标、是否还有后续页与写入时间戳。
 *
 * [pageCursor] 是站点画像的分页游标；页码型站点把页码编码为游标字符串（首页为 null 或 "1"），
 * [page] 只是给按页码消费的调用方保留的折算视图。
 */
data class VodCatalogSnapshotPage(
    val pageCursor: String?,
    val works: List<VodWorkSummary>,
    val hasMore: Boolean,
    val savedAtMs: Long,
) {
    val page: Int get() = pageCursor?.toIntOrNull() ?: 1
}

/**
 * L1 目录离线兜底快照存储（`cacheDir/vod_snapshots/`，纯 JVM 可测）。
 *
 * 每个 `siteKey + categoryId` 一个文件，只落首页的 [VodWorkSummary] 轻量展示字段，
 * 不含流地址、解析器原始 HTML 与播放定位。采用带版本头的行文本格式（制表符分隔并转义），
 * 先写临时文件再原子改名；读取时遇到版本不符、字段残缺、键不匹配、过期或时间戳落在未来
 * 一律删除该文件并返回 null，调用方降级为普通网络加载，不把异常抛到界面。
 *
 * 页标识改为不透明游标串（[HEADER_V2]）；旧版页码头 [HEADER_V1] 只读到版本不符即删除，
 * 不做迁移，避免按旧页码语义误用新游标。
 */
class VodCatalogSnapshotStore(
    private val dir: File,
    private val ttlMs: Long,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()

    /** 以不透明游标保存首页；`null` 表示首页无游标，页码型站点传 "1"。 */
    fun save(
        siteKey: String,
        categoryId: String,
        pageCursor: String?,
        works: List<VodWorkSummary>,
        hasMore: Boolean,
    ): Boolean = synchronized(lock) {
        if (!isFirstPageCursor(pageCursor) || works.isEmpty()) return false
        if (!dir.isDirectory && !dir.mkdirs()) return false
        val target = fileFor(siteKey, categoryId)
        val tmp = File(dir, "${target.name}.tmp${System.nanoTime()}")
        val body = buildString {
            append(HEADER_V2).append('\n')
            append(
                listOf(
                    escape(siteKey), escape(categoryId), clockMs().toString(),
                    encodeCursor(pageCursor), if (hasMore) "1" else "0",
                ).joinToString("\t"),
            ).append('\n')
            works.forEach { w ->
                append(
                    listOf(
                        w.siteKey, w.workId, w.categoryId, w.title, w.posterUrl,
                        w.detailPageUrl, w.badgeText, w.subtitle,
                        w.year?.let { "Y$it" } ?: "N",
                        w.backdropUrl.orEmpty(),
                        w.titleLogoUrl.orEmpty(),
                    ).joinToString("\t") { escape(it) },
                ).append('\n')
            }
        }
        return try {
            tmp.writeText(body, Charsets.UTF_8)
            if (tmp.renameTo(target)) true else {
                tmp.delete()
                false
            }
        } catch (_: IOException) {
            tmp.delete()
            false
        }
    }

    /** 兼容按页码调用的首页写入；页码编码为游标串后走同一条不透明游标通道。 */
    fun save(
        siteKey: String,
        categoryId: String,
        page: Int,
        works: List<VodWorkSummary>,
        hasMore: Boolean,
    ): Boolean = save(siteKey, categoryId, page.toString(), works, hasMore)

    fun load(siteKey: String, categoryId: String): VodCatalogSnapshotPage? = synchronized(lock) {
        val file = fileFor(siteKey, categoryId)
        if (!file.isFile) return null
        val parsed = try {
            parse(file.readText(Charsets.UTF_8), siteKey, categoryId)
        } catch (_: IOException) {
            null
        }
        if (parsed == null) {
            file.delete()
            return null
        }
        val age = clockMs() - parsed.savedAtMs
        if (age < 0 || age > ttlMs) {
            file.delete()
            return null
        }
        return parsed
    }

    fun remove(siteKey: String, categoryId: String) {
        synchronized(lock) { fileFor(siteKey, categoryId).delete() }
    }

    private fun isFirstPageCursor(cursor: String?): Boolean =
        cursor == null || cursor == FIRST_PAGE_CURSOR

    private fun encodeCursor(cursor: String?): String =
        if (cursor == null) NULL_CURSOR else "S${escape(cursor)}"

    private fun decodeCursor(raw: String): String? =
        if (raw.startsWith("S")) unescape(raw.substring(1)).takeIf { it.isNotEmpty() } else null

    private fun parse(text: String, siteKey: String, categoryId: String): VodCatalogSnapshotPage? {
        val lines = text.split('\n')
        if (lines.size < 3 || lines[0] != HEADER_V2) return null
        val meta = lines[1].split('\t')
        if (meta.size != 5) return null
        if (unescape(meta[0]) != siteKey || unescape(meta[1]) != categoryId) return null
        val savedAt = meta[2].toLongOrNull() ?: return null
        val cursor = if (meta[3] == NULL_CURSOR) null else decodeCursor(meta[3]) ?: return null
        if (!isFirstPageCursor(cursor)) return null
        val hasMore = when (meta[4]) {
            "1" -> true
            "0" -> false
            else -> return null
        }
        val works = ArrayList<VodWorkSummary>()
        for (i in 2 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) continue
            val f = line.split('\t')
            if (f.size !in 8..11) return null
            val year = if (f.size >= 9) {
                val encoded = unescape(f[8])
                if (encoded == "N") null else encoded.removePrefix("Y").toIntOrNull() ?: return null
            } else {
                null
            }
            val backdropUrl = f.getOrNull(9)?.let(::unescape)?.takeIf { it.isNotEmpty() }
            val titleLogoUrl = f.getOrNull(10)?.let(::unescape)?.takeIf { it.isNotEmpty() }
            works += VodWorkSummary(
                siteKey = unescape(f[0]), workId = unescape(f[1]), categoryId = unescape(f[2]),
                title = unescape(f[3]), posterUrl = unescape(f[4]), detailPageUrl = unescape(f[5]),
                badgeText = unescape(f[6]), subtitle = unescape(f[7]), year = year,
                backdropUrl = backdropUrl, titleLogoUrl = titleLogoUrl,
            )
        }
        if (works.isEmpty()) return null
        return VodCatalogSnapshotPage(cursor, works, hasMore, savedAt)
    }

    private fun fileFor(siteKey: String, categoryId: String): File =
        File(dir, VodPosterCacheKey.sha256Hex("$siteKey|$categoryId") + ".snap")

    private fun escape(s: String): String =
        s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r")

    private fun unescape(s: String): String {
        if (!s.contains('\\')) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    't' -> sb.append('\t')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    else -> sb.append(s[i + 1])
                }
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    private companion object {
        const val HEADER_V2 = "VODSNAP2"
        const val NULL_CURSOR = "N"
        const val FIRST_PAGE_CURSOR = "1"
    }
}
