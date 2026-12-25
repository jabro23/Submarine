package app.submarine.data

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import java.io.File
import java.io.InputStream

internal fun legacyBounds(bytes: ByteArray) = BitmapFactory.Options().apply {
    inJustDecodeBounds = true
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, this)
}

private fun sample(options: BitmapFactory.Options, limit: Int): BitmapFactory.Options {
    require(options.outWidth > 0 && options.outHeight > 0)
    val side = maxOf(options.outWidth, options.outHeight)
    return BitmapFactory.Options().apply {
        inSampleSize = 1
        while (side / inSampleSize > limit) inSampleSize *= 2
    }
}

internal fun legacyBitmap(bytes: ByteArray, limit: Int): Bitmap =
    requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, sample(legacyBounds(bytes), limit)))

internal fun legacyBitmap(resolver: ContentResolver, uri: Uri, limit: Int) =
    legacyBitmap(limit) { requireNotNull(resolver.openInputStream(uri)) }

internal fun legacyBitmap(file: File, limit: Int) = legacyBitmap(limit) { file.inputStream() }

private fun legacyBitmap(limit: Int, open: () -> InputStream): Bitmap {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open().use { BitmapFactory.decodeStream(it, null, bounds) }
    val bitmap = open().use { requireNotNull(BitmapFactory.decodeStream(it, null, sample(bounds, limit))) }
    val rotation = runCatching {
        open().use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) }
    }.getOrDefault(1)
    val angle = when (rotation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> return bitmap
    }
    val matrix = Matrix().apply { postRotate(angle) }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true).also {
        if (it !== bitmap) bitmap.recycle()
    }
}
internal inline fun <T> withRetriever(block: (android.media.MediaMetadataRetriever) -> T): T {
    val retriever = android.media.MediaMetadataRetriever()
    try {
        return block(retriever)
    } finally {
        retriever.release()
    }
}

internal fun scaledFrame(retriever: android.media.MediaMetadataRetriever, time: Long, option: Int,
                         width: Int, height: Int): Bitmap? {
    if (android.os.Build.VERSION.SDK_INT >= 27) {
        return retriever.getScaledFrameAtTime(time, option, width, height)
    }
    val frame = retriever.getFrameAtTime(time, option) ?: return null
    val scale = minOf(1f, width.toFloat() / frame.width, height.toFloat() / frame.height)
    return Bitmap.createScaledBitmap(frame, (frame.width * scale).toInt().coerceAtLeast(1),
        (frame.height * scale).toInt().coerceAtLeast(1), true).also {
        if (it !== frame) frame.recycle()
    }
}
