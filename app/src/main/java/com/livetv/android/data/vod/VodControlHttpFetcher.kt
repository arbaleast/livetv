package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodHttpMethod
import com.livetv.android.domain.vod.VodRequestPolicy
import com.livetv.android.domain.vod.VodSiteEndpointConfig

/**
 * 极薄控制面 HTTP 同步抓取契约（纯 Kotlin，零 Android 依赖）。
 *
 * 契约要求（实现方与测试替身均须遵守）：
 * 1. **线程安全**：可被多个站点工作线程并发重入调用，不依赖调用方外部加锁。
 * 2. **取消与中断透传**：必须响应调用线程中断（`Thread.currentThread().isInterrupted`），
 *    并透传 `ThreadLocal<VodControlCancellation.Scope>`；取消触发时主动关闭在途连接。
 * 3. **严禁吞掉取消/中断异常**：底层或上层遇到取消/中断信号时不得将其吞为普通成功或静默继续。
 * 4. **隔离底层连接细节**：仅暴露受控同步请求与 [ControlHttpResult]，不暴露 `PinnedControlConnection`
 *    等底层连接类型。
 */
interface VodControlHttpFetcher {
    fun execute(
        url: String,
        policy: VodRequestPolicy,
        endpoint: VodSiteEndpointConfig,
        body: String? = null,
        contentType: String? = null,
    ): ControlHttpResult

    fun get(
        url: String,
        policy: VodRequestPolicy,
        endpoint: VodSiteEndpointConfig,
    ): ControlHttpResult = execute(url, policy.copy(method = VodHttpMethod.GET), endpoint)

    fun post(
        url: String,
        policy: VodRequestPolicy,
        endpoint: VodSiteEndpointConfig,
        body: String,
        contentType: String = "application/json; charset=utf-8",
    ): ControlHttpResult = execute(
        url = url,
        policy = policy.copy(method = VodHttpMethod.POST),
        endpoint = endpoint,
        body = body,
        contentType = contentType,
    )
}
