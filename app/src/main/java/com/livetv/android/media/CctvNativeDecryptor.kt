package com.livetv.android.media

/**
 * CCTV 直播分片本地解密的 native 桥接。
 *
 * 对应的 native 实现是一份由官方 H5E wasm 转成的 C（wasm2c），以预编译
 * `libcctvdecrypt.so` 随 arm64-v8a 分包入库。JNI 层暴露的入口：输入完整
 * 加密 MPEG-TS 分片，输出解密后的字节流。
 *
 * 为什么放在 `media/`：它是分片字节进入播放器前的一道转换，与
 * [ScopedHeaderDataSourceFactory] 同属 Media3 DataSource 扩展边界，不污染
 * 纯 Kotlin 的策略层与播放状态机。
 *
 * 走 `System.loadLibrary` 而非 CMake 外部构建，是为了让构建不依赖本机 NDK /
 * CMake 安装——与 `libs/sherpa-onnx-*.aar` 二进制入库的取舍一致。
 */
internal object CctvNativeDecryptor {

    private val available: Boolean by lazy {
        try {
            System.loadLibrary("cctvdecrypt")
            true
        } catch (e: UnsatisfiedLinkError) {
            false
        } catch (e: SecurityException) {
            false
        }
    }

    /** native 库是否可用；不可用时解密 DataSource 回退为透传。 */
    fun isAvailable(): Boolean = available

    /**
     * 解密一个完整 TS 分片。
     *
     * @return 解密后的字节流；native 判定「无需解密 / 解密失败」时返回 `null`，
     *   调用方据此回退透传原始分片，保证不阻塞播放。
     */
    fun decrypt(transportStream: ByteArray): ByteArray? {
        if (!available) return null
        return try {
            decryptTransportStream(transportStream)
        } catch (e: Throwable) {
            // native trap 或 JNI 异常一律降级为透传，不把异常抛进播放链路。
            null
        }
    }

    /**
     * 解密一个点播（h5e / enc 通道）TS 分片。
     *
     * 点播通道使用同源 wasm 的 VOD 导出族与会话参数，与直播分开入口；
     * 判定「无需解密 / 解密失败」时同样返回 `null`，由调用方透传原始分片。
     */
    fun decryptVod(transportStream: ByteArray): ByteArray? {
        if (!available) return null
        return try {
            decryptVodTransportStream(transportStream)
        } catch (e: Throwable) {
            null
        }
    }

    /** 切台时通知 native 释放线程上下文，避免会话状态串台。 */
    fun releaseNativeThreadContext() {
        if (!available) return
        try {
            releaseThreadContext()
        } catch (e: Throwable) {
            // 清理失败不影响播放，忽略。
        }
    }

    // 以下 external 名称与 libcctvdecrypt.so 的 JNI 导出符号一一对应。
    private external fun decryptTransportStream(transportStream: ByteArray): ByteArray?
    private external fun decryptVodTransportStream(transportStream: ByteArray): ByteArray?
    private external fun cancelPendingDecrypts()
    private external fun releaseThreadContext()
}
