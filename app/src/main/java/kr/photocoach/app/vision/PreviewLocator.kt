package kr.photocoach.app.vision

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import java.util.ArrayDeque
import kotlin.math.abs

/**
 * 카메라 화면에서 "미리보기(실제 찍히는 부분)"가 어디인지, 그 위에 떠 있는 버튼들은 어디인지 찾는다.
 *  1) 접근성 노드에서 미리보기 뷰(Surface/TextureView, preview 같은 id)를 찾고
 *  2) 없으면 캡처 이미지에서 위아래 검은 띠를 빼고 남은 영역을 쓰고
 *  3) 그것도 애매하면 마지막으로 찾은 값 / 창 전체.
 */
class PreviewLocator {
    private var nodePreview: Rect? = null
    /** 미리보기 위에 떠 있는 작은 버튼들 (분석에서 가림) */
    @Volatile var controls: List<Rect> = emptyList()
        private set
    /** 셔터 바처럼 큰 것까지 포함한 버튼 영역 (동그라미가 피할 곳) */
    @Volatile var buttons: List<Rect> = emptyList()
        private set
    private var lastGood: Rect? = null
    private var lastPkg: String? = null

    /** 노드 트리 훑기 (1초에 한 번 정도) */
    fun scanNodes(root: AccessibilityNodeInfo?, screen: Rect, pkg: String?) {
        if (pkg != lastPkg) { lastGood = null; lastPkg = pkg }
        if (root == null) { nodePreview = null; return }
        val screenArea = screen.width().toLong() * screen.height()
        var best: Rect? = null
        var bestArea = 0L
        val ctrls = ArrayList<Rect>()
        val btns = ArrayList<Rect>()
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var seen = 0
        val r = Rect()
        while (q.isNotEmpty() && seen < 700) {
            val n = q.removeFirst()
            seen++
            if (n.isVisibleToUser) {
                n.getBoundsInScreen(r)
                val area = r.width().toLong() * r.height()
                val cls = n.className?.toString() ?: ""
                val id = n.viewIdResourceName?.lowercase() ?: ""
                val previewLike = cls.contains("SurfaceView") || cls.contains("TextureView") ||
                    PREVIEW_IDS.any { id.contains(it) }
                if (previewLike && r.width() >= screen.width() * 0.85f && r.height() >= screen.height() * 0.3f && area > bestArea) {
                    best = Rect(r); bestArea = area
                }
                val interactive = n.isClickable || n.isLongClickable || n.isCheckable ||
                    !n.text.isNullOrEmpty() || !n.contentDescription.isNullOrEmpty()
                if (interactive && area in 1 until (screenArea * 0.06f).toLong()) ctrls.add(Rect(r))
                if (interactive && !previewLike && area in 1 until (screenArea * 0.3f).toLong()) btns.add(Rect(r))
                for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            }
            if (n !== root) recycle(n)
        }
        while (q.isNotEmpty()) { val n = q.removeFirst(); if (n !== root) recycle(n) }
        nodePreview = best
        controls = ctrls
        buttons = btns
    }

    @Suppress("DEPRECATION")
    private fun recycle(n: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < 33) runCatching { n.recycle() }
    }

    /**
     * 이번 캡처에서 미리보기 사각형(화면 좌표).
     * 노드(미리보기 뷰)가 있으면 그 안에서, 없으면 창 전체에서 가장자리의 검은/어두운 띠(버튼 바)를 잘라낸다.
     * 카메라 앱이 미리보기 뷰를 화면 가득 깔고 그 안에 위아래 띠를 그리는 경우가 많아서 노드만 믿지 않는다.
     * @param window 카메라 창의 화면 좌표
     */
    fun locate(frame: FrameGrabber.Frame, window: Rect): Rect {
        val base = nodePreview?.let { np -> Rect(np).takeIf { it.intersect(window) } } ?: Rect(window)
        val local = Rect(base).apply { offset(-frame.originX, -frame.originY) }
        if (local.intersect(0, 0, frame.bmp.width, frame.bmp.height)) {
            val band = trimBars(frame.bmp, local)
            if (band != null) {
                band.offset(frame.originX, frame.originY)
                lastGood = band
                return band
            }
        }
        // 화면이 너무 어둡거나 밋밋해서 판단이 안 되면 직전 값
        lastGood?.let { if (Rect.intersects(it, base)) return it }
        return base
    }

    /**
     * area 의 위/아래(가로 화면이면 왼쪽/오른쪽) 가장자리부터 "어둡고 균일한 줄"(카메라 앱의 버튼 바)을 걷어낸 나머지.
     * 버튼 아이콘 때문에 생기는 짧은 끊김은 건너뛴다. 판단이 안 되면 null.
     */
    private fun trimBars(b: Bitmap, area: Rect): Rect? {
        val vertical = area.height() >= area.width()
        val len = if (vertical) area.height() else area.width()
        val cross = if (vertical) area.width() else area.height()
        if (len < 120 || cross < 60) return null
        val a0 = if (vertical) area.top else area.left
        val c0 = if (vertical) area.left else area.top
        val steps = 360.coerceAtMost(len)
        val samples = 48
        val bar = BooleanArray(steps)
        val vals = IntArray(samples)
        for (s in 0 until steps) {
            val p = (a0 + (s + 0.5f) * len / steps).toInt()
            for (k in 0 until samples) {
                val c = (c0 + (k + 0.5f) * cross / samples).toInt()
                val px = if (vertical) b.getPixel(c, p) else b.getPixel(p, c)
                vals[k] = (299 * ((px shr 16) and 255) + 587 * ((px shr 8) and 255) + 114 * (px and 255)) / 1000
            }
            vals.sort()
            val med = vals[samples / 2]
            if (med > 48) continue
            var near = 0
            for (v in vals) if (abs(v - med) <= 6) near++
            bar[s] = near >= samples * 0.75f
        }
        val gapMax = (steps * 0.015f).toInt().coerceAtLeast(1)
        // 위쪽 띠 끝
        var lastBar = -1
        var s = 0
        while (s < steps && s - lastBar <= gapMax + 1) {
            if (bar[s]) lastBar = s
            s++
        }
        val top = if (lastBar >= 0) lastBar + 1 else 0
        // 아래쪽 띠 시작
        var firstBar = steps
        s = steps - 1
        while (s >= 0 && firstBar - s <= gapMax + 1) {
            if (bar[s]) firstBar = s
            s--
        }
        val bottom = if (firstBar < steps) firstBar - 1 else steps - 1
        if (bottom - top + 1 < steps * 0.35f) return null
        val start = a0 + (top.toFloat() / steps * len).toInt()
        val end = a0 + ((bottom + 1).toFloat() / steps * len).toInt()
        val ratio = (end - start).toFloat() / cross
        // 미리보기 비율 1:1 ~ 9:21 정도만 (긴 변 / 짧은 변)
        if (ratio < 0.95f || ratio > 2.4f) return null
        return if (vertical) Rect(area.left, start, area.right, end) else Rect(start, area.top, end, area.bottom)
    }

    companion object {
        private val PREVIEW_IDS = listOf("preview", "surface", "viewfinder", "texture", "camera_view", "glview", "glsurface")
    }
}
