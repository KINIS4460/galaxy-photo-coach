package kr.photocoach.app.photo

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import kr.photocoach.app.L
import kr.photocoach.app.Prefs
import kr.photocoach.app.vision.Detectors
import kr.photocoach.app.vision.SceneAnalyzer
import kr.photocoach.core.SceneType
import java.io.File
import java.io.InputStream
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 찍은 사진(원본)은 그대로 두고, 장면에 맞게 색감을 보정한 사본을 DCIM/사진코치 에 저장한다.
 */
class PhotoProcessor(private val ctx: Context) {
    init {
        // 예전에 보정하다 앱이 꺼져서 남은 임시 사진이 있으면 지운다
        runCatching { ctx.cacheDir.listFiles { f -> f.name.startsWith("grade_") }?.forEach { it.delete() } }
    }

    private val detectors by lazy { Detectors() }
    private val analyzer by lazy { SceneAnalyzer(detectors) }

    class Result(val uri: Uri, val scene: SceneType, val summary: String, val thumb: Bitmap?)

    /** 오래 걸린다 (수백 ms ~ 2초) — 백그라운드 스레드에서. */
    fun process(src: Uri, name: String, strength: Float): Result? {
        val cr = ctx.contentResolver
        val bmp = try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(cr, src)) { dec, info, _ ->
                dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                dec.isMutableRequired = true
                dec.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
                val w = info.size.width
                val h = info.size.height
                val px = w.toLong() * h
                if (px > MAX_PIXELS) {
                    val s = sqrt(MAX_PIXELS.toDouble() / px)
                    dec.setTargetSize((w * s).toInt(), (h * s).toInt())
                }
            }
        } catch (e: Throwable) {
            L.w("decode", e)
            return null
        }
        try {
            // 1) 작은 사본으로 장면 분석 → 보정 계획
            val sm = scaled(bmp, 720)
            val res = analyzer.analyze(sm, emptyList(), wantComp = false, wantColor = true, strength = strength, live = false, lutSize = 33)
            if (sm !== bmp) sm.recycle()
            val lut = res.lut ?: return null
            // 2) 원본 크기 그대로 줄 단위로 보정
            val w = bmp.width
            val band = 256
            val buf = IntArray(w * band)
            var y = 0
            while (y < bmp.height) {
                val rows = minOf(band, bmp.height - y)
                bmp.getPixels(buf, 0, w, 0, y, w, rows)
                lut.apply(buf, 0, w * rows)
                bmp.setPixels(buf, 0, w, 0, y, w, rows)
                y += rows
            }
            // 3) 저장 (JPEG + 원본 촬영 정보)
            val base = name.substringBeforeLast('.')
            val outName = "${base}_보정.jpg"
            // 임시 파일에는 사진과 촬영 위치가 그대로 들어 있다 → 저장에 실패해도 꼭 지운다
            val tmp = File(ctx.cacheDir, "grade_${System.nanoTime()}.jpg")
            val uri = try {
                tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                copyExif(src, tmp, w, bmp.height)
                insert(outName, tmp) ?: return null
            } finally {
                tmp.delete()
            }
            val thumb = scaled(bmp, 160).let { if (it === bmp) Bitmap.createScaledBitmap(bmp, 160, 160 * bmp.height / max(1, w), true) else it }
            return Result(uri, res.scene, res.grade?.summary ?: "", thumb)
        } catch (e: Throwable) {
            L.w("process", e)
            return null
        } finally {
            bmp.recycle()
        }
    }

    private fun scaled(b: Bitmap, maxSide: Int): Bitmap {
        val m = max(b.width, b.height)
        if (m <= maxSide) return b
        val s = maxSide.toFloat() / m
        return Bitmap.createScaledBitmap(b, (b.width * s).toInt().coerceAtLeast(1), (b.height * s).toInt().coerceAtLeast(1), true)
    }

    private fun openOriginal(src: Uri): InputStream? {
        val cr = ctx.contentResolver
        // 위치 정보(GPS)까지 받으려면 원본 요청 (ACCESS_MEDIA_LOCATION 허용 시)
        return try {
            cr.openInputStream(MediaStore.setRequireOriginal(src))
        } catch (e: Exception) {
            runCatching { cr.openInputStream(src) }.getOrNull()
        }
    }

    private fun copyExif(src: Uri, dst: File, w: Int, h: Int) {
        try {
            val inExif = openOriginal(src)?.use { ExifInterface(it) } ?: return
            val out = ExifInterface(dst.absolutePath)
            for (tag in TAGS) inExif.getAttribute(tag)?.let { out.setAttribute(tag, it) }
            out.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            out.setAttribute(ExifInterface.TAG_SOFTWARE, "사진코치 색감 보정")
            out.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, w.toString())
            out.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, h.toString())
            out.saveAttributes()
        } catch (e: Exception) {
            L.w("exif", e)
        }
    }

    private fun insert(name: String, file: File): Uri? {
        val cr = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, Prefs.SAVE_DIR + "/")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val coll = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = cr.insert(coll, values) ?: return null
        return try {
            cr.openOutputStream(uri)?.use { os -> file.inputStream().use { it.copyTo(os) } }
            cr.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            uri
        } catch (e: Exception) {
            L.w("save", e)
            runCatching { cr.delete(uri, null, null) }
            null
        }
    }

    fun close() {
        runCatching { detectors.close() }
    }

    companion object {
        const val TAG = "PhotoCoach"
        private const val MAX_PIXELS = 16_000_000L
        private val TAGS = listOf(
            ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
            ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
            ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_LENS_MAKE, ExifInterface.TAG_LENS_MODEL,
            ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_APERTURE_VALUE, ExifInterface.TAG_EXPOSURE_TIME,
            ExifInterface.TAG_SHUTTER_SPEED_VALUE, ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
            ExifInterface.TAG_EXPOSURE_BIAS_VALUE, ExifInterface.TAG_EXPOSURE_PROGRAM, ExifInterface.TAG_METERING_MODE,
            ExifInterface.TAG_FLASH, ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
            ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_DIGITAL_ZOOM_RATIO, ExifInterface.TAG_SCENE_CAPTURE_TYPE,
            ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE,
            ExifInterface.TAG_GPS_LONGITUDE_REF, ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF,
            ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP, ExifInterface.TAG_GPS_IMG_DIRECTION,
            ExifInterface.TAG_GPS_IMG_DIRECTION_REF,
        )
    }
}
