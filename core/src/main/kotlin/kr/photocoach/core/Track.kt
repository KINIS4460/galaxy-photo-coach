package kr.photocoach.core

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** 회색조 이미지 (0..1). 고른 대상 따라가기(템플릿 매칭)용. */
class Gray(val w: Int, val h: Int, val v: FloatArray) {
    /** 이중선형 (가장자리는 늘려서) */
    fun at(x: Float, y: Float): Float {
        val fx = x.coerceIn(0f, w - 1f)
        val fy = y.coerceIn(0f, h - 1f)
        val x0 = min(floor(fx).toInt(), w - 1)
        val y0 = min(floor(fy).toInt(), h - 1)
        val x1 = min(x0 + 1, w - 1)
        val y1 = min(y0 + 1, h - 1)
        val ax = fx - x0
        val ay = fy - y0
        val a = v[y0 * w + x0] * (1 - ax) + v[y0 * w + x1] * ax
        val b = v[y1 * w + x0] * (1 - ax) + v[y1 * w + x1] * ax
        return a * (1 - ay) + b * ay
    }

    /** (x0,y0) 에서 rw×rh 영역을 tw×th 로 다시 뽑는다 (많이 줄일 땐 여러 점 평균). */
    fun sample(x0: Float, y0: Float, rw: Float, rh: Float, tw: Int, th: Int): Gray {
        val out = FloatArray(tw * th)
        val sx = rw / tw
        val sy = rh / th
        val nx = ceil(sx).toInt().coerceIn(1, 4)
        val ny = ceil(sy).toInt().coerceIn(1, 4)
        val inv = 1f / (nx * ny)
        for (j in 0 until th) for (i in 0 until tw) {
            var acc = 0f
            for (b in 0 until ny) for (a in 0 until nx) {
                acc += at(x0 + (i + (a + 0.5f) / nx) * sx - 0.5f, y0 + (j + (b + 0.5f) / ny) * sy - 0.5f)
            }
            out[j * tw + i] = acc * inv
        }
        return Gray(tw, th, out)
    }

}

/**
 * 밝기 + 색 (빨강−초록) 두 장. 밝기만 보면 빨간 꽃과 초록 잎, 보라 문과 진녹색 벽처럼
 * 밝기가 같은 것을 가르지 못한다.
 */
class Planes(val y: Gray, val c: Gray) {
    val w get() = y.w
    val h get() = y.h

    fun sample(x0: Float, y0: Float, rw: Float, rh: Float, tw: Int, th: Int) =
        Planes(y.sample(x0, y0, rw, rh, tw, th), c.sample(x0, y0, rw, rh, tw, th))

    companion object {
        /** 색 차이를 밝기보다 얼마나 무겁게 볼지 */
        const val CW = 0.5f

        /** 긴 변이 longSide 이하가 되게 줄여서 */
        fun of(img: Img, longSide: Int): Planes {
            val s = img.fit(longSide)
            val vy = FloatArray(s.w * s.h)
            val vc = FloatArray(s.w * s.h)
            for (i in vy.indices) {
                val p = s.px[i]
                val r = (p shr 16) and 255
                val g = (p shr 8) and 255
                val b = p and 255
                vy[i] = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
                vc[i] = CW * (r - g) / 255f
            }
            return Planes(Gray(s.w, s.h, vy), Gray(s.w, s.h, vc))
        }
    }
}

class PlanesIntegral(p: Planes) {
    val y = Integral(p.y)
    val c = Integral(p.c)
}

/** 평균을 뺀 템플릿 (밝기·색 각각, 정규화 상호상관용) */
class Tpl(
    val w: Int, val h: Int,
    val vy: FloatArray, val vc: FloatArray,
    /** 반올림 때문에 합이 정확히 0 이 아니다 */
    val sy: Double, val sc: Double,
    val norm: Float,
    /** 색 무늬가 있나 (없으면 색 곱셈은 건너뜀) */
    val hasC: Boolean,
) {
    companion object {
        private fun zeroMean(v: FloatArray): Triple<FloatArray, Double, Double> {
            val n = v.size
            var m = 0.0
            for (x in v) m += x
            val mean = (m / n).toFloat()
            val z = FloatArray(n) { v[it] - mean }
            var ss = 0.0
            var sum = 0.0
            for (x in z) { ss += x.toDouble() * x; sum += x }
            return Triple(z, sum, ss - sum * sum / n)
        }

        fun of(p: Planes): Tpl? {
            val n = p.w * p.h
            val (vy, sy, ssy) = zeroMean(p.y.v)
            val (vc, sc, ssc) = zeroMean(p.c.v)
            // 무늬가 거의 없으면 (하얀 벽 등) 맞출 수 없다. 색 무늬만 있어도 된다
            if (ssy + ssc < n * 2e-4) return null
            return Tpl(p.w, p.h, vy, vc, sy, sc, sqrt(ssy + ssc).toFloat(), ssc > n * 1e-6)
        }
    }
}

/** 합 / 제곱합 적분 영상 */
class Integral(g: Gray) {
    val w = g.w
    val h = g.h
    private val s = DoubleArray((w + 1) * (h + 1))
    private val s2 = DoubleArray((w + 1) * (h + 1))

    init {
        val W = w + 1
        for (y in 0 until h) {
            var rs = 0.0
            var rs2 = 0.0
            for (x in 0 until w) {
                val p = g.v[y * w + x].toDouble()
                rs += p
                rs2 += p * p
                s[(y + 1) * W + x + 1] = s[y * W + x + 1] + rs
                s2[(y + 1) * W + x + 1] = s2[y * W + x + 1] + rs2
            }
        }
    }

    fun sum(x: Int, y: Int, tw: Int, th: Int): Double {
        val W = w + 1
        return s[(y + th) * W + x + tw] - s[y * W + x + tw] - s[(y + th) * W + x] + s[y * W + x]
    }

    fun sum2(x: Int, y: Int, tw: Int, th: Int): Double {
        val W = w + 1
        return s2[(y + th) * W + x + tw] - s2[y * W + x + tw] - s2[(y + th) * W + x] + s2[y * W + x]
    }
}

object Ncc {
    /** 밝기·색을 이어 붙인 벡터의 정규화 상호상관 (−1..1) */
    fun at(g: Planes, ii: PlanesIntegral, t: Tpl, x: Int, y: Int): Float {
        val gw = g.w
        val n = t.w * t.h
        val smY = ii.y.sum(x, y, t.w, t.h)
        val varY = ii.y.sum2(x, y, t.w, t.h) - smY * smY / n
        val smC = ii.c.sum(x, y, t.w, t.h)
        val varC = ii.c.sum2(x, y, t.w, t.h) - smC * smC / n
        val varI = max(0.0, varY) + max(0.0, varC)
        // 거의 한 색인 곳 (벽·하늘·하얗게 날아간 곳) 은 맞출 수 없다 — 작은 반올림 오차가 크게 부풀려진다
        if (varI < n * 1e-4) return 0f
        val gy = g.y.v
        val ty = t.vy
        var dot = 0.0
        var ti = 0
        for (j in 0 until t.h) {
            var gi = (y + j) * gw + x
            var row = 0f
            for (i in 0 until t.w) row += gy[gi++] * ty[ti++]
            dot += row
        }
        if (t.hasC) {
            val gc = g.c.v
            val tc = t.vc
            ti = 0
            for (j in 0 until t.h) {
                var gi = (y + j) * gw + x
                var row = 0f
                for (i in 0 until t.w) row += gc[gi++] * tc[ti++]
                dot += row
            }
        }
        // 템플릿 합이 정확히 0 이 아닌 만큼 창 평균으로 보정 → Σ(g-ḡ)·t
        dot -= smY / n * t.sy + (if (t.hasC) smC / n * t.sc else 0.0)
        return (dot / (sqrt(varI) * t.norm)).toFloat().coerceIn(-1f, 1f)
    }

    class Hit(val x: Int, val y: Int, val score: Float, val adj: Float)

    /**
     * (px,py)=예상 왼쪽 위 모서리 주변 rad 픽셀 안에서 가장 닮은 곳.
     * adj = 점수 − 예상 위치에서 먼 만큼 조금 감점 (비슷한 게 여럿일 때 가까운 쪽).
     */
    fun search(g: Planes, ii: PlanesIntegral, t: Tpl, px: Float, py: Float, rad: Float, step: Int): Hit? {
        val maxX = g.w - t.w
        val maxY = g.h - t.h
        if (maxX < 0 || maxY < 0) return null
        val x0 = (px - rad).toInt().coerceIn(0, maxX)
        val x1 = (px + rad).toInt().coerceIn(0, maxX)
        val y0 = (py - rad).toInt().coerceIn(0, maxY)
        val y1 = (py + rad).toInt().coerceIn(0, maxY)
        val r2 = max(1f, rad * rad)
        fun adj(x: Int, y: Int, sc: Float): Float {
            val dx = x - px
            val dy = y - py
            return sc - 0.12f * ((dx * dx + dy * dy) / r2).coerceAtMost(1.5f)
        }
        var best: Hit? = null
        var y = y0
        while (y <= y1) {
            var x = x0
            while (x <= x1) {
                val sc = at(g, ii, t, x, y)
                val a = adj(x, y, sc)
                if (best == null || a > best.adj) best = Hit(x, y, sc, a)
                x += step
            }
            y += step
        }
        val c = best ?: return null
        if (step > 1) {
            for (yy in max(0, c.y - step + 1)..min(maxY, c.y + step - 1)) for (xx in max(0, c.x - step + 1)..min(maxX, c.x + step - 1)) {
                if (xx == c.x && yy == c.y) continue
                val sc = at(g, ii, t, xx, yy)
                val a = adj(xx, yy, sc)
                if (a > best!!.adj) best = Hit(xx, yy, sc, a)
            }
        }
        return best
    }
}

/**
 * 고른 대상의 모습(템플릿)을 기억했다가 새 화면에서 다시 찾는다.
 * 좌표는 똑바로 세운 분석 이미지 기준 정규화 (0..1, 화면 밖 가능).
 */
class TemplateTracker private constructor(
    /** 매칭용 이미지의 긴 변 (픽셀) */
    val matchSide: Int,
    private val src: Planes,
    private val tw0: Int,
    private val th0: Int,
) {
    /** 처음 고를 때보다 대상이 얼마나 커 보이는지 */
    var scale = 1f
        private set
    private val cache = HashMap<Int, Tpl?>()
    private var recent: Tpl? = null
    private var recentScale = 1f

    private fun tpl(s: Float): Tpl? {
        val tw = (tw0 * s).roundToInt().coerceIn(6, 120)
        val th = (th0 * s).roundToInt().coerceIn(6, 120)
        return cache.getOrPut(tw * 1000 + th) { Tpl.of(src.sample(0f, 0f, src.w.toFloat(), src.h.toFloat(), tw, th)) }
    }

    class Result(val box: RectN, val score: Float, val scale: Float)

    /**
     * @param pred 자이로로 예상한 위치 (없으면 화면 전체)
     * @param wide 놓쳤을 때: 화면 전체를 여러 배율로
     */
    fun track(img: Img, pred: RectN?, wide: Boolean): Result? {
        val g = Planes.of(img, matchSide)
        val ii = PlanesIntegral(g)
        val long = max(g.w, g.h).toFloat()
        val scales = if (wide) floatArrayOf(0.5f, 0.62f, 0.75f, 0.88f, 1f, 1.14f, 1.32f, 1.6f, 2f) else floatArrayOf(0.9f, 1f, 1.11f)
        var best: Ncc.Hit? = null
        var bestW = 0
        var bestH = 0
        var bestS = scale
        var fromRecent = false
        var bestA = 0f
        /** pen: 크기를 바꾸는 쪽은 조금 감점 (밋밋한 곳에서 크기가 혼자 커졌다 작아졌다 하지 않게) */
        fun tryTpl(t: Tpl, s: Float, rec: Boolean, pen: Float) {
            if (t.w >= g.w - 1 || t.h >= g.h - 1) return
            val hit = if (wide || pred == null) {
                Ncc.search(g, ii, t, (g.w - t.w) / 2f, (g.h - t.h) / 2f, long, 3)
            } else {
                val rad = max(1.6f * max(t.w, t.h), 0.22f * long)
                Ncc.search(g, ii, t, pred.cx * g.w - t.w / 2f, pred.cy * g.h - t.h / 2f, rad, 2)
            } ?: return
            val a = hit.adj - pen
            if (best == null || a > bestA) {
                best = hit; bestA = a; bestW = t.w; bestH = t.h; bestS = s; fromRecent = rec
            }
        }
        for (k in scales) {
            val s = (scale * k).coerceIn(0.3f, 3.5f)
            tpl(s)?.let { tryTpl(it, s, false, if (k == 1f) 0f else 0.02f) }
        }
        recent?.let { tryTpl(it, recentScale, true, 0f) }
        val b = best ?: return null
        val box = RectN(b.x.toFloat() / g.w, b.y.toFloat() / g.h, (b.x + bestW).toFloat() / g.w, (b.y + bestH).toFloat() / g.h)
        // 크기는 잘 맞았을 때만 따라간다 (약하게 맞은 한 번 때문에 엉뚱한 크기로 굳지 않게)
        if (b.score >= 0.7f) scale = bestS
        return Result(box, b.score, bestS)
    }

    /**
     * 잘 맞았을 때: 지금 모습도 기억 (각도·조명이 바뀌어도 이어서 찾게).
     * 처음 모습으로도 거의 같은 자리가 나올 때만 — 아니면 조금씩 옆으로 밀려 엉뚱한 것을 따라가게 된다.
     * @return 기억했으면 true
     */
    fun refresh(img: Img, box: RectN): Boolean {
        val g = Planes.of(img, matchSide)
        val tw = (box.w * g.w).roundToInt()
        val th = (box.h * g.h).roundToInt()
        if (tw < 6 || th < 6 || tw > 120 || th > 120) return false
        if (box.l < 0f || box.t < 0f || box.r > 1f || box.b > 1f) return false
        // 처음 모습을 지금 박스 크기로
        val orig = tpl(sqrt((box.w * g.w / tw0) * (box.h * g.h / th0))) ?: return false
        val ii = PlanesIntegral(g)
        val cx = box.cx * g.w
        val cy = box.cy * g.h
        val tol = max(2f, 0.06f * max(orig.w, orig.h))
        val hit = Ncc.search(g, ii, orig, cx - orig.w / 2f, cy - orig.h / 2f, tol + 3f, 1) ?: return false
        val hx = hit.x + orig.w / 2f
        val hy = hit.y + orig.h / 2f
        if (hit.score < 0.6f || hypot(hx - cx, hy - cy) > tol) return false
        val t = Tpl.of(g.sample(box.l * g.w, box.t * g.h, box.w * g.w, box.h * g.h, tw, th)) ?: return false
        recent = t
        recentScale = tw.toFloat() / tw0
        return true
    }

    companion object {
        /** 대상 모습 기억하기. 무늬가 너무 없으면 null. */
        fun create(img: Img, box0: RectN): TemplateTracker? {
            val box = box0.clip01()
            val long = max(img.w, img.h).toFloat()
            var bw = box.w * img.w
            var bh = box.h * img.h
            if (bw < 4f || bh < 4f) return null
            // 템플릿 넓이가 약 40×40 픽셀이 되는 해상도에서 맞춘다
            var k = sqrt(1600f / (bw * bh))
            k = k.coerceIn(96f / long, 1f)
            val side = (long * k).roundToInt()
            var tw = (bw * k).roundToInt()
            var th = (bh * k).roundToInt()
            // 너무 가늘면 주변을 조금 더 넣는다
            var l = box.l * img.w
            var t = box.t * img.h
            if (tw < 10) { val add = (10 - tw) / k; l -= add / 2; bw += add; tw = 10 }
            if (th < 10) { val add = (10 - th) / k; t -= add / 2; bh += add; th = 10 }
            if (tw > 100) tw = 100
            if (th > 100) th = 100
            val full = Planes.of(img, max(img.w, img.h))
            val up = min(2f, 1f / k)
            val src = full.sample(l, t, bw, bh, max(6, (tw * up).roundToInt()), max(6, (th * up).roundToInt()))
            val tr = TemplateTracker(side, src, tw, th)
            if (tr.tpl(1f) == null) return null
            return tr
        }
    }
}

/**
 * 폰 자세(회전 행렬)로 화면 위치 ↔ 세상 방향 바꾸기.
 * 화면 오프셋 = 미리보기 가운데로부터의 픽셀 (x 오른쪽, y 아래), disp = 화면 회전 (0..3).
 * R 은 안드로이드 회전 벡터 센서의 3×3 (기기 좌표 → 세상 좌표, 행 우선).
 */
object Cam {
    fun ray(dx: Float, dy: Float, f: Float, disp: Int, out: FloatArray) {
        val x: Float
        val y: Float
        when (disp and 3) {
            0 -> { x = dx; y = -dy }
            // ROTATION_90: 폰을 반시계로 눕힘 (위쪽이 왼쪽) → 기기 X 가 위, Y 가 왼쪽
            1 -> { x = -dy; y = -dx }
            2 -> { x = -dx; y = dy }
            // ROTATION_270: 위쪽이 오른쪽 → 기기 X 가 아래, Y 가 오른쪽
            else -> { x = dy; y = dx }
        }
        val n = sqrt(x * x + y * y + f * f)
        out[0] = x / n; out[1] = y / n; out[2] = -f / n
    }

    /** 카메라 앞쪽이면 화면 오프셋을 out 에 넣고 true */
    fun project(d: FloatArray, f: Float, disp: Int, out: FloatArray, minZ: Float = 0.1f): Boolean {
        if (-d[2] < minZ) return false
        toScreen(f * d[0] / -d[2], f * d[1] / -d[2], disp, out)
        return true
    }

    /** 기기 평면 (x,y) → 화면 방향 */
    fun toScreen(x: Float, y: Float, disp: Int, out: FloatArray) {
        when (disp and 3) {
            0 -> { out[0] = x; out[1] = -y }
            1 -> { out[0] = -y; out[1] = -x }
            2 -> { out[0] = -x; out[1] = y }
            else -> { out[0] = y; out[1] = x }
        }
    }

    fun mul(R: FloatArray, v: FloatArray, out: FloatArray) {
        val a = R[0] * v[0] + R[1] * v[1] + R[2] * v[2]
        val b = R[3] * v[0] + R[4] * v[1] + R[5] * v[2]
        val c = R[6] * v[0] + R[7] * v[1] + R[8] * v[2]
        out[0] = a; out[1] = b; out[2] = c
    }

    fun mulT(R: FloatArray, v: FloatArray, out: FloatArray) {
        val a = R[0] * v[0] + R[3] * v[1] + R[6] * v[2]
        val b = R[1] * v[0] + R[4] * v[1] + R[7] * v[2]
        val c = R[2] * v[0] + R[5] * v[1] + R[8] * v[2]
        out[0] = a; out[1] = b; out[2] = c
    }

    /** 두 자세 사이에 카메라가 바라보는 방향이 몇 도 바뀌었나 */
    fun angleDeg(Ra: FloatArray, Rb: FloatArray): Float {
        // 바라보는 방향 = 기기 −Z
        val d = Ra[2] * Rb[2] + Ra[5] * Rb[5] + Ra[8] * Rb[8]
        return Math.toDegrees(acos(d.coerceIn(-1f, 1f).toDouble())).toFloat()
    }

    /**
     * 1배 줌 기본 초점거리 (화면 픽셀). 갤럭시 기본 카메라(24mm 상당, 4:3 센서)에서
     * 미리보기 긴 변이 센서 긴 변(약 71.6°), 4:3 보다 정사각에 가까우면 짧은 변이 센서 짧은 변(약 56.8°).
     */
    fun f0(longPx: Float, shortPx: Float): Float =
        if (longPx / max(1f, shortPx) >= 4f / 3f - 0.02f) longPx / 2f / 0.7208f else shortPx / 2f / 0.5408f

    /**
     * 같은 대상을 자세 Ra 에서 a, Rb 에서 b 위치로 봤을 때 가장 잘 맞는 초점거리.
     * (카메라를 충분히 돌렸을 때만 의미 있음)
     */
    /** Ra 때 화면 (ax,ay) 에 있던 것이 Rb 때는 어디에 보이나 (초점거리 f) */
    fun predict(Ra: FloatArray, ax: Float, ay: Float, Rb: FloatArray, f: Float, disp: Int, out: FloatArray): Boolean {
        val d = FloatArray(3)
        val w = FloatArray(3)
        ray(ax, ay, f, disp, d)
        mul(Ra, d, w)
        mulT(Rb, w, d)
        return project(d, f, disp, out)
    }

    /**
     * 믿을 만할 때만 fitF: 화면에서 minPx 이상 움직였고, 맞춘 뒤 남는 오차가 움직인 거리의 20% (최소 8px) 이하.
     * 대상이 카메라를 따라 움직이거나 (걷는 사람), 자세 센서가 흘러가면 줌을 잘못 맞추게 되므로 버린다.
     */
    fun fitFChecked(Ra: FloatArray, ax: Float, ay: Float, Rb: FloatArray, bx: Float, by: Float, disp: Int, lo: Float, hi: Float, minPx: Float = 30f): Float? {
        val s = hypot(bx - ax, by - ay)
        if (s < minPx) return null
        val f = fitF(Ra, ax, ay, Rb, bx, by, disp, lo, hi) ?: return null
        val o = FloatArray(2)
        if (!predict(Ra, ax, ay, Rb, f, disp, o)) return null
        if (hypot(o[0] - bx, o[1] - by) > max(8f, 0.2f * s)) return null
        return f
    }

    fun fitF(Ra: FloatArray, ax: Float, ay: Float, Rb: FloatArray, bx: Float, by: Float, disp: Int, lo: Float, hi: Float): Float? {
        val d = FloatArray(3)
        val w = FloatArray(3)
        val o = FloatArray(2)
        fun err(f: Float): Float {
            ray(ax, ay, f, disp, d)
            mul(Ra, d, w)
            mulT(Rb, w, d)
            if (!project(d, f, disp, o)) return Float.MAX_VALUE
            return hypot(o[0] - bx, o[1] - by)
        }
        val a = ln(lo)
        val b = ln(hi)
        val n = 48
        var bi = 0
        var be = Float.MAX_VALUE
        for (i in 0..n) {
            val e = err(exp(a + (b - a) * i / n))
            if (e < be) { be = e; bi = i }
        }
        if (be == Float.MAX_VALUE) return null
        var l = a + (b - a) * max(0, bi - 1) / n
        var r = a + (b - a) * min(n, bi + 1) / n
        repeat(24) {
            val m1 = l + (r - l) * 0.382f
            val m2 = l + (r - l) * 0.618f
            if (err(exp(m1)) < err(exp(m2))) r = m2 else l = m1
        }
        val f = exp((l + r) / 2)
        // 경계에 붙으면 믿을 수 없음
        if (abs(f - lo) < lo * 0.03f || abs(f - hi) < hi * 0.03f) return null
        return f
    }
}
