package com.example.spinoverlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Keeps the user's chosen image in app-private storage (filesDir) as a PNG, so the
 * alpha channel is preserved and the original URI permission is not needed later.
 * Nothing is bundled with the app and nothing leaves the device.
 */
object ImageStorage {

    private const val FILE_NAME = "overlay_image.png"

    /** Imported images are downsampled so their longest side is at most this many pixels. */
    const val MAX_STORED_SIDE = 1024

    fun imageFile(context: Context): File = File(context.filesDir, FILE_NAME)

    fun hasImage(context: Context): Boolean {
        val file = imageFile(context)
        return file.isFile && file.length() > 0L
    }

    /**
     * Copies [uri] into private storage. Safe against OOM: the image is first measured
     * (bounds only), decoded with a power-of-two inSampleSize, then scaled to the final size.
     * Must be called off the main thread. Returns false on any failure and leaves the
     * previously stored image untouched.
     */
    fun importFromUri(context: Context, uri: Uri): Boolean {
        val resolver = context.contentResolver
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val boundsStream = resolver.openInputStream(uri) ?: return false
            boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false

            val options = BitmapFactory.Options().apply {
                inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, MAX_STORED_SIDE)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decodeStream = resolver.openInputStream(uri) ?: return false
            val decoded = decodeStream.use { BitmapFactory.decodeStream(it, null, options) }
                ?: return false

            val scaled = scaleDownIfNeeded(decoded, MAX_STORED_SIDE)
            val tmp = File(context.filesDir, "$FILE_NAME.tmp")
            val written = try {
                FileOutputStream(tmp).use { scaled.compress(Bitmap.CompressFormat.PNG, 100, it) }
            } finally {
                if (scaled !== decoded) scaled.recycle()
                decoded.recycle()
            }
            if (!written) {
                tmp.delete()
                return false
            }

            val dest = imageFile(context)
            if (!tmp.renameTo(dest)) {
                dest.delete()
                if (!tmp.renameTo(dest)) {
                    tmp.delete()
                    return false
                }
            }
            true
        } catch (e: IOException) {
            false
        } catch (e: SecurityException) {
            false
        } catch (e: OutOfMemoryError) {
            false
        }
    }

    /**
     * Decodes the stored image, downsampled so the longest side is not much larger than
     * [maxSide]. Returns null when there is no image or decoding fails.
     */
    fun loadBitmap(context: Context, maxSide: Int): Bitmap? {
        val file = imageFile(context)
        if (!file.isFile) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val options = BitmapFactory.Options().apply {
                inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, maxSide)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(file.path, options)
        } catch (e: OutOfMemoryError) {
            null
        }
    }

    /** Largest power of two that still leaves the longest side >= [maxSide]. */
    private fun sampleSizeFor(width: Int, height: Int, maxSide: Int): Int {
        val longest = max(width, height)
        var sample = 1
        while (longest / (sample * 2) >= maxSide) sample *= 2
        return sample
    }

    private fun scaleDownIfNeeded(bitmap: Bitmap, maxSide: Int): Bitmap {
        val longest = max(bitmap.width, bitmap.height)
        if (longest <= maxSide) return bitmap
        val factor = maxSide.toFloat() / longest
        val w = max(1, (bitmap.width * factor).roundToInt())
        val h = max(1, (bitmap.height * factor).roundToInt())
        return Bitmap.createScaledBitmap(bitmap, w, h, true)
    }
}
