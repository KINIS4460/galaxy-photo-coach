package kr.photocoach.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** ARGB_8888 픽셀 버퍼 (행 우선). 안드로이드 Bitmap / PC BufferedImage 와 무관한 공용 형식. */
class Img(val w: Int, val h: Int, val px: IntArray = IntArray(w * h)) {
    init {
        require(w > 0 && h > 0 && px.size >= w * h) { "bad image $w x $h" }
    }

    /** 긴 변이 maxSide 이하가 되도록 면적 평균으로 줄인다 (키우지는 않음). */
    fun fit(maxSide: Int): Img {
        val s = maxSide.toFloat() / max(w, h)
        if (s >= 1f) return this
        return resize(max(1, (w * s).roundToInt()), max(1, (h * s).roundToInt()))
    }

    /** 박스 필터 리사이즈 (축소용). */
    fun resize(tw: Int, th: Int): Img {
        if (tw == w && th == h) return this
        val out = IntArray(tw * th)
        val sx = w.toFloat() / tw
        val sy = h.toFloat() / th
        for (ty in 0 until th) {
            val y0 = min(h - 1, (ty * sy).toInt())
            val y1 = max(y0 + 1, min(h, ((ty + 1) * sy).toInt()))
            for (tx in 0 until tw) {
                val x0 = min(w - 1, (tx * sx).toInt())
                val x1 = max(x0 + 1, min(w, ((tx + 1) * sx).toInt()))
                var r = 0
                var g = 0
                var b = 0
                var n = 0
                for (y in y0 until y1) {
                    var i = y * w + x0
                    for (x in x0 until x1) {
                        val p = px[i++]
                        r += (p shr 16) and 255
                        g += (p shr 8) and 255
                        b += p and 255
                        n++
                    }
                }
                out[ty * tw + tx] = (0xFF shl 24) or ((r / n) shl 16) or ((g / n) shl 8) or (b / n)
            }
        }
        return Img(tw, th, out)
    }

    fun crop(x: Int, y: Int, cw: Int, ch: Int): Img {
        val x0 = x.coerceIn(0, w - 1)
        val y0 = y.coerceIn(0, h - 1)
        val ww = cw.coerceAtMost(w - x0).coerceAtLeast(1)
        val hh = ch.coerceAtMost(h - y0).coerceAtLeast(1)
        val out = IntArray(ww * hh)
        for (yy in 0 until hh) System.arraycopy(px, (y0 + yy) * w + x0, out, yy * ww, ww)
        return Img(ww, hh, out)
    }

    /** 시계 방향으로 deg(0/90/180/270)만큼 돌린다. */
    fun rotateCw(deg: Int): Img {
        return when (((deg % 360) + 360) % 360) {
            90 -> {
                val out = IntArray(w * h)
                // (x,y) -> (h-1-y, x), 새 폭 = h
                for (y in 0 until h) for (x in 0 until w) out[x * h + (h - 1 - y)] = px[y * w + x]
                Img(h, w, out)
            }
            180 -> {
                val out = IntArray(w * h)
                val n = w * h
                for (i in 0 until n) out[n - 1 - i] = px[i]
                Img(w, h, out)
            }
            270 -> {
                val out = IntArray(w * h)
                // (x,y) -> (y, w-1-x), 새 폭 = h
                for (y in 0 until h) for (x in 0 until w) out[(w - 1 - x) * h + y] = px[y * w + x]
                Img(h, w, out)
            }
            else -> this
        }
    }
}

/** 정규화 좌표(0..1) 사각형. 프레임 밖(음수, 1 초과)도 허용. */
data class RectN(val l: Float, val t: Float, val r: Float, val b: Float) {
    val w get() = r - l
    val h get() = b - t
    val cx get() = (l + r) * 0.5f
    val cy get() = (t + b) * 0.5f
    val area get() = max(0f, w) * max(0f, h)

    fun inter(o: RectN): Float {
        val iw = min(r, o.r) - max(l, o.l)
        val ih = min(b, o.b) - max(t, o.t)
        return if (iw <= 0f || ih <= 0f) 0f else iw * ih
    }

    fun iou(o: RectN): Float {
        val i = inter(o)
        val u = area + o.area - i
        return if (u <= 0f) 0f else i / u
    }

    fun union(o: RectN) = RectN(min(l, o.l), min(t, o.t), max(r, o.r), max(b, o.b))
    fun clip01() = RectN(l.coerceIn(0f, 1f), t.coerceIn(0f, 1f), r.coerceIn(0f, 1f), b.coerceIn(0f, 1f))

    /** 시계 방향 deg 회전된 프레임 좌표로 변환 (Img.rotateCw 와 같은 방향). */
    fun rotateCw(deg: Int): RectN = when (((deg % 360) + 360) % 360) {
        90 -> RectN(1f - b, l, 1f - t, r)
        180 -> RectN(1f - r, 1f - b, 1f - l, 1f - t)
        270 -> RectN(t, 1f - r, b, 1f - l)
        else -> this
    }

    fun lerp(o: RectN, a: Float) = RectN(l + (o.l - l) * a, t + (o.t - t) * a, r + (o.r - r) * a, b + (o.b - b) * a)

    companion object {
        val FULL = RectN(0f, 0f, 1f, 1f)
    }
}
