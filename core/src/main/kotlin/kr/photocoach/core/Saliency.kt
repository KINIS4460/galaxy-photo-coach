package kr.photocoach.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** 눈에 띄는 영역(시선이 가는 곳) 지도. 학습 없이 색 대비·배경 대비·디테일로 계산. */
class SaliencyMap(
    val w: Int,
    val h: Int,
    /** 0..1 */
    val s: FloatArray,
    /** OKLab L (가볍게 블러) — 수평선 검출 등에 재사용 */
    val L: FloatArray,
    val ignore: BooleanArray?,
) {
    val ii: DoubleArray = Maps.integral(s, w, h)
    val total: Double = Maps.boxSum(ii, w, h, 0, 0, w, h)

    /** 정규화 사각형 안의 질량 (프레임 밖은 0). */
    fun mass(r: RectN): Double =
        Maps.boxSum(ii, w, h, (r.l * w).toInt(), (r.t * h).toInt(), (r.r * w + 0.5f).toInt(), (r.b * h + 0.5f).toInt())

    /** 주 피사체 덩어리 (질량이 가장 큰 연결 영역). */
    fun mainRegion(): Region? {
        if (total < 1e-3) return null
        val thr = 0.38f
        val lab = IntArray(w * h) { -1 }
        val regions = ArrayList<Region>()
        val stack = IntArray(w * h)
        for (start in 0 until w * h) {
            if (lab[start] >= 0 || s[start] < thr) continue
            var sp = 0
            stack[sp++] = start
            lab[start] = regions.size
            var m = 0.0
            var mx = 0.0
            var my = 0.0
            var x0 = w
            var y0 = h
            var x1 = 0
            var y1 = 0
            var cnt = 0
            while (sp > 0) {
                val i = stack[--sp]
                val x = i % w
                val y = i / w
                val v = s[i].toDouble()
                m += v; mx += v * (x + 0.5); my += v * (y + 0.5); cnt++
                x0 = min(x0, x); y0 = min(y0, y); x1 = max(x1, x); y1 = max(y1, y)
                if (x > 0) { val j = i - 1; if (lab[j] < 0 && s[j] >= thr) { lab[j] = regions.size; stack[sp++] = j } }
                if (x < w - 1) { val j = i + 1; if (lab[j] < 0 && s[j] >= thr) { lab[j] = regions.size; stack[sp++] = j } }
                if (y > 0) { val j = i - w; if (lab[j] < 0 && s[j] >= thr) { lab[j] = regions.size; stack[sp++] = j } }
                if (y < h - 1) { val j = i + w; if (lab[j] < 0 && s[j] >= thr) { lab[j] = regions.size; stack[sp++] = j } }
            }
            regions.add(
                Region(
                    RectN(x0.toFloat() / w, y0.toFloat() / h, (x1 + 1f) / w, (y1 + 1f) / h),
                    (mx / m).toFloat() / w, (my / m).toFloat() / h, m, cnt
                )
            )
        }
        if (regions.isEmpty()) return null
        val main = regions.maxBy { it.mass }
        if (main.mass < total * 0.08) return null
        // 가까이 있는 큰 덩어리는 합친다
        var box = main.box
        var m = main.mass
        var cx = main.cx * main.mass
        var cy = main.cy * main.mass
        for (r in regions) {
            if (r === main || r.mass < main.mass * 0.35) continue
            val gap = max(
                max(r.box.l - box.r, box.l - r.box.r),
                max(r.box.t - box.b, box.t - r.box.b)
            )
            if (gap < 0.08f) {
                box = box.union(r.box); m += r.mass; cx += r.cx * r.mass; cy += r.cy * r.mass
            }
        }
        return Region(box, (cx / m).toFloat(), (cy / m).toFloat(), m, 0)
    }

    class Region(val box: RectN, val cx: Float, val cy: Float, val mass: Double, val pixels: Int)
}

object Saliency {
    private const val CW = 2.5f // OKLab a,b 가중 (L 대비 범위가 좁아서)

    fun compute(img: Img, ignore: BooleanArray? = null): SaliencyMap {
        val w = img.w
        val h = img.h
        val n = w * h
        val L = FloatArray(n)
        val A = FloatArray(n)
        val B = FloatArray(n)
        val t = FloatArray(3)
        for (i in 0 until n) {
            ColorMath.argbToOklab(img.px[i], t)
            L[i] = t[0]; A[i] = t[1] * CW; B[i] = t[2] * CW
        }
        if (ignore != null) Maps.inpaint(arrayOf(L, A, B), ignore, w, h)
        val L1 = Maps.gauss(L, w, h, 1f)
        val A1 = Maps.gauss(A, w, h, 1f)
        val B1 = Maps.gauss(B, w, h, 1f)

        // 1) 전체 평균색과의 대비
        var mL = 0.0; var mA = 0.0; var mB = 0.0
        for (i in 0 until n) { mL += L1[i]; mA += A1[i]; mB += B1[i] }
        mL /= n; mA /= n; mB /= n
        val g = FloatArray(n) { dist(L1[it] - mL.toFloat(), A1[it] - mA.toFloat(), B1[it] - mB.toFloat()) }

        // 2) 가장자리(배경) 색과의 대비 — 변마다 따로 재고 가장 비슷한 한 변은 뺀다
        val bnd = boundaryContrast(L1, A1, B1, w, h, ignore)

        // 3) 중심-주변 대비 (DoG)
        val sig = max(w, h) / 14f
        val Ls = Maps.gauss(L, w, h, sig)
        val As = Maps.gauss(A, w, h, sig)
        val Bs = Maps.gauss(B, w, h, sig)
        val c = FloatArray(n) { dist(L1[it] - Ls[it], A1[it] - As[it], B1[it] - Bs[it]) }

        // 4) 디테일 밀도
        val e = Maps.gauss(Maps.sobelMag(L1, w, h), w, h, 2f)

        norm(g, ignore); norm(bnd, ignore); norm(c, ignore); norm(e, ignore)
        val raw = FloatArray(n) { 0.22f * g[it] + 0.38f * bnd[it] + 0.25f * c[it] + 0.15f * e[it] }
        val sm = Maps.gauss(raw, w, h, 1.2f)
        val med = Maps.percentile(sm, 0.5f, ignore)
        val hi = Maps.percentile(sm, 0.99f, ignore)
        val span = max(1e-4f, hi - med)
        val s = FloatArray(n)
        for (i in 0 until n) {
            if (ignore != null && ignore[i]) continue
            val v = ((sm[i] - med) / span).coerceIn(0f, 1f)
            s[i] = v.pow(1.3f)
        }
        return SaliencyMap(w, h, s, L1, ignore)
    }

    private fun dist(a: Float, b: Float, c: Float) = sqrt(a * a + b * b + c * c)

    private fun norm(a: FloatArray, ignore: BooleanArray?) {
        val p = Maps.percentile(a, 0.98f, ignore)
        if (p <= 1e-6f) return
        for (i in a.indices) a[i] = min(1.5f, a[i] / p)
    }

    private fun boundaryContrast(L: FloatArray, A: FloatArray, B: FloatArray, w: Int, h: Int, ignore: BooleanArray?): FloatArray {
        val n = w * h
        val band = max(1, min(w, h) / 40)
        val sides = Array(4) { ArrayList<Int>() }
        val per = 36
        for (k in 0 until per) {
            val x = ((k + 0.5f) / per * w).toInt().coerceIn(0, w - 1)
            val y = ((k + 0.5f) / per * h).toInt().coerceIn(0, h - 1)
            sides[0].add(band * w + x)              // 위
            sides[1].add((h - 1 - band) * w + x)    // 아래
            sides[2].add(y * w + band)              // 왼쪽
            sides[3].add(y * w + (w - 1 - band))    // 오른쪽
        }
        val samples = sides.map { list ->
            val ok = list.filter { ignore == null || !ignore[it] }
            Triple(FloatArray(ok.size) { L[ok[it]] }, FloatArray(ok.size) { A[ok[it]] }, FloatArray(ok.size) { B[ok[it]] })
        }
        val out = FloatArray(n)
        val d = FloatArray(4)
        for (i in 0 until n) {
            var cntSides = 0
            for (sIdx in 0 until 4) {
                val (sl, sa, sb) = samples[sIdx]
                if (sl.isEmpty()) { d[sIdx] = -1f; continue }
                // 가장 가까운 3개 평균
                var b1 = 9f; var b2 = 9f; var b3 = 9f
                for (j in sl.indices) {
                    val dd = dist(L[i] - sl[j], A[i] - sa[j], B[i] - sb[j])
                    if (dd < b1) { b3 = b2; b2 = b1; b1 = dd } else if (dd < b2) { b3 = b2; b2 = dd } else if (dd < b3) b3 = dd
                }
                d[sIdx] = if (sl.size >= 3) (b1 + b2 + b3) / 3f else b1
                cntSides++
            }
            var sum = 0f
            var mn = 9f
            var cnt = 0
            for (v in d) if (v >= 0f) { sum += v; mn = min(mn, v); cnt++ }
            out[i] = if (cnt >= 2) (sum - mn) / (cnt - 1) else if (cnt == 1) sum else 0f
        }
        return out
    }
}
