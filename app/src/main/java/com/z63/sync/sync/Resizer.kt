package com.z63.sync.sync

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Phone-side resize for cameras that do not offer GetLssImage (the Z6III in STA mode lists
 * neither 0x9522 nor 0x90C4). Decodes straight to the target size, so a 24 MP original never
 * becomes a full-size bitmap.
 */
object Resizer {
    /** Decodes [src] (JPEG or HEIF) with its long edge at most [longEdge]; orientation applied. */
    fun decode(src: ByteArray, longEdge: Int): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(src))) { dec, info, _ ->
            val w = info.size.width
            val h = info.size.height
            val scale = minOf(1.0, longEdge.toDouble() / max(w, h))
            dec.setTargetSize(max(1, (w * scale).roundToInt()), max(1, (h * scale).roundToInt()))
            dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            // 10-bit HLG HEIF would otherwise decode to a wide-gamut F16 bitmap.
            dec.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        }

    /** A JPEG of [src] with its long edge at [longEdge], keeping the shooting data. */
    fun shrink(src: ByteArray, longEdge: Int, tmpDir: File, quality: Int = 92): ByteArray {
        val bmp = decode(src, longEdge)
        val tmp = File.createTempFile("resize", ".jpg", tmpDir)
        try {
            tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }
            val w = bmp.width
            val h = bmp.height
            bmp.recycle()
            runCatching {
                val from = ExifInterface(ByteArrayInputStream(src))
                val to = ExifInterface(tmp)
                for (t in TAGS) from.getAttribute(t)?.let { to.setAttribute(t, it) }
                // The decoder already rotated the pixels.
                to.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
                to.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, w.toString())
                to.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, h.toString())
                to.saveAttributes()
            }.onFailure { LogBook.w("resize", "复制拍摄信息失败", it) }
            return tmp.readBytes()
        } finally {
            tmp.delete()
        }
    }

    fun toJpeg(bmp: Bitmap, quality: Int = 90): ByteArray =
        ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()

    private val TAGS = listOf(
        ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
        ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
        ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_SOFTWARE, ExifInterface.TAG_ARTIST,
        ExifInterface.TAG_COPYRIGHT, ExifInterface.TAG_IMAGE_DESCRIPTION, ExifInterface.TAG_USER_COMMENT,
        ExifInterface.TAG_BODY_SERIAL_NUMBER, ExifInterface.TAG_CAMERA_OWNER_NAME,
        ExifInterface.TAG_LENS_MAKE, ExifInterface.TAG_LENS_MODEL, ExifInterface.TAG_LENS_SPECIFICATION,
        ExifInterface.TAG_LENS_SERIAL_NUMBER,
        ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_APERTURE_VALUE,
        ExifInterface.TAG_SHUTTER_SPEED_VALUE, ExifInterface.TAG_EXPOSURE_PROGRAM, ExifInterface.TAG_EXPOSURE_MODE,
        ExifInterface.TAG_EXPOSURE_BIAS_VALUE, ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
        ExifInterface.TAG_SENSITIVITY_TYPE, ExifInterface.TAG_RECOMMENDED_EXPOSURE_INDEX,
        ExifInterface.TAG_METERING_MODE, ExifInterface.TAG_FLASH, ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_LIGHT_SOURCE, ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
        ExifInterface.TAG_MAX_APERTURE_VALUE, ExifInterface.TAG_SCENE_CAPTURE_TYPE, ExifInterface.TAG_CONTRAST,
        ExifInterface.TAG_SATURATION, ExifInterface.TAG_SHARPNESS, ExifInterface.TAG_DIGITAL_ZOOM_RATIO,
        ExifInterface.TAG_COLOR_SPACE,
        ExifInterface.TAG_GPS_VERSION_ID, ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LONGITUDE_REF, ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF, ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP,
        ExifInterface.TAG_GPS_MAP_DATUM, ExifInterface.TAG_GPS_SATELLITES, ExifInterface.TAG_GPS_STATUS,
        ExifInterface.TAG_GPS_MEASURE_MODE, ExifInterface.TAG_GPS_DOP, ExifInterface.TAG_GPS_SPEED,
        ExifInterface.TAG_GPS_SPEED_REF, ExifInterface.TAG_GPS_TRACK, ExifInterface.TAG_GPS_TRACK_REF,
        ExifInterface.TAG_GPS_IMG_DIRECTION, ExifInterface.TAG_GPS_IMG_DIRECTION_REF,
    )
}
