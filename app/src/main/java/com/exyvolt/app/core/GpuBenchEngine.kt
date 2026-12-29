package com.exyvolt.app.core

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES31
import android.opengl.GLES32
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

data class GpuBenchResult(
    val ok: Boolean,
    val frames: Int,
    val divergences: Int,
    val ratePerSec: Double,
    val minBatchMs: Double = 0.0,
    val medianBatchMs: Double = 0.0,
    val spreadPct: Double = 0.0,
    val calibratedIters: Int = 0,
    val goldenHash: Long? = null,
    val error: String? = null
)

/**
 * Self-contained OpenGL ES 3.1/3.2 + EGL14 GPU benchmark and Silent Data Corruption (SDC) engine.
 *
 * Uses a persistent EGL session ([PersistentComputeRunner]) per frequency to avoid ANGLE/Vulkan
 * context setup jitter and shader recompilation between undervolt steps.
 *
 * Sensitivity guarantees:
 * - Requests robust EGL context access (`EGL_CONTEXT_OPENGL_ROBUST_ACCESS`, with fallback) and
 *   polls `GLES32.glGetGraphicsResetStatus()` on every sample/frame so silent GPU resets never slip
 *   past `glGetError()`.
 * - Compute workload exercises VALU (FP32 FMA + INT32), SFU (`sqrt`), LDS shared SRAM (`shared`
 *   cross-lane exchange via `barrier()`), and global memory read-modify-write accumulation across
 *   all chained dispatches (`uPass`), verifying 100% of all 65,536 lanes via 64-bit FNV-1a after
 *   every single sample.
 * - 3D render workload hashes 100% of framebuffer pixels (512x512), rejects uniform/blank frames
 *   (dropped draws), and supports verifying against a stock-voltage golden hash captured beforehand
 *   so even deterministic frame-0 undervolt artifacts are detected immediately.
 */
class GpuBenchEngine {

    companion object {
        private const val EGL_OPENGL_ES3_BIT_KHR = 0x00000040
        private const val EGL_CONTEXT_OPENGL_ROBUST_ACCESS = 0x31B2
        private const val FNV64_OFFSET = -3750763034362895579L // 0xcbf29ce484222325
        private const val FNV64_PRIME = 1099511628211L        // 0x100000001b3

        /** Pure 64-bit FNV-1a hash over an integer array (100% lane/pixel coverage, JVM-testable). */
        internal fun fnv1a64(values: IntArray, count: Int = values.size): Long {
            var hash = FNV64_OFFSET
            for (i in 0 until count) {
                hash = (hash xor (values[i].toLong() and 0xFFFFFFFFL)) * FNV64_PRIME
            }
            return hash
        }

        /** True when all [count] elements are identical (catches silently dropped draws / blank frames). */
        internal fun isUniform(values: IntArray, count: Int = values.size): Boolean {
            if (count <= 1) return true
            val first = values[0]
            for (i in 1 until count) {
                if (values[i] != first) return false
            }
            return true
        }

        internal fun checkGlState(where: String): String? {
            val reset = GLES32.glGetGraphicsResetStatus()
            if (reset != GLES32.GL_NO_ERROR) {
                return "GL context reset 0x${reset.toString(16)} ($where)"
            }
            val err = GLES31.glGetError()
            if (err != GLES31.GL_NO_ERROR) {
                return "GL error 0x${err.toString(16)} ($where)"
            }
            return null
        }

        internal fun compileShader(type: Int, src: String): Int {
            val sh = GLES31.glCreateShader(type)
            GLES31.glShaderSource(sh, src)
            GLES31.glCompileShader(sh)
            val ok = IntArray(1)
            GLES31.glGetShaderiv(sh, GLES31.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) {
                val log = GLES31.glGetShaderInfoLog(sh)
                GLES31.glDeleteShader(sh)
                error("Erro ao compilar shader: $log")
            }
            return sh
        }

        internal fun linkProgram(vararg shaders: Int): Int {
            val prog = GLES31.glCreateProgram()
            shaders.forEach { GLES31.glAttachShader(prog, it) }
            GLES31.glLinkProgram(prog)
            val ok = IntArray(1)
            GLES31.glGetProgramiv(prog, GLES31.GL_LINK_STATUS, ok, 0)
            shaders.forEach { GLES31.glDeleteShader(it) }
            if (ok[0] == 0) {
                val log = GLES31.glGetProgramInfoLog(prog)
                GLES31.glDeleteProgram(prog)
                error("Erro ao linkar programa GLES: $log")
            }
            return prog
        }
    }

    internal class EglSession(val width: Int, val height: Int) {
        val display: EGLDisplay
        val context: EGLContext
        val surface: EGLSurface

        init {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            require(display != EGL14.EGL_NO_DISPLAY) { "EGL_NO_DISPLAY" }
            val version = IntArray(2)
            require(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize falhou" }

            var ctx: EGLContext = EGL14.EGL_NO_CONTEXT
            var surf: EGLSurface = EGL14.EGL_NO_SURFACE
            try {
                val cfgAttribs = intArrayOf(
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_DEPTH_SIZE, 24,
                    EGL14.EGL_NONE
                )
                val configs = arrayOfNulls<EGLConfig>(1)
                val numCfg = IntArray(1)
                require(EGL14.eglChooseConfig(display, cfgAttribs, 0, configs, 0, 1, numCfg, 0) && numCfg[0] > 0) {
                    "eglChooseConfig ES3 falhou"
                }
                val cfg = configs[0]!!

                // Prefer robust access so silent GPU resets surface immediately via glGetGraphicsResetStatus().
                val robustAttribs = intArrayOf(
                    EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
                    EGL_CONTEXT_OPENGL_ROBUST_ACCESS, EGL14.EGL_TRUE,
                    EGL14.EGL_NONE
                )
                ctx = EGL14.eglCreateContext(display, cfg, EGL14.EGL_NO_CONTEXT, robustAttribs, 0)
                if (ctx == EGL14.EGL_NO_CONTEXT) {
                    val plainAttribs = intArrayOf(
                        EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
                        EGL14.EGL_NONE
                    )
                    ctx = EGL14.eglCreateContext(display, cfg, EGL14.EGL_NO_CONTEXT, plainAttribs, 0)
                }
                require(ctx != EGL14.EGL_NO_CONTEXT) { "eglCreateContext ES3 falhou" }

                val surfAttribs = intArrayOf(
                    EGL14.EGL_WIDTH, width,
                    EGL14.EGL_HEIGHT, height,
                    EGL14.EGL_NONE
                )
                surf = EGL14.eglCreatePbufferSurface(display, cfg, surfAttribs, 0)
                require(surf != EGL14.EGL_NO_SURFACE) { "eglCreatePbufferSurface falhou" }
                require(EGL14.eglMakeCurrent(display, surf, surf, ctx)) { "eglMakeCurrent falhou" }
            } catch (exc: Throwable) {
                if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surf)
                if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, ctx)
                EGL14.eglTerminate(display)
                throw exc
            }
            context = ctx
            surface = surf
        }

        fun close() {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }
    }

    /**
     * Persistent compute runner bound to a single thread so all steps of one target run without
     * recreating the EGL context or recompiling shaders.
     */
    inner class PersistentComputeRunner(private val groups: Int = 1024) {
        private var session: EglSession? = null
        private var prog: Int = 0
        private var ssbo: Int = 0
        private var uItersLoc: Int = -1
        private var uPassLoc: Int = -1
        private val totalLanes: Int = groups * 64
        private val bufBytes: Int = totalLanes * 4
        private val laneScratch = IntArray(totalLanes)

        fun open() {
            if (session != null) return
            val s = EglSession(16, 16)
            session = s
            try {
                // Multi-unit deterministic compute kernel:
                // - FP32 FMA + IEEE sqrt (VALU + SFU)
                // - INT32 xorshift + multiply-add (integer ALU)
                // - LDS shared SRAM cross-lane exchange under uniform control flow (SRAM bit-flip detector)
                // - Global SSBO read-modify-write accumulation across uPass (no dispatch can erase prior SDC)
                val csSrc = """
                    #version 310 es
                    layout(local_size_x = 64) in;
                    layout(std430, binding = 0) buffer OutBuf { uint data[]; };
                    shared uint sdata[64];
                    uniform int uIters;
                    uniform int uPass;
                    void main() {
                        uint idx = gl_GlobalInvocationID.x;
                        uint lid = gl_LocalInvocationID.x;
                        uint passSeed = uint(uPass) * 0x9E3779B9u;
                        uint prev = (uPass == 0) ? (idx ^ 0xA5A55A5Au) : data[idx];
                        float a = float(((idx + uint(uPass) * 17u) & 255u) + 1u) * 0.00390625;
                        float b = 1.000123;
                        float c = 0.999871;
                        uint x = (idx * 747796405u + 2891336453u) ^ passSeed ^ prev;
                        for (int i = 0; i < uIters; i++) {
                            a = a * b + 0.000317;
                            a = a * c + 0.000211;
                            if (a > 4.0) a -= 3.5;
                            x ^= x << 13u;
                            x ^= x >> 17u;
                            x ^= x << 5u;
                            x = x * 1664525u + 1013904223u;
                            if ((i & 255) == 0) {
                                a = sqrt(a + 1.0);
                                sdata[lid] = x ^ floatBitsToUint(a);
                                memoryBarrierShared();
                                barrier();
                                uint peer = sdata[(lid ^ uint((i >> 8) + 1)) & 63u];
                                x ^= (peer << 7u) | (peer >> 25u);
                                barrier();
                            }
                        }
                        uint outVal = floatBitsToUint(a) ^ x;
                        if (uPass == 0) {
                            data[idx] = outVal;
                        } else {
                            data[idx] = (prev * 0x01000193u) ^ outVal;
                        }
                    }
                """.trimIndent()
                prog = linkProgram(compileShader(GLES31.GL_COMPUTE_SHADER, csSrc))
                val arr = IntArray(1)
                GLES31.glGenBuffers(1, arr, 0)
                ssbo = arr[0]
                GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, ssbo)
                GLES31.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, bufBytes, null, GLES31.GL_DYNAMIC_READ)
                GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, ssbo)
                GLES31.glUseProgram(prog)
                uItersLoc = GLES31.glGetUniformLocation(prog, "uIters")
                uPassLoc = GLES31.glGetUniformLocation(prog, "uPass")
                checkGlState("compute open")?.let { error(it) }
            } catch (exc: Throwable) {
                close()
                throw exc
            }
        }

        /** Maps and hashes 100% of all [totalLanes] SSBO uints; returns (hash, error). */
        private fun readFullSsboChecksum(): Pair<Long?, String?> {
            val mapped = GLES31.glMapBufferRange(
                GLES31.GL_SHADER_STORAGE_BUFFER,
                0,
                bufBytes,
                GLES31.GL_MAP_READ_BIT
            ) as? ByteBuffer
            if (mapped == null) {
                return null to (checkGlState("glMapBufferRange") ?: "SSBO readback retornou null")
            }
            var hash: Long? = null
            var uniform = false
            var unmappedOk = false
            try {
                mapped.order(ByteOrder.LITTLE_ENDIAN)
                mapped.asIntBuffer().get(laneScratch, 0, totalLanes)
                uniform = isUniform(laneScratch, totalLanes)
                hash = fnv1a64(laneScratch, totalLanes)
            } finally {
                // glUnmapBuffer returns false if buffer contents were corrupted/discarded by the driver.
                unmappedOk = GLES31.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
            }
            val glErr = checkGlState("ssbo readback")
            if (glErr != null) return null to glErr
            if (!unmappedOk) return null to "glUnmapBuffer retornou false (buffer corrompido)"
            if (uniform) return null to "SSBO uniforme (dispatch ignorado ou corrompido)"
            return hash to null
        }

        private fun runDispatchChain(dispatches: Int) {
            for (p in 0 until dispatches) {
                GLES31.glUniform1i(uPassLoc, p)
                GLES31.glDispatchCompute(groups, 1, 1)
                GLES31.glMemoryBarrier(GLES31.GL_SHADER_STORAGE_BARRIER_BIT)
            }
            GLES31.glFinish()
        }

        fun measure(
            samples: Int = 5,
            fixedIters: Int = 0,
            expectedGolden: Long? = null
        ): GpuBenchResult {
            return try {
                open()
                // Each dispatch runs 24000 iters (~15-20 ms at top clock, ~60-70 ms at lowest: watchdog-safe).
                // Chain N dispatches per sample (auto-calibrated to ~180 ms/sample) to keep timing noise < 0.5%.
                val baseIters = 24000
                GLES31.glUniform1i(uItersLoc, baseIters)
                var dispatches = if (fixedIters > 0) fixedIters else 1
                if (fixedIters <= 0) {
                    GLES31.glUniform1i(uPassLoc, 0)
                    GLES31.glDispatchCompute(groups, 1, 1)
                    GLES31.glFinish()
                    checkGlState("calibrate warmup")?.let {
                        return GpuBenchResult(false, 0, 0, 0.0, error = it)
                    }
                    val t0 = System.nanoTime()
                    GLES31.glDispatchCompute(groups, 1, 1)
                    GLES31.glFinish()
                    val probeMs = ((System.nanoTime() - t0) / 1e6).coerceAtLeast(1.0)
                    checkGlState("calibrate probe")?.let {
                        return GpuBenchResult(false, 0, 0, 0.0, error = it)
                    }
                    dispatches = (180.0 / probeMs).toInt().coerceIn(2, 12)
                }

                // 2 warmup dispatches to stabilize the pipeline and wake the GPU from IFPO.
                repeat(2) { w ->
                    GLES31.glUniform1i(uPassLoc, w)
                    GLES31.glDispatchCompute(groups, 1, 1)
                    GLES31.glMemoryBarrier(GLES31.GL_SHADER_STORAGE_BARRIER_BIT)
                }
                GLES31.glFinish()
                checkGlState("compute warmup")?.let {
                    return GpuBenchResult(false, 0, 0, 0.0, error = it)
                }

                val timesNs = LongArray(samples)
                var refGolden = expectedGolden
                var divergences = 0
                for (i in 0 until samples) {
                    val t0 = System.nanoTime()
                    runDispatchChain(dispatches)
                    timesNs[i] = System.nanoTime() - t0

                    checkGlState("compute sample $i")?.let {
                        return GpuBenchResult(false, i, divergences, 0.0, error = it)
                    }
                    // Verify 100% of all 65,536 lanes after EVERY sample (outside the timed interval).
                    val (hash, readErr) = readFullSsboChecksum()
                    if (readErr != null || hash == null) {
                        return GpuBenchResult(false, i, divergences, 0.0, error = readErr ?: "SSBO readback falhou")
                    }
                    if (refGolden == null) {
                        refGolden = hash
                    } else if (hash != refGolden) {
                        divergences++
                    }
                }

                val sorted = timesNs.sorted()
                val minNs = sorted.first().coerceAtLeast(1L)
                val medNs = sorted[sorted.size / 2].coerceAtLeast(1L)
                val maxNs = sorted.last().coerceAtLeast(1L)
                val spreadPct = ((maxNs - minNs).toDouble() / minNs.toDouble()) * 100.0

                GpuBenchResult(
                    ok = divergences == 0 && refGolden != null,
                    frames = samples,
                    divergences = divergences,
                    ratePerSec = 1e9 / minNs.toDouble(),
                    minBatchMs = minNs / 1e6,
                    medianBatchMs = medNs / 1e6,
                    spreadPct = spreadPct,
                    calibratedIters = dispatches,
                    goldenHash = refGolden
                )
            } catch (exc: Throwable) {
                GpuBenchResult(false, 0, 0, 0.0, error = exc.message ?: "Erro GLES compute")
            }
        }

        fun close() {
            runCatching {
                if (ssbo != 0) GLES31.glDeleteBuffers(1, intArrayOf(ssbo), 0)
                if (prog != 0) GLES31.glDeleteProgram(prog)
                session?.close()
            }
            ssbo = 0
            prog = 0
            session = null
        }
    }

    /**
     * Deterministic 3D scene (60k triangles, mipmapped texture, depth test, alpha blending).
     * Identical frames yield the exact same 64-bit FNV-1a checksum across 100% of pixels;
     * any mismatch or uniform framebuffer indicates a GPU computation or rendering error.
     * Must be created, drawn, and closed on the same EGL thread.
     */
    private inner class Render3dScene(val size: Int, private val triangles: Int) {
        private val prog: Int
        private val texId = IntArray(1)
        private val pixelCount = size * size
        private val readBuf = ByteBuffer.allocateDirect(pixelCount * 4).order(ByteOrder.LITTLE_ENDIAN)
        private val pixelScratch = IntArray(pixelCount)

        init {
            val vsSrc = """
                #version 310 es
                uniform int uTotal;
                out vec2 vUv;
                out vec4 vCol;
                void main() {
                    int tri = gl_VertexID / 3;
                    int corner = gl_VertexID % 3;
                    float f = float(tri) / float(uTotal);
                    float a = f * 62.831853 + float(corner) * 2.094395;
                    float r = 0.15 + 0.78 * fract(f * 37.0);
                    float cx = cos(f * 19.0) * 0.25;
                    float cy = sin(f * 23.0) * 0.25;
                    vec2 pos = vec2(cx + cos(a) * r, cy + sin(a) * r);
                    float z = fract(f * 13.0) * 2.0 - 1.0;
                    gl_Position = vec4(pos, z, 1.0);
                    vUv = pos * 0.5 + 0.5;
                    vCol = vec4(fract(f * 7.0), fract(f * 11.0), fract(f * 17.0), 0.35);
                }
            """.trimIndent()

            val fsSrc = """
                #version 310 es
                precision mediump float;
                uniform sampler2D uTex;
                in vec2 vUv;
                in vec4 vCol;
                out vec4 fragColor;
                void main() {
                    vec4 t = texture(uTex, vUv * 4.0);
                    fragColor = vec4(mix(t.rgb, vCol.rgb, 0.45), vCol.a);
                }
            """.trimIndent()

            prog = linkProgram(
                compileShader(GLES31.GL_VERTEX_SHADER, vsSrc),
                compileShader(GLES31.GL_FRAGMENT_SHADER, fsSrc)
            )

            GLES31.glGenTextures(1, texId, 0)
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, texId[0])
            val texBuf = ByteBuffer.allocateDirect(256 * 256 * 4)
            for (y in 0 until 256) {
                for (x in 0 until 256) {
                    texBuf.put(((x xor y) and 0xFF).toByte())
                    texBuf.put(((x * 3 + y) and 0xFF).toByte())
                    texBuf.put(((x + y * 5) and 0xFF).toByte())
                    texBuf.put(0xFF.toByte())
                }
            }
            texBuf.flip()
            GLES31.glTexImage2D(GLES31.GL_TEXTURE_2D, 0, GLES31.GL_RGBA, 256, 256, 0, GLES31.GL_RGBA, GLES31.GL_UNSIGNED_BYTE, texBuf)
            GLES31.glGenerateMipmap(GLES31.GL_TEXTURE_2D)
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MIN_FILTER, GLES31.GL_LINEAR_MIPMAP_LINEAR)
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MAG_FILTER, GLES31.GL_LINEAR)

            GLES31.glViewport(0, 0, size, size)
            GLES31.glEnable(GLES31.GL_DEPTH_TEST)
            GLES31.glEnable(GLES31.GL_BLEND)
            GLES31.glBlendFunc(GLES31.GL_SRC_ALPHA, GLES31.GL_ONE_MINUS_SRC_ALPHA)

            GLES31.glUseProgram(prog)
            GLES31.glUniform1i(GLES31.glGetUniformLocation(prog, "uTotal"), triangles)
            GLES31.glUniform1i(GLES31.glGetUniformLocation(prog, "uTex"), 0)
            checkGlState("render3d init")?.let { error(it) }
        }

        /** Renders one frame ([passes] draws of the scene) and waits for GPU completion; returns error string or null. */
        fun drawFrame(passes: Int = 1): String? {
            GLES31.glClearColor(0.05f, 0.07f, 0.10f, 1.0f)
            GLES31.glClear(GLES31.GL_COLOR_BUFFER_BIT or GLES31.GL_DEPTH_BUFFER_BIT)
            repeat(passes) { GLES31.glDrawArrays(GLES31.GL_TRIANGLES, 0, triangles * 3) }
            GLES31.glFinish()
            return checkGlState("drawFrame")
        }

        /**
         * 64-bit FNV-1a checksum across 100% of pixels in the current framebuffer.
         * Returns `(hash, error)` and rejects GL errors, context resets, or uniform/blank frames.
         */
        fun hashFrame(): Pair<Long?, String?> {
            readBuf.clear()
            GLES31.glReadPixels(0, 0, size, size, GLES31.GL_RGBA, GLES31.GL_UNSIGNED_BYTE, readBuf)
            checkGlState("glReadPixels")?.let { return null to it }
            readBuf.asIntBuffer().get(pixelScratch, 0, pixelCount)
            if (isUniform(pixelScratch, pixelCount)) {
                return null to "framebuffer uniforme (desenho 3D ignorado ou corrompido)"
            }
            return fnv1a64(pixelScratch, pixelCount) to null
        }

        fun close() {
            GLES31.glDeleteTextures(1, texId, 0)
            GLES31.glDeleteProgram(prog)
        }
    }

    /**
     * Captures a verified stock-voltage 3D golden hash by rendering 2 consecutive identical frames.
     * Passing this hash to [runRender3dBench] ensures even deterministic frame-0 undervolt artifacts
     * are detected in Phase 2.
     */
    suspend fun captureRender3dGolden(
        triangles: Int = 60_000
    ): GpuBenchResult = withContext(Dispatchers.Default) {
        var session: EglSession? = null
        var scene: Render3dScene? = null
        try {
            val size = 512
            session = EglSession(size, size)
            scene = Render3dScene(size, triangles)

            var golden: Long? = null
            var divergences = 0
            for (f in 0 until 2) {
                if (!coroutineContext.isActive) break
                scene.drawFrame()?.let { err ->
                    return@withContext GpuBenchResult(false, f, divergences, 0.0, error = err)
                }
                val (hash, hashErr) = scene.hashFrame()
                if (hashErr != null || hash == null) {
                    return@withContext GpuBenchResult(false, f, divergences, 0.0, error = hashErr ?: "Falha hash 3D")
                }
                if (golden == null) golden = hash else if (golden != hash) divergences++
            }
            GpuBenchResult(
                ok = golden != null && divergences == 0,
                frames = 2,
                divergences = divergences,
                ratePerSec = 0.0,
                goldenHash = golden,
                error = if (divergences > 0) "golden 3D não determinístico em fábrica" else null
            )
        } catch (exc: Throwable) {
            if (exc is CancellationException) throw exc
            GpuBenchResult(false, 0, 0, 0.0, error = exc.message ?: "Erro ao capturar golden 3D")
        } finally {
            runCatching { scene?.close() }
            runCatching { session?.close() }
        }
    }

    /**
     * Full 3D rendering validation (60,000 triangles + mipmapped texture + depth test + alpha
     * blending + full-framebuffer 64-bit FNV-1a checksum per frame via glReadPixels).
     * When [expectedGolden] is supplied, frame 0 itself is verified against stock voltage output.
     */
    suspend fun runRender3dBench(
        durationMs: Long = 5000L,
        triangles: Int = 60_000,
        expectedGolden: Long? = null
    ): GpuBenchResult = withContext(Dispatchers.Default) {
        var session: EglSession? = null
        var scene: Render3dScene? = null
        try {
            val size = 512
            session = EglSession(size, size)
            scene = Render3dScene(size, triangles)

            var golden: Long? = expectedGolden
            var frames = 0
            var divergences = 0
            val startNs = System.nanoTime()
            val deadlineNs = startNs + durationMs * 1_000_000L

            while (System.nanoTime() < deadlineNs && coroutineContext.isActive) {
                scene.drawFrame()?.let { err ->
                    return@withContext GpuBenchResult(false, frames, divergences, 0.0, error = err)
                }
                val (hash, hashErr) = scene.hashFrame()
                if (hashErr != null || hash == null) {
                    return@withContext GpuBenchResult(false, frames, divergences, 0.0, error = hashErr ?: "Falha hash 3D")
                }
                if (golden == null) golden = hash else if (golden != hash) divergences++
                frames++
            }

            val elapsedSec = ((System.nanoTime() - startNs) / 1e9).coerceAtLeast(0.001)
            GpuBenchResult(
                ok = frames > 0 && divergences == 0,
                frames = frames,
                divergences = divergences,
                ratePerSec = frames / elapsedSec,
                goldenHash = golden
            )
        } catch (exc: Throwable) {
            if (exc is CancellationException) throw exc
            GpuBenchResult(false, 0, 0, 0.0, error = exc.message ?: "Erro GLES render 3D")
        } finally {
            runCatching { scene?.close() }
            runCatching { session?.close() }
        }
    }

    /** Continuous workload counters read by another coroutine while the workload runs. */
    class RenderLoadCounters {
        val frames = AtomicLong(0)
        /** Frames verified and count of checksum mismatches against the first frame (GPU compute error). */
        val checkedFrames = AtomicLong(0)
        val divergences = AtomicLong(0)
        /** Paused: GPU stays idle (unloaded baseline or clean curve/clock transition). */
        @Volatile var paused = false
        /**
         * Set by the render thread itself once it has seen [paused] with no frame in flight (or has
         * ended). Cleared before every [paused] check, so a pause request never races a new frame.
         */
        @Volatile var parked = false
        @Volatile var started = false
        @Volatile var error: String? = null
    }

    /**
     * Continuous 3D workload until coroutine cancellation: each frame draws the scene [passes] times
     * and checks the full-framebuffer 64-bit FNV-1a checksum every [checkEvery] frames. Never
     * suspends inside the loop so it stays pinned to one thread (required by the EGL context).
     */
    suspend fun runRender3dLoad(
        counters: RenderLoadCounters,
        triangles: Int = 60_000,
        passes: Int = 4,
        checkEvery: Int = 8
    ) = withContext(Dispatchers.Default) {
        var session: EglSession? = null
        var scene: Render3dScene? = null
        try {
            val size = 512
            session = EglSession(size, size)
            scene = Render3dScene(size, triangles)
            var golden: Long? = null
            var n = 0L
            counters.started = true
            while (coroutineContext.isActive) {
                counters.parked = false
                if (counters.paused) {
                    counters.parked = true
                    Thread.sleep(5)
                    continue
                }
                val drawErr = scene.drawFrame(passes)
                if (drawErr != null) {
                    counters.error = drawErr
                    break
                }
                n++
                counters.frames.incrementAndGet()
                if (n % checkEvery == 0L) {
                    val (hash, hashErr) = scene.hashFrame()
                    if (hashErr != null || hash == null) {
                        counters.error = hashErr ?: "Falha hash 3D"
                        break
                    }
                    counters.checkedFrames.incrementAndGet()
                    if (golden == null) golden = hash else if (hash != golden) counters.divergences.incrementAndGet()
                }
            }
        } catch (exc: Throwable) {
            if (exc is CancellationException) throw exc
            counters.error = exc.message ?: "Erro GLES na carga 3D"
        } finally {
            runCatching { scene?.close() }
            runCatching { session?.close() }
            counters.parked = true
        }
    }
}
