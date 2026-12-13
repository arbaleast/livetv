package com.livetv.android.data.cctv

import java.security.MessageDigest
import java.util.Locale
import kotlin.random.Random

/**
 * CCTV VDN 直播鉴权请求头 `auth-key` 的本地生成算法（纯 Kotlin，可 JVM 单测）。
 *
 * 算法（与央视网移动端网页播放器内联 MD5 实现一致）：
 * ```
 * auth-key = hbss + "-" + rand + "-" + md5(channel + hbss + rand + fp)
 * ```
 * 其中：
 * - `hbss` 为毫秒时间戳，须与查询参数一致；
 * - `rand` 必须恰好 3 位数字（官方校验拒绝 1/2/4 位及非数字）；
 * - `fp` 为官方 JS 内硬编码的固定指纹盐，不是设备指纹；
 * - `md5` 为标准 MD5，输出转小写。
 *
 * 该方法只做本地哈希与随机数生成，不联网、不读写存储。
 */
object CctvDnSigner {

    /**
     * 官方网页播放器内联脚本里硬编码的指纹盐（随前端代码一起下发，非用户凭据）。
     * 仅用于与官方网页客户端行为保持一致；换成任意伪造值都会被服务端拒绝。
     */
    internal const val FINGERPRINT_SALT = "4f779c20f6974ccba20e28d63529d0ef"

    /**
     * 生成 `auth-key`。
     *
     * @param channel 频道 id（如 `cctv1`），不含 `cctv:` 前缀。
     * @param hbss 毫秒时间戳，必须与鉴权查询参数一致。
     * @param rand3 3 位随机数；默认现场生成，测试可注入固定值。
     */
    fun authKey(channel: String, hbss: Long, rand3: Int = randomThreeDigits()): String {
        val rand = normalizeThreeDigits(rand3)
        val digest = md5Hex(channel + hbss.toString() + rand + FINGERPRINT_SALT)
        return "$hbss-$rand-$digest"
    }

    /** 生成请求头需要的毫秒时间戳。 */
    fun newHbss(nowMs: Long = System.currentTimeMillis()): Long = nowMs

    /** 把任意整数规范成恰好 3 位十进制字符串（0..999）。 */
    private fun normalizeThreeDigits(value: Int): String =
        (Math.floorMod(value, 1000)).toString().padStart(3, '0')

    private fun randomThreeDigits(): Int = Random.nextInt(1000)

    private fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        val out = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            if (v < 0x10) out.append('0')
            out.append(Integer.toHexString(v))
        }
        return out.toString().lowercase(Locale.US)
    }
}
