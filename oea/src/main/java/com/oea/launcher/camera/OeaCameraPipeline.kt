package com.oea.launcher.camera

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.ColorMatrix
import android.graphics.Matrix
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.widget.ImageView
import androidx.exifinterface.media.ExifInterface
import com.oea.launcher.miniapps.OeaCameraApp
import com.oea.launcher.miniapps.OeaCameraApp.CaptureMode
import com.oea.launcher.miniapps.OeaCameraApp.FilterMode
import com.oea.launcher.miniapps.OeaCameraEffects
import com.oea.launcher.miniapps.OeaConsoleStorageStore
import com.oea.launcher.ui.OeaThumbnails
import com.oea.launcher.widgets.OeaWidgetStudio
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Everything that happens to a still **after** the shutter, and nothing that happens
 * before it.
 *
 * This was 480 lines inside the same object that also held the viewfinder, the mode
 * rows and the settings sheet. It is a different job on a different thread (the develop
 * executor), it needs a Bitmap rather than a camera, and it is the half of the camera
 * that can be reasoned about — and tested — without a sensor. Keeping it in the screen's
 * file is how a wrong crop lived next to a wrong layout for months.
 */
object OeaCameraPipeline {

    /** The largest edge a developed still is decoded to; more than a screen needs. */
    private const val DEVELOP_MAX_EDGE = 2600
    private const val KEEP_MAX_EDGE = 3000

    // ------------------------------------------------------------- developing

    /**
     * The whole post-capture pipeline, on the develop thread: optional pixel
     * work, optional aspect crop, EXIF (orientation, maker, time, GPS), the file
     * itself, MediaStore and the scanner.
     *
     * [jpeg] is the camera's own still (full resolution, orientation in its
     * EXIF). [upright] is the fallback: the preview texture already rotated and
     * mirrored for display, so it needs orientation 1.
     */
    fun saveFrame(
        host: Activity,
        jpeg: ByteArray?,
        upright: Bitmap?,
        mode: CaptureMode,
        filter: FilterMode,
        privacy: Boolean,
        aspect: Float,
        hdr: Boolean,
        orientationTag: Int,
        withLocation: Boolean,
        mirror: Boolean = false
    ): File? {
        // A still from the sensor is usually stored in the sensor's landscape frame,
        // and the EXIF tag is what stands the picture on end. Nothing here may assume
        // which of the two it got: the delivered buffer is measured, its own tag is
        // read, and the turn is decided from those two facts
        // (OeaCameraOptics.stillGeometry). Every pass that runs below — night,
        // portrait, document, the aspect crop, a selfie mirror — then works on
        // *upright* pixels, which is what keeps the crop in the shape the user framed
        // and keeps a portrait pass off a band 90° away from the face.
        //
        // When no pass is needed at all the file is written exactly as the camera
        // delivered it and its own tag turns it, which is what keeps a portrait still
        // at full resolution instead of the decoder's working size.
        //
        // The tag the JPEG actually carries — or null when it carries none. That
        // distinction is the whole point: `getAttributeInt(key, NORMAL)` answers 1
        // both for "this file is upright" and for "this file says nothing", and
        // treating silence as "upright" is what wrote a sideways photograph with an
        // orientation of 1. Every viewer then trusted the tag and showed it on its
        // side, while the viewfinder had shown it straight. Absent means OEA's own
        // request is the only thing that knows which way round the pixels are, so
        // that is what is written.
        // `getAttribute` answers null for a tag the file does not carry; asking for
        // an int with a default cannot tell "absent" from "1".
        val carriedTag = jpeg?.let { bytes -> runCatching {
            ExifInterface(java.io.ByteArrayInputStream(bytes))
                .getAttribute(ExifInterface.TAG_ORIENTATION)?.trim()?.toIntOrNull()
        }.getOrNull() }
        val deliveredTag = carriedTag ?: if (jpeg != null) orientationTag else 1
        val rotation = OeaCameraOptics.rotationForOrientationTag(deliveredTag)
        val uprightAspect = aspect
        // The buffer's own shape, measured from the JPEG header. This is the one
        // fact the crop cannot assume: the sensor's frame is often stored on its
        // side, and a crop asked in the sensor's coordinates takes a wide slice of
        // a picture the viewfinder showed as a tall one. See
        // OeaCameraOptics.stillGeometry.
        val deliveredBufferAspect = if (jpeg != null) {
            runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
                OeaCameraOptics.aspectOf(bounds.outWidth, bounds.outHeight)
            }.getOrDefault(0f)
        } else {
            0f
        }
        val geometry = OeaCameraOptics.stillGeometry(
            bufferAspect = deliveredBufferAspect,
            orientationTag = deliveredTag,
            mirrored = mirror,
        )
        // When the sensor never reported its shape (the fallback is a preview
        // snapshot, which is already upright) the tag is the only evidence left.
        val pixelRotation = if (deliveredBufferAspect > 0f) geometry.pixelRotation else rotation
        val mirrorPixels = geometry.pixelMirror && jpeg != null
        val needsTurn = pixelRotation != 0 || mirrorPixels
        // Has the device already delivered the shape that was asked for? Compared in
        // the buffer's own coordinates — a portrait 3:4 still is a 4:3 buffer turned
        // 90° — so a still the camera already shaped costs no pixel work at all.
        // The tolerance is relative to the wanted shape and no wider than the aspect
        // function's own, so a genuinely wrong shape is never mistaken for a right one.
        val jpegMatchesAspect = deliveredBufferAspect > 0f && uprightAspect > 0f &&
            OeaCameraOptics.bufferMatchesRequest(
                bufferAspect = deliveredBufferAspect,
                uprightAspect = uprightAspect,
                rotationDegrees = rotation,
                tolerance = 0.01f
            )
        // The crop is always asked in the shape the user chose. That is only the
        // right question for pixels that are already upright — and by the time this
        // crop runs, they are: below, a still stored on its side is turned first.
        // Getting this backwards is what cropped a wide slice out of a tall scene.
        val needsCrop = uprightAspect > 0f && !jpegMatchesAspect
        // A rotation that lives only in the JPEG's own EXIF tag costs nothing: the
        // file is already right, every viewer turns it, and decoding it here to write
        // the same picture back at the decoder's working size is how a 12 MP still
        // came out of this camera as a 5 MP one. A mirrored selfie is not expressible
        // in the tag the HAL wrote, so that still costs pixels.
        // A tag the camera wrote is authoritative. OEA decided what rotation to ask
        // for, but the HAL decides what it actually stored the pixels as, and it
        // records that in the file's own tag. When the two disagree the tag wins —
        // written back untouched. Re-tagging a delivered JPEG from the *requested*
        // rotation is how a photo tagged "already upright" could hold sideways
        // pixels; a wrong request must never become a wrong file.
        val deliveredAgrees = jpeg == null || deliveredTag == orientationTag
        val needsPixels = filter != FilterMode.NONE || hdr ||
            OeaCameraEffects.needed(mode, privacy) || needsCrop || mirrorPixels ||
            (!deliveredAgrees && rotation != 0)
        if (jpeg != null && !needsPixels) {
            // Nothing to develop: the camera's own JPEG is the best possible file.
            val file = newPhotoFile(host, filter)
            val written = runCatching { file.outputStream().use { it.write(jpeg) }; true }.getOrDefault(false)
            if (!written) {
                file.delete()
                return null
            }
            writeExif(host, file, deliveredTag, withLocation)
            OeaCameraPublisher.publishStill(host, file)
            // What the file really is, said once, so a sideways result is visible
            // rather than discovered later in the gallery.
            if (!deliveredAgrees) {
                val shape = when (rotation) {
                    90, 270 -> "portrait"
                    else -> "landscape"
                }
                OeaCameraApp.toast(host, "Saved using the camera's own orientation tag · $shape")
            }
            return file
        }
        // Turning pixels costs a second copy, so the decode target drops a little
        // when a turn is needed; 2600 px is still far more than a screen.
        val decoded = jpeg?.let { decodeJpeg(it, if (needsTurn) 2600 else 3000) }
        val source = decoded ?: upright ?: return null
        val turned = if (decoded != null && needsTurn) turnPixels(source, pixelRotation, mirrorPixels) else source
        // [turned] is upright whichever path produced it — the sensor pixels were
        // just rotated, and the snapshot fallback came from the viewfinder — so the
        // crop is taken in the shape the user chose.
        val result = saveProcessed(
            host = host,
            source = turned,
            mode = mode,
            filter = filter,
            privacy = privacy,
            aspect = uprightAspect,
            hdr = hdr,
            // Turned pixels are already upright, and the preview snapshot is too.
            orientationTag = 1,
            withLocation = withLocation
        )
        if (turned !== decoded && turned !== upright) turned.recycle()
        decoded?.recycle()
        upright?.recycle()
        return result
    }

    /**
     * Rotates and (optionally) mirrors pixels. The camera's own JPEG keeps its
     * orientation in a tag, which is free until something has to read the pixels.
     */
    private fun turnPixels(source: Bitmap, rotation: Int, mirror: Boolean): Bitmap = runCatching {
        val matrix = Matrix()
        if (rotation != 0) matrix.postRotate(rotation.toFloat())
        if (mirror) matrix.postScale(-1f, 1f)
        val turned = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
        if (turned.width <= 0 || turned.height <= 0) source else turned
    }.getOrDefault(source)

    /** Effects + filter + aspect crop + JPEG encode, on whatever thread calls it. */
    fun saveProcessed(
        host: Context,
        source: Bitmap,
        mode: CaptureMode,
        filter: FilterMode,
        privacy: Boolean,
        aspect: Float,
        hdr: Boolean,
        orientationTag: Int,
        withLocation: Boolean
    ): File? {
        var working = source
        if (OeaCameraEffects.needed(mode, privacy)) {
            val processed = runCatching { OeaCameraEffects.process(working, mode, privacy) }.getOrDefault(working)
            if (processed !== working && working !== source) working.recycle()
            working = processed
        }
        if (filter != FilterMode.NONE) {
            val filtered = applyFilter(working, filter)
            if (filtered !== working && working !== source) working.recycle()
            working = filtered
        }
        if (hdr) {
            val pushed = applyContrast(working)
            if (pushed !== working && working !== source) working.recycle()
            working = pushed
        }
        // [aspect] arrives in the pixels' own orientation: saveFrame turns a
        // sensor-sideways still upright first, so "4:3" means 4:3 of what the user
        // sees, not 4:3 of the buffer it came from.
        if (aspect > 0f) {
            val rect = OeaCameraOptics.cropRect(working.width, working.height, aspect)
            val croppedWidth = rect[2] - rect[0]
            val croppedHeight = rect[3] - rect[1]
            if (croppedWidth > 0 && croppedHeight > 0 && (croppedWidth != working.width || croppedHeight != working.height)) {
                val cropped = runCatching { Bitmap.createBitmap(working, rect[0], rect[1], croppedWidth, croppedHeight) }.getOrNull()
                if (cropped != null && cropped !== working) {
                    if (working !== source) working.recycle()
                    working = cropped
                }
            }
        }
        val file = newPhotoFile(host, filter)
        val written = runCatching {
            file.outputStream().use { out -> working.compress(Bitmap.CompressFormat.JPEG, 92, out) }
            true
        }.getOrDefault(false)
        if (working !== source) working.recycle()
        if (!written) {
            file.delete()
            return null
        }
        writeExif(host, file, orientationTag, withLocation)
        OeaCameraPublisher.publishStill(host, file)
        return file
    }

    private fun newPhotoFile(context: Context, filter: FilterMode): File {
        val dir = File(context.getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES), "OEA")
        dir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        return File(dir, "OEA_${stamp}_${filter.name.lowercase(Locale.US)}.jpg")
    }

    private fun decodeJpeg(bytes: ByteArray, maxEdge: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxEdge) sample *= 2
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()

    /**
     * The one place a filter's colour transform is defined. The saved file and the
     * viewfinder tint both read it, so the preview cannot drift from the output.
     * Returns null for "no filter", in which case the pixels are left alone.
     */
    private fun toneMatrix(filter: FilterMode): android.graphics.ColorMatrix? {
        val matrix = android.graphics.ColorMatrix()
        when (filter) {
            FilterMode.MONO -> matrix.setSaturation(0f)
            FilterMode.SEPIA -> matrix.set(
                floatArrayOf(
                    0.393f, 0.769f, 0.189f, 0f, 0f,
                    0.349f, 0.686f, 0.168f, 0f, 0f,
                    0.272f, 0.534f, 0.131f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            FilterMode.VIVID -> matrix.setScale(1.2f, 1.2f, 1.2f, 1f)
            FilterMode.COOL -> matrix.set(
                floatArrayOf(
                    1f, 0f, 0f, 0f, 0f,
                    0f, 1f, 0f, 0f, 0f,
                    0f, 0f, 1.2f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            FilterMode.WARM -> matrix.set(
                floatArrayOf(
                    1.2f, 0f, 0f, 0f, 0f,
                    0f, 1f, 0f, 0f, 0f,
                    0f, 0f, 0.8f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            FilterMode.NOIR -> {
                matrix.setSaturation(0f)
                matrix.postConcat(android.graphics.ColorMatrix().apply { setScale(1.1f, 1.1f, 1.1f, 1f) })
            }
            FilterMode.NONE -> return null
        }
        return matrix
    }

    /** Colour and alpha of the viewfinder wash that approximates [filter]. */
    fun filterPreview(filter: FilterMode): Pair<Int, Float>? {
        val matrix = toneMatrix(filter) ?: return null
        // Push a mid grey through the matrix: that is the tone the filter shifts a
        // flat scene to. The wash then pulls the preview towards it. The matrix is
        // read as its 4×5 row-major array rather than through mapPoints, so the
        // arithmetic is explicit and can be reasoned about (and tested) on its own.
        val m = matrix.array
        fun row(r: Int): Float = m[r * 5] * 128f + m[r * 5 + 1] * 128f + m[r * 5 + 2] * 128f + m[r * 5 + 3] * 255f + m[r * 5 + 4]
        fun channel(v: Float) = v.toInt().coerceIn(0, 255)
        val red = channel(row(0))
        val green = channel(row(1))
        val blue = channel(row(2))
        val shift = maxOf(kotlin.math.abs(red - 128), kotlin.math.abs(green - 128), kotlin.math.abs(blue - 128))
        if (shift <= 2) {
            // No tone shift: the filter only removes colour (Mono, Noir). A neutral
            // grey wash is the closest a flat overlay can get to desaturation.
            return Color.argb(255, 128, 128, 128) to 0.22f
        }
        // Solve the wash so a mid grey lands on the filtered grey: grey + a*(tint - grey)
        // = filtered, with a fixed 0.35 strength, clamped to the channel range.
        val strength = 0.35f
        fun tintFor(filtered: Int): Int =
            (128f + (filtered - 128f) / strength).toInt().coerceIn(0, 255)
        val tint = Color.rgb(tintFor(red), tintFor(green), tintFor(blue))
        return tint to strength
    }

    private fun applyFilter(src: Bitmap, filter: FilterMode): Bitmap = runCatching {
        val matrix = toneMatrix(filter) ?: return src
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint()
        paint.colorFilter = android.graphics.ColorMatrixColorFilter(matrix)
        canvas.drawBitmap(src, 0f, 0f, paint)
        out
    }.getOrDefault(src)

    private fun applyContrast(src: Bitmap): Bitmap = runCatching {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val paint = Paint().apply {
            colorFilter = android.graphics.ColorMatrixColorFilter(
                android.graphics.ColorMatrix().apply { setScale(1.1f, 1.1f, 1.1f, 1f) }
            )
        }
        Canvas(out).drawBitmap(src, 0f, 0f, paint)
        out
    }.getOrDefault(src)

    private fun writeExif(context: Context, file: File, orientationTag: Int, withLocation: Boolean) {
        runCatching {
            val exif = ExifInterface(file.absolutePath)
            if (orientationTag != 1) {
                exif.setAttribute(ExifInterface.TAG_ORIENTATION, orientationTag.toString())
            }
            exif.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER ?: "OEA")
            exif.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL ?: "OEA Camera")
            exif.setAttribute(
                ExifInterface.TAG_DATETIME,
                SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())
            )
            if (withLocation) {
                lastKnownLocation(context)?.let { (latitude, longitude) -> exif.setLatLong(latitude, longitude) }
            }
            exif.saveAttributes()
        }
    }

    private fun lastKnownLocation(context: Context): Pair<Double, Double>? {
        val fine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return null
        return runCatching {
            val manager = context.getSystemService(android.location.LocationManager::class.java) ?: return null
            val location = manager.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER)
                ?: manager.getLastKnownLocation(android.location.LocationManager.NETWORK_PROVIDER)
                ?: return null
            location.latitude to location.longitude
        }.getOrNull()
    }

    /**
     * Removes a photo completely: the private file OEA develops *and* the copy the
     * publisher put in the device's Pictures collection.
     *
     * Deleting only the private one left the picture in every other gallery, and
     * EMAGE's merge (one picture from the two copies, keyed on the name) stopped
     * matching, so the "deleted" photo came back on the next scan.
     */
    fun delete(context: Context, file: File) {
        runCatching { file.delete() }
        OeaCameraPublisher.unpublish(context, file)
    }
}
