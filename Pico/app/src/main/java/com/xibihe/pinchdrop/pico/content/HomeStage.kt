package com.xibihe.pinchdrop.pico.content

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.core.ecs.AnchorComponent
import com.pico.spatial.core.ecs.AnchorEntity
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.GaussianSplattingComponent
import com.pico.spatial.core.ecs.OpacityControllerComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.anchor.AnchorTarget
import com.pico.spatial.core.ecs.resource.GaussianSplattingResource
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.sense.world.WorldTrackingManager
import com.pico.spatial.sense.world.WorldTrackingResult
import com.pico.spatial.tracking.DataProvider
import com.pico.spatial.tracking.hand.HandJoint.Index
import com.pico.spatial.tracking.hand.HandTrackingProvider
import com.pico.spatial.tracking.hmd.HMDPose
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.content.SpatialView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

private const val TAG = "PinchDrop"
private const val PANEL = "pinchdrop-controls"
private const val SPATIAL_PERMISSION = "com.picovr.permission.SPATIAL_DATA"
private const val HAND_PERMISSION = "com.picovr.permission.HAND_TRACKING"
private const val ACTION_PREVIEW = "com.xibihe.pinchdrop.pico.ACTION_PREVIEW"
private const val ACTION_RESET = "com.xibihe.pinchdrop.pico.ACTION_RESET"
private const val READY_HINT = "把手机上的配对照片放入视野。"

private data class Scene(
    val id: String,
    val title: String,
    val photo: String,
    val model: String,
    val prop: String?,
    val shells: List<GaussianShellSpec>,
    val revealSeeds: String?,
)

private fun AssetManager.gallery(): List<Scene> {
    val json = JSONArray(open("gallery/scenes.json").bufferedReader().use { it.readText() })
    return List(json.length()) { index ->
        val item = json.getJSONObject(index)
        val model = item.getString("model")
        val prop = item.optString("prop").ifEmpty { null }
        val shellsJson = item.optJSONArray("shells")
        val shells = if (shellsJson != null && shellsJson.length() > 0) {
            List(shellsJson.length()) { sIdx ->
                val entry = shellsJson.getJSONObject(sIdx)
                GaussianShellSpec(entry.getString("path"), entry.optDouble("arrival", 0.0).toFloat())
            }
        } else {
            buildList {
                add(GaussianShellSpec(model, 0f))
                if (prop != null) add(GaussianShellSpec(prop, 0f))
            }
        }
        Scene(
            id = item.getString("id"),
            title = item.getString("title"),
            photo = item.getString("photo"),
            model = model,
            prop = prop,
            shells = shells,
            revealSeeds = item.optString("revealSeeds").ifEmpty { null },
        )
    }
}

private fun AssetManager.samplePhoto(path: String): PhotoSample {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open(path).use { BitmapFactory.decodeStream(it, null, bounds) }
    val options = BitmapFactory.Options().apply {
        inSampleSize = (minOf(bounds.outWidth, bounds.outHeight) / 256).coerceAtLeast(1)
    }
    val bitmap = checkNotNull(open(path).use { BitmapFactory.decodeStream(it, null, options) })
    try {
        val aspect = bounds.outWidth.toFloat() / bounds.outHeight.coerceAtLeast(1)
        val w = bitmap.width
        val h = bitmap.height
        return PhotoChoreography.buildSample(aspect) { u, v ->
            val px = (u * w).toInt().coerceIn(0, w - 1)
            val py = (v * h).toInt().coerceIn(0, h - 1)
            bitmap.getPixel(px, py)
        }
    } finally {
        bitmap.recycle()
    }
}

private fun Entity.transform() = checkNotNull(components[TransformComponent::class.java])
private fun uniform(value: Float) = Vector3(value, value, value)

private class StageObjects(private val root: Entity) : AutoCloseable {
    private data class ShellLayer(
        val entity: Entity,
        val opacity: OpacityControllerComponent,
        val arrival: Float,
    )

    private val particles = DynamicParticleRenderer(
        root = root,
        maxSolid = PhotoChoreography.MAX_PARTICLES,
        maxGlow = PhotoChoreography.MAX_PARTICLES,
    )
    private val world = Entity().also { root.addChild(it); it.enabled = false }
    // The shared models use +Y down and +Z into the photo.
    private val modelBasis = Entity().also { world.addChild(it); it.transform().quaternion = Quat(1f, 0f, 0f, 0f) }
    private val resources = mutableListOf<GaussianSplattingResource>()
    private val shellLayers = mutableListOf<ShellLayer>()
    private var finalPosition = Vector3(0f, 0f, 0f)
    private var worldYaw = Quat(0f, 0f, 0f, 1f)
    private var lastRevealCompleted = false
    private var placementAnchor: AnchorEntity? = null
    private var worldParent = root

    fun addShell(resource: GaussianSplattingResource, arrival: Float) {
        resources.add(resource)
        val opacity = OpacityControllerComponent(0f)
        val entity = Entity().apply {
            components.set(GaussianSplattingComponent().apply { gaussianSplattingResource = resource })
            components.set(opacity)
            enabled = false
        }
        modelBasis.addChild(entity)
        shellLayers.add(ShellLayer(entity, opacity, arrival))
    }

    fun orientWorld(head: HMDPose, releaseTarget: Vector3) {
        val forward = head.rotation.rotateVector(Vector3(0f, 0f, -1f))
        val flat = Vector3(forward.x, 0f, forward.z)
        val facing = if (flat.length() > 0.01f) flat * (1f / flat.length()) else Vector3(0f, 0f, -1f)
        val angle = atan2(-facing.x, -facing.z) * 0.5f
        worldYaw = Quat(0f, sin(angle), 0f, cos(angle))
        finalPosition = releaseTarget
        world.transform().quaternion = root.convertRotationFrom(worldYaw, null)
        lastRevealCompleted = false
    }

    suspend fun anchorPlacement(position: Vector3) {
        val context = currentCoroutineContext()
        // The native request may still create an anchor after reset. Keep its result so it can be removed.
        val result = withContext(NonCancellable) {
            WorldTrackingManager.createAnchor(position, EulerAngles(0f, 0f, 0f))
        }
        when (result) {
            is WorldTrackingResult.Error -> Log.w(TAG, "World anchor unavailable: ${result.errorMessage}")
            is WorldTrackingResult.Success -> {
                val uuid = checkNotNull(result.data) { "World anchor result contained no anchor" }.anchorUUID
                try {
                    context.ensureActive()
                    placementAnchor = AnchorEntity(AnchorTarget.createWorldAnchorTarget(uuid)).also { anchor ->
                        anchor.transform().apply {
                            this.position = root.convertPositionFrom(position, null)
                            quaternion = root.convertRotationFrom(Quat(0f, 0f, 0f, 1f), null)
                        }
                        root.addChild(anchor)
                    }
                    Log.i(TAG, "World anchor created")
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        val removal = WorldTrackingManager.removeAnchor(uuid)
                        if (removal is WorldTrackingResult.Error) {
                            Log.w(TAG, "World anchor cleanup failed: ${removal.errorMessage}")
                        }
                    }
                }
            }
        }
    }

    fun draw(
        choreography: PhotoChoreography,
        frame: ParticleFrame,
        seeds: RevealSeedCloud,
        head: HMDPose,
        now: Double,
    ) {
        val reveal = choreography.phase == PhotoChoreography.Phase.REVEAL
        if (reveal) {
            val age = now - (choreography.revealStartedAt ?: choreography.began)
            val pose = RevealEffect.computePose(age, choreography.releaseOrigin, finalPosition)
            if (!lastRevealCompleted || !world.enabled) {
                world.transform().apply {
                    position = root.convertPositionFrom(pose.worldPosition, null)
                    scaleVector = uniform(pose.worldScale)
                }
                for (layer in shellLayers) {
                    val alpha = RevealEffect.shellOpacity(pose.progress, layer.arrival)
                    val visible = alpha > 0.004f
                    if (visible) layer.opacity.opacity = alpha
                    if (layer.entity.enabled != visible) layer.entity.enabled = visible
                }
                if (pose.progress >= 1f) lastRevealCompleted = true
            }
            val anchor = placementAnchor
            if (lastRevealCompleted && anchor != null && worldParent == root) {
                root.removeChild(world)
                world.transform().apply {
                    position = Vector3(0f, 0f, 0f)
                    quaternion = worldYaw
                }
                anchor.addChild(world)
                worldParent = anchor
                Log.i(TAG, "Scene fixed to world anchor")
            }
            if (pose.progress < 1f) {
                RevealEffect.emitFrontierParticles(
                    cloud = seeds,
                    progress = pose.progress,
                    worldPosition = pose.worldPosition,
                    worldRotation = worldYaw,
                    worldScale = pose.worldScale,
                    headPosition = head.position,
                    seedOrigin = choreography.releaseOrigin,
                    outFrame = frame,
                )
            }
        } else if (world.enabled) {
            hideWorld()
        }
        if (reveal && !world.enabled) world.enabled = true
        particles.render(frame, head.rotation)
    }

    fun clear() {
        hideWorld()
        particles.hide()
        placementAnchor?.let { anchor ->
            if (worldParent == anchor) {
                anchor.removeChild(world)
                root.addChild(world)
                worldParent = root
            }
            root.removeChild(anchor)
            anchor.destroy()
            placementAnchor = null
        }
    }

    private fun hideWorld() {
        lastRevealCompleted = false
        for (layer in shellLayers) {
            layer.opacity.opacity = 0f
            if (layer.entity.enabled) layer.entity.enabled = false
        }
        if (world.enabled) world.enabled = false
    }

    override fun close() {
        clear()
        particles.close()
        for (layer in shellLayers) {
            modelBasis.removeChild(layer.entity)
            layer.entity.destroy()
        }
        shellLayers.clear()
        root.removeChild(world)
        world.destroy()
        resources.forEach { it.close() }
    }
}

private enum class Command { NONE, PREVIEW, RESET }

/**
 * Simulates the reference video's 0-2.8s sequence in front of the viewer:
 * phone held slightly down-left, right hand pinching ~20cm to the right,
 * full lock -> directional peel + screen darkening -> coherent flight -> palm gather -> release reveal.
 */
private class PreviewPickup(private val head: HMDPose, private val start: Double, aspect: Float, trackedPhone: PhotoPose?) {
    val phonePose: PhotoPose = trackedPhone ?: run {
        val center = head.position + head.rotation.rotateVector(Vector3(-0.095f, -0.095f, -0.44f))
        val right = head.rotation.rotateVector(Vector3(1f, 0f, 0f)).unitOrZero()
        val toHead = (head.position - center).unitOrZero()
        val up = cross(toHead, right).unitOrZero().let { candidate ->
            val headUp = head.rotation.rotateVector(Vector3(0f, 1f, 0f))
            if (dot(candidate, headUp) >= 0f) candidate else candidate * -1f
        }
        val normal = cross(right, up).unitOrZero().let { candidate ->
            if (dot(candidate, toHead) >= 0f) candidate else candidate * -1f
        }
        val width = PhotoChoreography.SCREEN_WIDTH_METERS
        PhotoPose(center, right, up, normal, width, width / aspect.coerceIn(0.35f, 3.0f))
    }

    fun hand(now: Double): Hand {
        val age = now - start
        val lift = smoothRange(0.45f, 1.85f, age.toFloat())
        val tip = phonePose.center + head.rotation.rotateVector(
            Vector3(0.21f + 0.045f * lift, 0.035f * lift, 0.02f + 0.02f * lift),
        )
        val palm = tip + head.rotation.rotateVector(Vector3(0.038f, -0.038f, 0.018f))
        val gap = if (age < 0.14 || age >= 2.50) 0.07f else 0.018f
        return Hand(tip, palm, head.rotation, gap)
    }
}

@Composable
fun HomeStage() {
    val context = LocalContext.current
    val assets = context.assets
    var handPermissionGranted by remember(context) {
        mutableStateOf(context.checkSelfPermission(HAND_PERMISSION) == PackageManager.PERMISSION_GRANTED)
    }
    val requestHandPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        handPermissionGranted = granted
        Log.i(TAG, "Hand tracking permission result: granted=$granted")
    }
    var cameraPermission by remember(context) {
        mutableStateOf(context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(SPATIAL_PERMISSION) == PackageManager.PERMISSION_GRANTED)
    }
    val requestCameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        cameraPermission = context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(SPATIAL_PERMISSION) == PackageManager.PERMISSION_GRANTED
        Log.i(TAG, "Photo camera permission: granted=$granted")
    }
    val scenes = remember(assets) { assets.gallery() }
    var selected by remember { mutableIntStateOf(scenes.indexOfFirst { it.id == "02-waterfall" }.coerceAtLeast(0)) }
    val scene = scenes[selected]
    val root = remember { Entity() }
    val target = remember {
        AnchorEntity(AnchorTarget.createCameraTarget()).apply {
            components[AnchorComponent::class.java]?.positionOffset = Vector3(0.64f, -0.12f, -1.25f)
        }
    }
    var mounted by remember { mutableStateOf(false) }
    var command by remember { mutableStateOf(Command.NONE) }
    var ready by remember(scene) { mutableStateOf(false) }
    var status by remember(scene) { mutableStateOf("正在加载场景…") }
    var handHint by remember(scene) { mutableStateOf<String?>(null) }
    val latestHead = remember { AtomicReference<HMDPose?>(null) }
    val pauseCamera = remember { AtomicReference(false) }
    var photoTargets by remember { mutableStateOf<List<RecognizedPhoto>>(emptyList()) }
    var cameraFailed by remember { mutableStateOf(false) }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    ACTION_PREVIEW -> command = Command.PREVIEW
                    ACTION_RESET -> command = Command.RESET
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(ACTION_PREVIEW)
            addAction(ACTION_RESET)
        }
        context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }

    LaunchedEffect(mounted, cameraPermission) {
        if (!mounted || !cameraPermission) return@LaunchedEffect
        var matcher: PhotoMatcher? = null
        var loggedTargets = emptySet<String>()
        try {
            // PICO OS 6.2 can reject a native camera session while the stage is opening or headset is idle.
            while (latestHead.get() == null) delay(40)
            delay(650)
            while (isActive) {
                try {
                    val camera = withContext(Dispatchers.Default) {
                        PhotoMatcher.initialize()
                        PhotoCamera.open(context)
                    }
                    if (matcher == null) {
                        matcher = withContext(Dispatchers.Default) {
                            PhotoMatcher(context, scenes.associate { it.id to it.photo })
                        }
                    }
                    val activeMatcher = checkNotNull(matcher)
                    Log.i(TAG, "Photo camera ready")
                    cameraFailed = false
                    while (isActive) {
                        if (pauseCamera.get()) {
                            delay(100)
                            continue
                        }
                        val pose = latestHead.get()
                        val matches = pose?.let {
                            val observedAt = SystemClock.elapsedRealtimeNanos() / 1e9
                            withContext(Dispatchers.Default) { camera.capture(activeMatcher, pose, observedAt) }
                        }.orEmpty()
                        photoTargets = matches
                        val ids = matches.map { it.sceneId }.toSet()
                        if (ids != loggedTargets) {
                            for (id in ids - loggedTargets) Log.i(TAG, "Photo match: $id true")
                            for (id in loggedTargets - ids) Log.i(TAG, "Photo match: $id false")
                            loggedTargets = ids
                        }
                        delay(60)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    photoTargets = emptyList()
                    cameraFailed = true
                    Log.w(TAG, "Photo camera unavailable, retrying in 2.5s: ${failure.message}")
                    delay(2500)
                }
            }
        } finally {
            photoTargets = emptyList()
            matcher?.close()
        }
    }

    LaunchedEffect(mounted, scene) {
        if (!mounted) return@LaunchedEffect
        val hmd = HMDTrackingProvider()
        val hands = HandTrackingProvider()
        var stage: StageObjects? = null
        var handStarted = false
        var anchorJob: Job? = null
        try {
            command = Command.NONE
            val photo = withContext(Dispatchers.IO) { assets.samplePhoto(scene.photo) }
            val revealSeeds = withContext(Dispatchers.IO) {
                scene.revealSeeds?.let { path -> assets.open(path).use(RevealSeedCloud::read) } ?: RevealSeedCloud.EMPTY
            }
            val choreography = PhotoChoreography(photo)
            val particleFrame = ParticleFrame(PhotoChoreography.MAX_PARTICLES, PhotoChoreography.MAX_PARTICLES)
            val objects = StageObjects(root)
            stage = objects
            for (shell in scene.shells) {
                objects.addShell(GaussianSplattingResource.load(shell.path), shell.arrival)
            }
            val headResult = hmd.start()
            Log.i(
                TAG,
                "Scene ready: ${scene.id}; dots=${photo.dots.size} (${photo.columns}x${photo.rows}); " +
                    "shells=${scene.shells.size}; seeds=${revealSeeds.count}; head=$headResult handPermission=$handPermissionGranted",
            )
            ready = true
            status = READY_HINT

            var previousPhase = choreography.phase
            var previousReceived = false
            var previousHandData = hands.latestData
            var latestHandTime = Double.NEGATIVE_INFINITY
            var loggedHead = false
            var loggedHand = false
            var handState = hands.state
            var handSupport = hands.supportState
            var revealFinished = false
            var preview: PreviewPickup? = null
            val sceneSwitch = PhotoSceneSwitch()
            var smoothedPose: PhotoPose? = null
            var lastPoseObservedAt = Double.NEGATIVE_INFINITY
            var lastPoseResolvedAt = Double.NEGATIVE_INFINITY
            while (isActive) {
                val now = SystemClock.elapsedRealtimeNanos() / 1e9
                val head = hmd.latestData?.hmdPose
                latestHead.set(head)
                if (handPermissionGranted && !handStarted) {
                    val result = hands.start()
                    handStarted = true
                    Log.i(TAG, "Hand tracking start: ${scene.id} $result support=${hands.supportState}")
                }
                val state = hands.state
                val support = hands.supportState
                if (state != handState || support != handSupport) {
                    handState = state
                    handSupport = support
                    Log.i(TAG, "Hand provider: ${scene.id} $state support=$support")
                }
                if (command == Command.RESET) {
                    command = Command.NONE
                    preview = null
                    revealFinished = false
                    choreography.reset()
                    smoothedPose = null
                    lastPoseObservedAt = Double.NEGATIVE_INFINITY
                    lastPoseResolvedAt = Double.NEGATIVE_INFINITY
                    sceneSwitch.observe(null, scene.id, canSwitch = false)
                    particleFrame.clear()
                    objects.clear()
                    anchorJob?.cancel()
                    pauseCamera.set(false)
                    target.enabled = true
                    status = READY_HINT
                    Log.i(TAG, "Reset cleared scene and particles: ${scene.id}")
                }
                if (head != null) {
                    if (!loggedHead) {
                        Log.i(TAG, "First headset pose: ${scene.id}")
                        loggedHead = true
                    }
                    val handData = hands.latestData
                    if (handData != previousHandData) latestHandTime = now
                    previousHandData = handData
                    val freshHandData = handData?.takeIf { now - latestHandTime < PhotoChoreography.HAND_GRACE }
                    val hand = freshHandData?.right?.let { pose ->
                        val index = pose[Index.INDEX_TIP].position
                        val thumb = pose[Index.THUMB_TIP].position
                        val palm = pose[Index.PALM]
                        Hand((index + thumb) * 0.5f, palm.position, palm.rotation, (index - thumb).length())
                    }
                    if (hand != null && !loggedHand) {
                        Log.i(TAG, "First right-hand sample: ${scene.id}")
                        loggedHand = true
                    }
                    when (command) {
                        Command.PREVIEW -> {
                            revealFinished = false
                            choreography.reset()
                            objects.clear()
                            anchorJob?.cancel()
                            val trackedPhone = photoTargets.firstOrNull { it.sceneId == scene.id }?.target?.estimatePose(now)
                            preview = PreviewPickup(head, now, photo.aspect, trackedPhone)
                            status = "正在预览 0–2 秒捏取剥离…"
                            Log.i(TAG, "Preview started: ${scene.id} trackedPhone=${trackedPhone != null}")
                        }
                        Command.NONE, Command.RESET -> Unit
                    }
                    command = Command.NONE

                    val demo = preview
                    val freshPhotos = photoTargets.filter { it.target.isFresh(now) }
                    val targetPhoto = freshPhotos.firstOrNull { it.sceneId == scene.id }?.target
                    val candidate = bestPhotoPoseForPickup(freshPhotos, hand?.tip, now, scene.id)
                    val canSwitch = demo == null &&
                        (choreography.phase != PhotoChoreography.Phase.REVEAL || revealFinished)
                    val next = sceneSwitch.observe(candidate?.first ?: freshPhotos.singleOrNull(), scene.id, canSwitch)
                    if (next != null) {
                        Log.i(TAG, "Auto scene: ${scene.id} -> $next")
                        selected = scenes.indexOfFirst { it.id == next }.takeIf { it >= 0 } ?: selected
                        break
                    }

                    val matchedActive = candidate?.takeIf { it.first.sceneId == scene.id }
                    if (matchedActive != null) {
                        val rawPose = matchedActive.second
                        val observedAt = matchedActive.first.target.observedAt
                        val prev = smoothedPose
                        if (prev == null || (rawPose.center - prev.center).length() > 0.12f) {
                            smoothedPose = rawPose
                        } else if (observedAt != lastPoseObservedAt) {
                            smoothedPose = prev.lerpTo(rawPose, 0.42f)
                        }
                        if (observedAt != lastPoseObservedAt) lastPoseResolvedAt = now
                        lastPoseObservedAt = observedAt
                    } else if (freshPhotos.any { it.sceneId != scene.id } || now - lastPoseResolvedAt > 1.25) {
                        smoothedPose = null
                    }

                    val activePose = demo?.phonePose ?: smoothedPose
                    choreography.step(
                        hand = demo?.hand(now) ?: hand,
                        headPos = head.position,
                        headRot = head.rotation,
                        now = now,
                        photoPose = activePose,
                        outFrame = particleFrame,
                    )

                    if (choreography.phase != previousPhase) {
                        status = when (choreography.phase) {
                            PhotoChoreography.Phase.READY -> READY_HINT
                            PhotoChoreography.Phase.HELD -> "正在从照片剥离光粒，保持捏住…"
                            PhotoChoreography.Phase.REVEAL -> {
                                preview = null
                                val placement = choreography.releaseTarget
                                objects.orientWorld(head, placement)
                                anchorJob = launch {
                                    try {
                                        objects.anchorPlacement(placement)
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (failure: Exception) {
                                        Log.w(TAG, "World anchor unavailable", failure)
                                    }
                                }
                                revealFinished = false
                                "正在展开…"
                            }
                        }
                        Log.i(TAG, "Phase: ${scene.id} ${choreography.phase} solid=${particleFrame.solidCount} glow=${particleFrame.glowCount}")
                    }
                    if (choreography.hasReceived && !previousReceived) {
                        status = "光粒已汇入掌心，张开手展开场景。"
                        Log.i(TAG, "Particles gathered in palm: ${scene.id}")
                    }
                    if (choreography.phase == PhotoChoreography.Phase.REVEAL && !revealFinished &&
                        now - (choreography.revealStartedAt ?: choreography.began) > PhotoChoreography.REVEAL_SECONDS) {
                        revealFinished = true
                        status = "场景已展开。"
                        Log.i(TAG, "Reveal completed: ${scene.id}")
                    }
                    pauseCamera.set(choreography.phase == PhotoChoreography.Phase.REVEAL && !revealFinished)
                    target.enabled = choreography.phase == PhotoChoreography.Phase.READY || revealFinished && choreography.phase == PhotoChoreography.Phase.REVEAL
                    previousPhase = choreography.phase
                    previousReceived = choreography.hasReceived

                    handHint = if (preview == null && choreography.phase == PhotoChoreography.Phase.READY) {
                        when {
                            !cameraPermission -> "捏取需要相机识别配对照片。"
                            cameraFailed -> "相机识别暂不可用，请重新打开应用。"
                            !handPermissionGranted || support == DataProvider.SupportState.WITHOUT_PERMISSION ->
                                "请在系统提示或应用权限中允许手部追踪。"
                            targetPhoto?.isFresh(now) != true -> "等待识别配对照片。"
                            activePose == null -> "已识别照片，请稳住手机，等待测距。"
                            hand == null -> "等待右手追踪。请放下手柄，将右手移入视野。"
                            else -> "已识别。张开右手，在照片旁隔空捏住。"
                        }
                    } else null

                    objects.draw(choreography, particleFrame, revealSeeds, head, now)
                } else if (command != Command.NONE) {
                    status = "等待头显定位，请戴上头显。"
                }
                val periodMs = if (choreography.phase == PhotoChoreography.Phase.READY || revealFinished) 22L else 11L
                val elapsedMs = ((SystemClock.elapsedRealtimeNanos() / 1e9 - now) * 1000).toLong()
                delay((periodMs - elapsedMs).coerceAtLeast(1L))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.e(TAG, "Stage failed: ${scene.id}", failure)
            status = "场景加载失败，请切换场景或重开应用。"
            ready = false
        } finally {
            anchorJob?.cancel()
            pauseCamera.set(false)
            target.enabled = true
            latestHead.set(null)
            if (handStarted) hands.stop()
            hmd.stop()
            stage?.close()
        }
    }

    SpatialView(
        initial = { content, attachments ->
            content.addEntity(root)
            content.addEntity(target)
            attachments.entity(PANEL)?.let(target::addChild)
            mounted = true
        },
        attachments = {
            AttachmentPanel(id = PANEL) {
                Column(
                    Modifier.width(440.dp)
                        .background(Color(0xF217232B), RoundedCornerShape(24.dp))
                        .padding(22.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(scene.title, color = Color.White, fontSize = 27.sp)
                    Text(status, color = Color(0xFFE6F1F4), fontSize = 19.sp)
                    handHint?.let { Text(it, color = Color(0xFF93D6E2), fontSize = 16.sp) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!cameraPermission) {
                            Button(
                                onClick = { requestCameraPermission.launch(arrayOf(Manifest.permission.CAMERA, SPATIAL_PERMISSION)) },
                                enabled = ready,
                            ) { Text("允许照片识别和测距") }
                        }
                        if (!handPermissionGranted) {
                            Button(
                                onClick = {
                                    command = Command.RESET
                                    handPermissionGranted = context.checkSelfPermission(HAND_PERMISSION) == PackageManager.PERMISSION_GRANTED
                                    if (!handPermissionGranted) requestHandPermission.launch(HAND_PERMISSION)
                                },
                                enabled = ready,
                            ) { Text("允许手部追踪") }
                        }
                        Button(onClick = { command = Command.RESET }, enabled = ready) { Text("重置") }
                    }
                }
            }
        },
    )
}
