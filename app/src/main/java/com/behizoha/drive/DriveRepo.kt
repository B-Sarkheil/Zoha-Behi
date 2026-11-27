package com.behi.zoha.drive

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import retrofit2.HttpException
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import okhttp3.MediaType
import okhttp3.RequestBody
import okio.BufferedSink
import okio.source
import java.io.ByteArrayOutputStream

/**
 * Backblaze B2 backed repository.
 * Albums are "folders": B2 has no real folders, so an album is a name prefix such as "Trip/".
 * An empty album is kept alive by a small placeholder file named ".bzEmpty".
 * The album date and location are stored as file info on that placeholder.
 * Display order is stored in small JSON files named ".order":
 *  - bucket root ".order": list of album prefixes
 *  - "Album/.order": list of photo fileIds in that album
 */
object DriveRepo {

    private const val PLACEHOLDER = ".bzEmpty"
    private const val ORDER_FILE = ".order"
    private const val INFO_DATE = "album-date"
    private const val INFO_LOCATION = "album-location"
    private const val INFO_COMMENT_COUNT = "comment-count"
    private const val COMMENTS_DIR = ".comments"
    private val STAMP = Regex("^\\d{13}_")
    private val api: DriveApi get() = B2Http.api
    private val http get() = B2Http.client
    private const val THUMBS_DIR = ".thumbs"

    fun mediaUrl(fileId: String): String {
        val base = TokenManager.downloadUrl() ?: ""
        return "$base/b2api/v2/b2_download_file_by_id?fileId=$fileId"
    }

    /** Albums in the saved order; albums missing from the order file go last, sorted by name. */
    suspend fun folders(context: Context): List<DriveFile> = authed { s ->
        val all = listAll(s, "")
        val folders = all
            .filter { it.action == "folder" && it.fileName != null }
            .map { DriveFile(id = it.fileName, name = it.fileName!!.trimEnd('/')) }
        applyOrder(folders, orderFor(s, all, ORDER_FILE))
    }

    /** Saves the album order (list of album prefixes) so both phones see the same order. */
    suspend fun saveFolderOrder(context: Context, ids: List<String>) {
        writeOrder(ORDER_FILE, ids)
    }

    /** Saves the photo order (list of fileIds) for one album. */
    suspend fun saveImageOrder(context: Context, folderId: String, ids: List<String>) {
        writeOrder(folderId + ORDER_FILE, ids)
    }

    private suspend fun writeOrder(orderName: String, ids: List<String>) {
        val bytes = Gson().toJson(ids).toByteArray(Charsets.UTF_8)
        val previousId = authed { s ->
            listAll(s, orderName, limit = 10, delimiter = null)
                .firstOrNull { it.fileName == orderName }?.fileId
        }
        putFile(orderName, "application/json", bytes)
        // Remove the old version so versions do not pile up (best effort).
        if (previousId != null) {
            try {
                authed { s ->
                    api.deleteFileVersion(
                        s.apiUrl + "/b2api/v2/b2_delete_file_version", s.token,
                        DeleteRequest(orderName, previousId)
                    )
                }
            } catch (ignored: Exception) {
            }
        }
    }

    /** Finds the order file in an already loaded listing and reads it (empty if missing). */
    private suspend fun orderFor(s: B2Session, files: List<B2File>, orderName: String): List<String> {
        val id = files.firstOrNull { it.action == "upload" && it.fileName == orderName }?.fileId
            ?: return emptyList()
        return readOrder(s, id)
    }

    private suspend fun readOrder(s: B2Session, fileId: String): List<String> =
        withContext(Dispatchers.IO) {
            try {
                val url = s.downloadUrl + "/b2api/v2/b2_download_file_by_id?fileId=" + fileId
                val request = Request.Builder().url(url).header("Authorization", s.token).build()
                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        emptyList<String>()
                    } else {
                        val text = response.body?.string().orEmpty()
                        Gson().fromJson(text, Array<String>::class.java)?.toList().orEmpty()
                    }
                }
            } catch (e: Exception) {
                emptyList()
            }
        }

    private fun applyOrder(items: List<DriveFile>, order: List<String>): List<DriveFile> {
        val index = HashMap<String, Int>()
        order.forEachIndexed { i, id -> index[id] = i }
        return items.sortedWith(
            compareBy<DriveFile> { index[it.id] ?: Int.MAX_VALUE }
                .thenBy { it.name?.lowercase() }
        )
    }

    /** Photos in saved order; photos missing from the order file go last, oldest first. */
    private fun sortPhotos(photos: List<B2File>, order: List<String>): List<B2File> {
        val index = HashMap<String, Int>()
        order.forEachIndexed { i, id -> index[id] = i }
        return photos.sortedWith(
            compareBy<B2File> { index[it.fileId] ?: Int.MAX_VALUE }
                .thenBy { it.uploadTimestamp ?: 0L }
        )
    }

    /** Photo count, cover (first photo in order) and the album date/location from the placeholder. */
    suspend fun folderStats(context: Context, folderId: String): FolderStats =
        authed { s ->
            val files = listAll(s, folderId)
            val photos = sortPhotos(files.filter(::isImage), orderFor(s, files, folderId + ORDER_FILE))
            val info = files.firstOrNull { it.fileName == folderId + PLACEHOLDER }?.fileInfo
            val first = photos.firstOrNull()
            // A video cover uses its generated thumbnail.
            val coverId = when {
                first == null -> null
                isVideo(first) -> thumbIds(s, folderId)[(first.fileName ?: "").removePrefix(folderId)]
                else -> first.fileId
            }
            FolderStats(
                count = photos.size,
                coverId = coverId,
                date = infoValue(info, INFO_DATE),
                location = infoValue(info, INFO_LOCATION)
            )
        }

    suspend fun images(context: Context, folderId: String): List<DriveFile> =
        authed { s ->
            val files = listAll(s, folderId)
            val counts = commentCounts(s, folderId)
            val media = sortPhotos(files.filter(::isImage), orderFor(s, files, folderId + ORDER_FILE))
            val thumbs = if (media.any(::isVideo)) thumbIds(s, folderId) else emptyMap()
            media.map {
                val stored = (it.fileName ?: "").removePrefix(folderId)
                val display = stored.replaceFirst(STAMP, "")
                DriveFile(
                    id = it.fileId,
                    name = display,
                    storedName = stored,
                    mimeType = it.contentType,
                    createdTime = iso(it.uploadTimestamp),
                    commentCount = counts[stored] ?: counts[display] ?: 0,
                    thumbId = if (isVideo(it)) thumbs[stored] else null
                )
            }
        }

    /** Maps the stored media name (without album prefix) to the fileId of its thumbnail. */
    private suspend fun thumbIds(s: B2Session, folderId: String): Map<String, String> {
        val prefix = folderId + THUMBS_DIR + "/"
        val files = try {
            listAll(s, prefix, limit = 10_000, delimiter = null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return emptyMap()
        }
        val out = HashMap<String, String>()
        for (f in files) {
            val name = f.fileName ?: continue
            val id = f.fileId ?: continue
            if (f.action != "upload") continue
            out[name.removePrefix(prefix).removeSuffix(".jpg")] = id
        }
        return out
    }

    /**
     * Comment counts for one album, keyed by the comments key (stored name or legacy name).
     * One listing call is enough because the count is saved as file info on each comments file.
     * Old comments files without that info are downloaded once to count them.
     */
    private suspend fun commentCounts(s: B2Session, folderId: String): Map<String, Int> {
        val prefix = folderId + COMMENTS_DIR + "/"
        val files = try {
            listAll(s, prefix, limit = 10_000, delimiter = null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return emptyMap()
        }
        val out = HashMap<String, Int>()
        for (f in files) {
            val fileName = f.fileName ?: continue
            if (f.action != "upload" || !fileName.endsWith(".json")) continue
            val key = fileName.removePrefix(prefix).removeSuffix(".json")
            val fromInfo = infoValue(f.fileInfo, INFO_COMMENT_COUNT)?.toIntOrNull()
            val count = fromInfo ?: try {
                val id = f.fileId
                if (id == null) 0 else readComments(s, id).size
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                0
            }
            out[key] = count
        }
        return out
    }

    suspend fun upload(context: Context, folderId: String, uri: Uri): DriveFile {
        val resolver: ContentResolver = context.applicationContext.contentResolver
        val name = displayName(resolver, uri) ?: "photo_${System.currentTimeMillis()}.jpg"
        val mime = resolver.getType(uri) ?: "image/jpeg"
        // Timestamp prefix avoids name collisions between two phones (e.g. IMG_0001.jpg).
        val stamped = System.currentTimeMillis().toString() + "_" + name
        val fullName = folderId + stamped

        val size = withContext(Dispatchers.IO) { fileSize(resolver, uri) }
        val stored = if (size > 0) {
            // Streamed from the Uri: large videos are never loaded into memory.
            putBody(fullName, UriRequestBody(resolver, uri, mime, size))
        } else {
            val bytes = withContext(Dispatchers.IO) {
                resolver.openInputStream(uri)?.use { it.readBytes() }
            } ?: throw java.io.IOException("Could not read the selected file")
            putFile(fullName, mime, bytes)
        }
        if (mime.startsWith("video/")) {
            uploadVideoThumb(context, folderId + THUMBS_DIR + "/" + stamped + ".jpg", uri)
        }
        return DriveFile(id = stored.fileId, name = name, mimeType = mime)
    }

    /** Best effort: a failed thumbnail never fails the video upload. */
    private suspend fun uploadVideoThumb(context: Context, thumbName: String, uri: Uri) {
        try {
            val jpeg = withContext(Dispatchers.IO) { videoThumbnail(context, uri) } ?: return
            putFile(thumbName, "image/jpeg", jpeg)
        } catch (e: CancellationException) {
            throw e
        } catch (ignored: Exception) {
        }
    }

    private fun videoThumbnail(context: Context, uri: Uri): ByteArray? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val frame = retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(0)
                ?: return null
            val scale = 640f / maxOf(frame.width, frame.height)
            val bmp = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    frame,
                    (frame.width * scale).toInt().coerceAtLeast(1),
                    (frame.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else frame
            ByteArrayOutputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
                out.toByteArray()
            }
        } catch (e: Exception) {
            null
        } finally {
            try {
                retriever.release()
            } catch (ignored: Exception) {
            }
        }
    }

    /** File size in bytes, or -1 if unknown. */
    private fun fileSize(resolver: ContentResolver, uri: Uri): Long {
        try {
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val i = c.getColumnIndex(OpenableColumns.SIZE)
                    if (i >= 0 && !c.isNull(i)) {
                        val v = c.getLong(i)
                        if (v > 0) return v
                    }
                }
            }
        } catch (ignored: Exception) {
        }
        return try {
            resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        } catch (e: Exception) {
            -1L
        }
    }

    suspend fun createFolder(
        context: Context,
        name: String,
        date: String? = null,
        location: String? = null
    ) {
        val clean = name.trim().replace("/", "-")
        if (clean.isEmpty()) return
        putFile("$clean/$PLACEHOLDER", "application/octet-stream", ByteArray(0), infoHeaders(date, location))

        // Put the new album at the top of the saved album order (best effort).
        val prefix = "$clean/"
        try {
            val currentIds = folders(context).mapNotNull { it.id }
            val newOrder = listOf(prefix) + currentIds.filter { it != prefix }
            saveFolderOrder(context, newOrder)
        } catch (e: CancellationException) {
            throw e
        } catch (ignored: Exception) {
            // If saving the order fails, the album is still created and appears at the end.
        }
    }

    /** Builds the B2 file-info headers for the album date/location (blank values are skipped). */
    private fun infoHeaders(date: String?, location: String?): Map<String, String> {
        val extra = mutableMapOf<String, String>()
        if (!date.isNullOrBlank()) extra["X-Bz-Info-$INFO_DATE"] = encodeValue(date.trim())
        if (!location.isNullOrBlank()) extra["X-Bz-Info-$INFO_LOCATION"] = encodeValue(location.trim())
        return extra
    }

    /** Thrown when renaming to a name that already belongs to another album. */
    class DuplicateAlbumException : IllegalStateException("Album name already exists")

    /**
     * Updates an album: name, date and location. A blank date/location clears that value.
     * If the name is unchanged only the placeholder is rewritten; otherwise the album is renamed.
     * Throws [DuplicateAlbumException] if the target name is already taken.
     */
    suspend fun updateFolder(
        context: Context,
        oldPrefix: String,
        newName: String,
        date: String,
        location: String
    ): Boolean {
        val clean = newName.trim().replace("/", "-")
        if (clean.isEmpty()) return false
        val newPrefix = "$clean/"
        if (oldPrefix == newPrefix) {
            updateFolderInfo(oldPrefix, date, location)
            return true
        }

        // Remember the current album order before renaming, so the renamed album keeps its position.
        val orderBefore: List<String> = try {
            folders(context).mapNotNull { it.id }
        } catch (e: CancellationException) {
            throw e
        } catch (ignored: Exception) {
            emptyList()
        }

        val renamed = renameFolder(oldPrefix, newPrefix, date, location)

        // Replace the old prefix with the new one at the same index (best effort).
        if (renamed && orderBefore.contains(oldPrefix)) {
            try {
                val newOrder = orderBefore.map { if (it == oldPrefix) newPrefix else it }
                saveFolderOrder(context, newOrder)
            } catch (e: CancellationException) {
                throw e
            } catch (ignored: Exception) {
                // The album is already renamed; if saving the order fails it just appears at the end.
            }
        }
        return renamed
    }


    /** Rewrites the placeholder of an album with new date/location and removes the old version. */
    private suspend fun updateFolderInfo(prefix: String, date: String, location: String) {
        val name = prefix + PLACEHOLDER
        val previousId = authed { s ->
            listAll(s, name, limit = 10, delimiter = null)
                .firstOrNull { it.fileName == name && it.action == "upload" }?.fileId
        }
        putFile(name, "application/octet-stream", ByteArray(0), infoHeaders(date, location))
        if (previousId != null) {
            try {
                authed { s ->
                    api.deleteFileVersion(
                        s.apiUrl + "/b2api/v2/b2_delete_file_version", s.token,
                        DeleteRequest(name, previousId)
                    )
                }
            } catch (ignored: Exception) {
            }
        }
    }

    /**
     * Renames an album by copying all files to the new prefix and deleting the old ones.
     * The photo order is preserved; the placeholder is written with the given date/location.
     */
    private suspend fun renameFolder(
        oldPrefix: String,
        newPrefix: String,
        date: String,
        location: String
    ): Boolean {
        authed { s ->
            // Same root listing pattern as folders().
            if (listAll(s, "").any { it.action == "folder" && it.fileName == newPrefix }) {
                throw DuplicateAlbumException()
            }

            val all = listAll(s, oldPrefix, limit = 100_000, delimiter = null)
            val orderedPhotos =
                sortPhotos(all.filter(::isImage), orderFor(s, all, oldPrefix + ORDER_FILE))

            val created = mutableListOf<Pair<String, String>>()
            val idMap = HashMap<String, String>()
            try {
                var placeholderDone = false
                for (f in all) {
                    val oldName = f.fileName ?: continue
                    val srcId = f.fileId ?: continue
                    if (oldName == oldPrefix + ORDER_FILE) continue
                    val newNameInFile = newPrefix + oldName.removePrefix(oldPrefix)

                    if (oldName == oldPrefix + PLACEHOLDER) {
                        // Re-upload the placeholder with the new date/location metadata.
                        putFile(
                            newNameInFile, "application/octet-stream", ByteArray(0),
                            infoHeaders(date, location)
                        ).fileId?.let { created.add(newNameInFile to it) }
                        placeholderDone = true
                        continue
                    }

                    val copied = api.copyFile(
                        s.apiUrl + "/b2api/v2/b2_copy_file", s.token,
                        CopyRequest(
                            sourceFileId = srcId,
                            fileName = newNameInFile
                        )
                    )
                    copied.fileId?.let {
                        created.add(newNameInFile to it)
                        idMap[srcId] = it
                    }
                }

                // Old albums may have no placeholder; create one if there is metadata to keep.
                if (!placeholderDone && (date.isNotBlank() || location.isNotBlank())) {
                    val name = newPrefix + PLACEHOLDER
                    putFile(name, "application/octet-stream", ByteArray(0), infoHeaders(date, location))
                        .fileId?.let { created.add(name to it) }
                }

                // Copies get new fileIds, so the order file must be rewritten with the new ids
                // to keep the same photo order.
                val newOrder = orderedPhotos.mapNotNull { idMap[it.fileId] }
                if (newOrder.isNotEmpty()) {
                    val bytes = Gson().toJson(newOrder).toByteArray(Charsets.UTF_8)
                    putFile(newPrefix + ORDER_FILE, "application/json", bytes)
                        .fileId?.let { created.add(newPrefix + ORDER_FILE to it) }
                }
            } catch (e: Exception) {
                // Best-effort cleanup so a failed rename does not leave a partial album behind.
                for ((name, id) in created) {
                    try {
                        api.deleteFileVersion(
                            s.apiUrl + "/b2api/v2/b2_delete_file_version", s.token,
                            DeleteRequest(name, id)
                        )
                    } catch (ignored: Exception) {
                    }
                }
                throw e
            }

            // Only start deleting the old album once the new one is complete.
            for (f in all) {
                val name = f.fileName ?: continue
                val id = f.fileId ?: continue
                api.deleteFileVersion(
                    s.apiUrl + "/b2api/v2/b2_delete_file_version", s.token,
                    DeleteRequest(name, id)
                )
            }
        }
        return true
    }

    /**
     * Deletes the given items and returns how many were removed.
     * An id ending with "/" is an album prefix (all files under it are deleted),
     * any other id is a single B2 fileId.
     */
    suspend fun delete(context: Context, ids: List<String>): Int {
        var count = 0
        for (id in ids) {
            try {
                if (id.endsWith("/")) deleteFolder(id) else deleteFile(id)
                count++
            } catch (ignored: Exception) {
            }
        }
        return count
    }

    private suspend fun deleteFile(fileId: String) {
        authed { s ->
            val info = api.getFileInfo(
                s.apiUrl + "/b2api/v2/b2_get_file_info", s.token, FileInfoRequest(fileId)
            )
            val fileName = info.fileName ?: throw IllegalStateException("No file name")
            api.deleteFileVersion(
                s.apiUrl + "/b2api/v2/b2_delete_file_version", s.token,
                DeleteRequest(fileName, fileId)
            )
            val slash = fileName.lastIndexOf('/')
            val prefix = if (slash >= 0) fileName.substring(0, slash + 1) else ""
            val shortName = fileName.substring(slash + 1)
            // Also remove this photo's comments file and video thumbnail (best effort).
            val related = listOf(
                commentsFileName(prefix, shortName),
                prefix + THUMBS_DIR + "/" + shortName + ".jpg"
            )
            for (relatedName in related) {
                try {
                    val found = listAll(s, relatedName, limit = 10, delimiter = null)
                        .filter { it.fileName == relatedName }
                    for (c in found) {
                        val cid = c.fileId ?: continue
                        api.deleteFileVersion(
                            s.apiUrl + "/b2api/v2/b2_delete_file_version", s.token,
                            DeleteRequest(relatedName, cid)
                        )
                    }
                } catch (ignored: Exception) {
                }
            }
        }
    }


    private suspend fun deleteFolder(prefix: String) {
        authed { s ->
            // No delimiter: list every file under the prefix, including placeholder and order file.
            val all = listAll(s, prefix, limit = 100_000, delimiter = null)
            for (f in all) {
                val name = f.fileName ?: continue
                val id = f.fileId ?: continue
                api.deleteFileVersion(
                    s.apiUrl + "/b2api/v2/b2_delete_file_version", s.token,
                    DeleteRequest(name, id)
                )
            }
        }
    }

    /**
     * Loads comments for an image. Comments are keyed by the stored name (with timestamp),
     * so two photos with the same original name never share comments.
     * [legacyName] is the old key (name without timestamp) used only as a read fallback.
     * Throws on network/parse errors instead of returning an empty list.
     */
    suspend fun loadComments(
        folderId: String,
        storedName: String,
        legacyName: String? = null
    ): List<Comment> = authed { s -> fetchComments(s, folderId, storedName, legacyName) }

    /** Adds a comment to an image. Fails (throws) if the existing comments cannot be read. */
    suspend fun addComment(
        folderId: String,
        storedName: String,
        comment: Comment,
        legacyName: String? = null
    ): List<Comment> = authed { s ->
        val comments = fetchComments(s, folderId, storedName, legacyName).toMutableList()
        comments.add(comment)
        saveComments(s, folderId, storedName, comments)
        comments
    }

    /** Deletes a comment by its id. Fails (throws) if the existing comments cannot be read. */
    suspend fun deleteComment(
        folderId: String,
        storedName: String,
        commentId: String,
        legacyName: String? = null
    ): List<Comment> = authed { s ->
        val comments = fetchComments(s, folderId, storedName, legacyName)
        val remaining = comments.filter { it.id != commentId }
        if (remaining.size != comments.size) {
            saveComments(s, folderId, storedName, remaining)
        }
        remaining
    }

    /** Returns the B2 metadata (size, type, upload time) of one file. */
    suspend fun fileInfo(fileId: String): B2File = authed { s ->
        api.getFileInfo(
            s.apiUrl + "/b2api/v2/b2_get_file_info", s.token, FileInfoRequest(fileId)
        )
    }

    private fun commentsFileName(folderId: String, name: String): String =
        "$folderId$COMMENTS_DIR/$name.json"

    /** Reads the comments file (new key first, then the legacy key). Empty only if no file exists. */
    private suspend fun fetchComments(
        s: B2Session,
        folderId: String,
        storedName: String,
        legacyName: String?
    ): List<Comment> {
        val candidates = listOfNotNull(
            commentsFileName(folderId, storedName),
            legacyName?.let { commentsFileName(folderId, it) }
        ).distinct()
        for (name in candidates) {
            val fileId = listAll(s, name, limit = 10, delimiter = null)
                .firstOrNull { it.fileName == name && it.action == "upload" }
                ?.fileId
                ?: continue
            // Old comments have no id; give them a stable one so they can be deleted by id.
            return readComments(s, fileId).map { c ->
                if (c.id.isBlank()) c.copy(id = "legacy-${c.timestamp}-${(c.author + c.text).hashCode()}") else c
            }
        }
        return emptyList()
    }

    private suspend fun saveComments(
        s: B2Session,
        folderId: String,
        storedName: String,
        comments: List<Comment>
    ) {
        val fileName = commentsFileName(folderId, storedName)
        val bytes = Gson().toJson(CommentsFile(comments)).toByteArray(Charsets.UTF_8)
        val previousId = listAll(s, fileName, limit = 10, delimiter = null)
            .firstOrNull { it.fileName == fileName }?.fileId
        // The comment count is stored as file info so the photo list can show it without downloads.
        putFile(
            fileName,
            "application/json",
            bytes,
            mapOf("X-Bz-Info-$INFO_COMMENT_COUNT" to comments.size.toString())
        )
        if (previousId != null) {
            try {
                api.deleteFileVersion(
                    s.apiUrl + "/b2api/v2/b2_delete_file_version", s.token,
                    DeleteRequest(fileName, previousId)
                )
            } catch (ignored: Exception) {
            }
        }
    }

    /** Downloads and parses a comments file. Throws on any failure so callers never overwrite with partial data. */
    private suspend fun readComments(s: B2Session, fileId: String): List<Comment> =
        withContext(Dispatchers.IO) {
            val url = s.downloadUrl + "/b2api/v2/b2_download_file_by_id?fileId=" + fileId
            val request = Request.Builder().url(url).header("Authorization", s.token).build()
            http.newCall(request).execute().use { response ->
                if (response.code == 401) {
                    // Let authed() refresh the token and retry.
                    throw HttpException(retrofit2.Response.error<Any>(401, "".toResponseBody(null)))
                }
                if (!response.isSuccessful) {
                    throw java.io.IOException("Could not read comments (HTTP ${response.code})")
                }
                val text = response.body?.string().orEmpty()
                Gson().fromJson(text, CommentsFile::class.java)?.comments ?: emptyList()
            }
        }

    private suspend fun putFile(
        fileName: String,
        mime: String,
        bytes: ByteArray,
        extraHeaders: Map<String, String> = emptyMap()
    ): B2File = putBody(fileName, bytes.toRequestBody(mime.toMediaTypeOrNull()), extraHeaders)

    private suspend fun putBody(
        fileName: String,
        body: RequestBody,
        extraHeaders: Map<String, String> = emptyMap()
    ): B2File {
        var lastError: Exception? = null
        repeat(3) { attempt ->
            try {
                return authed { s ->
                    val target = api.getUploadUrl(
                        s.apiUrl + "/b2api/v2/b2_get_upload_url", s.token, UploadUrlRequest(s.bucketId)
                    )
                    api.upload(
                        target.uploadUrl ?: throw IllegalStateException("No upload url"),
                        target.authorizationToken ?: throw IllegalStateException("No upload token"),
                        encodeName(fileName),
                        "do_not_verify",
                        extraHeaders,
                        body
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: java.io.IOException) {
                lastError = e
                kotlinx.coroutines.delay(1000L * (attempt + 1))
            }
        }
        throw lastError ?: java.io.IOException("Upload failed")
    }

    private suspend fun listAll(
        s: B2Session,
        prefix: String,
        limit: Int = 5000,
        delimiter: String? = "/"
    ): List<B2File> {
        val out = mutableListOf<B2File>()
        var start: String? = null
        while (out.size < limit) {
            val page = api.listFileNames(
                s.apiUrl + "/b2api/v2/b2_list_file_names",
                s.token,
                ListRequest(
                    bucketId = s.bucketId,
                    prefix = prefix,
                    delimiter = delimiter,
                    startFileName = start
                )
            )
            out.addAll(page.files.orEmpty())
            start = page.nextFileName ?: break
        }
        return out
    }

    /** Photos and videos stored directly in the album (thumbnails and comments are excluded). */
    private fun isImage(f: B2File): Boolean {
        val type = f.contentType ?: return false
        if (f.action != "upload") return false
        if ((f.fileName ?: "").contains("/$THUMBS_DIR/")) return false
        return type.startsWith("image/") || type.startsWith("video/")
    }

    private fun isVideo(f: B2File): Boolean = f.contentType?.startsWith("video/") == true

    private fun encodeName(name: String): String =
        URLEncoder.encode(name, "UTF-8").replace("+", "%20").replace("%2F", "/")

    /** Header values must be percent-encoded (supports non-Latin text). */
    private fun encodeValue(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    /** Reads a file-info value (case-insensitive key) and decodes it defensively. */
    private fun infoValue(info: Map<String, String>?, key: String): String? {
        val raw = info?.entries?.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
            ?: return null
        val decoded = try {
            URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")
        } catch (e: Exception) {
            raw
        }
        return decoded.takeIf { it.isNotBlank() }
    }

    private fun iso(ts: Long?): String? {
        if (ts == null) return null
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(ts))
    }

    private fun displayName(resolver: ContentResolver, uri: Uri): String? = try {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
            } else {
                null
            }
        }
    } catch (ignored: Exception) {
        null
    }

    /** Runs the call with a valid session; re-authorizes once if the token expired (HTTP 401). */
    private suspend fun <T> authed(block: suspend (B2Session) -> T): T {
        val first = TokenManager.session()
        return try {
            block(first)
        } catch (e: HttpException) {
            if (e.code() == 401) {
                TokenManager.invalidate()
                block(TokenManager.session())
            } else {
                throw e
            }
        }
    }
}


/** Streams a content Uri straight to the network (no full copy in memory). */
private class UriRequestBody(
    private val resolver: ContentResolver,
    private val uri: Uri,
    private val mime: String,
    private val size: Long
) : RequestBody() {
    override fun contentType(): MediaType? = mime.toMediaTypeOrNull()
    override fun contentLength(): Long = size
    override fun writeTo(sink: BufferedSink) {
        val input = resolver.openInputStream(uri)
            ?: throw java.io.IOException("Could not read the selected file")
        input.use { sink.writeAll(it.source()) }
    }
}