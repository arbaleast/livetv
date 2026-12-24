package com.livetv.android.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class Anime4kTargetKeyTest {

    @Test
    fun `4x second stage does not collide with first stage same save name`() {
        val firstStage = Anime4kTargetKey.key(passIndex = 0, save = "conv2d_tf", width = 854, height = 480)
        val secondStage = Anime4kTargetKey.key(passIndex = 17, save = "conv2d_tf", width = 1708, height = 960)

        assertNotEquals(firstStage, secondStage)
    }

    @Test
    fun `same save name and same size keep reusing one target`() {
        val first = Anime4kTargetKey.key(passIndex = 0, save = "conv2d_tf", width = 640, height = 360)
        val second = Anime4kTargetKey.key(passIndex = 8, save = "conv2d_tf", width = 640, height = 360)

        assertEquals(first, second)
    }

    @Test
    fun `MAIN target keys include pass index and output size`() {
        val first = Anime4kTargetKey.key(passIndex = 7, save = "MAIN", width = 640, height = 360)
        val second = Anime4kTargetKey.key(passIndex = 8, save = "MAIN", width = 640, height = 360)
        val scaled = Anime4kTargetKey.key(passIndex = 7, save = "MAIN", width = 1280, height = 720)

        assertNotEquals(first, second)
        assertNotEquals(first, scaled)
    }
}
