package com.autismprime.animationmaker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri

object BitmapUtils {

    /**
     * Reads just the width/height of the image at [uri] without loading pixels,
     * as displayed (i.e. swapped if the EXIF orientation turns it sideways).
     */
    fun readDimensions(context: Context, uri: Uri): Pair<Int, Int> {
        val (w, h) = readRawDimensions(context, uri)
        return if (isSideways(readOrientation(context, uri))) h to w else w to h
    }

    private fun readRawDimensions(context: Context, uri: Uri): Pair<Int, Int> {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, options)
        }
        return options.outWidth to options.outHeight
    }

    /** EXIF orientation of the image: cameras often store pixels unrotated plus this tag. */
    private fun readOrientation(context: Context, uri: Uri): Int = try {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            ExifInterface(stream).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
            )
        } ?: ExifInterface.ORIENTATION_NORMAL
    } catch (e: Exception) {
        ExifInterface.ORIENTATION_NORMAL
    }

    private fun isSideways(orientation: Int) = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90,
        ExifInterface.ORIENTATION_ROTATE_270,
        ExifInterface.ORIENTATION_TRANSPOSE,
        ExifInterface.ORIENTATION_TRANSVERSE -> true
        else -> false
    }

    private fun orientationMatrix(orientation: Int): Matrix? = when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> Matrix().apply { setScale(-1f, 1f) }
        ExifInterface.ORIENTATION_ROTATE_180 -> Matrix().apply { setRotate(180f) }
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> Matrix().apply { setScale(1f, -1f) }
        ExifInterface.ORIENTATION_TRANSPOSE -> Matrix().apply { setRotate(90f); postScale(-1f, 1f) }
        ExifInterface.ORIENTATION_ROTATE_90 -> Matrix().apply { setRotate(90f) }
        ExifInterface.ORIENTATION_TRANSVERSE -> Matrix().apply { setRotate(-90f); postScale(-1f, 1f) }
        ExifInterface.ORIENTATION_ROTATE_270 -> Matrix().apply { setRotate(-90f) }
        else -> null
    }

    /**
     * Decodes [uri] downsampled so its largest dimension is close to
     * [reqSize], to keep memory usage predictable regardless of the
     * original photo resolution.
     */
    fun decodeSampled(context: Context, uri: Uri, reqSize: Int): Bitmap? {
        val (w, h) = readRawDimensions(context, uri)
        if (w <= 0 || h <= 0) return null

        var sampleSize = 1
        var longSide = maxOf(w, h)
        while (longSide / 2 >= reqSize) {
            sampleSize *= 2
            longSide /= 2
        }

        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val decoded = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, options)
        } ?: return null

        // Apply the EXIF orientation so the image shows up the way the gallery shows it.
        val matrix = orientationMatrix(readOrientation(context, uri)) ?: return decoded
        val oriented = Bitmap.createBitmap(
            decoded, 0, 0, decoded.width, decoded.height, matrix, true
        )
        if (oriented !== decoded) decoded.recycle()
        return oriented
    }
}
