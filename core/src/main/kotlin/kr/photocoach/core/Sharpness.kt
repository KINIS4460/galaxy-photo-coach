package kr.photocoach.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 초점이 흐린지 본다 (세운 분석 이미지, 긴 변 ≤ 720 에 맞춘 값).
 *
 *  - crete: 일부러 한 번 더 흐리게 했을 때 이웃 화소 차이가 얼마나 그대로 남나 (Crete 2007).
 *    0 = 또렷 … 1 = 흐림. 밝기 대비와 상관없다.
 *  - tileP75: 칸마다 가장 또렷한 1% 의 라플라시안 크기 → 그 75번째 백분위 (또렷한 무늬가 남아 있나).
 *
 * 둘 다 넘을 때만 흐리다고 본다. 잘 찍은 사진 600장 가운데 영역에서 5~7%, 가우스 흐림 σ1.0 에서 63~76%,
 * σ1.5 에서 99% 가 흐림으로 나왔고, 폰 미리보기 17장 중에는 초점이 나간 한 장만 걸렸다.
 * 분석 이미지를 쌍선형으로 한 번에 많이 줄이면 계단 무늬 때문에 또렷하게 나오므로, 반씩 줄인 이미지로 잰다.
 * 카메라 격자선 자리(⅓·⅔ 띠)와 가릴 곳(카메라 버튼 등)은 뺀다.
 */
object Sharpness {
    class Result(val crete: Float, val tileP75: Float, val pixels: Int) {
        val blurry: Boolean get() = pixels >= MIN_PIXELS && crete >= CRETE_BLUR && tileP75 <= TILE_BLUR
        override fun toString() = "crete=%.3f p75=%.0f px=%d%s".format(crete, tileP75, pixels, if (blurry) " 흐림" else "")
    }

    const val CRETE_BLUR = 0.36f
    const val TILE_BLUR = 130f
    const val MIN_PIXELS = 4000

    /** box·masks = 세운 이미지 기준 정규화. 판단할 수 없으면 null */
    fun measure(img: Img, box: RectN, masks: List<RectN> = emptyList()): Result? {
        val w = img.w
        val h = img.h
        if (w < 32 || h < 32) return null
        val x0 = (box.l * w).toInt().coerceIn(0, w)
        val x1 = (box.r * w).toInt().coerceIn(0, w)
        val y0 = (box.t * h).toInt().coerceIn(0, h)
        val y1 = (box.b * h).toInt().coerceIn(0, h)
        if (x1 - x0 < 16 || y1 - y0 < 16) return null

        // 볼 곳: 박스 안, 가장자리 3화소와 격자선 띠, 가릴 곳은 뺀다
        val ok = BooleanArray(w * h)
        val bx = max(2, (0.012f * w).toInt())
        val by = max(2, (0.012f * h).toInt())
        val gx1 = (w / 3f).toInt()
        val gx2 = (2f * w / 3f).toInt()
        val gy1 = (h / 3f).toInt()
        val gy2 = (2f * h / 3f).toInt()
        for (y in y0 until y1) {
            if (y < 3 || y >= h - 3 || abs(y - gy1) <= by || abs(y - gy2) <= by) continue
            for (x in x0 until x1) {
                if (x < 3 || x >= w - 3 || abs(x - gx1) <= bx || abs(x - gx2) <= bx) continue
                ok[y * w + x] = true
            }
        }
        for (m in masks) {
            val mx0 = (m.l * w).toInt().coerceIn(0, w)
            val mx1 = (m.r * w).toInt().coerceIn(0, w)
            val my0 = (m.t * h).toInt().coerceIn(0, h)
            val my1 = (m.b * h).toInt().coerceIn(0, h)
            for (y in my0 until my1) for (x in mx0 until mx1) ok[y * w + x] = false
        }

        // 밝기 (박스 둘레 몇 화소까지만)
        val rx0 = max(0, x0 - 5)
        val rx1 = min(w, x1 + 5)
        val ry0 = max(0, y0 - 5)
        val ry1 = min(h, y1 + 5)
        val g = FloatArray(w * h)
        for (y in ry0 until ry1) for (x in rx0 until rx1) {
            val p = img.px[y * w + x]
            g[y * w + x] = 0.299f * ((p shr 16) and 255) + 0.587f * ((p shr 8) and 255) + 0.114f * (p and 255)
        }

        // 세로 · 가로 9칸 평균 (다시 흐리게 한 것)
        val bv = FloatArray(w * h)
        val bh = FloatArray(w * h)
        for (y in max(0, y0 - 1) until min(h, y1 + 1)) for (x in max(0, x0 - 1) until min(w, x1 + 1)) {
            var sv = 0f
            var sh = 0f
            for (k in -4..4) {
                sv += g[(y + k).coerceIn(ry0, ry1 - 1) * w + x]
                sh += g[y * w + (x + k).coerceIn(rx0, rx1 - 1)]
            }
            bv[y * w + x] = sv / 9f
            bh[y * w + x] = sh / 9f
        }
        var sFv = 0.0
        var sVv = 0.0
        var sFh = 0.0
        var sVh = 0.0
        var n = 0
        for (y in y0 until y1) for (x in x0 until x1) {
            val i = y * w + x
            if (!ok[i]) continue
            n++
            if (y + 1 < h && ok[i + w]) {
                val dF = abs(g[i + w] - g[i])
                sFv += dF
                sVv += max(0f, dF - abs(bv[i + w] - bv[i]))
            }
            if (x + 1 < w && ok[i + 1]) {
                val dF = abs(g[i + 1] - g[i])
                sFh += dF
                sVh += max(0f, dF - abs(bh[i + 1] - bh[i]))
            }
        }
        val crete = max(
            if (sFv > 1e-6) ((sFv - sVv) / sFv).toFloat() else 0f,
            if (sFh > 1e-6) ((sFh - sVh) / sFh).toFloat() else 0f,
        )

        // 칸마다 가장 또렷한 1% (라플라시안 [[2,0,2],[0,-8,0],[2,0,2]])
        val ts = max(24, min(w, h) / 8)
        val tiles = ArrayList<Float>()
        val buf = FloatArray(ts * ts)
        var ty = y0
        while (ty + ts <= y1) {
            var tx = x0
            while (tx + ts <= x1) {
                var k = 0
                for (y in ty until ty + ts) for (x in tx until tx + ts) {
                    val i = y * w + x
                    if (!ok[i]) continue
                    val l = 2f * (g[i - w - 1] + g[i - w + 1] + g[i + w - 1] + g[i + w + 1]) - 8f * g[i]
                    buf[k++] = abs(l)
                }
                if (k >= ts * ts / 2) tiles.add(pct(buf, k, 0.99f))
                tx += ts
            }
            ty += ts
        }
        val p75 = if (tiles.isEmpty()) Float.MAX_VALUE else tiles.toFloatArray().let { pct(it, it.size, 0.75f) }
        return Result(crete, p75, n)
    }

    /** 앞 n 개의 q 백분위 (numpy 처럼 선형 보간). a 의 앞부분을 정렬한다 */
    private fun pct(a: FloatArray, n: Int, q: Float): Float {
        a.sort(0, n)
        val r = q * (n - 1)
        val lo = r.toInt()
        val hi = min(n - 1, lo + 1)
        return a[lo] + (a[hi] - a[lo]) * (r - lo)
    }
}
