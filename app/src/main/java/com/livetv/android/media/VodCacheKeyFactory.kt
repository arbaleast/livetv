package com.livetv.android.media

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheKeyFactory
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Locale

/**
 * 点播媒体缓存 key 生成器。
 *
 * key 只由业务身份 + 流类型 + 规范化 URI 的 SHA-256 摘要组成，
 * 不含 `dataSpec.position` / `dataSpec.length`、不含任何明文签名参数或原始 URL，
 * 确保同一分片的 Range 请求复用同一份磁盘缓存，且缓存索引无法反推出播放凭据。
 */
@UnstableApi
class VodCacheKeyFactory(
    private val kind: String,
    private val identity: VodCacheIdentity,
    /** 每次生成 key 时登记到当前活跃播放会话的回调，供安全清理跳过活跃条目。 */
    private val activeKeySink: ((String) -> Unit)? = null,
) : CacheKeyFactory {

    init {
        require(kind == KIND_HLS || kind == KIND_PROG) { "Unsupported VOD cache kind: $kind" }
    }

    constructor(
        kind: String,
        identity: VodCacheIdentity,
        activeKeys: MutableCollection<String>,
    ) : this(kind, identity, { activeKeys.add(it) })

    override fun buildCacheKey(dataSpec: DataSpec): String {
        val key = computeKey(kind, identity, dataSpec.uri.toString())
        activeKeySink?.invoke(key)
        return key
    }

    companion object {
        const val KIND_HLS = "hls"
        const val KIND_PROG = "prog"
        private val HEX = "0123456789abcdef".toCharArray()

        /** 纯只读计算缓存 Key（不登记活跃会话，不依赖 DataSpec，供缓存区间投影复用）。 */
        fun computeKey(kind: String, identity: VodCacheIdentity, rawUri: String): String {
            require(kind == KIND_HLS || kind == KIND_PROG) { "Unsupported VOD cache kind: $kind" }
            val canonical = buildCanonicalString(kind, identity, VodCacheUriNormalizer.normalize(rawUri))
            return "vod:v1:$kind:${sanitizeSiteKey(identity.siteKey)}:${sha256Hex(canonical)}"
        }

        private fun buildCanonicalString(
            kind: String,
            identity: VodCacheIdentity,
            normalizedUri: String,
        ): String {
            val fields = listOf(
                "kind" to kind,
                "siteKey" to identity.siteKey,
                "workId" to identity.workId,
                "seasonNumber" to identity.seasonNumber.toString(),
                "episodeNumber" to identity.episodeNumber.toString(),
                "providerId" to identity.providerId,
                "sourceId" to identity.sourceId,
                "episodeId" to identity.episodeId,
                "uri" to normalizedUri,
            )
            // 带长度前缀，避免字段值里出现分隔符造成规范串碰撞。
            return fields.joinToString("\n") { (name, value) -> "$name=${value.length}:$value" }
        }

        private fun sanitizeSiteKey(raw: String): String {
            val cleaned = raw.map { ch ->
                if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_' || ch == '-' || ch == '.') {
                    ch
                } else {
                    '_'
                }
            }.take(64).joinToString("")
            return cleaned.ifEmpty { "unknown" }
        }

        private fun sha256Hex(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            return buildString(digest.size * 2) {
                for (byte in digest) {
                    val unsigned = byte.toInt() and 0xFF
                    append(HEX[unsigned ushr 4])
                    append(HEX[unsigned and 0x0F])
                }
            }
        }
    }
}

/**
 * URI 规范化：scheme / host 小写，保留非默认端口与完整 path，
 * query 按 key 字典序排序且仅剥离动态签名参数，其余业务参数原样保留。
 */
internal object VodCacheUriNormalizer {
    private val SIGNATURE_PARAMS = setOf(
        "token", "expires", "expire", "sign", "signature", "sig", "auth", "auth_key", "t",
    )

    fun normalize(rawUrl: String): String {
        val schemeEnd = rawUrl.indexOf("://")
        if (schemeEnd <= 0) return rawUrl
        val scheme = rawUrl.substring(0, schemeEnd).lowercase(Locale.US)
        val rest = rawUrl.substring(schemeEnd + 3)
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
            .let { if (it < 0) rest.length else it }
        val rawAuthority = rest.substring(0, authorityEnd)
        val tail = rest.substring(authorityEnd)

        val authority = normalizeAuthority(scheme, rawAuthority)
        val fragmentStart = tail.indexOf('#')
        val beforeFragment = if (fragmentStart >= 0) tail.substring(0, fragmentStart) else tail
        val queryStart = beforeFragment.indexOf('?')
        val rawPath = if (queryStart >= 0) beforeFragment.substring(0, queryStart) else beforeFragment
        val rawQuery = if (queryStart >= 0) beforeFragment.substring(queryStart + 1) else ""

        val path = if (rawPath.isEmpty()) "/" else rawPath
        val query = normalizeQuery(rawQuery)
        return buildString {
            append(scheme).append("://").append(authority).append(path)
            if (query.isNotEmpty()) append('?').append(query)
        }
    }

    private fun normalizeAuthority(scheme: String, rawAuthority: String): String {
        val userInfoPrefix = rawAuthority.lastIndexOf('@')
        val userInfo = if (userInfoPrefix >= 0) rawAuthority.substring(0, userInfoPrefix + 1) else ""
        val hostAndPort = if (userInfoPrefix >= 0) rawAuthority.substring(userInfoPrefix + 1) else rawAuthority
        val host: String
        val port: Int?
        if (hostAndPort.startsWith("[")) {
            // IPv6 字面量：[::1]:8080
            val bracketEnd = hostAndPort.indexOf(']')
            if (bracketEnd >= 0) {
                host = hostAndPort.substring(0, bracketEnd + 1).lowercase(Locale.US)
                port = hostAndPort.substring(bracketEnd + 1).removePrefix(":").toIntOrNull()
            } else {
                host = hostAndPort.lowercase(Locale.US)
                port = null
            }
        } else {
            val colon = hostAndPort.lastIndexOf(':')
            if (colon >= 0 && hostAndPort.substring(colon + 1).all { it.isDigit() }) {
                host = hostAndPort.substring(0, colon).lowercase(Locale.US)
                port = hostAndPort.substring(colon + 1).toIntOrNull()
            } else {
                host = hostAndPort.lowercase(Locale.US)
                port = null
            }
        }
        val isDefaultPort = (scheme == "https" && port == 443) || (scheme == "http" && port == 80)
        return userInfo + host + if (port != null && !isDefaultPort) ":$port" else ""
    }

    private fun normalizeQuery(rawQuery: String): String {
        if (rawQuery.isEmpty()) return ""
        val kept = ArrayList<Pair<String, String>>()
        for (segment in rawQuery.split('&')) {
            if (segment.isEmpty()) continue
            val eq = segment.indexOf('=')
            val rawKey = if (eq >= 0) segment.substring(0, eq) else segment
            val decodedKey = try {
                URLDecoder.decode(rawKey, "UTF-8")
            } catch (_: IllegalArgumentException) {
                rawKey
            }.lowercase(Locale.US)
            if (decodedKey in SIGNATURE_PARAMS) continue
            kept.add(decodedKey to segment)
        }
        if (kept.isEmpty()) return ""
        kept.sortWith(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
        return kept.joinToString("&") { it.second }
    }
}
