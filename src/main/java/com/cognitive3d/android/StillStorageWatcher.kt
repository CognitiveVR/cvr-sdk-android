package com.cognitive3d.android

import android.content.ContentUris
import android.content.ContentResolver
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Watches MediaStore for JPEGs that other apps save during the session (RealWear's camera app, a
 * phone's camera app) under [paths], and hands each new one to [onImage] once, in the order saved.
 *
 * Only images added after [start] count: the newest MediaStore id at start is the floor. An image that
 * is still being written (IS_PENDING) holds the scan at that point until it is published, so nothing
 * is skipped. Runs while the session is paused too, since the photo is usually taken in another app
 * while this one is in the background; stops at the end of the session.
 */
internal class StillStorageWatcher(
    private val resolver: ContentResolver,
    private val scope: CoroutineScope,
    private val paths: List<String>,
    private val onImage: suspend (uri: Uri, takenMs: Long) -> Unit,
) {
    private val collection: Uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    private val scanMutex = Mutex()
    @Volatile
    private var lastId = Long.MAX_VALUE // set by start()
    private var observer: ContentObserver? = null

    fun isRunning(): Boolean = observer != null

    /** Registers the observer and sets the floor. Call with read access already granted. */
    // Broad catch on purpose, see "Error handling" in Util.kt: a provider can fail in many ways
    @Suppress("TooGenericExceptionCaught")
    @Synchronized
    fun start() {
        if (observer != null) return
        try {
            lastId = newestId()
            val o = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) = scan()
                override fun onChange(selfChange: Boolean, uri: Uri?) = scan()
            }
            resolver.registerContentObserver(collection, true, o)
            observer = o
            Util.logDebug("Watching ${paths.ifEmpty { listOf("all folders") }} for camera stills")
        } catch (e: Exception) {
            Log.e(Util.TAG, "Failed to start watching storage for camera stills", e)
        }
    }

    @Synchronized
    fun stop() {
        observer?.let { resolver.unregisterContentObserver(it) }
        observer = null
    }

    /** Looks for new images now; also called on resume in case a change notification was missed. */
    fun scan() {
        if (observer == null) return
        scope.launch {
            scanMutex.withLock { scanOnce() }
        }
    }

    // Broad catch on purpose, see "Error handling" in Util.kt
    @Suppress("TooGenericExceptionCaught")
    private suspend fun scanOnce() {
        val found = mutableListOf<Pair<Uri, Long>>()
        try {
            val projection = arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DATE_TAKEN,
                MediaStore.Images.Media.DATE_ADDED,
                MediaStore.Images.Media.MIME_TYPE,
                MediaStore.Images.Media.RELATIVE_PATH,
                MediaStore.Images.Media.IS_PENDING,
            )
            resolver.query(
                collection, projection,
                "${MediaStore.Images.Media._ID} > ?", arrayOf(lastId.toString()),
                "${MediaStore.Images.Media._ID} ASC",
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val takenCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
                val addedCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)
                val pathCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)
                val pendingCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.IS_PENDING)
                while (cursor.moveToNext()) {
                    if (cursor.getInt(pendingCol) != 0) break // wait until it's written; rescanned on publish
                    val id = cursor.getLong(idCol)
                    lastId = id
                    if (cursor.getString(mimeCol) != "image/jpeg") continue
                    if (!isWatchedStillPath(cursor.getString(pathCol), paths)) continue
                    val taken = if (cursor.isNull(takenCol)) 0L else cursor.getLong(takenCol)
                    val takenMs = if (taken > 0) taken else cursor.getLong(addedCol) * 1000
                    found += ContentUris.withAppendedId(collection, id) to takenMs
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(Util.TAG, "Failed to read new images for camera stills", e)
        }
        for ((uri, takenMs) in found) onImage(uri, takenMs)
    }

    private fun newestId(): Long {
        resolver.query(
            collection, arrayOf(MediaStore.Images.Media._ID), null, null,
            "${MediaStore.Images.Media._ID} DESC",
        )?.use { cursor ->
            if (cursor.moveToFirst()) return cursor.getLong(0)
        }
        return 0L
    }
}
