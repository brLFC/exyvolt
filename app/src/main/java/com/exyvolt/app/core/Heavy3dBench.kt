package com.exyvolt.app.core

import android.opengl.GLES31
import android.opengl.Matrix
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.nio.ByteOrder
import kotlin.coroutines.coroutineContext
import kotlin.math.cos
import kotlin.math.sin

/**
 * Heavy 3DMark-class (Wild Life Extreme / Steel Nomad Light pure-rasterization style — zero ray
 * tracing or ray marching) offscreen OpenGL ES 3.1 benchmark workload used by Silicon DNA to
 * generate realistic gaming-class GPU dynamic power (`C * V^2 * f`) and full-pipeline stability
 * stress across all Exynos Xclipse GPUs.
 *
 * Pipeline per frame (`2048 × 1152` flagship 1152p / `1920 × 1080` midrange 1080p offscreen —
 * calibrated to match 3DMark Wild Life Extreme's ~12–13 W sustained power envelope on Exynos
 * flagships so top clocks hold steady without hitting FurMark-class brownout draw):
 *  1. **Compute Pass**: 16,384-element particle & light simulation (`256 × 64` threads) using LDS
 *     `shared` reduction into SSBOs (`particles` + 24 flagship / 20 midrange dynamic clustered lights).
 *  2. **Shadow Map Pass**: `1024 × 1024` `DEPTH_COMPONENT24` pass rendering 65,536 3D triangles
 *     (displaced canyon terrain + 128 metallic monoliths/spheres) from the directional sun frustum.
 *  3. **Deferred G-Buffer MRT Pass**: Full-res × 3 MRTs (`RGBA8` Albedo/Metal, `RGBA16F`
 *     Normal/Rough, `RGBA16F` Emissive/AO) + `D24` depth, sampling two `1024 × 1024` mipmapped
 *     procedural PBR textures (exceeding L1/L2 cache to exercise memory bandwidth).
 *  4. **Deferred Clustered PBR Pass**: Fullscreen `RGBA16F` pure-rasterization shading pass with
 *     25-tap (5×5) PCF directional shadow, dual-lobe Cook-Torrance GGX PBR across sun + dynamic
 *     SSBO lights + hemisphere IBL reflection, and analytical height fog.
 *  5. **Transparent Particles + Separable Bloom + ACES Composite**: 4,096 depth-tested alpha
 *     particle quads over HDR, 3-pass separable half-res `RGBA16F` Gaussian bloom, and final
 *     heat-distortion + ACES Filmic tone-mapping composite to full-res `RGBA8`.
 *  6. **100%-Pixel Verification Compute Hash (every `checkEvery` frames, canonical phase 0)**:
 *     `128 × 72` flagship / `120 × 68` midrange workgroups (`16 × 16` threads) fold every single
 *     pixel of the final output via LDS FNV-1a + per-tile variance mask into an SSBO, rejecting
 *     blank/uniform frames and catching single-bit render corruptions against the stock golden hash.
 */
class Heavy3dBench(val tier: Heavy3dTier = ChipProfiles.current.heavy3dTier) {

    /** Tier-adapted render dimensions, light count, and verification tile grid. */
    data class Config(
        val width: Int,
        val height: Int,
        val lightCount: Int,
        val label: String
    ) {
        val bloomWidth: Int get() = width / 2
        val bloomHeight: Int get() = height / 2
        val hashGroupsX: Int get() = (width + HASH_TILE - 1) / HASH_TILE
        val hashGroupsY: Int get() = (height + HASH_TILE - 1) / HASH_TILE
        val hashTileCount: Int get() = hashGroupsX * hashGroupsY
        val workloadTag: String get() = "${label}_DeferredPBR_${lightCount}lights_PCF5x5_Bloom_ACES"

        companion object {
            fun forTier(tier: Heavy3dTier): Config = when (tier) {
                Heavy3dTier.FLAGSHIP -> Config(WIDTH, HEIGHT, LIGHT_COUNT, "1152p")
                Heavy3dTier.MIDRANGE -> Config(1920, 1080, 20, "1080p")
            }
        }
    }

    val config: Config = Config.forTier(tier)

    companion object {
        const val WIDTH = 2048
        const val HEIGHT = 1152
        const val BLOOM_WIDTH = WIDTH / 2
        const val BLOOM_HEIGHT = HEIGHT / 2
        const val SHADOW_SIZE = 1024
        const val PBR_TEX_SIZE = 1024
        const val TERRAIN_GRID = 128
        const val TERRAIN_TRIS = TERRAIN_GRID * TERRAIN_GRID * 2 // 32,768
        const val OBJECT_COUNT = 128
        const val OBJECT_TRIS = 256 // 16 x 8 UV sphere/monolith x 2 tris
        const val TOTAL_TRIS = TERRAIN_TRIS + OBJECT_COUNT * OBJECT_TRIS // 65,536
        const val PARTICLE_GROUPS = 256
        const val PARTICLE_COUNT = PARTICLE_GROUPS * 64 // 16,384
        const val DRAWN_PARTICLES = 4096
        const val LIGHT_COUNT = 24
        const val HASH_TILE = 16
        val HASH_GROUPS_X = (WIDTH + HASH_TILE - 1) / HASH_TILE   // 128
        val HASH_GROUPS_Y = (HEIGHT + HASH_TILE - 1) / HASH_TILE  // 72
        val HASH_TILE_COUNT = HASH_GROUPS_X * HASH_GROUPS_Y       // 9,216

        /**
         * Folds the per-tile `(hash, varianceMask)` pairs read back from `hashSsbo` into a 64-bit
         * FNV-1a checksum. Returns `null` when every tile has zero internal pixel variance and all
         * tile hashes match (blank/uniform frame guard). Pure Kotlin, JVM-testable.
         */
        internal fun foldTileHashes(interleaved: IntArray, tileCount: Int = HASH_TILE_COUNT): Long? {
            if (tileCount <= 0 || interleaved.size < tileCount * 2) return null
            var anyVariance = false
            val hashes = IntArray(tileCount)
            for (i in 0 until tileCount) {
                hashes[i] = interleaved[i * 2]
                if (interleaved[i * 2 + 1] != 0) anyVariance = true
            }
            if (!anyVariance && GpuBenchEngine.isUniform(hashes, tileCount)) return null
            return GpuBenchEngine.fnv1a64(hashes, tileCount)
        }
    }

    /**
     * Runs the continuous 3DMark-class workload until coroutine cancellation. Must stay pinned to a
     * single thread (`Dispatchers.Default` loop without suspending while EGL is current).
     *
     * Non-checked frames orbit the camera & animate lights (`phase = 1..15`) to keep geometry,
     * shadows, and tile traffic continuously moving like a real benchmark flythrough; checked frames
     * render canonical `phase = 0` and verify all 2,073,600 pixels against stock-voltage golden.
     */
    suspend fun runLoad(
        counters: GpuBenchEngine.RenderLoadCounters,
        checkEvery: Int = 4
    ) = withContext(Dispatchers.Default) {
        var session: GpuBenchEngine.EglSession? = null
        var scene: Heavy3dScene? = null
        try {
            session = GpuBenchEngine.EglSession(16, 16)
            scene = Heavy3dScene(config)

            var golden: Long? = null
            var goldenConfirmed = false
            var n = 0L
            counters.started = true

            while (coroutineContext.isActive) {
                if (counters.paused) {
                    counters.inFrame = false
                    Thread.sleep(5)
                    continue
                }
                // First two frames use canonical phase 0 at stock (during warmup) to lock and confirm
                // a deterministic stock golden hash; afterwards animate camera on non-checked frames.
                val shouldCheck = !goldenConfirmed || ((n + 1) % checkEvery == 0L)
                val phase = if (shouldCheck) 0 else ((n % 15L) + 1L).toInt()

                counters.inFrame = true
                val drawErr = scene.drawFrame(phase)
                if (drawErr != null) {
                    counters.inFrame = false
                    counters.error = drawErr
                    break
                }
                n++
                counters.frames.incrementAndGet()

                if (shouldCheck) {
                    val (hash, hashErr) = scene.hashFinalFrame()
                    counters.inFrame = false
                    if (hashErr != null || hash == null) {
                        counters.error = hashErr ?: "Falha hash 3D"
                        break
                    }
                    counters.checkedFrames.incrementAndGet()
                    when {
                        golden == null -> golden = hash
                        !goldenConfirmed -> {
                            if (hash != golden) {
                                counters.error = "carga 3D pesada não determinística em fábrica"
                                break
                            }
                            goldenConfirmed = true
                        }
                        hash != golden -> counters.divergences.incrementAndGet()
                    }
                } else {
                    counters.inFrame = false
                }
            }
        } catch (exc: Throwable) {
            if (exc is CancellationException) throw exc
            counters.error = exc.message ?: "Erro GLES na carga 3D pesada"
        } finally {
            counters.inFrame = false
            runCatching { scene?.close() }
            runCatching { session?.close() }
        }
    }

    /**
     * Persistent single-threaded runner for Auto-Sweep Phase 2: compiles all 10 GLES 3.1 shaders
     * and bakes the dual 1024x1024 PBR maps once across all validated clocks, ensuring Auto-Sweep
     * Phase 2 and Silicon DNA stress the exact same 3DMark-weight pure-rasterization workload.
     */
    inner class PersistentHeavy3dRunner {
        private var session: GpuBenchEngine.EglSession? = null
        private var scene: Heavy3dScene? = null

        fun open() {
            if (session != null) return
            val s = GpuBenchEngine.EglSession(16, 16)
            try {
                scene = Heavy3dScene(config)
                session = s
            } catch (exc: Throwable) {
                runCatching { scene?.close() }
                scene = null
                runCatching { s.close() }
                throw exc
            }
        }

        /** Captures a 2-frame stock-voltage golden hash covering 100% of all 1920x1080 pixels. */
        fun captureGolden(): GpuBenchResult {
            val sc = scene ?: return GpuBenchResult(false, 0, 0, 0.0, error = "Heavy3dRunner fechado")
            var golden: Long? = null
            var divergences = 0
            for (f in 0 until 2) {
                sc.drawFrame(0)?.let { err ->
                    return GpuBenchResult(false, f, divergences, 0.0, error = err)
                }
                val (hash, hashErr) = sc.hashFinalFrame()
                if (hashErr != null || hash == null) {
                    return GpuBenchResult(false, f, divergences, 0.0, error = hashErr ?: "Falha hash 3D")
                }
                if (golden == null) golden = hash else if (golden != hash) divergences++
            }
            return GpuBenchResult(
                ok = golden != null && divergences == 0,
                frames = 2,
                divergences = divergences,
                ratePerSec = 0.0,
                goldenHash = golden,
                error = if (divergences > 0) "golden 3D pesado não determinístico em fábrica" else null
            )
        }

        /**
         * Runs the 1080p pure-rasterization workload for [durationMs]. Frame 0 and every
         * [checkEvery]-th frame render canonical phase 0 and verify 100% of pixels against
         * [expectedGolden]; intermediate frames animate camera/lights (phases 1..15).
         */
        fun measure(
            durationMs: Long = 4500L,
            expectedGolden: Long? = null,
            checkEvery: Int = 4,
            isActive: () -> Boolean = { true }
        ): GpuBenchResult {
            val sc = scene ?: return GpuBenchResult(false, 0, 0, 0.0, error = "Heavy3dRunner fechado")
            var golden: Long? = expectedGolden
            var frames = 0
            var divergences = 0
            val startNs = System.nanoTime()
            val deadlineNs = startNs + durationMs * 1_000_000L

            while (System.nanoTime() < deadlineNs && isActive()) {
                val shouldCheck = frames == 0 || ((frames + 1) % checkEvery == 0)
                val phase = if (shouldCheck) 0 else ((frames % 15) + 1)
                sc.drawFrame(phase)?.let { err ->
                    return GpuBenchResult(false, frames, divergences, 0.0, error = err)
                }
                if (shouldCheck) {
                    val (hash, hashErr) = sc.hashFinalFrame()
                    if (hashErr != null || hash == null) {
                        return GpuBenchResult(false, frames, divergences, 0.0, error = hashErr ?: "Falha hash 3D")
                    }
                    if (golden == null) golden = hash else if (golden != hash) divergences++
                }
                frames++
            }
            // Always verify a final canonical frame if the loop ended on a non-checked animated frame.
            if (frames > 0 && frames % checkEvery != 0 && isActive()) {
                sc.drawFrame(0)?.let { err ->
                    return GpuBenchResult(false, frames, divergences, 0.0, error = err)
                }
                val (hash, hashErr) = sc.hashFinalFrame()
                if (hashErr != null || hash == null) {
                    return GpuBenchResult(false, frames, divergences, 0.0, error = hashErr ?: "Falha hash 3D")
                }
                if (golden == null) golden = hash else if (golden != hash) divergences++
                frames++
            }

            val elapsedSec = ((System.nanoTime() - startNs) / 1e9).coerceAtLeast(0.001)
            return GpuBenchResult(
                ok = frames > 0 && divergences == 0,
                frames = frames,
                divergences = divergences,
                ratePerSec = frames / elapsedSec,
                goldenHash = golden
            )
        }

        fun close() {
            runCatching { scene?.close() }
            scene = null
            runCatching { session?.close() }
            session = null
        }
    }

    /** Multi-pass GLES 3.1 offscreen pure-rasterization Deferred PBR + Shadow + Compute + Bloom scene. */
    private class Heavy3dScene(private val cfg: Config) {
        private val vao = IntArray(1)
        private val fbos = IntArray(8) // pbrBake, shadow, gbuf, hdrDeferred, bloomA, bloomB, final, hdrParticles
        private val textures = IntArray(10) // pbrAlbedo, pbrNormal, shadowDepth, gAlbedo, gNormal, gEmissive, gDepth, hdr, bloomA, bloomB
        private val finalTex = IntArray(1)
        private val ssbos = IntArray(3) // particles, lights, hash

        private val bakeProg: Int
        private val simProg: Int
        private val shadowProg: Int
        private val gbufProg: Int
        private val deferredProg: Int
        private val particleProg: Int
        private val bloomExtractProg: Int
        private val bloomBlurProg: Int
        private val compositeProg: Int
        private val hashProg: Int

        // Uniform locations cached once at startup to eliminate per-frame GL lookups.
        private val uSimTime: Int
        private val uShadowVP: Int
        private val uShadowTime: Int
        private val uGbufVP: Int
        private val uGbufTime: Int
        private val uDefInvVP: Int
        private val uDefLightVP: Int
        private val uDefCamPos: Int
        private val uDefSunDir: Int
        private val uPartVP: Int
        private val uPartCamRight: Int
        private val uPartCamUp: Int
        private val uBlurDir: Int
        private val uCompTime: Int

        private val hdrFormat: Int
        private val hashScratch = IntArray(cfg.hashTileCount * 2)

        // Reusable matrix buffers (zero per-frame allocations).
        private val viewMat = FloatArray(16)
        private val projMat = FloatArray(16)
        private val vpMat = FloatArray(16)
        private val invVpMat = FloatArray(16)
        private val lightView = FloatArray(16)
        private val lightProj = FloatArray(16)
        private val lightVp = FloatArray(16)

        init {
            GLES31.glGenVertexArrays(1, vao, 0)
            GLES31.glBindVertexArray(vao[0])

            val exts = GLES31.glGetString(GLES31.GL_EXTENSIONS).orEmpty()
            val supportsFloatFbo = exts.contains("EXT_color_buffer_float") || exts.contains("EXT_color_buffer_half_float")
            hdrFormat = if (supportsFloatFbo) GLES31.GL_RGBA16F else GLES31.GL_RGBA8

            // Compile and link all pipeline stages.
            val lightsStr = cfg.lightCount.toString()
            bakeProg = linkFs(BAKE_PBR_FS)
            simProg = GpuBenchEngine.linkProgram(
                GpuBenchEngine.compileShader(GLES31.GL_COMPUTE_SHADER, SIM_CS.replace("@LIGHTS@", lightsStr))
            )
            shadowProg = GpuBenchEngine.linkProgram(
                GpuBenchEngine.compileShader(GLES31.GL_VERTEX_SHADER, SCENE_VS),
                GpuBenchEngine.compileShader(GLES31.GL_FRAGMENT_SHADER, SHADOW_FS)
            )
            gbufProg = GpuBenchEngine.linkProgram(
                GpuBenchEngine.compileShader(GLES31.GL_VERTEX_SHADER, SCENE_VS),
                GpuBenchEngine.compileShader(GLES31.GL_FRAGMENT_SHADER, GBUF_FS)
            )
            deferredProg = linkFs(DEFERRED_FS.replace("@LIGHTS@", lightsStr))
            particleProg = GpuBenchEngine.linkProgram(
                GpuBenchEngine.compileShader(GLES31.GL_VERTEX_SHADER, PARTICLE_VS),
                GpuBenchEngine.compileShader(GLES31.GL_FRAGMENT_SHADER, PARTICLE_FS)
            )
            bloomExtractProg = linkFs(BLOOM_EXTRACT_FS)
            bloomBlurProg = linkFs(BLOOM_BLUR_FS)
            compositeProg = linkFs(COMPOSITE_FS)
            hashProg = GpuBenchEngine.linkProgram(GpuBenchEngine.compileShader(GLES31.GL_COMPUTE_SHADER, HASH_CS))

            // Cache uniforms & static texture unit bindings.
            uSimTime = GLES31.glGetUniformLocation(simProg, "uTime")
            uShadowVP = GLES31.glGetUniformLocation(shadowProg, "uViewProj")
            uShadowTime = GLES31.glGetUniformLocation(shadowProg, "uTime")
            uGbufVP = GLES31.glGetUniformLocation(gbufProg, "uViewProj")
            uGbufTime = GLES31.glGetUniformLocation(gbufProg, "uTime")
            GLES31.glUseProgram(gbufProg)
            GLES31.glUniform1i(GLES31.glGetUniformLocation(gbufProg, "uAlbedoTex"), 0)
            GLES31.glUniform1i(GLES31.glGetUniformLocation(gbufProg, "uNormalTex"), 1)

            uDefInvVP = GLES31.glGetUniformLocation(deferredProg, "uInvViewProj")
            uDefLightVP = GLES31.glGetUniformLocation(deferredProg, "uLightVP")
            uDefCamPos = GLES31.glGetUniformLocation(deferredProg, "uCamPos")
            uDefSunDir = GLES31.glGetUniformLocation(deferredProg, "uSunDir")
            GLES31.glUseProgram(deferredProg)
            GLES31.glUniform1i(GLES31.glGetUniformLocation(deferredProg, "uGAlbedo"), 0)
            GLES31.glUniform1i(GLES31.glGetUniformLocation(deferredProg, "uGNormal"), 1)
            GLES31.glUniform1i(GLES31.glGetUniformLocation(deferredProg, "uGEmissive"), 2)
            GLES31.glUniform1i(GLES31.glGetUniformLocation(deferredProg, "uGDepth"), 3)
            GLES31.glUniform1i(GLES31.glGetUniformLocation(deferredProg, "uShadow"), 4)

            uPartVP = GLES31.glGetUniformLocation(particleProg, "uViewProj")
            uPartCamRight = GLES31.glGetUniformLocation(particleProg, "uCamRight")
            uPartCamUp = GLES31.glGetUniformLocation(particleProg, "uCamUp")

            GLES31.glUseProgram(bloomExtractProg)
            GLES31.glUniform1i(GLES31.glGetUniformLocation(bloomExtractProg, "uHdr"), 0)

            uBlurDir = GLES31.glGetUniformLocation(bloomBlurProg, "uDir")
            GLES31.glUseProgram(bloomBlurProg)
            GLES31.glUniform1i(GLES31.glGetUniformLocation(bloomBlurProg, "uSrc"), 0)

            uCompTime = GLES31.glGetUniformLocation(compositeProg, "uTime")
            GLES31.glUseProgram(compositeProg)
            GLES31.glUniform1i(GLES31.glGetUniformLocation(compositeProg, "uHdr"), 0)
            GLES31.glUniform1i(GLES31.glGetUniformLocation(compositeProg, "uBloom"), 1)

            GLES31.glUseProgram(hashProg)
            GLES31.glUniform1i(GLES31.glGetUniformLocation(hashProg, "uFinalTex"), 0)
            GLES31.glUniform1i(GLES31.glGetUniformLocation(hashProg, "uWidth"), cfg.width)
            GLES31.glUniform1i(GLES31.glGetUniformLocation(hashProg, "uHeight"), cfg.height)

            // Allocate textures, FBOs, and SSBOs.
            GLES31.glGenTextures(textures.size, textures, 0)
            GLES31.glGenTextures(1, finalTex, 0)
            GLES31.glGenFramebuffers(fbos.size, fbos, 0)
            GLES31.glGenBuffers(ssbos.size, ssbos, 0)

            // 0..1: 1024x1024 procedural PBR textures (repeat + trilinear mipmaps)
            allocColorTex(textures[0], PBR_TEX_SIZE, PBR_TEX_SIZE, GLES31.GL_RGBA8, repeat = true, mipmap = true)
            allocColorTex(textures[1], PBR_TEX_SIZE, PBR_TEX_SIZE, GLES31.GL_RGBA8, repeat = true, mipmap = true)
            // 2: 1024x1024 Shadow Map (DEPTH_COMPONENT24, GL_NEAREST for core GLES 3.1 sampler2D)
            allocDepthTex(textures[2], SHADOW_SIZE, SHADOW_SIZE)
            // 3..6: Deferred G-Buffer MRTs + D24 depth texture
            allocColorTex(textures[3], cfg.width, cfg.height, GLES31.GL_RGBA8, linear = false)
            allocColorTex(textures[4], cfg.width, cfg.height, hdrFormat, linear = false)
            allocColorTex(textures[5], cfg.width, cfg.height, hdrFormat, linear = false)
            allocDepthTex(textures[6], cfg.width, cfg.height)
            // 7: HDR Lighting
            allocColorTex(textures[7], cfg.width, cfg.height, hdrFormat, linear = true)
            // 8..9: Half-res Bloom ping-pong
            allocColorTex(textures[8], cfg.bloomWidth, cfg.bloomHeight, hdrFormat, linear = true)
            allocColorTex(textures[9], cfg.bloomWidth, cfg.bloomHeight, hdrFormat, linear = true)
            // Final LDR output
            allocColorTex(finalTex[0], cfg.width, cfg.height, GLES31.GL_RGBA8, linear = false)

            // FBO 0: PBR Bake MRT
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, fbos[0])
            GLES31.glFramebufferTexture2D(GLES31.GL_FRAMEBUFFER, GLES31.GL_COLOR_ATTACHMENT0, GLES31.GL_TEXTURE_2D, textures[0], 0)
            GLES31.glFramebufferTexture2D(GLES31.GL_FRAMEBUFFER, GLES31.GL_COLOR_ATTACHMENT1, GLES31.GL_TEXTURE_2D, textures[1], 0)
            GLES31.glDrawBuffers(2, intArrayOf(GLES31.GL_COLOR_ATTACHMENT0, GLES31.GL_COLOR_ATTACHMENT1), 0)
            checkFbo("pbrBake")

            // FBO 1: Shadow Depth
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, fbos[1])
            GLES31.glFramebufferTexture2D(GLES31.GL_FRAMEBUFFER, GLES31.GL_DEPTH_ATTACHMENT, GLES31.GL_TEXTURE_2D, textures[2], 0)
            GLES31.glDrawBuffers(1, intArrayOf(GLES31.GL_NONE), 0)
            checkFbo("shadow")

            // FBO 2: Deferred G-Buffer MRT (3 colors + depth)
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, fbos[2])
            GLES31.glFramebufferTexture2D(GLES31.GL_FRAMEBUFFER, GLES31.GL_COLOR_ATTACHMENT0, GLES31.GL_TEXTURE_2D, textures[3], 0)
            GLES31.glFramebufferTexture2D(GLES31.GL_FRAMEBUFFER, GLES31.GL_COLOR_ATTACHMENT1, GLES31.GL_TEXTURE_2D, textures[4], 0)
            GLES31.glFramebufferTexture2D(GLES31.GL_FRAMEBUFFER, GLES31.GL_COLOR_ATTACHMENT2, GLES31.GL_TEXTURE_2D, textures[5], 0)
            GLES31.glFramebufferTexture2D(GLES31.GL_FRAMEBUFFER, GLES31.GL_DEPTH_ATTACHMENT, GLES31.GL_TEXTURE_2D, textures[6], 0)
            GLES31.glDrawBuffers(
                3,
                intArrayOf(GLES31.GL_COLOR_ATTACHMENT0, GLES31.GL_COLOR_ATTACHMENT1, GLES31.GL_COLOR_ATTACHMENT2),
                0
            )
            checkFbo("gbuffer")

            // FBO 3: HDR Deferred Lighting (color-only so sampling gDepth has zero FBO feedback loop)
            bindSingleColorFbo(fbos[3], textures[7], "hdrDeferred")

            // FBO 7: HDR + shared G-Buffer depth (strictly for Pass 5a depth-tested transparent particles)
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, fbos[7])
            GLES31.glFramebufferTexture2D(GLES31.GL_FRAMEBUFFER, GLES31.GL_COLOR_ATTACHMENT0, GLES31.GL_TEXTURE_2D, textures[7], 0)
            GLES31.glFramebufferTexture2D(GLES31.GL_FRAMEBUFFER, GLES31.GL_DEPTH_ATTACHMENT, GLES31.GL_TEXTURE_2D, textures[6], 0)
            GLES31.glDrawBuffers(1, intArrayOf(GLES31.GL_COLOR_ATTACHMENT0), 0)
            checkFbo("hdrParticles")

            // FBO 4 & 5: Bloom A / B
            bindSingleColorFbo(fbos[4], textures[8], "bloomA")
            bindSingleColorFbo(fbos[5], textures[9], "bloomB")
            // FBO 6: Final LDR
            bindSingleColorFbo(fbos[6], finalTex[0], "final")

            // SSBO 0: Particles (16,384 * 2 * vec4 = 512 KB)
            GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, ssbos[0])
            GLES31.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, PARTICLE_COUNT * 32, null, GLES31.GL_DYNAMIC_DRAW)
            GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, ssbos[0])

            // SSBO 1: Dynamic clustered lights (lightCount * 2 * vec4)
            GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, ssbos[1])
            GLES31.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, cfg.lightCount * 32, null, GLES31.GL_DYNAMIC_DRAW)
            GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 1, ssbos[1])

            // SSBO 2: 100%-pixel verification tile hashes (hashTileCount * uvec2)
            GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, ssbos[2])
            GLES31.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, cfg.hashTileCount * 8, null, GLES31.GL_DYNAMIC_READ)
            GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 2, ssbos[2])

            // One-shot GPU bake of both 1024x1024 procedural PBR maps + mipmap chains (~1 ms on GPU).
            GLES31.glDisable(GLES31.GL_DEPTH_TEST)
            GLES31.glDisable(GLES31.GL_BLEND)
            GLES31.glDisable(GLES31.GL_CULL_FACE)
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, fbos[0])
            GLES31.glViewport(0, 0, PBR_TEX_SIZE, PBR_TEX_SIZE)
            GLES31.glUseProgram(bakeProg)
            GLES31.glDrawArrays(GLES31.GL_TRIANGLES, 0, 3)
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, textures[0])
            GLES31.glGenerateMipmap(GLES31.GL_TEXTURE_2D)
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, textures[1])
            GLES31.glGenerateMipmap(GLES31.GL_TEXTURE_2D)
            GLES31.glFinish()

            GpuBenchEngine.checkGlState("heavy3d init")?.let { error(it) }
        }

        private fun linkFs(fsSrc: String): Int = GpuBenchEngine.linkProgram(
            GpuBenchEngine.compileShader(GLES31.GL_VERTEX_SHADER, FULLSCREEN_VS),
            GpuBenchEngine.compileShader(GLES31.GL_FRAGMENT_SHADER, fsSrc)
        )

        private fun allocColorTex(
            id: Int,
            w: Int,
            h: Int,
            internalFormat: Int,
            repeat: Boolean = false,
            mipmap: Boolean = false,
            linear: Boolean = true
        ) {
            val type = if (internalFormat == GLES31.GL_RGBA16F) GLES31.GL_HALF_FLOAT else GLES31.GL_UNSIGNED_BYTE
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, id)
            GLES31.glTexImage2D(GLES31.GL_TEXTURE_2D, 0, internalFormat, w, h, 0, GLES31.GL_RGBA, type, null)
            val minFilter = when {
                mipmap -> GLES31.GL_LINEAR_MIPMAP_LINEAR
                linear -> GLES31.GL_LINEAR
                else -> GLES31.GL_NEAREST
            }
            val magFilter = if (linear || mipmap) GLES31.GL_LINEAR else GLES31.GL_NEAREST
            val wrap = if (repeat) GLES31.GL_REPEAT else GLES31.GL_CLAMP_TO_EDGE
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MIN_FILTER, minFilter)
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MAG_FILTER, magFilter)
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_WRAP_S, wrap)
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_WRAP_T, wrap)
        }

        private fun allocDepthTex(id: Int, w: Int, h: Int) {
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, id)
            GLES31.glTexImage2D(
                GLES31.GL_TEXTURE_2D,
                0,
                GLES31.GL_DEPTH_COMPONENT24,
                w,
                h,
                0,
                GLES31.GL_DEPTH_COMPONENT,
                GLES31.GL_UNSIGNED_INT,
                null
            )
            // GL_NEAREST is guaranteed core-complete for sampler2D depth sampling on GLES 3.1.
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MIN_FILTER, GLES31.GL_NEAREST)
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MAG_FILTER, GLES31.GL_NEAREST)
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_WRAP_S, GLES31.GL_CLAMP_TO_EDGE)
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_WRAP_T, GLES31.GL_CLAMP_TO_EDGE)
        }

        private fun bindSingleColorFbo(fbo: Int, tex: Int, tag: String) {
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, fbo)
            GLES31.glFramebufferTexture2D(GLES31.GL_FRAMEBUFFER, GLES31.GL_COLOR_ATTACHMENT0, GLES31.GL_TEXTURE_2D, tex, 0)
            GLES31.glDrawBuffers(1, intArrayOf(GLES31.GL_COLOR_ATTACHMENT0), 0)
            checkFbo(tag)
        }

        private fun checkFbo(tag: String) {
            val status = GLES31.glCheckFramebufferStatus(GLES31.GL_FRAMEBUFFER)
            require(status == GLES31.GL_FRAMEBUFFER_COMPLETE) {
                "FBO $tag incompleto: 0x${status.toString(16)}"
            }
        }

        /** Executes all 5 rendering + compute passes for deterministic camera [phase]. */
        fun drawFrame(phase: Int): String? {
            val t = phase * 0.21f
            val angle = 0.65f + t * 0.35f
            val camX = (cos(angle.toDouble()) * 13.5).toFloat()
            val camZ = (sin(angle.toDouble()) * 13.5).toFloat()
            val camY = 5.4f + (sin((t * 0.7).toDouble()) * 0.9).toFloat()

            Matrix.setLookAtM(viewMat, 0, camX, camY, camZ, 0f, 1.4f, 0f, 0f, 1f, 0f)
            Matrix.perspectiveM(projMat, 0, 52f, cfg.width.toFloat() / cfg.height.toFloat(), 0.4f, 65f)
            Matrix.multiplyMM(vpMat, 0, projMat, 0, viewMat, 0)
            Matrix.invertM(invVpMat, 0, vpMat, 0)

            // Directional sun matrix for 1024x1024 shadow map.
            val sunX = 14.0f
            val sunY = 18.0f
            val sunZ = 10.0f
            val sunLen = kotlin.math.sqrt((sunX * sunX + sunY * sunY + sunZ * sunZ).toDouble()).toFloat()
            Matrix.setLookAtM(lightView, 0, sunX, sunY, sunZ, 0f, 0f, 0f, 0f, 1f, 0f)
            Matrix.orthoM(lightProj, 0, -19f, 19f, -19f, 19f, 2f, 52f)
            Matrix.multiplyMM(lightVp, 0, lightProj, 0, lightView, 0)

            // Pass 1: Compute particle + clustered light simulation (16,384 threads + LDS).
            GLES31.glUseProgram(simProg)
            GLES31.glUniform1f(uSimTime, t)
            GLES31.glDispatchCompute(PARTICLE_GROUPS, 1, 1)
            GLES31.glMemoryBarrier(GLES31.GL_SHADER_STORAGE_BARRIER_BIT)

            // Pass 2: Directional Shadow Map (1024x1024 D24).
            unbindTexUnits()
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, fbos[1])
            GLES31.glViewport(0, 0, SHADOW_SIZE, SHADOW_SIZE)
            GLES31.glEnable(GLES31.GL_DEPTH_TEST)
            GLES31.glDepthMask(true)
            GLES31.glDisable(GLES31.GL_BLEND)
            GLES31.glEnable(GLES31.GL_CULL_FACE)
            GLES31.glCullFace(GLES31.GL_FRONT)
            GLES31.glClear(GLES31.GL_DEPTH_BUFFER_BIT)
            GLES31.glUseProgram(shadowProg)
            GLES31.glUniformMatrix4fv(uShadowVP, 1, false, lightVp, 0)
            GLES31.glUniform1f(uShadowTime, t)
            GLES31.glDrawArrays(GLES31.GL_TRIANGLES, 0, TOTAL_TRIS * 3)

            // Pass 3: Deferred G-Buffer MRT (3 MRTs + D24).
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, fbos[2])
            GLES31.glViewport(0, 0, cfg.width, cfg.height)
            GLES31.glCullFace(GLES31.GL_BACK)
            GLES31.glClearColor(0f, 0f, 0f, 0f)
            GLES31.glClear(GLES31.GL_COLOR_BUFFER_BIT or GLES31.GL_DEPTH_BUFFER_BIT)
            GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, textures[0])
            GLES31.glActiveTexture(GLES31.GL_TEXTURE1)
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, textures[1])
            GLES31.glUseProgram(gbufProg)
            GLES31.glUniformMatrix4fv(uGbufVP, 1, false, vpMat, 0)
            GLES31.glUniform1f(uGbufTime, t)
            GLES31.glDrawArrays(GLES31.GL_TRIANGLES, 0, TOTAL_TRIS * 3)

            // Pass 4: Deferred Clustered PBR (clustered omni lights + 25-tap PCF soft shadows + height fog).
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, fbos[3])
            GLES31.glViewport(0, 0, cfg.width, cfg.height)
            GLES31.glDisable(GLES31.GL_DEPTH_TEST)
            GLES31.glDepthMask(false)
            GLES31.glDisable(GLES31.GL_CULL_FACE)
            GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, textures[3])
            GLES31.glActiveTexture(GLES31.GL_TEXTURE1)
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, textures[4])
            GLES31.glActiveTexture(GLES31.GL_TEXTURE2)
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, textures[5])
            GLES31.glActiveTexture(GLES31.GL_TEXTURE3)
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, textures[6])
            GLES31.glActiveTexture(GLES31.GL_TEXTURE4)
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, textures[2])
            GLES31.glUseProgram(deferredProg)
            GLES31.glUniformMatrix4fv(uDefInvVP, 1, false, invVpMat, 0)
            GLES31.glUniformMatrix4fv(uDefLightVP, 1, false, lightVp, 0)
            GLES31.glUniform3f(uDefCamPos, camX, camY, camZ)
            GLES31.glUniform3f(uDefSunDir, sunX / sunLen, sunY / sunLen, sunZ / sunLen)
            GLES31.glDrawArrays(GLES31.GL_TRIANGLES, 0, 3)

            // Pass 5a: Translucent alpha particles depth-tested over HDR FBO (no depth sampler bound).
            unbindTexUnits()
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, fbos[7])
            GLES31.glEnable(GLES31.GL_DEPTH_TEST)
            GLES31.glDepthMask(false)
            GLES31.glEnable(GLES31.GL_BLEND)
            GLES31.glBlendFunc(GLES31.GL_SRC_ALPHA, GLES31.GL_ONE)
            GLES31.glUseProgram(particleProg)
            GLES31.glUniformMatrix4fv(uPartVP, 1, false, vpMat, 0)
            // Camera right and up vectors are rows 0 and 1 of the view matrix (column-major).
            GLES31.glUniform3f(uPartCamRight, viewMat[0], viewMat[4], viewMat[8])
            GLES31.glUniform3f(uPartCamUp, viewMat[1], viewMat[5], viewMat[9])
            GLES31.glDrawArrays(GLES31.GL_TRIANGLES, 0, DRAWN_PARTICLES * 6)

            // Pass 5b: Bloom bright-pass extract (half-res).
            unbindTexUnits()
            GLES31.glDisable(GLES31.GL_DEPTH_TEST)
            GLES31.glDisable(GLES31.GL_BLEND)
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, fbos[4])
            GLES31.glViewport(0, 0, cfg.bloomWidth, cfg.bloomHeight)
            GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, textures[7])
            GLES31.glUseProgram(bloomExtractProg)
            GLES31.glDrawArrays(GLES31.GL_TRIANGLES, 0, 3)

            // Pass 5c: Separable 9-tap Bloom H-blur (bloomA -> bloomB).
            unbindTexUnits()
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, fbos[5])
            GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, textures[8])
            GLES31.glUseProgram(bloomBlurProg)
            GLES31.glUniform2f(uBlurDir, 1f / cfg.bloomWidth.toFloat(), 0f)
            GLES31.glDrawArrays(GLES31.GL_TRIANGLES, 0, 3)

            // Pass 5d: Separable 9-tap Bloom V-blur (bloomB -> bloomA).
            unbindTexUnits()
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, fbos[4])
            GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, textures[9])
            GLES31.glUniform2f(uBlurDir, 0f, 1f / cfg.bloomHeight.toFloat())
            GLES31.glDrawArrays(GLES31.GL_TRIANGLES, 0, 3)

            // Pass 5e: Final ACES Filmic Tone-Mapping + Heat Distortion Composite (RGBA8).
            unbindTexUnits()
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, fbos[6])
            GLES31.glViewport(0, 0, cfg.width, cfg.height)
            GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, textures[7])
            GLES31.glActiveTexture(GLES31.GL_TEXTURE1)
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, textures[8])
            GLES31.glUseProgram(compositeProg)
            GLES31.glUniform1f(uCompTime, t)
            GLES31.glDrawArrays(GLES31.GL_TRIANGLES, 0, 3)

            GLES31.glFinish()
            return GpuBenchEngine.checkGlState("heavy3d frame")
        }

        /**
         * Dispatches the 100%-pixel verification compute shader over the `1920 × 1080` final LDR
         * framebuffer and folds all 8,160 workgroup tile hashes into a single 64-bit FNV-1a digest.
         */
        fun hashFinalFrame(): Pair<Long?, String?> {
            GLES31.glBindFramebuffer(GLES31.GL_FRAMEBUFFER, 0)
            GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT or GLES31.GL_FRAMEBUFFER_BARRIER_BIT)
            GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, finalTex[0])
            GLES31.glUseProgram(hashProg)
            GLES31.glDispatchCompute(cfg.hashGroupsX, cfg.hashGroupsY, 1)
            GLES31.glMemoryBarrier(GLES31.GL_BUFFER_UPDATE_BARRIER_BIT)
            GLES31.glFinish()
            GpuBenchEngine.checkGlState("heavy3d hash dispatch")?.let { return null to it }

            GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, ssbos[2])
            val mapped = GLES31.glMapBufferRange(
                GLES31.GL_SHADER_STORAGE_BUFFER,
                0,
                cfg.hashTileCount * 8,
                GLES31.GL_MAP_READ_BIT
            ) as? java.nio.ByteBuffer ?: return null to "glMapBufferRange retornou null (heavy3d hash)"
            val unmappedOk: Boolean
            try {
                mapped.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(hashScratch, 0, cfg.hashTileCount * 2)
            } finally {
                unmappedOk = GLES31.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
            }
            if (!unmappedOk) return null to "glUnmapBuffer retornou false (heavy3d hash)"
            GpuBenchEngine.checkGlState("heavy3d hash readback")?.let { return null to it }

            val digest = foldTileHashes(hashScratch, cfg.hashTileCount)
                ?: return null to "framebuffer ${cfg.label} uniforme (desenho 3D ignorado ou corrompido)"
            return digest to null
        }

        private fun unbindTexUnits() {
            for (u in 0..4) {
                GLES31.glActiveTexture(GLES31.GL_TEXTURE0 + u)
                GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, 0)
            }
        }

        fun close() {
            GLES31.glDeleteBuffers(ssbos.size, ssbos, 0)
            GLES31.glDeleteFramebuffers(fbos.size, fbos, 0)
            GLES31.glDeleteTextures(textures.size, textures, 0)
            GLES31.glDeleteTextures(1, finalTex, 0)
            GLES31.glDeleteVertexArrays(1, vao, 0)
            intArrayOf(
                bakeProg, simProg, shadowProg, gbufProg, deferredProg,
                particleProg, bloomExtractProg, bloomBlurProg, compositeProg, hashProg
            ).forEach { GLES31.glDeleteProgram(it) }
        }
    }
}

private const val FULLSCREEN_VS = """#version 310 es
out vec2 vUv;
void main() {
    vec2 p = vec2((gl_VertexID == 1) ? 3.0 : -1.0, (gl_VertexID == 2) ? 3.0 : -1.0);
    gl_Position = vec4(p, 0.0, 1.0);
    vUv = p * 0.5 + 0.5;
}
"""

private const val BAKE_PBR_FS = """#version 310 es
precision highp float;
in vec2 vUv;
layout(location = 0) out vec4 outAlbedoMetal;
layout(location = 1) out vec4 outNormalRough;

float hash21(vec2 p) {
    p = fract(p * vec2(123.34, 456.21));
    p += dot(p, p + 45.32);
    return fract(p.x * p.y);
}

float noise(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    float a = hash21(mod(i, 64.0));
    float b = hash21(mod(i + vec2(1.0, 0.0), 64.0));
    float c = hash21(mod(i + vec2(0.0, 1.0), 64.0));
    float d = hash21(mod(i + vec2(1.0, 1.0), 64.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

float fbm(vec2 p) {
    float v = 0.0;
    float a = 0.5;
    for (int i = 0; i < 5; ++i) {
        v += a * noise(p);
        p *= 2.0;
        a *= 0.5;
    }
    return v;
}

float heightAt(vec2 uv) {
    float n = fbm(uv * 16.0);
    vec2 g = abs(fract(uv * 8.0) - 0.5);
    float seam = smoothstep(0.45, 0.49, max(g.x, g.y));
    return n * 0.8 + (1.0 - seam) * 0.2;
}

void main() {
    float eps = 1.0 / 1024.0;
    float hC = heightAt(vUv);
    float hR = heightAt(vUv + vec2(eps, 0.0));
    float hU = heightAt(vUv + vec2(0.0, eps));
    vec3 n = normalize(vec3((hC - hR) * 6.0, (hC - hU) * 6.0, 1.0));
    float ridge = smoothstep(0.35, 0.78, hC);
    vec3 rock = mix(vec3(0.14, 0.17, 0.22), vec3(0.42, 0.46, 0.52), ridge);
    vec3 warm = vec3(0.55, 0.36, 0.24);
    vec3 albedo = mix(rock, warm, smoothstep(0.62, 0.88, fbm(vUv * 8.0 + 3.1)));
    float metal = smoothstep(0.72, 0.84, hC);
    float rough = clamp(0.28 + 0.58 * (1.0 - ridge), 0.14, 0.92);
    outAlbedoMetal = vec4(albedo, metal);
    outNormalRough = vec4(n * 0.5 + 0.5, rough);
}
"""

private const val SIM_CS = """#version 310 es
layout(local_size_x = 64, local_size_y = 1, local_size_z = 1) in;

layout(std430, binding = 0) buffer Particles { vec4 pData[]; };
layout(std430, binding = 1) buffer Lights { vec4 lData[]; };

uniform float uTime;

shared vec4 sAccum[64];

void main() {
    uint gid = gl_GlobalInvocationID.x;
    uint lid = gl_LocalInvocationID.x;
    float idf = float(gid);
    float grp = float(gl_WorkGroupID.x);

    float ang = idf * 0.0618034 + uTime * (0.45 + 0.02 * mod(idf, 11.0));
    float rad = 2.2 + 10.5 * fract(sin(idf * 12.9898) * 43758.5453);
    vec3 pos = vec3(cos(ang) * rad, 1.2 + 4.8 * fract(idf * 0.1731), sin(ang) * rad);

    // Deterministic curl-like turbulence iterations stressing FP32 FMA + SFU per particle.
    for (int i = 0; i < 12; ++i) {
        float fi = float(i) * 0.27 + uTime * 0.6;
        vec3 curl = vec3(
            sin(pos.y * 0.7 + fi) * cos(pos.z * 0.4 - fi),
            cos(pos.x * 0.5 + fi) * sin(pos.z * 0.6 + fi),
            sin(pos.x * 0.4 - fi) * cos(pos.y * 0.7 + fi)
        );
        pos += curl * 0.14;
    }
    pos.y = clamp(pos.y, 0.8, 7.5);

    float hue = fract(grp * 0.1618 + idf * 0.00037);
    vec3 col = 0.55 + 0.45 * cos(6.28318 * (hue + vec3(0.0, 0.33, 0.67)));
    float sz = 0.14 + 0.16 * fract(idf * 0.317);

    pData[gid * 2u] = vec4(pos, sz);
    pData[gid * 2u + 1u] = vec4(col * 1.9, 0.75);

    // LDS shared-memory reduction across the 64-lane workgroup to synthesize 24 clustered omni lights.
    sAccum[lid] = vec4(pos, 1.0);
    memoryBarrierShared();
    barrier();
    for (uint s = 32u; s > 0u; s >>= 1u) {
        if (lid < s) sAccum[lid] += sAccum[lid + s];
        memoryBarrierShared();
        barrier();
    }

    if (gl_WorkGroupID.x < @LIGHTS@u && lid == 0u) {
        uint k = gl_WorkGroupID.x;
        float fk = float(k);
        float la = fk * (6.2831853 / float(@LIGHTS@)) + uTime * 0.5;
        float lr = 2.8 + 8.6 * fract(fk * 0.381966);
        vec3 avg = sAccum[0].xyz / max(sAccum[0].w, 1.0);
        vec3 lPos = mix(vec3(cos(la) * lr, 2.0 + 1.8 * sin(la * 2.0 + uTime), sin(la) * lr), avg, 0.25);
        vec3 lCol = mix(vec3(0.35, 0.78, 1.0), vec3(1.0, 0.52, 0.22), mod(fk, 2.0));
        lData[k * 2u] = vec4(lPos, 11.5);
        lData[k * 2u + 1u] = vec4(lCol, 10.5 + 3.0 * sin(fk + uTime));
    }
}
"""

private const val SCENE_VS = """#version 310 es
uniform mat4 uViewProj;
uniform float uTime;

out vec3 vWorldPos;
out vec3 vNormal;
out vec3 vTangent;
out vec2 vUv;
out float vMatId;

float terrainH(vec2 p) {
    float r = length(p);
    float canyon = smoothstep(3.0, 14.5, r) * 3.2;
    float waves = sin(p.x * 0.42) * cos(p.y * 0.38) * 1.05
                + sin(p.x * 0.95 + p.y * 0.72) * 0.38
                + cos(p.x * 1.85 - p.y * 1.55) * 0.16;
    return canyon + waves - 1.2;
}

void main() {
    int tri = gl_VertexID / 3;
    int corner = gl_VertexID % 3;

    if (tri < 32768) {
        // 128x128 displaced canyon terrain grid (32,768 triangles).
        int quad = tri >> 1;
        int halfTri = tri & 1;
        int gx = quad & 127;
        int gz = quad >> 7;
        int ox = 0;
        int oz = 0;
        if (halfTri == 0) {
            if (corner == 1) { oz = 1; }
            else if (corner == 2) { ox = 1; oz = 1; }
        } else {
            if (corner == 1) { ox = 1; oz = 1; }
            else if (corner == 2) { ox = 1; }
        }
        vec2 xz = (vec2(float(gx + ox), float(gz + oz)) / 128.0 - 0.5) * 32.0;
        float h = terrainH(xz);
        float eps = 0.22;
        float hL = terrainH(xz - vec2(eps, 0.0));
        float hR = terrainH(xz + vec2(eps, 0.0));
        float hD = terrainH(xz - vec2(0.0, eps));
        float hU = terrainH(xz + vec2(0.0, eps));
        vec3 n = normalize(vec3(hL - hR, 2.0 * eps, hD - hU));
        vec3 t = normalize(vec3(2.0 * eps, hR - hL, 0.0));
        vWorldPos = vec3(xz.x, h, xz.y);
        vNormal = n;
        vTangent = t;
        vUv = xz * 0.25;
        vMatId = 0.0;
    } else {
        // 128 sculpted metallic monoliths / faceted spheres (16x8 UV mesh x 2 tris = 256 tris each).
        int rem = tri - 32768;
        int obj = rem >> 8;
        int lt = rem & 255;
        int quad = lt >> 1;
        int halfTri = lt & 1;
        int su = quad & 15;
        int sv = quad >> 4;
        int du = 0;
        int dv = 0;
        // Outward CCW winding on the UV sphere/monolith surface.
        if (halfTri == 0) {
            if (corner == 1) { du = 1; dv = 1; }
            else if (corner == 2) { dv = 1; }
        } else {
            if (corner == 1) { du = 1; }
            else if (corner == 2) { du = 1; dv = 1; }
        }
        float u = float(su + du) / 16.0;
        float v = float(sv + dv) / 8.0;
        float phi = u * 6.2831853 + float(obj) * 0.37 + uTime * 0.25;
        float theta = v * 3.1415926;

        float fo = float(obj);
        float ringA = fo * 0.618034 * 6.2831853;
        float ringR = 2.0 + 10.6 * sqrt((fo + 0.5) / 128.0);
        vec2 baseXZ = vec2(cos(ringA) * ringR, sin(ringA) * ringR);
        float baseY = terrainH(baseXZ) + 1.15 + 1.6 * fract(fo * 0.371);

        float disp = 1.0 + 0.22 * sin(phi * 4.0) * sin(theta * 3.0);
        float sx = 0.65 + 0.45 * fract(fo * 0.293);
        float sy = (mod(fo, 3.0) < 1.0) ? (1.7 + 0.9 * fract(fo * 0.417)) : sx;
        vec3 unitN = vec3(sin(theta) * cos(phi), cos(theta), sin(theta) * sin(phi));
        vec3 localP = unitN * vec3(sx, sy, sx) * disp;

        vWorldPos = vec3(baseXZ.x, baseY, baseXZ.y) + localP;
        vNormal = normalize(unitN / vec3(sx, sy, sx));
        vTangent = normalize(vec3(-sin(phi), 0.0, cos(phi)));
        vUv = vec2(u * 2.0, v * 2.0);
        vMatId = 1.0;
    }
    gl_Position = uViewProj * vec4(vWorldPos, 1.0);
}
"""

private const val SHADOW_FS = """#version 310 es
precision highp float;
void main() {}
"""

private const val GBUF_FS = """#version 310 es
precision highp float;
uniform sampler2D uAlbedoTex;
uniform sampler2D uNormalTex;

in vec3 vWorldPos;
in vec3 vNormal;
in vec3 vTangent;
in vec2 vUv;
in float vMatId;

layout(location = 0) out vec4 gAlbedoMetal;
layout(location = 1) out vec4 gNormalRough;
layout(location = 2) out vec4 gEmissiveAo;

void main() {
    // Dual-scale PBR sampling (4 mipmapped fetches across two 1024x1024 maps).
    vec2 uvDet = vec2(vUv.x * 3.3 - vUv.y * 1.4, vUv.x * 1.4 + vUv.y * 3.3);
    vec4 alb1 = texture(uAlbedoTex, vUv);
    vec4 alb2 = texture(uAlbedoTex, uvDet);
    vec4 nrm1 = texture(uNormalTex, vUv);
    vec4 nrm2 = texture(uNormalTex, uvDet);

    vec3 albedo = mix(alb1.rgb, alb2.rgb, 0.35);
    float metal = clamp(mix(alb1.a, 0.85, vMatId * 0.72), 0.05, 0.96);
    float rough = clamp(mix(nrm1.a, nrm2.a, 0.4) * mix(1.0, 0.55, vMatId), 0.09, 0.94);

    vec3 tsN = normalize((nrm1.rgb * 2.0 - 1.0) + (nrm2.rgb * 2.0 - 1.0) * 0.45);
    vec3 N = normalize(vNormal);
    vec3 T = normalize(vTangent - N * dot(vTangent, N));
    vec3 B = cross(N, T);
    vec3 worldN = normalize(T * tsN.x + B * tsN.y + N * tsN.z);

    // Subtle emissive energy veins on monoliths + elevation cavity AO.
    float vein = vMatId * smoothstep(0.76, 0.94, alb2.r) * 1.8;
    vec3 emissive = vec3(0.22, 0.76, 1.0) * vein;
    float ao = clamp(0.45 + 0.55 * smoothstep(-2.0, 2.5, vWorldPos.y), 0.25, 1.0);

    gAlbedoMetal = vec4(albedo, metal);
    gNormalRough = vec4(worldN * 0.5 + 0.5, rough);
    gEmissiveAo = vec4(emissive, ao);
}
"""

private const val DEFERRED_FS = """#version 310 es
precision highp float;

uniform sampler2D uGAlbedo;
uniform sampler2D uGNormal;
uniform sampler2D uGEmissive;
uniform sampler2D uGDepth;
uniform sampler2D uShadow;

layout(std430, binding = 1) readonly buffer Lights { vec4 lData[]; };

uniform mat4 uInvViewProj;
uniform mat4 uLightVP;
uniform vec3 uCamPos;
uniform vec3 uSunDir;

in vec2 vUv;
layout(location = 0) out vec4 outHdr;

const float PI = 3.14159265;

float distGGX(vec3 N, vec3 H, float rough) {
    float a = rough * rough;
    float a2 = a * a;
    float ndh = max(dot(N, H), 0.0);
    float denom = ndh * ndh * (a2 - 1.0) + 1.0;
    return a2 / max(PI * denom * denom, 0.0001);
}

float geomSchlick(float ndv, float rough) {
    float r = rough + 1.0;
    float k = (r * r) / 8.0;
    return ndv / max(ndv * (1.0 - k) + k, 0.0001);
}

float geomSmith(vec3 N, vec3 V, vec3 L, float rough) {
    return geomSchlick(max(dot(N, V), 0.0), rough) * geomSchlick(max(dot(N, L), 0.0), rough);
}

vec3 fresnelSchlick(float cosTheta, vec3 F0) {
    return F0 + (1.0 - F0) * pow(clamp(1.0 - cosTheta, 0.0, 1.0), 5.0);
}

vec3 evalPbr(vec3 N, vec3 V, vec3 L, vec3 radiance, vec3 albedo, float metal, float rough, vec3 F0) {
    vec3 H = normalize(V + L);
    float ndl = max(dot(N, L), 0.0);
    float ndv = max(dot(N, V), 0.001);
    float D = distGGX(N, H, rough);
    float G = geomSmith(N, V, L, rough);
    vec3 F = fresnelSchlick(max(dot(H, V), 0.0), F0);
    vec3 spec = (D * G * F) / max(4.0 * ndv * ndl, 0.001);
    vec3 kD = (vec3(1.0) - F) * (1.0 - metal);
    return (kD * albedo / PI + spec) * radiance * ndl;
}

float shadowPcf25(vec3 wPos) {
    vec4 ls = uLightVP * vec4(wPos, 1.0);
    vec3 proj = ls.xyz / ls.w * 0.5 + 0.5;
    if (proj.x < 0.0 || proj.x > 1.0 || proj.y < 0.0 || proj.y > 1.0 || proj.z > 1.0) return 1.0;
    float bias = 0.0028;
    vec2 texel = vec2(1.0 / 1024.0);
    float sum = 0.0;
    for (int y = -2; y <= 2; ++y) {
        for (int x = -2; x <= 2; ++x) {
            float d = texture(uShadow, proj.xy + vec2(float(x), float(y)) * texel).r;
            sum += (proj.z - bias <= d) ? 1.0 : 0.0;
        }
    }
    return sum / 25.0;
}

void main() {
    float depth = texture(uGDepth, vUv).r;
    vec4 clip = vec4(vUv * 2.0 - 1.0, depth * 2.0 - 1.0, 1.0);
    vec4 worldH = uInvViewProj * clip;
    vec3 worldPos = worldH.xyz / worldH.w;

    vec3 viewVec = worldPos - uCamPos;
    float viewDist = length(viewVec);
    vec3 viewDir = viewVec / max(viewDist, 0.0001);
    vec3 V = -viewDir;

    float up = clamp(viewDir.y * 0.5 + 0.5, 0.0, 1.0);
    vec3 skyCol = mix(vec3(0.09, 0.15, 0.26), vec3(0.02, 0.05, 0.12), pow(up, 0.7));
    float sunAmt = max(dot(viewDir, uSunDir), 0.0);
    skyCol += vec3(1.0, 0.72, 0.42) * pow(sunAmt, 48.0) * 2.6;
    skyCol += vec3(0.45, 0.68, 1.0) * pow(sunAmt, 6.0) * 0.35;

    if (depth >= 0.99995) {
        outHdr = vec4(skyCol, 1.0);
        return;
    }

    vec4 albM = texture(uGAlbedo, vUv);
    vec4 nrmR = texture(uGNormal, vUv);
    vec4 emAo = texture(uGEmissive, vUv);

    vec3 albedo = albM.rgb;
    float metal = albM.a;
    vec3 N = normalize(nrmR.rgb * 2.0 - 1.0);
    float rough = max(nrmR.a, 0.08);
    vec3 F0 = mix(vec3(0.04), albedo, metal);

    // Shadowed directional sun (5x5 PCF + clearcoat lobe) + 48 clustered dynamic omni lights (pure raster PBR).
    float sh = shadowPcf25(worldPos);
    vec3 Lo = evalPbr(N, V, uSunDir, vec3(3.8, 3.2, 2.7) * sh, albedo, metal, rough, F0);
    Lo += evalPbr(N, V, uSunDir, vec3(1.2, 1.15, 1.1) * sh, vec3(0.0), 0.0, max(rough * 0.35, 0.06), vec3(0.04)) * 0.5;

    for (int i = 0; i < @LIGHTS@; ++i) {
        vec4 lp = lData[i * 2];
        vec4 lc = lData[i * 2 + 1];
        vec3 toL = lp.xyz - worldPos;
        float d2 = dot(toL, toL);
        float rad2 = lp.w * lp.w;
        if (d2 < rad2) {
            float d = sqrt(max(d2, 0.01));
            float att = pow(clamp(1.0 - d / lp.w, 0.0, 1.0), 2.0) / (1.0 + 0.20 * d2);
            Lo += evalPbr(N, V, toL / d, lc.rgb * lc.a * att, albedo, metal, rough, F0);
        }
    }

    vec3 R = reflect(-V, N);
    vec3 env = mix(vec3(0.08, 0.11, 0.16), vec3(0.24, 0.48, 0.78), clamp(R.y * 0.5 + 0.5, 0.0, 1.0));
    vec3 Fenv = fresnelSchlick(max(dot(N, V), 0.0), F0);
    vec3 ambient = ((vec3(1.0) - Fenv) * (1.0 - metal) * albedo * 0.24 + Fenv * env * (1.0 - rough * 0.72)) * emAo.a;
    vec3 color = ambient + Lo + emAo.rgb;

    // Analytical exponential height fog (pure rasterization, zero ray marching).
    float fogFactor = 1.0 - exp(-max(viewDist - 5.0, 0.0) * 0.032 * exp(-max(worldPos.y, 0.0) * 0.18));
    vec3 fogCol = mix(vec3(0.08, 0.14, 0.24), vec3(0.42, 0.36, 0.30), pow(sunAmt, 4.0));
    outHdr = vec4(mix(color, fogCol, clamp(fogFactor, 0.0, 0.65)), 1.0);
}
"""

private const val PARTICLE_VS = """#version 310 es
layout(std430, binding = 0) readonly buffer Particles { vec4 pData[]; };

uniform mat4 uViewProj;
uniform vec3 uCamRight;
uniform vec3 uCamUp;

out vec2 vQuad;
out vec4 vCol;

void main() {
    int idx = gl_VertexID / 6;
    int c = gl_VertexID % 6;
    vec2 off;
    if (c == 0) off = vec2(-1.0, -1.0);
    else if (c == 1) off = vec2(1.0, -1.0);
    else if (c == 2) off = vec2(1.0, 1.0);
    else if (c == 3) off = vec2(-1.0, -1.0);
    else if (c == 4) off = vec2(1.0, 1.0);
    else off = vec2(-1.0, 1.0);

    // Stride by 4 across 16,384 simulated particles (4,096 alpha-blended quads).
    uint pIdx = uint(idx) * 4u;
    vec4 p0 = pData[pIdx * 2u];
    vec4 p1 = pData[pIdx * 2u + 1u];
    vec3 wPos = p0.xyz + (uCamRight * off.x + uCamUp * off.y) * p0.w;
    gl_Position = uViewProj * vec4(wPos, 1.0);
    vQuad = off;
    vCol = p1;
}
"""

private const val PARTICLE_FS = """#version 310 es
precision highp float;
in vec2 vQuad;
in vec4 vCol;
layout(location = 0) out vec4 outCol;
void main() {
    float r2 = dot(vQuad, vQuad);
    if (r2 > 1.0) discard;
    float soft = pow(1.0 - r2, 2.0);
    outCol = vec4(vCol.rgb * soft, vCol.a * soft * 0.45);
}
"""

private const val BLOOM_EXTRACT_FS = """#version 310 es
precision highp float;
uniform sampler2D uHdr;
in vec2 vUv;
layout(location = 0) out vec4 outBloom;
void main() {
    vec2 px = vec2(1.0 / 2560.0, 1.0 / 1440.0);
    vec3 c = texture(uHdr, vUv).rgb * 0.4
           + texture(uHdr, vUv + vec2(px.x, px.y)).rgb * 0.15
           + texture(uHdr, vUv + vec2(-px.x, px.y)).rgb * 0.15
           + texture(uHdr, vUv + vec2(px.x, -px.y)).rgb * 0.15
           + texture(uHdr, vUv + vec2(-px.x, -px.y)).rgb * 0.15;
    float lum = dot(c, vec3(0.2126, 0.7152, 0.0722));
    float w = smoothstep(0.75, 1.65, lum);
    outBloom = vec4(c * w, 1.0);
}
"""

private const val BLOOM_BLUR_FS = """#version 310 es
precision highp float;
uniform sampler2D uSrc;
uniform vec2 uDir;
in vec2 vUv;
layout(location = 0) out vec4 outBlur;
void main() {
    float w0 = 0.227027;
    float w1 = 0.1945946;
    float w2 = 0.1216216;
    float w3 = 0.054054;
    float w4 = 0.016216;
    vec3 acc = texture(uSrc, vUv).rgb * w0;
    acc += (texture(uSrc, vUv + uDir * 1.0).rgb + texture(uSrc, vUv - uDir * 1.0).rgb) * w1;
    acc += (texture(uSrc, vUv + uDir * 2.0).rgb + texture(uSrc, vUv - uDir * 2.0).rgb) * w2;
    acc += (texture(uSrc, vUv + uDir * 3.0).rgb + texture(uSrc, vUv - uDir * 3.0).rgb) * w3;
    acc += (texture(uSrc, vUv + uDir * 4.0).rgb + texture(uSrc, vUv - uDir * 4.0).rgb) * w4;
    outBlur = vec4(acc, 1.0);
}
"""

private const val COMPOSITE_FS = """#version 310 es
precision highp float;
uniform sampler2D uHdr;
uniform sampler2D uBloom;
uniform float uTime;
in vec2 vUv;
layout(location = 0) out vec4 outLdr;

vec3 acesFilm(vec3 x) {
    float a = 2.51;
    float b = 0.03;
    float c = 2.43;
    float d = 0.59;
    float e = 0.14;
    return clamp((x * (a * x + b)) / (x * (c * x + d) + e), 0.0, 1.0);
}

void main() {
    // Subtle heat-haze distortion & bloom composite matching Wild Life post-processing.
    vec2 haze = vec2(sin(vUv.y * 28.0 + uTime * 2.1), cos(vUv.x * 22.0 - uTime * 1.7)) * 0.0014;
    vec2 uv = clamp(vUv + haze, 0.001, 0.999);
    vec3 hdr = vec3(
        texture(uHdr, clamp(uv + vec2(0.0008, 0.0), 0.001, 0.999)).r,
        texture(uHdr, uv).g,
        texture(uHdr, clamp(uv - vec2(0.0008, 0.0), 0.001, 0.999)).b
    );
    vec3 bloom = texture(uBloom, vUv).rgb;
    vec3 mapped = acesFilm(hdr + bloom * 0.45);
    vec3 srgb = pow(mapped, vec3(1.0 / 2.2));
    outLdr = vec4(srgb, 1.0);
}
"""

private const val HASH_CS = """#version 310 es
layout(local_size_x = 16, local_size_y = 16, local_size_z = 1) in;

uniform sampler2D uFinalTex;
uniform int uWidth;
uniform int uHeight;

layout(std430, binding = 2) writeonly buffer TileHashes { uvec2 outTiles[]; };

shared uint sHash[256];
shared uint sOr[256];
shared uint sAnd[256];

void main() {
    uint lid = gl_LocalInvocationID.y * 16u + gl_LocalInvocationID.x;
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    uint pix = 0u;
    bool valid = (p.x < uWidth && p.y < uHeight);
    if (valid) {
        vec4 c = texelFetch(uFinalTex, p, 0);
        uvec4 q = uvec4(clamp(c * 255.0 + 0.5, 0.0, 255.0));
        pix = q.r | (q.g << 8u) | (q.b << 16u) | (q.a << 24u);
        uint posSalt = uint(p.x) * 374761393u + uint(p.y) * 668265263u;
        sHash[lid] = (pix ^ posSalt) * 16777619u;
        sOr[lid] = pix;
        sAnd[lid] = pix;
    } else {
        sHash[lid] = 2166136261u;
        sOr[lid] = 0u;
        sAnd[lid] = 0xFFFFFFFFu;
    }
    memoryBarrierShared();
    barrier();

    for (uint s = 128u; s > 0u; s >>= 1u) {
        if (lid < s) {
            sHash[lid] = (sHash[lid] ^ sHash[lid + s]) * 16777619u;
            sOr[lid] |= sOr[lid + s];
            sAnd[lid] &= sAnd[lid + s];
        }
        memoryBarrierShared();
        barrier();
    }

    if (lid == 0u) {
        uint tileIdx = gl_WorkGroupID.y * gl_NumWorkGroups.x + gl_WorkGroupID.x;
        outTiles[tileIdx] = uvec2(sHash[0], sOr[0] ^ sAnd[0]);
    }
}
"""
