package com.fundacionjd10.jd10cam

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.display.DisplayManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.Settings
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.PopupMenu
import android.animation.ValueAnimator
import android.view.Choreographer
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.TextView
import android.widget.Toast
import android.content.res.ColorStateList
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ExtendableBuilder
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.net.Inet4Address
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sign

@OptIn(ExperimentalCamera2Interop::class)
class MainActivity : ComponentActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var statusText: TextView
    private lateinit var resButton: Button
    private lateinit var fpsButton: Button
    private lateinit var flipButton: Button
    private lateinit var lensButton: Button
    private lateinit var wbButton: Button
    private lateinit var ndiButton: Button
    private lateinit var speedButton: Button
    private lateinit var audioButton: Button
    private lateinit var zoomRocker: ZoomRocker
    private lateinit var zoomLabel: TextView
    private lateinit var zoomPresets: List<Pair<Button, Float>>

    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var analysis: ImageAnalysis? = null

    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var resolutions: List<Size> = emptyList()
    private var fpsOptions: List<Int> = listOf(30)
    private var selectedSize: Size = Size(1920, 1080)
    private var selectedFps = 30

    /**
     * Lens modes. The camera is one logical camera whose HAL switches physical lenses with zoom
     * (each lens has its own colour processing). "Main" limits zoom to the range the main lens
     * covers, so the HAL never switches; "All" allows the full range (wide ... tele).
     */
    private data class LensMode(val label: String, val minZoom: Float, val maxZoom: Float)
    private var lensOptions: List<LensMode> = emptyList()
    private var selectedLens = LensMode("All", 0f, Float.MAX_VALUE)
    private var physicalLabels: Map<String, String> = emptyMap()
    @Volatile private var activePhysical: String? = null

    /** White balance: fixed presets avoid both the start-up "warm-up" and colour jumps. */
    private data class WhiteBalance(val label: String, val mode: Int, val lock: Boolean = false)
    private val wbOptions = listOf(
        WhiteBalance("WB Auto", CaptureRequest.CONTROL_AWB_MODE_AUTO),
        WhiteBalance("WB Lock", CaptureRequest.CONTROL_AWB_MODE_AUTO, lock = true),
        WhiteBalance("Daylight", CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT),
        WhiteBalance("Cloudy", CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT),
        WhiteBalance("Tungsten", CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT),
        WhiteBalance("Fluor.", CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT),
    )
    private var selectedWb = wbOptions[0]

    /** Zoom speed at full rocker deflection, in natural-log units per second (1.0 ≈ 2.7× per s). */
    private data class ZoomSpeed(val label: String, val logPerSecond: Float)
    private val speedOptions = listOf(
        ZoomSpeed("Slow", 0.3f), ZoomSpeed("Normal", 0.7f), ZoomSpeed("Fast", 1.4f),
    )
    private var selectedSpeed = speedOptions[1]

    // Smooth zoom state. zoomTarget is what we last asked the camera for; it is the source of
    // truth while the rocker or a preset animation is driving the zoom.
    private var zoomTarget = 1f
    private var rockerDeflection = 0f
    private var lastZoomFrameNanos = 0L
    private var zoomAnimator: ValueAnimator? = null

    /** Microphone audio into the NDI stream. Off by default. */
    private var audioEnabled = false
    private val audioStreamer = AudioStreamer(shouldSend = { ndiRunning })

    /**
     * The source label. Receivers see "MACHINE (label)": the machine part is always the device
     * model (e.g. PIXEL-10); the label defaults to the model and can be renamed ("Stage Left"),
     * so several phones of the same model stay distinct.
     */
    @Volatile private var ndiName: String = Build.MODEL
    @Volatile private var ndiRunning = false
    /** True after the user held "stop": no frames, and network changes must not restart NDI. */
    @Volatile private var userStopped = false

    // Network change handling.
    // When Wi-Fi drops, Android destroys the phone's sockets while the link is down, so receivers
    // (OBS) are left on dead connections showing the last frame until they time out (~30-70 s).
    // Recreating the sender once Wi-Fi/Ethernet is back re-announces the source and opens fresh
    // sockets, which makes receivers reconnect much sooner. Mobile data alone is ignored (no NDI
    // receivers there, and recreating on it would just mean a second restart later).
    private var senderAddresses: Set<String> = emptySet()
    private var lanLost = false
    private val evaluateNetworkRunnable = Runnable { evaluateNetwork() }
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = onNetworkEvent()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = onNetworkEvent()
        override fun onLost(network: Network) = onNetworkEvent()
    }
    private val rebindRunnable = Runnable { bindCamera() }

    // Stats, updated from the analysis thread.
    @Volatile private var framesInWindow = 0
    @Volatile private var lastFrameSize = ""
    private var windowStart = System.nanoTime()

    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val requestCamera =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera() else statusText.text = "Camera permission is required"
        }

    private val requestMic =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) setAudioEnabled(true)
            else Toast.makeText(this, "Microphone permission is needed for audio", Toast.LENGTH_LONG).show()
        }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            // A 180° flip between the two landscape orientations does not recreate the activity.
            val rotation = previewView.display?.rotation ?: return
            preview?.targetRotation = rotation
            analysis?.targetRotation = rotation
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()

        previewView = findViewById(R.id.preview)
        statusText = findViewById(R.id.status)
        resButton = findViewById(R.id.btn_res)
        fpsButton = findViewById(R.id.btn_fps)
        flipButton = findViewById(R.id.btn_flip)
        lensButton = findViewById(R.id.btn_lens)
        wbButton = findViewById(R.id.btn_wb)
        ndiButton = findViewById(R.id.btn_ndi)
        speedButton = findViewById(R.id.btn_speed)
        audioButton = findViewById(R.id.btn_audio)
        zoomRocker = findViewById(R.id.zoom_rocker)
        zoomLabel = findViewById(R.id.zoom_label)
        zoomPresets = listOf(
            findViewById<Button>(R.id.btn_zoom_1) to 1f,
            findViewById<Button>(R.id.btn_zoom_2) to 2f,
            findViewById<Button>(R.id.btn_zoom_5) to 5f,
        )

        lensFacing = prefs.getInt("lens", CameraSelector.LENS_FACING_BACK)
        selectedFps = prefs.getInt("fps", 30)
        selectedWb = wbOptions.firstOrNull { it.label == prefs.getString("wb", null) } ?: wbOptions[0]
        audioEnabled = prefs.getBoolean("audio", false)
        selectedSpeed = speedOptions.firstOrNull { it.label == prefs.getString("zoom_speed", null) } ?: speedOptions[1]

        ndiName = prefs.getString("source_name", null) ?: Build.MODEL
        acquireNetworkLocks()
        ndiRunning = NdiSender.start(ndiName)
        if (!ndiRunning) statusText.text = "Could not start NDI"
        senderAddresses = lanAddresses()
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkCallback)

        setupControls()
        getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, null)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) startCamera() else requestCamera.launch(Manifest.permission.CAMERA)

        statusText.post(statsUpdater)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onStart() {
        super.onStart()
        if (audioEnabled && hasMicPermission()) audioStreamer.start()
    }

    override fun onStop() {
        super.onStop()
        audioStreamer.stop()   // Android blocks background mic access anyway
    }

    private fun hasMicPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun setAudioEnabled(on: Boolean) {
        if (on && !hasMicPermission()) {
            requestMic.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        audioEnabled = on
        prefs.edit().putBoolean("audio", on).apply()
        if (on) {
            if (!audioStreamer.start()) Toast.makeText(this, "Could not open the microphone", Toast.LENGTH_LONG).show()
        } else {
            audioStreamer.stop()
        }
        updateButtons()
    }

    override fun onResume() {
        super.onResume()
        val autoRestart = findViewById<Button>(R.id.btn_autorestart)
        if (Settings.canDrawOverlays(this)) {
            autoRestart.visibility = View.GONE
        } else {
            autoRestart.visibility = View.VISIBLE
            autoRestart.setOnClickListener {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                )
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        statusText.removeCallbacks(statsUpdater)
        statusText.removeCallbacks(evaluateNetworkRunnable)
        statusText.removeCallbacks(rebindRunnable)
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback)
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        cameraProvider?.unbindAll()
        analysisExecutor.shutdown()
        analysisExecutor.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS)
        NdiSender.stop()
        multicastLock?.release()
        wifiLock?.release()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    /** mDNS discovery needs multicast; the low-latency Wi-Fi lock avoids power-save stalls. */
    @Suppress("DEPRECATION")
    private fun acquireNetworkLocks() {
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("jd10cam").apply {
            setReferenceCounted(false); acquire()
        }
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "jd10cam").apply {
            setReferenceCounted(false); acquire()
        }
    }

    // ---------------------------------------------------------------- Network

    private fun ipv4Of(lp: LinkProperties?): Set<String> =
        lp?.linkAddresses.orEmpty().map { it.address }.filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }.toSet()

    /** IPv4 addresses of the active network if it is Wi-Fi or Ethernet; empty otherwise. */
    private fun lanAddresses(): Set<String> {
        val cm = getSystemService(ConnectivityManager::class.java)
        val net = cm.activeNetwork ?: return emptySet()
        val caps = cm.getNetworkCapabilities(net) ?: return emptySet()
        val lan = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        return if (lan) ipv4Of(cm.getLinkProperties(net)) else emptySet()
    }

    /** Called on a binder thread. Debounced: a Wi-Fi drop and reconnect usually settles in seconds. */
    private fun onNetworkEvent() {
        runOnUiThread {
            statusText.removeCallbacks(evaluateNetworkRunnable)
            statusText.postDelayed(evaluateNetworkRunnable, 1500)
        }
    }

    private fun evaluateNetwork() {
        val now = lanAddresses()
        when {
            now.isEmpty() -> {
                if (!lanLost) Log.i("JD10Cam", "Wi-Fi/Ethernet lost; waiting for it to come back")
                lanLost = true
            }
            now != senderAddresses || lanLost -> {
                Log.i("JD10Cam", "LAN up on $now (was $senderAddresses, lost=$lanLost)")
                senderAddresses = now
                lanLost = false
                restartNdi("LAN reconnected")
            }
        }
    }

    /** Recreates the sender with the same name. Runs on the analysis thread to serialize with sends. */
    private fun restartNdi(reason: String) {
        Log.i("JD10Cam", "Restarting NDI sender: $reason")
        analysisExecutor.execute {
            if (userStopped) return@execute
            ndiRunning = false
            NdiSender.stop()
            ndiRunning = NdiSender.start(ndiName)
        }
    }

    // ---------------------------------------------------------------- Camera

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraProvider = future.get()
            bindCamera()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun selector() = CameraSelector.Builder().requireLensFacing(lensFacing).build()

    /** 16:9 YUV sizes the sensor can deliver, largest first, capped at 4K UHD. */
    private fun queryCapabilities(info: CameraInfo) {
        val c2 = Camera2CameraInfo.from(info)
        val map = c2.getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        resolutions = map?.getOutputSizes(ImageFormat.YUV_420_888).orEmpty()
            .filter { it.width * 9 == it.height * 16 && it.height in STANDARD_HEIGHTS }
            .sortedByDescending { it.width * it.height }
            .ifEmpty { listOf(Size(1920, 1080)) }

        val ranges = c2.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        fpsOptions = listOf(30, 60).filter { fps -> ranges?.any { it.upper == fps } ?: (fps == 30) }
            .ifEmpty { listOf(30) }
        if (selectedFps !in fpsOptions) selectedFps = fpsOptions.first()

        lensOptions = lensModes(info)
        val savedLens = prefs.getString("lens_$lensFacing", null)
        // Default to the main lens: no lens switching means no colour/framing jumps while zooming.
        selectedLens = lensOptions.firstOrNull { it.label == savedLens } ?: lensOptions.first()

        val saved = prefs.getString("res_$lensFacing", null)
        // Default to 720p: far lighter on Wi-Fi (full-bandwidth NDI is ~4x the bitrate at 1080p, ~16x at 4K).
        selectedSize = resolutions.firstOrNull { it.toString() == saved }
            ?: resolutions.firstOrNull { it.height == 720 }
            ?: resolutions.last()
    }

    /**
     * Works out the zoom range served by the main lens. Each physical lens's field of view is
     * proportional to sensorWidth / focalLength; the logical camera reports the main lens's focal
     * length. The HAL hands over to the tele lens at roughly tele-FOV / main-FOV.
     */
    private fun lensModes(info: CameraInfo): List<LensMode> {
        val zoom = info.zoomState.value
        val minZ = zoom?.minZoomRatio ?: 1f
        val maxZ = zoom?.maxZoomRatio ?: 1f
        val all = LensMode("All", minZ, maxZ)
        val logical = Camera2CameraInfo.from(info)
        val mainFocal = logical.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.firstOrNull() ?: return listOf(all)
        data class Phys(val id: String, val focal: Float, val fovFactor: Float)
        val phys = info.physicalCameraInfos.mapNotNull { p ->
            val c2 = Camera2CameraInfo.from(p)
            val f = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                ?.firstOrNull() ?: return@mapNotNull null
            val w = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width
                ?: return@mapNotNull null
            Phys(c2.cameraId, f, w / f)
        }
        if (phys.size < 2) return listOf(all)
        val main = phys.minByOrNull { kotlin.math.abs(it.focal - mainFocal) }!!
        physicalLabels = phys.associate { p ->
            p.id to when {
                p == main -> "main"
                p.focal < main.focal -> "wide"
                else -> "tele"
            }
        }
        val teleSwitch = phys.filter { it.focal > main.focal }
            .minOfOrNull { main.fovFactor / it.fovFactor }
        val mainMax = teleSwitch?.let { (it * 0.95f).coerceAtMost(maxZ) } ?: maxZ
        return listOf(LensMode("Main", 1f.coerceAtLeast(minZ), mainMax), all)
    }

    private fun clampZoom(ratio: Float): Float = ratio.coerceIn(selectedLens.minZoom, selectedLens.maxZoom)

    /** Position of a zoom ratio within the current range, 0..1 on a log scale (for the rocker marker). */
    private fun zoomFraction(z: Float): Float {
        val lo = selectedLens.minZoom; val hi = selectedLens.maxZoom
        if (hi <= lo) return 0f
        return (ln(clampZoom(z) / lo) / ln(hi / lo))
    }

    private fun setZoom(ratio: Float) {
        zoomTarget = clampZoom(ratio)
        camera?.cameraControl?.setZoomRatio(zoomTarget)
    }

    /** Smoothly glides to [ratio] (log-space, eased), like a preset recall on a servo lens. */
    private fun glideZoom(ratio: Float) {
        zoomAnimator?.cancel()
        val from = ln(zoomTarget)
        val to = ln(clampZoom(ratio))
        if (abs(to - from) < 0.001f) return
        zoomAnimator = ValueAnimator.ofFloat(from, to).apply {
            duration = (350 + 500 * abs(to - from)).toLong().coerceAtMost(1500)
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { setZoom(exp(it.animatedValue as Float)) }
            start()
        }
    }

    /** Runs every display frame while the rocker is deflected. */
    private val zoomFrame = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            val d = rockerDeflection
            if (d == 0f) {
                lastZoomFrameNanos = 0L
                return
            }
            val dt = if (lastZoomFrameNanos == 0L) 1f / 60f
            else ((frameTimeNanos - lastZoomFrameNanos) / 1e9f).coerceAtMost(0.1f)
            lastZoomFrameNanos = frameTimeNanos
            // Squared response: fine, slow creeps near the centre, full speed at the ends.
            val rate = selectedSpeed.logPerSecond * sign(d) * d * d
            setZoom(zoomTarget * exp(rate * dt))
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun onRocker(d: Float) {
        val wasIdle = rockerDeflection == 0f
        rockerDeflection = d
        if (d != 0f && wasIdle) {
            zoomAnimator?.cancel()
            lastZoomFrameNanos = 0L
            Choreographer.getInstance().postFrameCallback(zoomFrame)
        }
    }

    /** Reports which physical lens the HAL is currently streaming from. */
    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            activePhysical = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
        }
    }

    private fun <T> ExtendableBuilder<T>.applyCamera2Options() {
        val ext = Camera2Interop.Extender(this)
        ext.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(selectedFps, selectedFps))
        ext.setSessionCaptureCallback(captureCallback)
    }

    /** Runtime options that do not need a rebind (white balance). */
    private fun applyCaptureOptions() {
        val cam = camera ?: return
        val options = CaptureRequestOptions.Builder()
            .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(selectedFps, selectedFps))
            .setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, selectedWb.mode)
            .setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, selectedWb.lock)
            .build()
        Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(options)
    }

    private fun bindCamera() {
        val provider = cameraProvider ?: return
        val sel = selector()
        val info = sel.filter(provider.availableCameraInfos).firstOrNull()
        if (info == null) {
            statusText.text = "No camera for this lens"
            return
        }
        queryCapabilities(info)

        val rotation = previewView.display?.rotation ?: windowManager.defaultDisplay.rotation
        val aspect = AspectRatioStrategy(
            androidx.camera.core.AspectRatio.RATIO_16_9, AspectRatioStrategy.FALLBACK_RULE_AUTO
        )

        val newPreview = Preview.Builder()
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(aspect).build())
            .setTargetRotation(rotation)
            .apply { applyCamera2Options() }
            .build()
            .also { it.surfaceProvider = previewView.surfaceProvider }

        val newAnalysis = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(aspect)
                    .setResolutionStrategy(
                        ResolutionStrategy(selectedSize, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
                    )
                    .build()
            )
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setTargetRotation(rotation)
            .apply { Camera2Interop.Extender(this).setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(selectedFps, selectedFps)) }
            .build()

        newAnalysis.setAnalyzer(analysisExecutor) { image ->
            try {
                if (ndiRunning && NdiSender.send(image, selectedFps)) {
                    framesInWindow++
                    lastFrameSize = "${image.width}×${image.height}"
                }
            } finally {
                image.close()
            }
        }

        provider.unbindAll()
        try {
            camera = provider.bindToLifecycle(this, sel, newPreview, newAnalysis)
            preview = newPreview
            analysis = newAnalysis
        } catch (e: Exception) {
            Log.e("JD10Cam", "bind failed", e)
            statusText.text = "Camera error: ${e.message}"
            return
        }
        applyCaptureOptions()
        camera?.cameraInfo?.zoomState?.value?.let { z ->
            zoomTarget = z.zoomRatio
            val clamped = clampZoom(z.zoomRatio)
            if (clamped != z.zoomRatio) setZoom(clamped)
        }
        observeZoom()
        observeCameraErrors()
        updateButtons()
    }

    /** Rebind after camera errors (e.g. another app took the camera, or the HAL hiccuped). */
    private fun observeCameraErrors() {
        val cam = camera ?: return
        cam.cameraInfo.cameraState.removeObservers(this)
        cam.cameraInfo.cameraState.observe(this) { state ->
            val error = state.error ?: return@observe
            Log.w("JD10Cam", "Camera state ${state.type}, error ${error.code}")
            if (state.type == CameraState.Type.CLOSED || error.type == CameraState.ErrorType.CRITICAL) {
                statusText.removeCallbacks(rebindRunnable)
                statusText.postDelayed(rebindRunnable, 2000)
            }
        }
    }

    // ---------------------------------------------------------------- Controls

    /** Hold-to-toggle for NDI so it can't be stopped (or started) by an accidental tap. */
    private val holdRunnable = Runnable {
        holdTriggered = true
        ndiButton.isPressed = false
        toggleNdi()
    }
    private var holdTriggered = false

    private fun toggleNdi() {
        val stop = !userStopped
        userStopped = stop
        ndiButton.isEnabled = false
        analysisExecutor.execute {
            if (stop) {
                ndiRunning = false   // the analyzer runs on this thread, so no frame is mid-send
                NdiSender.stop(sendBlack = true)
            } else {
                ndiRunning = NdiSender.start(ndiName)
            }
            runOnUiThread {
                if (!stop) senderAddresses = lanAddresses()
                ndiButton.isEnabled = true
                updateNdiButton()
            }
        }
    }

    private fun updateNdiButton() {
        val live = !userStopped
        ndiButton.text = if (live) "● LIVE — hold to stop" else "■ STOPPED — hold to start"
        ndiButton.backgroundTintList =
            ColorStateList.valueOf(if (live) 0xFFC62828.toInt() else 0xFF455A64.toInt())
        ndiButton.setTextColor(0xFFFFFFFF.toInt())
    }

    private fun showRename() {
        val input = android.widget.EditText(this).apply {
            setText(ndiName)
            setSelectAllOnFocus(true)
            isSingleLine = true
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("NDI® source name")
            .setMessage("Receivers see it as \"${NdiSender.machineName} (name)\".")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty() && name != ndiName) {
                    ndiName = name
                    prefs.edit().putString("source_name", name).apply()
                    restartNdi("renamed")
                }
            }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { hideSystemBars() }
            .show()
    }

    /** NDI SDK attribution (required by the NDI SDK license): trademark notice and link to ndi.video. */
    private fun showAbout() {
        val text = android.text.SpannableString(
            "JD10 Cam — Fundación JD10\n" +
                "Streams this device's camera as an NDI® source on the local network.\n\n" +
                "This app uses the NDI® SDK. NDI® is a registered trademark of Vizrt NDI AB.\n" +
                "Learn more about NDI®: https://ndi.video/"
        )
        android.text.util.Linkify.addLinks(text, android.text.util.Linkify.WEB_URLS)
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("About")
            .setMessage(text)
            .setPositiveButton("OK", null)
            .setOnDismissListener { hideSystemBars() }
            .show()
        dialog.findViewById<TextView>(android.R.id.message)?.movementMethod =
            android.text.method.LinkMovementMethod.getInstance()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        updateNdiButton()
        findViewById<Button>(R.id.btn_about).setOnClickListener { showAbout() }
        findViewById<Button>(R.id.btn_name).setOnClickListener { showRename() }
        ndiButton.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    holdTriggered = false
                    v.isPressed = true
                    ndiButton.text = if (userStopped) "Keep holding to start…" else "Keep holding to stop…"
                    v.postDelayed(holdRunnable, 1000)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    v.removeCallbacks(holdRunnable)
                    if (!holdTriggered) {
                        updateNdiButton()
                        if (event.actionMasked == MotionEvent.ACTION_UP) {
                            Toast.makeText(this, "Hold the button for 1 second", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            true
        }
        resButton.setOnClickListener {
            showMenu(it, resolutions, selectedSize, { sz -> "${sizeLabel(sz)}  ·  ${sz.width}×${sz.height}" }) { sz ->
                selectedSize = sz
                prefs.edit().putString("res_$lensFacing", sz.toString()).apply()
                bindCamera()
            }
        }
        fpsButton.setOnClickListener {
            showMenu(it, fpsOptions, selectedFps, { f -> "$f fps" }) { f ->
                selectedFps = f
                prefs.edit().putInt("fps", f).apply()
                bindCamera()
            }
        }
        lensButton.setOnClickListener {
            showMenu(it, lensOptions, selectedLens, { l ->
                val range = String.format("%.1f×–%.1f×", l.minZoom, l.maxZoom)
                if (l.label == "Main") "Main lens only  ($range, no lens switching)" else "All lenses  ($range)"
            }) { l ->
                selectedLens = l
                prefs.edit().putString("lens_$lensFacing", l.label).apply()
                bindCamera()
            }
        }
        wbButton.setOnClickListener {
            showMenu(it, wbOptions, selectedWb, { w -> w.label }) { w ->
                selectedWb = w
                prefs.edit().putString("wb", w.label).apply()
                applyCaptureOptions()
                updateButtons()
            }
        }
        flipButton.setOnClickListener {
            val facings = listOf(CameraSelector.LENS_FACING_BACK, CameraSelector.LENS_FACING_FRONT)
            showMenu(it, facings, lensFacing, { f -> if (f == CameraSelector.LENS_FACING_BACK) "Back camera" else "Front camera" }) { f ->
                lensFacing = f
                prefs.edit().putInt("lens", f).apply()
                bindCamera()
            }
        }
        speedButton.setOnClickListener {
            showMenu(it, speedOptions, selectedSpeed, { sp -> "Zoom speed: ${sp.label}" }) { sp ->
                selectedSpeed = sp
                prefs.edit().putString("zoom_speed", sp.label).apply()
                updateButtons()
            }
        }

        audioButton.setOnClickListener {
            showMenu(it, listOf(false, true), audioEnabled, { on -> if (on) "Audio on (microphone)" else "Audio off" }) { on ->
                setAudioEnabled(on)
            }
        }

        zoomRocker.onDeflection = ::onRocker
        zoomPresets.forEach { (button, ratio) ->
            button.setOnClickListener { glideZoom(ratio) }
        }

        // Pinch to zoom, tap to focus.
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                zoomAnimator?.cancel()
                setZoom(zoomTarget * detector.scaleFactor)
                return true
            }
        })
        val tap = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                val cam = camera ?: return false
                val point = previewView.meteringPointFactory.createPoint(e.x, e.y)
                cam.cameraControl.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                glideZoom(1f)
                return true
            }
        })
        previewView.setOnTouchListener { _, event ->
            scale.onTouchEvent(event)
            if (!scale.isInProgress) tap.onTouchEvent(event)
            true
        }
    }

    private fun observeZoom() {
        val cam = camera ?: return
        cam.cameraInfo.zoomState.removeObservers(this)
        cam.cameraInfo.zoomState.observe(this) { state ->
            // While nothing is driving the zoom, follow the camera (e.g. after a rebind).
            val driving = rockerDeflection != 0f || zoomAnimator?.isRunning == true
            if (!driving) zoomTarget = state.zoomRatio
            zoomRocker.zoomPosition = zoomFraction(state.zoomRatio)
            zoomLabel.text = String.format("%.1f×", state.zoomRatio)
            zoomPresets.forEach { (button, ratio) ->
                button.visibility =
                    if (ratio >= selectedLens.minZoom && ratio <= selectedLens.maxZoom + 0.01f) View.VISIBLE else View.GONE
            }
        }
    }

    private fun updateButtons() {
        resButton.text = "${sizeLabel(selectedSize)} ▾"
        fpsButton.text = "$selectedFps fps ▾"
        fpsButton.isEnabled = fpsOptions.size > 1
        lensButton.text = "${selectedLens.label} ▾"
        lensButton.isEnabled = lensOptions.size > 1
        wbButton.text = "${selectedWb.label} ▾"
        flipButton.text = (if (lensFacing == CameraSelector.LENS_FACING_BACK) "Back" else "Front") + " ▾"
        speedButton.text = "Zoom: ${selectedSpeed.label} ▾"
        audioButton.text = if (audioEnabled) "Audio: On ▾" else "Audio: Off ▾"
    }

    /** A pop-up list of [options] with the current one checked. */
    private fun <T> showMenu(anchor: View, options: List<T>, selected: T, label: (T) -> String, onPick: (T) -> Unit) {
        if (options.isEmpty()) return
        val popup = PopupMenu(this, anchor)
        options.forEachIndexed { i, option ->
            popup.menu.add(0, i, i, label(option)).apply {
                isCheckable = true
                isChecked = option == selected
            }
        }
        popup.menu.setGroupCheckable(0, true, true)
        popup.setOnMenuItemClickListener { item ->
            val option = options[item.itemId]
            if (option != selected) onPick(option)
            true
        }
        popup.setOnDismissListener { hideSystemBars() }
        popup.show()
    }

    private fun sizeLabel(s: Size) = when (s.height) {
        2160 -> "4K"
        1440 -> "1440p"
        1080 -> "1080p"
        720 -> "720p"
        else -> "${s.width}×${s.height}"
    }

    // ---------------------------------------------------------------- Status

    private val statsUpdater = object : Runnable {
        override fun run() {
            val now = System.nanoTime()
            val elapsed = (now - windowStart) / 1e9
            val fps = framesInWindow / elapsed
            framesInWindow = 0
            windowStart = now
            val receivers = if (ndiRunning) NdiSender.connections() else 0
            val ndiState = when {
                ndiRunning -> "NDI®: ${NdiSender.machineName} ($ndiName)"
                userStopped -> "NDI®: stopped"
                else -> "NDI®: not running"
            }
            statusText.text = buildString {
                append(ndiState)
                append("\n").append(lastFrameSize.ifEmpty { "—" })
                append(String.format("  %.1f fps", fps))
                activePhysical?.let { id -> append("  •  ").append(physicalLabels[id] ?: "lens $id") }
                append("\n").append(if (receivers == 1) "1 receiver" else "$receivers receivers")
                if (audioEnabled) append(String.format("  •  mic %.0f dB", audioStreamer.peakDb))
                wifiAddress()?.let { append("  •  ").append(it) }
            }
            statusText.postDelayed(this, 1000)
        }
    }

    private fun wifiAddress(): String? {
        val cm = getSystemService(ConnectivityManager::class.java)
        val props = cm.getLinkProperties(cm.activeNetwork) ?: return null
        return props.linkAddresses.map { it.address }.firstOrNull { it is Inet4Address }?.hostAddress
    }
}

private val STANDARD_HEIGHTS = setOf(720, 1080, 1440, 2160)
