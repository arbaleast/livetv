package com.livetv.android.ui.vod

import com.livetv.android.domain.vod.ui.VodDetailViewState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** P0-2：详情到达即触发分季加载、同季去重与空剧集提示三态。 */
class VodDetailSeasonLoadTest {

    private fun read(path: String): String {
        val file = File(path)
        assertTrue("缺少文件：$path", file.isFile)
        return file.readText()
    }

    @Test
    fun `same season in-flight or failed auto request is not started twice`() {
        assertTrue(
            shouldStartSeasonLoad(
                seasonNumber = 1,
                loadingSeasonNumber = null,
                seasonJobActive = false,
                failedSeasonNumber = null,
                forceRetry = false,
            ),
        )
        assertFalse(
            shouldStartSeasonLoad(
                seasonNumber = 1,
                loadingSeasonNumber = 1,
                seasonJobActive = true,
                failedSeasonNumber = null,
                forceRetry = false,
            ),
        )
        assertTrue(
            shouldStartSeasonLoad(
                seasonNumber = 2,
                loadingSeasonNumber = 1,
                seasonJobActive = true,
                failedSeasonNumber = null,
                forceRetry = false,
            ),
        )
        assertFalse(
            shouldStartSeasonLoad(
                seasonNumber = 1,
                loadingSeasonNumber = null,
                seasonJobActive = false,
                failedSeasonNumber = 1,
                forceRetry = false,
            ),
        )
        assertTrue(
            shouldStartSeasonLoad(
                seasonNumber = 1,
                loadingSeasonNumber = null,
                seasonJobActive = false,
                failedSeasonNumber = 1,
                forceRetry = true,
            ),
        )
    }

    @Test
    fun `empty episode hint stays hidden while loading or metadata still refreshing`() {
        assertEquals(
            VodEpisodeEmptyHint.HOLD_LOADING,
            resolveEpisodeEmptyHint(
                view = VodDetailViewState.CONTENT,
                episodesEmpty = true,
                refreshing = false,
                loadingSeasonNumber = 1,
                hasConfirmedSeasons = true,
            ),
        )
        assertEquals(
            VodEpisodeEmptyHint.HOLD_LOADING,
            resolveEpisodeEmptyHint(
                view = VodDetailViewState.CONTENT,
                episodesEmpty = true,
                refreshing = true,
                loadingSeasonNumber = null,
                hasConfirmedSeasons = true,
            ),
        )
        assertEquals(
            VodEpisodeEmptyHint.NONE,
            resolveEpisodeEmptyHint(
                view = VodDetailViewState.CONTENT,
                episodesEmpty = true,
                refreshing = false,
                loadingSeasonNumber = null,
                hasConfirmedSeasons = false,
            ),
        )
        assertEquals(
            VodEpisodeEmptyHint.SHOW_EMPTY,
            resolveEpisodeEmptyHint(
                view = VodDetailViewState.CONTENT,
                episodesEmpty = true,
                refreshing = false,
                loadingSeasonNumber = null,
                hasConfirmedSeasons = true,
            ),
        )
        assertEquals(
            VodEpisodeEmptyHint.NONE,
            resolveEpisodeEmptyHint(
                view = VodDetailViewState.CONTENT,
                episodesEmpty = false,
                refreshing = false,
                loadingSeasonNumber = null,
                hasConfirmedSeasons = true,
            ),
        )
        assertEquals(
            VodEpisodeEmptyHint.NONE,
            resolveEpisodeEmptyHint(
                view = VodDetailViewState.PROGRESSIVE_LOADING,
                episodesEmpty = true,
                refreshing = true,
                loadingSeasonNumber = null,
                hasConfirmedSeasons = true,
            ),
        )
    }

    @Test
    fun `detail snapshot triggers season load immediately instead of after flow ends`() {
        val source = read(
            "src/main/java/com/livetv/android/ui/vod/VodDetailActivity.kt",
        )
        val snapshotStart = source.indexOf("is VodMetadataCoordinator.Event.Snapshot ->")
        val failureStart = source.indexOf(
            "is VodMetadataCoordinator.Event.Failure ->",
            snapshotStart,
        )
        assertTrue("缺少 Snapshot 分支", snapshotStart >= 0)
        assertTrue("缺少 Failure 分支", failureStart > snapshotStart)
        val snapshotBody = source.substring(snapshotStart, failureStart)
        assertTrue(
            "Snapshot 带 detail 时必须在分支内立即触发季节加载",
            snapshotBody.contains("maybeEnsureSeasonEpisodesLoaded()"),
        )

        val loadStart = source.indexOf("private fun loadDetail(")
        val ensureStart = source.indexOf("private fun maybeEnsureSeasonEpisodesLoaded(", loadStart)
        assertTrue("缺少 loadDetail", loadStart >= 0)
        assertTrue("缺少 maybeEnsureSeasonEpisodesLoaded", ensureStart > loadStart)
        val loadBody = source.substring(loadStart, ensureStart)
        assertFalse(
            "不得在 observe().collect 结束后才触发季节加载",
            loadBody.contains("state.activeSeasonNumber?.let"),
        )
    }

    @Test
    fun `identical title or synopsis does not trigger a second TextView write`() {
        assertFalse(shouldApplyText("庆余年", "庆余年"))
        assertFalse(shouldApplyText("", ""))
        assertTrue(shouldApplyText(null, "庆余年"))
        assertTrue(shouldApplyText("庆余年", "庆余年 第二季"))
        assertTrue(shouldApplyText("庆余年", ""))
    }

    @Test
    fun `detail render short-circuits text and disables item change animations`() {
        val source = read(
            "src/main/java/com/livetv/android/ui/vod/VodDetailActivity.kt",
        )
        assertTrue(
            source.contains("(binding.vodEpisodeRecycler.itemAnimator as? SimpleItemAnimator)"),
        )
        assertTrue(source.contains("supportsChangeAnimations = false"))

        val renderStart = source.indexOf("private fun render()")
        val renderEnd = source.indexOf("private fun bindPoster(", renderStart)
        assertTrue(renderStart >= 0)
        assertTrue(renderEnd > renderStart)
        val render = source.substring(renderStart, renderEnd)
        assertTrue(render.contains("setTextIfChanged(binding.vodDetailTitle, canonicalTitle)"))
        assertTrue(render.contains("setTextIfChanged(binding.vodDetailSynopsis, synopsis)"))
        assertFalse("标题与简介不得在 stage-2 重复整段 setText", render.contains(".text = canonicalTitle"))

        val helperStart = source.indexOf("private fun setTextIfChanged(")
        val helperEnd = source.indexOf("private fun ", helperStart + 1)
        assertTrue(helperStart >= 0)
        assertTrue(helperEnd > helperStart)
        val helper = source.substring(helperStart, helperEnd)
        assertTrue(helper.contains("if (shouldApplyText(view.text, value)) view.text = value"))
    }

    @Test
    fun `detail token is released only after real exit`() {
        assertTrue(shouldReleaseDetailToken(isFinishing = true, isChangingConfigurations = false, token = 1L))
        assertFalse(shouldReleaseDetailToken(isFinishing = true, isChangingConfigurations = true, token = 1L))
        assertFalse(shouldReleaseDetailToken(isFinishing = false, isChangingConfigurations = false, token = 1L))
        assertFalse(shouldReleaseDetailToken(isFinishing = true, isChangingConfigurations = false, token = 0L))
    }

    @Test
    fun `tv catalog onStart resumes visible posters`() {
        val source = read(
            "src/main/java/com/livetv/android/ui/vod/VodCatalogActivity.kt",
        )
        assertTrue(source.contains("override fun onStart()"))
        assertTrue(source.contains("paneController?.resumeVisiblePosterLoads()"))
    }
}
