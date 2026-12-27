package com.livetv.android.domain.vod

import kotlin.math.abs

/**
 * 纯 Kotlin、零 Android 依赖的点播 HLS 静态 Media Playlist 切片级插播广告无损过滤器（Fail-Closed）。
 *
 * - 仅处理静态点播 Media Playlist（必须含 `#EXTINF:` 与 `#EXT-X-ENDLIST`，且不含 `#EXT-X-STREAM-INF:`）。
 * - 直播、动态清单、Master Playlist 或不含 `#EXT-X-DISCONTINUITY` 的清单原样透传。
 * - 严格保留 `#EXT-X-MEDIA-SEQUENCE`、行尾风格（`\r\n` / `\n`）及无关头部标签顺序。
 */
object VodHlsPlaylistSanitizer {

    const val MAX_PLAYLIST_BYTES: Int = 2 * 1024 * 1024
    private const val STRATEGY_A_MAX_DURATION_SEC: Double = 60.0
    private const val STRATEGY_B_MAX_DURATION_SEC: Double = 45.0
    private const val STRATEGY_B_MAX_RATIO: Double = 0.10
    private const val STRATEGY_C_MAX_DURATION_SEC: Double = 30.0
    private const val STRATEGY_C_MAX_RATIO: Double = 0.05
    private const val STRATEGY_C_MAIN_BLOCK_MIN_SEC: Double = 120.0
    private const val STRATEGY_C_MAIN_BLOCK_MIN_RATIO: Double = 0.10
    private const val STRATEGY_C_MAIN_MIN_SEGMENTS: Int = 20
    private const val GRID_ALIGN_TOLERANCE_SEC: Double = 0.002
    private const val GRID_DEVIATE_THRESHOLD_SEC: Double = 0.004
    private val STANDARD_FRAME_GRIDS: List<Double> = listOf(0.04, 1.0 / 30.0, 1.0 / 24.0)

    private val EXTINF_DURATION_REGEX = Regex("^#EXTINF:([0-9]+(?:\\.[0-9]+)?)")
    private val TRAILING_DIGITS_REGEX = Regex("^(.*?)(\\d+)(\\.[^./?#]+)?$")

    data class SanitizeResult(
        val playlistText: String,
        val modified: Boolean,
        val strippedIslandCount: Int = 0,
        val strippedSegmentCount: Int = 0,
        val strippedDurationSec: Double = 0.0,
    )

    private data class SegmentSignature(
        val dirPrefix: String,
        val namePrefix: String,
    )

    private data class SegmentInfo(
        val durationSec: Double,
        val uri: String,
        val signature: SegmentSignature,
        val trailingNumber: Long?,
    )

    private data class DiscontinuityBlock(
        val index: Int,
        val lines: MutableList<String> = mutableListOf(),
        val segments: MutableList<SegmentInfo> = mutableListOf(),
        var hasKey: Boolean = false,
        var hasMap: Boolean = false,
        var hasByteRange: Boolean = false,
        var entryKeyState: String? = null,
        var exitKeyState: String? = null,
        var precededByDiscontinuity: Boolean = false,
        var followedByDiscontinuity: Boolean = false,
        var hasExplicitAdComment: Boolean = false,
        var explicitAdCommentLine: String? = null,
    ) {
        val totalDurationSec: Double
            get() = segments.sumOf { it.durationSec }

        fun dominantSignature(): SegmentSignature? {
            if (segments.isEmpty()) return null
            val durationBySig = LinkedHashMap<SegmentSignature, Double>()
            for (seg in segments) {
                durationBySig[seg.signature] = (durationBySig[seg.signature] ?: 0.0) + seg.durationSec
            }
            return durationBySig.maxByOrNull { it.value }?.key
        }

        fun uriFingerprint(): List<String> = segments.map { it.uri }
    }

    fun sanitize(rawPlaylist: String): SanitizeResult {
        if (rawPlaylist.isEmpty()) return SanitizeResult(rawPlaylist, modified = false)
        // 前置透传门禁（Fail-Closed）
        if (!rawPlaylist.contains("#EXTINF:") ||
            !rawPlaylist.contains("#EXT-X-ENDLIST") ||
            rawPlaylist.contains("#EXT-X-STREAM-INF:") ||
            !rawPlaylist.contains("#EXT-X-DISCONTINUITY")
        ) {
            return SanitizeResult(rawPlaylist, modified = false)
        }

        val lineEnding = if (rawPlaylist.contains("\r\n")) "\r\n" else "\n"
        val endsWithNewline = rawPlaylist.endsWith("\n")
        val rawLines = rawPlaylist.split("\n").map { it.trimEnd('\r') }
        val lines = if (endsWithNewline && rawLines.isNotEmpty() && rawLines.last().isEmpty()) {
            rawLines.dropLast(1)
        } else {
            rawLines
        }

        val headerLines = mutableListOf<String>()
        val footerLines = mutableListOf<String>()
        val blocks = mutableListOf<DiscontinuityBlock>()

        var currentKeyState: String? = null
        var inBody = false
        var inFooter = false
        var currentBlock = DiscontinuityBlock(index = 0)
        var pendingExtinfDuration: Double? = null
        var pendingAdComment: String? = null

        for (line in lines) {
            val trimmed = line.trim()
            if (inFooter) {
                footerLines.add(line)
                continue
            }
            if (trimmed == "#EXT-X-ENDLIST") {
                if (inBody) {
                    currentBlock.exitKeyState = currentKeyState
                    blocks.add(currentBlock)
                }
                inFooter = true
                footerLines.add(line)
                continue
            }

            if (!inBody) {
                if (trimmed.startsWith("#EXT-X-KEY:")) {
                    currentKeyState = trimmed
                }
                if (trimmed.startsWith("#EXTINF:") ||
                    trimmed == "#EXT-X-DISCONTINUITY" ||
                    isExplicitAdInjectedComment(trimmed)
                ) {
                    inBody = true
                    currentBlock = DiscontinuityBlock(index = 0, entryKeyState = currentKeyState)
                } else {
                    headerLines.add(line)
                    continue
                }
            }

            if (isExplicitAdInjectedComment(trimmed)) {
                pendingAdComment = line
                continue
            }

            if (trimmed == "#EXT-X-DISCONTINUITY") {
                if (currentBlock.lines.isEmpty() && blocks.isEmpty()) {
                    // 清单首个切片前就出现 DISCONTINUITY
                    currentBlock.precededByDiscontinuity = true
                    if (pendingAdComment != null) {
                        currentBlock.hasExplicitAdComment = true
                        currentBlock.explicitAdCommentLine = pendingAdComment
                        pendingAdComment = null
                    }
                } else {
                    currentBlock.followedByDiscontinuity = true
                    currentBlock.exitKeyState = currentKeyState
                    blocks.add(currentBlock)
                    currentBlock = DiscontinuityBlock(
                        index = blocks.size,
                        entryKeyState = currentKeyState,
                        precededByDiscontinuity = true,
                        hasExplicitAdComment = pendingAdComment != null,
                        explicitAdCommentLine = pendingAdComment,
                    )
                    pendingAdComment = null
                }
                pendingExtinfDuration = null
                continue
            }

            if (pendingAdComment != null) {
                // 注释行后未紧跟 DISCONTINUITY，原样放回当前块
                currentBlock.lines.add(pendingAdComment)
                pendingAdComment = null
            }

            if (trimmed.startsWith("#EXT-X-KEY:")) {
                currentBlock.hasKey = true
                currentKeyState = trimmed
            } else if (trimmed.startsWith("#EXT-X-MAP:")) {
                currentBlock.hasMap = true
            } else if (trimmed.startsWith("#EXT-X-BYTERANGE:")) {
                currentBlock.hasByteRange = true
            }

            currentBlock.lines.add(line)

            if (trimmed.startsWith("#EXTINF:")) {
                pendingExtinfDuration = parseExtinfDuration(trimmed)
            } else if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                val duration = pendingExtinfDuration ?: 0.0
                pendingExtinfDuration = null
                val (sig, num) = parseSegmentUri(trimmed)
                currentBlock.segments.add(
                    SegmentInfo(
                        durationSec = duration,
                        uri = trimmed,
                        signature = sig,
                        trailingNumber = num,
                    ),
                )
            }
        }

        if (!inFooter && inBody) {
            currentBlock.exitKeyState = currentKeyState
            blocks.add(currentBlock)
        }

        if (blocks.size < 2) {
            return SanitizeResult(rawPlaylist, modified = false)
        }

        // 计算主内容基线（总时长占比最高的目录+前缀组合）
        val durationBySig = LinkedHashMap<SegmentSignature, Double>()
        var totalPlaylistDuration = 0.0
        for (block in blocks) {
            for (seg in block.segments) {
                totalPlaylistDuration += seg.durationSec
                durationBySig[seg.signature] = (durationBySig[seg.signature] ?: 0.0) + seg.durationSec
            }
        }
        val mainBaselineEntry = durationBySig.maxByOrNull { it.value }
            ?: return SanitizeResult(rawPlaylist, modified = false)
        val mainBaseline = mainBaselineEntry.key
        if (totalPlaylistDuration <= 0.0) {
            return SanitizeResult(rawPlaylist, modified = false)
        }
        val isHashStream = mainBaselineEntry.value < totalPlaylistDuration * 0.50

        // 统计非空块的 URI 列表重复次数（供策略 B 强佐证）
        val fingerprintCounts = HashMap<List<String>, Int>()
        for (block in blocks) {
            val fp = block.uriFingerprint()
            if (fp.isNotEmpty()) {
                fingerprintCounts[fp] = (fingerprintCounts[fp] ?: 0) + 1
            }
        }

        fun isHashMainBlock(block: DiscontinuityBlock): Boolean {
            val dur = block.totalDurationSec
            return dur >= STRATEGY_C_MAIN_BLOCK_MIN_SEC || dur >= totalPlaylistDuration * STRATEGY_C_MAIN_BLOCK_MIN_RATIO
        }

        val hashMainSegments = if (isHashStream) {
            blocks.filter { isHashMainBlock(it) }.flatMap { it.segments }
        } else {
            emptyList()
        }
        val strategyCEnabled = isHashStream && hashMainSegments.size >= STRATEGY_C_MAIN_MIN_SEGMENTS

        fun isMainBlock(block: DiscontinuityBlock): Boolean =
            if (strategyCEnabled) {
                isHashMainBlock(block)
            } else {
                block.segments.isNotEmpty() && block.dominantSignature() == mainBaseline
            }

        // 策略 C 佐证 C1：非主内容短块的毫秒量化时长序列指纹计数
        val durationFpCounts = HashMap<List<Long>, Int>()
        if (strategyCEnabled) {
            for (block in blocks) {
                if (isHashMainBlock(block)) continue
                val dur = block.totalDurationSec
                if (dur > 0.0 && dur <= STRATEGY_C_MAX_DURATION_SEC && block.segments.size >= 2) {
                    val fp = durationFingerprint(block)
                    if (isNonDegenerateDurationFingerprint(fp)) {
                        durationFpCounts[fp] = (durationFpCounts[fp] ?: 0) + 1
                    }
                }
            }
        }

        // 策略 C 佐证 C2：主内容锁定的标准帧率时间网格
        val lockedMainGrids = if (strategyCEnabled) {
            STANDARD_FRAME_GRIDS.filter { grid ->
                alignmentRatio(hashMainSegments, grid) >= 0.95
            }
        } else {
            emptyList()
        }

        val strippedIndices = HashSet<Int>()
        for (i in blocks.indices) {
            val block = blocks[i]
            if (block.segments.isEmpty()) continue
            if (isMainBlock(block)) continue
            // 硬安全条件 2：段内不含 KEY / MAP / BYTERANGE
            if (block.hasKey || block.hasMap || block.hasByteRange) continue
            // 硬安全条件 3：前后两侧生效 KEY 状态完全一致
            val prevKey = if (i > 0) blocks[i - 1].exitKeyState else block.entryKeyState
            val nextKey = if (i + 1 < blocks.size) blocks[i + 1].entryKeyState else block.exitKeyState
            if (prevKey != block.entryKeyState || block.exitKeyState != nextKey || prevKey != nextKey) {
                continue
            }

            val dur = block.totalDurationSec
            // 策略 A：显式注入标记 + <= 60s
            val hitStrategyA = block.hasExplicitAdComment &&
                block.precededByDiscontinuity &&
                dur > 0.0 &&
                dur <= STRATEGY_A_MAX_DURATION_SEC

            // 策略 B：纯结构孤岛
            var hitStrategyB = false
            if (!hitStrategyA &&
                !strategyCEnabled &&
                block.precededByDiscontinuity &&
                block.followedByDiscontinuity &&
                dur > 0.0 &&
                dur <= STRATEGY_B_MAX_DURATION_SEC &&
                dur < totalPlaylistDuration * STRATEGY_B_MAX_RATIO
            ) {
                val prevMain = (i - 1 downTo 0).firstOrNull { isMainBlock(blocks[it]) }?.let { blocks[it] }
                val nextMain = (i + 1 until blocks.size).firstOrNull { isMainBlock(blocks[it]) }?.let { blocks[it] }
                if (prevMain != null && nextMain != null) {
                    val prevNum = prevMain.segments.lastOrNull()?.trailingNumber
                    val nextNum = nextMain.segments.firstOrNull()?.trailingNumber
                    val sequentialContinuity = prevNum != null && nextNum != null && prevNum + 1L == nextNum
                    val repeatedIsland = (fingerprintCounts[block.uriFingerprint()] ?: 0) >= 2
                    if (sequentialContinuity || repeatedIsland) {
                        hitStrategyB = true
                    }
                }
            }

            // 策略 C：无注释随机哈希流中插岛 / 片尾贴片（时长序列指纹复现 或 对称帧率网格互斥突变）
            var hitStrategyC = false
            if (!hitStrategyA &&
                !hitStrategyB &&
                strategyCEnabled &&
                block.precededByDiscontinuity &&
                dur > 0.0 &&
                dur <= STRATEGY_C_MAX_DURATION_SEC &&
                dur < totalPlaylistDuration * STRATEGY_C_MAX_RATIO &&
                block.segments.size >= 2
            ) {
                val hasPrevMain = (i - 1 downTo 0).any { isHashMainBlock(blocks[it]) }
                val hasNextMain = (i + 1 until blocks.size).any { isHashMainBlock(blocks[it]) }
                val isMidRoll = hasPrevMain && hasNextMain && block.followedByDiscontinuity
                val isPostRoll = hasPrevMain && !hasNextMain && i == blocks.lastIndex
                if (isMidRoll || isPostRoll) {
                    val fp = durationFingerprint(block)
                    val hitC1 = isNonDegenerateDurationFingerprint(fp) && (durationFpCounts[fp] ?: 0) >= 2
                    val hitC2 = !hitC1 && matchesFrameRateGridMutation(block.segments, hashMainSegments, lockedMainGrids)
                    if (hitC1 || hitC2) {
                        hitStrategyC = true
                    }
                }
            }

            if (hitStrategyA || hitStrategyB || hitStrategyC) {
                strippedIndices.add(i)
            }
        }

        if (strippedIndices.isEmpty()) {
            return SanitizeResult(rawPlaylist, modified = false)
        }

        // 硬安全条件 1 兜底：删除后必须至少保留一个主内容块
        val remainingMainCount = blocks.indices.count { it !in strippedIndices && isMainBlock(blocks[it]) }
        if (remainingMainCount == 0) {
            return SanitizeResult(rawPlaylist, modified = false)
        }

        // 重建清洗后的播放列表，消除包夹广告岛的成对 DISCONTINUITY
        val outputLines = mutableListOf<String>()
        outputLines.addAll(headerLines)

        var lastEmittedBlockIndex: Int? = null
        var strippedSegmentCount = 0
        var strippedDurationSec = 0.0

        for (i in blocks.indices) {
            val block = blocks[i]
            if (i in strippedIndices) {
                strippedSegmentCount += block.segments.size
                strippedDurationSec += block.totalDurationSec
                continue
            }
            if (lastEmittedBlockIndex != null) {
                val prevIdx = lastEmittedBlockIndex
                val hadStrippedBetween = (prevIdx + 1 until i).any { it in strippedIndices }
                if (!hadStrippedBetween && block.precededByDiscontinuity) {
                    if (block.explicitAdCommentLine != null) {
                        outputLines.add(block.explicitAdCommentLine!!)
                    }
                    outputLines.add("#EXT-X-DISCONTINUITY")
                }
            } else if (block.precededByDiscontinuity && i == 0) {
                if (block.explicitAdCommentLine != null) {
                    outputLines.add(block.explicitAdCommentLine!!)
                }
                outputLines.add("#EXT-X-DISCONTINUITY")
            }
            outputLines.addAll(block.lines)
            lastEmittedBlockIndex = i
        }

        outputLines.addAll(footerLines)

        val rebuilt = buildString {
            for (idx in outputLines.indices) {
                if (idx > 0) append(lineEnding)
                append(outputLines[idx])
            }
            if (endsWithNewline) append(lineEnding)
        }

        return SanitizeResult(
            playlistText = rebuilt,
            modified = true,
            strippedIslandCount = strippedIndices.size,
            strippedSegmentCount = strippedSegmentCount,
            strippedDurationSec = strippedDurationSec,
        )
    }

    private fun isExplicitAdInjectedComment(trimmedLine: String): Boolean {
        if (!trimmedLine.startsWith("#")) return false
        val body = trimmedLine.substring(1).trimStart()
        return body.startsWith("ppvod-ad-injected", ignoreCase = true)
    }

    private fun parseExtinfDuration(trimmedLine: String): Double {
        val match = EXTINF_DURATION_REGEX.find(trimmedLine) ?: return 0.0
        val parsed = match.groupValues.getOrNull(1)?.toDoubleOrNull() ?: 0.0
        return if (parsed.isFinite() && parsed >= 0.0) parsed else 0.0
    }

    private fun parseSegmentUri(uri: String): Pair<SegmentSignature, Long?> {
        val withoutQuery = uri.substringBefore('?').substringBefore('#')
        val lastSlash = withoutQuery.lastIndexOf('/')
        val dirPrefix = if (lastSlash >= 0) withoutQuery.substring(0, lastSlash + 1) else ""
        val fileName = if (lastSlash >= 0) withoutQuery.substring(lastSlash + 1) else withoutQuery
        val match = TRAILING_DIGITS_REGEX.find(fileName)
        return if (match != null) {
            val prefix = match.groupValues[1]
            val num = match.groupValues[2].toLongOrNull()
            SegmentSignature(dirPrefix, prefix) to num
        } else {
            val baseName = fileName.substringBeforeLast('.')
            SegmentSignature(dirPrefix, baseName) to null
        }
    }

    private fun durationFingerprint(block: DiscontinuityBlock): List<Long> =
        block.segments.map { kotlin.math.round(it.durationSec * 1000.0).toLong() }

    private fun isNonDegenerateDurationFingerprint(fp: List<Long>): Boolean =
        fp.toSet().size >= 2 || fp.any { it % 1000L != 0L }

    private fun gridResidual(durationSec: Double, stepSec: Double): Double =
        abs(durationSec - kotlin.math.round(durationSec / stepSec) * stepSec)

    private fun alignmentRatio(segments: List<SegmentInfo>, stepSec: Double): Double {
        if (segments.isEmpty()) return 0.0
        val aligned = segments.count { gridResidual(it.durationSec, stepSec) <= GRID_ALIGN_TOLERANCE_SEC }
        return aligned.toDouble() / segments.size.toDouble()
    }

    private fun matchesFrameRateGridMutation(
        candidateSegments: List<SegmentInfo>,
        mainSegments: List<SegmentInfo>,
        lockedMainGrids: List<Double>,
    ): Boolean {
        if (candidateSegments.isEmpty() || lockedMainGrids.isEmpty()) return false
        for (mainGrid in lockedMainGrids) {
            val deviatedCount = candidateSegments.count {
                gridResidual(it.durationSec, mainGrid) > GRID_DEVIATE_THRESHOLD_SEC
            }
            val deviatedRatio = deviatedCount.toDouble() / candidateSegments.size.toDouble()
            if (deviatedCount < 2 || deviatedRatio < 0.40) continue
            for (altGrid in STANDARD_FRAME_GRIDS) {
                if (altGrid == mainGrid) continue
                if (alignmentRatio(candidateSegments, altGrid) >= 0.80 &&
                    alignmentRatio(mainSegments, altGrid) < 0.70
                ) {
                    return true
                }
            }
        }
        return false
    }

    /** 格式化脱敏日志摘要（绝不含真实域名或路径）。 */
    fun formatSanitizedLogSummary(result: SanitizeResult): String {
        val dur = String.format(java.util.Locale.US, "%.2f", abs(result.strippedDurationSec))
        return "vod_hls_ad_stripped islands=${result.strippedIslandCount} " +
            "segments=${result.strippedSegmentCount} durationSec=$dur"
    }
}
