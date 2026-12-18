package com.livetv.android.domain.stream

/**
 * 4K 轮播池只读接口（纯 Kotlin）。
 *
 * `data/cctv` 的 `Cctv4kVodPoolLoader` 实现本接口并注入给原生解析器与 WebView 兜底，
 * 两侧只依赖 domain 抽象，互不引用，从而切断取池数据对 `webplayer` 的反向依赖。
 */
fun interface Cctv4kVodPoolProvider {
    fun loadPool(): List<Cctv4kVodItem>
}
