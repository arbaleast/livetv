package com.livetv.android.domain.vod

import java.net.InetAddress
import java.net.URI
import java.util.Locale

/**
 * 媒体地址安全校验（P1 冻结，纯 Kotlin）。
 *
 * 规则（第 6.1 节）：强制 HTTPS；拒绝非 http(s) 协议；拒绝 `userinfo@`；
 * 拒绝回环、内网、链路本地与未指定地址。只做字面解析，不触发 DNS。
 *
 * 候选产出时校验一次，3xx 重定向落点由 DataSource 逐跳再校验一次。
 * 合成测试使用文档约定的保留网段占位，不引用真实站点。
 */
object VodUrlSafetyPolicy {

    /** 把地址归类为安全或拒绝。任何解析异常都按拒绝处理（fail closed）。 */
    fun classify(rawUrl: String): UrlSafetyState =
        if (isAllowed(rawUrl)) UrlSafetyState.VALIDATED_HTTPS else UrlSafetyState.REJECTED

    /** 是否满足全部安全约束。 */
    fun isAllowed(rawUrl: String): Boolean {
        val url = rawUrl.trim()
        if (url.isEmpty()) return false
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        // 强制 HTTPS：明文 http 与非 http(s) 协议一律拒绝
        if (scheme != "https") return false
        // 拒绝 userinfo@（可能把凭据带到第三方）。
        // P0-3 兜底：带 zone ID 的 IPv6（如 user@[2001:db8::1%25eth0]）时 URI.host 为 null，
        // 仅靠 rawUserInfo 可能漏判，rawAuthority 里出现 @ 一律拒绝。
        if (uri.rawUserInfo != null || uri.rawAuthority?.contains('@') == true) return false
        val host = extractHost(uri)?.lowercase()?.trimEnd('.') ?: return false
        if (host.isEmpty()) return false
        return !isBlockedHost(host)
    }

    /**
     * 校验字面主机名是否属于安全范围，不触发 DNS。
     * 供站点配置检查、HTTP 重定向守卫与 [DnsPinnedSocketConnector] 共用。
     */
    fun isAllowedHost(host: String): Boolean {
        val normalized = host.trim()
            .removePrefix("[")
            .removeSuffix("]")
            .trimEnd('.')
            .lowercase(Locale.US)
        if (normalized.isEmpty()) return false
        return !isBlockedHost(normalized)
    }

    /**
     * 校验 DNS 解析后的地址。任一保留/特殊网段或非 4/16 字节地址均拒绝。
     */
    fun isAllowedResolvedAddress(address: InetAddress): Boolean {
        val bytes = address.address
        return when (bytes.size) {
            4 -> !isBlockedIpv4Bytes(bytes.map { it.toInt() and 0xff })
            16 -> !isBlockedIpv6Bytes(bytes)
            else -> false
        }
    }

    /**
     * 取主机名。`URI.host` 对少数编码形式（如 IPv6 zone `%25`）可能返回 null，
     * 此时从 rawAuthority 兜底解析，保证后续按字面严格判定，绝不因解析失败放行。
     */
    private fun extractHost(uri: URI): String? {
        uri.host?.let { return it }
        val authority = uri.rawAuthority ?: return null
        val withoutUser = authority.substringAfterLast('@')
        if (withoutUser.startsWith("[")) {
            val end = withoutUser.indexOf(']')
            if (end < 0) return null
            return withoutUser.substring(0, end + 1)
        }
        val colon = withoutUser.lastIndexOf(':')
        return if (colon >= 0) withoutUser.substring(0, colon) else withoutUser
    }

    /** 主机名/IP 字面量是否属于拒绝集合。 */
    private fun isBlockedHost(host: String): Boolean {
        val bare = host.removePrefix("[").removeSuffix("]")
        // localhost 及其子域、.local 一律拒绝
        if (bare == "localhost" || bare.endsWith(".localhost") || bare.endsWith(".local")) return true
        // IPv6 字面量：含冒号即按 16 字节规范解析，无法解析则 fail closed
        if (bare.contains(':')) {
            val noZone = bare.substringBefore('%')
            val bytes = parseIpv6(noZone) ?: return true
            return isBlockedIpv6Bytes(bytes)
        }
        // 纯数字主机名（如 2130706433）与 0x 十六进制整数一律拒绝
        if (bare.toLongOrNull() != null) return true
        if (bare.startsWith("0x", ignoreCase = true)) return true
        return isBlockedIpv4Like(bare)
    }

    /**
     * IPv4 字面量判定，含变体加固：
     * - 标准点分四段，按首字节掩码拒绝保留段；
     * - 含前导零（八进制写法，如 0177.0.0.1）或 0x 段视为可疑，直接拒绝；
     * - 非四段或含非数字段不是 IPv4，交回主机名规则（正常域名不受影响）。
     */
    private fun isBlockedIpv4Like(host: String): Boolean {
        val parts = host.split('.')
        // P0-3：非四段的数字式缩写 IPv4（127.1 / 127.0.1 / 10.1 / 0x7f.1）。
        // 每一段都只由数字、前导零八进制或 0x 十六进制组成；合法域名 TLD 不可能
        // 全是这类数字段，因此不会误杀正常域名。
        if (parts.size != 4) {
            return parts.isNotEmpty() && parts.all { isNumericLikeSegment(it) }
        }
        if (parts.any { p -> p.startsWith("0x", ignoreCase = true) }) return true
        if (parts.any { p -> p.length > 1 && p[0] == '0' && p.all { it.isDigit() } }) return true
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it < 0 || it > 255 }) return false
        return isBlockedIpv4Bytes(octets)
    }

    /** 单段是否由数字 / 前导零 / 0x 十六进制构成（缩写 IPv4 的组成单元）。 */
    private fun isNumericLikeSegment(part: String): Boolean {
        if (part.isEmpty()) return false
        if (part.startsWith("0x", ignoreCase = true)) {
            return part.length > 2 && part.substring(2).all {
                it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F'
            }
        }
        return part.all { it.isDigit() }
    }

    /**
     * IPv4 保留/特殊段：
     * 未指定 0/8、私有 10/8、回环 127/8、172.16/12、192.168/16、链路本地 169.254/16；
     * 共享地址 100.64/10、IETF 协议 192.0.0/24、文档 192.0.2/24、基准测试 198.18/15、
     * 文档 198.51.100/24 与 203.0.113/24、组播 224/4、保留 240/4（含 255.255.255.255）。
     */
    private fun isBlockedIpv4Bytes(o: List<Int>): Boolean {
        val a = o[0]
        val b = o[1]
        val c = o[2]
        return when {
            a == 0 -> true
            a == 10 -> true
            a == 127 -> true
            a == 172 && b in 16..31 -> true
            a == 192 && b == 168 -> true
            a == 169 && b == 254 -> true
            a == 100 && b in 64..127 -> true
            a == 192 && b == 0 && (c == 0 || c == 2) -> true
            a == 198 && (b == 18 || b == 19) -> true
            a == 198 && b == 51 && c == 100 -> true
            a == 203 && b == 0 && c == 113 -> true
            a >= 224 -> true
            else -> false
        }
    }

    /**
     * 把 IPv6 字面量规范解析为 16 字节：支持 `::` 压缩与尾部内嵌 IPv4。
     * 任何非法写法返回 null（调用方 fail closed）。
     */
    private fun parseIpv6(input: String): ByteArray? {
        if (input.isEmpty()) return null
        var s = input
        // 尾部内嵌 IPv4（如 ::ffff:127.0.0.1）先展开成两个 16 位段
        val lastColon = s.lastIndexOf(':')
        if (lastColon >= 0) {
            val tail = s.substring(lastColon + 1)
            if (tail.contains('.')) {
                val octets = tail.split('.').map { it.toIntOrNull() ?: return null }
                if (octets.size != 4 || octets.any { it < 0 || it > 255 }) return null
                val hi = (octets[0] shl 8) or octets[1]
                val lo = (octets[2] shl 8) or octets[3]
                s = s.substring(0, lastColon + 1) + hi.toString(16) + ":" + lo.toString(16)
            }
        }
        val result = IntArray(8)
        val doubleColon = s.indexOf("::")
        if (doubleColon >= 0) {
            if (s.indexOf("::", doubleColon + 2) >= 0) return null // 多处 :: 非法
            val leftPart = s.substring(0, doubleColon)
            val rightPart = s.substring(doubleColon + 2)
            val left = if (leftPart.isEmpty()) emptyList() else leftPart.split(':')
            val right = if (rightPart.isEmpty()) emptyList() else rightPart.split(':')
            if (left.size + right.size >= 8) return null // :: 至少要压缩一段
            left.forEachIndexed { i, g -> result[i] = parseHextet(g) ?: return null }
            right.forEachIndexed { i, g -> result[8 - right.size + i] = parseHextet(g) ?: return null }
        } else {
            val groups = s.split(':')
            if (groups.size != 8) return null
            groups.forEachIndexed { i, g -> result[i] = parseHextet(g) ?: return null }
        }
        val bytes = ByteArray(16)
        for (i in 0..7) {
            bytes[i * 2] = (result[i] ushr 8).toByte()
            bytes[i * 2 + 1] = result[i].toByte()
        }
        return bytes
    }

    private fun parseHextet(group: String): Int? {
        if (group.isEmpty() || group.length > 4) return null
        // P0-3：toIntOrNull(16) 会接受 "+1" 这类带符号写法，合法 hextet 只含 0-9a-fA-F，
        // 严格校验字符集后再解析，防止构造异常写法绕过逐字节掩码。
        if (group.any { c -> !(c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F') }) return null
        val value = group.toIntOrNull(16) ?: return null
        return value.takeIf { it in 0..0xffff }
    }

    /** 按字节掩码拒绝 IPv6 保留段，并对 IPv4 映射地址复走 IPv4 判定。 */
    private fun isBlockedIpv6Bytes(b: ByteArray): Boolean {
        // ::（全零，未指定）
        if (b.all { it == 0.toByte() }) return true
        // ::1 回环
        if (b.take(15).all { it == 0.toByte() } && b[15] == 1.toByte()) return true
        val b0 = b[0].toInt() and 0xff
        // ff00::/8（组播）：首字节 0xff
        if (b0 == 0xff) return true
        // fc00::/7（唯一本地）：首字节 0xfc 或 0xfd
        if (b0 == 0xfc || b0 == 0xfd) return true
        // fe80::/10（链路本地）：首字节 0xfe 且次字节高 2 位为 10
        if (b0 == 0xfe && ((b[1].toInt() and 0xff) and 0xc0) == 0x80) return true
        // 2001:db8::/32（文档与示例）
        if (b0 == 0x20 && (b[1].toInt() and 0xff) == 0x01 &&
            (b[2].toInt() and 0xff) == 0x0d && (b[3].toInt() and 0xff) == 0xb8
        ) return true
        // 2001::/32（Teredo）
        if (b0 == 0x20 && (b[1].toInt() and 0xff) == 0x01 &&
            (b[2].toInt() and 0xff) == 0x00 && (b[3].toInt() and 0xff) == 0x00
        ) return true
        // 2002::/16（6to4）
        if (b0 == 0x20 && (b[1].toInt() and 0xff) == 0x02) return true
        // 64:ff9b::/96（NAT64 保留前缀）
        if ((b[0].toInt() and 0xff) == 0x00 &&
            (b[1].toInt() and 0xff) == 0x64 &&
            (b[2].toInt() and 0xff) == 0xff &&
            (b[3].toInt() and 0xff) == 0x9b &&
            b.copyOfRange(4, 12).all { it == 0.toByte() }
        ) return true
        // IPv4 兼容：前 12 字节全零（且非全零地址，全零已在上面拒绝），尾 4 字节复走 IPv4 判定，
        // 例如 ::127.0.0.1（parser 会展开为 ::7f00:1，字节形态仍是前 12 零 + 7f000001）。
        if (b.take(12).all { it == 0.toByte() } && b.drop(12).any { it != 0.toByte() }) {
            return isBlockedIpv4Bytes(listOf(
                b[12].toInt() and 0xff, b[13].toInt() and 0xff,
                b[14].toInt() and 0xff, b[15].toInt() and 0xff,
            ))
        }
        // ::ffff:0:0/96（IPv4 映射）：前 10 字节全零、10/11 字节为 ff，尾部 4 字节复走 IPv4 判定
        if (b.take(10).all { it == 0.toByte() } &&
            (b[10].toInt() and 0xff) == 0xff && (b[11].toInt() and 0xff) == 0xff
        ) {
            return isBlockedIpv4Bytes(listOf(
                b[12].toInt() and 0xff, b[13].toInt() and 0xff,
                b[14].toInt() and 0xff, b[15].toInt() and 0xff,
            ))
        }
        return false
    }
}
