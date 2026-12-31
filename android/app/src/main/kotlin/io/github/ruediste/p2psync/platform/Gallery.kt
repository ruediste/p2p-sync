package io.github.ruediste.p2psync.platform

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.IntentSender
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.MediaStore.Files.FileColumns
import com.github.ruediste.p2psync.photo.PhotoFormat
import com.github.ruediste.p2psync.photo.PhotoGallery
import com.github.ruediste.p2psync.photo.PhotoGallery.GalleryFile
import com.github.ruediste.p2psync.photo.PhotoService.PhotoFile
import io.github.ruediste.p2psync.BuildConfig
import io.github.ruediste.p2psync.R
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** The photos and videos stored on this phone by the camera and other apps. */
class Gallery(private val context: Context) : PhotoGallery {
    enum class Access {
        ALL,
        /** The user has only allowed some photos. New ones are not included. */
        SELECTED, NONE
    }

    /**
     * @param id stays the same when it is renamed
     * @param camera whether it contains the photos taken by this phone
     */
    data class Album(val id: String, val name: String, val count: Int, val camera: Boolean)

    data class Item(val id: Long, val generation: Long, val album: String, val uri: Uri, val name: String,
        val mediaType: String, val size: Long, val time: Long, val video: Boolean,
        val added: Long, val favorite: Boolean)

    fun access(): Access {
        fun isPermitted(permission: String) =
            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        return when {
            // the files would not contain the location
            !isPermitted(Manifest.permission.ACCESS_MEDIA_LOCATION) -> Access.NONE
            isPermitted(Manifest.permission.READ_MEDIA_IMAGES) && isPermitted(Manifest.permission.READ_MEDIA_VIDEO) ->
                Access.ALL
            isPermitted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) -> Access.SELECTED
            else -> Access.NONE
        }
    }

    override fun isPermitted() = access() != Access.NONE

    /** Calls the function when something in the gallery has changed. */
    fun observe(onChange: () -> Unit) = context.contentResolver.registerContentObserver(COLLECTION, true,
        object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = onChange()
        })

    // ------------------------------------------------------------------
    // Reading
    // ------------------------------------------------------------------

    /** Neither contains files being written nor those in the trash. */
    private fun query(selection: String = "", selectionArguments: List<String> = emptyList(), limit: Int? = null): List<Item> {
        val arguments = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${FileColumns.MEDIA_TYPE} IN (?, ?)$selection")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                (listOf("${FileColumns.MEDIA_TYPE_IMAGE}", "${FileColumns.MEDIA_TYPE_VIDEO}") + selectionArguments)
                    .toTypedArray())
            putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(FileColumns.DATE_ADDED, FileColumns._ID))
            putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
            if (limit != null)
                putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
        }
        val columns = arrayOf(FileColumns._ID, FileColumns.MEDIA_TYPE, FileColumns.DISPLAY_NAME, FileColumns.SIZE,
            FileColumns.DATE_TAKEN, FileColumns.DATE_MODIFIED, FileColumns.GENERATION_MODIFIED, FileColumns.BUCKET_ID,
            FileColumns.MIME_TYPE, FileColumns.DATE_ADDED, FileColumns.IS_FAVORITE)
        val cursor = try {
            context.contentResolver.query(COLLECTION, columns, arguments, null)
        } catch (e: RuntimeException) {
            // for example, the permission has been revoked in the meantime
            throw IOException(e)
        } ?: throw IOException("The gallery is not available")
        return cursor.use {
            buildList {
                while (cursor.moveToNext()) {
                    val video = cursor.getInt(1) == FileColumns.MEDIA_TYPE_VIDEO
                    val base = if (video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
                        else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
                    add(Item(cursor.getLong(0), cursor.getLong(6), cursor.getString(7).orEmpty(),
                        ContentUris.withAppendedId(base, cursor.getLong(0)), cursor.getString(2).orEmpty(),
                        cursor.getString(8).orEmpty(), cursor.getLong(3),
                        if (cursor.isNull(4)) cursor.getLong(5) * 1000 else cursor.getLong(4), video,
                        cursor.getLong(9) * 1000, cursor.getInt(10) != 0))
                }
            }
        }
    }

    /** The latest first. */
    fun list(limit: Int): List<Item> = query(limit = limit)

    /** The one of the camera first, then the largest ones. */
    fun albums(): List<Album> {
        class Counter(val name: String, val path: String, var count: Int)
        val counters = mutableMapOf<String, Counter>()
        val columns = arrayOf(FileColumns.BUCKET_ID, FileColumns.BUCKET_DISPLAY_NAME, FileColumns.RELATIVE_PATH)
        val cursor = try {
            context.contentResolver.query(COLLECTION, columns, "${FileColumns.MEDIA_TYPE} IN (?, ?)",
                arrayOf("${FileColumns.MEDIA_TYPE_IMAGE}", "${FileColumns.MEDIA_TYPE_VIDEO}"), null)
        } catch (e: RuntimeException) {
            throw IOException(e)
        } ?: throw IOException("The gallery is not available")
        cursor.use {
            while (it.moveToNext())
                counters.getOrPut(it.getString(0) ?: continue) {
                    Counter(it.getString(1).orEmpty(), it.getString(2).orEmpty(), 0)
                }.count++
        }
        return counters.map { (id, counter) ->
            Album(id, counter.name, counter.count, counter.path.trimEnd('/').equals("DCIM/Camera", ignoreCase = true))
        }.sortedWith(compareByDescending<Album> { it.camera }.thenByDescending { it.count }.thenBy { it.name })
    }

    private val volumes get() = MediaStore.getExternalVolumeNames(context).sorted()

    override fun version() = volumes.joinToString { "$it:${MediaStore.getVersion(context, it)}" }

    /** The lowest one, so nothing is missed if they are counted separately. */
    override fun generation() = volumes.minOfOrNull { MediaStore.getGeneration(context, it) } ?: 0L

    /** What can be decoded depends on both. */
    override fun platform() = "${BuildConfig.VERSION_CODE} ${Build.FINGERPRINT}"

    override fun files(albums: Set<String>, afterGeneration: Long): List<GalleryFile> {
        if (albums.isEmpty())
            return emptyList()
        val inAlbums = " AND ${FileColumns.BUCKET_ID} IN (${albums.joinToString { "?" }})"
        val items = query("$inAlbums AND ${FileColumns.GENERATION_MODIFIED} > ? AND ${FileColumns.SIZE} > 0",
            albums.toList() + "$afterGeneration")
        // cameras can store both
        val photos = if (items.none { it.mediaType == DNG }) emptySet()
            else query("$inAlbums AND ${FileColumns.MIME_TYPE} = ?", albums.toList() + "image/jpeg").map(::nameInAlbum).toSet()
        return items.map { GalleryFile(it.id, it.generation, file(it), it.mediaType == DNG && nameInAlbum(it) in photos,
            it.album, it.added, it.favorite) }
    }

    private fun nameInAlbum(item: Item) = item.album to item.name.substringBefore('.')

    private class ItemFile(private val context: Context, val item: Item) : PhotoFile {
        override fun name() = item.name

        override fun size() = item.size

        override fun modifiedAt() = item.time

        override fun open(): InputStream = try {
            context.contentResolver.openInputStream(MediaStore.setRequireOriginal(item.uri))
        } catch (e: UnsupportedOperationException) {
            throw IOException(e)
        } ?: throw IOException("The file is not available")
    }

    /** The unchanged file, including the location. */
    fun file(item: Item): PhotoFile = ItemFile(context, item)

    // ------------------------------------------------------------------
    // Changing
    // ------------------------------------------------------------------

    /**
     * Android asks the user before the files are deleted. They are not moved to the trash.
     *
     * @param files up to [MAX_DELETED_FILES], returned by [files]
     */
    fun deleteRequest(files: List<GalleryFile>): IntentSender = MediaStore.createDeleteRequest(context.contentResolver,
        files.map { (it.file() as ItemFile).item.uri }).intentSender

    /**
     * Adds a file to the album of this app.
     *
     * @param write returns whether the content is complete. Otherwise, nothing is added
     */
    fun save(name: String, format: PhotoFormat, write: (OutputStream) -> Boolean): Boolean {
        val resolver = context.contentResolver
        val collection = if (format.isVideo) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val directory = if (format.isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
        val uri = resolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, format.mediaType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$directory/${context.getString(R.string.app_name)}")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }) ?: throw IOException("The gallery is not available")
        var complete = false
        try {
            complete = (resolver.openOutputStream(uri) ?: throw IOException("The gallery is not available")).use(write)
            if (complete)
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } finally {
            if (!complete)
                resolver.delete(uri, null, null)
        }
        return complete
    }

    companion object {
        /** The limit of Android. */
        const val MAX_DELETED_FILES = 2000

        private const val DNG = "image/x-adobe-dng"
        private val COLLECTION: Uri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)

        /** Android removes the location from the photos if it is not permitted. */
        val PERMISSIONS = arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED, Manifest.permission.ACCESS_MEDIA_LOCATION)
    }
}
