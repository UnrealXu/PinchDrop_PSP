package com.xibihe.pinchdrop.pico

import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.xibihe.pinchdrop.pico.content.ImagePoint
import com.xibihe.pinchdrop.pico.content.PhotoSceneSwitch
import com.xibihe.pinchdrop.pico.content.PhotoTarget
import com.xibihe.pinchdrop.pico.content.RecognizedPhoto
import com.xibihe.pinchdrop.pico.content.bestPhotoForPickup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhotoSceneSwitchTest {
    @Test
    fun waitsForAFreshSecondFrameAndDoesNotSwitchDuringAnExistingPickup() {
        val selection = PhotoSceneSwitch()
        val first = photo("autumn", 0.0, 420f)
        assertNull(selection.observe(first, "waterfall", true))
        assertNull(selection.observe(first, "waterfall", true))
        assertEquals("autumn", selection.observe(photo("autumn", 0.2, 420f), "waterfall", true))
        assertNull(selection.observe(photo("lake", 0.4, 420f), "autumn", false))
        assertNull(selection.observe(photo("lake", 0.6, 420f), "autumn", true))
        assertEquals("lake", selection.observe(photo("lake", 0.8, 420f), "autumn", true))
    }

    @Test
    fun switchesAfterAMissedFrameOrASingleStrongMatch() {
        val selection = PhotoSceneSwitch()
        assertNull(selection.observe(photo("autumn", 1.0, 420f), "waterfall", true))
        assertNull(selection.observe(null, "waterfall", true))
        assertEquals("autumn", selection.observe(photo("autumn", 3.4, 420f), "waterfall", true))
        assertNull(selection.observe(photo("lake", 4.0, 420f), "autumn", true))
        assertNull(selection.observe(photo("lake", 8.0, 420f), "autumn", true))
        val strong = photo("mountain", 9.0, 420f).copy(strongMatch = true)
        assertNull(selection.observe(strong, "autumn", false))
        assertEquals("mountain", selection.observe(strong, "autumn", true))
    }

    @Test
    fun usesThePhotoClosestToTheFingertipsWhenBothAreVisible() {
        val lake = photo("lake", 0.0, 530f)
        val autumn = photo("autumn", 0.0, 400f)
        val tip = Vector3(0.055f, 0f, -0.45f)
        assertEquals("lake", bestPhotoForPickup(listOf(autumn, lake), tip, 0.2, "autumn")?.first?.sceneId)
        assertNull(bestPhotoForPickup(listOf(autumn, lake), null, 0.2, "waterfall"))
    }

    private fun photo(id: String, time: Double, center: Float) = RecognizedPhoto(id, PhotoTarget(
        listOf(ImagePoint(center - 40, 440f), ImagePoint(center + 40, 440f),
            ImagePoint(center + 40, 520f), ImagePoint(center - 40, 520f)),
        600f, 600f, 480f, 480f, Vector3(0f, 0f, 0f), Quat(0f, 0f, 0f, 1f), time,
    ))
}
