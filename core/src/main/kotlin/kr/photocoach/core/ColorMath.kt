package kr.photocoach.core

import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.pow
import kotlin.math.sqrt

/** sRGB ↔ 선형 RGB ↔ OKLab 변환 (Björn Ottosson, 2020). */
object ColorMath {
    /** 8비트 sRGB → 선형 값 표. */
    val LIN = FloatArray(256) { srgbToLinear(it / 255f) }

    fun srgbToLinear(c: Float): Float = if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
    fun linearToSrgb(c: Float): Float {
        val x = if (c <= 0f) 0f else if (c >= 1f) 1f else c
        return if (x <= 0.0031308f) x * 12.92f else 1.055f * x.pow(1f / 2.4f) - 0.055f
    }

    /** 선형 RGB → OKLab. out = [L, a, b] */
    fun linToOklab(r: Float, g: Float, b: Float, out: FloatArray) {
        val l = cbrt(0.4122214708f * r + 0.5363325363f * g + 0.0514459929f * b)
        val m = cbrt(0.2119034982f * r + 0.6806995451f * g + 0.1073969566f * b)
        val s = cbrt(0.0883024619f * r + 0.2817188376f * g + 0.6299787005f * b)
        out[0] = 0.2104542553f * l + 0.7936177850f * m - 0.0040720468f * s
        out[1] = 1.9779984951f * l - 2.4285922050f * m + 0.4505937099f * s
        out[2] = 0.0259040371f * l + 0.7827717662f * m - 0.8086757660f * s
    }

    /** OKLab → 선형 RGB (범위 밖 값 가능). out = [r, g, b] */
    fun oklabToLin(L: Float, a: Float, b: Float, out: FloatArray) {
        val l0 = L + 0.3963377774f * a + 0.2158037573f * b
        val m0 = L - 0.1055613458f * a - 0.0638541728f * b
        val s0 = L - 0.0894841775f * a - 1.2914855480f * b
        val l = l0 * l0 * l0
        val m = m0 * m0 * m0
        val s = s0 * s0 * s0
        out[0] = 4.0767416621f * l - 3.3077115913f * m + 0.2309699292f * s
        out[1] = -1.2684380046f * l + 2.6097574011f * m - 0.3413193965f * s
        out[2] = -0.0041960863f * l - 0.7034186147f * m + 1.7076147010f * s
    }

    /** ARGB 픽셀 → OKLab. */
    fun argbToOklab(p: Int, out: FloatArray) {
        linToOklab(LIN[(p shr 16) and 255], LIN[(p shr 8) and 255], LIN[p and 255], out)
    }

    fun chroma(a: Float, b: Float) = sqrt(a * a + b * b)

    /** OKLCh 색상각 (도, 0..360). 빨강≈29 주황≈55 노랑≈110 초록≈142 하늘≈195 파랑≈264 자홍≈328 */
    fun hueDeg(a: Float, b: Float): Float {
        val h = Math.toDegrees(atan2(b, a).toDouble()).toFloat()
        return if (h < 0f) h + 360f else h
    }

    /** 휘도 (선형 Rec.709). */
    fun luma(p: Int): Float =
        0.2126f * LIN[(p shr 16) and 255] + 0.7152f * LIN[(p shr 8) and 255] + 0.0722f * LIN[p and 255]
}
