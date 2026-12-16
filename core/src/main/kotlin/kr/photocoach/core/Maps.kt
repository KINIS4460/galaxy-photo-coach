package kr.photocoach.core

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** 작은 실수 맵 연산들 (블러, 백분위, 적분 영상). */
object Maps {
    fun gauss(src: FloatArray, w: Int, h: Int, sigma: Float): FloatArray {
        if (sigma < 0.3f) return src.copyOf()
        val r = max(1, ceil(sigma * 2.8f).toInt())
        val k = FloatArray(2 * r + 1) { exp(-((it - r) * (it - r)) / (2f * sigma * sigma)) }
        val ks = k.sum()
        for (i in k.indices) k[i] /= ks
        val tmp = FloatArray(w * h)
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var acc = 0f
                for (j in -r..r) {
                    val xx = min(w - 1, max(0, x + j))
                    acc += src[row + xx] * k[j + r]
                }
                tmp[row + x] = acc
            }
        }
        for (y in 0 until h) {
            for (x in 0 until w) {
                var acc = 0f
                for (j in -r..r) {
                    val yy = min(h - 1, max(0, y + j))
                    acc += tmp[yy * w + x] * k[j + r]
                }
                out[y * w + x] = acc
            }
        }
        return out
    }

    /** p (0..1) 백분위. 샘플링으로 근사. */
    fun percentile(a: FloatArray, p: Float, mask: BooleanArray? = null): Float {
        val step = max(1, a.size / 6000)
        val list = ArrayList<Float>(a.size / step + 1)
        var i = 0
        while (i < a.size) {
            if (mask == null || !mask[i]) list.add(a[i])
            i += step
        }
        if (list.isEmpty()) return 0f
        list.sort()
        return list[((list.size - 1) * p).toInt().coerceIn(0, list.size - 1)]
    }

    /** (w+1)*(h+1) 적분 영상. */
    fun integral(a: FloatArray, w: Int, h: Int): DoubleArray {
        val ii = DoubleArray((w + 1) * (h + 1))
        for (y in 0 until h) {
            var rowSum = 0.0
            for (x in 0 until w) {
                rowSum += a[y * w + x]
                ii[(y + 1) * (w + 1) + x + 1] = ii[y * (w + 1) + x + 1] + rowSum
            }
        }
        return ii
    }

    /** 적분 영상에서 픽셀 사각형 [x0,x1)×[y0,y1) 합 (자동 클리핑). */
    fun boxSum(ii: DoubleArray, w: Int, h: Int, x0: Int, y0: Int, x1: Int, y1: Int): Double {
        val a = x0.coerceIn(0, w)
        val b = y0.coerceIn(0, h)
        val c = x1.coerceIn(0, w)
        val d = y1.coerceIn(0, h)
        if (c <= a || d <= b) return 0.0
        val s = w + 1
        return ii[d * s + c] - ii[b * s + c] - ii[d * s + a] + ii[b * s + a]
    }

    fun sobelMag(L: FloatArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            val gx = (L[i - w + 1] + 2 * L[i + 1] + L[i + w + 1]) - (L[i - w - 1] + 2 * L[i - 1] + L[i + w - 1])
            val gy = (L[i + w - 1] + 2 * L[i + w] + L[i + w + 1]) - (L[i - w - 1] + 2 * L[i - w] + L[i - w + 1])
            out[i] = sqrt(gx * gx + gy * gy)
        }
        return out
    }

    /** 무시 영역을 주변 값으로 채운다 (가장자리 오인 방지). */
    fun inpaint(chs: Array<FloatArray>, ignore: BooleanArray, w: Int, h: Int) {
        val n = w * h
        val known = BooleanArray(n) { !ignore[it] }
        if (known.none { it }) return
        var remaining = known.count { !it }
        var guard = 0
        while (remaining > 0 && guard++ < w + h) {
            val newly = ArrayList<Int>()
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x
                if (known[i]) continue
                var cnt = 0
                val acc = FloatArray(chs.size)
                if (x > 0 && known[i - 1]) { for (c in chs.indices) acc[c] += chs[c][i - 1]; cnt++ }
                if (x < w - 1 && known[i + 1]) { for (c in chs.indices) acc[c] += chs[c][i + 1]; cnt++ }
                if (y > 0 && known[i - w]) { for (c in chs.indices) acc[c] += chs[c][i - w]; cnt++ }
                if (y < h - 1 && known[i + w]) { for (c in chs.indices) acc[c] += chs[c][i + w]; cnt++ }
                if (cnt > 0) {
                    for (c in chs.indices) chs[c][i] = acc[c] / cnt
                    newly.add(i)
                }
            }
            for (i in newly) known[i] = true
            remaining -= newly.size
            if (newly.isEmpty()) break
        }
    }

    fun absMax(a: FloatArray): Float {
        var m = 0f
        for (v in a) m = max(m, abs(v))
        return m
    }
}
