# Vendored Cap'n Proto schemas

Copied unchanged from cvr-se-upload's `capnproto/` (the gateway owns them; never edit them here):

| Schema | Route | Generated Java |
|---|---|---|
| `camera_still_payload.capnp` | `POST /v0/cameraStills` | `capnp/CameraStillSerialization.java` |
| `common_payload.capnp` | (shared `Pose`) | `capnp/CommonSerialization.java` |

Vendored from cvr-se-upload `development` at `318eccf` (CognitiveVR/cvr-se-upload#334).
The contract for camera stills, with every validation rule and its error message, is
`capnproto/CAMERA_STILLS.md` in cvr-se-upload.

## The generated Java

The `.java` files are cvr-se-upload's `capnproto/build/*Serialization.java` (capnp 1.5.0,
capnpc-java v0.1.16, matching `org.capnproto:runtime:0.1.16` in `build.gradle.kts`) with one
change: the package `cvr.common.models.capnp` is rewritten to `com.cognitive3d.android.capnp`.
The schemas keep their original `$Java.package`, so they stay byte-identical to the gateway's.

To update after a schema change, copy the schema here and the generated Java over, then:

```sh
sed -i 's/cvr\.common\.models\.capnp/com.cognitive3d.android.capnp/g' \
  src/main/java/com/cognitive3d/android/capnp/{CameraStill,Common}Serialization.java
```

and copy the new conformance fixtures from `capnproto/conformance/camera-stills/` into
`src/test/resources/camera-stills/`.
