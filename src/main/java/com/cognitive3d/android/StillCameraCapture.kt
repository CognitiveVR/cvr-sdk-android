package com.cognitive3d.android

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import kotlin.coroutines.resume

/** A JPEG the SDK took itself, with what the camera says about it. */
internal class CapturedStill(
    val jpeg: ByteArray,
    /** Wall clock when the capture was issued, epoch ms. */
    val timeMs: Long,
    /** The head pose when the capture was issued (the camera's pose is not tracked separately). */
    val pose: PoseData?,
    val hfovDegrees: Float,
    val vfovDegrees: Float,
)

/**
 * One-shot still capture through Camera2, without a preview on screen: opens the camera the platform
 * picks ([PlatformProvider.selectStillCamera]), runs a small hidden preview until auto exposure settles,
 * takes one JPEG and closes the camera. Works only while the app is in the foreground (Android refuses
 * the camera in the background) and fails when another client holds the camera.
 */
internal object StillCameraCapture {
    /** At most ~12 MP: keeps a JPEG well under the 12,451,840-byte limit for one still. */
    private const val MAX_PIXELS = 12_200_000L
    /** The hidden preview only drives auto exposure; anything small works. */
    private const val PREVIEW_MAX_PIXELS = 640L * 480
    private const val JPEG_QUALITY: Byte = 90
    private const val CONVERGE_TIMEOUT_MS = 1_500L
    private const val TOTAL_TIMEOUT_MS = 10_000L

    /** Null when there is no camera, it can't be opened, or the capture fails or times out (logged). */
    // Broad catch on purpose, see "Error handling" in Util.kt: Camera2 reports failures as several runtime types
    @Suppress("TooGenericExceptionCaught")
    suspend fun capture(context: Context, provider: PlatformProvider, headPose: () -> PoseData?): CapturedStill? {
        val thread = HandlerThread("Cognitive3DStillCapture").apply { start() }
        val handler = Handler(thread.looper)
        val resources = mutableListOf<AutoCloseable>()
        return try {
            withTimeoutOrNull(TOTAL_TIMEOUT_MS) {
                captureOn(context, provider, headPose, handler, resources)
            } ?: run {
                Util.logWarning("Camera still capture timed out or found no camera")
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(Util.TAG, "Camera still capture failed", e)
            null
        } finally {
            // Session, camera, readers: closed in reverse order of opening
            resources.asReversed().forEach { runCatching { it.close() } }
            thread.quitSafely()
        }
    }

    @SuppressLint("MissingPermission") // checked by the caller (CameraStillManager)
    private suspend fun captureOn(
        context: Context,
        provider: PlatformProvider,
        headPose: () -> PoseData?,
        handler: Handler,
        resources: MutableList<AutoCloseable>,
    ): CapturedStill? {
        val manager = context.getSystemService(CameraManager::class.java) ?: return null
        val cameraId = provider.selectStillCamera(manager) ?: run {
            Util.logWarning("No camera for camera stills on this device")
            return null
        }
        val characteristics = manager.getCameraCharacteristics(cameraId)
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val jpegSize = chooseStillSize(map.getOutputSizes(ImageFormat.JPEG).orEmpty().map { it.width to it.height }, MAX_PIXELS)
            ?: return null
        val previewSize = chooseStillSize(
            map.getOutputSizes(ImageFormat.YUV_420_888).orEmpty().map { it.width to it.height }, PREVIEW_MAX_PIXELS
        ) ?: return null

        val jpegReader = ImageReader.newInstance(jpegSize.first, jpegSize.second, ImageFormat.JPEG, 2).also { resources += it }
        val previewReader = ImageReader.newInstance(previewSize.first, previewSize.second, ImageFormat.YUV_420_888, 3)
            .also { resources += it }
        // Preview frames only feed auto exposure; drop each as it arrives so the camera never stalls
        previewReader.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, handler)

        val camera = openCamera(manager, cameraId, handler).also { resources += AutoCloseable { it.close() } }
        val session = createSession(camera, listOf(previewReader, jpegReader), handler)
            .also { resources += AutoCloseable { it.close() } }

        // Hidden preview until auto exposure (and focus, where there is one) settles
        val converged = CompletableDeferred<Unit>()
        val preview = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(previewReader.surface)
            set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            if (supportsContinuousPictureFocus(characteristics)) {
                set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
        }.build()
        session.setRepeatingRequest(preview, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                // LEGACY devices may not report a state; take the first frame then
                if (ae == null || ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                    ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED || ae == CaptureResult.CONTROL_AE_STATE_LOCKED
                ) {
                    converged.complete(Unit)
                }
            }
        }, handler)
        withTimeoutOrNull(CONVERGE_TIMEOUT_MS) { converged.await() } // capture anyway after the timeout

        val image = CompletableDeferred<ByteArray>()
        jpegReader.setOnImageAvailableListener({ reader ->
            reader.acquireNextImage()?.use { img ->
                val buffer = img.planes[0].buffer
                image.complete(ByteArray(buffer.remaining()).also { buffer.get(it) })
            }
        }, handler)
        val still = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(jpegReader.surface)
            set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            set(CaptureRequest.JPEG_QUALITY, JPEG_QUALITY)
            // Upright for a device in its natural orientation; the payload carries the encoded size either way
            characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION)?.let { set(CaptureRequest.JPEG_ORIENTATION, it) }
        }.build()
        val timeMs = System.currentTimeMillis()
        val pose = headPose()
        session.capture(still, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) {
                image.completeExceptionally(IllegalStateException("capture failed, reason ${failure.reason}"))
            }
        }, handler)
        val jpeg = image.await()
        session.stopRepeating()

        val (hfov, vfov) = fieldOfView(characteristics, jpeg) ?: (0f to 0f)
        return CapturedStill(jpeg, timeMs, pose, hfov, vfov)
    }

    private fun fieldOfView(characteristics: CameraCharacteristics, jpeg: ByteArray): Pair<Float, Float>? {
        val sensor = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        val focal = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
        val size = readJpegFrameSize(jpeg) as? JpegFrameSize.Found ?: return null
        return stillFieldOfView(sensor.width, sensor.height, focal, size.width, size.height)
    }

    private fun supportsContinuousPictureFocus(characteristics: CameraCharacteristics): Boolean =
        characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            ?.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true

    @SuppressLint("MissingPermission")
    private suspend fun openCamera(manager: CameraManager, id: String, handler: Handler): CameraDevice =
        suspendCancellableCoroutine { cont ->
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (cont.isActive) cont.resume(camera) else camera.close()
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cont.failIfActive("camera $id disconnected (another app may hold it)")
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cont.failIfActive("camera $id error $error")
                }
            }, handler)
        }

    private suspend fun createSession(camera: CameraDevice, readers: List<ImageReader>, handler: Handler): CameraCaptureSession =
        suspendCancellableCoroutine { cont ->
            val executor = Executor { handler.post(it) }
            val config = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                readers.map { OutputConfiguration(it.surface) },
                executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cont.isActive) cont.resume(session) else session.close()
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        session.close()
                        cont.failIfActive("camera session could not be configured")
                    }
                },
            )
            camera.createCaptureSession(config)
        }

    private fun <T> CancellableContinuation<T>.failIfActive(message: String) {
        if (isActive) resumeWith(Result.failure(IllegalStateException(message)))
    }
}
