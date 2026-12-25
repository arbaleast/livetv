package com.livetv.android.media

import android.net.TestUri
import androidx.media3.datasource.DataSpec

internal fun dataSpec(
    url: String,
    position: Long = 0L,
    length: Long = -1L,
): DataSpec = DataSpec(TestUri(url), position, length)
