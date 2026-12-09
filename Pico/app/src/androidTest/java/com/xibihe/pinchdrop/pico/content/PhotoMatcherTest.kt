package com.xibihe.pinchdrop.pico.content

import android.graphics.BitmapFactory
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test
import org.opencv.android.Utils
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

class PhotoMatcherTest {
    @Test
    fun resolvesEveryPairedPhotoWithoutPreselectingItsSceneAndRejectsBlankScreens() {
        PhotoMatcher.initialize()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val gallery = JSONArray(context.assets.open("gallery/scenes.json").bufferedReader().use { it.readText() })
        val scenes = (0 until gallery.length()).associate { index ->
            val scene = gallery.getJSONObject(index)
            scene.getString("id") to scene.getString("photo")
        }
        PhotoMatcher(context, scenes).use { matcher ->
            for ((id, path) in scenes) {
                val matched = recognize(matcher, screen(path))
                assertEquals("$id ${matcher.diagnostics}", listOf(id), matched)
            }
            assertEquals(listOf("02-waterfall"), recognize(matcher, screen(scenes.getValue("02-waterfall"), small = true)))
            val aurora = screen(scenes.getValue("05-reine"))
            for (index in aurora.indices) {
                if (index % 4 != 3) aurora[index] = ((aurora[index].toInt() and 255) * 0.45f).toInt().toByte()
            }
            assertEquals(listOf("05-reine"), recognize(matcher, aurora))
            assertEquals(emptyList<String>(), recognize(matcher, ByteArray(960 * 960 * 4)))
        }
    }

    private fun recognize(matcher: PhotoMatcher, frame: ByteArray): List<String> {
        repeat(2) {
            val matches = matcher.match(frame, 960, 960)
            if (matches.isNotEmpty()) return matches.map { it.sceneId }
        }
        return emptyList()
    }

    private fun screen(path: String, small: Boolean = false): ByteArray {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bitmap = checkNotNull(context.assets.open(path).use { BitmapFactory.decodeStream(it) })
        val rgba = Mat()
        val warped = Mat()
        val reference = MatOfPoint2f(Point(0.0, 0.0), Point(bitmap.width.toDouble(), 0.0),
            Point(bitmap.width.toDouble(), bitmap.height.toDouble()), Point(0.0, bitmap.height.toDouble()))
        val screen = if (small) MatOfPoint2f(Point(348.0, 820.0), Point(426.0, 810.0),
            Point(429.0, 898.0), Point(350.0, 907.0))
        else {
            val height = 220.0 * bitmap.height / bitmap.width
            MatOfPoint2f(Point(330.0, 495.0), Point(550.0, 505.0),
                Point(544.0, 505.0 + height), Point(337.0, 495.0 + height))
        }
        val transform = Imgproc.getPerspectiveTransform(reference, screen)
        try {
            Utils.bitmapToMat(bitmap, rgba)
            Imgproc.warpPerspective(rgba, warped, transform, Size(960.0, 960.0))
            return ByteArray(960 * 960 * 4).also { warped.get(0, 0, it) }
        } finally {
            transform.release()
            screen.release()
            reference.release()
            warped.release()
            rgba.release()
            bitmap.recycle()
        }
    }
}
