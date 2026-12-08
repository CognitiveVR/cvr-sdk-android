package com.cognitive3d.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import kotlin.math.abs

/**
 * Called once with whether a camera still was accepted: it passed the checks and is queued for upload
 * (sent with its camera's next batch). Runs on a background thread.
 */
fun interface CameraStillCallback {
    fun onResult(accepted: Boolean)
}

/**
 * Camera stills: single JPEGs uploaded to POST /v0/cameraStills (see CameraStillPayloads.kt), from
 * three sources that all end in [record]:
 *
 * - the app hands the SDK a JPEG (Cognitive3DManager.recordCameraStill), on every platform;
 * - the SDK takes one itself through Camera2 (captureCameraStill), when `enable_still_capture` is set;
 * - the SDK picks up JPEGs other apps save during the session (`enable_still_storage_watch`), such as
 *   photos from RealWear's camera app.
 *
 * Accepted stills are batched per camera: a payload goes out once the oldest has waited
 * `still_batch_seconds` or the next still would take it over the gateway's 48 MiB body limit, and
 * whatever is waiting goes out on pause and at the end of the session. GPS is stripped unless `keep_still_gps` is set. A `seq` is spent only
 * on a still that passed the local checks.
 */
internal object CameraStillManager {
    private const val TAG_SOURCE = "c3d.source"
    private const val SOURCE_APP = "app"
    private const val SOURCE_CAPTURE = "sdk_capture"
    private const val SOURCE_STORAGE = "storage"
    private const val PROPERTY_ENABLED = "c3d.device.camera_stills.enabled"
    /** A still taken within this long of being recorded gets the current head pose. */
    private const val POSE_WINDOW_MS = 2_000L
    /** How often waiting batches are checked against still_batch_seconds. */
    private const val BATCH_CHECK_MS = 1_000L

    @Volatile private var appContext: Context? = null
    @Volatile private var config: Cognitive3DConfig? = null
    @Volatile private var stillsUrl = ""
    private val sequencer = StillSequencer()
    private val captureMutex = Mutex()
    private var watcher: StillStorageWatcher? = null
    // This session's c3d.device.camera_stills.enabled: whether a still was accepted, and the value last reported
    @Volatile private var stillSent = false
    private var enabledReported: Boolean? = null

    /** A checked still waiting for its batch, with the session fields it was recorded under. */
    private class QueuedStill(val envelope: CameraStillEnvelope, val still: CameraStill)
    @Volatile private var batcher = newBatcher(0)
    private var batchTimer: Job? = null

    /**
     * Permissions to ask for at startup: the still camera's (per platform) when capture is enabled, and
     * read access to images when the storage watch is. Only ones the app's manifest declares, so an app
     * that doesn't use a source never gains its access by merging the SDK.
     */
    fun getOptionalPermissions(context: Context, provider: PlatformProvider): Array<String> {
        val config = Cognitive3DConfig.fromAssets(context) ?: return emptyArray()
        val wanted = mutableListOf<String>()
        if (config.enableStillCapture && config.requestStillCameraPermission) wanted += provider.getStillCameraPermissions()
        if (config.enableStillStorageWatch && config.requestStillStoragePermission) wanted += storagePermission()
        return wanted.filter { declares(context, it) }.toTypedArray()
    }

    /** Prepares a new session: seq counters restart at 0, and the storage watch starts if enabled. */
    fun init(context: Context, config: Cognitive3DConfig, scope: CoroutineScope) {
        val appContext = context.applicationContext
        this.appContext = appContext
        this.config = config
        val baseUrl = (if (config.gatewayUrl.endsWith("/")) config.gatewayUrl else "${config.gatewayUrl}/") + "v0/"
        stillsUrl = "${baseUrl}cameraStills"
        sequencer.reset()
        resetEnabled()

        // Stills still waiting from an earlier session go out first, with that session's fields
        val leftover = batcher.takeAll()
        batcher = newBatcher(config.stillBatchSeconds * 1000L)
        batchTimer?.cancel()
        batchTimer = scope.launch {
            leftover.values.forEach { send(it) }
            // Keeps running while paused: the storage watch records stills then too
            while (isActive) {
                delay(BATCH_CHECK_MS)
                batcher.takeDue(System.currentTimeMillis()).values.forEach { send(it) }
            }
        }

        if (config.enableStillCapture) {
            val missing = PlatformManifestCheck.undeclared(appContext, Manifest.permission.CAMERA)
            if (missing) {
                Log.w(Util.TAG, "enable_still_capture is set but the app manifest does not declare CAMERA; " +
                    "captureCameraStill will not work.")
            }
        }

        stopWatching()
        if (config.enableStillStorageWatch) {
            if (!declares(appContext, storagePermission())) {
                Log.w(Util.TAG, "enable_still_storage_watch is set but the app manifest does not declare " +
                    "${storagePermission()}; photos saved by other apps will not be uploaded.")
            } else {
                watcher = StillStorageWatcher(appContext.contentResolver, scope, config.stillStoragePaths) { uri, takenMs ->
                    recordUri(uri, config.stillCameraId, emptyMap(), takenMs, SOURCE_STORAGE)
                }
                startWatchingIfGranted()
            }
        }
    }

    /**
     * On resume: start the watch if read access was granted since, catch up on missed changes, and report
     * `c3d.device.camera_stills.enabled` again in case a permission was granted while paused.
     */
    fun onResume(provider: PlatformProvider?) {
        startWatchingIfGranted()
        watcher?.scan()
        reportEnabled(provider)
    }

    /**
     * Sets `c3d.device.camera_stills.enabled` (see [cameraStillsEnabled]) when it changes; only ever from unset or
     * false to true within a session. Called with the session properties, on resume and on the first accepted still.
     */
    @Synchronized
    fun reportEnabled(provider: PlatformProvider?) {
        val context = appContext ?: return
        val config = config ?: return
        val enabled = cameraStillsEnabled(
            stillSent = stillSent,
            captureEnabled = config.enableStillCapture,
            // Without the provider (first still) the capture permission isn't known; stillSent decides then
            captureGranted = provider?.getStillCameraPermissions()?.all { isGranted(context, it) } == true,
            watchEnabled = config.enableStillStorageWatch,
            watchGranted = isGranted(context, storagePermission()),
        ) ?: return
        if (enabled == enabledReported || enabledReported == true) return
        enabledReported = enabled
        Cognitive3DManager.setSessionProperty(PROPERTY_ENABLED, enabled)
    }

    @Synchronized
    private fun resetEnabled() {
        stillSent = false
        enabledReported = null
    }

    /** End of session: stop watching storage and the batch timer. Call [flush] after it. */
    fun end() {
        stopWatching()
        batchTimer?.cancel()
        batchTimer = null
    }

    /** Sends every waiting batch now (on pause and at the end of the session). */
    suspend fun flush() {
        batcher.takeAll().values.forEach { send(it) }
    }

    /** A JPEG the app took. Its pose is the current head pose when [timeMs] is now-ish. */
    suspend fun recordBytes(jpeg: ByteArray, cameraId: String, properties: Map<String, Any?>, timeMs: Long): Boolean =
        record(jpeg, cameraId, properties, timeMs, poseFor(timeMs), SOURCE_APP)

    /** A JPEG file the app points at. */
    suspend fun recordFile(file: File, cameraId: String, properties: Map<String, Any?>, timeMs: Long): Boolean {
        val jpeg = try {
            file.readBytes()
        } catch (e: IOException) {
            Log.e(Util.TAG, "Camera still: can't read $file", e)
            return false
        }
        return record(jpeg, cameraId, properties, timeMs, poseFor(timeMs), SOURCE_APP)
    }

    /** A JPEG behind a content or file Uri (MediaStore, FileProvider, a camera intent's EXTRA_OUTPUT). */
    suspend fun recordUri(uri: Uri, cameraId: String, properties: Map<String, Any?>, timeMs: Long): Boolean =
        recordUri(uri, cameraId, properties, timeMs, SOURCE_APP)

    private suspend fun recordUri(
        uri: Uri, cameraId: String, properties: Map<String, Any?>, timeMs: Long, source: String,
    ): Boolean {
        val context = appContext ?: return notInitialized()
        val jpeg = try {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        } catch (e: IOException) {
            Log.e(Util.TAG, "Camera still: can't read $uri", e)
            null
        } catch (e: SecurityException) {
            Log.e(Util.TAG, "Camera still: no access to $uri", e)
            null
        } ?: return false
        // Storage photos come from another app, usually while this one is paused: the head pose then
        // isn't the camera's, so they go without one
        val pose = if (source == SOURCE_STORAGE) null else poseFor(timeMs)
        return record(jpeg, cameraId, properties, timeMs, pose, source)
    }

    /** Takes one still with the platform's camera and records it. False when capture is off or fails (logged). */
    suspend fun capture(provider: PlatformProvider?, cameraId: String, properties: Map<String, Any?>): Boolean {
        val context = appContext ?: return notInitialized()
        val config = config ?: return notInitialized()
        provider ?: return notInitialized()
        if (!config.enableStillCapture) {
            Util.logWarning("captureCameraStill: set enable_still_capture in cognitive3d.json to let the SDK use the camera")
            return false
        }
        val missing = provider.getStillCameraPermissions().filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            Util.logWarning("captureCameraStill: not granted $missing")
            return false
        }
        val captured = captureMutex.withLock {
            StillCameraCapture.capture(context, provider) { GazeManager.getHeadPose() }
        } ?: return false
        return record(
            captured.jpeg, cameraId, properties, captured.timeMs, captured.pose, SOURCE_CAPTURE,
            captured.hfovDegrees, captured.vfovDegrees,
        )
    }

    // Broad catch on purpose, see "Error handling" in Util.kt: never crash the app over one still
    @Suppress("TooGenericExceptionCaught")
    private suspend fun record(
        jpeg: ByteArray,
        cameraId: String,
        properties: Map<String, Any?>,
        timeMs: Long,
        pose: PoseData?,
        source: String,
        hfovDegrees: Float = 0f,
        vfovDegrees: Float = 0f,
    ): Boolean {
        val config = config ?: return notInitialized()
        try {
            val envelope = envelope(cameraId) ?: return notInitialized()
            val image = if (config.keepStillGps) jpeg else stripJpegGps(jpeg)
            val appProperties = toStillProperties(properties)
            appStillPropertiesError(appProperties)?.let { throw it }
            val stillProperties = LinkedHashMap(appProperties).apply { put(TAG_SOURCE, StillPropertyValue.Str(source)) }
            // Checked before a seq is spent on it
            val probe = CameraStill.fromJpeg(timeMs, 0, image, usableStillPose(pose), hfovDegrees, vfovDegrees, null, stillProperties)
            CameraStillPayloads.validate(envelope, listOf(probe))?.let { throw it }

            val still = CameraStill.fromJpeg(
                timeMs, sequencer.next(cameraId), image, usableStillPose(pose), hfovDegrees, vfovDegrees, null, stillProperties,
            )
            Util.logDebug("Camera still ${still.width}x${still.height} (${image.size} bytes, seq ${still.seq}, $source) queued")
            batcher.add(cameraId, QueuedStill(envelope, still), System.currentTimeMillis()).forEach { send(it) }
            if (!stillSent) {
                stillSent = true
                reportEnabled(null)
            }
            return true
        } catch (e: CameraStillException) {
            Log.e(Util.TAG, "Camera still not sent: ${e.message}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(Util.TAG, "Camera still not sent", e)
        }
        return false
    }

    /** Batches as large as one payload holds, by the same estimate [CameraStillPayloads.partition] uses. */
    private fun newBatcher(maxAgeMs: Long) = StillBatcher<QueuedStill>(
        maxAgeMs,
        CameraStillPayloads.PAYLOAD_BUDGET_BYTES,
        CameraStillPayloads.MAX_STILLS_PER_PAYLOAD,
    ) { CameraStillPayloads.estimatedBytes(it.still) }

    /** Sends one camera's batch, split into payloads that fit the gateway's limits. */
    // Broad catch on purpose, see "Error handling" in Util.kt
    @Suppress("TooGenericExceptionCaught")
    private suspend fun send(batch: List<QueuedStill>) {
        if (batch.isEmpty()) return
        val envelope = batch.first().envelope
        for (group in CameraStillPayloads.partition(batch.map { it.still })) {
            try {
                NetworkManager.sendBytes(stillsUrl, CameraStillPayloads.serialize(envelope, group))
                Util.logDebug("Sent ${group.size} camera still(s) from camera '${envelope.cameraId}', seq ${group.map { it.seq }}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(Util.TAG, "Camera stills not sent (seq ${group.map { it.seq }})", e)
            }
        }
    }

    private fun envelope(cameraId: String): CameraStillEnvelope? {
        val scene = Serialization.currentScene ?: return null
        if (Serialization.sessionID.isEmpty()) return null
        return CameraStillEnvelope(
            userId = Serialization.userID,
            sessionId = Serialization.sessionID,
            sceneId = scene.sceneId,
            sceneVersion = scene.sceneVersion.toIntOrNull() ?: 0, // 0 is rejected with the field named
            sessionStartMs = (Serialization.sessionTimestamp * 1000).toLong(),
            sdkVersion = "cognitive3d-android ${BuildConfig.SDK_VERSION}",
            cameraId = cameraId,
        )
    }

    private fun poseFor(timeMs: Long): PoseData? =
        if (abs(System.currentTimeMillis() - timeMs) <= POSE_WINDOW_MS) GazeManager.getHeadPose() else null

    @Synchronized
    private fun startWatchingIfGranted() {
        val w = watcher ?: return
        val context = appContext ?: return
        if (w.isRunning()) return
        if (ContextCompat.checkSelfPermission(context, storagePermission()) == PackageManager.PERMISSION_GRANTED) {
            w.start()
        } else {
            Util.logWarning("Storage watch for camera stills is waiting for ${storagePermission()}")
        }
    }

    @Synchronized
    private fun stopWatching() {
        watcher?.stop()
        watcher = null
    }

    private fun storagePermission(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.READ_MEDIA_IMAGES
        else Manifest.permission.READ_EXTERNAL_STORAGE

    private fun declares(context: Context, permission: String): Boolean = !PlatformManifestCheck.undeclared(context, permission)

    private fun isGranted(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun notInitialized(): Boolean {
        Util.logWarning("Camera still not sent: the Cognitive3D session has not started")
        return false
    }
}

/** Whether the app's manifest declares a permission (the SDK's own manifest declares none of these). */
internal object PlatformManifestCheck {
    // Broad catch on purpose, see "Error handling" in Util.kt
    @Suppress("TooGenericExceptionCaught")
    fun undeclared(context: Context, permission: String): Boolean = try {
        @Suppress("DEPRECATION")
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        info.requestedPermissions?.contains(permission) != true
    } catch (e: Exception) {
        true
    }
}
