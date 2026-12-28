package app.twopin.duo

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import coil3.SingletonImageLoader
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Precision
import coil3.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64

/** Photos and GIFs of the chat, in the app's private storage. */
object Files {
    private const val LONGEST_SIDE = 2048
    private const val FACE_SIDE = 256

    private lateinit var folder: File

    fun init(context: Context) {
        folder = File(context.filesDir, "media").apply { mkdirs() }
    }

    fun of(id: String) = File(folder, id)

    fun has(id: String) = of(id).exists()

    /** Complete or not at all, also if the app is ended meanwhile. */
    fun write(id: String, data: ByteArray) {
        val part = File(folder, "$id.part")
        part.outputStream().use {
            it.write(data)
            it.fd.sync()
        }
        if (!part.renameTo(of(id))) throw IOException("Could not store the photo")
    }

    fun delete(id: String) {
        of(id).delete()
    }

    fun keepOnly(ids: Set<String>) {
        folder.listFiles()?.forEach { if (it.name !in ids) it.delete() }
    }

    /**
     * Makes a photo from the gallery ready to be sent. It is scaled down and written anew, which leaves out
     * where and when it was taken. GIFs stay as they are.
     */
    suspend fun prepare(context: Context, uri: Uri): Media = withContext(Dispatchers.IO) {
        val start = ByteArray(6)
        val gif = context.contentResolver.openInputStream(uri)!!.use { it.read(start) == 6 && String(start).startsWith("GIF8") }
        if (gif) {
            val data = context.contentResolver.openInputStream(uri)!!.use { input ->
                val out = ByteArrayOutputStream()
                val part = ByteArray(65536)
                while (true) {
                    val n = input.read(part)
                    if (n < 0) break
                    out.write(part, 0, n)
                    if (out.size() > Sealed.MAX_FILE) throw IllegalArgumentException("This GIF is too large. The limit is 8 MB.")
                }
                out.toByteArray()
            }
            val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, size)
            store(data, size.outWidth, size.outHeight, true)
        } else {
            val full = load(context, uri, LONGEST_SIDE)
            val scale = minOf(1f, LONGEST_SIDE / maxOf(full.width, full.height).toFloat())
            val w = maxOf(1, (full.width * scale).toInt())
            val h = maxOf(1, (full.height * scale).toInt())
            store(jpeg(draw(full, w, h, 0f, 0f, scale)), w, h, false)
        }
    }

    /** The middle of the photo as a small square. */
    suspend fun prepareFace(context: Context, uri: Uri): Media = withContext(Dispatchers.IO) {
        val full = load(context, uri, FACE_SIDE * 4)
        val scale = FACE_SIDE / minOf(full.width, full.height).toFloat()
        val left = (FACE_SIDE - full.width * scale) / 2
        val top = (FACE_SIDE - full.height * scale) / 2
        store(jpeg(draw(full, FACE_SIDE, FACE_SIDE, left, top, scale)), FACE_SIDE, FACE_SIDE, false)
    }

    private suspend fun load(context: Context, uri: Uri, side: Int): Bitmap {
        val request = ImageRequest.Builder(context).data(uri).size(side).precision(Precision.INEXACT).allowHardware(false).build()
        return when (val result = SingletonImageLoader.get(context).execute(request)) {
            is SuccessResult -> result.image.toBitmap()
            is ErrorResult -> throw IllegalArgumentException("This photo cannot be opened.")
        }
    }

    private fun draw(from: Bitmap, w: Int, h: Int, left: Float, top: Float, scale: Float): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE) // JPEG has no transparency
        canvas.translate(left, top)
        canvas.scale(scale, scale)
        canvas.drawBitmap(from, 0f, 0f, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
        return out
    }

    private fun jpeg(b: Bitmap) = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()

    private fun store(data: ByteArray, w: Int, h: Int, gif: Boolean): Media {
        require(w > 0 && h > 0) { "This photo cannot be opened." }
        require(data.size <= Sealed.MAX_FILE) { "This photo is too large." }
        val random = SecureRandom()
        val id = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        val key = Base64.getEncoder().encodeToString(ByteArray(32).also(random::nextBytes))
        write(id, data)
        return Media(id, key, null, w, h, gif)
    }

    /** Copies a photo into the phone's gallery, album "TwoPin". */
    suspend fun saveToAlbum(context: Context, media: Media) = withContext(Dispatchers.IO) {
        val source = of(media.id!!)
        val type = if (media.gif) "image/gif" else "image/jpeg"
        val name = "TwoPin-${System.currentTimeMillis()}." + if (media.gif) "gif" else "jpg"
        if (Build.VERSION.SDK_INT < 29) {
            @Suppress("DEPRECATION")
            val album = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "TwoPin")
            album.mkdirs()
            val target = source.copyTo(File(album, name))
            MediaScannerConnection.scanFile(context, arrayOf(target.path), arrayOf(type), null)
            return@withContext
        }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, type)
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/TwoPin")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val target = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: throw IOException()
        try {
            resolver.openOutputStream(target)!!.use { out -> source.inputStream().use { it.copyTo(out) } }
            resolver.update(target, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(target, null, null)
            throw e
        }
    }
}
