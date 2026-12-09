package com.xibihe.pinchdrop.pico.content

import android.content.Context
import android.graphics.BitmapFactory
import android.os.SharedMemory
import android.os.SystemClock
import android.util.Log
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ml.readback.readbackContentSuspend
import com.pico.spatial.ml.securemr.SpatialMLInstance
import com.pico.spatial.ml.securemr.SpatialMLSession
import com.pico.spatial.ml.securemr.Tensor.DataType
import com.pico.spatial.ml.securemr.Tensor.MultiDimensionalInitInfo
import com.pico.spatial.ml.securemr.Tensor.TimeStampInitInfo
import com.pico.spatial.tracking.hmd.HMDPose
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfDouble
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.MatOfPoint3f
import org.opencv.core.Point
import org.opencv.core.Point3
import org.opencv.core.Rect
import org.opencv.core.Size
import org.opencv.features2d.FlannBasedMatcher
import org.opencv.features2d.SIFT
import org.opencv.imgproc.Imgproc
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.max

private const val FRAME_SIZE = 960
private val PHOTO_PROBE_LOCATIONS = listOf(0.23f, 0.50f, 0.77f)
private const val PHOTO_PROBES = 9
private const val PROBE_COUNT = PHOTO_PROBES + 9
private const val LEFT_EYE_OFFSET_X = -0.032f

internal data class ImagePoint(val x: Float, val y: Float)
internal data class PhotoMatch(
    val sceneId: String, val corners: List<ImagePoint>, val aspect: Float, val strongMatch: Boolean,
)
internal data class RecognizedPhoto(val sceneId: String, val target: PhotoTarget, val strongMatch: Boolean = false)

internal fun bestPhotoForPickup(photos: List<RecognizedPhoto>, tip: Vector3?, now: Double,
    activeScene: String): Pair<RecognizedPhoto, Vector3?>? {
    if (tip != null) {
        val near = photos.mapNotNull { photo ->
            photo.target.sourceNear(tip, now)?.let { photo to it }
        }
        near.minWithOrNull(compareBy({ (it.second - tip).length() }, { it.first.sceneId != activeScene }))
            ?.let { return it }
    }
    val visible = photos.firstOrNull { it.sceneId == activeScene } ?: photos.singleOrNull()
    return visible?.let { it to null }
}

/**
 * Selects the best recognized photo and its 3D surface pose for remote or close-range pinch.
 * Unlike [bestPhotoForPickup], allows pinching comfortably off to the side of the phone
 * (matching the reference video's 0-2s gesture) while still preferring the photo nearest the hand.
 */
internal fun bestPhotoPoseForPickup(
    photos: List<RecognizedPhoto>,
    tip: Vector3?,
    now: Double,
    activeScene: String,
): Pair<RecognizedPhoto, PhotoPose>? {
    if (photos.isEmpty()) return null
    val posed = photos.mapNotNull { photo -> photo.target.estimatePose(now)?.let { photo to it } }
    if (posed.isEmpty()) return null
    if (tip != null) {
        val near = posed.filter { (photo, _) -> photo.target.sourceNear(tip, now) != null }
        if (near.isNotEmpty()) {
            return near.minWithOrNull(compareBy({ (it.second.center - tip).length() }, { it.first.sceneId != activeScene }))
        }
        // Remote pinch: prefer active scene if visible, otherwise the closest photo in front of the user.
        posed.firstOrNull { it.first.sceneId == activeScene }?.let { return it }
        return posed.minByOrNull { (it.second.center - tip).length() }
    }
    return posed.firstOrNull { it.first.sceneId == activeScene } ?: posed.singleOrNull()
}

internal fun scalePhotoToDepth(
    plane: PhotoPose, eye: Vector3, predicted: FloatArray, measured: FloatArray,
): PhotoPose? {
    val ratios = measured.indices.filter { measured[it] in 0.14f..1.4f && predicted[it] > 0f }
        .map { measured[it] / predicted[it] }.filter { it in 0.35f..3f }.sorted()
    if (ratios.size < 3) return null
    val median = ratios[ratios.size / 2]
    val consistent = ratios.filter { abs(it - median) < median * 0.06f }
    if (consistent.size < 3) return null
    val scale = consistent.average().toFloat()
    return plane.copy(center = eye + (plane.center - eye) * scale,
        width = plane.width * scale, height = plane.height * scale)
}

internal class PhotoSceneSwitch {
    private var pending: RecognizedPhoto? = null

    fun observe(photo: RecognizedPhoto?, activeScene: String, canSwitch: Boolean): String? {
        if (!canSwitch || photo?.sceneId == activeScene) {
            pending = null
            return null
        }
        // A swipe or a partly cropped phone can leave an empty camera result between matches.
        if (photo == null) return null
        val previous = pending
        val separation = previous?.let { photo.target.observedAt - it.target.observedAt }
        if (photo.strongMatch || (previous?.sceneId == photo.sceneId &&
                separation != null && separation > 0.0 && separation <= 3.5)) {
            pending = null
            return photo.sceneId
        }
        pending = photo
        return null
    }
}

internal class PhotoTarget(
    private val corners: List<ImagePoint>,
    private val fx: Float,
    private val fy: Float,
    private val cx: Float,
    private val cy: Float,
    private val cameraPosition: Vector3,
    private val cameraRotation: Quat,
    val observedAt: Double,
    private val resolvedAt: Double = observedAt,
    val aspect: Float = 1f,
    private val solvedPose: PhotoPose? = null,
    private val requiresMeasuredPose: Boolean = false,
) {
    // Gallery matching can take over 900 ms on device. Keep the result usable
    // briefly after it resolves, with a separate bound on the original camera pose.
    fun isFresh(now: Double) = now - observedAt in 0.0..1.40 && now - resolvedAt in 0.0..0.55

    fun estimatePose(now: Double): PhotoPose? {
        if (!isFresh(now)) return null
        if (solvedPose != null) return solvedPose
        if (requiresMeasuredPose) return null
        if (corners.size != 4 || fx <= 1f || fy <= 1f) return null
        // Pure-Kotlin geometric planar fallback (also used in JVM unit tests without OpenCV native).
        val tl = corners[0]
        val tr = corners[1]
        val br = corners[2]
        val bl = corners[3]
        val topW = hypot((tr.x - tl.x).toDouble(), (tr.y - tl.y).toDouble()).toFloat()
        val botW = hypot((br.x - bl.x).toDouble(), (br.y - bl.y).toDouble()).toFloat()
        val avgW = (topW + botW) * 0.5f
        if (avgW < 10f) return null
        val width = PhotoChoreography.SCREEN_WIDTH_METERS
        val height = width / aspect.coerceIn(0.35f, 3.0f)
        val depth = (width * fx / avgW).coerceIn(0.18f, 1.25f)

        val right = cameraRotation.rotateVector(Vector3(1f, 0f, 0f))
        val up = cameraRotation.rotateVector(Vector3(0f, 1f, 0f))
        val forward = cameraRotation.rotateVector(Vector3(0f, 0f, -1f))
        val eyeOrigin = cameraPosition + right * LEFT_EYE_OFFSET_X

        fun unproject(p: ImagePoint): Vector3 =
            eyeOrigin + forward * depth + right * ((p.x - cx) * depth / fx) + up * ((cy - p.y) * depth / fy)

        val pTL = unproject(tl)
        val pTR = unproject(tr)
        val pBR = unproject(br)
        val pBL = unproject(bl)
        val center = (pTL + pTR + pBR + pBL) * 0.25f
        val rAxis = (((pTR - pTL) + (pBR - pBL)) * 0.5f).unitOrZero()
        val uAxis = (((pTL - pBL) + (pTR - pBR)) * 0.5f).unitOrZero()
        if (rAxis.length() < 0.5f || uAxis.length() < 0.5f) return null
        val nRaw = cross(rAxis, uAxis).unitOrZero()
        if (nRaw.length() < 0.5f) return null
        val normal = if (dot(nRaw, cameraPosition - center) >= 0f) nRaw else nRaw * -1f
        val orthoUp = cross(normal, rAxis).unitOrZero().let { candidate ->
            if (dot(candidate, uAxis) >= 0f) candidate else candidate * -1f
        }
        return PhotoPose(center, rAxis, orthoUp, normal, width, height)
    }

    fun sourceNear(tip: Vector3, now: Double): Vector3? {
        if (!isFresh(now)) return null
        val delta = tip - cameraPosition
        val right = cameraRotation.rotateVector(Vector3(1f, 0f, 0f))
        val up = cameraRotation.rotateVector(Vector3(0f, 1f, 0f))
        val forward = cameraRotation.rotateVector(Vector3(0f, 0f, -1f))
        val depth = dot(delta, forward)
        if (depth !in 0.18f..0.95f) return null
        val px = cx + fx * dot(delta, right) / depth
        val py = cy - fy * dot(delta, up) / depth
        val margin = max(20f, fx * 0.09f / depth)
        // Tolerate the offset between the headset pose and the rectified left camera,
        // as well as a pinch just outside the displayed image.
        if (px !in (corners.minOf { it.x } - margin)..(corners.maxOf { it.x } + margin) ||
            py !in (corners.minOf { it.y } - margin)..(corners.maxOf { it.y } + margin)) return null
        val x = corners.sumOf { it.x.toDouble() }.toFloat() / 4f
        val y = corners.sumOf { it.y.toDouble() }.toFloat() / 4f
        return cameraPosition + forward * depth + right * ((x - cx) * depth / fx) +
            up * ((cy - y) * depth / fy)
    }

    private fun dot(a: Vector3, b: Vector3) = a.x * b.x + a.y * b.y + a.z * b.z
}

internal class PhotoCamera private constructor(session: SpatialMLSession) {
    private data class MeasuredScreen(val pose: PhotoPose, val measuredAt: Double)
    private val rgba = session.newGlobalTensor(
        MultiDimensionalInitInfo(DataType.Image.R8G8B8A8_U, intArrayOf(FRAME_SIZE, FRAME_SIZE))
    )
    private val intrinsics = session.newGlobalTensor(
        MultiDimensionalInitInfo(DataType.FLOAT32, intArrayOf(3, 3))
    )
    private val timestamp = session.newGlobalTensor(TimeStampInitInfo())
    private val rightImage = session.newGlobalTensor(rgba.config)
    private val probePixels = session.newGlobalTensor(
        com.pico.spatial.ml.securemr.Tensor.Point2ArrayInitInfo(DataType.INT32, PROBE_COUNT)
    )
    private val probePoints = session.newGlobalTensor(MultiDimensionalInitInfo(DataType.FLOAT32, intArrayOf(PROBE_COUNT, 3)))
    private val depthPipeline = session.newPipeline().apply {
        uvTo3DInCameraSpace(probePixels, timestamp, intrinsics, rgba, rightImage, probePoints)
    }
    private val pipeline = session.newPipeline().apply {
        rectifiedVSTAccess(rightImage, rgba, timestamp, intrinsics)
    }
    private val pixels = ByteArray(FRAME_SIZE * FRAME_SIZE * 4)
    private var stereoBaseline = -2f * LEFT_EYE_OFFSET_X
    private val rightPixels = ByteArray(pixels.size)
    private val measuredWidths = mutableMapOf<String, Pair<Float, Double>>()
    private var lastScreen: MeasuredScreen? = null
    private var lastTimestamp: IntArray? = null
    private var lastDiagnostic = Double.NEGATIVE_INFINITY

    suspend fun capture(matcher: PhotoMatcher, pose: HMDPose, observedAt: Double): List<RecognizedPhoto> {
        pipeline.submit(emptyMap(), null, null)
        val frameTime = timestamp.readbackContentSuspend().use {
            val words = it.buffer.duplicate().order(ByteOrder.nativeOrder()).asIntBuffer()
            IntArray(4).also(words::get)
        }
        if (frameTime.all { it == 0 } || frameTime.contentEquals(lastTimestamp)) return emptyList()
        lastTimestamp = frameTime
        rgba.readbackContentSuspend().use { it.buffer.duplicate().apply { rewind(); get(pixels) } }
        val matches = matcher.match(pixels, FRAME_SIZE, FRAME_SIZE)
        val diagnostic = observedAt - lastDiagnostic >= 4.0
        if (diagnostic) {
            lastDiagnostic = observedAt
            val durationMs = SystemClock.elapsedRealtime() - (observedAt * 1_000).toLong()
            Log.i("PinchDrop", "Photo frame: ${matcher.diagnostics}; matched=${matches.map { it.sceneId }}; ${durationMs}ms")
        }
        if (matches.isEmpty()) return emptyList()
        val matrix = intrinsics.readbackContentSuspend().use {
            val floats = it.buffer.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
            FloatArray(9).also(floats::get)
        }
        val scale = if (matrix[0] in 0.1f..4f && matrix[4] in 0.1f..4f) FRAME_SIZE.toFloat() else 1f
        val fx = matrix[0] * scale
        val fy = matrix[4] * scale
        val cx = matrix[2] * scale
        val cy = matrix[5] * scale
        if (fx !in 100f..2500f || fy !in 100f..2500f ||
            cx !in 0f..FRAME_SIZE.toFloat() || cy !in 0f..FRAME_SIZE.toFloat()) {
            if (diagnostic) Log.w("PinchDrop", "Unusable photo camera intrinsics: $fx,$fy,$cx,$cy")
            return emptyList()
        }
        val resolvedAt = SystemClock.elapsedRealtimeNanos() / 1e9
        rightImage.readbackContentSuspend().use { it.buffer.duplicate().apply { rewind(); get(rightPixels) } }
        return matches.mapNotNull { match ->
            val solved = solvePhotoPose(match.corners, match.aspect, fx, fy, cx, cy, pose.position, pose.rotation)
            val eye = pose.position + pose.rotation.rotateVector(Vector3(LEFT_EYE_OFFSET_X, 0f, 0f))
            val forward = pose.rotation.rotateVector(Vector3(0f, 0f, -1f))
            val directPose = solved?.let { measurePhoto(it, eye, forward, pose.rotation, fx, fy, cx, cy) }
            if (directPose != null) {
                measuredWidths[match.sceneId] = directPose.width to resolvedAt
                if (match.aspect >= 1.2f) lastScreen = MeasuredScreen(directPose, resolvedAt)
            }
            // Preserve scale through brief stereo dropouts while the same picture is
            // still geometrically identified. Its current corners still determine pose.
            val calibratedWidth = measuredWidths[match.sceneId]?.takeIf { resolvedAt - it.second <= 4.0 }?.first
            val measured = directPose ?: solved?.let { plane ->
                val recentScreen = lastScreen?.takeIf { resolvedAt - it.measuredAt <= 8.0 && match.aspect >= 1.2f }
                val width = calibratedWidth ?: recentScreen?.pose?.width
                width?.let {
                    val scale = width / plane.width
                    val projected = plane.copy(center = eye + (plane.center - eye) * scale,
                        width = width, height = plane.height * scale)
                    projected.takeIf {
                        calibratedWidth != null || recentScreen != null &&
                            (projected.center - recentScreen.pose.center).length() < 0.10f &&
                            dot(projected.right, recentScreen.pose.right) > 0.90f &&
                            dot(projected.normal, recentScreen.pose.normal) > 0.90f
                    }
                }
            }
            // The user's phone measured roughly 6.3–6.6 cm on this landscape image.
            // Allow a nearby hand to start pickup from fresh aurora corners even
            // when the dark sky provides too little texture for stereo.
            val pickupPose = measured ?: solved?.takeIf { match.sceneId == "05-reine" }?.let { plane ->
                val width = 0.064f
                val scale = width / plane.width
                val position = eye + (plane.center - eye) * scale
                plane.copy(center = position, width = width, height = plane.height * scale, estimatedDepth = true)
                    .takeIf { dot(position - eye, forward) in 0.16f..0.65f }
            }
            if (diagnostic && pickupPose != null) Log.i("PinchDrop", "Phone depth: ${match.sceneId} z=${dot(pickupPose.center - eye, forward)}m width=${pickupPose.width}m estimated=${pickupPose.estimatedDepth}")
            RecognizedPhoto(
                match.sceneId,
                PhotoTarget(
                    match.corners, fx, fy, cx, cy, pose.position, pose.rotation,
                    observedAt, resolvedAt, match.aspect, pickupPose, requiresMeasuredPose = true,
                ),
                strongMatch = match.strongMatch,
            )
        }
    }

    // PnP gives the plane orientation, but a monocular solve cannot recover the actual
    // displayed photo width. Measure its metric scale inside the photo, away from its bezel.
    private suspend fun measurePhoto(
        plane: PhotoPose, eye: Vector3, forward: Vector3, rotation: Quat,
        fx: Float, fy: Float, cx: Float, cy: Float,
    ): PhotoPose? {
        val right = rotation.rotateVector(Vector3(1f, 0f, 0f))
        val up = rotation.rotateVector(Vector3(0f, 1f, 0f))
        val samples = PHOTO_PROBE_LOCATIONS.flatMap { v ->
            PHOTO_PROBE_LOCATIONS.map { u -> plane.pointAt(u, v, 0f) }
        }
        val predicted = FloatArray(samples.size)
        val uvs = mutableListOf<ImagePoint>()
        SharedMemory.create("pinchdrop-photo-uv", PROBE_COUNT * 8).use { memory ->
            val buffer = memory.mapReadWrite()
            try {
                val coords = buffer.order(ByteOrder.nativeOrder()).asIntBuffer()
                for ((i, point) in samples.withIndex()) {
                    val ray = point - eye
                    val z = dot(ray, forward)
                    if (z <= 0f) return null
                    predicted[i] = z
                    val x = (cx + fx * dot(ray, right) / z).roundToInt()
                    val y = (cy - fy * dot(ray, up) / z).roundToInt()
                    if (x !in 0 until FRAME_SIZE || y !in 0 until FRAME_SIZE) return null
                    uvs += ImagePoint(x.toFloat(), y.toFloat())
                    coords.put(x).put(y)
                }
                // Background samples in the very same exposure calibrate the rectified stereo pair.
                for (y in listOf(240, 480, 720)) for (x in listOf(240, 480, 720)) {
                    uvs += ImagePoint(x.toFloat(), y.toFloat())
                    coords.put(x).put(y)
                }
            } finally {
                SharedMemory.unmap(buffer)
            }
            probePixels.tensorResource = memory
            depthPipeline.submit(emptyMap(), null, null)
            return probePoints.readbackContentSuspend().use { data ->
                val xyz = data.buffer.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
                val disparities = uvs.map { stereoDisparity(it) }
                val baselines = (PHOTO_PROBES until PROBE_COUNT).mapNotNull { i ->
                    disparities[i]?.let { disparity ->
                        (abs(xyz.get(i * 3 + 2)) * disparity / fx).takeIf { it in 0.035f..0.14f }
                    }
                }.sorted()
                if (baselines.size >= 3) {
                    val middle = baselines[baselines.size / 2]
                    val agreeing = baselines.filter { abs(it - middle) < middle * 0.08f }
                    if (agreeing.size >= 3) stereoBaseline = agreeing.average().toFloat()
                }
                val measured = FloatArray(PHOTO_PROBES) { i ->
                    disparities[i]?.let { fx * stereoBaseline / it } ?: Float.NaN
                }
                scalePhotoToDepth(plane, eye, predicted, measured)
                    ?: scalePhotoToDepth(plane, eye, predicted, FloatArray(PHOTO_PROBES) { i -> abs(xyz.get(i * 3 + 2)) })
                        ?.takeIf { it.width in 0.045f..0.09f }

            }
        }
    }

    // Match the actual illuminated screen texture along its rectified epipolar line.
    // Normalized correlation tolerates exposure differences. Reject textureless and repeated patches.
    private fun stereoDisparity(point: ImagePoint): Float? {
        val x = point.x.toInt()
        val y = point.y.toInt()
        val radius = 5
        if (y !in radius until FRAME_SIZE - radius || x !in radius + 3 until FRAME_SIZE - radius) return null
        val limit = minOf(240, x - radius)
        val scores = FloatArray(limit + 1) { -1f }
        var best = 0
        for (d in 2..limit) {
            var l = 0f
            var r = 0f
            var ll = 0f
            var rr = 0f
            var lr = 0f
            for (dy in -radius..radius step 2) for (dx in -radius..radius step 2) {
                val i = ((y + dy) * FRAME_SIZE + x + dx) * 4 + 1
                val a = (pixels[i].toInt() and 255).toFloat()
                val b = (rightPixels[i - d * 4].toInt() and 255).toFloat()
                l += a
                r += b
                ll += a * a
                rr += b * b
                lr += a * b
            }
            val vl = ll - l * l / 36f
            val vr = rr - r * r / 36f
            if (vl < 900f || vr < 900f) continue
            scores[d] = (lr - l * r / 36f) / kotlin.math.sqrt(vl * vr)
            if (scores[d] > scores[best]) best = d
        }
        if (best <= 2 || best >= limit || scores[best] < 0.84f) return null
        if (scores.indices.any { abs(it - best) > 3 && scores[it] > scores[best] - 0.06f }) return null
        val a = scores[best - 1]
        val b = scores[best]
        val c = scores[best + 1]
        val denom = 2f * (2f * b - a - c)
        return best + if (denom > 0.001f) ((c - a) / denom).coerceIn(-0.5f, 0.5f) else 0f
    }

    private fun solvePhotoPose(
        corners: List<ImagePoint>,
        aspect: Float,
        fx: Float,
        fy: Float,
        cx: Float,
        cy: Float,
        headPosition: Vector3,
        headRotation: Quat,
    ): PhotoPose? {
        if (corners.size != 4) return null
        val width = PhotoChoreography.SCREEN_WIDTH_METERS
        val height = width / aspect.coerceIn(0.35f, 3.0f)
        val halfW = (width * 0.5f).toDouble()
        val halfH = (height * 0.5f).toDouble()
        // Object frame: +X right, +Y down (matches image TL->TR->BR->BL), +Z into screen.
        val objPoints = MatOfPoint3f(
            Point3(-halfW, -halfH, 0.0),
            Point3(halfW, -halfH, 0.0),
            Point3(halfW, halfH, 0.0),
            Point3(-halfW, halfH, 0.0),
        )
        val imgPoints = MatOfPoint2f(*corners.map { Point(it.x.toDouble(), it.y.toDouble()) }.toTypedArray())
        val camMatrix = Mat(3, 3, CvType.CV_64F)
        val distCoeffs = MatOfDouble(0.0, 0.0, 0.0, 0.0)
        val rvec = Mat()
        val tvec = Mat()
        val rotMat = Mat()
        return try {
            camMatrix.put(
                0, 0,
                fx.toDouble(), 0.0, cx.toDouble(),
                0.0, fy.toDouble(), cy.toDouble(),
                0.0, 0.0, 1.0,
            )
            var ok = Calib3d.solvePnP(objPoints, imgPoints, camMatrix, distCoeffs, rvec, tvec, false, Calib3d.SOLVEPNP_IPPE)
            if (!ok) {
                ok = Calib3d.solvePnP(objPoints, imgPoints, camMatrix, distCoeffs, rvec, tvec, false, Calib3d.SOLVEPNP_ITERATIVE)
            }
            if (!ok) return null
            val t = DoubleArray(3)
            tvec.get(0, 0, t)
            if (t.any { !it.isFinite() } || t[2] !in 0.14..1.40) return null
            Calib3d.Rodrigues(rvec, rotMat)
            val r = DoubleArray(9)
            rotMat.get(0, 0, r)
            if (r.any { !it.isFinite() }) return null

            // Convert OpenCV camera frame (+X right, +Y down, +Z forward) to OpenXR head frame (+X right, +Y up, -Z forward).
            fun cvVecToWorld(vx: Double, vy: Double, vz: Double): Vector3 =
                headRotation.rotateVector(Vector3(vx.toFloat(), (-vy).toFloat(), (-vz).toFloat())).unitOrZero()

            val localCenter = Vector3(t[0].toFloat() + LEFT_EYE_OFFSET_X, (-t[1]).toFloat(), (-t[2]).toFloat())
            val center = headPosition + headRotation.rotateVector(localCenter)
            val rightAxis = cvVecToWorld(r[0], r[3], r[6])
            val upAxis = cvVecToWorld(-r[1], -r[4], -r[7])
            val normalRaw = cvVecToWorld(-r[2], -r[5], -r[8])
            if (rightAxis.length() < 0.5f || upAxis.length() < 0.5f || normalRaw.length() < 0.5f) return null
            val normal = if (dot(normalRaw, headPosition - center) >= 0f) normalRaw else normalRaw * -1f
            PhotoPose(center, rightAxis, upAxis, normal, width, height)
        } catch (failure: Exception) {
            Log.w("PinchDrop", "solvePhotoPose failed: ${failure.message}")
            null
        } finally {
            objPoints.release()
            imgPoints.release()
            camMatrix.release()
            distCoeffs.release()
            rvec.release()
            tvec.release()
            rotMat.release()
        }
    }

    companion object {
        suspend fun open(context: Context): PhotoCamera {
            val instance = SpatialMLInstance.create(context.applicationContext)
            check(withTimeoutOrNull(6_000) {
                while (!instance.ready) delay(50)
                true
            } == true) { "SpatialML service did not become ready" }
            val session = checkNotNull(instance.createSession(SpatialMLSession.InitInfo(
                imageWidth = FRAME_SIZE, imageHeight = FRAME_SIZE,
                containerWidth = 0, containerHeight = 0, containerDepth = 0,
            )))
            return PhotoCamera(session)
        }
    }
}

internal class PhotoMatcher(context: Context, referencePaths: Map<String, String>) : AutoCloseable {
    private data class Reference(val id: String, val descriptors: Mat, val points: List<Point>,
        val width: Int, val height: Int)

    private val sift = SIFT.create(1800, 3, 0.025, 10.0, 1.6)
    private val nearest = FlannBasedMatcher.create()
    private val galleryIndex = FlannBasedMatcher.create()
    private val rgba = Mat()
    private val gray = Mat()
    private val noMask = Mat()
    private val shadowLut = Mat(1, 256, CvType.CV_8UC1).apply {
        put(0, 0, ByteArray(256) { (255f * kotlin.math.sqrt(it / 255f)).roundToInt().toByte() })
    }
    private val references = mutableListOf<Reference>()
    private var searchLower = false
    private var lowerHits = 0
    var diagnostics = "waiting for frame"
        private set

    init {
        try {
            for ((id, path) in referencePaths) {
                val reference = loadReference(context, id, path)
                if (reference.descriptors.empty()) reference.descriptors.release() else references += reference
            }
            if (references.isNotEmpty()) {
                galleryIndex.add(references.map { it.descriptors })
                galleryIndex.train()
            }
        } catch (failure: Exception) {
            close()
            throw failure
        }
    }

    private fun loadReference(context: Context, id: String, referencePath: String): Reference {
        val bitmap = checkNotNull(context.assets.open(referencePath).use { BitmapFactory.decodeStream(it) })
        val keypoints = MatOfKeyPoint()
        val referenceDescriptors = Mat()
        try {
            Utils.bitmapToMat(bitmap, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            Core.LUT(gray, shadowLut, gray)
            val scale = (700.0 / max(gray.cols(), gray.rows())).coerceAtMost(1.0)
            Imgproc.resize(gray, gray, Size(), scale, scale, Imgproc.INTER_AREA)
            val width = gray.cols()
            val height = gray.rows()
            val levels = mutableListOf<Mat>()
            try {
                val referencePoints = buildList {
                    for (factor in listOf(1.0, 0.50, 0.34, 0.24)) {
                        val image = Mat()
                        val descriptors = Mat()
                        levels += descriptors
                        try {
                            if (factor == 1.0) gray.copyTo(image)
                            else Imgproc.resize(gray, image, Size(), factor, factor, Imgproc.INTER_AREA)
                            sift.detectAndCompute(image, noMask, keypoints, descriptors)
                            keypoints.toArray().forEach { add(Point(it.pt.x / factor, it.pt.y / factor)) }
                        } finally {
                            image.release()
                        }
                    }
                }
                val usable = levels.filterNot { it.empty() }
                if (usable.isNotEmpty()) Core.vconcat(usable, referenceDescriptors)
                return Reference(id, referenceDescriptors, referencePoints, width, height)
            } finally {
                levels.forEach { it.release() }
            }
        } catch (failure: Exception) {
            referenceDescriptors.release()
            throw failure
        } finally {
            bitmap.recycle()
            keypoints.release()
        }
    }

    fun match(bytes: ByteArray, frameWidth: Int, frameHeight: Int): List<PhotoMatch> {
        rgba.create(frameHeight, frameWidth, CvType.CV_8UC4)
        rgba.put(0, 0, bytes)
        Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
        Core.LUT(gray, shadowLut, gray)
        // Use one search per camera frame. After a wide miss, favor the area where a
        // handheld photo commonly appears and then return to the full view.
        if (searchLower) {
            val top = frameHeight / 3
            val lower = gray.submat(Rect(0, top, frameWidth, frameHeight - top))
            val matches = try {
                search(lower, frameWidth, frameHeight, top, 1.0, references)
            } finally {
                lower.release()
            }
            lowerHits += 1
            searchLower = matches.isNotEmpty() && lowerHits < 2
            return matches
        }
        val smaller = Mat()
        return try {
            val scale = 0.80
            Imgproc.resize(gray, smaller, Size(), scale, scale, Imgproc.INTER_AREA)
            search(smaller, frameWidth, frameHeight, 0, scale, references).also {
                searchLower = it.isEmpty()
                lowerHits = 0
            }
        } finally {
            smaller.release()
        }
    }

    private fun search(image: Mat, frameWidth: Int, frameHeight: Int, top: Int, scale: Double,
        references: List<Reference>): List<PhotoMatch> {
        val keypoints = MatOfKeyPoint()
        val descriptors = Mat()
        try {
            sift.detectAndCompute(image, noMask, keypoints, descriptors)
            diagnostics = "features=${descriptors.rows()} cropTop=$top"
            if (descriptors.rows() < 2) return emptyList()
            val framePoints = keypoints.toArray().map { Point(it.pt.x / scale, it.pt.y / scale + top) }
            val indexed = searchGalleryIndex(descriptors, framePoints, frameWidth, frameHeight)
            if (indexed.isNotEmpty()) return indexed
            // Recover difficult views with the original per-photo query direction.
            nearest.add(listOf(descriptors))
            nearest.train()
            return references.mapNotNull { reference ->
                matchReference(reference, framePoints, frameWidth, frameHeight)
            }
        } finally {
            nearest.clear()
            descriptors.release()
            keypoints.release()
        }
    }

    private fun searchGalleryIndex(
        descriptors: Mat, framePoints: List<Point>, frameWidth: Int, frameHeight: Int,
    ): List<PhotoMatch> {
        if (references.isEmpty()) return emptyList()
        val matches = mutableListOf<MatOfDMatch>()
        try {
            galleryIndex.knnMatch(descriptors, matches, 2)
            val byPhoto = matches.mapNotNull { pair ->
                val candidates = pair.toArray()
                candidates.firstOrNull()?.takeIf { candidates.size == 2 &&
                    it.distance < 0.82f * candidates[1].distance }
            }.groupBy { it.imgIdx }
            return byPhoto.entries.mapNotNull { (index, votes) ->
                val reference = references[index]
                val distinct = votes.sortedBy { it.distance }.distinctBy { it.trainIdx }
                if (distinct.size < 10) return@mapNotNull null
                findPhoto(distinct.map { reference.points[it.trainIdx] },
                    distinct.map { framePoints[it.queryIdx] }, frameWidth, frameHeight, reference)
            }
        } finally {
            matches.forEach { it.release() }
        }
    }

    private fun matchReference(reference: Reference, framePoints: List<Point>,
        frameWidth: Int, frameHeight: Int): PhotoMatch? {
        if (reference.descriptors.empty()) return null
        val matches = mutableListOf<MatOfDMatch>()
        try {
            nearest.knnMatch(reference.descriptors, matches, 2)
            val unique = matches.mapNotNull { pair ->
                val candidates = pair.toArray()
                candidates.firstOrNull()?.takeIf { candidates.size == 2 &&
                    it.distance < 0.80f * candidates[1].distance }
            }.sortedBy { it.distance }.distinctBy { it.trainIdx }
            diagnostics += " ${reference.id}:${unique.size}"
            if (unique.size < 10) return null
            return findPhoto(
                unique.map { reference.points[it.queryIdx] },
                unique.map { framePoints[it.trainIdx] },
                frameWidth, frameHeight, reference,
            )
        } finally {
            matches.forEach { it.release() }
        }
    }

    private fun findPhoto(source: List<Point>, target: List<Point>, frameWidth: Int, frameHeight: Int,
        photo: Reference): PhotoMatch? {
        val width = photo.width
        val height = photo.height
        val reference = MatOfPoint2f(*source.toTypedArray())
        val camera = MatOfPoint2f(*target.toTypedArray())
        val inliers = Mat()
        val corners = MatOfPoint2f(Point(0.0, 0.0), Point(width.toDouble(), 0.0),
            Point(width.toDouble(), height.toDouble()), Point(0.0, height.toDouble()))
        val projected = MatOfPoint2f()
        val transform = Calib3d.findHomography(reference, camera, Calib3d.RANSAC, 3.0, inliers)
        try {
            if (transform.empty()) return null
            val mask = ByteArray(source.size)
            inliers.get(0, 0, mask)
            val confirmed = source.filterIndexed { index, _ -> mask[index].toInt() != 0 }
            val spanX = confirmed.maxOfOrNull { it.x }?.minus(confirmed.minOf { it.x }) ?: 0.0
            val spanY = confirmed.maxOfOrNull { it.y }?.minus(confirmed.minOf { it.y }) ?: 0.0
            diagnostics += "/${confirmed.size}"
            val regularMatch = confirmed.size >= 9 && confirmed.size * 5 >= source.size * 2 &&
                spanX >= width * 0.25 && spanY >= height * 0.25
            // In dark photos, most useful features can lie on the foreground (e.g. the
            // lit waterfront below the aurora). Require more inliers and wider coverage.
            val foregroundMatch = photo.id == "05-reine" && confirmed.size >= 12 &&
                confirmed.size * 10 >= source.size * 3 && spanX >= width * 0.42 && spanY >= height * 0.15
            // The snow scene has large, featureless sky and water regions. Accept a
            // lower ratio when inliers still cover a substantial area in both axes.
            val mountainMatch = photo.id == "06-paine" && confirmed.size >= 10 &&
                confirmed.size * 4 >= source.size && spanX >= width * 0.34 && spanY >= height * 0.25
            if (!regularMatch && !foregroundMatch && !mountainMatch) return null
            Core.perspectiveTransform(corners, projected, transform)
            val points = projected.toArray()
            if (points.any { !it.x.isFinite() || !it.y.isFinite() || it.x !in -15.0..(frameWidth + 15.0) ||
                    it.y !in -15.0..(frameHeight + 15.0) }) return null
            val cross = points.indices.map { index ->
                val a = points[index]
                val b = points[(index + 1) % 4]
                val c = points[(index + 2) % 4]
                (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
            }
            if (cross.any { it < 500.0 }) return null
            val edges = points.indices.map { i ->
                val next = points[(i + 1) % 4]
                hypot(points[i].x - next.x, points[i].y - next.y)
            }
            if (edges.min() < 35.0 || edges.max() > frameWidth * 0.68 ||
                abs(edges[0] - edges[2]) > max(edges[0], edges[2]) * 0.58 ||
                abs(edges[1] - edges[3]) > max(edges[1], edges[3]) * 0.58) return null
            val strongMatch = (confirmed.size >= 32 && confirmed.size * 5 >= source.size * 3 &&
                spanX >= width * 0.45 && spanY >= height * 0.45) ||
                (foregroundMatch && confirmed.size >= 20 && spanX >= width * 0.55)
            return PhotoMatch(photo.id, points.map { ImagePoint(it.x.toFloat(), it.y.toFloat()) },
                width.toFloat() / height, strongMatch)
        } finally {
            transform.release()
            projected.release()
            corners.release()
            inliers.release()
            camera.release()
            reference.release()
        }
    }

    override fun close() {
        references.forEach { it.descriptors.release() }
        rgba.release()
        gray.release()
        noMask.release()
        shadowLut.release()
        sift.clear()
        nearest.clear()
        galleryIndex.clear()
    }

    companion object {
        fun initialize() = check(OpenCVLoader.initLocal()) { "OpenCV initialization failed" }
    }
}
