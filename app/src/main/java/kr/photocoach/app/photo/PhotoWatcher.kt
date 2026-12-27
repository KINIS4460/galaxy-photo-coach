package kr.photocoach.app.photo

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.provider.MediaStore
import kr.photocoach.app.L

/**
 * 카메라 앱이 새 사진을 저장하면 알려준다 (DCIM·Pictures 안의 새 사진만, 우리 보정 폴더·스크린샷 제외).
 * 카메라를 켜 둔 동안 메신저나 브라우저가 받은 사진은 건드리지 않는다 (fromCamera).
 */
class PhotoWatcher(
    private val ctx: Context,
    private val handler: Handler,
    /** 동그라미를 띄우는 카메라 앱들 */
    private val cameras: () -> Set<String>,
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

    /**
     * 카메라가 찍은 사진인가: 카메라 폴더(DCIM/Camera)에 있거나, 동그라미를 띄우는 카메라 앱이 저장한 것.
     * 누가 저장했는지 모르면(null) 카메라가 아닌 것으로 본다 — 안드로이드 14 부터는 이 앱이 볼 수 없는 앱(메신저 등)이면 null 로 나온다.
     */
    private fun fromCamera(path: String, owner: String?): Boolean =
        path.startsWith("DCIM/Camera/", ignoreCase = true) || (owner != null && owner in cameras())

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
            MediaStore.Images.Media.OWNER_PACKAGE_NAME,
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
                    if (!fromCamera(c.getString(2) ?: "", c.getString(6))) continue
                    val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    onNew(Shot(uri, id, c.getString(1) ?: "photo.jpg", c.getLong(3)))
                }
            }
        } catch (e: Exception) {
            L.w("scan", e)
        }
    }
}
