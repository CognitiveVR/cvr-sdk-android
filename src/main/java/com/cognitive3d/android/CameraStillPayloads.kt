package com.cognitive3d.android

import com.cognitive3d.android.capnp.CameraStillSerialization.CameraStillPayload
import com.cognitive3d.android.capnp.CameraStillSerialization.ImageFormat
import org.capnproto.MessageBuilder
import org.capnproto.SerializePacked
import java.io.ByteArrayOutputStream
import java.nio.CharBuffer
import java.nio.channels.Channels
import java.nio.charset.CharacterCodingException
import kotlin.math.abs
import kotlin.math.sqrt

/*
 * Camera stills: packed Cap'n Proto `CameraStillPayload` bodies for POST /v0/cameraStills.
 *
 * Schema: src/main/capnp/camera_still_payload.capnp. Contract (every rule and its message):
 * capnproto/CAMERA_STILLS.md in cvr-se-upload. The gateway answers a payload that breaks a rule with a
 * 400 and the payload is dropped, so the rules are checked here before anything is packed, with the
 * gateway's own field paths and messages, so a log line reads the same on both sides.
 *
 * Pure JVM on purpose (no Android classes), so it is covered by the JVM unit tests.
 */

/** The fields every payload of one camera in one session shares. */
internal data class CameraStillEnvelope(
    val userId: String,
    val sessionId: String,
    val sceneId: String,
    /** The scene version number (1 or more), not its id. */
    val sceneVersion: Int,
    /** Epoch milliseconds. */
    val sessionStartMs: Long,
    val sdkVersion: String,
    /** Fixed per camera for the session; stills are grouped and looked up by it. */
    val cameraId: String,
)

/** The value of a still's free-form property. */
internal sealed interface StillPropertyValue {
    data class Str(val value: String) : StillPropertyValue
    data class Num(val value: Double) : StillPropertyValue
    data class Bool(val value: Boolean) : StillPropertyValue
}

/**
 * One JPEG from one camera at one moment. Build it with [CameraStill.fromJpeg], which reads [width]
 * and [height] from the JPEG's frame header, so they always match what the gateway checks.
 *
 * [jpeg] is not copied (a still can be 12 MB); don't modify the array after handing it over.
 */
internal class CameraStill private constructor(
    /** When the picture was taken (the shutter, not the upload), epoch ms, wall clock. */
    val timeMs: Long,
    /** Per-camera counter from 0 at session start. (cameraId, timeMs, seq) names the still. */
    val seq: Int,
    val jpeg: ByteArray,
    val width: Int,
    val height: Int,
    /** The camera's pose, in the same world space as the session's gaze. Null when not known. */
    val pose: PoseData?,
    /** Full horizontal field of view in degrees; 0 when not known. */
    val hfovDegrees: Float,
    /** Full vertical field of view in degrees; 0 when not known. */
    val vfovDegrees: Float,
    /** The coordinate frame [pose] is in, when the platform names frames; null when there is none. */
    val frameId: String?,
    /** Keys are unique by construction; insertion order is kept on the wire. */
    val properties: Map<String, StillPropertyValue>,
) {
    companion object {
        /**
         * @throws CameraStillException when [jpeg] is not a JPEG with a frame header; every other rule is
         * checked by [CameraStillPayloads.validate], with the still's index in the payload.
         */
        fun fromJpeg(
            timeMs: Long,
            seq: Int,
            jpeg: ByteArray,
            pose: PoseData? = null,
            hfovDegrees: Float = 0f,
            vfovDegrees: Float = 0f,
            frameId: String? = null,
            properties: Map<String, StillPropertyValue> = emptyMap(),
        ): CameraStill {
            val size = when (val result = readJpegFrameSize(jpeg)) {
                is JpegFrameSize.Found -> result
                is JpegFrameSize.Invalid -> throw CameraStillException("image", result.reason)
            }
            return CameraStill(
                timeMs, seq, jpeg, size.width, size.height, pose,
                hfovDegrees, vfovDegrees, frameId, LinkedHashMap(properties),
            )
        }
    }
}

/** A payload or still that the gateway would reject; [message] is `{field}: {reason}`, as the gateway's 400. */
internal class CameraStillException(val field: String, reason: String) : IllegalArgumentException("$field: $reason")

internal object CameraStillPayloads {
    const val FORMAT_VERSION = "1.0"

    const val MAX_STILLS_PER_PAYLOAD = 100
    /** 12 MiB less 128 KiB: one still travels as one 12 MiB Kafka record. */
    const val MAX_IMAGE_BYTES = 12_451_840
    /** The gateway answers a longer packed body with a 413. */
    const val MAX_BODY_BYTES = 48 * 1024 * 1024
    const val MAX_TEXT_BYTES = 256
    const val MAX_DIMENSION = 65_535
    const val MAX_PROPERTIES = 64
    const val MAX_PROPERTY_KEY_BYTES = 64
    const val MAX_PROPERTY_STR_BYTES = 1_024

    /** 2017-07-14 UTC: anything earlier is seconds sent as milliseconds, or an unset clock. */
    const val MIN_TIME_MS = 1_500_000_000_000L
    /** 2100-01-01 UTC: anything later is microseconds sent as milliseconds. */
    const val MAX_TIME_MS = 4_102_444_800_000L

    private const val UNIT_QUATERNION_TOLERANCE = 0.01

    /**
     * Room left under [MAX_BODY_BYTES] for the envelope, each still's other fields, and packing. Image
     * bytes pack about one to one (a few bytes per 2 KiB at worst).
     */
    private const val BODY_HEADROOM_BYTES = 1024 * 1024
    private const val PER_STILL_OVERHEAD_BYTES = 64 * 1024

    /** What one payload's stills may add up to by [estimatedBytes]: 47 MiB, under the 48 MiB body limit. */
    const val PAYLOAD_BUDGET_BYTES: Long = (MAX_BODY_BYTES - BODY_HEADROOM_BYTES).toLong()

    /** A still's share of a packed payload: its image plus generous room for its other fields. */
    fun estimatedBytes(still: CameraStill): Long = still.jpeg.size.toLong() + PER_STILL_OVERHEAD_BYTES

    /** The first rule the payload breaks, as the gateway would report it, or null when it would be stored. */
    fun validate(envelope: CameraStillEnvelope, stills: List<CameraStill>): CameraStillException? {
        requiredText("userId", envelope.userId)?.let { return it }
        requiredText("sessionId", envelope.sessionId)?.let { return it }
        requiredText("sceneId", envelope.sceneId)?.let { return it }
        if (envelope.sceneVersion < 1) {
            return CameraStillException("sceneVersion", "must be a version number of 1 or more")
        }
        wallClockTime("sessionStartMs", envelope.sessionStartMs)?.let { return it }
        requiredText("sdkVersion", envelope.sdkVersion)?.let { return it }
        requiredText("cameraId", envelope.cameraId)?.let { return it }

        if (stills.isEmpty()) return CameraStillException("stills", "must not be empty")
        if (stills.size > MAX_STILLS_PER_PAYLOAD) {
            return CameraStillException("stills", "${stills.size} stills, at most $MAX_STILLS_PER_PAYLOAD per payload")
        }
        val firstIndexOfSeq = HashMap<Int, Int>()
        stills.forEachIndexed { i, still ->
            validateStill("stills[$i]", still)?.let { return it }
            val earlier = firstIndexOfSeq.putIfAbsent(still.seq, i)
            if (earlier != null) {
                return CameraStillException("stills[$i].seq", "${still.seq} is listed twice in this payload (also stills[$earlier])")
            }
        }
        return null
    }

    private fun validateStill(path: String, still: CameraStill): CameraStillException? {
        wallClockTime("$path.timeMs", still.timeMs)?.let { return it }
        if (still.seq < 0) {
            return CameraStillException("$path.seq", "${still.seq.toUInt()} is over ${Int.MAX_VALUE}, the largest a Cassandra int column holds")
        }
        if (still.width !in 1..MAX_DIMENSION) {
            return CameraStillException("$path.width", "${still.width}, must be 1..$MAX_DIMENSION pixels")
        }
        if (still.height !in 1..MAX_DIMENSION) {
            return CameraStillException("$path.height", "${still.height}, must be 1..$MAX_DIMENSION pixels")
        }
        if (still.jpeg.isEmpty()) return CameraStillException("$path.image", "must not be empty")
        if (still.jpeg.size > MAX_IMAGE_BYTES) {
            return CameraStillException("$path.image", "${still.jpeg.size} bytes, over the $MAX_IMAGE_BYTES-byte limit for one still")
        }
        // Checked again here in case the array was changed after fromJpeg read it
        when (val size = readJpegFrameSize(still.jpeg)) {
            is JpegFrameSize.Invalid -> return CameraStillException("$path.image", size.reason)
            is JpegFrameSize.Found -> {
                if (size.width != still.width) return sizeMismatch("$path.width", still.width, size.width)
                if (size.height != still.height) return sizeMismatch("$path.height", still.height, size.height)
            }
        }
        still.pose?.let { pose -> validatePose("$path.pose", pose)?.let { return it } }
        fieldOfView("$path.hfovDegrees", still.hfovDegrees)?.let { return it }
        fieldOfView("$path.vfovDegrees", still.vfovDegrees)?.let { return it }
        still.frameId?.let { frameId ->
            if (frameId.isEmpty()) {
                return CameraStillException("$path.frameId", "must not be empty; leave it unset when there is none")
            }
            textWithinLimit("$path.frameId", frameId, MAX_TEXT_BYTES)?.let { return it }
        }
        if (still.properties.size > MAX_PROPERTIES) {
            return CameraStillException("$path.properties", "${still.properties.size} properties, at most $MAX_PROPERTIES per still")
        }
        still.properties.entries.forEachIndexed { i, (key, value) ->
            val propertyPath = "$path.properties[$i]"
            if (key.isEmpty()) return CameraStillException("$propertyPath.key", "must not be empty")
            textWithinLimit("$propertyPath.key", key, MAX_PROPERTY_KEY_BYTES)?.let { return it }
            when (value) {
                is StillPropertyValue.Str ->
                    textWithinLimit("$propertyPath.str", value.value, MAX_PROPERTY_STR_BYTES)?.let { return it }
                is StillPropertyValue.Num ->
                    if (!value.value.isFinite()) return CameraStillException("$propertyPath.num", "${value.value} must be finite")
                is StillPropertyValue.Bool -> Unit
            }
        }
        return null
    }

    private fun validatePose(path: String, pose: PoseData): CameraStillException? {
        val components = listOf(
            "px" to pose.px, "py" to pose.py, "pz" to pose.pz,
            "qx" to pose.rx, "qy" to pose.ry, "qz" to pose.rz, "qw" to pose.rw,
        )
        for ((name, value) in components) {
            if (!value.isFinite()) return CameraStillException("$path.$name", "$value must be finite")
        }
        val length = sqrt(
            pose.rx.toDouble() * pose.rx + pose.ry.toDouble() * pose.ry +
                pose.rz.toDouble() * pose.rz + pose.rw.toDouble() * pose.rw
        )
        if (abs(length - 1.0) > UNIT_QUATERNION_TOLERANCE) {
            return CameraStillException(
                path,
                "the rotation (qx, qy, qz, qw) has length $length, must be a unit quaternion (length 1 within $UNIT_QUATERNION_TOLERANCE)",
            )
        }
        return null
    }

    /**
     * The packed body for POST /v0/cameraStills.
     *
     * @throws CameraStillException when [validate] finds a broken rule, or the packed body is over
     * [MAX_BODY_BYTES] (use [partition] to stay under it).
     */
    fun serialize(envelope: CameraStillEnvelope, stills: List<CameraStill>): ByteArray {
        validate(envelope, stills)?.let { throw it }

        val message = MessageBuilder()
        val payload = message.initRoot(CameraStillPayload.factory)
        payload.setUserId(envelope.userId)
        payload.setSessionId(envelope.sessionId)
        payload.setSceneId(envelope.sceneId)
        payload.setSceneVersion(envelope.sceneVersion)
        payload.setFormatVersion(FORMAT_VERSION)
        payload.setSessionStartMs(envelope.sessionStartMs)
        payload.setSdkVersion(envelope.sdkVersion)
        payload.setCameraId(envelope.cameraId)

        val list = payload.initStills(stills.size)
        stills.forEachIndexed { i, still ->
            val out = list.get(i)
            out.setTimeMs(still.timeMs)
            out.setSeq(still.seq)
            out.setFormat(ImageFormat.JPEG)
            out.setWidth(still.width)
            out.setHeight(still.height)
            out.setImage(still.jpeg)
            still.pose?.let { pose ->
                val p = out.initPose()
                p.setPx(pose.px)
                p.setPy(pose.py)
                p.setPz(pose.pz)
                p.setQx(pose.rx)
                p.setQy(pose.ry)
                p.setQz(pose.rz)
                p.setQw(pose.rw)
            }
            out.setHfovDegrees(still.hfovDegrees)
            out.setVfovDegrees(still.vfovDegrees)
            still.frameId?.let { out.setFrameId(it) }
            if (still.properties.isNotEmpty()) {
                val properties = out.initProperties(still.properties.size)
                still.properties.entries.forEachIndexed { j, (key, value) ->
                    val property = properties.get(j)
                    property.setKey(key)
                    when (value) {
                        is StillPropertyValue.Str -> property.setStr(value.value)
                        is StillPropertyValue.Num -> property.setNum(value.value)
                        is StillPropertyValue.Bool -> property.setBool(value.value)
                    }
                }
            }
        }

        val body = ByteArrayOutputStream().use { out ->
            SerializePacked.writeToUnbuffered(Channels.newChannel(out), message)
            out.toByteArray()
        }
        if (body.size > MAX_BODY_BYTES) {
            throw CameraStillException("request body", "${body.size} packed bytes, over the $MAX_BODY_BYTES-byte limit")
        }
        return body
    }

    /**
     * Splits [stills] into groups that each fit one payload: at most [MAX_STILLS_PER_PAYLOAD] stills and
     * at most [PAYLOAD_BUDGET_BYTES] by [estimatedBytes]. Keeps the order; a still over [MAX_IMAGE_BYTES]
     * still gets a group of its own and is left for [validate] to reject.
     */
    fun partition(stills: List<CameraStill>): List<List<CameraStill>> {
        val budget = PAYLOAD_BUDGET_BYTES
        val groups = mutableListOf<List<CameraStill>>()
        var current = mutableListOf<CameraStill>()
        var currentBytes = 0L
        for (still in stills) {
            val cost = estimatedBytes(still)
            if (current.isNotEmpty() && (current.size == MAX_STILLS_PER_PAYLOAD || currentBytes + cost > budget)) {
                groups += current
                current = mutableListOf()
                currentBytes = 0
            }
            current += still
            currentBytes += cost
        }
        if (current.isNotEmpty()) groups += current
        return groups
    }

    private fun requiredText(field: String, value: String): CameraStillException? {
        if (value.isEmpty()) return CameraStillException(field, "must not be empty")
        return textWithinLimit(field, value, MAX_TEXT_BYTES)
    }

    private fun textWithinLimit(field: String, value: String, maxBytes: Int): CameraStillException? {
        val bytes = utf8Length(value) ?: return CameraStillException(field, "not valid UTF-8")
        if (bytes > maxBytes) return CameraStillException(field, "$bytes bytes, over the $maxBytes-byte limit")
        return null
    }

    private fun wallClockTime(field: String, ms: Long): CameraStillException? = when {
        ms < MIN_TIME_MS -> CameraStillException(
            field,
            "$ms is before 2017-07-14 UTC in epoch milliseconds (an unset field, seconds instead of milliseconds, " +
                "or a clock that is not the wall clock)",
        )
        ms > MAX_TIME_MS -> CameraStillException(field, "$ms is after 2100-01-01 UTC, so it is not a wall-clock time")
        else -> null
    }

    private fun fieldOfView(field: String, degrees: Float): CameraStillException? {
        if (!degrees.isFinite()) return CameraStillException(field, "$degrees must be finite")
        if (degrees == 0f || (degrees > 0f && degrees < 180f)) return null
        return CameraStillException(field, "$degrees, must be 0 (not known) or above 0 and below 180 degrees")
    }

    private fun sizeMismatch(field: String, sent: Int, header: Int) = CameraStillException(
        field,
        "$sent, but the JPEG frame header says $header (send the encoded size, before any EXIF orientation is applied)",
    )

    /**
     * Bytes [value] takes as UTF-8, or null when it can't be encoded (an unpaired surrogate, which
     * capnproto-java would silently write as '?').
     */
    private fun utf8Length(value: String): Int? = try {
        Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(value)).remaining()
    } catch (_: CharacterCodingException) {
        null
    }
}

internal sealed interface JpegFrameSize {
    data class Found(val width: Int, val height: Int) : JpegFrameSize
    data class Invalid(val reason: String) : JpegFrameSize
}

/**
 * The encoded size in a JPEG's frame header (SOF), as the gateway reads it: the signature FF D8 FF, then
 * marker segments up to the first SOF. Nothing past the frame header is read and nothing is decoded,
 * so EXIF orientation is not applied (the gateway wants the size before it).
 */
internal fun readJpegFrameSize(jpeg: ByteArray): JpegFrameSize {
    if (jpeg.size < 3 || u8(jpeg, 0) != 0xFF || u8(jpeg, 1) != 0xD8 || u8(jpeg, 2) != 0xFF) {
        val firstBytes = jpeg.take(12).joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
        return JpegFrameSize.Invalid("does not start like a JPEG file (FF D8 FF); its first bytes are $firstBytes")
    }
    val noFrameHeader = JpegFrameSize.Invalid(
        "no JPEG frame header (an SOF marker) before the image data, so it is not a whole JPEG file"
    )
    var i = 2
    while (true) {
        if (i >= jpeg.size || u8(jpeg, i) != 0xFF) return noFrameHeader
        while (i < jpeg.size && u8(jpeg, i) == 0xFF) i++ // fill bytes
        if (i >= jpeg.size) return noFrameHeader
        val marker = u8(jpeg, i)
        i++
        when {
            // Standalone markers: TEM and RST0..7 carry no length
            marker == 0x01 || marker in 0xD0..0xD7 -> continue
            // Start of scan or end of image: the image data began without a frame header
            marker == 0xDA || marker == 0xD9 -> return noFrameHeader
        }
        if (i + 2 > jpeg.size) return noFrameHeader
        val length = (u8(jpeg, i) shl 8) or u8(jpeg, i + 1)
        if (length < 2 || i + length > jpeg.size) return noFrameHeader
        // SOF0..SOF15, less DHT (C4), JPG (C8) and DAC (CC)
        if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
            // length(2) precision(1) height(2) width(2)
            if (length < 7) return noFrameHeader
            val height = (u8(jpeg, i + 3) shl 8) or u8(jpeg, i + 4)
            val width = (u8(jpeg, i + 5) shl 8) or u8(jpeg, i + 6)
            return JpegFrameSize.Found(width, height)
        }
        i += length
    }
}

private fun u8(bytes: ByteArray, index: Int): Int = bytes[index].toInt() and 0xFF
