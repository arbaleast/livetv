package com.livetv.android.media

import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** N4：生产预取必须复用不自动跟随重定向的安全数据源，并逐跳拒绝回环/内网落点。 */
class VodPrefetchSecurityWiringTest {

    @Test
    fun `production prefetch upstream uses non redirecting scoped factory`() {
        val coordinator = File(
            "src/main/java/com/livetv/android/ui/vod/VodPlaybackCoordinator.kt",
        ).readText(Charsets.UTF_8)
        assertTrue(coordinator.contains("upstreamFactory = buildVodPrefetchUpstreamFactory()"))
        assertTrue(
            "预取不得继续使用默认 DefaultHttpDataSource 自动跟随",
            !coordinator.contains("upstreamFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()"),
        )
        assertTrue(coordinator.contains("ScopedHeaderDataSourceFactory("))
        assertTrue(coordinator.contains("VodNonRedirectingHttpDataSourceFactory("))
        assertTrue(coordinator.contains("requireHttps = true"))
        assertTrue(coordinator.contains("urlSafetyCheck = { VodUrlSafetyPolicy.isAllowed(it) }"))
    }

    @Test
    fun `same protocol https redirects to loopback or private addresses are rejected`() {
        val safety: (String) -> Boolean = { VodUrlSafetyPolicy.isAllowed(it) }
        val base = "https://origin.example.test/start.m3u8"
        listOf(
            "https://127.0.0.1/seg.ts",
            "https://10.0.0.1/seg.ts",
            "https://192.168.1.20/seg.ts",
            "https://[::1]/seg.ts",
        ).forEach { target ->
            assertNull(
                "预取同协议跳转不得落到本地/内网: $target",
                VodRedirectGuard.resolve(
                    baseUrl = base,
                    location = target,
                    responseCode = 302,
                    requireHttps = true,
                    urlSafetyCheck = safety,
                    allowedHostSuffixes = emptySet(),
                ),
            )
        }
        assertTrue(
            "公网 HTTPS 落点仍应允许",
            VodRedirectGuard.resolve(
                baseUrl = base,
                location = "https://cdn.example.test/seg.ts",
                responseCode = 302,
                requireHttps = true,
                urlSafetyCheck = safety,
                allowedHostSuffixes = emptySet(),
            ) == "https://cdn.example.test/seg.ts",
        )
    }
}
