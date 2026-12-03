package com.cognitive3d.android

import android.content.Context
import android.util.Log
import org.json.JSONObject

/** SDK configuration loaded from the cognitive3d.json asset file. */
data class Cognitive3DConfig(
    val apiKey: String,
    val gatewayUrl: String = "https://data.cognitive3d.com",
    val enableLogging: Boolean = true,
    val enableGaze: Boolean = true,
    val gazeSnapshotCount: Int = 256,
    val eventSnapshotCount: Int = 256,
    val dynamicSnapshotCount: Int = 512,
    val sensorSnapshotCount: Int = 512,
    val fixationSnapshotCount: Int = 256,
    val boundarySnapshotCount: Int = 64,
    val automaticSendTimer: Int = 10,
    val cacheLimit: Long = 1024 * 1024 * 100, // Default 100MB
    // Off by default for privacy; also requires RECORD_AUDIO in the app manifest
    val enableAudioRecording: Boolean = false,
    // When false the SDK never prompts for RECORD_AUDIO; the app requests it at a time of its choosing
    val requestAudioPermission: Boolean = true,
    // Camera stills. The SDK opens the camera itself (captureCameraStill) only when enabled; it also
    // needs CAMERA (and on Quest horizonos.permission.HEADSET_CAMERA) in the app manifest
    val enableStillCapture: Boolean = false,
    val requestStillCameraPermission: Boolean = true,
    // Uploads JPEGs other apps save under stillStoragePaths during the session (e.g. RealWear's camera
    // app). Needs READ_MEDIA_IMAGES (Android 13+) or READ_EXTERNAL_STORAGE in the app manifest
    val enableStillStorageWatch: Boolean = false,
    val requestStillStoragePermission: Boolean = true,
    val stillStoragePaths: List<String> = listOf("DCIM/"),
    // The cameraId stills from the SDK's capture and the storage watcher are sent with
    val stillCameraId: String = "main",
    // GPS location is stripped from stills before upload unless this is set
    val keepStillGps: Boolean = false,
    // Stills of one camera go out together once the oldest has waited this long or the next would take
    // the payload over the gateway's 48 MiB limit; also on pause and at session end. 0 sends each still
    // on its own
    val stillBatchSeconds: Int = 10,
    val sceneSettings: List<SceneSetting> = emptyList()
) {
    data class SceneSetting(
        val sceneName: String,
        val sceneId: String,
        val sceneVersion: String,
        val scenePath: String = ""
    )

    companion object {
        /** Parses cognitive3d.json from the app's assets directory. Returns null on failure. */
        fun fromAssets(context: Context): Cognitive3DConfig? {
            return try {
                val jsonString = context.assets.open("cognitive3d.json").bufferedReader().use { it.readText() }
                val json = JSONObject(jsonString)

                val scenesJson = json.optJSONArray("scene_settings")
                val scenes = mutableListOf<SceneSetting>()
                if (scenesJson != null) {
                    for (i in 0 until scenesJson.length()) {
                        val s = scenesJson.getJSONObject(i)
                        scenes.add(SceneSetting(
                            sceneName = s.optString("name"),
                            sceneId = s.getString("id"),
                            sceneVersion = s.getString("version"),
                            scenePath = s.optString("path")
                        ))
                    }
                }

                val pathsJson = json.optJSONArray("still_storage_paths")
                val stillPaths = if (pathsJson == null) listOf("DCIM/") else List(pathsJson.length()) { pathsJson.getString(it) }

                Cognitive3DConfig(
                    apiKey = json.getString("api_key"),
                    gatewayUrl = json.optString("gateway_url", "https://data.cognitive3d.com"),
                    enableLogging = json.optBoolean("enable_logging", true),
                    enableGaze = json.optBoolean("enable_gaze", true),
                    gazeSnapshotCount = json.optInt("gaze_snapshot_count", 256),
                    eventSnapshotCount = json.optInt("event_snapshot_count", 256),
                    dynamicSnapshotCount = json.optInt("dynamic_snapshot_count", 512),
                    sensorSnapshotCount = json.optInt("sensor_snapshot_count", 512),
                    fixationSnapshotCount = json.optInt("fixation_snapshot_count", 256),
                    boundarySnapshotCount = json.optInt("boundary_snapshot_count", 64),
                    automaticSendTimer = json.optInt("automatic_send_timer", 10),
                    cacheLimit = json.optLong("local_data_cache_size", 1024 * 1024 * 100),
                    enableAudioRecording = json.optBoolean("enable_audio_recording", false),
                    requestAudioPermission = json.optBoolean("request_audio_permission", true),
                    enableStillCapture = json.optBoolean("enable_still_capture", false),
                    requestStillCameraPermission = json.optBoolean("request_still_camera_permission", true),
                    enableStillStorageWatch = json.optBoolean("enable_still_storage_watch", false),
                    requestStillStoragePermission = json.optBoolean("request_still_storage_permission", true),
                    stillStoragePaths = stillPaths,
                    stillCameraId = json.optString("still_camera_id", "main"),
                    keepStillGps = json.optBoolean("keep_still_gps", false),
                    stillBatchSeconds = json.optInt("still_batch_seconds", 10),
                    sceneSettings = scenes
                )
            } catch (e: Exception) {
                Log.e(Util.TAG, "Failed to load cognitive3d.json from assets", e)
                null
            }
        }
    }
}
