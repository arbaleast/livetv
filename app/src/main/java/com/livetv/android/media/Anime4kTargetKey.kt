package com.livetv.android.media

/**
 * Anime4K 中间纹理目标键。
 *
 * 4x 清单会在不同 scale 复用了同名 `conv2d_*`，因此键必须同时包含输出尺寸，
 * 否则第二级 2x 目标会与第一级 1x 目标共享同一张纹理。
 */
internal object Anime4kTargetKey {

    fun key(passIndex: Int, save: String, width: Int, height: Int): String =
        if (save == "MAIN") {
            "MAIN_OUT_${passIndex}_${width}x$height"
        } else {
            "${save}_${width}x$height"
        }
}
