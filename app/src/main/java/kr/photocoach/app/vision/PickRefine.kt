package kr.photocoach.app.vision

import android.graphics.PointF
import kr.photocoach.core.RectN
import kr.photocoach.core.SaliencyMap
import kotlin.math.max
import kotlin.math.min

/**
 * 손가락으로 그린 선/톡 → 찍을 대상 영역.
 * 동그라미: 그린 범위, 안에 얼굴·물체가 대부분 들어 있으면 거기에 딱 맞춘다.
 * 톡: 그 자리의 얼굴 → 물체 → 눈에 띄는 덩어리 → 없으면 손가락 주변 네모.
 * 좌표는 세운 분석 이미지 기준 정규화.
 */
object PickRefine {
    fun refine(pts: List<PointF>, tap: Boolean, info: SceneAnalyzer.PickInfo, g: SubjectLock.ViewGeo): RectN? {
        if (pts.isEmpty()) return null
        val up = pts.map { p ->
            val q = rotPointCw((p.x - g.p.left) / g.p.width(), (p.y - g.p.top) / g.p.height(), g.rot)
            PointF(q.first, q.second)
        }
        val iw = info.img.w.toFloat()
        val ih = info.img.h.toFloat()
        if (tap) {
            val c = up.first()
            if (c.x !in 0f..1f || c.y !in 0f..1f) return null
            return tapPick(c.x, c.y, info, iw, ih)
        }
        var l = 1f; var t = 1f; var r = 0f; var b = 0f
        for (p in up) {
            val x = p.x.coerceIn(0f, 1f)
            val y = p.y.coerceIn(0f, 1f)
            l = min(l, x); r = max(r, x); t = min(t, y); b = max(b, y)
        }
        if (r <= l || b <= t) return null
        val box = RectN(l, t, r, b)
        val bw = box.w * iw
        val bh = box.h * ih
        // 대상 위로 선을 쭉 그은 경우 (동그라미가 아니라 줄)
        if (min(bw, bh) < 0.22f * max(bw, bh)) return strokePick(box, up, info, iw, ih)
        if (bw < 12f && bh < 12f) return tapPick(box.cx, box.cy, info, iw, ih)

        // 동그라미 안에 얼굴·물체가 대부분 들어 있으면 거기에 맞춘다
        val cands = ArrayList<RectN>()
        for (f in info.det.faces) if (f.conf >= 0.45f) cands.add(head(f.box))
        for (o in info.det.objects) if (o.conf >= 0.3f) cands.add(o.box.clip01())
        var snap: RectN? = null
        for (d in cands) {
            if (d.area <= 0f) continue
            val inside = d.inter(box) / d.area
            val cover = d.area / box.area
            if (inside >= 0.7f && cover >= 0.2f) snap = snap?.union(d) ?: d
        }
        val s = snap
        if (s != null && s.area / box.area >= 0.4f) {
            val padX = 0.06f * s.w
            val padY = 0.06f * s.h
            val ex = RectN(box.l - 0.04f * box.w, box.t - 0.04f * box.h, box.r + 0.04f * box.w, box.b + 0.04f * box.h)
            return RectN(max(s.l - padX, ex.l), max(s.t - padY, ex.t), min(s.r + padX, ex.r), min(s.b + padY, ex.b)).clip01()
        }
        // 보통 대상보다 조금 크게 동그라미를 그리므로 살짝 줄인다
        return RectN(box.l + 0.04f * box.w, box.t + 0.04f * box.h, box.r - 0.04f * box.w, box.b - 0.04f * box.h)
    }

    /** 얼굴 → 머리·어깨까지 */
    private fun head(f: RectN) = RectN(f.cx - 1.0f * f.w, f.t - 0.35f * f.h, f.cx + 1.0f * f.w, f.b + 1.1f * f.h).clip01()

    private fun tapPick(u: Float, v: Float, info: SceneAnalyzer.PickInfo, iw: Float, ih: Float): RectN {
        // 얼굴
        for (f in info.det.faces.sortedBy { it.box.area }) {
            if (f.conf < 0.45f) continue
            val b = f.box
            val e = RectN(b.l - 0.3f * b.w, b.t - 0.3f * b.h, b.r + 0.3f * b.w, b.b + 0.5f * b.h)
            if (u in e.l..e.r && v in e.t..e.b) return head(b)
        }
        // 물체 (가장 작은 것). 화면 대부분을 덮는 물체면 (집 앞의 문처럼) 누른 곳의 덩어리를 먼저 본다
        val obj = info.det.objects.filter { it.conf >= 0.3f && u in it.box.l..it.box.r && v in it.box.t..it.box.b }
            .minByOrNull { it.box.area }?.box?.clip01()
        if (obj != null && obj.area <= 0.45f) return obj
        // 눈에 띄는 덩어리
        flood(info.sal, u, v)?.let { return it }
        if (obj != null) return obj
        // 손가락 주변 네모 (짧은 변의 22%)
        val side = 0.22f * min(iw, ih)
        val hw = side / 2f / iw
        val hh = side / 2f / ih
        return RectN(u - hw, v - hh, u + hw, v + hh).clip01()
    }

    /** 줄을 그은 경우: 줄이 지나가는 얼굴·물체, 없으면 줄 길이 기준 네모 */
    private fun strokePick(box: RectN, up: List<PointF>, info: SceneAnalyzer.PickInfo, iw: Float, ih: Float): RectN {
        var hit: RectN? = null
        val cands = ArrayList<RectN>()
        for (f in info.det.faces) if (f.conf >= 0.45f) cands.add(head(f.box))
        for (o in info.det.objects) if (o.conf >= 0.3f) cands.add(o.box.clip01())
        for (d in cands) {
            val n = up.count { it.x in d.l..d.r && it.y in d.t..d.b }
            if (n >= max(2, up.size / 4)) hit = hit?.union(d) ?: d
        }
        hit?.let { return it }
        // 긴 쪽 길이의 60% 만큼 얇은 쪽을 넓힌다
        val bw = box.w * iw
        val bh = box.h * ih
        return if (bw >= bh) {
            val hh = 0.3f * bw / ih
            RectN(box.l, box.cy - hh, box.r, box.cy + hh).clip01()
        } else {
            val hw = 0.3f * bh / iw
            RectN(box.cx - hw, box.t, box.cx + hw, box.b).clip01()
        }
    }

    /** 톡 누른 곳에서 시작해 비슷하게 눈에 띄는 곳으로 번져 나간 영역 */
    private fun flood(sal: SaliencyMap, u: Float, v: Float): RectN? {
        val w = sal.w
        val h = sal.h
        val sx = (u * w).toInt().coerceIn(0, w - 1)
        val sy = (v * h).toInt().coerceIn(0, h - 1)
        var seed = 0f
        var bx = sx
        var by = sy
        for (dy in -2..2) for (dx in -2..2) {
            val x = sx + dx
            val y = sy + dy
            if (x !in 0 until w || y !in 0 until h) continue
            if (sal.s[y * w + x] > seed) { seed = sal.s[y * w + x]; bx = x; by = y }
        }
        if (seed < 0.2f) return null
        val thr = max(0.15f, 0.5f * seed)
        // 톡 누른 곳 주변 창 안에서만 번진다. 창 끝까지 닿으면 더 큰 것의 일부 → 손가락 주변 네모로
        val rad = (0.25f * min(w, h)).toInt().coerceAtLeast(4)
        val wx0 = bx - rad; val wx1 = bx + rad; val wy0 = by - rad; val wy1 = by + rad
        var touches = 0
        val seen = BooleanArray(w * h)
        val stack = IntArray(w * h)
        var sp = 0
        stack[sp++] = by * w + bx
        seen[by * w + bx] = true
        var l = bx; var r = bx; var t = by; var b = by
        var n = 0
        while (sp > 0) {
            val i = stack[--sp]
            val x = i % w
            val y = i / w
            n++
            l = min(l, x); r = max(r, x); t = min(t, y); b = max(b, y)
            for (k in 0..3) {
                val nx = x + (if (k == 0) 1 else if (k == 1) -1 else 0)
                val ny = y + (if (k == 2) 1 else if (k == 3) -1 else 0)
                if (nx !in 0 until w || ny !in 0 until h) continue
                if (nx < wx0 || nx > wx1 || ny < wy0 || ny > wy1) {
                    if (sal.s[ny * w + nx] >= thr) touches++
                    continue
                }
                val j = ny * w + nx
                if (seen[j] || sal.s[j] < thr) continue
                seen[j] = true
                stack[sp++] = j
            }
        }
        if (touches > 0) return null
        val box = RectN(l.toFloat() / w, t.toFloat() / h, (r + 1).toFloat() / w, (b + 1).toFloat() / h)
        if (box.area < 0.004f || box.area > 0.5f) return null
        val px = 0.05f * box.w
        val py = 0.05f * box.h
        return RectN(box.l - px, box.t - py, box.r + px, box.b + py).clip01()
    }
}
