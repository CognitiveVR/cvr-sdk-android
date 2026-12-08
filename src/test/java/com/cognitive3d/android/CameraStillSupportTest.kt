package com.cognitive3d.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class CameraStillSupportTest {
    private val jpeg = checkNotNull(javaClass.classLoader?.getResourceAsStream("camera-stills/still.jpg")).use { it.readBytes() }

    // --- GPS stripping ---

    @Test
    fun jpegWithoutMetadataIsReturnedAsIs() {
        assertSame(jpeg, stripJpegGps(jpeg))
    }

    @Test
    fun notAJpegIsReturnedAsIs() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        assertSame(png, stripJpegGps(png))
    }

    @Test
    fun gpsIsEmptiedAndOrientationKeptLittleEndian() = checkGpsStripped(little = true)

    @Test
    fun gpsIsEmptiedAndOrientationKeptBigEndian() = checkGpsStripped(little = false)

    private fun checkGpsStripped(little: Boolean) {
        val tiff = tiffWithGps(little)
        val input = withApp1("Exif\u0000\u0000".latin1() + tiff)
        val original = input.copyOf()
        val out = stripJpegGps(input)

        assertArrayEquals("input untouched", original, input)
        assertEquals(input.size, out.size)
        val t = 2 + 4 + 6 // SOI, APP1 marker + length, "Exif\0\0"
        val r = Reader(out, t, little)
        assertEquals("IFD0 still has both entries", 2, r.u16(8))
        assertEquals("orientation kept", 0x0112, r.u16(10))
        assertEquals("orientation value kept", 6, r.u16(18))
        assertEquals("GPS pointer kept", 0x8825, r.u16(22))
        assertEquals("GPS IFD has no entries", 0, r.u16(38))
        for (k in 40 until 92) assertEquals("GPS byte $k zeroed", 0, out[t + k].toInt())
        assertEquals("image unchanged", JpegFrameSize.Found(8, 6), readJpegFrameSize(out))
    }

    @Test
    fun exifWithoutGpsIsUnchanged() {
        val tiff = tiffWithGps(little = true).also {
            // Retag the GPS pointer as an unrelated LONG tag
            it[22] = 0x10; it[23] = 0x01
        }
        val input = withApp1("Exif\u0000\u0000".latin1() + tiff)
        assertSame(input, stripJpegGps(input))
    }

    @Test
    fun unreadableExifIsRemovedWhole() {
        val tiff = tiffWithGps(little = true).also { it[2] = 0 } // not 42
        val input = withApp1("Exif\u0000\u0000".latin1() + tiff)
        assertArrayEquals(jpeg, stripJpegGps(input))
    }

    @Test
    fun xmpIsRemoved() {
        val xmp = "http://ns.adobe.com/xap/1.0/\u0000".latin1() +
            "<x:xmpmeta><rdf:Description exif:GPSLatitude=\"37,25.1N\"/></x:xmpmeta>".latin1()
        assertArrayEquals(jpeg, stripJpegGps(withApp1(xmp)))
    }

    /** A TIFF block: IFD0 with Orientation = 6 and a GPS pointer; a GPS IFD with a latitude ref and a 24-byte latitude. */
    private fun tiffWithGps(little: Boolean): ByteArray {
        val w = Writer(little)
        w.bytes(if (little) "II" else "MM"); w.u16(42); w.u32(8)
        w.u16(2) // IFD0 at 8
        w.u16(0x0112); w.u16(3); w.u32(1); w.u16(6); w.u16(0) // Orientation, SHORT
        w.u16(0x8825); w.u16(4); w.u32(1); w.u32(38) // GPS IFD pointer
        w.u32(0) // no next IFD; ends at 38
        w.u16(2) // GPS IFD at 38
        w.u16(0x0001); w.u16(2); w.u32(2); w.bytes("N\u0000\u0000\u0000") // GPSLatitudeRef, inline
        w.u16(0x0002); w.u16(5); w.u32(3); w.u32(68) // GPSLatitude, 3 RATIONALs at 68
        w.u32(0) // ends at 68
        repeat(6) { w.u32(37L + it) } // 24 bytes of latitude, ends at 92
        return w.toByteArray()
    }

    private fun withApp1(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(jpeg, 0, 2) // SOI
        val length = data.size + 2
        out.write(byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (length shr 8).toByte(), length.toByte()))
        out.write(data)
        out.write(jpeg, 2, jpeg.size - 2)
        return out.toByteArray()
    }

    private class Writer(val little: Boolean) {
        private val out = ByteArrayOutputStream()
        fun u16(v: Int) = if (little) { out.write(v); out.write(v shr 8) } else { out.write(v shr 8); out.write(v) }
        fun u32(v: Long) = if (little) { u16((v and 0xFFFF).toInt()); u16((v shr 16).toInt()) } else { u16((v shr 16).toInt()); u16((v and 0xFFFF).toInt()) }
        fun bytes(s: String) = out.write(s.latin1())
        fun toByteArray(): ByteArray = out.toByteArray()
    }

    private class Reader(val b: ByteArray, val base: Int, val little: Boolean) {
        fun u16(at: Int): Int {
            val lo = b[base + at].toInt() and 0xFF
            val hi = b[base + at + 1].toInt() and 0xFF
            return if (little) lo or (hi shl 8) else (lo shl 8) or hi
        }
    }

    // --- Sequencing ---

    @Test
    fun seqCountsPerCameraAndRestartsPerSession() {
        val s = StillSequencer()
        assertEquals(0, s.next("main"))
        assertEquals(1, s.next("main"))
        assertEquals(0, s.next("thermal"))
        assertEquals(2, s.next("main"))
        s.reset()
        assertEquals(0, s.next("main"))
    }

    // --- Properties and pose ---

    @Test
    fun propertiesKeepTypesAndDropNulls() {
        val out = toStillProperties(linkedMapOf("a" to "x", "b" to 3, "c" to 1.5f, "d" to true, "e" to null, "f" to listOf(1)))
        assertEquals(
            linkedMapOf(
                "a" to StillPropertyValue.Str("x"),
                "b" to StillPropertyValue.Num(3.0),
                "c" to StillPropertyValue.Num(1.5),
                "d" to StillPropertyValue.Bool(true),
                "f" to StillPropertyValue.Str("[1]"),
            ),
            out,
        )
        assertEquals(listOf("a", "b", "c", "d", "f"), out.keys.toList())
    }

    @Test
    fun appPropertiesLeaveRoomForSource() {
        val props = { n: Int -> (1..n).associate { "k$it" to StillPropertyValue.Bool(true) } }
        assertEquals(null, appStillPropertiesError(props(63)))
        assertEquals("properties", appStillPropertiesError(props(64))?.field)
        // c3d.source fills the 64th slot, so the payload check still passes
        assertEquals(CameraStillPayloads.MAX_PROPERTIES, MAX_APP_STILL_PROPERTIES + 1)
    }

    // --- c3d.device.camera_stills.enabled ---

    @Test
    fun stillsEnabledNotReportedWhenNothingIsOn() {
        assertNull(cameraStillsEnabled(stillSent = false, captureEnabled = false, captureGranted = true, watchEnabled = false, watchGranted = true))
    }

    @Test
    fun stillsEnabledFollowsTheEnabledSourcesPermission() {
        assertEquals(true, cameraStillsEnabled(false, captureEnabled = true, captureGranted = true, watchEnabled = false, watchGranted = false))
        assertEquals(false, cameraStillsEnabled(false, captureEnabled = true, captureGranted = false, watchEnabled = false, watchGranted = true))
        assertEquals(true, cameraStillsEnabled(false, captureEnabled = false, captureGranted = false, watchEnabled = true, watchGranted = true))
        assertEquals(false, cameraStillsEnabled(false, captureEnabled = false, captureGranted = true, watchEnabled = true, watchGranted = false))
        // Either source usable is enough
        assertEquals(true, cameraStillsEnabled(false, captureEnabled = true, captureGranted = false, watchEnabled = true, watchGranted = true))
    }

    @Test
    fun stillsEnabledOnceAStillIsSent() {
        // App-provided stills need no config or permission
        assertEquals(true, cameraStillsEnabled(true, captureEnabled = false, captureGranted = false, watchEnabled = false, watchGranted = false))
        assertEquals(true, cameraStillsEnabled(true, captureEnabled = true, captureGranted = false, watchEnabled = false, watchGranted = false))
    }

    @Test
    fun appPropertiesRejectReservedKeys() {
        assertEquals(
            "properties[c3d.source]",
            appStillPropertiesError(mapOf("aisle" to StillPropertyValue.Num(4.0), "c3d.source" to StillPropertyValue.Str("x")))?.field,
        )
        assertEquals(null, appStillPropertiesError(mapOf("c3d" to StillPropertyValue.Bool(true), "my.c3d.key" to StillPropertyValue.Bool(true))))
    }

    @Test
    fun unusablePosesAreDropped() {
        val identity = PoseData(1f, 2f, 3f, 0f, 0f, 0f, 1f)
        assertEquals(identity, usableStillPose(identity))
        assertNull(usableStillPose(null))
        assertNull(usableStillPose(identity.copy(rw = 0f)))
        assertNull(usableStillPose(identity.copy(px = Float.NaN)))
    }

    // --- Capture size and field of view ---

    @Test
    fun choosesLargestSizeUnderCap() {
        val sizes = listOf(640 to 480, 4000 to 3000, 8160 to 6120, 1920 to 1080)
        assertEquals(4000 to 3000, chooseStillSize(sizes, 12_200_000))
        assertEquals(640 to 480, chooseStillSize(listOf(8160 to 6120, 640 to 480), 100))
        assertNull(chooseStillSize(emptyList(), 100))
    }

    @Test
    fun fieldOfViewOfFullSensor() {
        val (h, v) = checkNotNull(stillFieldOfView(6.4f, 4.8f, 4f, 4000, 3000))
        assertEquals(77.32f, h, 0.01f)
        assertEquals(61.93f, v, 0.01f)
    }

    @Test
    fun fieldOfViewOfPortraitImageSwapsAxes() {
        val (h, v) = checkNotNull(stillFieldOfView(6.4f, 4.8f, 4f, 3000, 4000))
        assertEquals(61.93f, h, 0.01f)
        assertEquals(77.32f, v, 0.01f)
    }

    @Test
    fun fieldOfViewOfWideCropUsesCroppedHeight() {
        val (h, v) = checkNotNull(stillFieldOfView(6.4f, 4.8f, 4f, 1920, 1080))
        assertEquals(77.32f, h, 0.01f)
        assertEquals(48.46f, v, 0.01f)
    }

    @Test
    fun fieldOfViewNeedsUsableInputs() {
        assertNull(stillFieldOfView(0f, 4.8f, 4f, 4000, 3000))
        assertNull(stillFieldOfView(6.4f, 4.8f, 0f, 4000, 3000))
    }

    // --- Storage paths and timeouts ---

    @Test
    fun watchedPaths() {
        val dcim = listOf("DCIM/")
        assertTrue(isWatchedStillPath("DCIM/Camera/", dcim))
        assertTrue(isWatchedStillPath("dcim/", dcim))
        assertFalse(isWatchedStillPath("Pictures/Screenshots/", dcim))
        assertFalse(isWatchedStillPath(null, dcim))
        assertTrue(isWatchedStillPath("Pictures/Screenshots/", emptyList()))
        assertTrue(isWatchedStillPath("DCIM/Camera/", listOf("/DCIM/")))
    }

    @Test
    fun uploadTimeoutGrowsWithBody() {
        assertEquals(10_000, uploadTimeoutMs(0))
        assertEquals(10_000 + 24_903, uploadTimeoutMs(12_451_840))
    }
}

private fun String.latin1() = toByteArray(Charsets.ISO_8859_1)
