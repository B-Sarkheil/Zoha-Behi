package com.behi.zoha

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.MediaController
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.VideoView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.behi.zoha.drive.Comment
import com.behi.zoha.drive.DriveRepo
import com.behi.zoha.drive.TokenManager
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.UUID
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.text.format.Formatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class ViewerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_FILE_ID = "file_id"
        const val EXTRA_FILE_NAME = "file_name"
        const val EXTRA_STORED_NAME = "stored_name"
        const val EXTRA_FOLDER_ID = "folder_id"
        private const val PREFS = "zoha_prefs"
        private const val KEY_AUTHOR = "author_name"
        const val EXTRA_IDS = "ids"
        const val EXTRA_NAMES = "names"
        const val EXTRA_STORED_NAMES = "stored_names"
        const val EXTRA_MIMES = "mimes"
        const val EXTRA_INDEX = "index"
    }

    private lateinit var fileId: String

    // Display name; also the legacy comments key (name without timestamp).
    private lateinit var fileName: String

    // Full stored name without the album prefix; the unique comments key.
    private lateinit var storedName: String
    private lateinit var folderId: String
    private var comments: List<Comment> = emptyList()
    private lateinit var adapter: CommentAdapter
    private lateinit var behavior: BottomSheetBehavior<View>
    private lateinit var commentsRecycler: RecyclerView
    private lateinit var commentsTitle: TextView
    private lateinit var commentsEmpty: TextView
    private lateinit var sendButton: MaterialButton
    private lateinit var progress: ProgressBar
    private var ids: List<String> = emptyList()
    private var names: List<String> = emptyList()
    private var storedNames: List<String> = emptyList()
    private var mimes: List<String> = emptyList()
    private var index = 0
    private lateinit var image: ZoomImageView
    private lateinit var video: VideoView
    private lateinit var mediaController: MediaController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_viewer)
        fileId = intent.getStringExtra(EXTRA_FILE_ID) ?: ""
        fileName = intent.getStringExtra(EXTRA_FILE_NAME) ?: getString(R.string.untitled)
        storedName = intent.getStringExtra(EXTRA_STORED_NAME)?.takeIf { it.isNotEmpty() } ?: fileName
        folderId = intent.getStringExtra(EXTRA_FOLDER_ID) ?: ""
        title = fileName

        image = findViewById(R.id.image)
        video = findViewById(R.id.video)
        progress = findViewById(R.id.progress)
        mediaController = MediaController(this)
        video.setMediaController(mediaController)

        ids = intent.getStringArrayListExtra(EXTRA_IDS) ?: arrayListOf(fileId)
        names = intent.getStringArrayListExtra(EXTRA_NAMES) ?: arrayListOf(fileName)
        storedNames = intent.getStringArrayListExtra(EXTRA_STORED_NAMES) ?: arrayListOf(storedName)
        mimes = intent.getStringArrayListExtra(EXTRA_MIMES) ?: arrayListOf("")
        index = intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, ids.size - 1)

        // Swipe left = next photo, swipe right = previous photo (only when the picture is not zoomed).
        image.onSwipe = { direction -> showAt(index + direction) }

        // Tap on the picture closes the comments sheet (and hides the keyboard).
        image.onTap = {
            if (behavior.state == BottomSheetBehavior.STATE_EXPANDED) {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.hideSoftInputFromWindow(image.windowToken, 0)
                behavior.state = BottomSheetBehavior.STATE_COLLAPSED
            }
        }

        // Videos: swipe left/right switches item, tap closes the comments sheet or toggles the video controls.
        val videoGestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (behavior.state == BottomSheetBehavior.STATE_EXPANDED) {
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.hideSoftInputFromWindow(video.windowToken, 0)
                    behavior.state = BottomSheetBehavior.STATE_COLLAPSED
                } else if (mediaController.isShowing) {
                    mediaController.hide()
                } else {
                    mediaController.show(3000)
                }
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (e1 == null) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                if (Math.abs(dx) < 120 || Math.abs(dx) < Math.abs(dy)) return false
                showAt(if (dx < 0) index + 1 else index - 1)
                return true
            }
        })
        video.setOnTouchListener { _, ev -> videoGestures.onTouchEvent(ev) }

        // The sheet stays collapsed to its header (peek height set in the layout); tap the header to open.
        behavior = BottomSheetBehavior.from(findViewById<View>(R.id.bottomSheet))
        behavior.state = BottomSheetBehavior.STATE_COLLAPSED
        findViewById<View>(R.id.commentsHeader).setOnClickListener {
            behavior.state =
                if (behavior.state == BottomSheetBehavior.STATE_EXPANDED) {
                    BottomSheetBehavior.STATE_COLLAPSED
                } else {
                    BottomSheetBehavior.STATE_EXPANDED
                }
        }

        commentsTitle = findViewById(R.id.commentsTitle)
        commentsEmpty = findViewById(R.id.commentsEmpty)
        sendButton = findViewById(R.id.btnSendComment)
        commentsRecycler = findViewById(R.id.commentsRecycler)
        adapter = CommentAdapter(comments) { id -> deleteComment(id) }
        commentsRecycler.layoutManager = LinearLayoutManager(this)
        commentsRecycler.adapter = adapter
        renderComments()

        val commentInput = findViewById<TextInputEditText>(R.id.commentInput)
        sendButton.setOnClickListener { addComment(commentInput) }

        lifecycleScope.launch {
            try {
                TokenManager.get(this@ViewerActivity)
            } catch (ignored: Exception) {
            }
            showMedia()
            loadComments()
        }
    }

    private fun isVideoAt(i: Int): Boolean = mimes.getOrNull(i)?.startsWith("video/") == true

    override fun onPause() {
        super.onPause()
        if (isVideoAt(index) && video.isPlaying) video.pause()
    }

    override fun onDestroy() {
        video.stopPlayback()
        super.onDestroy()
    }

    // ---- Comment author (name is stored per phone) ----

    private fun authorName(): String? =
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_AUTHOR, null)
            ?.takeIf { it.isNotBlank() }

    /** Asks for the name shown on this phone's comments; [onDone] runs after it was saved. */
    private fun promptAuthorName(onDone: (() -> Unit)? = null) {
        val edit = EditText(this).apply {
            hint = getString(R.string.your_name_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            maxLines = 1
            setText(authorName().orEmpty())
            setSelection(text.length)
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val container = FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(edit)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.name_dialog_title)
            .setView(container)
            .setPositiveButton(R.string.save) { _, _ ->
                val name = edit.text.toString().trim()
                if (name.isNotEmpty()) {
                    getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit().putString(KEY_AUTHOR, name).apply()
                    onDone?.invoke()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_viewer, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_change_name -> {
                promptAuthorName()
                true
            }
            R.id.action_delete -> {
                confirmDelete()
                true
            }
            R.id.action_info -> {
                showInfo()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    // Back collapses the comments sheet first, then closes the screen.
    override fun onBackPressed() {
        if (behavior.state == BottomSheetBehavior.STATE_EXPANDED) {
            behavior.state = BottomSheetBehavior.STATE_COLLAPSED
        } else {
            super.onBackPressed()
        }
    }

    private fun renderComments() {
        adapter.updateComments(comments)
        commentsTitle.text = getString(R.string.comments_with_count, comments.size)
        commentsEmpty.visibility = if (comments.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun reportError(resId: Int, e: Exception) {
        Ui.toast(this, getString(resId, e.message ?: e.javaClass.simpleName))
    }

    private fun loadComments() {
        val requestedKey = storedName
        lifecycleScope.launch {
            try {
                val loaded = DriveRepo.loadComments(folderId, requestedKey, fileName)
                // Ignore the result if the user already moved to another photo.
                if (requestedKey == storedName) {
                    comments = loaded
                    renderComments()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(R.string.comments_load_failed, e)
            }
        }
    }

    private fun addComment(input: TextInputEditText) {
        val text = input.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        val author = authorName()
        if (author == null) {
            // First comment on this phone: ask for a name, then send.
            promptAuthorName { addComment(input) }
            return
        }
        sendButton.isEnabled = false
        lifecycleScope.launch {
            try {
                comments = DriveRepo.addComment(folderId, storedName, Comment(text = text, author = author, id = UUID.randomUUID().toString()), fileName)
                // Clear the input only after the comment was really saved.
                input.text?.clear()
                renderComments()
                commentsRecycler.scrollToPosition(comments.size - 1)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(R.string.comment_send_failed, e)
            } finally {
                sendButton.isEnabled = true
            }
        }
    }

    private fun deleteComment(commentId: String) {
        lifecycleScope.launch {
            try {
                comments = DriveRepo.deleteComment(folderId, storedName, commentId, fileName)
                renderComments()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(R.string.comment_delete_failed, e)
            }
        }
    }

    // Up button: just close this screen so the album list keeps its folder extras.
    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    /** Switches to another photo of the album; ignored at the first/last photo. */
    private fun showAt(newIndex: Int) {
        if (newIndex !in ids.indices || newIndex == index) return
        index = newIndex
        fileId = ids[index]
        fileName = names[index].ifEmpty { getString(R.string.untitled) }
        storedName = storedNames[index].ifEmpty { fileName }
        title = fileName

        comments = emptyList()
        renderComments()
        progress.visibility = View.VISIBLE
        showMedia()
        loadComments()
    }

    /** Shows the current item as a photo or as a video, depending on its type. */
    private fun showMedia() {
        if (isVideoAt(index)) showVideo() else showPhoto()
    }

    private fun showVideo() {
        mediaController.hide()
        Glide.with(this).clear(image)
        image.visibility = View.GONE
        video.stopPlayback()
        video.visibility = View.VISIBLE
        progress.visibility = View.VISIBLE

        video.setOnPreparedListener {
            progress.visibility = View.GONE
            video.start()
        }
        video.setOnErrorListener { _, _, _ ->
            progress.visibility = View.GONE
            Ui.toast(this, getString(R.string.video_play_failed))
            true
        }
        // B2 expects the raw token in the Authorization header (no "Bearer" prefix).
        val token = TokenManager.peek()
        val headers = if (token != null) mapOf("Authorization" to token) else emptyMap()
        video.setVideoURI(Uri.parse(DriveRepo.mediaUrl(fileId)), headers)
    }

    private fun showPhoto() {
        video.stopPlayback()
        video.visibility = View.GONE
        image.visibility = View.VISIBLE
        Glide.with(this)
            .load(AuthImageLoader.model(fileId))
            .override(2400, 2400)
            .listener(object : RequestListener<Drawable> {
                override fun onLoadFailed(
                    e: GlideException?,
                    model: Any?,
                    target: Target<Drawable>,
                    isFirstResource: Boolean
                ): Boolean {
                    progress.visibility = View.GONE
                    return false
                }

                override fun onResourceReady(
                    resource: Drawable,
                    model: Any,
                    target: Target<Drawable>,
                    dataSource: DataSource,
                    isFirstResource: Boolean
                ): Boolean {
                    progress.visibility = View.GONE
                    return false
                }
            })
            .into(image)
    }

    /** Shows name, size, dimensions, type and upload time of the current photo. */
    private fun showInfo() {
        val currentId = fileId
        val currentName = fileName
        val isVideo = isVideoAt(index)
        val model = AuthImageLoader.model(currentId)
        val progressDialog = Ui.progress(this, getString(R.string.loading))
        lifecycleScope.launch {
            try {
                val info = DriveRepo.fileInfo(currentId)
                val dimensions = withContext(Dispatchers.IO) {
                    if (isVideo) readVideoDimensions(currentId) else readDimensions(model)
                }
                val unknown = getString(R.string.info_unknown)

                val size = info.contentLength?.let {
                    Formatter.formatShortFileSize(this@ViewerActivity, it) + " ($it bytes)"
                } ?: unknown

                val uploaded = info.uploadTimestamp?.let { ts ->
                    val cal = java.util.Calendar.getInstance().apply { timeInMillis = ts }
                    val (jy, jm, jd) = JalaliDate.fromGregorian(
                        cal.get(java.util.Calendar.YEAR),
                        cal.get(java.util.Calendar.MONTH) + 1,
                        cal.get(java.util.Calendar.DAY_OF_MONTH)
                    )
                    "%04d/%02d/%02d %02d:%02d".format(
                        jy, jm, jd,
                        cal.get(java.util.Calendar.HOUR_OF_DAY),
                        cal.get(java.util.Calendar.MINUTE)
                    )
                } ?: unknown

                val message = listOf(
                    getString(R.string.info_name) + ": " + currentName,
                    getString(R.string.info_size) + ": " + size,
                    getString(R.string.info_dimensions) + ": " + (dimensions ?: unknown),
                    getString(R.string.info_type) + ": " + (info.contentType ?: unknown),
                    getString(R.string.info_uploaded) + ": " + uploaded
                ).joinToString("\n\n")

                progressDialog.dismiss()
                AlertDialog.Builder(this@ViewerActivity)
                    .setTitle(R.string.info_title)
                    .setMessage(message)
                    .setPositiveButton(R.string.close, null)
                    .show()
            } catch (e: CancellationException) {
                progressDialog.dismiss()
                throw e
            } catch (e: Exception) {
                progressDialog.dismiss()
                reportError(R.string.comments_load_failed, e)
            }
        }
    }

    /** Reads the real pixel size from the cached original file (EXIF rotation is respected). */
    private fun readDimensions(model: Any): String? = try {
        val file: File = Glide.with(applicationContext).downloadOnly().load(model).submit().get()
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        var w = opts.outWidth
        var h = opts.outHeight
        if (w <= 0 || h <= 0) {
            null
        } else {
            val orientation = try {
                ExifInterface(file.absolutePath)
                    .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            } catch (e: Exception) {
                ExifInterface.ORIENTATION_NORMAL
            }
            if (orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
                orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
                orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
                orientation == ExifInterface.ORIENTATION_TRANSVERSE
            ) {
                val t = w; w = h; h = t
            }
            "%d × %d px (%.1f MP)".format(w, h, w.toLong() * h / 1_000_000.0)
        }
    } catch (e: Exception) {
        null
    }

    /** Reads video size through range requests (the whole video is not downloaded). */
    private fun readVideoDimensions(id: String): String? {
        val retriever = MediaMetadataRetriever()
        return try {
            val headers = TokenManager.peek()?.let { mapOf("Authorization" to it) } ?: emptyMap()
            retriever.setDataSource(DriveRepo.mediaUrl(id), headers)
            var w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            var h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (w <= 0 || h <= 0) {
                null
            } else {
                if (rotation == 90 || rotation == 270) {
                    val t = w; w = h; h = t
                }
                "%d × %d px (%.1f MP)".format(w, h, w.toLong() * h / 1_000_000.0)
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

    private fun confirmDelete() {
        Ui.confirm(
            this,
            getString(R.string.delete_title),
            getString(R.string.delete_message),
            getString(R.string.delete)
        ) {
            lifecycleScope.launch {
                var deleted = false
                try {
                    deleted = DriveRepo.delete(this@ViewerActivity, listOf(fileId)) > 0
                } finally {
                    if (deleted) {
                        setResult(
                            Activity.RESULT_OK,
                            Intent().putExtra(ImageListActivity.EXTRA_DELETED, true)
                        )
                    }
                    finish()
                }
            }
        }
    }

    private class CommentAdapter(
        private var comments: List<Comment>,
        private val onDelete: (String) -> Unit
    ) : RecyclerView.Adapter<CommentAdapter.VH>() {

        fun updateComments(newComments: List<Comment>) {
            comments = newComments
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_comment, parent, false)
            return VH(view)
        }

        override fun getItemCount(): Int = comments.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val comment = comments[position]
            holder.author.text = comment.author
            holder.text.text = comment.text
            holder.time.text = comment.displayTime()
            holder.itemView.setOnLongClickListener {
                // Use the live adapter position, not the one captured at bind time.
                val pos = holder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnLongClickListener false
                val commentId = comments.getOrNull(pos)?.id ?: return@setOnLongClickListener false
                val ctx = holder.itemView.context
                Ui.confirm(
                    ctx,
                    ctx.getString(R.string.delete_comment_title),
                    ctx.getString(R.string.delete_comment_message),
                    ctx.getString(R.string.delete)
                ) { onDelete(commentId) }
                true
            }
        }

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val author: TextView = view.findViewById(R.id.commentAuthor)
            val text: TextView = view.findViewById(R.id.commentText)
            val time: TextView = view.findViewById(R.id.commentTime)
        }
    }
}
