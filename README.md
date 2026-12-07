<!-- markdownlint-disable MD033 -->

# The Cognitive3D SDK for Android

<!-- markdownlint-disable-next-line MD013 -->
Welcome! This SDK allows you to integrate your native Android projects with Cognitive3D, which provides analytics and insights about your project. In addition, Cognitive3D empowers you to take actions that will improve users' engagement with your experience.

**Supported Platforms:**

- Android XR (Jetpack XR)
- Meta Spatial SDK
- Android (phones, tablets, and other devices such as RealWear)

**Requirements:**

- Android Studio Narwhal (2025.1.1) or later (the SDK builds with AGP 8.11)
<!-- markdownlint-disable-next-line MD013 -->
- Compile SDK: 36 (required by the Jetpack XR `1.0.0-beta01` dependencies on Android XR)
- Minimum SDK: 29
- Kotlin 1.9+ or Java 11+

## Community support

Please join our [Discord](https://discord.gg/x38sNUdDRH) for community support.

## License

<!-- markdownlint-disable-next-line MD013 -->
Licensed under the Cognitive3D SDK Software License. See [LICENSE](LICENSE) for details.

## Quickstart

### Installation

Add the Cognitive3D SDK to your project's `build.gradle` file.
Pin an explicit version — avoid `+` dynamic versions, which can
pull a new release with different build requirements without warning:

#### Android XR (Jetpack XR)

<details>
<summary>Kotlin DSL</summary>

```kotlin
dependencies {
    implementation("com.cognitive3d:android-xr-sdk:1.4.0")
}
```

</details>

<details>
<summary>Groovy DSL</summary>

```groovy
dependencies {
    implementation 'com.cognitive3d:android-xr-sdk:1.4.0'
}
```

</details>

#### Meta Spatial SDK

<details>
<summary>Kotlin DSL</summary>

```kotlin
dependencies {
    implementation("com.cognitive3d:meta-spatial-sdk:1.4.0")
}
```

</details>

<details>
<summary>Groovy DSL</summary>

```groovy
dependencies {
    implementation 'com.cognitive3d:meta-spatial-sdk:1.4.0'
}
```

</details>

#### Android (phones, tablets, RealWear)

<details>
<summary>Kotlin DSL</summary>

```kotlin
dependencies {
    implementation("com.cognitive3d:android-sdk:1.4.0")
}
```

</details>

<details>
<summary>Groovy DSL</summary>

```groovy
dependencies {
    implementation 'com.cognitive3d:android-sdk:1.4.0'
}
```

</details>

Versions 1.0.0 to 1.0.2 of `com.cognitive3d:android-sdk` are early
Android XR builds, not this SDK. Use 1.3.0 or later.

### SDK Initialization

### Generate the Config File

We provide a Gradle task to generate a template configuration file automatically.

#### 1. Add the Gradle Task

Add the following code to your app's build file:

<details>
<summary>Kotlin DSL (build.gradle.kts)</summary>

```kotlin
tasks.register("generateCognitiveConfig") {
    group = "cognitive3d"
    description = "Generates a template cognitive3d.json file in assets"
    doLast {
        val assetsDir = File(projectDir, "src/main/assets")
        if (!assetsDir.exists()) assetsDir.mkdirs()

        val configFile = File(assetsDir, "cognitive3d.json")
        if (!configFile.exists()) {
            configFile.writeText("""
                {
                    "api_key": "YOUR_API_KEY_HERE",
                    "gateway_url": "https://data.cognitive3d.com",
                    "enable_logging": false,
                    "enable_gaze": true,
                    "gaze_snapshot_count": 256,
                    "event_snapshot_count": 256,
                    "dynamic_snapshot_count": 512,
                    "sensor_snapshot_count": 512,
                    "fixation_snapshot_count": 256,
                    "boundary_snapshot_count": 64,
                    "automatic_send_timer": 10,
                    "local_data_cache_size": 104857600,
                    "scene_settings": [
                        {
                            "name": "Default Scene",
                            "id": "YOUR_SCENE_ID_HERE",
                            "version": "YOUR_SCENE_VERSION_HERE",
                            "path": "com.example.app.MainActivity"
                        }
                    ]
                }
            """.trimIndent())
            println("Created template at: ${configFile.absolutePath}")
        } else {
            println("cognitive3d.json already exists.")
        }
    }
}
```

</details>

<details>
<summary>Groovy DSL (build.gradle)</summary>

```groovy
tasks.register("generateCognitiveConfig") {
    group = "cognitive3d"
    description = "Generates a template cognitive3d.json file in assets"
    doLast {
        def assetsDir = new File(projectDir, "src/main/assets")
        if (!assetsDir.exists()) assetsDir.mkdirs()

        def configFile = new File(assetsDir, "cognitive3d.json")
        if (!configFile.exists()) {
            configFile.text = '''{
    "api_key": "YOUR_API_KEY_HERE",
    "gateway_url": "https://data.cognitive3d.com",
    "enable_logging": false,
    "enable_gaze": true,
    "gaze_snapshot_count": 256,
    "event_snapshot_count": 256,
    "dynamic_snapshot_count": 512,
    "sensor_snapshot_count": 512,
    "fixation_snapshot_count": 256,
    "boundary_snapshot_count": 64,
    "automatic_send_timer": 10,
    "local_data_cache_size": 104857600,
    "scene_settings": [
        {
            "name": "Default Scene",
            "id": "YOUR_SCENE_ID_HERE",
            "version": "YOUR_SCENE_VERSION_HERE",
            "path": "com.example.app.MainActivity"
        }
    ]
}'''
            println "Created template at: ${configFile.absolutePath}"
        } else {
            println "cognitive3d.json already exists."
        }
    }
}
```

</details>

#### 2. Run the Task

1. Open the **Gradle** tab in Android Studio (right sidebar)
2. Navigate to **Tasks → cognitive3d → generateCognitiveConfig**
3. Double-click to run

The config file will be created at `app/src/main/assets/cognitive3d.json`.

#### 3. Configure Your Settings

Open the generated `cognitive3d.json` and update the following values:

| Field | Description |
| ----- | ----------- |
| `api_key` | Your Cognitive3D API key from the dashboard |
| `scene_settings.id` | Your scene ID from the Cognitive3D dashboard |
| `scene_settings.version` | Your scene version number |
<!-- markdownlint-disable-next-line MD013 -->
| `scene_settings.path` | Your main activity path (e.g., `com.myapp.MainActivity`) |
