package com.cognitive3d.android

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.sqrt

/*
 * Pure JVM helpers for camera stills (no Android classes), so the JVM unit tests cover them:
 * GPS stripping, the seq counter, field-of-view math, capture size choice and property conversion.
 */

/** Per-camera `seq` counters for one session: 0, 1, 2, ... and never a number twice. */
internal class StillSequencer {
    private val counters = ConcurrentHashMap<String, AtomicInteger>()

    fun next(cameraId: String): Int = counters.getOrPut(cameraId) { AtomicInteger() }.getAndIncrement()

    /** A new session starts every camera at 0 again. */
    fun reset() = counters.clear()
}

/**
 * Converts app-facing property values (as the SDK's other APIs take them) to a still's typed properties:
 * Boolean, Number and String keep their type, anything else is sent as its string, null entries are dropped.
 */
internal fun toStillProperties(properties: Map<String, Any?>): Map<String, StillPropertyValue> {
    val out = LinkedHashMap<String, StillPropertyValue>()
    for ((key, value) in properties) {
        out[key] = when (value) {
            null -> continue
            is Boolean -> StillPropertyValue.Bool(value)
            is Number -> StillPropertyValue.Num(value.toDouble())
            is String -> StillPropertyValue.Str(value)
            else -> StillPropertyValue.Str(value.toString())
        }
    }
    return out
}

/** Room for the app's own properties on a still: the SDK adds `c3d.source` to every one. */
internal const val MAX_APP_STILL_PROPERTIES = CameraStillPayloads.MAX_PROPERTIES - 1
internal const val RESERVED_STILL_PROPERTY_PREFIX = "c3d."

/** Why the app's (converted) still properties can't be sent, or null when they can. */
internal fun appStillPropertiesError(properties: Map<String, StillPropertyValue>): CameraStillException? {
    if (properties.size > MAX_APP_STILL_PROPERTIES) {
        return CameraStillException(
            "properties",
            "${properties.size} properties, at most $MAX_APP_STILL_PROPERTIES per still (the SDK adds c3d.source)",
        )
    }
    val reserved = properties.keys.firstOrNull { it.startsWith(RESERVED_STILL_PROPERTY_PREFIX) } ?: return null
    return CameraStillException("properties[$reserved]", "keys starting \"$RESERVED_STILL_PROPERTY_PREFIX\" are reserved for the SDK")
}

/**
 * The pose to attach to a still, or null when it would make the payload invalid (a non-finite value
 * or a rotation that is not a unit quaternion). A still without a pose is still worth sending.
 */
internal fun usableStillPose(pose: PoseData?): PoseData? {
    pose ?: return null
    val values = floatArrayOf(pose.px, pose.py, pose.pz, pose.rx, pose.ry, pose.rz, pose.rw)
    if (values.any { !it.isFinite() }) return null
    val length = sqrt(
        pose.rx.toDouble() * pose.rx + pose.ry.toDouble() * pose.ry +
            pose.rz.toDouble() * pose.rz + pose.rw.toDouble() * pose.rw
    )
    return if (abs(length - 1.0) <= 0.01) pose else null
}

/**
 * The capture size: the largest JPEG size of at most [maxPixels], or the smallest offered when every
 * size is larger. [sizes] are (width, height) pairs; null when there are none.
 */
internal fun chooseStillSize(sizes: List<Pair<Int, Int>>, maxPixels: Long): Pair<Int, Int>? {
    if (sizes.isEmpty()) return null
    val area = { s: Pair<Int, Int> -> s.first.toLong() * s.second }
    return sizes.filter { area(it) <= maxPixels }.maxByOrNull(area) ?: sizes.minByOrNull(area)
}

/**
 * Full horizontal and vertical field of view in degrees for an image of [imageWidth] x [imageHeight]
 * taken through a lens of [focalLengthMm] on a sensor of [sensorWidthMm] x [sensorHeightMm].
 *
 * The image is assumed to be a centered crop of the sensor at the image's aspect ratio, as Camera2
 * produces it, and turned with the sensor when its orientation differs (a portrait JPEG from a
 * landscape sensor). Null when an input is unusable or a result is outside (0, 180).
 */
internal fun stillFieldOfView(
    sensorWidthMm: Float,
    sensorHeightMm: Float,
    focalLengthMm: Float,
    imageWidth: Int,
    imageHeight: Int,
): Pair<Float, Float>? {
    if (sensorWidthMm <= 0f || sensorHeightMm <= 0f || focalLengthMm <= 0f || imageWidth <= 0 || imageHeight <= 0) return null
    var sw = sensorWidthMm.toDouble()
    var sh = sensorHeightMm.toDouble()
    if ((imageWidth >= imageHeight) != (sw >= sh)) {
        val t = sw; sw = sh; sh = t
    }
    val imageAspect = imageWidth.toDouble() / imageHeight
    val (cropW, cropH) = if (imageAspect > sw / sh) sw to sw / imageAspect else sh * imageAspect to sh
    val degrees = { size: Double -> Math.toDegrees(2 * atan(size / (2 * focalLengthMm))).toFloat() }
    val h = degrees(cropW)
    val v = degrees(cropH)
    if (!(h > 0f && h < 180f && v > 0f && v < 180f)) return null
    return h to v
}

/** True when a MediaStore RELATIVE_PATH (e.g. "DCIM/Camera/") is under one of [prefixes] (case-insensitive). */
internal fun isWatchedStillPath(relativePath: String?, prefixes: List<String>): Boolean {
    if (prefixes.isEmpty()) return true
    val path = relativePath ?: return false
    return prefixes.any { prefix -> path.startsWith(prefix.trimStart('/'), ignoreCase = true) }
}

/**
 * The value of the `c3d.device.camera_stills.enabled` session property, or null when it isn't reported. True once
 * the app has sent a still this session, or when an SDK source (capture, storage watch) is enabled and has its
 * permission; false when a source is enabled without it. With no source enabled and no still sent it isn't
 * reported, like `c3d.device.audio_tracking.enabled` without `enable_audio_recording`.
 */
internal fun cameraStillsEnabled(
    stillSent: Boolean,
    captureEnabled: Boolean,
    captureGranted: Boolean,
    watchEnabled: Boolean,
    watchGranted: Boolean,
): Boolean? = when {
    stillSent -> true
    !captureEnabled && !watchEnabled -> null
    else -> (captureEnabled && captureGranted) || (watchEnabled && watchGranted)
}

/**
 * A copy of [jpeg] without location: the GPS IFD in the EXIF segment is emptied (its entries and the
 * values they point to are zeroed) and XMP segments, which can carry their own GPS fields, are removed.
 * Orientation and the rest of EXIF stay. An EXIF segment that can't be parsed is removed whole rather
 * than sent with a location in it. Returns [jpeg] itself when there is nothing to strip, and when it is
 * not a JPEG (the payload check rejects that later).
 */
internal fun stripJpegGps(jpeg: ByteArray): ByteArray {
    if (jpeg.size < 4 || u8(jpeg, 0) != 0xFF || u8(jpeg, 1) != 0xD8) return jpeg
    var out: ByteArray? = null // copied on first change
    val drop = mutableListOf<IntRange>()
    var i = 2
    while (i + 4 <= jpeg.size && u8(jpeg, i) == 0xFF) {
        var m = i + 1
        while (m < jpeg.size && u8(jpeg, m) == 0xFF) m++ // fill bytes
        if (m >= jpeg.size) break
        val marker = u8(jpeg, m)
        if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7) {
            i = m + 1
            continue
        }
        if (marker == 0xDA || marker == 0xD9) break // image data: no metadata past here
        if (m + 3 > jpeg.size) break
        val length = (u8(jpeg, m + 1) shl 8) or u8(jpeg, m + 2)
        val dataStart = m + 3
        val segmentEnd = m + 1 + length
        if (length < 2 || segmentEnd > jpeg.size) break
        if (marker == 0xE1) {
            when {
                startsWith(jpeg, dataStart, EXIF_HEADER) -> {
                    val copy = out ?: jpeg.copyOf()
                    out = copy
                    when (scrubGpsIfd(copy, dataStart + EXIF_HEADER.size, segmentEnd)) {
                        GpsScrub.NONE, GpsScrub.SCRUBBED -> Unit
                        GpsScrub.UNREADABLE -> drop += i until segmentEnd
                    }
                }
                startsWith(jpeg, dataStart, XMP_HEADER) || startsWith(jpeg, dataStart, XMP_EXTENSION_HEADER) ->
                    drop += i until segmentEnd
            }
        }
        i = segmentEnd
    }
    val changed = out
    val source = changed ?: jpeg
    if (drop.isEmpty()) return if (changed != null && !changed.contentEquals(jpeg)) changed else jpeg
    val result = java.io.ByteArrayOutputStream(source.size)
    var from = 0
    for (range in drop) {
        result.write(source, from, range.first - from)
        from = range.last + 1
    }
    result.write(source, from, source.size - from)
    return result.toByteArray()
}

private enum class GpsScrub { NONE, SCRUBBED, UNREADABLE }

private val EXIF_HEADER = "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1)
private val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.ISO_8859_1)
private val XMP_EXTENSION_HEADER = "http://ns.adobe.com/xmp/extension/\u0000".toByteArray(Charsets.ISO_8859_1)
private const val GPS_INFO_TAG = 0x8825

/** Bytes per value of each TIFF field type (index = type code); 0 for unknown types. */
private val TIFF_TYPE_SIZES = intArrayOf(0, 1, 1, 2, 4, 8, 1, 1, 2, 4, 8, 4, 8)

/** Empties the GPS IFD of the TIFF structure in [b] from [base] (inclusive) to [end] (exclusive). */
private fun scrubGpsIfd(b: ByteArray, base: Int, end: Int): GpsScrub {
    if (base + 8 > end) return GpsScrub.UNREADABLE
    val little = when {
        u8(b, base) == 0x49 && u8(b, base + 1) == 0x49 -> true // "II"
        u8(b, base) == 0x4D && u8(b, base + 1) == 0x4D -> false // "MM"
        else -> return GpsScrub.UNREADABLE
    }
    fun u16(at: Int) = if (little) u8(b, at) or (u8(b, at + 1) shl 8) else (u8(b, at) shl 8) or u8(b, at + 1)
    fun u32(at: Int): Long = if (little) {
        (u16(at).toLong()) or (u16(at + 2).toLong() shl 16)
    } else {
        (u16(at).toLong() shl 16) or u16(at + 2).toLong()
    }
    fun inBounds(offset: Long, size: Long) = offset >= 0 && size >= 0 && base + offset + size <= end

    if (u16(base + 2) != 42) return GpsScrub.UNREADABLE
    val ifd0 = u32(base + 4)
    if (!inBounds(ifd0, 2)) return GpsScrub.UNREADABLE
    val ifd0Count = u16(base + ifd0.toInt())
    if (!inBounds(ifd0 + 2, ifd0Count * 12L)) return GpsScrub.UNREADABLE

    var gpsOffset = -1L
    for (k in 0 until ifd0Count) {
        val entry = base + ifd0.toInt() + 2 + 12 * k
        if (u16(entry) == GPS_INFO_TAG) gpsOffset = u32(entry + 8)
    }
    if (gpsOffset < 0) return GpsScrub.NONE
    if (!inBounds(gpsOffset, 2)) return GpsScrub.UNREADABLE
    val gps = base + gpsOffset.toInt()
    val gpsCount = u16(gps)
    if (!inBounds(gpsOffset + 2, gpsCount * 12L + 4)) return GpsScrub.UNREADABLE

    for (k in 0 until gpsCount) {
        val entry = gps + 2 + 12 * k
        val type = u16(entry + 2)
        val count = u32(entry + 4)
        val typeSize = TIFF_TYPE_SIZES.getOrElse(type) { 0 }
        val size = typeSize * count
        if (typeSize == 0) return GpsScrub.UNREADABLE // can't tell where its value is
        if (size > 4) {
            val valueOffset = u32(entry + 8)
            if (!inBounds(valueOffset, size)) return GpsScrub.UNREADABLE
            b.fill(0, base + valueOffset.toInt(), base + (valueOffset + size).toInt())
        }
        b.fill(0, entry, entry + 12)
    }
    // No entries left, and no next IFD
    b.fill(0, gps, gps + 2)
    b.fill(0, gps + 2 + 12 * gpsCount, gps + 2 + 12 * gpsCount + 4)
    return GpsScrub.SCRUBBED
}

private fun startsWith(b: ByteArray, at: Int, prefix: ByteArray): Boolean {
    if (at + prefix.size > b.size) return false
    for (k in prefix.indices) if (b[at + k] != prefix[k]) return false
    return true
}

private fun u8(bytes: ByteArray, index: Int): Int = bytes[index].toInt() and 0xFF

/**
 * The read timeout for a request of [bodyBytes]: the usual 10 s plus time to move the body at
 * 4 Mbit/s (a 12 MB still gets about 35 s, a full 48 MiB body about 110 s).
 */
internal fun uploadTimeoutMs(bodyBytes: Int): Int = 10_000 + bodyBytes / 500

/**
 * Groups items per key (a camera id) into batches. A key's batch is released when its oldest item has
 * waited [maxAgeMs] (see [takeDue]), when the next item would take it over [maxBytes] by [sizeOf] (the
 * batch so far is released and the item starts a new one), or when it holds [maxCount] items. With
 * [maxAgeMs] 0 or less every item is released as it arrives. Time is passed in rather than read, so the
 * rules test without a clock. Thread-safe.
 */
internal class StillBatcher<T>(
    private val maxAgeMs: Long,
    private val maxBytes: Long,
    maxCount: Int,
    private val sizeOf: (T) -> Long,
) {
    private val maxCount = maxCount.coerceAtLeast(1)

    private class Pending<T>(val firstAddedMs: Long) {
        val items = mutableListOf<T>()
        var bytes = 0L
    }

    private val pending = LinkedHashMap<String, Pending<T>>()

    /** Adds [item]; returns the batches this releases, oldest first (usually none). */
    @Synchronized
    fun add(key: String, item: T, nowMs: Long): List<List<T>> {
        if (maxAgeMs <= 0) return listOf(listOf(item))
        val released = mutableListOf<List<T>>()
        val size = sizeOf(item)
        val current = pending[key]
        if (current != null && current.bytes + size > maxBytes) {
            pending.remove(key)
            released += current.items
        }
        val batch = pending.getOrPut(key) { Pending(nowMs) }
        batch.items += item
        batch.bytes += size
        if (batch.items.size >= maxCount || batch.bytes >= maxBytes) {
            pending.remove(key)
            released += batch.items
        }
        return released
    }

    /** Removes and returns every batch whose oldest item has waited [maxAgeMs] or longer, by key. */
    @Synchronized
    fun takeDue(nowMs: Long): Map<String, List<T>> {
        val due = pending.filterValues { nowMs - it.firstAddedMs >= maxAgeMs }.keys.toList()
        return due.associateWith { pending.remove(it)!!.items }
    }

    /** Removes and returns everything pending, by key (on pause and at the end of the session). */
    @Synchronized
    fun takeAll(): Map<String, List<T>> {
        val all = pending.mapValues { it.value.items.toList() }
        pending.clear()
        return all
    }
}
