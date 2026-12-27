package com.livetv.android.domain.stream

/**
 * 不可重试的 HTTP 状态码单一权威定义（纯 Kotlin，供 `player/` 与 `media/` 共享）。
 *
 * - `401` 未授权：缺少凭据或凭据过期；
 * - `403` 拒绝访问 / 签名过期 / 防盗链拦截；
 * - `429` 被风控限流。
 */
object StreamHttpStatusPolicy {
    val FAST_FAIL_HTTP_STATUSES: Set<Int> = setOf(401, 403, 429)
}
