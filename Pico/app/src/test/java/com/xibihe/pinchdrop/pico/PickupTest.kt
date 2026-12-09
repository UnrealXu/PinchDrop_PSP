package com.xibihe.pinchdrop.pico

import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.xibihe.pinchdrop.pico.content.Hand
import com.xibihe.pinchdrop.pico.content.Pickup
import com.xibihe.pinchdrop.pico.content.ImagePoint
import com.xibihe.pinchdrop.pico.content.PhotoTarget
import com.xibihe.pinchdrop.pico.content.gripCenter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PickupTest {
    private val head = Vector3(0f, 0f, 0f)
    private val view = Quat(0f, 0f, 0f, 1f)
    private val pinched = Hand(Vector3(0f, 0f, -0.45f), Vector3(0.04f, -0.04f, -0.42f), view, 0.02f)
    private val open = pinched.copy(gap = 0.07f)
    private val photo = Vector3(-0.06f, 0f, -0.45f)

    @Test
    fun onePinchStartsPickupAndQuickReleaseStartsRevealImmediately() {
        val pickup = Pickup()
        pickup.step(open, head, view, 0.0, photo)
        pickup.step(pinched, head, view, 0.08, photo)
        assertEquals(Pickup.Phase.HELD, pickup.phase)
        assertEquals(photo, pickup.source)
        val heldGrip = pickup.grip

        pickup.step(open.copy(palm = head), head, view, 0.13, null)
        assertEquals(Pickup.Phase.REVEAL, pickup.phase)
        assertEquals(0.13, pickup.began, 0.0001)
        assertEquals(heldGrip, pickup.grip)
    }

    @Test
    fun holdingMovesAndRotatesThePalmWithoutMovingThePhotoSource() {
        val pickup = Pickup()
        pickup.step(open, head, view, 0.0, photo)
        pickup.step(pinched, head, view, 0.08, photo)
        val rolled = pinched.copy(palm = Vector3(0.1f, 0.1f, -0.4f), rotation = Quat(0f, 0f, 1f, 0f))
        pickup.step(rolled, head, view, 0.16, null)

        assertEquals(Pickup.Phase.HELD, pickup.phase)
        assertEquals(photo, pickup.source)
        assertEquals(gripCenter(rolled, head), pickup.grip)
        assertEquals(-1f, pickup.palmRotation.rotateVector(Vector3(1f, 0f, 0f)).x, 0.0001f)
    }

    @Test
    fun gripIsNearTheFingertipsAndInFrontOfThem() {
        val grip = gripCenter(pinched, head)
        assertTrue((grip - pinched.tip).length() < 0.027f)
        assertTrue((grip - head).length() < (pinched.tip - head).length())
        assertTrue((grip - pinched.palm).length() > (grip - pinched.tip).length())
    }

    @Test
    fun hitRequiresFreshPhotoAndNearbyPinch() {
        val photo = PhotoTarget(listOf(ImagePoint(400f, 420f), ImagePoint(520f, 420f),
            ImagePoint(520f, 540f), ImagePoint(400f, 540f)), 600f, 600f, 480f, 480f,
            head, view, 0.0)
        assertTrue(photo.sourceNear(pinched.tip, 0.2) != null)
        assertNull(photo.sourceNear(pinched.tip, 0.7))
        assertNull(photo.sourceNear(Vector3(0.30f, 0f, -0.45f), 0.2))
    }

    @Test
    fun pinchDoesNotStartWithoutRecognitionOrAfterPhotoAppearsWhileAlreadyClosed() {
        val pickup = Pickup()
        pickup.step(open, head, view, 0.0, null)
        pickup.step(pinched, head, view, 0.08, null)
        pickup.step(pinched, head, view, 0.14, photo)
        assertEquals(Pickup.Phase.READY, pickup.phase)
        assertNull(pickup.source)
    }

    @Test
    fun lostHandCancelsAndResetRequiresAnOpenHandBeforeTheNextPinch() {
        val pickup = Pickup()
        pickup.step(open, head, view, 0.0, photo)
        pickup.step(pinched, head, view, 0.08, photo)
        pickup.step(null, head, view, 0.14, null)
        assertEquals(Pickup.Phase.HELD, pickup.phase)
        pickup.step(null, head, view, 0.30, null)
        assertEquals(Pickup.Phase.READY, pickup.phase)
        assertNull(pickup.source)
        pickup.step(pinched, head, view, 0.36, photo)
        assertEquals(Pickup.Phase.READY, pickup.phase)
    }

    @Test
    fun pinchOutsideForwardReachDoesNotStartPickup() {
        val pickup = Pickup()
        pickup.step(open, head, view, 0.0, photo)
        pickup.step(pinched.copy(tip = Vector3(0.4f, 0f, -0.12f)), head, view, 0.08, photo)
        assertEquals(Pickup.Phase.READY, pickup.phase)
    }
}
