package kr.photocoach.app.photo

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.provider.MediaStore
import android.util.Log

/**
 * 카메라 앱이 새 사진을 저장하면 알려준다 (DCIM·Pictures 안의 새 사진만, 우리 보정 폴더·스크린샷 제외).
 */
class PhotoWatcher(
    private val ctx: Context,
    private val handler: Handler,
    private val onNew: (Shot) -> Unit,
) {
    class Shot(val uri: Uri, val id: Long, val name: String, val dateTaken: Long)

    private val cr = ctx.contentResolver
    private var since = 0L
    private val seen = HashSet<Long>()
    private var active = false

    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) = scheduleScan()
    }
    private val scanRun = Runnable { scan() }

    fun start() {
        if (active) return
        since = System.currentTimeMillis() / 1000 - 3
        active = true
        runCatching { cr.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer) }
    }

    fun stop() {
        if (!active) return
        active = false
        handler.removeCallbacks(scanRun)
        runCatching { cr.unregisterContentObserver(observer) }
    }

    private fun scheduleScan() {
        handler.removeCallbacks(scanRun)
        handler.postDelayed(scanRun, 350)
    }

    private fun scan() {
        if (!active) return
        val proj = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.MIME_TYPE,
        )
        val args = Bundle().apply {
            putString(
                ContentResolver.QUERY_ARG_SQL_SELECTION,
                // 갤럭시 카메라는 DCIM/Camera, 다른 카메라 앱은 Pictures/ 에 저장하기도 한다
                "${MediaStore.Images.Media.DATE_ADDED} >= ? " +
                    "AND (${MediaStore.Images.Media.RELATIVE_PATH} LIKE 'DCIM/%' OR ${MediaStore.Images.Media.RELATIVE_PATH} LIKE 'Pictures/%') " +
                    "AND ${MediaStore.Images.Media.RELATIVE_PATH} NOT LIKE 'DCIM/사진코치%' " +
                    "AND ${MediaStore.Images.Media.RELATIVE_PATH} NOT LIKE '%Screenshots%'",
            )
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(since.toString()))
            putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "${MediaStore.Images.Media.DATE_ADDED} ASC")
        }
        try {
            cr.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, proj, args, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    if (id in seen) continue
                    val mime = c.getString(5) ?: ""
                    if (mime != "image/jpeg" && mime != "image/heif" && mime != "image/heic") { seen.add(id); continue }
                    if (c.getLong(4) <= 0L) continue   // 아직 쓰는 중 → 다음 변경 때 다시
                    seen.add(id)
                    val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    onNew(Shot(uri, id, c.getString(1) ?: "photo.jpg", c.getLong(3)))
                }
            }
        } catch (e: Exception) {
            Log.w("PhotoCoach", "scan: ${e.message}")
        }
    }
}
