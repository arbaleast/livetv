package com.livetv.android.domain.vod

import com.livetv.android.domain.stream.StreamResolveError

/**
 * C 阶段失败归因码。
 *
 * 只输出固定白名单码形（与 [VodTraceRecorder] 的 errorClass 校验一致），
 * 不携带 URL、查询串、Token、Cookie 或上游正文。
 */
fun VodResolveResult.Failure.traceErrorClass(): String =
    detailCode?.takeIf { it.isNotBlank() } ?: error.traceErrorClass()

fun StreamResolveError.traceErrorClass(): String = when (this) {
    StreamResolveError.UNSUPPORTED_SOURCE -> "unsupported_source"
    StreamResolveError.NO_PLAYABLE_SOURCE -> "no_playable_source"
    StreamResolveError.HTTP_FORBIDDEN -> "http_forbidden"
    StreamResolveError.HTTP_NOT_FOUND -> "http_not_found"
    StreamResolveError.HTTP_RATE_LIMITED -> "http_rate_limited"
    StreamResolveError.PARSE_ERROR -> "parse_error"
    StreamResolveError.NETWORK_ERROR -> "network_error"
    StreamResolveError.AUTH_UNAVAILABLE -> "auth_unavailable"
}

fun VodSiteError.traceErrorClass(): String = when (this) {
    VodSiteError.NetworkUnavailable -> "network_error"
    is VodSiteError.Timeout -> "timeout"
    is VodSiteError.HttpStatus -> when {
        code == 401 -> "auth_unavailable"
        code == 403 -> "http_forbidden"
        code == 404 -> "http_not_found"
        code == 429 -> "http_429"
        code in 500..599 -> "http_5xx"
        else -> "http_$code"
    }
    is VodSiteError.TlsOrSafetyReject -> "safety_rejected"
    is VodSiteError.ContractMismatch -> "contract_mismatch"
    VodSiteError.GeoOrRoleBlocked -> "geo_or_role_blocked"
    VodSiteError.SignedUrlExpired -> "signed_url_expired"
    is VodSiteError.AmbiguousMatch -> "ambiguous_match"
    VodSiteError.NoTrustedMatch -> "no_trusted_match"
    VodSiteError.EmptyPlayableSources -> "empty_source"
}

fun VodSiteError.httpCodeOrNull(): Int? = (this as? VodSiteError.HttpStatus)?.code

fun VodResolveResult.Failure.httpCodeOrNull(): Int? = httpCode
