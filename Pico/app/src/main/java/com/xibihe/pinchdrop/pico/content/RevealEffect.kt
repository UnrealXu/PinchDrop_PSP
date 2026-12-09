package com.xibihe.pinchdrop.pico.content

import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

internal data class GaussianShellSpec(
    val path: String,
    val arrival: Float,
)

internal class RevealSeedCloud(
    val count: Int,
    val x: FloatArray,
    val y: FloatArray,
    val z: FloatArray,
    val arrival: FloatArray,
    val grain: FloatArray,
    val r: FloatArray,
    val g: FloatArray,
    val b: FloatArray,
) {
    companion object {
        val EMPTY = RevealSeedCloud(
            0, FloatArray(0), FloatArray(0), FloatArray(0),
            FloatArray(0), FloatArray(0), FloatArray(0), FloatArray(0), FloatArray(0),
        )

        fun read(stream: InputStream): RevealSeedCloud {
            val bytes = stream.readBytes()
            if (bytes.size < 4) return EMPTY
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val count = buf.int.coerceAtLeast(0).coerceAtMost((bytes.size - 4) / 24)
            val xs = FloatArray(count)
            val ys = FloatArray(count)
            val zs = FloatArray(count)
            val arrivals = FloatArray(count)
            val grains = FloatArray(count)
            val rs = FloatArray(count)
            val gs = FloatArray(count)
            val bs = FloatArray(count)
            for (i in 0 until count) {
                xs[i] = buf.float
                ys[i] = buf.float
                zs[i] = buf.float
                arrivals[i] = buf.float
                grains[i] = buf.float
                val rgba = buf.int
                rs[i] = (rgba and 0xFF) / 255f
                gs[i] = ((rgba shr 8) and 0xFF) / 255f
                bs[i] = ((rgba shr 16) and 0xFF) / 255f
            }
            return RevealSeedCloud(count, xs, ys, zs, arrivals, grains, rs, gs, bs)
        }
    }
}

internal data class RevealPose(
    val progress: Float,
    val unitScale: Float,
    val worldScale: Float,
    val worldPosition: Vector3,
)

/**
 * Fingertip-outward progressive Gaussian reveal:
 * 1) Critically-damped global growth from fingertip seed to the hand's placement target.
 * 2) Near-to-far wave unlocking of stochastically dithered Gaussian shells with smooth opacity fade.
 * 3) Leading-edge sparkling 3DGS frontier grains blooming ahead of each shell so rocks, waterfall,
 *    and distant sky materialize progressively out of fine colored sand.
 */
internal object RevealEffect {
    const val REVEAL_SECONDS = PhotoChoreography.REVEAL_SECONDS
    const val FINAL_SCALE = 0.86f * 6f
    const val FRONT_WIDTH = 0.30f
    private const val INITIAL_SCALE = 0.86f * 1.5f * 0.027f
    private const val MAX_FORWARD_TRAVEL = 0.06f

    fun placementTarget(origin: Vector3, palmMotion: Vector3, head: Vector3): Vector3 {
        val travel = ((palmMotion.length() - 0.015f) * 2f).coerceIn(0f, 0.35f)
        val displacement = palmMotion.unitOrZero() * travel
        val away = Vector3(origin.x - head.x, 0f, origin.z - head.z).unitOrZero()
        val excessForward = (dot(displacement, away) - MAX_FORWARD_TRAVEL).coerceAtLeast(0f)
        val target = origin + displacement - away * excessForward
        // Stage Y=0 is floor level. Preserve a release already below it.
        return Vector3(target.x, target.y.coerceAtLeast(minOf(0f, origin.y)), target.z)
    }

    fun computePose(ageSeconds: Double, seed: Vector3, finalPosition: Vector3): RevealPose {
        val progress = (ageSeconds / REVEAL_SECONDS).toFloat().coerceIn(0f, 1f)
        val grown = PhotoChoreography.revealGrowth(progress)
        val unitScale = 0.027f + 0.973f * grown
        val worldScale = INITIAL_SCALE + (FINAL_SCALE - INITIAL_SCALE) * grown
        val worldPosition = seed + (finalPosition - seed) * unitScale
        return RevealPose(progress, unitScale, worldScale, worldPosition)
    }

    /**
     * Returns the opacity [0, 1] for a Gaussian shell whose radial wave arrival is [shellArrival].
     * Slightly trails the frontier particles (starting at phase 0.16) so sparkling grains bloom first
     * and the Gaussian shell solidifies seamlessly right behind them.
     */
    fun shellOpacity(progress: Float, shellArrival: Float): Float {
        if (progress >= 1f) return 1f
        val phase = ((progress - shellArrival) / FRONT_WIDTH).coerceIn(0f, 1f)
        if (phase <= 0.12f) return 0f
        return smoothRange(0.12f, 0.92f, phase)
    }

    /**
     * Appends active leading-edge 3DGS frontier particles into [outFrame] during the reveal wave.
     * Coordinates are transformed identically to [StageObjects]'s world -> modelBasis (RDF X-flip) hierarchy.
     */
    fun emitFrontierParticles(
        cloud: RevealSeedCloud,
        progress: Float,
        worldPosition: Vector3,
        worldRotation: Quat,
        worldScale: Float,
        headPosition: Vector3,
        seedOrigin: Vector3,
        outFrame: ParticleFrame,
    ) {
        if (cloud.count == 0 || progress <= 0.001f || progress >= 1.02f) return

        // Basis vectors of worldRotation * modelBasis (180 deg around X flips Y and Z from RDF to OpenXR).
        val rx = worldRotation.rotateVector(Vector3(1f, 0f, 0f))
        val ry = worldRotation.rotateVector(Vector3(0f, -1f, 0f))
        val rz = worldRotation.rotateVector(Vector3(0f, 0f, -1f))
        val wx0 = worldPosition.x
        val wy0 = worldPosition.y
        val wz0 = worldPosition.z
        val hx = headPosition.x
        val hy = headPosition.y
        val hz = headPosition.z
        val sx = seedOrigin.x
        val sy = seedOrigin.y
        val sz = seedOrigin.z

        for (i in 0 until cloud.count) {
            val phase = (progress - cloud.arrival[i]) / FRONT_WIDTH
            if (phase <= 0.005f || phase >= 0.98f) continue

            val mx = cloud.x[i] * worldScale
            val my = cloud.y[i] * worldScale
            val mz = cloud.z[i] * worldScale
            val tx = wx0 + rx.x * mx + ry.x * my + rz.x * mz
            val ty = wy0 + rx.y * mx + ry.y * my + rz.y * mz
            val tz = wz0 + rx.z * mx + ry.z * my + rz.z * mz

            // Subtle outward emergence drift as each grain locks into its final 3D Gaussian spot.
            val pull = (1f - smoothRange(0f, 0.62f, phase)) * (0.045f + 0.04f * cloud.grain[i])
            val px = tx + (sx - tx) * pull
            val py = ty + (sy - ty) * pull
            val pz = tz + (sz - tz) * pull

            val dx = px - hx
            val dy = py - hy
            val dz = pz - hz
            val distToHead = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz).coerceAtLeast(0.15f)

            val ink = smoothRange(0f, 0.18f, phase)
            val fadeOut = 1f - smoothRange(0.42f, 0.98f, phase)
            val alpha = (ink * fadeOut * 0.95f).coerceIn(0f, 1f)
            if (alpha <= 0.01f) continue

            val sparkle = (1f - smoothRange(0.11f, 0.64f, phase)) * 0.34f
            val br = cloud.r[i]
            val bg = cloud.g[i]
            val bb = cloud.b[i]
            val peak = max(0.22f, max(br, max(bg, bb)))
            val litR = (br / peak * 0.92f) * 0.73f + 0.27f
            val litG = (bg / peak * 0.92f) * 0.73f + 0.27f * 0.97f
            val litB = (bb / peak * 0.92f) * 0.73f + 0.27f * 0.92f
            val cr = (br + (litR - br) * sparkle).coerceIn(0f, 1f)
            val cg = (bg + (litG - bg) * sparkle).coerceIn(0f, 1f)
            val cb = (bb + (litB - bb) * sparkle).coerceIn(0f, 1f)

            // Perspective-consistent grain size so both 2m foreground cave rocks and 150m sky clouds
            // render as crisp sand-like particles matching Vision Pro's SplatProcessing.metal frontier.
            val angularSize = (0.0036f + 0.0032f * cloud.grain[i]) * (0.70f + 0.45f * smoothRange(0.1f, 0.8f, phase))
            val radius = (distToHead * angularSize).coerceIn(0.0018f, 0.65f)
            outFrame.addSolid(px, py, pz, radius, cr, cg, cb, alpha)

            if (sparkle > 0.05f && (i and 3) == 0) {
                val glowAlpha = (sparkle * alpha * 0.75f).coerceIn(0f, 1f)
                outFrame.addGlow(
                    px, py, pz,
                    radius * 1.65f,
                    litR * glowAlpha, litG * glowAlpha, litB * glowAlpha, glowAlpha,
                )
            }
        }
    }
}
