package kr.photocoach.core

import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max

/** 0..1 정사각 영역 위의 확률 지도 (최댓값 1로 정규화). */
class Grid2D(val nx: Int, val ny: Int, val v: FloatArray) {
    fun at(u: Float, w: Float): Float {
        if (u < 0f || u > 1f || w < 0f || w > 1f) return 0f
        val fx = (u * nx - 0.5f).coerceIn(0f, nx - 1f)
        val fy = (w * ny - 0.5f).coerceIn(0f, ny - 1f)
        val x0 = floor(fx).toInt().coerceAtMost(nx - 2).coerceAtLeast(0)
        val y0 = floor(fy).toInt().coerceAtMost(ny - 2).coerceAtLeast(0)
        val ax = fx - x0
        val ay = fy - y0
        val a = v[y0 * nx + x0]
        val b = v[y0 * nx + x0 + 1]
        val c = v[(y0 + 1) * nx + x0]
        val d = v[(y0 + 1) * nx + x0 + 1]
        return (a * (1 - ax) + b * ax) * (1 - ay) + (c * (1 - ax) + d * ax) * ay
    }

    companion object {
        fun of(nx: Int, ny: Int, f: (Float, Float) -> Float): Grid2D {
            val v = FloatArray(nx * ny) { f((it % nx + 0.5f) / nx, (it / nx + 0.5f) / ny) }
            val m = v.max()
            if (m > 0f) for (i in v.indices) v[i] /= m
            return Grid2D(nx, ny, v)
        }
    }
}

/** 1차원 분포 (최댓값 1로 정규화). 범위 밖은 끝값에서 빠르게 감소. */
class Hist1D(val lo: Float, val hi: Float, val v: FloatArray) {
    fun at(x: Float): Float {
        val n = v.size
        val f = (x - lo) / (hi - lo) * n - 0.5f
        if (f < 0f) return v[0] * exp(f * 1.5f).coerceIn(0f, 1f)
        if (f > n - 1f) return v[n - 1] * exp(-(f - (n - 1)) * 1.5f).coerceIn(0f, 1f)
        val i = floor(f).toInt().coerceAtMost(n - 2)
        val a = f - i
        return v[i] * (1 - a) + v[i + 1] * a
    }

    companion object {
        fun of(lo: Float, hi: Float, n: Int, f: (Float) -> Float): Hist1D {
            val v = FloatArray(n) { f(lo + (it + 0.5f) / n * (hi - lo)) }
            val m = v.max()
            if (m > 0f) for (i in v.indices) v[i] /= m
            return Hist1D(lo, hi, v)
        }
    }
}

/** 장면/피사체별 "잘 찍은 사진에서 피사체가 놓이는 위치·크기" 분포. */
class CompositionPriors(
    val facePlace: Grid2D, val faceSize: Hist1D,     // 1인: 눈높이 점 / 얼굴 높이÷프레임 높이
    val groupPlace: Grid2D, val groupSize: Hist1D,   // 여러 명: 얼굴 중심 / 얼굴 묶음 폭÷프레임 폭
    val objPlace: Grid2D, val objSize: Hist1D,       // 사물: 중심 / √넓이
    val foodPlace: Grid2D, val foodSize: Hist1D,     // 음식
    val salPlace: Grid2D, val salSize: Hist1D,       // 눈에 띄는 영역
    val horizon: Hist1D,                             // 수평선 높이
    val source: String,
)

object Priors {
    private fun g(x: Float, m: Float, s: Float) = exp(-(x - m) * (x - m) / (2 * s * s))
    private fun g2(u: Float, v: Float, mu: Float, mv: Float, su: Float, sv: Float) = g(u, mu, su) * g(v, mv, sv)
    private fun logn(x: Float, peak: Float, s: Float) = if (x <= 0f) 0f else exp(-(ln(x / peak)) * (ln(x / peak)) / (2 * s * s))

    private fun thirds(u: Float, v: Float, center: Float, sig: Float): Float {
        var p = 0f
        for (a in floatArrayOf(1f / 3, 2f / 3)) for (b in floatArrayOf(1f / 3, 2f / 3)) p = max(p, g2(u, v, a, b, sig, sig))
        return max(p, center * g2(u, v, 0.5f, 0.5f, sig * 1.2f, sig * 1.2f)) + 0.04f
    }

    /** 규칙(3분할 등) 기반 기본값. 학습된 값이 있으면 그걸 쓴다. */
    val defaults = CompositionPriors(
        facePlace = Grid2D.of(16, 16) { u, v ->
            (max(max(g(u, 1f / 3, 0.07f), g(u, 2f / 3, 0.07f)), 0.9f * g(u, 0.5f, 0.07f))) * g(v, 0.34f, 0.08f) + 0.03f
        },
        faceSize = Hist1D.of(0f, 0.7f, 28) { logn(it, 0.17f, 0.55f) },
        groupPlace = Grid2D.of(16, 16) { u, v -> g2(u, v, 0.5f, 0.42f, 0.12f, 0.1f) + 0.03f },
        groupSize = Hist1D.of(0f, 1.2f, 24) { logn(it, 0.6f, 0.35f) },
        objPlace = Grid2D.of(16, 16) { u, v -> thirds(u, v, 0.85f, 0.08f) },
        objSize = Hist1D.of(0f, 1.2f, 24) { logn(it, 0.45f, 0.45f) },
        foodPlace = Grid2D.of(16, 16) { u, v -> thirds(u, v, 1.2f, 0.09f) },
        foodSize = Hist1D.of(0f, 1.2f, 24) { logn(it, 0.62f, 0.35f) },
        salPlace = Grid2D.of(16, 16) { u, v -> thirds(u, v, 0.75f, 0.08f) },
        salSize = Hist1D.of(0f, 1.2f, 24) { logn(it, 0.45f, 0.5f) },
        horizon = Hist1D.of(0f, 1f, 20) { max(g(it, 1f / 3, 0.06f), g(it, 2f / 3, 0.06f)) + 0.3f * g(it, 0.5f, 0.04f) + 0.05f },
        source = "rules",
    )

    /** 앱/엔진이 쓰는 분포 (학습 결과 우선). */
    val composition: CompositionPriors by lazy { LearnedPriors.composition() ?: defaults }
}
