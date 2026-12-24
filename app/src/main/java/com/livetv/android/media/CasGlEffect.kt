package com.livetv.android.media

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLES30
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import com.livetv.android.BuildConfig
import com.livetv.android.util.VideoEnhanceBypassReason
import com.livetv.android.util.VideoEnhanceDebugState
import com.livetv.android.util.VideoEnhanceMode
import com.livetv.android.util.VideoEnhancePolicy
import com.livetv.android.util.VideoEnhanceRuntimeState
import com.livetv.android.util.VideoEnhanceRuntimeStatus

/**
 * 真人影视向 FSR1（AMD FidelityFX Super Resolution 1）Media3 `GlEffect`。
 *
 * - 720p 及以下且显示设备可容纳 2x 输出时走 `EASU -> RGBA16F -> RCAS`；
 * - 1080p 源、2x 超出显示/GL 纹理限制时回落 `RCAS 1x`；超过 1080p 才直通；
 * - HDR、着色器/FBO/渲染失败时安全回退，并通过回调上报真实运行态；
 * - Debug 构建可通过 `VideoEnhanceDebugState` 开启左原画 / 右增强的分屏对比。
 */
@UnstableApi
class CasGlEffect(
    private val mode: VideoEnhanceMode,
    private val displayLongEdgePx: Int? = null,
    private val displayShortEdgePx: Int? = null,
    private val onRuntimeState: ((VideoEnhanceRuntimeState) -> Unit)? = null,
) : GlEffect {

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean =
        mode != VideoEnhanceMode.FILM ||
            VideoEnhancePolicy.shouldBypassForFilmSource(inputWidth, inputHeight)

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        if (mode != VideoEnhanceMode.FILM) {
            throw VideoFrameProcessingException("CasGlEffect only supports FILM mode")
        }
        if (useHdr) {
            return CasShaderProgram(
                displayLongEdgePx = displayLongEdgePx,
                displayShortEdgePx = displayShortEdgePx,
                initialBypassReason = VideoEnhanceBypassReason.HDR_UNSUPPORTED,
                initialBypassAsFallback = false,
                useHighPrecisionColorComponents = true,
                onRuntimeState = onRuntimeState,
            )
        }
        return CasShaderProgram(
            displayLongEdgePx = displayLongEdgePx,
            displayShortEdgePx = displayShortEdgePx,
            onRuntimeState = onRuntimeState,
        )
    }

    companion object {
        /** HDR 输入必须优先直通；该判定与分辨率无关。 */
        fun bypassReasonForHdr(useHdr: Boolean): VideoEnhanceBypassReason? =
            if (useHdr) VideoEnhanceBypassReason.HDR_UNSUPPORTED else null
    }
}

@UnstableApi
private class CasShaderProgram(
    private val displayLongEdgePx: Int?,
    private val displayShortEdgePx: Int?,
    initialBypassReason: VideoEnhanceBypassReason? = null,
    initialBypassAsFallback: Boolean = false,
    useHighPrecisionColorComponents: Boolean = false,
    private val onRuntimeState: ((VideoEnhanceRuntimeState) -> Unit)? = null,
) : BaseGlShaderProgram(useHighPrecisionColorComponents, /* texturePoolCapacity = */ 1) {

    private data class Target(
        val texId: Int,
        val fboId: Int,
        val width: Int,
        val height: Int,
    )

    private val prevFbo = IntArray(1)
    private val prevVao = IntArray(1)
    private val prevViewport = IntArray(4)

    private var inputWidth: Int = 0
    private var inputHeight: Int = 0
    private var outputWidth: Int = 0
    private var outputHeight: Int = 0
    private var currentScale: Int = 0

    private var vaoId: Int = 0
    private var easuProgram: Int = 0
    private var rcasProgram: Int = 0
    private var copyProgram: Int = 0
    private var intermediate: Target? = null

    private var easuTexLoc: Int = -1
    private var easuSizeLoc: Int = -1
    private var rcasTexLoc: Int = -1
    private var rcasSourceTexLoc: Int = -1
    private var rcasSizeLoc: Int = -1
    private var rcasSplitLoc: Int = -1
    private var rcasLineWidthLoc: Int = -1
    private var copyTexLoc: Int = -1

    private var bypassReason: VideoEnhanceBypassReason? = initialBypassReason
    private var permanentBypassReason: VideoEnhanceBypassReason? = initialBypassReason
    private var bypassAsFallback: Boolean = initialBypassAsFallback
    private var activeReported: Boolean = false
    private var lastReportedState: VideoEnhanceRuntimeState? = null

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        this.inputWidth = inputWidth
        this.inputHeight = inputHeight
        activeReported = false
        lastReportedState = null

        permanentBypassReason?.let { reason ->
            return configureBypass(reason, bypassAsFallback, permanent = true)
        }
        bypassReason = null

        if (VideoEnhancePolicy.shouldBypassForFilmSource(inputWidth, inputHeight)) {
            return configureBypass(
                reason = VideoEnhanceBypassReason.HIGH_RESOLUTION,
                fallback = false,
            )
        }

        val maxTextureSize = queryMaxTextureSize()
        if (maxTextureSize > 0 && (inputWidth > maxTextureSize || inputHeight > maxTextureSize)) {
            return configureBypass(
                reason = VideoEnhanceBypassReason.MAX_TEXTURE_SIZE,
                fallback = false,
            )
        }

        var scale = if (VideoEnhancePolicy.shouldUseFilm2xForSource(
                inputWidth,
                inputHeight,
                displayLongEdgePx,
                displayShortEdgePx,
            )
        ) {
            2
        } else {
            1
        }
        // 2x 中间纹理放不下时保留 1x RCAS，而不是把真人增强整体关掉。
        if (scale == 2 && maxTextureSize > 0 &&
            (inputWidth * 2 > maxTextureSize || inputHeight * 2 > maxTextureSize)
        ) {
            scale = 1
        }

        currentScale = scale
        outputWidth = inputWidth * scale
        outputHeight = inputHeight * scale

        try {
            ensureVao()
            ensureRcasProgram()
            if (scale == 2) {
                ensureEasuProgram()
                ensureIntermediate()
            } else {
                releaseIntermediate()
            }
        } catch (_: Exception) {
            releaseIntermediate()
            releasePrograms()
            return configureBypass(
                reason = VideoEnhanceBypassReason.GL_INIT_FAILED,
                fallback = true,
                permanent = true,
            )
        }

        return Size(outputWidth, outputHeight)
    }

    private fun configureBypass(
        reason: VideoEnhanceBypassReason,
        fallback: Boolean,
        permanent: Boolean = false,
    ): Size {
        releaseIntermediate()
        releasePrograms()
        bypassReason = reason
        bypassAsFallback = fallback
        if (permanent) {
            permanentBypassReason = reason
        }
        currentScale = 1
        outputWidth = inputWidth
        outputHeight = inputHeight
        activeReported = false
        val copyReady = ensureCopyProgram()
        val state = if (copyReady) {
            VideoEnhanceRuntimeState(
                status = if (fallback) {
                    VideoEnhanceRuntimeStatus.FAILED_FALLBACK
                } else {
                    VideoEnhanceRuntimeStatus.BYPASSED
                },
                reason = reason,
                inputWidth = inputWidth,
                inputHeight = inputHeight,
                outputWidth = outputWidth,
                outputHeight = outputHeight,
                scale = 1,
            )
        } else {
            VideoEnhanceRuntimeState.failedFallback(
                reason = VideoEnhanceBypassReason.GL_INIT_FAILED,
                inputWidth = inputWidth,
                inputHeight = inputHeight,
            )
        }
        reportState(state)
        return Size(inputWidth, inputHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        GLES30.glGetIntegerv(GLES30.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
        GLES30.glGetIntegerv(GLES30.GL_VERTEX_ARRAY_BINDING, prevVao, 0)
        GLES30.glGetIntegerv(GLES30.GL_VIEWPORT, prevViewport, 0)

        try {
            if (bypassReason != null) {
                drawCopy(inputTexId)
                return
            }
            if (currentScale == 0 || vaoId == 0) return

            if (currentScale == 2) {
                val target = intermediate
                    ?: throw VideoFrameProcessingException("Missing FSR1 intermediate target")
                runEasu(inputTexId, target)
                runRcas(
                    sourceTexId = target.texId,
                    originalTexId = inputTexId,
                    sourceWidth = target.width,
                    sourceHeight = target.height,
                )
            } else {
                runRcas(
                    sourceTexId = inputTexId,
                    originalTexId = inputTexId,
                    sourceWidth = inputWidth,
                    sourceHeight = inputHeight,
                )
            }
            checkGlError("FSR1 passes")
            if (!activeReported) {
                activeReported = true
                reportState(
                    VideoEnhanceRuntimeState.active(
                        inputWidth = inputWidth,
                        inputHeight = inputHeight,
                        outputWidth = outputWidth,
                        outputHeight = outputHeight,
                        scale = currentScale,
                    )
                )
            }
        } catch (_: Exception) {
            fallbackAfterRenderError()
            try {
                if (bypassReason != null) {
                    drawCopy(inputTexId)
                }
            } catch (_: Exception) {
                reportState(
                    VideoEnhanceRuntimeState.failedFallback(
                        reason = VideoEnhanceBypassReason.GL_INIT_FAILED,
                        inputWidth = inputWidth,
                        inputHeight = inputHeight,
                        outputWidth = outputWidth,
                        outputHeight = outputHeight,
                    )
                )
            }
        } finally {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glUseProgram(0)
            GLES30.glBindVertexArray(prevVao[0])
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, prevFbo[0])
            GLES30.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3])
        }
    }

    private fun runEasu(inputTexId: Int, target: Target) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, target.fboId)
        GLES30.glViewport(0, 0, target.width, target.height)
        GLES30.glBindVertexArray(vaoId)
        GLES30.glUseProgram(easuProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        bindInputTexture(inputTexId)
        GLES30.glUniform1i(easuTexLoc, 0)
        GLES30.glUniform2f(easuSizeLoc, inputWidth.toFloat(), inputHeight.toFloat())
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        checkGlError("FSR1 EASU")
    }

    private fun runRcas(
        sourceTexId: Int,
        originalTexId: Int,
        sourceWidth: Int,
        sourceHeight: Int,
    ) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, prevFbo[0])
        GLES30.glViewport(0, 0, outputWidth, outputHeight)
        GLES30.glBindVertexArray(vaoId)
        GLES30.glUseProgram(rcasProgram)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        bindInputTexture(sourceTexId)
        GLES30.glUniform1i(rcasTexLoc, 0)
        GLES30.glUniform2f(
            rcasSizeLoc,
            sourceWidth.toFloat(),
            sourceHeight.toFloat(),
        )

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        bindInputTexture(originalTexId)
        GLES30.glUniform1i(rcasSourceTexLoc, 1)

        val compare = BuildConfig.DEBUG && VideoEnhanceDebugState.splitCompareEnabled
        GLES30.glUniform1i(rcasSplitLoc, if (compare) 1 else 0)
        GLES30.glUniform1f(rcasLineWidthLoc, 1.5f / outputWidth.toFloat())
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        checkGlError("FSR1 RCAS")
    }

    private fun drawCopy(inputTexId: Int) {
        if (!ensureCopyProgram()) {
            throw VideoFrameProcessingException("Pass-through shader program unavailable")
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, prevFbo[0])
        GLES30.glViewport(0, 0, outputWidth, outputHeight)
        GLES30.glBindVertexArray(vaoId)
        GLES30.glUseProgram(copyProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        bindInputTexture(inputTexId)
        GLES30.glUniform1i(copyTexLoc, 0)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        checkGlError("pass-through copy")
    }

    private fun bindInputTexture(textureId: Int) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    private fun fallbackAfterRenderError() {
        releaseIntermediate()
        releasePrograms()
        bypassReason = VideoEnhanceBypassReason.GL_RENDER_FAILED
        permanentBypassReason = VideoEnhanceBypassReason.GL_RENDER_FAILED
        bypassAsFallback = true
        currentScale = 1
        activeReported = false
        if (!ensureCopyProgram()) {
            reportState(
                VideoEnhanceRuntimeState.failedFallback(
                    reason = VideoEnhanceBypassReason.GL_INIT_FAILED,
                    inputWidth = inputWidth,
                    inputHeight = inputHeight,
                    outputWidth = outputWidth,
                    outputHeight = outputHeight,
                )
            )
            return
        }
        reportState(
            VideoEnhanceRuntimeState.failedFallback(
                reason = VideoEnhanceBypassReason.GL_RENDER_FAILED,
                inputWidth = inputWidth,
                inputHeight = inputHeight,
                outputWidth = outputWidth,
                outputHeight = outputHeight,
            )
        )
    }

    private fun ensureRcasProgram() {
        if (rcasProgram != 0) return
        val program = linkProgram(VERTEX_SHADER, RCAS_FRAGMENT_SHADER)
        val texLoc = GLES30.glGetUniformLocation(program, "uTex")
        val sourceLoc = GLES30.glGetUniformLocation(program, "uSourceTex")
        val sizeLoc = GLES30.glGetUniformLocation(program, "uTexSize")
        val splitLoc = GLES30.glGetUniformLocation(program, "uSplitCompare")
        val lineWidthLoc = GLES30.glGetUniformLocation(program, "uSplitLineWidth")
        if (texLoc < 0 || sourceLoc < 0 || sizeLoc < 0 || splitLoc < 0 || lineWidthLoc < 0) {
            GLES30.glDeleteProgram(program)
            throw VideoFrameProcessingException("Missing FSR1 RCAS uniform")
        }
        rcasProgram = program
        rcasTexLoc = texLoc
        rcasSourceTexLoc = sourceLoc
        rcasSizeLoc = sizeLoc
        rcasSplitLoc = splitLoc
        rcasLineWidthLoc = lineWidthLoc
    }

    private fun ensureEasuProgram() {
        if (easuProgram != 0) return
        val program = linkProgram(VERTEX_SHADER, EASU_FRAGMENT_SHADER)
        val texLoc = GLES30.glGetUniformLocation(program, "uTex")
        val sizeLoc = GLES30.glGetUniformLocation(program, "uTexSize")
        if (texLoc < 0 || sizeLoc < 0) {
            GLES30.glDeleteProgram(program)
            throw VideoFrameProcessingException("Missing FSR1 EASU uniform")
        }
        easuProgram = program
        easuTexLoc = texLoc
        easuSizeLoc = sizeLoc
    }

    private fun ensureIntermediate() {
        val existing = intermediate
        if (existing != null && existing.width == outputWidth && existing.height == outputHeight) return
        releaseIntermediate()
        intermediate = createRgba16fTarget(outputWidth, outputHeight)
    }

    private fun releaseIntermediate() {
        intermediate?.let { target ->
            GLES30.glDeleteFramebuffers(1, intArrayOf(target.fboId), 0)
            GLES30.glDeleteTextures(1, intArrayOf(target.texId), 0)
        }
        intermediate = null
    }

    private fun ensureCopyProgram(): Boolean {
        if (copyProgram != 0) return true
        return try {
            val program = linkProgram(VERTEX_SHADER, COPY_FRAGMENT_SHADER)
            val texLoc = GLES30.glGetUniformLocation(program, "uTex")
            if (texLoc < 0) {
                GLES30.glDeleteProgram(program)
                false
            } else {
                copyProgram = program
                copyTexLoc = texLoc
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun reportState(state: VideoEnhanceRuntimeState) {
        if (state == lastReportedState) return
        lastReportedState = state
        onRuntimeState?.invoke(state)
    }

    private fun queryMaxTextureSize(): Int {
        val maxSize = IntArray(1)
        GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxSize, 0)
        return maxSize[0]
    }

    private fun checkGlError(operation: String) {
        val error = GLES30.glGetError()
        if (error != GLES30.GL_NO_ERROR) {
            throw VideoFrameProcessingException("GL error after $operation: 0x${error.toString(16)}")
        }
    }

    override fun release() {
        super.release()
        releaseIntermediate()
        releasePrograms()
        releaseCopyProgram()
        if (vaoId != 0) {
            GLES30.glDeleteVertexArrays(1, intArrayOf(vaoId), 0)
            vaoId = 0
        }
        currentScale = 0
        activeReported = false
        lastReportedState = null
    }

    private fun ensureVao() {
        if (vaoId != 0) return
        val vaos = IntArray(1)
        GLES30.glGenVertexArrays(1, vaos, 0)
        vaoId = vaos[0]
        if (vaoId == 0) throw VideoFrameProcessingException("glGenVertexArrays failed")
    }

    private fun releasePrograms() {
        if (easuProgram != 0) {
            GLES30.glDeleteProgram(easuProgram)
            easuProgram = 0
        }
        if (rcasProgram != 0) {
            GLES30.glDeleteProgram(rcasProgram)
            rcasProgram = 0
        }
    }

    private fun releaseCopyProgram() {
        if (copyProgram != 0) {
            GLES30.glDeleteProgram(copyProgram)
            copyProgram = 0
        }
        copyTexLoc = -1
    }

    private fun createRgba16fTarget(w: Int, h: Int): Target {
        val texIds = IntArray(1)
        GLES30.glGenTextures(1, texIds, 0)
        val texId = texIds[0]
        if (texId == 0) {
            throw VideoFrameProcessingException("glGenTextures failed (${w}x$h)")
        }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D,
            0,
            GLES30.GL_RGBA16F,
            w,
            h,
            0,
            GLES30.GL_RGBA,
            GLES30.GL_HALF_FLOAT,
            null,
        )

        val fboIds = IntArray(1)
        GLES30.glGenFramebuffers(1, fboIds, 0)
        val fboId = fboIds[0]
        if (fboId == 0) {
            GLES30.glDeleteTextures(1, intArrayOf(texId), 0)
            throw VideoFrameProcessingException("glGenFramebuffers failed (${w}x$h)")
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER,
            GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D,
            texId,
            0,
        )
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            GLES30.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
            GLES30.glDeleteTextures(1, intArrayOf(texId), 0)
            throw VideoFrameProcessingException("Incomplete RGBA16F FBO (${w}x$h): status=$status")
        }
        return Target(texId = texId, fboId = fboId, width = w, height = h)
    }

    private fun linkProgram(vertSrc: String, fragSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragSrc)
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vs)
        GLES30.glAttachShader(program, fs)
        GLES30.glLinkProgram(program)
        val linked = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linked, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (linked[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(program)
            GLES30.glDeleteProgram(program)
            throw VideoFrameProcessingException("GL program link failed: $log")
        }
        return program
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            throw VideoFrameProcessingException("GL shader compile failed: $log")
        }
        return shader
    }

    companion object {
        private const val COPY_FRAGMENT_SHADER =
            "#version 300 es\n" +
                "precision highp float;\n" +
                "in vec2 vTexCoord;\n" +
                "out vec4 fragColor;\n" +
                "uniform sampler2D uTex;\n" +
                "void main() {\n" +
                "  fragColor = texture(uTex, vTexCoord);\n" +
                "}\n"

        private const val VERTEX_SHADER =
            "#version 300 es\n" +
                "out vec2 vTexCoord;\n" +
                "void main() {\n" +
                "  vec2 pos = vec2((gl_VertexID == 1) ? 3.0 : -1.0, (gl_VertexID == 2) ? 3.0 : -1.0);\n" +
                "  vTexCoord = pos * 0.5 + 0.5;\n" +
                "  gl_Position = vec4(pos, 0.0, 1.0);\n" +
                "}\n"

        private val EASU_FRAGMENT_SHADER = """
            #version 300 es
            precision highp float;
            in vec2 vTexCoord;
            out vec4 fragColor;
            uniform sampler2D uTex;
            uniform vec2 uTexSize;

            float fsrRcp(float a) { return 1.0 / max(a, 1.0e-5); }
            float fsrRsq(float a) { return inversesqrt(max(a, 1.0e-5)); }
            vec3 fsrMin3(vec3 x, vec3 y, vec3 z) { return min(x, min(y, z)); }
            vec3 fsrMax3(vec3 x, vec3 y, vec3 z) { return max(x, max(y, z)); }

            void fsrEasuTap(
                inout vec3 accumColor,
                inout float accumWeight,
                vec2 off,
                vec2 dir,
                vec2 len,
                float lobe,
                float clip,
                vec3 color
            ) {
                vec2 v;
                v.x = (off.x * dir.x) + (off.y * dir.y);
                v.y = (off.x * (-dir.y)) + (off.y * dir.x);
                v *= len;
                float d2 = v.x * v.x + v.y * v.y;
                d2 = min(d2, clip);

                float wB = (2.0 / 5.0) * d2 - 1.0;
                float wA = lobe * d2 - 1.0;
                wB *= wB;
                wA *= wA;
                wB = (25.0 / 16.0) * wB - ((25.0 / 16.0) - 1.0);
                float w = wB * wA;

                accumColor += color * w;
                accumWeight += w;
            }

            void fsrEasuSet(
                inout vec2 dir,
                inout float len,
                vec2 pp,
                bool biS,
                bool biT,
                bool biU,
                bool biV,
                float lA,
                float lB,
                float lC,
                float lD,
                float lE
            ) {
                float w = 0.0;
                if (biS) w = (1.0 - pp.x) * (1.0 - pp.y);
                if (biT) w = pp.x * (1.0 - pp.y);
                if (biU) w = (1.0 - pp.x) * pp.y;
                if (biV) w = pp.x * pp.y;

                float dc = lD - lC;
                float cb = lC - lB;
                float lenX = max(abs(dc), abs(cb));
                lenX = fsrRcp(lenX);
                float dirX = lD - lB;
                dir.x += dirX * w;
                lenX = clamp(abs(dirX) * lenX, 0.0, 1.0);
                lenX *= lenX;
                len += lenX * w;

                float ec = lE - lC;
                float ca = lC - lA;
                float lenY = max(abs(ec), abs(ca));
                lenY = fsrRcp(lenY);
                float dirY = lE - lA;
                dir.y += dirY * w;
                lenY = clamp(abs(dirY) * lenY, 0.0, 1.0);
                lenY *= lenY;
                len += lenY * w;
            }

            void main() {
                vec2 pos = vTexCoord * uTexSize - 0.5;
                vec2 fp = floor(pos);
                vec2 pp = pos - fp;
                vec2 texel = 1.0 / uTexSize;

                vec3 b = texture(uTex, (fp + vec2(0.5, -0.5)) * texel).rgb;
                vec3 c = texture(uTex, (fp + vec2(1.5, -0.5)) * texel).rgb;
                vec3 e = texture(uTex, (fp + vec2(-0.5, 0.5)) * texel).rgb;
                vec3 f = texture(uTex, (fp + vec2(0.5, 0.5)) * texel).rgb;
                vec3 g = texture(uTex, (fp + vec2(1.5, 0.5)) * texel).rgb;
                vec3 h = texture(uTex, (fp + vec2(2.5, 0.5)) * texel).rgb;
                vec3 i = texture(uTex, (fp + vec2(-0.5, 1.5)) * texel).rgb;
                vec3 j = texture(uTex, (fp + vec2(0.5, 1.5)) * texel).rgb;
                vec3 k = texture(uTex, (fp + vec2(1.5, 1.5)) * texel).rgb;
                vec3 l = texture(uTex, (fp + vec2(2.5, 1.5)) * texel).rgb;
                vec3 n = texture(uTex, (fp + vec2(0.5, 2.5)) * texel).rgb;
                vec3 o = texture(uTex, (fp + vec2(1.5, 2.5)) * texel).rgb;

                vec4 bczzR = vec4(b.r, c.r, 0.0, 0.0);
                vec4 bczzG = vec4(b.g, c.g, 0.0, 0.0);
                vec4 bczzB = vec4(b.b, c.b, 0.0, 0.0);
                vec4 ijfeR = vec4(i.r, j.r, f.r, e.r);
                vec4 ijfeG = vec4(i.g, j.g, f.g, e.g);
                vec4 ijfeB = vec4(i.b, j.b, f.b, e.b);
                vec4 klhgR = vec4(k.r, l.r, h.r, g.r);
                vec4 klhgG = vec4(k.g, l.g, h.g, g.g);
                vec4 klhgB = vec4(k.b, l.b, h.b, g.b);
                vec4 zzonR = vec4(0.0, 0.0, o.r, n.r);
                vec4 zzonG = vec4(0.0, 0.0, o.g, n.g);
                vec4 zzonB = vec4(0.0, 0.0, o.b, n.b);

                vec4 bczzL = bczzB * 0.5 + (bczzR * 0.5 + bczzG);
                vec4 ijfeL = ijfeB * 0.5 + (ijfeR * 0.5 + ijfeG);
                vec4 klhgL = klhgB * 0.5 + (klhgR * 0.5 + klhgG);
                vec4 zzonL = zzonB * 0.5 + (zzonR * 0.5 + zzonG);

                float bL = bczzL.x;
                float cL = bczzL.y;
                float iL = ijfeL.x;
                float jL = ijfeL.y;
                float fL = ijfeL.z;
                float eL = ijfeL.w;
                float kL = klhgL.x;
                float lL = klhgL.y;
                float hL = klhgL.z;
                float gL = klhgL.w;
                float oL = zzonL.z;
                float nL = zzonL.w;

                vec2 dir = vec2(0.0);
                float len = 0.0;
                fsrEasuSet(dir, len, pp, true, false, false, false, bL, eL, fL, gL, jL);
                fsrEasuSet(dir, len, pp, false, true, false, false, cL, fL, gL, hL, kL);
                fsrEasuSet(dir, len, pp, false, false, true, false, fL, iL, jL, kL, nL);
                fsrEasuSet(dir, len, pp, false, false, false, true, gL, jL, kL, lL, oL);

                vec2 dir2 = dir * dir;
                float dirR = dir2.x + dir2.y;
                bool zro = dirR < (1.0 / 32768.0);
                dirR = fsrRsq(dirR);
                dirR = zro ? 1.0 : dirR;
                dir.x = zro ? 1.0 : dir.x;
                dir *= vec2(dirR);

                len = len * 0.5;
                len *= len;
                float stretch = (dir.x * dir.x + dir.y * dir.y) * fsrRcp(max(abs(dir.x), abs(dir.y)));
                vec2 len2 = vec2(1.0 + (stretch - 1.0) * len, 1.0 + (-0.5) * len);
                float lobe = 0.5 + ((1.0 / 4.0 - 0.04) - 0.5) * len;
                float clip = fsrRcp(lobe);

                vec3 min4 = min(
                    fsrMin3(vec3(ijfeR.z, ijfeG.z, ijfeB.z), vec3(klhgR.w, klhgG.w, klhgB.w), vec3(ijfeR.y, ijfeG.y, ijfeB.y)),
                    vec3(klhgR.x, klhgG.x, klhgB.x)
                );
                vec3 max4 = max(
                    fsrMax3(vec3(ijfeR.z, ijfeG.z, ijfeB.z), vec3(klhgR.w, klhgG.w, klhgB.w), vec3(ijfeR.y, ijfeG.y, ijfeB.y)),
                    vec3(klhgR.x, klhgG.x, klhgB.x)
                );

                vec3 accumColor = vec3(0.0);
                float accumWeight = 0.0;
                fsrEasuTap(accumColor, accumWeight, vec2(0.0, -1.0) - pp, dir, len2, lobe, clip, vec3(bczzR.x, bczzG.x, bczzB.x));
                fsrEasuTap(accumColor, accumWeight, vec2(1.0, -1.0) - pp, dir, len2, lobe, clip, vec3(bczzR.y, bczzG.y, bczzB.y));
                fsrEasuTap(accumColor, accumWeight, vec2(-1.0, 1.0) - pp, dir, len2, lobe, clip, vec3(ijfeR.x, ijfeG.x, ijfeB.x));
                fsrEasuTap(accumColor, accumWeight, vec2(0.0, 1.0) - pp, dir, len2, lobe, clip, vec3(ijfeR.y, ijfeG.y, ijfeB.y));
                fsrEasuTap(accumColor, accumWeight, vec2(0.0, 0.0) - pp, dir, len2, lobe, clip, vec3(ijfeR.z, ijfeG.z, ijfeB.z));
                fsrEasuTap(accumColor, accumWeight, vec2(-1.0, 0.0) - pp, dir, len2, lobe, clip, vec3(ijfeR.w, ijfeG.w, ijfeB.w));
                fsrEasuTap(accumColor, accumWeight, vec2(1.0, 1.0) - pp, dir, len2, lobe, clip, vec3(klhgR.x, klhgG.x, klhgB.x));
                fsrEasuTap(accumColor, accumWeight, vec2(2.0, 1.0) - pp, dir, len2, lobe, clip, vec3(klhgR.y, klhgG.y, klhgB.y));
                fsrEasuTap(accumColor, accumWeight, vec2(2.0, 0.0) - pp, dir, len2, lobe, clip, vec3(klhgR.z, klhgG.z, klhgB.z));
                fsrEasuTap(accumColor, accumWeight, vec2(1.0, 0.0) - pp, dir, len2, lobe, clip, vec3(klhgR.w, klhgG.w, klhgB.w));
                fsrEasuTap(accumColor, accumWeight, vec2(1.0, 2.0) - pp, dir, len2, lobe, clip, vec3(zzonR.z, zzonG.z, zzonB.z));
                fsrEasuTap(accumColor, accumWeight, vec2(0.0, 2.0) - pp, dir, len2, lobe, clip, vec3(zzonR.w, zzonG.w, zzonB.w));

                vec3 pix = min(max4, max(min4, accumColor / accumWeight));
                fragColor = vec4(pix, texture(uTex, vTexCoord).a);
            }
        """.trimIndent()

        private val RCAS_FRAGMENT_SHADER = """
            #version 300 es
            precision highp float;
            in vec2 vTexCoord;
            out vec4 fragColor;
            uniform sampler2D uTex;
            uniform sampler2D uSourceTex;
            uniform vec2 uTexSize;
            uniform int uSplitCompare;
            uniform float uSplitLineWidth;

            const float FSR_RCAS_LIMIT = 0.25 - (1.0 / 16.0);

            float fsrRcp(float a) { return 1.0 / max(a, 1.0e-5); }
            float fsrMin3(float x, float y, float z) { return min(x, min(y, z)); }
            float fsrMax3(float x, float y, float z) { return max(x, max(y, z)); }

            void main() {
                vec2 texel = 1.0 / uTexSize;
                vec3 b = texture(uTex, vTexCoord + vec2(0.0, -1.0) * texel).rgb;
                vec3 d = texture(uTex, vTexCoord + vec2(-1.0, 0.0) * texel).rgb;
                vec4 centerSample = texture(uTex, vTexCoord);
                vec3 e = centerSample.rgb;
                vec3 f = texture(uTex, vTexCoord + vec2(1.0, 0.0) * texel).rgb;
                vec3 h = texture(uTex, vTexCoord + vec2(0.0, 1.0) * texel).rgb;

                float bL = b.b * 0.5 + (b.r * 0.5 + b.g);
                float dL = d.b * 0.5 + (d.r * 0.5 + d.g);
                float eL = e.b * 0.5 + (e.r * 0.5 + e.g);
                float fL = f.b * 0.5 + (f.r * 0.5 + f.g);
                float hL = h.b * 0.5 + (h.r * 0.5 + h.g);

                float nz = 0.25 * bL + 0.25 * dL + 0.25 * fL + 0.25 * hL - eL;
                float range = fsrMax3(bL, dL, eL);
                range = max(range, fL);
                range = max(range, hL);
                float minRange = fsrMin3(bL, dL, eL);
                minRange = min(minRange, fL);
                minRange = min(minRange, hL);
                range -= minRange;
                nz = clamp(abs(nz) * fsrRcp(range), 0.0, 1.0);
                nz = -0.5 * nz + 1.0;

                float mn4R = min(fsrMin3(b.r, d.r, f.r), h.r);
                float mn4G = min(fsrMin3(b.g, d.g, f.g), h.g);
                float mn4B = min(fsrMin3(b.b, d.b, f.b), h.b);
                float mx4R = max(fsrMax3(b.r, d.r, f.r), h.r);
                float mx4G = max(fsrMax3(b.g, d.g, f.g), h.g);
                float mx4B = max(fsrMax3(b.b, d.b, f.b), h.b);

                float minL = min(fsrMin3(bL, dL, fL), hL);
                float lowerLimiterMultiplier = clamp(eL / max(minL, 1.0e-5), 0.0, 1.0);

                float hitMinR = mn4R / max(4.0 * mx4R, 1.0e-5) * lowerLimiterMultiplier;
                float hitMinG = mn4G / max(4.0 * mx4G, 1.0e-5) * lowerLimiterMultiplier;
                float hitMinB = mn4B / max(4.0 * mx4B, 1.0e-5) * lowerLimiterMultiplier;
                float peak = 0.25;
                float hitMaxR = (peak - mx4R) / (4.0 * mn4R - 4.0);
                float hitMaxG = (peak - mx4G) / (4.0 * mn4G - 4.0);
                float hitMaxB = (peak - mx4B) / (4.0 * mn4B - 4.0);

                float lobeR = max(-hitMinR, hitMaxR);
                float lobeG = max(-hitMinG, hitMaxG);
                float lobeB = max(-hitMinB, hitMaxB);

                float sharp = exp2(-0.2);
                float lobe = max(-FSR_RCAS_LIMIT, min(fsrMax3(lobeR, lobeG, lobeB), 0.0)) * sharp;
                lobe *= nz;

                float rcpL = fsrRcp(4.0 * lobe + 1.0);
                vec3 processed = (lobe * b + lobe * d + lobe * h + lobe * f + e) * rcpL;

                vec3 color = processed;
                if (uSplitCompare != 0) {
                    if (vTexCoord.x < 0.5) {
                        color = texture(uSourceTex, vTexCoord).rgb;
                    }
                    float center = 1.0 - smoothstep(0.0, uSplitLineWidth, abs(vTexCoord.x - 0.5));
                    color = mix(color, vec3(1.0), center);
                }
                fragColor = vec4(color, centerSample.a);
            }
        """.trimIndent()
    }
}
