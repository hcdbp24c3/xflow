package com.alchemistaloha.xflow.data.download

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import com.alchemistaloha.xflow.core.client.X_MOBILE_USER_AGENT
import com.alchemistaloha.xflow.core.download.DownloadLogic
import com.alchemistaloha.xflow.core.model.Tweet
import com.alchemistaloha.xflow.core.util.AppLogger
import com.alchemistaloha.xflow.player.MediaCache
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response

/**
 * Saves post media and rendered text cards into the public gallery
 * (Movies/XFlow, Pictures/XFlow) through MediaStore. Android 10+ needs no
 * permission; older versions are gated by the caller asking for
 * WRITE_EXTERNAL_STORAGE first. A failed or cancelled save deletes its
 * pending entry, so no half-written file is left behind.
 */
object MediaDownloader {
    private val mutableActive = MutableStateFlow<Set<String>>(emptySet())
    val active: StateFlow<Set<String>> = mutableActive

    fun isActive(key: String): Boolean = key in mutableActive.value

    private fun begin(key: String): Boolean {
        synchronized(mutableActive) {
            if (key in mutableActive.value) return false
            mutableActive.value = mutableActive.value + key
            return true
        }
    }

    private fun end(key: String) {
        synchronized(mutableActive) { mutableActive.value = mutableActive.value - key }
    }

    /** Downloads [url] into the gallery. Returns the display path, e.g. `Movies/XFlow/name.mp4`. */
    suspend fun download(
        context: Context,
        key: String,
        url: String,
        fileName: String,
        mimeType: String,
        video: Boolean,
    ): String {
        if (!begin(key)) throw IllegalStateException("Already downloading")
        try {
            return withContext(Dispatchers.IO) {
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", X_MOBILE_USER_AGENT)
                    .build()
                execute(request).use { response ->
                    if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}")
                    val body = response.body ?: throw IllegalStateException("Empty response")
                    val mime = DownloadLogic.mimeType(
                        fileName.substringAfterLast('.', ""),
                        response.header("Content-Type"),
                    ).ifEmpty { mimeType }
                    var written = 0L
                    val path = saveToGallery(context, fileName, mime, video) { out ->
                        body.byteStream().use { input ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = input.read(buffer)
                                if (read < 0) break
                                out.write(buffer, 0, read)
                                written += read
                            }
                        }
                    }
                    if (written <= 0L) throw IllegalStateException("Empty file")
                    path
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.log("XFLOW: Download failed (${e::class.simpleName})")
            throw e
        } finally {
            end(key)
        }
    }

    /** Renders [text] (the text currently shown, translation included) as a PNG card. */
    suspend fun saveTextCard(context: Context, key: String, tweet: Tweet, text: String): String {
        if (!begin(key)) throw IllegalStateException("Already saving")
        try {
            return withContext(Dispatchers.IO) {
                val bitmap = renderTextCard(tweet, text)
                try {
                    val name = DownloadLogic.fileName(tweet.userHandle, tweet.id, "png")
                    saveToGallery(context, name, "image/png", video = false) { out ->
                        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                            throw IllegalStateException("Could not encode image")
                        }
                    }
                } finally {
                    bitmap.recycle()
                }
            }
        } finally {
            end(key)
        }
    }

    private suspend fun execute(request: Request): Response = suspendCancellableCoroutine { cont ->
        val call = MediaCache.httpClient.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) cont.resume(response) else response.close()
            }
        })
    }

    private suspend fun saveToGallery(
        context: Context,
        fileName: String,
        mimeType: String,
        video: Boolean,
        write: suspend (OutputStream) -> Unit,
    ): String {
        val folder = if (video) "Movies/XFlow" else "Pictures/XFlow"
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveScoped(context, fileName, mimeType, video, folder, write)
        } else {
            saveLegacy(fileName, mimeType, video, folder, write)
        }
    }

    private suspend fun saveScoped(
        context: Context,
        fileName: String,
        mimeType: String,
        video: Boolean,
        folder: String,
        write: suspend (OutputStream) -> Unit,
    ): String {
        val resolver = context.contentResolver
        val collection = if (video) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri: Uri = resolver.insert(collection, values)
            ?: throw IllegalStateException("MediaStore refused the file")
        try {
            val out = resolver.openOutputStream(uri, "w")
                ?: throw IllegalStateException("Could not open the file")
            out.use { write(it) }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return "$folder/$fileName"
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    private suspend fun saveLegacy(
        fileName: String,
        mimeType: String,
        video: Boolean,
        folder: String,
        write: suspend (OutputStream) -> Unit,
    ): String {
        val root = Environment.getExternalStoragePublicDirectory(
            if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES,
        )
        val dir = File(root, "XFlow")
        if (!dir.exists() && !dir.mkdirs()) throw IllegalStateException("Could not create $folder")
        var file = File(dir, fileName)
        if (file.exists()) {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            file = File(dir, fileName.substringBeforeLast('.') + "_$stamp." + fileName.substringAfterLast('.'))
        }
        try {
            FileOutputStream(file).use { write(it) }
            return "$folder/${file.name}"
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    // ---- text card -------------------------------------------------------

    private suspend fun renderTextCard(tweet: Tweet, text: String): Bitmap {
        val width = 1080
        val padding = 72
        val contentWidth = width - padding * 2
        val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = DownloadLogic.textCardFontPx(text.length)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        }
        val chrome = 380
        val maxBodyHeight = 4096 - chrome
        val lineHeight = (bodyPaint.textSize * 1.38f).toInt().coerceAtLeast(1)
        val maxLines = (maxBodyHeight / lineHeight).coerceAtLeast(1)
        val body = StaticLayout.Builder
            .obtain(text.ifBlank { " " }, 0, text.ifBlank { " " }.length, bodyPaint, contentWidth)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, 1.38f)
            .setIncludePad(false)
            .setMaxLines(maxLines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
        val height = DownloadLogic.textCardHeight(body.lineCount, lineHeight, chrome)
            .coerceAtLeast(chrome + body.height)
            .coerceAtMost(4096)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(16, 16, 20))
        val accent = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(29, 155, 240) }
        canvas.drawRect(0f, 0f, width.toFloat(), 10f, accent)

        val avatarSize = 104f
        val avatarTop = 64f
        val avatar = fetchAvatar(tweet.userAvatarUrlHighRes ?: tweet.userAvatarUrl)
        if (avatar != null) {
            val clip = Path().apply {
                addCircle(padding + avatarSize / 2, avatarTop + avatarSize / 2, avatarSize / 2, Path.Direction.CW)
            }
            canvas.save()
            canvas.clipPath(clip)
            canvas.drawBitmap(
                avatar,
                null,
                RectF(padding.toFloat(), avatarTop, padding + avatarSize, avatarTop + avatarSize),
                Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG),
            )
            canvas.restore()
            avatar.recycle()
        } else {
            canvas.drawCircle(padding + avatarSize / 2, avatarTop + avatarSize / 2, avatarSize / 2, accent)
            val initial = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 48f
                typeface = Typeface.DEFAULT_BOLD
                textAlign = Paint.Align.CENTER
            }
            val letter = tweet.userHandle.trimStart('@').firstOrNull()?.uppercase() ?: "X"
            canvas.drawText(letter, padding + avatarSize / 2, avatarTop + avatarSize / 2 + 17f, initial)
        }

        val namePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 42f
            typeface = Typeface.DEFAULT_BOLD
        }
        val metaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(170, 175, 185)
            textSize = 32f
        }
        val textX = padding + avatarSize + 28f
        val handle = if (tweet.userHandle.startsWith("@")) tweet.userHandle else "@${tweet.userHandle}"
        canvas.drawText(ellipsize(handle, namePaint, width - textX - padding), textX, avatarTop + 44f, namePaint)
        val date = tweet.createdAtMillis?.let {
            SimpleDateFormat("MMM d, yyyy HH:mm", Locale.getDefault()).format(Date(it))
        } ?: ""
        if (date.isNotEmpty()) canvas.drawText(date, textX, avatarTop + 92f, metaPaint)

        val dividerY = avatarTop + avatarSize + 44f
        val divider = Paint().apply { color = Color.rgb(45, 48, 56); strokeWidth = 2f }
        canvas.drawLine(padding.toFloat(), dividerY, (width - padding).toFloat(), dividerY, divider)

        canvas.save()
        canvas.translate(padding.toFloat(), dividerY + 40f)
        body.draw(canvas)
        canvas.restore()

        val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(130, 170, 220)
            textSize = 28f
        }
        val footer = DownloadLogic.postUrl(tweet.userHandle, tweet.id)
        canvas.drawText(
            ellipsize(footer, footerPaint, contentWidth.toFloat()),
            padding.toFloat(),
            height - 52f,
            footerPaint,
        )
        return bitmap
    }

    private fun ellipsize(text: String, paint: Paint, maxWidth: Float): String =
        TextUtils.ellipsize(text, TextPaint(paint), maxWidth, TextUtils.TruncateAt.END).toString()

    private suspend fun fetchAvatar(url: String?): Bitmap? {
        if (url.isNullOrBlank()) return null
        return try {
            val request = Request.Builder().url(url).header("User-Agent", X_MOBILE_USER_AGENT).build()
            execute(request).use { response ->
                if (!response.isSuccessful) return null
                val bytes = response.body?.bytes() ?: return null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= 208 && bounds.outHeight / (sample * 2) >= 208) {
                    sample *= 2
                }
                BitmapFactory.decodeByteArray(
                    bytes, 0, bytes.size,
                    BitmapFactory.Options().apply { inSampleSize = sample },
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }
}
