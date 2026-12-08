package com.cognitive3d.android

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import androidx.core.content.ContextCompat
import com.meta.spatial.runtime.VrActivity

class MetaQuestPlatformProvider : PlatformProvider {

    private var appContext: Context? = null
    private var headTrackingProvider: MetaQuestHeadTrackingProvider? = null
    private var controllerTrackingProvider: MetaQuestControllerTrackingProvider? = null
    private var dynamicObjectProvider: MetaQuestDynamicObjectProvider? = null

    // False once destroy() runs. Tracking providers check this so the end of session
    // flush stops querying the scene after teardown (else the Spatial SDK logs a stack
    // trace per entity). @Volatile for visibility on the flush coroutine's thread.
    @Volatile
    private var sessionActive = false

    override fun initialize(activity: Activity): Boolean {
        // Cast the activity to Meta's VrActivity to get the Scene
        if (activity is VrActivity) {
            appContext = activity.applicationContext
            headTrackingProvider = MetaQuestHeadTrackingProvider(activity.scene) { sessionActive }
            controllerTrackingProvider = MetaQuestControllerTrackingProvider(activity.scene) { sessionActive }
            dynamicObjectProvider = MetaQuestDynamicObjectProvider { sessionActive }
            sessionActive = true
            return true
        }
        return false
    }

    override fun getRequiredPermissions(): Array<String> = arrayOf(
        "com.oculus.permission.HAND_TRACKING"
    )

    override fun getHeadTrackingProvider(): HeadTrackingProvider {
        return headTrackingProvider ?: throw IllegalStateException("MetaQuestPlatformProvider must be initialized before requesting tracking.")
    }

    override fun getControllerTrackingProvider(): ControllerTrackingProvider {
        return controllerTrackingProvider ?: throw IllegalStateException("MetaQuestPlatformProvider must be initialized before requesting tracking.")
    }

    override fun getDynamicObjectProvider(): DynamicObjectProvider {
        return dynamicObjectProvider ?: throw IllegalStateException("MetaQuestPlatformProvider must be initialized before requesting tracking.")
    }

    // "oculus.software.*" are the feature strings Meta documents for manifest
    // <uses-feature> declarations (eye tracking: Quest Pro only, hand tracking:
    // all current Quests). Whether Quest OS reports them via hasSystemFeature is
    // unverified on hardware. Check `adb shell pm list features` before release.
    override fun isEyeTrackingAvailable(): Boolean =
        appContext?.packageManager?.hasSystemFeature("oculus.software.eye_tracking") ?: false

    override fun isHandTrackingAvailable(): Boolean {
        val context = appContext ?: return false
        return context.packageManager.hasSystemFeature("oculus.software.handtracking") ||
            ContextCompat.checkSelfPermission(context, "com.oculus.permission.HAND_TRACKING") ==
                PackageManager.PERMISSION_GRANTED
    }

    // Passthrough Camera API (Quest 3 / 3S, Horizon OS v74+): Camera2 with both permissions
    override fun getStillCameraPermissions(): Array<String> =
        arrayOf(Manifest.permission.CAMERA, HEADSET_CAMERA_PERMISSION)

    // The passthrough cameras are the ones whose Meta vendor key camera_source is 0; take the left one
    // (position 0) when the device says, as Meta's samples do. Without the keys (an older OS), fall
    // back to the default choice.
    override fun selectStillCamera(cameraManager: CameraManager): String? {
        val passthrough = cameraManager.cameraIdList.filter { id ->
            readVendorInt(cameraManager, id, CAMERA_SOURCE_KEY) == CAMERA_SOURCE_PASSTHROUGH
        }
        return passthrough.firstOrNull { readVendorInt(cameraManager, it, CAMERA_POSITION_KEY) == CAMERA_POSITION_LEFT }
            ?: passthrough.firstOrNull()
            ?: super.selectStillCamera(cameraManager)
    }

    // Broad catch on purpose, see "Error handling" in Util.kt: vendor keys are absent or typed
    // differently on other OS versions
    @Suppress("TooGenericExceptionCaught")
    private fun readVendorInt(cameraManager: CameraManager, id: String, key: CameraCharacteristics.Key<Int>): Int? =
        try {
            cameraManager.getCameraCharacteristics(id).get(key)
        } catch (e: Exception) {
            null
        }

    override fun destroy() {
        sessionActive = false
    }

    private companion object {
        const val HEADSET_CAMERA_PERMISSION = "horizonos.permission.HEADSET_CAMERA"
        val CAMERA_SOURCE_KEY = CameraCharacteristics.Key("com.meta.extra_metadata.camera_source", Int::class.javaObjectType)
        val CAMERA_POSITION_KEY = CameraCharacteristics.Key("com.meta.extra_metadata.position", Int::class.javaObjectType)
        const val CAMERA_SOURCE_PASSTHROUGH = 0
        const val CAMERA_POSITION_LEFT = 0
    }
}
