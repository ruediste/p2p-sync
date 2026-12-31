package io.github.ruediste.p2psync.platform

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.content.ContentResolver
import android.provider.MediaStore
import android.provider.MediaStore.Files.FileColumns
import com.github.ruediste.p2psync.photo.PhotoService.PhotoFile
import java.io.IOException
import java.io.InputStream

/** The photos and videos stored on this phone by the camera and other apps. */
object Gallery {
    /** Also required for the location stored in the photos, which Android removes otherwise. */
    val PERMISSIONS = arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.ACCESS_MEDIA_LOCATION)

    data class Item(val uri: Uri, val name: String, val size: Long, val time: Long, val video: Boolean)

    /** Whether all photos can be accessed, not only some chosen by the user. */
    fun isPermitted(context: Context) =
        PERMISSIONS.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    /** The latest first. */
    fun list(context: Context, limit: Int): List<Item> {
        val arguments = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${FileColumns.MEDIA_TYPE} IN (?, ?)")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                arrayOf("${FileColumns.MEDIA_TYPE_IMAGE}", "${FileColumns.MEDIA_TYPE_VIDEO}"))
            putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(FileColumns.DATE_ADDED, FileColumns._ID))
            putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
            putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
        }
        val columns = arrayOf(FileColumns._ID, FileColumns.MEDIA_TYPE, FileColumns.DISPLAY_NAME, FileColumns.SIZE,
            FileColumns.DATE_TAKEN, FileColumns.DATE_MODIFIED)
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        return context.contentResolver.query(collection, columns, arguments, null)?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val video = cursor.getInt(1) == FileColumns.MEDIA_TYPE_VIDEO
                    val base = if (video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
                        else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
                    add(Item(ContentUris.withAppendedId(base, cursor.getLong(0)), cursor.getString(2).orEmpty(),
                        cursor.getLong(3), if (cursor.isNull(4)) cursor.getLong(5) * 1000 else cursor.getLong(4), video))
                }
            }
        }.orEmpty()
    }

    /** The unchanged file, including the location. */
    fun file(context: Context, item: Item): PhotoFile = object : PhotoFile {
        override fun name() = item.name

        override fun size() = item.size

        override fun modifiedAt() = item.time

        override fun open(): InputStream = try {
            context.contentResolver.openInputStream(MediaStore.setRequireOriginal(item.uri))
        } catch (e: UnsupportedOperationException) {
            throw IOException(e)
        } ?: throw IOException("The file is not available")
    }
}
