package com.cognitive3d.android

import android.Manifest
import android.app.Activity
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager

/**
 * Abstraction layer for platform-specific XR functionality.
 * Each supported platform (Android XR, Meta Spatial) provides its own implementation.
 */
interface PlatformProvider {
    /** Initializes platform-specific resources. Returns true if successful. */
    fun initialize(activity: Activity): Boolean
    /** Returns the runtime permissions the SDK needs before it can initialize on this platform. */
    fun getRequiredPermissions(): Array<String>
    /** Returns runtime permissions that improve tracking but must not block initialization (features degrade gracefully when denied). */
    fun getOptionalPermissions(): Array<String> = emptyArray()
    /** Returns the provider responsible for head/HMD pose and gaze tracking. */
    fun getHeadTrackingProvider(): HeadTrackingProvider
    /** Returns the provider responsible for controller and hand tracking. */
    fun getControllerTrackingProvider(): ControllerTrackingProvider
    /** Returns the provider responsible for dynamic object state and hit detection. */
    fun getDynamicObjectProvider(): DynamicObjectProvider
    /** Returns the XR runtime this SDK was built against (e.g. "androidx.xr.runtime"). */
    fun getXrPluginName(): String = BuildConfig.XR_RUNTIME_PACKAGE
    /** Returns true if eye tracking is available on this device at runtime. Only valid after initialize(). */
    fun isEyeTrackingAvailable(): Boolean = false
    /** Returns true if hand tracking is available on this device at runtime. Only valid after initialize(). */
    fun isHandTrackingAvailable(): Boolean = false
    /**
     * Returns true if tracking depends on the activity passed to [initialize] (e.g. its XR session
     * or scene), so the session must end when that activity is destroyed even if others remain.
     */
    fun isBoundToHostActivity(): Boolean = true
    /**
     * Runtime permissions the SDK's own still capture (captureCameraStill) needs on this platform.
     * Requested only when the app opts in and declares them in its manifest.
     */
    fun getStillCameraPermissions(): Array<String> = arrayOf(Manifest.permission.CAMERA)
    /**
     * The Camera2 id of the camera captureCameraStill uses, or null when there is none. The default is
     * the first back-facing camera (phones, RealWear, and the world-facing camera on Android XR), then
     * the first external one.
     */
    fun selectStillCamera(cameraManager: CameraManager): String? {
        val ids = cameraManager.cameraIdList
        val facing = { id: String -> cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) }
        return ids.firstOrNull { facing(it) == CameraCharacteristics.LENS_FACING_BACK }
            ?: ids.firstOrNull { facing(it) == CameraCharacteristics.LENS_FACING_EXTERNAL }
    }
    /** Releases platform-specific resources. */
    fun destroy()
}
