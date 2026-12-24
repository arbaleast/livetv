package com.livetv.android.ui.shared.playerloading

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeScheduler : PlayerLoadingScheduler {
    var nowMs: Long = 0L
    private var nextId = 1L
    private val pending = mutableMapOf<Long, Pair<Long, () -> Unit>>()

    override fun nowMs(): Long = nowMs

    override fun postDelayed(delayMs: Long, action: () -> Unit): PlayerLoadingCancelToken {
        val id = nextId++
        pending[id] = nowMs + delayMs to action
        return PlayerLoadingCancelToken { pending.remove(id) }
    }

    fun advanceBy(deltaMs: Long) {
        val target = nowMs + deltaMs
        while (true) {
            val due = pending.entries
                .filter { it.value.first <= target }
                .minByOrNull { it.value.first } ?: break
            pending.remove(due.key)
            nowMs = due.value.first
            due.value.second()
        }
        nowMs = target
    }

    fun pendingCount(): Int = pending.size
}

class PlayerLoadingDebounceControllerTest {

    private fun create(): Pair<FakeScheduler, MutableList<PlayerLoadingRequest?>> {
        val scheduler = FakeScheduler()
        val renders = mutableListOf<PlayerLoadingRequest?>()
        return scheduler to renders
    }

    @Test
    fun initialLoadRendersImmediately() {
        val (scheduler, renders) = create()
        val controller = PlayerLoadingDebounceController(
            scheduler = scheduler,
            onRender = { renders.add(it) },
        )
        val request = PlayerLoadingRequest(
            scene = PlayerLoadingState.INITIAL_LOAD,
            primaryText = "正在加载...",
        )

        controller.request(request)

        assertTrue(controller.isVisible)
        assertEquals(request, controller.currentRequest)
        assertEquals(listOf(request), renders)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun bufferingWaitsForConfirmationDelay() {
        val scheduler = FakeScheduler()
        val renders = mutableListOf<PlayerLoadingRequest?>()
        val controller = PlayerLoadingDebounceController(
            scheduler = scheduler,
            onRender = { renders.add(it) },
        )
        val request = PlayerLoadingRequest(scene = PlayerLoadingState.BUFFERING)

        controller.request(request)
        assertTrue(renders.isEmpty())
        assertFalse(controller.isVisible)

        scheduler.advanceBy(PlayerLoadingDebounceController.DEFAULT_BUFFERING_DELAY_MS - 1L)
        assertTrue(renders.isEmpty())

        scheduler.advanceBy(1L)
        assertEquals(listOf(request), renders)
        assertTrue(controller.isVisible)
    }

    @Test
    fun clearBeforeBufferingDelayNeverShows() {
        val (scheduler, renders) = create()
        val controller = PlayerLoadingDebounceController(
            scheduler = scheduler,
            onRender = { renders.add(it) },
        )

        controller.request(PlayerLoadingRequest(scene = PlayerLoadingState.BUFFERING))
        scheduler.advanceBy(100L)
        controller.clear()
        scheduler.advanceBy(1000L)

        assertTrue(renders.isEmpty())
        assertFalse(controller.isVisible)
    }

    @Test
    fun backgroundLitWaitsForConfirmationDelay() {
        val scheduler = FakeScheduler()
        val renders = mutableListOf<PlayerLoadingRequest?>()
        val controller = PlayerLoadingDebounceController(
            scheduler = scheduler,
            onRender = { renders.add(it) },
        )
        val request = PlayerLoadingRequest(
            scene = PlayerLoadingState.INITIAL_LOAD,
            backgroundLit = true,
        )

        controller.request(request)
        assertTrue(renders.isEmpty())
        scheduler.advanceBy(PlayerLoadingDebounceController.DEFAULT_BUFFERING_DELAY_MS - 1L)
        assertTrue(renders.isEmpty())
        scheduler.advanceBy(1L)
        assertEquals(listOf(request), renders)
    }

    @Test
    fun immediateOverridesConfirmationDelay() {
        val scheduler = FakeScheduler()
        val renders = mutableListOf<PlayerLoadingRequest?>()
        val controller = PlayerLoadingDebounceController(
            scheduler = scheduler,
            onRender = { renders.add(it) },
        )
        val request = PlayerLoadingRequest(
            scene = PlayerLoadingState.BUFFERING,
            backgroundLit = true,
            immediate = true,
        )

        controller.request(request)
        assertEquals(listOf(request), renders)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun hideRespectsMinimumVisibleWindow() {
        val (scheduler, renders) = create()
        val controller = PlayerLoadingDebounceController(
            scheduler = scheduler,
            onRender = { renders.add(it) },
        )
        val request = PlayerLoadingRequest(scene = PlayerLoadingState.INITIAL_LOAD)

        controller.request(request)
        scheduler.advanceBy(120L)
        controller.clear()

        assertTrue(controller.isVisible)
        assertEquals(listOf(request), renders)

        scheduler.advanceBy(PlayerLoadingDebounceController.DEFAULT_MIN_VISIBLE_MS - 120L - 1L)
        assertTrue(controller.isVisible)

        scheduler.advanceBy(1L)
        assertFalse(controller.isVisible)
        assertEquals(listOf<PlayerLoadingRequest?>(request, null), renders)
    }

    @Test
    fun newRequestDuringMinimumWindowCancelsPendingHide() {
        val (scheduler, renders) = create()
        val controller = PlayerLoadingDebounceController(
            scheduler = scheduler,
            onRender = { renders.add(it) },
        )
        val first = PlayerLoadingRequest(scene = PlayerLoadingState.INITIAL_LOAD, primaryText = "起播")
        val second = PlayerLoadingRequest(scene = PlayerLoadingState.RECONNECTING, primaryText = "重试")

        controller.request(first)
        scheduler.advanceBy(120L)
        controller.clear()
        scheduler.advanceBy(50L)
        controller.request(second)
        scheduler.advanceBy(1000L)

        assertTrue(controller.isVisible)
        assertEquals(second, controller.currentRequest)
        assertEquals(listOf(first, second), renders)
    }

    @Test
    fun cancelClearsPendingTasksAndUnmounts() {
        val (scheduler, renders) = create()
        val controller = PlayerLoadingDebounceController(
            scheduler = scheduler,
            onRender = { renders.add(it) },
        )

        controller.request(PlayerLoadingRequest(scene = PlayerLoadingState.BUFFERING))
        controller.cancel()
        scheduler.advanceBy(1000L)

        assertFalse(controller.isVisible)
        assertEquals(0, scheduler.pendingCount())
        assertEquals(listOf<PlayerLoadingRequest?>(null), renders)
        assertNull(controller.currentRequest)
    }

    @Test
    fun resolveTierByContainerSize() {
        assertEquals(LoadingVisualTier.PIP, resolveLoadingVisualTier(120f, 200f))
        assertEquals(LoadingVisualTier.COMPACT, resolveLoadingVisualTier(240f, 360f))
        assertEquals(LoadingVisualTier.FULL, resolveLoadingVisualTier(360f, 800f))
        assertEquals(LoadingVisualTier.PIP, resolveLoadingVisualTier(120f, 200f, LoadingVisualVariant.TV))
        assertEquals(LoadingVisualTier.FULL, resolveLoadingVisualTier(380f, 800f))
        assertEquals(LoadingVisualTier.TV, resolveLoadingVisualTier(420f, 1000f, LoadingVisualVariant.TV))
        assertEquals(LoadingVisualTier.TV, resolveLoadingVisualTier(380f, 600f, LoadingVisualVariant.TV))
    }
}
