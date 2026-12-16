package kr.photocoach.core

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** 장면별 목표 색감 (잘 찍은 사진들의 통계). L 은 OKLab 밝기, a/b 는 OKLab 색 좌표. */
data class ColorProfile(
    val p05: Float, val p25: Float, val p50: Float, val p75: Float, val p95: Float,
    val chroma: Float,
    val castA: Float, val castB: Float,
    val shadowA: Float, val shadowB: Float,
    val highA: Float, val highB: Float,
    val n: Int = 0,
)

/** 한 장의 색 통계. */
class ColorStats(
    val p02: Float, val p05: Float, val p25: Float, val p50: Float, val p75: Float, val p95: Float, val p98: Float,
    val meanL: Float,
    val chroma: Float,
    val castA: Float, val castB: Float, val neutralFrac: Float,
    val shadowA: Float, val shadowB: Float,
    val highA: Float, val highB: Float,
    /** 위쪽 1/3 중 노을색 비율 */
    val warmSky: Float,
    /** 피부색 비율 */
    val skinFrac: Float,
    /** 채도 가중 색상 히스토그램 (30도 × 12) */
    val hueHist: FloatArray,
)

object ColorAnalyzer {
    fun analyze(img0: Img): ColorStats {
        val img = img0.fit(256)
        val n = img.w * img.h
        val hist = IntArray(512)
        val t = FloatArray(3)
        var sumL = 0.0
        var sumC = 0.0
        var nA = 0.0; var nB = 0.0; var nN = 0
        var sA = 0.0; var sB = 0.0; var sN = 0
        var hA = 0.0; var hB = 0.0; var hN = 0
        var allA = 0.0; var allB = 0.0
        var warm = 0; var topN = 0
        var skin = 0
        val hue = FloatArray(12)
        val topRows = img.h / 3
        for (i in 0 until n) {
            ColorMath.argbToOklab(img.px[i], t)
            val L = t[0]; val a = t[1]; val b = t[2]
            val c = sqrt(a * a + b * b)
            hist[(L * 511f).toInt().coerceIn(0, 511)]++
            sumL += L; sumC += c
            allA += a; allB += b
            if (c < 0.05f) {
                if (c < 0.035f && L in 0.28f..0.85f) { nA += a; nB += b; nN++ }
                if (L < 0.38f && L > 0.06f) { sA += a; sB += b; sN++ }
                if (L > 0.70f && L < 0.97f) { hA += a; hB += b; hN++ }
            }
            val hd = ColorMath.hueDeg(a, b)
            if (c > 0.02f) hue[((hd / 30f).toInt()).coerceIn(0, 11)] += c
            if (i / img.w < topRows) {
                topN++
                if (c > 0.05f && L > 0.35f && (hd in 5f..95f || hd > 330f)) warm++
            }
            if (c in 0.03f..0.16f && L in 0.42f..0.92f && hd in 30f..80f) skin++
        }
        var acc = 0
        fun pct(p: Float): Float {
            val target = (n * p).toInt()
            acc = 0
            for (k in 0 until 512) { acc += hist[k]; if (acc > target) return (k + 0.5f) / 511f }
            return 1f
        }
        val hs = hue.sum().coerceAtLeast(1e-6f)
        for (k in hue.indices) hue[k] /= hs
        val gwA = (allA / n).toFloat()
        val gwB = (allB / n).toFloat()
        return ColorStats(
            pct(0.02f), pct(0.05f), pct(0.25f), pct(0.5f), pct(0.75f), pct(0.95f), pct(0.98f),
            (sumL / n).toFloat(), (sumC / n).toFloat(),
            if (nN > 20) (nA / nN).toFloat() else gwA * 0.5f,
            if (nN > 20) (nB / nN).toFloat() else gwB * 0.5f,
            nN.toFloat() / n,
            if (sN > 20) (sA / sN).toFloat() else gwA * 0.5f, if (sN > 20) (sB / sN).toFloat() else gwB * 0.5f,
            if (hN > 20) (hA / hN).toFloat() else gwA * 0.5f, if (hN > 20) (hB / hN).toFloat() else gwB * 0.5f,
            if (topN > 0) warm.toFloat() / topN else 0f,
            skin.toFloat() / n,
            hue,
        )
    }
}

/** 단조 3차 곡선 (Fritsch–Carlson). */
class ToneCurve(xs: FloatArray, ys: FloatArray) {
    private val x: FloatArray
    private val y: FloatArray
    private val m: FloatArray

    init {
        // 너무 가까운 점 제거 + 단조 보장
        val px = ArrayList<Float>()
        val py = ArrayList<Float>()
        for (i in xs.indices) {
            if (px.isNotEmpty() && (xs[i] - px.last() < 0.03f || ys[i] <= py.last() + 0.005f)) {
                if (i == xs.size - 1) { px[px.size - 1] = xs[i]; py[py.size - 1] = max(ys[i], py.last()) }
                continue
            }
            px.add(xs[i]); py.add(ys[i])
        }
        x = px.toFloatArray(); y = py.toFloatArray()
        val k = x.size
        val d = FloatArray(k - 1) { (y[it + 1] - y[it]) / (x[it + 1] - x[it]) }
        m = FloatArray(k)
        m[0] = d[0]; m[k - 1] = d[k - 2]
        for (i in 1 until k - 1) m[i] = if (d[i - 1] * d[i] <= 0f) 0f else (d[i - 1] + d[i]) / 2f
        for (i in 0 until k - 1) {
            if (d[i] == 0f) { m[i] = 0f; m[i + 1] = 0f; continue }
            val a = m[i] / d[i]
            val b = m[i + 1] / d[i]
            val s = a * a + b * b
            if (s > 9f) {
                val tt = 3f / sqrt(s)
                m[i] = tt * a * d[i]; m[i + 1] = tt * b * d[i]
            }
        }
    }

    fun map(v: Float): Float {
        if (v <= x[0]) return y[0] + (v - x[0]) * m[0]
        if (v >= x[x.size - 1]) return y[y.size - 1] + (v - x[x.size - 1]) * m[m.size - 1]
        var i = 0
        while (i < x.size - 2 && v > x[i + 1]) i++
        val h = x[i + 1] - x[i]
        val t = (v - x[i]) / h
        val t2 = t * t
        val t3 = t2 * t
        return (2 * t3 - 3 * t2 + 1) * y[i] + (t3 - 2 * t2 + t) * h * m[i] + (-2 * t3 + 3 * t2) * y[i + 1] + (t3 - t2) * h * m[i + 1]
    }
}

/** 색상 구간별 미세 조정. */
data class HueTweak(val center: Float, val width: Float, val chroma: Float = 1f, val dL: Float = 0f)

class GradeParams(
    val gainR: Float, val gainG: Float, val gainB: Float,
    val curve: ToneCurve,
    val chromaGain: Float,
    val shadowA: Float, val shadowB: Float, val highA: Float, val highB: Float,
    val tweaks: List<HueTweak>,
    val skinProtect: Float,
    val summary: String,
)

object ColorGrader {
    /** 대비를 늘릴 기준점: 0 = 사진 중간 밝기, 1 = 중간 회색(0.55). lab 에서 튜닝. */
    var pivotMix = 0.5f
    /** 대비 복원 세기 (지수). lab 에서 튜닝. */
    var stretchPow = 0.65f
    /** 장면별 기본 목표값 (학습 전 기본값). */
    private fun defaultProfile(t: SceneType): ColorProfile = when (t) {
        SceneType.SUNSET -> ColorProfile(0.12f, 0.36f, 0.52f, 0.68f, 0.88f, 0.10f, 0.018f, 0.040f, 0.012f, 0.020f, 0.012f, 0.045f)
        SceneType.NIGHT -> ColorProfile(0.04f, 0.14f, 0.26f, 0.42f, 0.78f, 0.07f, 0.004f, 0.006f, 0.000f, -0.010f, 0.006f, 0.020f)
        SceneType.FOOD -> ColorProfile(0.18f, 0.45f, 0.60f, 0.74f, 0.92f, 0.085f, 0.006f, 0.020f, 0.006f, 0.012f, 0.004f, 0.018f)
        SceneType.LANDSCAPE -> ColorProfile(0.15f, 0.40f, 0.56f, 0.70f, 0.90f, 0.075f, -0.002f, 0.004f, -0.004f, -0.002f, 0.002f, 0.012f)
        SceneType.BEACH -> ColorProfile(0.20f, 0.48f, 0.63f, 0.76f, 0.93f, 0.075f, -0.004f, -0.002f, -0.006f, -0.006f, 0.002f, 0.010f)
        SceneType.PORTRAIT, SceneType.GROUP -> ColorProfile(0.14f, 0.42f, 0.58f, 0.72f, 0.91f, 0.055f, 0.004f, 0.012f, 0.002f, 0.004f, 0.004f, 0.014f)
        SceneType.SNOW -> ColorProfile(0.24f, 0.58f, 0.74f, 0.86f, 0.96f, 0.035f, -0.002f, -0.006f, -0.004f, -0.010f, 0.000f, 0.000f)
        SceneType.INDOOR -> ColorProfile(0.12f, 0.36f, 0.52f, 0.68f, 0.88f, 0.050f, 0.006f, 0.018f, 0.004f, 0.010f, 0.004f, 0.020f)
        SceneType.FLOWER -> ColorProfile(0.14f, 0.40f, 0.56f, 0.71f, 0.91f, 0.095f, 0.002f, 0.010f, 0.000f, 0.004f, 0.002f, 0.012f)
        SceneType.CITY -> ColorProfile(0.12f, 0.36f, 0.52f, 0.68f, 0.89f, 0.045f, 0.000f, 0.004f, -0.004f, -0.006f, 0.004f, 0.012f)
        SceneType.PET -> ColorProfile(0.14f, 0.40f, 0.56f, 0.71f, 0.90f, 0.055f, 0.004f, 0.014f, 0.002f, 0.006f, 0.004f, 0.016f)
        SceneType.OBJECT, SceneType.DOCUMENT -> ColorProfile(0.16f, 0.44f, 0.60f, 0.75f, 0.93f, 0.055f, 0.000f, 0.004f, 0.000f, 0.000f, 0.002f, 0.008f)
        SceneType.GENERAL -> ColorProfile(0.14f, 0.40f, 0.56f, 0.71f, 0.90f, 0.065f, 0.002f, 0.008f, 0.000f, 0.002f, 0.003f, 0.012f)
    }

    fun profile(t: SceneType): ColorProfile = LearnedPriors.color(t) ?: defaultProfile(t)

    private fun tweaks(t: SceneType): List<HueTweak> = when (t) {
        SceneType.SUNSET -> listOf(HueTweak(45f, 45f, 1.12f), HueTweak(5f, 30f, 1.06f), HueTweak(330f, 25f, 1.05f))
        SceneType.LANDSCAPE -> listOf(HueTweak(245f, 40f, 1.10f, -0.015f), HueTweak(135f, 40f, 1.06f))
        SceneType.BEACH -> listOf(HueTweak(235f, 45f, 1.10f, -0.01f), HueTweak(195f, 30f, 1.08f))
        SceneType.FOOD -> listOf(HueTweak(55f, 45f, 1.08f, 0.01f), HueTweak(25f, 25f, 1.05f))
        SceneType.FLOWER -> listOf(HueTweak(140f, 40f, 1.05f), HueTweak(350f, 50f, 1.06f))
        SceneType.NIGHT -> listOf(HueTweak(65f, 25f, 0.94f))
        SceneType.SNOW -> listOf(HueTweak(250f, 40f, 0.94f))
        SceneType.PORTRAIT, SceneType.GROUP -> listOf(HueTweak(140f, 50f, 0.96f), HueTweak(240f, 50f, 0.97f))
        SceneType.CITY -> listOf(HueTweak(60f, 40f, 0.97f))
        else -> emptyList()
    }

    /**
     * @param strength 0..1 (약 0.45 / 중 0.7 / 강 1.0)
     */
    fun plan(st: ColorStats, scene: SceneType, strength: Float, faces: Boolean = false): GradeParams {
        val k = strength.coerceIn(0f, 1.2f)
        val pr = profile(scene)
        val mono = st.chroma < 0.012f

        // 1) 화이트밸런스: 목표 색에서 많이 벗어난 만큼만 (조금 틀어진 건 분위기일 수 있어 그대로)
        val trust = (st.neutralFrac / 0.06f).coerceIn(0.25f, 1f)
        var dA0 = pr.castA - st.castA
        var dB0 = pr.castB - st.castB
        val dev = sqrt(dA0 * dA0 + dB0 * dB0)
        val tol = 0.006f
        if (dev <= tol) { dA0 = 0f; dB0 = 0f } else { dA0 *= (dev - tol) / dev; dB0 *= (dev - tol) / dev }
        // 실내·음식·노을·야경의 따뜻한 빛은 일부러인 경우가 많다 → 따뜻함을 빼는 쪽은 살짝만
        val warmScene = scene == SceneType.INDOOR || scene == SceneType.FOOD || scene == SceneType.SUNSET || scene == SceneType.NIGHT
        val corr = when {
            scene == SceneType.SNOW -> 0.8f
            warmScene && dB0 < 0f -> 0.25f
            warmScene -> 0.45f
            else -> 0.6f
        }
        var dA = dA0 * k * corr * trust
        var dB = dB0 * k * corr * trust
        val mag = sqrt(dA * dA + dB * dB)
        val lim = 0.016f
        if (mag > lim) { dA *= lim / mag; dB *= lim / mag }
        if (mono) { dA = 0f; dB = 0f }
        val g = wbGains(st.castA, st.castB, st.castA + dA, st.castB + dB)

        // 2) 톤: 사진 자신의 중간 밝기를 기준으로 대비만 되살린다 (평균 사진 밝기로 끌고 가지 않음)
        val spread = (st.p95 - st.p05).coerceAtLeast(0.05f)
        val tSpread = pr.p95 - pr.p05
        var stretch = if (spread < tSpread) (tSpread / spread).pow(k * stretchPow).coerceAtMost(1.4f) else 1f
        if (scene == SceneType.DOCUMENT) stretch = max(stretch, 1f + 0.12f * k)
        // 노출: 그 장면의 보통 범위를 크게 벗어날 때만
        val loL = pr.p50 - 0.15f
        val hiL = pr.p50 + 0.25f
        var shift = when {
            st.p50 < loL -> min(0.08f, (loL - st.p50) * k * 0.9f)
            st.p50 > hiL -> -min(0.025f, (st.p50 - hiL) * k * 0.5f)
            else -> 0f
        }
        // 인물은 어둡게 만들지 않는다 (얼굴은 밝은 쪽이 보기 좋음)
        if (faces || scene == SceneType.PORTRAIT || scene == SceneType.GROUP) shift = max(shift, 0f)
        if (scene == SceneType.NIGHT) shift = min(shift, 0.025f)
        if (scene == SceneType.SNOW) shift = max(shift, 0f)
        val pivot = st.p50 * (1f - pivotMix) + 0.55f * pivotMix
        fun tone(x: Float) = pivot + shift + (x - pivot) * stretch
        val xs = floatArrayOf(0f, st.p05, st.p25, st.p50, st.p75, st.p95, 1f)
        var y05 = tone(st.p05).coerceIn(st.p05 * 0.35f, st.p05 + 0.08f)
        val y25 = tone(st.p25)
        val y50 = tone(st.p50)
        val y75 = tone(st.p75)
        var y95 = tone(st.p95)
        if (scene == SceneType.NIGHT) y05 = min(y05, st.p05) // 밤은 검정 유지
        y95 = min(y95, 0.985f).coerceAtLeast(st.p95 - 0.04f)
        val curve = ToneCurve(xs, floatArrayOf(0f, max(0.002f, y05), y25, y50, y75, y95, 1f))

        // 3) 채도: 그 장면의 보통보다 탁할 때만 올린다 (원래 진한 색은 그대로)
        var cg = 1f
        if (!mono && st.chroma > 1e-3f) {
            val ratio = pr.chroma / st.chroma
            cg = when {
                ratio > 1f -> ratio.pow(k * 0.6f).coerceAtMost(1.3f)
                ratio < 0.55f -> ratio.pow(k * 0.25f).coerceAtLeast(0.92f) // 과하게 쨍한 것만 살짝 진정
                else -> 1f
            }
        }
        if (scene == SceneType.DOCUMENT) cg = min(cg, 1.05f)

        // 4) 그림자/하이라이트 색조 (잘 찍은 사진의 경향)
        fun cl(v: Float) = v.coerceIn(-0.012f, 0.012f)
        val sA = cl((pr.shadowA - pr.castA) * k)
        val sB = cl((pr.shadowB - pr.castB) * k)
        val hA = cl((pr.highA - pr.castA) * k)
        val hB = cl((pr.highB - pr.castB) * k)

        val tw = tweaks(scene).map { HueTweak(it.center, it.width, 1f + (it.chroma - 1f) * k, it.dL * k) }
        val skin = if (faces || scene == SceneType.PORTRAIT || scene == SceneType.GROUP) 0.75f else 0.4f

        val warmTxt = when {
            dB > 0.004f -> "따뜻하게"
            dB < -0.004f -> "차갑게"
            else -> ""
        }
        val briTxt = when {
            y50 - st.p50 > 0.02f -> "밝게"
            y50 - st.p50 < -0.02f -> "차분하게"
            else -> ""
        }
        val satTxt = when {
            cg > 1.04f -> "선명하게"
            cg < 0.97f -> "부드럽게"
            else -> ""
        }
        val conTxt = if (stretch > 1.06f) "또렷하게" else ""
        val summary = listOf(briTxt, conTxt, warmTxt, satTxt).filter { it.isNotEmpty() }.take(3).joinToString(" · ").ifEmpty { "자연스럽게" }
        return GradeParams(g[0], g[1], g[2], curve, cg, sA, sB, hA, hB, tw, skin, summary)
    }

    /** OKLab 회색 (L=0.6, a,b) 를 다른 회색으로 옮기는 선형 RGB 게인 (밝기 유지). */
    private fun wbGains(a0: Float, b0: Float, a1: Float, b1: Float): FloatArray {
        val c0 = FloatArray(3)
        val c1 = FloatArray(3)
        ColorMath.oklabToLin(0.6f, a0, b0, c0)
        ColorMath.oklabToLin(0.6f, a1, b1, c1)
        val g = FloatArray(3) { if (c0[it] > 1e-4f) c1[it] / c0[it] else 1f }
        val y0 = 0.2126f * c0[0] + 0.7152f * c0[1] + 0.0722f * c0[2]
        val y1 = 0.2126f * c1[0] + 0.7152f * c1[1] + 0.0722f * c1[2]
        val norm = if (y1 > 1e-4f) y0 / y1 else 1f
        for (i in 0..2) g[i] = (g[i] * norm).coerceIn(0.75f, 1.35f)
        return g
    }

    private fun smooth(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }

    private fun hueW(h: Float, c: Float, w: Float): Float {
        var d = abs(h - c)
        if (d > 180f) d = 360f - d
        return if (d >= w) 0f else 0.5f + 0.5f * cos(Math.PI.toFloat() * d / w)
    }

    /** 한 색(선형 RGB)에 보정을 적용 → 선형 RGB (출력 범위 안으로). */
    fun gradeLinear(p: GradeParams, r0: Float, g0: Float, b0: Float, out: FloatArray, lab: FloatArray) {
        ColorMath.linToOklab(r0 * p.gainR, g0 * p.gainG, b0 * p.gainB, lab)
        val L = lab[0]
        var a = lab[1]
        var b = lab[2]
        var L2 = p.curve.map(L.coerceIn(0f, 1f)).coerceIn(0f, 1f)
        val c = sqrt(a * a + b * b)
        val h = ColorMath.hueDeg(a, b)
        // 생동감: 탁한 색은 더, 이미 진한 색은 덜
        // (거의 회색인 색은 덜: 흰 벽·하늘의 미세한 색 틀어짐까지 키우지 않게)
        val vib = (1.25f - 0.75f * smooth(0f, 0.18f, c)) * (0.25f + 0.75f * smooth(0.004f, 0.03f, c))
        var mul = 1f + (p.chromaGain - 1f) * vib
        // 피부 보호
        val skinW = hueW(h, 55f, 30f) * smooth(0.02f, 0.05f, c) * (1f - smooth(0.16f, 0.22f, c))
        if (skinW > 0f && mul > 1f) mul = 1f + (mul - 1f) * (1f - p.skinProtect * skinW)
        val colored = smooth(0.015f, 0.06f, c)
        for (t in p.tweaks) {
            val wgt = hueW(h, t.center, t.width) * colored
            if (wgt <= 0f) continue
            mul *= 1f + (t.chroma - 1f) * wgt
            L2 += t.dL * wgt
        }
        a *= mul
        b *= mul
        val ws = 1f - smooth(0.12f, 0.5f, L2)
        val wh = smooth(0.55f, 0.92f, L2)
        a += p.shadowA * ws + p.highA * wh
        b += p.shadowB * ws + p.highB * wh
        L2 = L2.coerceIn(0f, 1f)
        // 색역 안으로: 채도를 줄여가며
        ColorMath.oklabToLin(L2, a, b, out)
        if (out[0] < -1e-4f || out[1] < -1e-4f || out[2] < -1e-4f || out[0] > 1.0001f || out[1] > 1.0001f || out[2] > 1.0001f) {
            var lo = 0f
            var hi = 1f
            repeat(7) {
                val mid = (lo + hi) / 2f
                ColorMath.oklabToLin(L2, a * mid, b * mid, out)
                if (out[0] < 0f || out[1] < 0f || out[2] < 0f || out[0] > 1f || out[1] > 1f || out[2] > 1f) hi = mid else lo = mid
            }
            ColorMath.oklabToLin(L2, a * lo, b * lo, out)
        }
        for (i in 0..2) out[i] = out[i].coerceIn(0f, 1f)
    }

    fun buildLut(p: GradeParams, n: Int = 33): Lut3D {
        val data = FloatArray(n * n * n * 3)
        val out = FloatArray(3)
        val lab = FloatArray(3)
        val lin = FloatArray(n) { ColorMath.srgbToLinear(it / (n - 1f)) }
        var o = 0
        for (ri in 0 until n) for (gi in 0 until n) for (bi in 0 until n) {
            gradeLinear(p, lin[ri], lin[gi], lin[bi], out, lab)
            data[o++] = ColorMath.linearToSrgb(out[0]) * 255f
            data[o++] = ColorMath.linearToSrgb(out[1]) * 255f
            data[o++] = ColorMath.linearToSrgb(out[2]) * 255f
        }
        return Lut3D(n, data)
    }
}

/** 3D LUT (사면체 보간). */
class Lut3D(val n: Int, val data: FloatArray) {
    private val idx = IntArray(256)
    private val frac = FloatArray(256)

    init {
        for (v in 0..255) {
            val f = v * (n - 1) / 255f
            val i = min(n - 2, f.toInt())
            idx[v] = i
            frac[v] = f - i
        }
    }

    fun apply(px: IntArray, from: Int = 0, to: Int = px.size) {
        val d = data
        val n2 = n * n
        for (i in from until to) {
            val p = px[i]
            val r = (p shr 16) and 255
            val g = (p shr 8) and 255
            val b = p and 255
            val ri = idx[r]; val gi = idx[g]; val bi = idx[b]
            val fr = frac[r]; val fg = frac[g]; val fb = frac[b]
            val c000 = ((ri * n2) + gi * n + bi) * 3
            val c100 = c000 + n2 * 3
            val c010 = c000 + n * 3
            val c001 = c000 + 3
            val c110 = c100 + n * 3
            val c101 = c100 + 3
            val c011 = c010 + 3
            val c111 = c110 + 3
            var or = 0f; var og = 0f; var ob = 0f
            for (ch in 0..2) {
                val v000 = d[c000 + ch]; val v111 = d[c111 + ch]
                val v = if (fr > fg) {
                    if (fg > fb) v000 + fr * (d[c100 + ch] - v000) + fg * (d[c110 + ch] - d[c100 + ch]) + fb * (v111 - d[c110 + ch])
                    else if (fr > fb) v000 + fr * (d[c100 + ch] - v000) + fb * (d[c101 + ch] - d[c100 + ch]) + fg * (v111 - d[c101 + ch])
                    else v000 + fb * (d[c001 + ch] - v000) + fr * (d[c101 + ch] - d[c001 + ch]) + fg * (v111 - d[c101 + ch])
                } else {
                    if (fb > fg) v000 + fb * (d[c001 + ch] - v000) + fg * (d[c011 + ch] - d[c001 + ch]) + fr * (v111 - d[c011 + ch])
                    else if (fb > fr) v000 + fg * (d[c010 + ch] - v000) + fb * (d[c011 + ch] - d[c010 + ch]) + fr * (v111 - d[c011 + ch])
                    else v000 + fg * (d[c010 + ch] - v000) + fr * (d[c110 + ch] - d[c010 + ch]) + fb * (v111 - d[c110 + ch])
                }
                when (ch) { 0 -> or = v; 1 -> og = v; else -> ob = v }
            }
            px[i] = (p and 0xFF000000.toInt()) or
                ((or + 0.5f).toInt().coerceIn(0, 255) shl 16) or
                ((og + 0.5f).toInt().coerceIn(0, 255) shl 8) or
                (ob + 0.5f).toInt().coerceIn(0, 255)
        }
    }

    fun applied(img: Img): Img {
        val out = img.px.copyOf(img.w * img.h)
        apply(out)
        return Img(img.w, img.h, out)
    }
}

/** 장면 판별 + 색 보정 한 번에. */
object ColorPipeline {
    class Plan(val scene: SceneType, val stats: ColorStats, val params: GradeParams, val lut: Lut3D)

    fun plan(img: Img, scene: SceneType, strength: Float, faces: Boolean): Plan {
        val st = ColorAnalyzer.analyze(img)
        val p = ColorGrader.plan(st, scene, strength, faces)
        return Plan(scene, st, p, ColorGrader.buildLut(p))
    }
}
