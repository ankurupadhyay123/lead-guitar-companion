package org.guitarcompanion

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecordingLibrary(private val resolver: ContentResolver) {
    data class Recording(val uri: Uri, val name: String)

    fun save(title: String, samples: ShortArray, count: Int): Recording {
        val safeTitle = title.replace(Regex("[/\\\\\\p{Cntrl}]"), "-").take(80).trim().ifEmpty { "Recording" }
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH-mm-ss-SSS", Locale.US).format(Date())
        val name = "$safeTitle - $timestamp"
        val uri = checkNotNull(resolver.insert(COLLECTION, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.wav")
            put(MediaStore.MediaColumns.MIME_TYPE, "audio/wav")
            put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use {
                WaveAudio.write(it, samples, count, MelodyAnalysis.SAMPLE_RATE)
            }
            check(resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null, null) == 1)
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
        return Recording(uri, name)
    }

    fun recordings(): List<Recording> = checkNotNull(resolver.query(
        COLLECTION,
        arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME),
        "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0",
        arrayOf(FOLDER),
        "${MediaStore.MediaColumns.DATE_ADDED} DESC, ${MediaStore.MediaColumns._ID} DESC",
    )).use { rows ->
        buildList {
            while (rows.moveToNext()) {
                add(Recording(ContentUris.withAppendedId(COLLECTION, rows.getLong(0)),
                    rows.getString(1).removeSuffix(".wav")))
            }
        }
    }

    fun delete(recording: Recording) = resolver.delete(recording.uri, null, null) > 0

    fun export(recording: Recording, destination: OutputStream) {
        checkNotNull(resolver.openInputStream(recording.uri)).use { it.copyTo(destination) }
    }

    fun read(recording: Recording): ShortArray =
        checkNotNull(resolver.openInputStream(recording.uri)).use(WaveAudio::readExcerpt)

    companion object {
        const val FOLDER = "Music/Lead Guitar Companion/Recordings/"
        private val COLLECTION = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    }
}
