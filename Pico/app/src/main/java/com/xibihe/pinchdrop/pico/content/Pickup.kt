package com.xibihe.pinchdrop.pico.content

import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3

internal data class Hand(val tip: Vector3, val palm: Vector3, val rotation: Quat, val gap: Float)

internal fun Vector3.unitOrZero(): Vector3 {
    val length = length()
    return if (length > 0.001f && length.isFinite()) this * (1f / length) else Vector3(0f, 0f, 0f)
}

internal fun gripCenter(hand: Hand, head: Vector3): Vector3 =
    hand.tip + (hand.tip - hand.palm).unitOrZero() * 0.008f + (head - hand.tip).unitOrZero() * 0.018f

internal fun smooth(t: Float): Float {
    val x = t.coerceIn(0f, 1f)
    return x * x * (3f - 2f * x)
}

internal class Pickup {
    enum class Phase { READY, HELD, REVEAL }

    var phase = Phase.READY
        private set
    var source: Vector3? = null
        private set
    var sourceRotation = Quat(0f, 0f, 0f, 1f)
        private set
    var peelFromRight = true
        private set
    var began = 0.0
        private set
    var grip = Vector3(0f, 0f, 0f)
        private set
    var palmRotation = sourceRotation
        private set
    var releasedAfter = 0.0
        private set
    private var armed = false
    private var lastHand = Double.NEGATIVE_INFINITY

    fun reset() {
        phase = Phase.READY
        source = null
        armed = false
        lastHand = Double.NEGATIVE_INFINITY
    }

    fun step(hand: Hand?, head: Vector3, view: Quat, now: Double, photoSource: Vector3?) {
        if (phase == Phase.REVEAL) return
        if (now - lastHand > HAND_GRACE) {
            armed = false
            if (phase == Phase.HELD) reset()
        }
        if (hand == null || !hand.gap.isFinite()) return
        lastHand = now
        val open = hand.gap >= 0.05f
        if (phase == Phase.HELD) {
            if (open) {
                // Release from the last held pose, before the opening fingers move away.
                releasedAfter = now - began
                begin(Phase.REVEAL, now)
            } else {
                updateGrip(hand, head)
            }
            return
        }
        if (open) armed = true
        if (!armed || hand.gap > 0.03f) return
        armed = false
        val photo = photoSource ?: return

        val fromHead = hand.tip - head
        val distance = fromHead.length()
        val forward = view.rotateVector(Vector3(0f, 0f, -1f))
        val facing = dot(fromHead, forward)
        if (distance !in 0.18f..0.95f || facing < distance * 0.80f) return
        source = photo
        sourceRotation = view
        peelFromRight = dot(hand.tip - photo, view.rotateVector(Vector3(1f, 0f, 0f))) >= 0f
        updateGrip(hand, head)
        begin(Phase.HELD, now)
    }

    private fun updateGrip(hand: Hand, head: Vector3) {
        grip = gripCenter(hand, head)
        palmRotation = hand.rotation
    }

    private fun begin(value: Phase, now: Double) {
        phase = value
        began = now
    }

    companion object {
        const val HAND_GRACE = 0.16
        const val REVEAL_SECONDS = 1.65
    }
}
