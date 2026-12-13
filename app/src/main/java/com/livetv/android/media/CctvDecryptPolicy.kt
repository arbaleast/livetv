package com.livetv.android.media

/**
 * 判断一条 HLS 子请求是否是需要本地解密的加密分片。
 *
 * 央视 cdrm 直播里只有视频分片（`.ts`）的 NAL 载荷被加密；master / media
 * playlist（`.m3u8`）本身是明文文本，必须原样透传，否则播放器连频道列表都读不到。
 * 参考实现同样只对 TS 分片调用解密器。抽成纯 Kotlin 策略是为了可被单元测试覆盖。
 */
object CctvDecryptPolicy {

    /**
     * @param url 请求的完整地址（可带 query / fragment）。
     * @return 仅当路径以 `.ts` 结尾时返回 `true`。
     */
    fun shouldDecrypt(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#')
        return path.endsWith(TS_SUFFIX, ignoreCase = true)
    }

    private const val TS_SUFFIX = ".ts"
}
