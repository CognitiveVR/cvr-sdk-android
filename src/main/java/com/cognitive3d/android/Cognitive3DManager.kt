package com.cognitive3d.android

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import java.io.File

object Cognitive3DManager {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var flushTimerJob: Job? = null
    private var config: Cognitive3DConfig? = null
    private var platformProvider: PlatformProvider? = null

    // Counts pauses and resumes, so a pause whose background work finishes after a resume
    // doesn't save a stale pause time (see pauseSession)
    private val pauseLock = Any()
    private var pauseGeneration = 0
    // Warn once per process, not per call, when Dynamic Objects are registered on a flavor without them
    @Volatile
    private var dynamicObjectsUnsupportedWarned = false

    // Channel for high-frequency sensor data - Nullable to manage lifecycle safely
    @Volatile
    private var sensorChannel: Channel<SensorPoint>? = Channel(capacity = Channel.UNLIMITED)
    private var sensorProcessorJob: Job? = null

    private data class SensorPoint(val category: String, val value: Float, val timestamp: Double)

    /**
     * Initializes global session metadata.
     */
    @JvmStatic
    fun initSession(context: Context, provider: PlatformProvider)
    {
        val appContext = context.applicationContext
        val loadedConfig = Cognitive3DConfig.fromAssets(appContext)
        if (loadedConfig == null) {
            Log.e(Util.TAG, "Cognitive3D initialization failed: cognitive3d.json not found in assets or invalid.")
            return
        }

        if (loadedConfig.sceneSettings.isEmpty()) {
            Log.e(Util.TAG, "Cognitive3D initialization failed: no scene found in cognitive3d.json.")
            return
        }
        config = loadedConfig
        platformProvider = provider
        Serialization.init(appContext, loadedConfig)
        DeviceMonitor.init(appContext)
        ExitReporter.onSessionStart(appContext, scope)
        CrashReporter.install()
        CrashReporter.sessionActive = true
        AudioRecordingManager.init(appContext, loadedConfig)
        CameraStillManager.init(appContext, loadedConfig, scope)
        startSession(appContext, provider)
    }

    /**
     * Starts the Cognitive3D session and begins recording.
     */
    @JvmStatic
    fun startSession(context: Context, provider: PlatformProvider)
    {
        Log.d(Util.TAG, "Cognitive3D Session Started")

        startSensorProcessor()
        AudioRecordingManager.start(scope)

        scope.launch {
            setInternalSessionProperties(context, provider)

            // Serialize Session Start Event
            Serialization.serializeCustomEvents("c3d.sessionStart", emptyMap())

            // Force an initial flush so the Start event and Metadata go out immediately
            Serialization.flush()

            try {
                val headProvider = provider.getHeadTrackingProvider()
                val controllerProvider = provider.getControllerTrackingProvider()
                val dynamicObjectProvider = provider.getDynamicObjectProvider()
                GazeManager.startGazeRecording(scope, headProvider, dynamicObjectProvider)
                DynamicManager.startDynamicRecording(scope, controllerProvider, dynamicObjectProvider)
                PerformanceMonitor.startMonitoring(scope)
                DeviceMonitor.start(scope)
                startFlushTimer()
            } catch (e: Exception) {
                Log.e(Util.TAG, "Failed to start recording loops", e)
            }
        }
    }

    private fun startSensorProcessor() {
        sensorProcessorJob?.cancel()
        
        // Ensure we have an active channel. If null (after endSession), create a new one.
        var channel = sensorChannel
        if (channel == null) {
            channel = Channel(capacity = Channel.UNLIMITED)
            sensorChannel = channel
        }
        
        sensorProcessorJob = scope.launch {
            // Iterate over the captured channel reference
            for (point in channel) {
                Serialization.recordSensor(point.category, point.value, point.timestamp)
            }
        }
    }

    /**
     * Pauses the Cognitive3D recording and flushes pending data.
     * Call this in your Activity's onPause().
     */
    @JvmStatic
    fun pauseSession() {
        Log.d(Util.TAG, "Cognitive3D Session Paused")
        val pause = synchronized(pauseLock) { ++pauseGeneration }

        // Stop recording loops
        GazeManager.stopGazeRecording()
        DynamicManager.stopDynamicRecording()
        PerformanceMonitor.stopMonitoring()
        DeviceMonitor.stop()
        AudioRecordingManager.stop(scope)
        stopFlushTimer()

        scope.launch {
            Serialization.serializeCustomEvents("c3d.pause", mapOf("ispaused" to true))
            // Saved after the pause event, so a session ended at this pause never ends before it.
            // Skipped if the session already resumed while this was waiting to run.
            synchronized(pauseLock) {
                if (pause == pauseGeneration) ExitReporter.onSessionPaused()
            }
            // Record current state of dynamic objects before flushing
            DynamicManager.recordFinalDynamics()
            // Flush all pending data buffers immediately
            Serialization.flush()
            CameraStillManager.flush()
        }
    }

    /**
     * Resumes Cognitive3D recording.
     * Call this in your Activity's onResume().
     */
    @JvmStatic
    fun resumeSession() {
        Log.d(Util.TAG, "Cognitive3D Session Resumed")
        synchronized(pauseLock) {
            pauseGeneration++
            ExitReporter.onSessionResumed()
        }

        val provider = platformProvider ?: return

        try {
            val headProvider = provider.getHeadTrackingProvider()
            val controllerProvider = provider.getControllerTrackingProvider()
            val dynamicObjectProvider = provider.getDynamicObjectProvider()
            GazeManager.startGazeRecording(scope, headProvider, dynamicObjectProvider)
            DynamicManager.startDynamicRecording(scope, controllerProvider, dynamicObjectProvider)
            PerformanceMonitor.startMonitoring(scope)
            DeviceMonitor.start(scope)
            AudioRecordingManager.start(scope)
            CameraStillManager.onResume(provider)
            startSensorProcessor()
            startFlushTimer()
        } catch (e: Exception) {
            Log.e(Util.TAG, "Failed to resume recording loops", e)
        }

        scope.launch {
            Serialization.serializeCustomEvents("c3d.pause", mapOf("ispaused" to false))
        }
    }

    @JvmStatic
    fun endSession()
    {
        Log.d(Util.TAG, "Cognitive3D Session Ending")

        CrashReporter.sessionActive = false
        ExitReporter.onSessionEnd()
        GazeManager.stopGazeRecording()
        DynamicManager.stopDynamicRecording()
        PerformanceMonitor.stopMonitoring()
        DeviceMonitor.stop()
        AudioRecordingManager.stop(scope)
        CameraStillManager.end()
        stopFlushTimer()

        val endTime = System.currentTimeMillis().toDouble() / 1000.0
        val sessionLength = endTime - Serialization.sessionTimestamp

        val properties = mutableMapOf<String, Any?>()
        properties["sessionlength"] = sessionLength
        properties["Reason"] = "Quit from within app"

        scope.launch {
            DynamicManager.recordFinalDynamics()
            Serialization.serializeCustomEvents("c3d.sessionEnd", properties)
            Serialization.flush()
            CameraStillManager.flush()

            sensorProcessorJob?.cancel()
            sensorProcessorJob = null
            
            // Close and nullify the channel so startSensorProcessor knows to recreate it next time
            sensorChannel?.close()
            sensorChannel = null
        }
    }

    /**
     * Starts the periodic flush timer based on the configuration.
     */
    private fun startFlushTimer() {
        val interval = config?.automaticSendTimer ?: 10
        if (interval <= 0) return

        flushTimerJob?.cancel()
        flushTimerJob = scope.launch {
            while (isActive) {
                delay(interval * 1000L)
                Serialization.flush()
            }
        }
    }

    /**
     * Stops the periodic flush timer.
     */
    private fun stopFlushTimer() {
        flushTimerJob?.cancel()
        flushTimerJob = null
    }

    /**
     * Gathers and sets hardware and application metadata for the session.
     *
     * Sends raw device signals only. Classification (device type, category,
     * family) is computed downstream by the pipeline's Device Resolution
     * Service, so no pre-classified values may be added here (C3D-1737).
     */
    private suspend fun setInternalSessionProperties(context: Context, provider: PlatformProvider)
    {
        val packageManager = context.packageManager
        val applicationInfo = context.applicationInfo
        val appName = packageManager.getApplicationLabel(applicationInfo).toString()
        val appVersion = try {
            val pInfo = packageManager.getPackageInfo(context.packageName, 0)
            pInfo.versionName ?: "Unknown"
        } catch (e: Exception) {
            "Unknown"
        }

        // App & SDK Info
        setSessionProperty("c3d.version", BuildConfig.SDK_VERSION)
        setSessionProperty("c3d.app.engine", "Android Native")
        setSessionProperty("c3d.app.version", appVersion)
        setSessionProperty("c3d.app.xrplugin", provider.getXrPluginName())
        setSessionProperty("c3d.app.inEditor", false)
        setSessionProperty("c3d.app.name", appName)

        // Device ID & raw identity signals
        // Note: c3d.device.type is intentionally not sent; the pipeline derives it.
        setSessionProperty("c3d.deviceid", Serialization.userID)
        setSessionProperty("c3d.device.model", Build.MODEL ?: "Unknown")
        setSessionProperty("c3d.device.product", Build.PRODUCT ?: "Unknown")
        setSessionProperty("c3d.device.brand", Build.BRAND ?: "Unknown")
        setSessionProperty("c3d.device.codename", Build.DEVICE ?: "Unknown")
        setSessionProperty("c3d.device.board", Build.BOARD ?: "Unknown")
        setSessionProperty("c3d.device.fingerprint", Build.FINGERPRINT ?: "Unknown")

        // OS & Hardware
        setSessionProperty("c3d.device.os.version", Build.VERSION.RELEASE ?: "Unknown")
        setSessionProperty("c3d.device.os.sdk_int", Build.VERSION.SDK_INT)
        setSessionProperty("c3d.device.cpu", Build.HARDWARE ?: "Unknown")
        setSessionProperty("c3d.device.cpu.vendor", getSocManufacturer())

        // Memory (bytes)
        setSessionProperty("c3d.device.memory", getTotalMemoryBytes(context))
        setSessionProperty(
            "c3d.device.screen.smallestWidthInDensityIndependentPixels",
            getDefaultDisplaySmallestWidthDp(context)
        )

        // GPU Info
        val gpuInfo = Util.getGpuInfo()
        if (gpuInfo.isNotEmpty()) {
            setSessionProperty("c3d.device.gpu", gpuInfo["renderer"] ?: "Unknown")
            setSessionProperty("c3d.device.gpu.vendor", gpuInfo["vendor"] ?: "Unknown")
        } else {
            setSessionProperty("c3d.device.gpu", "Unknown")
            setSessionProperty("c3d.device.gpu.vendor", "Unknown")
        }

        // XR platform feature flags (raw PackageManager system features)
        val hasSpatialApi = packageManager.hasSystemFeature("android.software.xr.api.spatial")
        val hasOpenXrApi = packageManager.hasSystemFeature("android.software.xr.api.openxr")
        setSessionProperty("c3d.device.feature.xr", hasSpatialApi || hasOpenXrApi)
        setSessionProperty("c3d.device.feature.xr.spatial", hasSpatialApi)
        setSessionProperty("c3d.device.feature.xr.openxr", hasOpenXrApi)
        setSessionProperty("c3d.device.feature.xr.input.controller",
            packageManager.hasSystemFeature("android.hardware.xr.input.controller"))
        setSessionProperty("c3d.device.feature.xr.input.hand_tracking",
            packageManager.hasSystemFeature("android.hardware.xr.input.hand_tracking"))
        setSessionProperty("c3d.device.feature.xr.input.eye_tracking",
            packageManager.hasSystemFeature("android.hardware.xr.input.eye_tracking"))
        setSessionProperty("c3d.device.feature.vr",
            packageManager.hasSystemFeature("android.hardware.vr.headtracking"))
        setSessionProperty("c3d.device.feature.leanback",
            packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK))
        setSessionProperty("c3d.device.feature.watch",
            packageManager.hasSystemFeature(PackageManager.FEATURE_WATCH))
        setSessionProperty("c3d.device.feature.automotive",
            packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE))
        setSessionProperty("c3d.device.feature.pc",
            packageManager.hasSystemFeature(PackageManager.FEATURE_PC))

        // Capabilities
        // Deprecated: duplicate of c3d.device.model under a misleading name. Kept
        // until dashboards are confirmed clear of readers (C3D-1737); do not add
        // new consumers.
        setSessionProperty("c3d.device.hmd.type", Build.MODEL ?: "Unknown")
        setSessionProperty("c3d.device.eyetracking.enabled", provider.isEyeTrackingAvailable())
        setSessionProperty("c3d.device.controllerinputs.enabled", detectControllerInputs(provider))
        setSessionProperty("c3d.app.handtracking.enabled", provider.isHandTrackingAvailable())
        if (config?.enableAudioRecording == true) {
            setSessionProperty("c3d.device.audio_tracking.enabled", AudioRecordingManager.isEnabled)
        }
        CameraStillManager.reportEnabled(provider)
    }

    /**
     * Returns the SoC manufacturer (Build.SOC_MANUFACTURER is API 31+); "Unknown" below that or when the platform reports it as unknown.
     */
    private fun getSocManufacturer(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MANUFACTURER.takeUnless { it == Build.UNKNOWN } ?: "Unknown"
        } else {
            "Unknown"
        }
    }

    /**
     * Returns total device memory in bytes, or 0 if it cannot be determined.
     */
    private fun getTotalMemoryBytes(context: Context): Long {
        return try {
            val activityManager =
                context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memoryInfo = ActivityManager.MemoryInfo()
            activityManager.getMemoryInfo(memoryInfo)
            memoryInfo.totalMem
        } catch (e: Exception) {
            0L
        }
    }

    /**
     * Returns the built-in display panel's smaller side in density-independent pixels at the
     * factory density, truncated to an integer, or 0 if it cannot be determined. Depends only
     * on the panel's current mode, not on the app's window, task, display-size setting, or
     * forced display size.
     */
    private fun getDefaultDisplaySmallestWidthDp(context: Context): Int {
        return try {
            val mode = context.getSystemService(DisplayManager::class.java)
                ?.getDisplay(Display.DEFAULT_DISPLAY)?.mode ?: return 0
            smallestWidthDp(mode.physicalWidth, mode.physicalHeight, DisplayMetrics.DENSITY_DEVICE_STABLE)
        } catch (e: Exception) {
            0
        }
    }

    /**
     * Returns true if either hand's active input device is a physical controller
     * at the time of the query (session start). Hand-tracking-only platforms
     * report false.
     */
    private suspend fun detectControllerInputs(provider: PlatformProvider): Boolean {
        return try {
            val controllerProvider = provider.getControllerTrackingProvider()
            // start() is idempotent; DynamicManager calls it again when recording
            // begins. Without it the providers haven't cached their input sources yet.
            controllerProvider.start()
            controllerProvider.getActiveControllerType(false) == ControllerType.CONTROLLER ||
                controllerProvider.getActiveControllerType(true) == ControllerType.CONTROLLER
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Sets a global property for the current session.
     *
     * @param key The property name.
     * @param value The property value.
     */
    @JvmStatic
    fun setSessionProperty(key: String, value: Any)
    {
        Serialization.setSessionProperty(key, value)
    }

    /**
     * Sets a property specific to the participant (user).
     *
     * @param key The property name (prefixed with 'c3d.participant.').
     * @param value The property value.
     */
    @JvmStatic
    fun setParticipantProperty(key: String, value: Any)
    {
        Serialization.setSessionProperty("c3d.participant.$key", value)
    }

    /**
     * Sets the full name of the participant and updates the session name.
     *
     * @param name The participant's full name.
     */
    @JvmStatic
    fun setParticipantFullName(name: String)
    {
        if (name.isEmpty())
        {
            Util.logWarning("Participant Full Name cannot be empty")
            return
        }
        setParticipantProperty("name", name)
        setSessionProperty("c3d.sessionname", name)
    }

    /**
     * Sets a unique identifier for the participant.
     *
     * @param id The participant's unique ID.
     */
    @JvmStatic
    fun setParticipantId(id: String)
    {
        if (id.isEmpty())
        {
            Util.logWarning("Participant Full Name cannot be empty")
            return
        }
        setParticipantProperty("id", id)
    }

    /**
     * Sends a custom event with optional properties to the dashboard.
     *
     * @param category The event category/name.
     * @param properties Optional key-value pairs associated with the event.
     */
    @JvmStatic
    @JvmOverloads
    fun sendCustomEvent(category: String, properties: Map<String, Any?> = emptyMap())
    {
        scope.launch {
            Serialization.serializeCustomEvents(category, properties)
        }
    }

    /**
     * Records a camera still: one JPEG from one camera at one moment, uploaded on its own.
     *
     * The SDK numbers it, strips GPS (unless `keep_still_gps`), attaches the head pose when [timeMs] is
     * within 2 s of now, and sends it. The image must be a JPEG of at most 12,451,840 bytes.
     *
     * @param jpeg The whole JPEG file. Not copied, so don't modify it afterwards.
     * @param cameraId Which camera took it. Pick one id per camera and keep it; stills are grouped by it.
     * @param properties Free-form facts about the picture (String, Number or Boolean values), at most 63:
     *   the SDK adds `c3d.source` to every still, within the gateway's 64. Keys starting "c3d." are
     *   reserved for the SDK; a still that uses one is rejected.
     * @param timeMs When the picture was taken, epoch ms (the shutter, not now, if they differ).
     * @param callback Told whether the still passed the checks and was queued for upload. Stills go out
     *   in batches per camera, after `still_batch_seconds` or when the next would pass the 48 MiB payload
     *   limit, and on pause and session end.
     */
    @JvmStatic
    @JvmOverloads
    fun recordCameraStill(
        jpeg: ByteArray,
        cameraId: String = DEFAULT_CAMERA_ID,
        properties: Map<String, Any?> = emptyMap(),
        timeMs: Long = System.currentTimeMillis(),
        callback: CameraStillCallback? = null,
    ) {
        scope.launch { callback.report(CameraStillManager.recordBytes(jpeg, cameraId, properties, timeMs)) }
    }

    /** [recordCameraStill] for a JPEG file. */
    @JvmStatic
    @JvmOverloads
    fun recordCameraStill(
        file: File,
        cameraId: String = DEFAULT_CAMERA_ID,
        properties: Map<String, Any?> = emptyMap(),
        timeMs: Long = System.currentTimeMillis(),
        callback: CameraStillCallback? = null,
    ) {
        scope.launch { callback.report(CameraStillManager.recordFile(file, cameraId, properties, timeMs)) }
    }

    /**
     * [recordCameraStill] for a JPEG behind a Uri: a MediaStore or FileProvider content Uri, such as the
     * EXTRA_OUTPUT of a MediaStore.ACTION_IMAGE_CAPTURE intent (RealWear's camera app answers it too).
     */
    @JvmStatic
    @JvmOverloads
    fun recordCameraStill(
        uri: Uri,
        cameraId: String = DEFAULT_CAMERA_ID,
        properties: Map<String, Any?> = emptyMap(),
        timeMs: Long = System.currentTimeMillis(),
        callback: CameraStillCallback? = null,
    ) {
        scope.launch { callback.report(CameraStillManager.recordUri(uri, cameraId, properties, timeMs)) }
    }

    /**
     * Takes one camera still with the device's camera and records it: the back camera on phones and
     * RealWear, the world-facing camera on Android XR, a passthrough camera on Quest 3 / 3S.
     *
     * Needs `enable_still_capture` in cognitive3d.json and the camera permissions in the app manifest
     * (CAMERA, plus horizonos.permission.HEADSET_CAMERA on Quest). Works only while the app is in the
     * foreground, and fails if the app or another one is using that camera.
     */
    @JvmStatic
    @JvmOverloads
    fun captureCameraStill(
        cameraId: String = config?.stillCameraId ?: DEFAULT_CAMERA_ID,
        properties: Map<String, Any?> = emptyMap(),
        callback: CameraStillCallback? = null,
    ) {
        scope.launch { callback.report(CameraStillManager.capture(platformProvider, cameraId, properties)) }
    }

    private const val DEFAULT_CAMERA_ID = "main"

    // Broad catch on purpose, see "Error handling" in Util.kt: an app's callback must not break the SDK
    @Suppress("TooGenericExceptionCaught")
    private fun CameraStillCallback?.report(accepted: Boolean) {
        try {
            this?.onResult(accepted)
        } catch (e: Exception) {
            Log.e(Util.TAG, "CameraStillCallback threw", e)
        }
    }

    /**
     * Records a sensor data point.
     *
     * @param category The name of the sensor (e.g. "HeartRate", "Battery").
     * @param value The numerical value to record.
     */
    @JvmStatic
    fun recordSensor(category: String, value: Float) {
        val timestamp = System.currentTimeMillis().toDouble() / 1000.0
        val channel = sensorChannel ?: return
        val result = channel.trySend(SensorPoint(category, value, timestamp))
        if (result.isFailure) {
            Log.w(Util.TAG, "Failed to send sensor data for $category: ${result.exceptionOrNull()}")
        }
    }

    /**
     * Registers a trackable object for dynamic tracking.
     */
    @JvmStatic
    fun registerDynamicObject(
        name: String,
        meshName: String,
        trackable: Any? = null,
        id: String? = null
    ) {
        // Checked per flavor via PlatformFactory, not the PlatformProvider: apps often register
        // before the session (and so the provider) exists
        if (!PlatformFactory.supportsDynamicObjects) {
            if (!dynamicObjectsUnsupportedWarned) {
                dynamicObjectsUnsupportedWarned = true
                Log.w(Util.TAG, "Dynamic Objects aren't supported by this SDK build; '$name' and any later registrations are ignored. Use android-xr-sdk or meta-spatial-sdk for immersive apps.")
            }
            return
        }

        for (obj in DynamicManager.dynamics) {
            if (obj.trackableRef != null && obj.trackableRef == trackable) {
                Log.w(Util.TAG, "Dynamic Object Already Registered: $trackable")
                return
            }
        }

        val obj = DynamicObject(
            id = id ?: "",
            name = name,
            meshName = meshName,
            trackableRef = trackable,
            isController = false
        )
        DynamicManager.registerDynamicObject(obj)
    }

    /**
     * Unregisters a previously registered dynamic trackable.
     */
    @JvmStatic
    fun unregisterDynamicObject(trackable: Any?) {
        if (trackable == null) return

        val iterator = DynamicManager.dynamics.iterator()
        while (iterator.hasNext()) {
            val obj = iterator.next()
            if (obj.trackableRef == trackable) {
                DynamicManager.unregisterDynamicObject(obj)
                break
            }
        }
    }
}
