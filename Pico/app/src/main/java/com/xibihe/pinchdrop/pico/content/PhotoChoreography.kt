package com.xibihe.pinchdrop.pico.content

import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal data class PhotoPose(
    val center: Vector3,
    val right: Vector3,
    val up: Vector3,
    val normal: Vector3,
    val width: Float,
    val height: Float,
    val estimatedDepth: Boolean = false,
) {
    fun pointAt(u: Float, v: Float, lift: Float): Vector3 =
        center + right * ((u - 0.5f) * width) + up * ((0.5f - v) * height) + normal * lift

    fun keepInFront(point: Vector3, clearance: Float): Vector3 {
        val correction = clearance - dot(point - center, normal)
        return if (correction > 0f) point + normal * correction else point
    }

    fun lerpTo(target: PhotoPose, factor: Float): PhotoPose {
        val t = factor.coerceIn(0f, 1f)
        val c = center + (target.center - center) * t
        val r = (right + (target.right - right) * t).unitOrZero().let { if (it.length() > 0.5f) it else target.right }
        val rawUp = (up + (target.up - up) * t).unitOrZero().let { if (it.length() > 0.5f) it else target.up }
        // Re-orthogonalize basis to prevent shear during smoothing.
        val n = cross(r, rawUp).unitOrZero().let { candidate ->
            if (candidate.length() < 0.5f) target.normal
            else if (dot(candidate, target.normal) >= 0f) candidate else candidate * -1f
        }
        val u = cross(n, r).unitOrZero().let { candidate ->
            if (candidate.length() < 0.5f) target.up
            else if (dot(candidate, target.up) >= 0f) candidate else candidate * -1f
        }
        return PhotoPose(
            center = c,
            right = r,
            up = u,
            normal = n,
            width = width + (target.width - width) * t,
            height = height + (target.height - height) * t,
            estimatedDepth = estimatedDepth || target.estimatedDepth,
        )
    }
}

// Photo UV has its origin at the top left.
internal fun photoPeelProgress(u: Float, v: Float): Float = 0.5f * (u + 1f - v)

internal data class PhotoSurfaceState(
    val pose: PhotoPose,
    val peelPhase: Float,
    val settle: Float,
    val visibility: Float,
)

internal data class PhotoDotSpec(
    val u: Float,
    val v: Float,
    val r: Float,
    val g: Float,
    val b: Float,
    val grain: Float,
    val brightness: Float,
    val landing: Vector3,
    val staysInHand: Boolean,
)

internal class PhotoSample(
    val aspect: Float,
    val rows: Int,
    val columns: Int,
    val dots: List<PhotoDotSpec>,
)

/**
 * Reusable zero-allocation particle frame buffers produced each tick by [PhotoChoreography].
 * Solid photo-tone dots render with alpha blending (FADE) so dark pixels stay dark against passthrough;
 * soft palm glow particles render with additive blending (ADD) for fingertip/palm energy.
 */
internal class ParticleFrame(maxSolid: Int, maxGlow: Int) {
    val solidX = FloatArray(maxSolid)
    val solidY = FloatArray(maxSolid)
    val solidZ = FloatArray(maxSolid)
    val solidRadius = FloatArray(maxSolid)
    val solidRgba = IntArray(maxSolid)
    var solidCount = 0

    val glowX = FloatArray(maxGlow)
    val glowY = FloatArray(maxGlow)
    val glowZ = FloatArray(maxGlow)
    val glowRadius = FloatArray(maxGlow)
    val glowRgba = IntArray(maxGlow)
    var glowCount = 0

    var surface: PhotoSurfaceState? = null

    fun clear() {
        solidCount = 0
        glowCount = 0
        surface = null
    }

    fun addSolid(x: Float, y: Float, z: Float, radius: Float, r: Float, g: Float, b: Float, a: Float) {
        val i = solidCount
        if (i >= solidX.size) return
        solidX[i] = x
        solidY[i] = y
        solidZ[i] = z
        solidRadius[i] = radius
        solidRgba[i] = packRgba(r, g, b, a)
        solidCount = i + 1
    }

    fun addGlow(x: Float, y: Float, z: Float, radius: Float, r: Float, g: Float, b: Float, a: Float) {
        val i = glowCount
        if (i >= glowX.size) return
        glowX[i] = x
        glowY[i] = y
        glowZ[i] = z
        glowRadius[i] = radius
        glowRgba[i] = packRgba(r, g, b, a)
        glowCount = i + 1
    }
}

/**
 * Ports Vision Pro's 0-2s photo lock, directional peel, coherent aerial transfer,
 * palm accumulation (with palm rotation tracking), and release scatter to PICO Space Pro.
 */
internal class PhotoChoreography(val photo: PhotoSample) {
    enum class Phase { READY, HELD, REVEAL }

    private class ScheduledDot(val dot: PhotoDotSpec, val delay: Double)
    private class FlyingDot(
        val dot: PhotoDotSpec,
        val phone: PhotoPose,
        val born: Double,
        val lifespan: Double,
    ) {
        val arrival: Double get() = born + lifespan
    }

    private val peelOrder = buildPeelOrder(photo.dots)

    private var waiting: List<ScheduledDot> = emptyList()
    private var nextDot = 0
    private val flying = ArrayList<FlyingDot>(photo.dots.size)
    private val caught = ArrayList<FlyingDot>(SEED_PARTICLES)

    private var armed = false
    private var lastHand = Double.NEGATIVE_INFINITY
    private var lastPhotoSeen = Double.NEGATIVE_INFINITY
    private var palmAnchor: Vector3 = Vector3(0f, 0f, 0f)
    private var heldTipOffset = Vector3(0f, 0f, 0f)
    private var smoothedPalm: Vector3? = null
    private var palmSampleTime = Double.NEGATIVE_INFINITY
    private var palmNormal: Vector3 = Vector3(0f, 1f, 0f)
    private var palmRotation: Quat = Quat(0f, 0f, 0f, 1f)
    private var initialPalmRotation: Quat = Quat(0f, 0f, 0f, 1f)

    var phase: Phase = Phase.READY
        private set
    var began: Double = 0.0
        private set
    var sourcePose: PhotoPose? = null
        private set
    var receivedAt: Double? = null
        private set
    var revealStartedAt: Double? = null
        private set
    var releaseOrigin: Vector3 = Vector3(0f, 0f, 0f)
        private set
    var releaseTarget: Vector3 = Vector3(0f, 0f, 0f)
        private set

    val isTransferring: Boolean get() = phase == Phase.HELD && receivedAt == null
    val hasReceived: Boolean get() = phase == Phase.HELD && receivedAt != null

    fun reset() {
        cancelTransfer()
        phase = Phase.READY
        revealStartedAt = null
        armed = false
        lastHand = Double.NEGATIVE_INFINITY
    }

    private fun cancelTransfer() {
        sourcePose = null
        receivedAt = null
        waiting = emptyList()
        nextDot = 0
        flying.clear()
        caught.clear()
        lastPhotoSeen = Double.NEGATIVE_INFINITY
        smoothedPalm = null
    }

    fun step(
        hand: Hand?,
        headPos: Vector3,
        headRot: Quat,
        now: Double,
        photoPose: PhotoPose?,
        outFrame: ParticleFrame,
    ) {
        outFrame.clear()

        if (phase == Phase.REVEAL) {
            val openedAt = revealStartedAt ?: now
            outFrame.surface = buildSurface(now, openedAt)
            emitParticles(now, openedAt, outFrame)
            return
        }

        if (phase == Phase.HELD && (hand == null || !hand.gap.isFinite()) && now - lastHand > HAND_GRACE) {
            cancelTransfer()
            phase = Phase.READY
            armed = false
        }

        collectArrivals(now)

        if (hand != null && hand.gap.isFinite()) {
            lastHand = now
            val open = hand.gap >= PINCH_OUT
            val pinched = hand.gap <= PINCH_IN

            // Hand.tip is the midpoint of the tracked thumb and index fingertips.
            val targetAnchor = hand.tip + (headPos - hand.tip).unitOrZero() * FINGERTIP_LIFT
            val targetNormal = handNormal(hand, headPos)
            // Opening the fingers moves their midpoint away from the held particle cloud.
            if (phase != Phase.HELD || !open) {
                palmAnchor = targetAnchor
                heldTipOffset = targetAnchor - hand.palm
                palmNormal = targetNormal
                palmRotation = hand.rotation
            }

            if (phase == Phase.HELD) {
                if (open && now - began < MINIMUM_HOLD) {
                    // Brief accidental tap cancels immediately instead of starting a reveal.
                    cancelTransfer()
                    phase = Phase.READY
                    armed = true
                    return
                }
            } else {
                if (hand.gap >= PINCH_ARM) armed = true
                if (armed && pinched && photoPose != null && isHandInReach(hand, headPos, headRot) &&
                    (!photoPose.estimatedDepth || (hand.tip - photoPose.center).length() <= 0.20f)) {
                    armed = false
                    phase = Phase.HELD
                    began = now
                    lastPhotoSeen = now
                    sourcePose = photoPose
                    initialPalmRotation = hand.rotation
                    waiting = peelOrder
                    nextDot = 0
                    receivedAt = null
                    flying.clear()
                    caught.clear()
                }
            }
        }

        if (phase != Phase.HELD) return

        if (hand != null && hand.gap.isFinite()) {
            val elapsed = now - palmSampleTime
            val previous = smoothedPalm?.takeIf { elapsed in 0.0..0.10 }
            val blend = (1.0 - exp(-elapsed / 0.075)).toFloat()
            smoothedPalm = previous?.let { it + (hand.palm - it) * blend } ?: hand.palm
            palmSampleTime = now
        }

        val age = now - began

        // Keep locking the photo pose while particles are still peeling off the screen.
        if (nextDot < waiting.size) {
            if (photoPose != null) {
                val existing = sourcePose
                if (existing != null) {
                    val moved = (photoPose.center - existing.center).length()
                    val aligned = dot(existing.right, photoPose.right) >= 0.72f &&
                        dot(existing.up, photoPose.up) >= 0.72f
                    if (moved <= 0.12f && aligned) {
                        sourcePose = existing.lerpTo(photoPose, 0.35f)
                        lastPhotoSeen = now
                    }
                } else {
                    sourcePose = photoPose
                    lastPhotoSeen = now
                }
            } else if (now - lastPhotoSeen > IMAGE_GRACE && age < PHOTO_LOCK * 0.5) {
                // Only abort if the photo disappeared immediately before particles began lifting.
                cancelTransfer()
                phase = Phase.READY
                return
            }
        }

        // Launch particles whose peel delay has elapsed.
        val activeSource = sourcePose
        if (activeSource != null) {
            while (nextDot < waiting.size && age >= waiting[nextDot].delay) {
                val cell = waiting[nextDot]
                val transit = PHOTO_TRANSIT + 0.155 * cell.dot.grain + 0.045 * cell.dot.v
                flying.add(FlyingDot(cell.dot, activeSource, began + cell.delay, transit))
                nextDot += 1
            }
        }

        // Mark receipt only once every peeled dot has landed in the hand.
        if (nextDot == waiting.size && flying.isEmpty() && receivedAt == null) {
            receivedAt = now
        }

        // Trigger reveal once the hand is open AND particles have finished gathering (+ short pause).
        val doneAt = receivedAt
        if (doneAt != null && now - doneAt >= RECEIPT_PAUSE && hand != null && hand.gap >= PINCH_OUT) {
            phase = Phase.REVEAL
            revealStartedAt = now
            // Opening changes the fingertip midpoint. Move the held offset with the actual palm.
            releaseOrigin = hand.palm + heldTipOffset
            releaseTarget = RevealEffect.placementTarget(releaseOrigin, hand.palm - (smoothedPalm ?: hand.palm), headPos)
            began = now
            outFrame.surface = buildSurface(now, now)
            emitParticles(now, now, outFrame)
            return
        }

        outFrame.surface = buildSurface(now, openedAt = null)
        emitParticles(now, openedAt = null, outFrame)
    }

    private fun buildSurface(now: Double, openedAt: Double?): PhotoSurfaceState? {
        val pose = sourcePose ?: return null
        val age = if (phase == Phase.REVEAL) (PHOTO_LOCK + PHOTO_PEEL + 1.0).toFloat() else (now - began).toFloat()
        val settle = smoothRange(0.025f, PHOTO_LOCK.toFloat(), age)
        val visibility = if (openedAt != null) 1f - smoothRange(0f, SURFACE_FADE_SECONDS.toFloat(), (now - openedAt).toFloat()) else 1f
        if (settle * visibility <= 0.002f) return null
        val peelPhase = (age - PHOTO_LOCK.toFloat()) / PHOTO_PEEL.toFloat()
        return PhotoSurfaceState(
            pose = pose,
            peelPhase = peelPhase,
            settle = settle,
            visibility = visibility,
        )
    }

    private fun collectArrivals(now: Double) {
        if (flying.isEmpty()) return
        var write = 0
        for (i in 0 until flying.size) {
            val item = flying[i]
            if (item.arrival <= now) {
                if (item.dot.staysInHand && caught.size < SEED_PARTICLES) {
                    caught.add(item)
                }
            } else {
                flying[write++] = item
            }
        }
        while (flying.size > write) flying.removeAt(flying.size - 1)
    }

    private fun emitParticles(now: Double, openedAt: Double?, out: ParticleFrame) {
        if (openedAt != null && now - openedAt >= SEED_SCATTER_SECONDS) return

        val age = if (phase == Phase.REVEAL) (PHOTO_LOCK + PHOTO_PEEL + PHOTO_TRANSIT) else (now - began)
        val photoPhase = ((age - PHOTO_LOCK - PHOTO_PEEL * 0.5) / (PHOTO_TRANSIT + 0.10))
            .toFloat().coerceIn(0f, 1f)

        val relRot = palmRotation * inverseQuat(initialPalmRotation)

        // 1. Waiting dots still locked on the phone screen (0..0.81s).
        val activeSource = sourcePose
        if (phase == Phase.HELD && activeSource != null && nextDot < waiting.size) {
            val opacity = smoothRange(0.025f, (PHOTO_LOCK - 0.015).toFloat(), age.toFloat()) * 0.96f
            if (opacity > 0.002f) {
                val baseRadius = photoDotRadius(activeSource)
                for (i in nextDot until waiting.size) {
                    val cell = waiting[i]
                    val dot = cell.dot
                    val pickup = 1f - smoothRange(0f, 0.19f, (cell.delay - age).toFloat())
                    val glint = pickup * dot.brightness
                    val pos = activeSource.pointAt(dot.u, dot.v, SOURCE_LIFT)
                    emitPhotoSolidDot(
                        out, pos, baseRadius,
                        dot.r, dot.g, dot.b,
                        opacity = opacity,
                        glint = glint,
                    )
                }
            }
        }

        // 2. Flying dots peeling off screen and gliding coherently toward the hand.
        for (i in 0 until flying.size) {
            val fly = flying[i]
            val dot = fly.dot
            val p = ((now - fly.born) / fly.lifespan).toFloat().coerceIn(0f, 1f)
            val coherence = 0.96f - 0.62f * smoothRange(0.83f, 1f, dot.grain)
            val sync = smoothRange(0.005f, 0.32f, p) * (1f - smoothRange(0.63f, 1f, p)) * coherence
            val phaseT = p + (photoPhase - p) * sync
            val t = phaseT * phaseT * (3f - 2f * phaseT)
            val v = 1f - t

            val phone = fly.phone
            val origin = phone.center + phone.normal * SOURCE_LIFT
            val rotatedLanding = relRot.rotateVector(dot.landing)
            val landing = palmAnchor + flattenToPalm(rotatedLanding, palmNormal)
            val toward = palmAnchor - origin
            val second = origin + toward * 0.19f + phone.normal * 0.008f
            val third = landing - toward * 0.21f + palmNormal * 0.032f

            val v2 = v * v
            val t2 = t * t
            val center = origin * (v2 * v) + second * (3f * v2 * t) + third * (3f * v * t2) + landing * (t2 * t)

            // Preserve original 2D photo silhouette during lift & flight, folding only near the hand.
            val carry = 1f - smoothRange(0.46f, 0.95f, t)
            val free = smoothRange(0.12f, 0.54f, t)
            val scale = carry * (1f + 0.55f * free)
            val fold = sin(PI * (1.2 * dot.u - 1.1 * dot.v - t)).toFloat()
            val ripple = sin(5.4 * dot.v - 4.6 * t + 1.5 * dot.u).toFloat()
            val local = phone.right * ((dot.u - 0.5f) * phone.width) +
                phone.up * ((0.5f - dot.v) * phone.height)
            val uncorrected = center + local * scale +
                phone.right * (0.005f * ripple * free * carry) +
                phone.normal * ((0.009f * fold + 0.005f * (dot.grain - 0.5f)) * free * carry)

            val front = (activeSource ?: phone).keepInFront(uncorrected, SOURCE_LIFT)
            val point = front + (uncorrected - front) * smoothRange(0.60f, 0.97f, t)
            val photoTone = 1f - smoothRange(0.68f, 0.97f, t)
            val landFade = 1f - smoothRange(0.80f, 1f, p)
            val handFade = if (dot.staysInHand) 0.70f + 0.30f * landFade else landFade
            val opacity = (0.96f * photoTone + dot.brightness * 0.72f * (1f - photoTone)) * handFade
            val cellRadius = photoDotRadius(phone)
            val radius = cellRadius * (1f + 0.44f * free) * photoTone + pickupRadius(dot) * (1f - photoTone)
            val screenLight = dot.brightness * (1f - smoothRange(0f, 0.15f, p))

            if (photoTone > 0.02f) {
                emitPhotoSolidDot(
                    out, point, radius,
                    dot.r, dot.g, dot.b,
                    opacity = opacity * photoTone,
                    glint = (screenLight + 0.20f * (1f - photoTone)) * photoTone,
                )
            }
            if (photoTone < 0.98f) {
                emitPalmGlowDot(
                    out, point, radius * 1.45f,
                    dot.r, dot.g, dot.b,
                    opacity = opacity * (1f - photoTone),
                    lift = screenLight + 0.20f * (1f - photoTone),
                )
            }
        }

        // 3. Caught particles orbiting/resting in the hand, rotating with palm and scattering on release.
        val contact = receivedAt?.let { smoothRange(0f, RECEIPT_PAUSE.toFloat(), (now - it).toFloat()) } ?: 0f
        val anchorCenter = if (openedAt != null) releaseOrigin else palmAnchor
        for (i in 0 until caught.size) {
            val fly = caught[i]
            val dot = fly.dot
            val releaseAge = if (openedAt != null) now - max(openedAt, fly.arrival) else 0.0
            val progress = (releaseAge / SEED_SCATTER_SECONDS).toFloat()
            if (progress >= 1f) continue

            val held = max(0.0, min(now, openedAt ?: now) - fly.arrival).toFloat()
            val settle = 0.56f + 0.44f * exp(-7f * held)
            val rotated = relRot.rotateVector(dot.landing)
            val offset = flattenToPalm(rotated, palmNormal) * settle * (1f - 0.28f * contact)
            val spread = smoothRange(0f, 0.82f, progress)
            val direction = offset.unitOrZero()
            val release = direction * spread * (0.029f + 0.065f * dot.grain)
            val fade = (1f - progress) * (1f - progress)
            val brightness = dot.brightness * (0.58f + 0.16f * (1f - exp(-4f * held))) * fade
            val pos = anchorCenter + offset + release
            val radius = pickupRadius(dot) * (1.25f + spread * 0.55f)
            emitPalmGlowDot(
                out, pos, radius,
                dot.r, dot.g, dot.b,
                opacity = brightness,
                lift = 0.29f + spread * 0.22f,
            )
        }
    }

    private fun photoDotRadius(phone: PhotoPose): Float =
        (phone.width / photo.columns.coerceAtLeast(1)) * 0.88f

    private fun pickupRadius(dot: PhotoDotSpec): Float =
        0.00075f + (0.00210f - 0.00075f) * dot.grain.pow(2.4f)

    private fun emitPhotoSolidDot(
        out: ParticleFrame,
        pos: Vector3,
        radius: Float,
        sr: Float,
        sg: Float,
        sb: Float,
        opacity: Float,
        glint: Float,
    ) {
        if (opacity <= 0.004f || radius <= 0.00005f) return
        // Match Glow.metal solid photo grain contrast and leading-edge glint while keeping darks rich.
        val cr = ((sr - 0.5f) * 1.15f + 0.52f).coerceIn(0f, 1f)
        val cg = ((sg - 0.5f) * 1.15f + 0.52f).coerceIn(0f, 1f)
        val cb = ((sb - 0.5f) * 1.15f + 0.52f).coerceIn(0f, 1f)
        val r = (cr + glint * (cr * 0.85f + sr * 0.12f)).coerceIn(0f, 1f)
        val g = (cg + glint * (cg * 0.85f + sg * 0.12f)).coerceIn(0f, 1f)
        val b = (cb + glint * (cb * 0.85f + sb * 0.12f)).coerceIn(0f, 1f)
        out.addSolid(pos.x, pos.y, pos.z, radius, r, g, b, opacity.coerceIn(0f, 1f))
    }

    private fun emitPalmGlowDot(
        out: ParticleFrame,
        pos: Vector3,
        radius: Float,
        sr: Float,
        sg: Float,
        sb: Float,
        opacity: Float,
        lift: Float,
    ) {
        if (opacity <= 0.004f || radius <= 0.00005f) return
        val lr = sr.pow(1.45f)
        val lg = sg.pow(1.45f)
        val lb = sb.pow(1.45f)
        val lum = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb
        val tr = lr + (lum - lr) * 0.22f
        val tg = lg + (lum - lg) * 0.22f
        val tb = lb + (lum - lb) * 0.22f
        val mixAmt = (lift * 0.29f).coerceIn(0f, 1f)
        val cr = ((0.13f + tr * 0.77f) * (1f - mixAmt) + 0.61f * mixAmt).coerceIn(0f, 1f)
        val cg = ((0.14f + tg * 0.77f) * (1f - mixAmt) + 0.57f * mixAmt).coerceIn(0f, 1f)
        val cb = ((0.12f + tb * 0.77f) * (1f - mixAmt) + 0.46f * mixAmt).coerceIn(0f, 1f)
        val a = opacity.coerceIn(0f, 1f)
        // Premultiply RGB by alpha so BlendingMode.ADD fades cleanly with opacity.
        out.addGlow(pos.x, pos.y, pos.z, radius, cr * a, cg * a, cb * a, a)
    }

    companion object {
        const val SCREEN_WIDTH_METERS = 0.069f
        const val PHOTO_ROWS = 68
        const val MAX_PARTICLES = 5600
        const val PINCH_IN = 0.032f
        const val PINCH_ARM = 0.042f
        const val PINCH_OUT = 0.050f
        const val HAND_GRACE = 0.22
        const val IMAGE_GRACE = 0.45
        const val PHOTO_LOCK = 0.24
        const val PHOTO_PEEL = 0.57
        const val PHOTO_TRANSIT = 1.05
        const val RECEIPT_PAUSE = 0.14
        const val MINIMUM_HOLD = 0.24
        const val REVEAL_SECONDS = 1.15
        const val SEED_PARTICLES = 440
        const val COLLECT_EVERY = 14
        const val SEED_SCATTER_SECONDS = 0.74
        const val SURFACE_FADE_SECONDS = 0.48
        const val SOURCE_LIFT = 0.015f
        const val FINGERTIP_LIFT = 0.004f
        const val SURFACE_LIFT = 0.012f

        fun buildSample(aspect: Float, colorAt: (u: Float, v: Float) -> Int): PhotoSample {
            val safeAspect = aspect.coerceIn(0.35f, 3.0f)
            var rows = PHOTO_ROWS
            var cols = (rows * safeAspect).roundToInt().coerceAtLeast(1)
            if (rows * cols > MAX_PARTICLES) {
                val shrink = sqrt(MAX_PARTICLES.toFloat() / (rows * cols))
                rows = (rows * shrink).toInt().coerceAtLeast(16)
                cols = (cols * shrink).toInt().coerceAtLeast(16)
            }
            val total = rows * cols
            val dots = ArrayList<PhotoDotSpec>(total)
            for (index in 0 until total) {
                val cx = (index % cols).toFloat()
                val cy = (index / cols).toFloat()
                val jx = (hashNoise(index, 1u) - 0.5f) * 0.32f
                val jy = (hashNoise(index, 2u) - 0.5f) * 0.32f
                val u = ((cx + 0.5f + jx) / cols).coerceIn(0.001f, 0.999f)
                val v = ((cy + 0.5f + jy) / rows).coerceIn(0.001f, 0.999f)
                val rgb = colorAt(u, v)
                val r = ((rgb shr 16) and 0xFF) / 255f
                val g = ((rgb shr 8) and 0xFF) / 255f
                val b = (rgb and 0xFF) / 255f
                val grain = hashNoise(index, 6u)
                val luma = (0.2126f * r + 0.7152f * g + 0.0722f * b).coerceIn(0f, 1f)
                val brightness = (0.25f + 0.63f * sqrt(luma)) * (0.63f + 0.37f * grain)
                val landing = grainDirection(index) * (0.001f + 0.013f * sqrt(hashNoise(index, 10u)))
                val staysInHand = hashNoise(index, 15u) < (1f / COLLECT_EVERY)
                dots.add(PhotoDotSpec(u, v, r, g, b, grain, brightness, landing, staysInHand))
            }
            return PhotoSample(safeAspect, rows, cols, dots)
        }

        private fun buildPeelOrder(dots: List<PhotoDotSpec>): List<ScheduledDot> =
            dots.map { dot ->
                val wave = (photoPeelProgress(dot.u, dot.v) + (dot.grain - 0.5f) * 0.072f).coerceIn(0f, 1f)
                ScheduledDot(dot, PHOTO_LOCK + PHOTO_PEEL * wave.toDouble())
            }.sortedBy { it.delay }

        fun revealGrowth(progress: Float): Float {
            val t = progress.coerceIn(0f, 1f)
            // Critically-damped ease matching Vision Pro Reveal.model(_:).
            return (1f - (1f + 5f * t) * exp(-5f * t)) / (1f - 6f * exp(-5f))
        }

        private fun isHandInReach(hand: Hand, headPos: Vector3, headRot: Quat): Boolean {
            val fromHead = hand.tip - headPos
            val distance = fromHead.length()
            if (distance !in 0.14f..1.05f) return false
            val forward = headRot.rotateVector(Vector3(0f, 0f, -1f))
            return dot(fromHead, forward) >= distance * 0.55f
        }

        private fun handNormal(hand: Hand, headPos: Vector3): Vector3 {
            val rotatedUp = hand.rotation.rotateVector(Vector3(0f, 1f, 0f)).unitOrZero()
            val toHead = (headPos - hand.palm).unitOrZero()
            return if (rotatedUp.length() > 0.5f) {
                if (dot(rotatedUp, toHead) >= 0f) rotatedUp else rotatedUp * -1f
            } else {
                toHead.let { if (it.length() > 0.5f) it else Vector3(0f, 1f, 0f) }
            }
        }

        private fun flattenToPalm(offset: Vector3, normal: Vector3): Vector3 =
            offset - normal * (0.68f * dot(offset, normal))

        private fun grainDirection(index: Int): Vector3 {
            val angle = index * 2.39996323f
            val z = 2f * ((index * 0.61803399f) % 1f) - 1f
            val r = sqrt(max(0f, 1f - z * z))
            return Vector3(r * cos(angle), z, r * sin(angle))
        }

        private fun hashNoise(index: Int, salt: UInt): Float {
            var a = index.toUInt() * 2_654_435_761u + salt * 2_246_822_519u
            a = (a xor (a shr 16)) * 2_246_822_519u
            return ((a xor (a shr 13)) and 0xFFFFu).toFloat() / 65535f
        }
    }
}

internal fun smoothRange(edge0: Float, edge1: Float, value: Float): Float {
    if (edge1 <= edge0) return if (value >= edge1) 1f else 0f
    val t = ((value - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

internal fun dot(a: Vector3, b: Vector3): Float = a.x * b.x + a.y * b.y + a.z * b.z

internal fun cross(a: Vector3, b: Vector3): Vector3 =
    Vector3(a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x)

private fun inverseQuat(q: Quat): Quat {
    val normSq = q.x * q.x + q.y * q.y + q.z * q.z + q.w * q.w
    if (normSq < 1e-6f) return Quat(0f, 0f, 0f, 1f)
    val inv = 1f / normSq
    return Quat(-q.x * inv, -q.y * inv, -q.z * inv, q.w * inv)
}

private fun packRgba(r: Float, g: Float, b: Float, a: Float): Int {
    val ri = (r.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
    val gi = (g.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
    val bi = (b.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
    val ai = (a.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
    return ri or (gi shl 8) or (bi shl 16) or (ai shl 24)
}
