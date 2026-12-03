package com.cognitive3d.android

import com.cognitive3d.android.capnp.CameraStillSerialization.CameraStillPayload
import com.cognitive3d.android.capnp.CameraStillSerialization.Property
import org.capnproto.SerializePacked
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.channels.Channels

/**
 * Checks the stills encoder against the gateway's conformance fixtures (cvr-se-upload
 * capnproto/conformance/camera-stills/, copied to src/test/resources/camera-stills/) and its
 * validation against the gateway's error messages for the same rules.
 */
class CameraStillPayloadsTest {

    // The values the gateway's fixtures are built from (CameraStillConformanceFixtures.java)
    private val startMs = 1_700_000_000_000L
    private val envelope = CameraStillEnvelope(
        userId = "navigator-7f3a",
        sessionId = "1700000000_navigator-7f3a",
        sceneId = "3f1d0c4e-8a2b-4f6e-9c1d-2b7a5e8f0a11",
        sceneVersion = 3,
        sessionStartMs = startMs,
        sdkVersion = "realwear-stills 1.0.0",
        cameraId = "main",
    )
    private val jpeg = resource("still.jpg")
    private val identity = PoseData(0f, 0f, 0f, 0f, 0f, 0f, 1f)

    private fun still(seq: Int = 0, timeMs: Long = startMs + 1_500, pose: PoseData? = null) =
        CameraStill.fromJpeg(timeMs, seq, jpeg, pose = pose)

    // --- Decoder check: what we write decodes to what the gateway's fixtures hold ---

    @Test
    fun minimalMatchesFixture() {
        assertEquals(
            render(resource("valid-minimal.bin")),
            render(CameraStillPayloads.serialize(envelope, listOf(still()))),
        )
    }

    @Test
    fun fullMatchesFixture() {
        val first = CameraStill.fromJpeg(
            timeMs = startMs + 61_250,
            seq = 41,
            jpeg = jpeg,
            pose = PoseData(1.5f, 1.6f, -2.25f, 0f, 0.38268343f, 0f, 0.9238795f),
            hfovDegrees = 64.5f,
            vfovDegrees = 39.75f,
            frameId = "world",
            properties = linkedMapOf(
                "aisle" to StillPropertyValue.Str("A12"),
                "shelfHeightM" to StillPropertyValue.Num(1.75),
                "userTriggered" to StillPropertyValue.Bool(true),
                "note" to StillPropertyValue.Str(""),
            ),
        )
        val second = still(seq = 42, timeMs = startMs + 61_250)
        assertEquals(
            render(resource("valid-full.bin")),
            render(CameraStillPayloads.serialize(envelope, listOf(first, second))),
        )
    }

    @Test
    fun positionOnlyPoseMatchesFixture() {
        // The fixture leaves the rotation unwritten; qw reads as its default 1
        val pose = PoseData(1f, 2f, 3f, 0f, 0f, 0f, 1f)
        assertEquals(
            render(resource("valid-position-only-pose.bin")),
            render(CameraStillPayloads.serialize(envelope, listOf(still(pose = pose)))),
        )
    }

    // --- The JPEG frame header ---

    @Test
    fun readsSizeOfFixtureJpeg() {
        assertEquals(JpegFrameSize.Found(width = 8, height = 6), readJpegFrameSize(jpeg))
    }

    @Test
    fun skipsSegmentsAndFillBytesBeforeProgressiveFrameHeader() {
        val bytes = bytes(
            0xFF, 0xD8,
            0xFF, 0xE1, 0x00, 0x04, 0xAB, 0xCD, // APP1 (EXIF), 2 bytes of payload
            0xFF, 0xFF, // fill byte before the next marker
            0xFF, 0xC2, 0x00, 0x0B, 0x08, 0x00, 0x10, 0x00, 0x20, 0x01, 0x01, 0x11, 0x00, // SOF2, 32 x 16
        )
        assertEquals(JpegFrameSize.Found(width = 32, height = 16), readJpegFrameSize(bytes))
    }

    @Test
    fun skipsHuffmanTableMarkerThatLooksLikeFrameHeader() {
        val bytes = bytes(
            0xFF, 0xD8,
            0xFF, 0xC4, 0x00, 0x07, 0x00, 0x00, 0x00, 0x00, 0x00, // DHT (C4), not a frame header
            0xFF, 0xC0, 0x00, 0x0B, 0x08, 0x00, 0x02, 0x00, 0x03, 0x01, 0x01, 0x11, 0x00, // SOF0, 3 x 2
        )
        assertEquals(JpegFrameSize.Found(width = 3, height = 2), readJpegFrameSize(bytes))
    }

    @Test
    fun rejectsPng() {
        val png = bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D, 0x49, 0x48)
        val e = assertThrows(CameraStillException::class.java) { CameraStill.fromJpeg(startMs, 0, png) }
        assertEquals(
            "image: does not start like a JPEG file (FF D8 FF); its first bytes are 89 50 4E 47 0D 0A 1A 0A 00 00 00 0D",
            e.message,
        )
    }

    @Test
    fun rejectsJpegWithoutFrameHeader() {
        val e = assertThrows(CameraStillException::class.java) {
            CameraStill.fromJpeg(startMs, 0, bytes(0xFF, 0xD8, 0xFF, 0xD9))
        }
        assertEquals(
            "image: no JPEG frame header (an SOF marker) before the image data, so it is not a whole JPEG file",
            e.message,
        )
    }

    @Test
    fun rejectsTruncatedJpeg() {
        val truncated = jpeg.copyOf(0xA4) // cut inside the SOF0 segment
        assertEquals(
            JpegFrameSize.Invalid("no JPEG frame header (an SOF marker) before the image data, so it is not a whole JPEG file"),
            readJpegFrameSize(truncated),
        )
    }

    // --- Validation: the gateway's messages for the same rules ---

    @Test
    fun validPayloadPasses() {
        assertNull(CameraStillPayloads.validate(envelope, listOf(still())))
    }

    @Test
    fun rejectsEmptyCameraId() {
        assertRejected("cameraId: must not be empty", envelope.copy(cameraId = ""))
    }

    @Test
    fun rejectsLongCameraId() {
        assertRejected("cameraId: 257 bytes, over the 256-byte limit", envelope.copy(cameraId = "c".repeat(257)))
    }

    @Test
    fun rejectsInvalidUtf8() {
        assertRejected("cameraId: not valid UTF-8", envelope.copy(cameraId = "cam\uD800"))
    }

    @Test
    fun rejectsSceneVersionZero() {
        assertRejected("sceneVersion: must be a version number of 1 or more", envelope.copy(sceneVersion = 0))
    }

    @Test
    fun rejectsSessionStartInSeconds() {
        assertRejected(
            "sessionStartMs: 1700000000 is before 2017-07-14 UTC in epoch milliseconds (an unset field, seconds instead of " +
                "milliseconds, or a clock that is not the wall clock)",
            envelope.copy(sessionStartMs = startMs / 1000),
        )
    }

    @Test
    fun rejectsNoStills() {
        assertRejected("stills: must not be empty", stills = emptyList())
    }

    @Test
    fun rejectsTooManyStills() {
        assertRejected("stills: 101 stills, at most 100 per payload", stills = List(101) { still(seq = it) })
    }

    @Test
    fun rejectsTimeInMicroseconds() {
        assertRejected(
            "stills[0].timeMs: 1700000001500000 is after 2100-01-01 UTC, so it is not a wall-clock time",
            stills = listOf(still(timeMs = (startMs + 1_500) * 1000)),
        )
    }

    @Test
    fun rejectsNegativeSeq() {
        assertRejected(
            "stills[0].seq: 4294967295 is over 2147483647, the largest a Cassandra int column holds",
            stills = listOf(still(seq = -1)),
        )
    }

    @Test
    fun rejectsDuplicateSeq() {
        assertRejected(
            "stills[1].seq: 7 is listed twice in this payload (also stills[0])",
            stills = listOf(still(seq = 7, timeMs = startMs + 1_000), still(seq = 7, timeMs = startMs + 2_000)),
        )
    }

    @Test
    fun rejectsImageOverLimit() {
        val big = jpeg.copyOf(CameraStillPayloads.MAX_IMAGE_BYTES + 1)
        assertRejected(
            "stills[0].image: 12451841 bytes, over the 12451840-byte limit for one still",
            stills = listOf(CameraStill.fromJpeg(startMs, 0, big)),
        )
    }

    @Test
    fun rejectsNonFinitePose() {
        assertRejected(
            "stills[0].pose.px: NaN must be finite",
            stills = listOf(still(pose = identity.copy(px = Float.NaN))),
        )
    }

    @Test
    fun rejectsZeroQuaternion() {
        assertRejected(
            "stills[0].pose: the rotation (qx, qy, qz, qw) has length 0.0, must be a unit quaternion (length 1 within 0.01)",
            stills = listOf(still(pose = PoseData(1f, 2f, 3f, 0f, 0f, 0f, 0f))),
        )
    }

    @Test
    fun rejectsFieldOfViewOutOfRange() {
        assertRejected(
            "stills[0].hfovDegrees: 180.0, must be 0 (not known) or above 0 and below 180 degrees",
            stills = listOf(CameraStill.fromJpeg(startMs, 0, jpeg, hfovDegrees = 180f)),
        )
        assertRejected(
            "stills[0].vfovDegrees: -0.7, must be 0 (not known) or above 0 and below 180 degrees",
            stills = listOf(CameraStill.fromJpeg(startMs, 0, jpeg, vfovDegrees = -0.7f)),
        )
    }

    @Test
    fun rejectsEmptyFrameId() {
        assertRejected(
            "stills[0].frameId: must not be empty; leave it unset when there is none",
            stills = listOf(CameraStill.fromJpeg(startMs, 0, jpeg, frameId = "")),
        )
    }

    @Test
    fun rejectsNonFiniteProperty() {
        assertRejected(
            "stills[0].properties[0].num: Infinity must be finite",
            stills = listOf(
                CameraStill.fromJpeg(
                    startMs, 0, jpeg,
                    properties = mapOf("shelfHeightM" to StillPropertyValue.Num(Double.POSITIVE_INFINITY)),
                )
            ),
        )
    }

    @Test
    fun serializeThrowsOnBrokenRule() {
        val e = assertThrows(CameraStillException::class.java) {
            CameraStillPayloads.serialize(envelope.copy(sdkVersion = ""), listOf(still()))
        }
        assertEquals("sdkVersion", e.field)
    }

    // --- Partitioning ---

    @Test
    fun partitionCapsStillCount() {
        val groups = CameraStillPayloads.partition(List(250) { still(seq = it) })
        assertEquals(listOf(100, 100, 50), groups.map { it.size })
        assertEquals((0 until 250).toList(), groups.flatten().map { it.seq })
    }

    @Test
    fun partitionKeepsLargeStillsUnderBodyLimit() {
        val big = jpeg.copyOf(CameraStillPayloads.MAX_IMAGE_BYTES)
        val groups = CameraStillPayloads.partition(List(7) { CameraStill.fromJpeg(startMs, it, big) })
        assertEquals(listOf(3, 3, 1), groups.map { it.size })
        for (group in groups) {
            val body = CameraStillPayloads.serialize(envelope, group)
            assert(body.size <= CameraStillPayloads.MAX_BODY_BYTES) { "${body.size} bytes" }
        }
    }

    @Test
    fun partitionOfNothingIsEmpty() {
        assertEquals(emptyList<List<CameraStill>>(), CameraStillPayloads.partition(emptyList()))
    }

    // --- Helpers ---

    private fun assertRejected(
        message: String,
        envelope: CameraStillEnvelope = this.envelope,
        stills: List<CameraStill> = listOf(still()),
    ) {
        assertEquals(message, CameraStillPayloads.validate(envelope, stills)?.message)
    }

    private fun resource(name: String): ByteArray =
        checkNotNull(javaClass.classLoader?.getResourceAsStream("camera-stills/$name")) { "missing resource $name" }
            .use { it.readBytes() }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    /** Every field of a packed payload, as text, so two encodings of the same values compare equal. */
    private fun render(packed: ByteArray): String {
        val message = SerializePacked.readFromUnbuffered(Channels.newChannel(ByteArrayInputStream(packed)))
        val p = message.getRoot(CameraStillPayload.factory)
        return buildString {
            appendLine("userId=${p.userId} sessionId=${p.sessionId} sceneId=${p.sceneId} sceneVersion=${p.sceneVersion}")
            appendLine("formatVersion=${p.formatVersion} sessionStartMs=${p.sessionStartMs} sdkVersion=${p.sdkVersion}")
            appendLine("cameraId=${p.cameraId} stills=${p.stills.size()}")
            for (i in 0 until p.stills.size()) {
                val s = p.stills.get(i)
                append("still[$i] timeMs=${s.timeMs} seq=${s.seq} format=${s.format} ${s.width}x${s.height}")
                appendLine(" image=${s.image.toArray().contentHashCode()}/${s.image.size()}")
                if (s.hasPose()) {
                    val q = s.pose
                    appendLine("  pose=${q.px},${q.py},${q.pz} ${q.qx},${q.qy},${q.qz},${q.qw}")
                }
                appendLine("  fov=${s.hfovDegrees}x${s.vfovDegrees} frameId=${if (s.hasFrameId()) s.frameId.toString() else "-"}")
                for (j in 0 until s.properties.size()) {
                    val prop = s.properties.get(j)
                    val value = when (prop.which()) {
                        Property.Which.STR -> "str:'${prop.str}'"
                        Property.Which.NUM -> "num:${prop.num}"
                        Property.Which.BOOL -> "bool:${prop.bool}"
                        else -> "unknown"
                    }
                    appendLine("  property ${prop.key}=$value")
                }
            }
        }
    }
}
