package com.livetv.android.data.update

import org.junit.Assert.assertEquals
import org.junit.Test

class AppUpdateSpeedEstimatorTest {

    @Test
    fun `speed uses the sliding window byte delta over elapsed time`() {
        val estimator = AppUpdateSpeedEstimator()

        assertEquals(0L, estimator.onProgress(downloadedBytes = 0L, elapsedMs = 0L))
        assertEquals(500_000L, estimator.onProgress(downloadedBytes = 250_000L, elapsedMs = 500L))
        assertEquals(500_000L, estimator.onProgress(downloadedBytes = 500_000L, elapsedMs = 1_000L))
        assertEquals(500_000L, estimator.onProgress(downloadedBytes = 750_000L, elapsedMs = 1_500L))
        assertEquals(500_000L, estimator.onProgress(downloadedBytes = 1_000_000L, elapsedMs = 2_000L))
        assertEquals(500_000L, estimator.onProgress(downloadedBytes = 1_250_000L, elapsedMs = 2_500L))
    }

    @Test
    fun `no byte progress inside the window reports zero`() {
        val estimator = AppUpdateSpeedEstimator()

        estimator.onProgress(downloadedBytes = 100_000L, elapsedMs = 0L)
        estimator.onProgress(downloadedBytes = 200_000L, elapsedMs = 500L)
        estimator.onProgress(downloadedBytes = 300_000L, elapsedMs = 1_000L)
        estimator.onProgress(downloadedBytes = 300_000L, elapsedMs = 1_500L)
        estimator.onProgress(downloadedBytes = 300_000L, elapsedMs = 2_000L)
        assertEquals(50_000L, estimator.onProgress(downloadedBytes = 300_000L, elapsedMs = 2_500L))
        assertEquals(0L, estimator.onProgress(downloadedBytes = 300_000L, elapsedMs = 3_000L))
    }

    @Test
    fun `short sample span keeps the last valid speed`() {
        val estimator = AppUpdateSpeedEstimator()

        assertEquals(0L, estimator.onProgress(downloadedBytes = 0L, elapsedMs = 0L))
        assertEquals(0L, estimator.onProgress(downloadedBytes = 100_000L, elapsedMs = 200L))
        assertEquals(600_000L, estimator.onProgress(downloadedBytes = 300_000L, elapsedMs = 500L))
        assertEquals(600_000L, estimator.onProgress(downloadedBytes = 400_000L, elapsedMs = 800L))
        assertEquals(600_000L, estimator.onProgress(downloadedBytes = 600_000L, elapsedMs = 1_000L))
    }

    @Test
    fun `reset clears samples and the last reported speed`() {
        val estimator = AppUpdateSpeedEstimator()
        estimator.onProgress(downloadedBytes = 500_000L, elapsedMs = 0L)
        estimator.onProgress(downloadedBytes = 1_000_000L, elapsedMs = 500L)

        estimator.reset()

        assertEquals(0L, estimator.onProgress(downloadedBytes = 2_000_000L, elapsedMs = 600L))
        assertEquals(1_000_000L, estimator.onProgress(downloadedBytes = 2_500_000L, elapsedMs = 1_100L))
    }
}
