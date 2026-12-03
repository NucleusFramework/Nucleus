package dev.nucleusframework.securestorage

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri

/**
 * Declared by the library manifest; not meant to be used directly.
 *
 * Created before `Application.onCreate`, it keeps the application context, whose no-backup
 * directory holds the encrypted secrets. It serves no data.
 */
public class NucleusSecureStorageProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        context?.applicationContext?.let { AndroidSecureStorageContext.application = it }
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(
        uri: Uri,
        values: ContentValues?,
    ): Uri? = null

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    override fun delete(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}

/** The application context, known once [NucleusSecureStorageProvider] has run. */
internal object AndroidSecureStorageContext {
    @Volatile
    var application: Context? = null

    fun require(): Context =
        application ?: throw SecureStorageException(
            SecureStorageError.Unavailable,
            "No application context: call SecureStorage.initialize(context) in this process " +
                "(the library's provider only runs in the app's main process)",
        )
}

/**
 * Gives the library the application context, which it needs for the files that hold the
 * secrets. The main process needs nothing: the library's provider does it before
 * `Application.onCreate`. Other processes of the app (`android:process` services, receivers)
 * must call this first, typically from `Application.onCreate`, which runs in every process.
 */
@ExperimentalNucleusSecureStorageApi
public fun SecureStorage.initialize(context: Context) {
    AndroidSecureStorageContext.application = context.applicationContext ?: context
}
