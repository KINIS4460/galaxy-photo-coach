package kr.photocoach.app.vision

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import kr.photocoach.core.Img
import kr.photocoach.core.RectN

fun Bitmap.toImg(): Img {
    val px = IntArray(width * height)
    getPixels(px, 0, width, 0, 0, width, height)
    return Img(width, height, px)
}

fun Img.toBitmap(): Bitmap = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)

/** 정규화 좌표 점을 이미지와 함께 시계방향으로 deg 만큼 돌렸을 때의 위치. */
fun rotPointCw(x: Float, y: Float, deg: Int): Pair<Float, Float> = when (((deg % 360) + 360) % 360) {
    90 -> Pair(1f - y, x)
    180 -> Pair(1f - x, 1f - y)
    270 -> Pair(y, 1f - x)
    else -> Pair(x, y)
}

/** 미리보기(화면 좌표) 안의 정규화 사각형 → 화면 좌표 */
fun RectN.toScreen(p: RectF): RectF =
    RectF(p.left + l * p.width(), p.top + t * p.height(), p.left + r * p.width(), p.top + b * p.height())

/** 화면 좌표 사각형 → 미리보기 기준 정규화 */
fun Rect.toNorm(p: RectF): RectN =
    RectN((left - p.left) / p.width(), (top - p.top) / p.height(), (right - p.left) / p.width(), (bottom - p.top) / p.height())

fun RectF.toNorm(p: RectF): RectN =
    RectN((left - p.left) / p.width(), (top - p.top) / p.height(), (right - p.left) / p.width(), (bottom - p.top) / p.height())
