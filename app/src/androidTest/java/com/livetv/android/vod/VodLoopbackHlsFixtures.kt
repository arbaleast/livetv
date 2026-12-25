package com.livetv.android.vod

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 12 条回环验收用例共用的 HLS 播放列表与 AES-128 加密夹具。 */
internal object VodLoopbackHlsFixtures {
    /** 16 字节 ASCII 密钥 0123456789abcdef 的十六进制形态。 */
    val aesKeyHex = "0123456789abcdef0123456789abcdef"

    /** 16 字节 ASCII IV fedcba9876543210 的十六进制形态。 */
    val aesIvHex = "fedcba9876543210fedcba9876543210"

    private val aesKey = aesKeyHex.hexToBytes()
    private val aesIv = aesIvHex.hexToBytes()

    private fun String.hexToBytes(): ByteArray =
        chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    fun masterPlaylist(variantUrl: String): ByteArray =
        buildString {
            append("#EXTM3U\n")
            append("#EXT-X-VERSION:3\n")
            append("#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=320x240\n")
            append(variantUrl).append('\n')
        }.toByteArray(Charsets.US_ASCII)

    fun mediaPlaylist(
        segment: String = "seg0.ts",
        keyUri: String? = null,
        ivHex: String? = null,
        mapUri: String? = null,
    ): ByteArray =
        buildString {
            append("#EXTM3U\n")
            append("#EXT-X-VERSION:3\n")
            append("#EXT-X-TARGETDURATION:10\n")
            append("#EXT-X-MEDIA-SEQUENCE:0\n")
            append("#EXT-X-PLAYLIST-TYPE:VOD\n")
            if (keyUri != null) {
                append("#EXT-X-KEY:METHOD=AES-128,URI=\"$keyUri\"")
                if (ivHex != null) append(",IV=0x$ivHex")
                append('\n')
            }
            if (mapUri != null) {
                append("#EXT-X-MAP:URI=\"$mapUri\"\n")
            }
            append("#EXTINF:10.0,\n")
            append(segment).append('\n')
            append("#EXT-X-ENDLIST\n")
        }.toByteArray(Charsets.US_ASCII)

    /** 与 Media3 AES-128 解密一致的 AES/CBC/PKCS5Padding 加密。 */
    fun encryptAes128(clear: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(aesKey, "AES"),
            IvParameterSpec(aesIv),
        )
        return cipher.doFinal(clear)
    }
}
