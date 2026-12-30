package com.livetv.android.util

/**
 * APK 签名证书摘要兼容性策略（纯 Kotlin，可纯 JVM 单测）。
 *
 * 输入为证书编码字节的 SHA-256 摘要集合。单签名支持密钥轮换历史；多签名要求签名集合
 * 完全一致。任一侧缺少当前签名或出现无法解析的摘要时按 fail-closed 返回不兼容。
 */
object ApkSignaturePolicy {

    data class SigningCertificates(
        val currentSigners: Set<String>,
        val signingCertificateHistory: Set<String> = emptySet(),
        val hasMultipleSigners: Boolean = currentSigners.size > 1,
    )

    private val sha256Regex = Regex("^[0-9a-f]{64}$")

    fun isCompatible(
        installed: SigningCertificates,
        candidate: SigningCertificates,
    ): Boolean {
        val installedCurrent = normalize(installed.currentSigners) ?: return false
        val candidateCurrent = normalize(candidate.currentSigners) ?: return false
        if (installedCurrent.isEmpty() || candidateCurrent.isEmpty()) return false

        val installedMultiple = installed.hasMultipleSigners || installedCurrent.size > 1
        val candidateMultiple = candidate.hasMultipleSigners || candidateCurrent.size > 1
        if (installedMultiple || candidateMultiple) {
            return installedMultiple && candidateMultiple && installedCurrent == candidateCurrent
        }

        val installedRawHistory = normalize(installed.signingCertificateHistory)
        val candidateRawHistory = normalize(candidate.signingCertificateHistory)
        if (installedRawHistory == null && installed.signingCertificateHistory.isNotEmpty()) return false
        if (candidateRawHistory == null && candidate.signingCertificateHistory.isNotEmpty()) return false
        val installedHistory = installedRawHistory?.takeIf { it.isNotEmpty() } ?: installedCurrent
        val candidateHistory = candidateRawHistory?.takeIf { it.isNotEmpty() } ?: candidateCurrent
        if (!installedHistory.containsAll(installedCurrent)) return false
        if (!candidateHistory.containsAll(candidateCurrent)) return false

        val installedSigner = installedCurrent.single()
        val candidateSigner = candidateCurrent.single()
        if (installedSigner == candidateSigner) return true

        return candidateHistory.contains(installedSigner) &&
            candidateHistory.containsAll(installedHistory) &&
            !installedHistory.contains(candidateSigner)
    }

    fun isCompatible(
        installedCurrent: Set<String>,
        installedHistory: Set<String>,
        candidateCurrent: Set<String>,
        candidateHistory: Set<String>,
        installedMultipleSigners: Boolean = false,
        candidateMultipleSigners: Boolean = false,
    ): Boolean = isCompatible(
        installed = SigningCertificates(
            currentSigners = installedCurrent,
            signingCertificateHistory = installedHistory,
            hasMultipleSigners = installedMultipleSigners,
        ),
        candidate = SigningCertificates(
            currentSigners = candidateCurrent,
            signingCertificateHistory = candidateHistory,
            hasMultipleSigners = candidateMultipleSigners,
        ),
    )

    private fun normalize(raw: Set<String>?): Set<String>? {
        if (raw == null) return null
        val normalized = HashSet<String>(raw.size)
        for (value in raw) {
            val digest = value.trim().lowercase()
            if (!sha256Regex.matches(digest)) return null
            normalized.add(digest)
        }
        return normalized
    }
}
