package com.livetv.android.data.update

import org.json.JSONArray
import org.json.JSONObject
import java.net.URL

/**
 * 静态 `update.json` 清单模型（纯 Kotlin）。
 */
data class AppUpdateManifest(
    val schemaVersion: Int,
    val versionCode: Int,
    val versionName: String,
    val minSdk: Int,
    val forceUpdate: Boolean,
    val changelog: String,
    val apkUrl: String,
    val mirrors: List<String>,
    val sizeBytes: Long,
    val sha256: String,
) {
    /** 下载候选地址列表：主链优先，后接镜像去重列表。 */
    val candidateUrls: List<String>
        get() = (listOf(apkUrl) + mirrors).distinct()
}

/**
 * `update.json` 解析与安全校验器（纯 Kotlin，`org.json` 实现）。
 */
object AppUpdateManifestParser {

    const val SUPPORTED_SCHEMA_VERSION = 1
    const val MAX_APK_BYTES: Long = 256L * 1024L * 1024L
    private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")

    fun parse(rawJson: String): AppUpdateManifest? {
        if (rawJson.isBlank()) return null
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null

        val schemaVersion = root.optInt("schemaVersion", -1)
        if (schemaVersion != SUPPORTED_SCHEMA_VERSION) return null

        val versionCode = root.optInt("versionCode", -1)
        if (versionCode <= 0) return null

        val versionName = root.optString("versionName", "").trim()
        if (versionName.isEmpty()) return null

        val minSdk = root.optInt("minSdk", 1)
        if (minSdk <= 0) return null

        val forceUpdate = root.optBoolean("forceUpdate", false)
        val changelog = parseChangelog(root.opt("changelog"))

        val apkUrl = root.optString("apkUrl", "").trim()
        if (!isAllowedUpdateUrl(apkUrl)) return null

        val mirrors = parseMirrors(root.optJSONArray("mirrors"))

        val sizeBytes = root.optLong("sizeBytes", -1L)
        if (sizeBytes <= 0L || sizeBytes > MAX_APK_BYTES) return null

        val sha256 = root.optString("sha256", "").trim().lowercase()
        if (!SHA256_REGEX.matches(sha256)) return null

        return AppUpdateManifest(
            schemaVersion = schemaVersion,
            versionCode = versionCode,
            versionName = versionName,
            minSdk = minSdk,
            forceUpdate = forceUpdate,
            changelog = changelog,
            apkUrl = apkUrl,
            mirrors = mirrors,
            sizeBytes = sizeBytes,
            sha256 = sha256,
        )
    }

    fun isAllowedUpdateUrl(rawUrl: String): Boolean {
        val parsed = runCatching { URL(rawUrl.trim()) }.getOrNull() ?: return false
        val protocol = parsed.protocol?.lowercase() ?: return false
        val host = parsed.host?.lowercase().orEmpty()
        if (host.isEmpty()) return false
        return when (protocol) {
            "https" -> true
            "http" -> host == "127.0.0.1" || host == "localhost"
            else -> false
        }
    }

    private fun parseChangelog(raw: Any?): String = when (raw) {
        is JSONArray -> {
            val lines = ArrayList<String>(raw.length())
            for (i in 0 until raw.length()) {
                val line = raw.optString(i, "").trim()
                if (line.isNotEmpty()) lines.add(line)
            }
            lines.joinToString("\n")
        }
        is String -> raw.trim()
        else -> ""
    }

    private fun parseMirrors(array: JSONArray?): List<String> {
        if (array == null || array.length() == 0) return emptyList()
        val list = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val url = array.optString(i, "").trim()
            if (isAllowedUpdateUrl(url)) {
                list.add(url)
            }
        }
        return list
    }
}
