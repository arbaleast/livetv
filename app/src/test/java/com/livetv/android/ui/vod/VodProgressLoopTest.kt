package com.livetv.android.ui.vod

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VodProgressLoopTest {

    private class TestOwner : LifecycleOwner {
        private val registry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry

        fun moveTo(state: Lifecycle.State) {
            registry.currentState = state
        }
    }

    @Test
    fun `loop stays alive in created state and starts ticking after started`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val owner = TestOwner()
            owner.moveTo(Lifecycle.State.CREATED)
            var startedCalls = 0
            var ticks = 0
            val job = VodProgressLoop.start(
                scope = this,
                lifecycle = owner.lifecycle,
                dispatcher = dispatcher,
                tickIntervalMs = { 1_000L },
                onStarted = { startedCalls += 1 },
                onTick = { ticks += 1 },
            )

            runCurrent()
            assertTrue("CREATED 期间外层循环必须保持存活", job.isActive)
            assertEquals(0, startedCalls)
            assertEquals(0, ticks)

            // 模拟 API 29+ onStart 之后才派发 ON_START 的真实时序。
            owner.moveTo(Lifecycle.State.STARTED)
            runCurrent()
            assertEquals(1, startedCalls)
            assertEquals(0, ticks)

            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(1, ticks)

            job.cancel()
            runCurrent()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `loop pauses on stop and resumes automatically on next start`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val owner = TestOwner()
            owner.moveTo(Lifecycle.State.CREATED)
            var startedCalls = 0
            var ticks = 0
            val job = VodProgressLoop.start(
                scope = this,
                lifecycle = owner.lifecycle,
                dispatcher = dispatcher,
                tickIntervalMs = { 1_000L },
                onStarted = { startedCalls += 1 },
                onTick = { ticks += 1 },
            )

            owner.moveTo(Lifecycle.State.STARTED)
            runCurrent()
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(1, ticks)

            owner.moveTo(Lifecycle.State.CREATED) // onStop: STARTED -> CREATED
            runCurrent()
            advanceTimeBy(3_000L)
            runCurrent()
            assertEquals(1, ticks)
            assertTrue("退后台后外层协程仍存活，等待再次 STARTED", job.isActive)

            owner.moveTo(Lifecycle.State.STARTED)
            runCurrent()
            assertEquals(2, startedCalls)
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(2, ticks)

            job.cancel()
            runCurrent()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `canceled loop does not tick`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val owner = TestOwner()
            owner.moveTo(Lifecycle.State.STARTED)
            var ticks = 0
            val job = VodProgressLoop.start(
                scope = this,
                lifecycle = owner.lifecycle,
                dispatcher = dispatcher,
                tickIntervalMs = { 1_000L },
                onStarted = {},
                onTick = { ticks += 1 },
            )
            runCurrent()
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(1, ticks)

            job.cancel()
            runCurrent()
            advanceTimeBy(5_000L)
            runCurrent()
            assertEquals(1, ticks)
            assertFalse(job.isActive)
        } finally {
            Dispatchers.resetMain()
        }
    }
}
