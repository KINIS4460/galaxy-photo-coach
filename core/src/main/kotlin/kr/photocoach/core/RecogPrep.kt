package kr.photocoach.core

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max

/**
 * 인식 모델에 넣을 그림 만들기 (앱과 시험 도구가 같은 코드를 쓴다 — 학습 때 자르는 법과 같게).
 * 물체: 상자 가운데 정사각형, 한 변 = 상자 긴 변 × 1.1, 그림 밖은 회색.
 * 화면 전체: 정사각형으로 눌러서.
 * res = 모델이 받는 한 변 (작은 모델 224, 큰 모델 256).
 */
object RecogPrep {
    const val RES = 224
    const val PLANE = RES * RES
    const val PER = 3 * PLANE
    private const val GREY = 128f

    /** 정규화 상자 → 잘라 볼 픽셀 영역 (x0, y0, 한 변) */
    fun squareOf(img: Img, box: RectN): FloatArray {
        val bw = max(1f, box.w * img.w)
        val bh = max(1f, box.h * img.h)
        val side = max(8f, max(bw, bh) * 1.1f)
        return floatArrayOf(box.cx * img.w - side / 2f, box.cy * img.h - side / 2f, side)
    }

    fun sampleBox(img: Img, box: RectN, out: FloatArray, off: Int, res: Int = RES) {
        val q = squareOf(img, box)
        sample(img, q[0], q[1], q[2], q[2], out, off, res)
    }

    /**
     * 큰 모델용: sampleBox 와 같은 정사각형이지만 상자를 각 변 1.1배로 넓힌 영역 밖은 회색.
     * 정사각형은 긴 물건(키보드 · 장식장)의 위아래로 딴 물건을 끌어들여 그 이름이 되기 쉽다.
     * Open Images 정답 상자 480개: 정사각형 0.56 → 이것 0.63 (작은 상자도 안 나빠짐).
     * 작은 모델은 정사각형으로 배웠으니 sampleBox 를 그대로 쓴다 (이걸 쓰면 0.58 → 0.56).
     */
    fun sampleBoxLetter(img: Img, box: RectN, out: FloatArray, off: Int, res: Int = RES) {
        val q = squareOf(img, box)
        sample(img, q[0], q[1], q[2], q[2], out, off, res)
        val hw = max(1f, box.w * img.w) * 1.1f / 2f
        val hh = max(1f, box.h * img.h) * 1.1f / 2f
        val cx = box.cx * img.w
        val cy = box.cy * img.h
        val s = q[2] / res
        val plane = res * res
        for (oy in 0 until res) {
            val inY = kotlin.math.abs(q[1] + (oy + 0.5f) * s - cy) <= hh
            for (ox in 0 until res) {
                if (inY && kotlin.math.abs(q[0] + (ox + 0.5f) * s - cx) <= hw) continue
                val i = off + oy * res + ox
                out[i] = GREY
                out[i + plane] = GREY
                out[i + 2 * plane] = GREY
            }
        }
    }

    fun sampleWhole(img: Img, out: FloatArray, off: Int, res: Int = RES) =
        sample(img, 0f, 0f, img.w.toFloat(), img.h.toFloat(), out, off, res)

    /**
     * img 의 [x0, x0+sw) × [y0, y0+sh) (픽셀) → res×res, RGB 0..255, 채널 먼저 (out[off ..< off+3·res·res]).
     * 줄일 때는 영역 평균, 키울 때는 쌍선형. 그림 밖은 회색.
     */
    fun sample(img: Img, x0: Float, y0: Float, sw: Float, sh: Float, out: FloatArray, off: Int, res: Int = RES) {
        val w = img.w
        val h = img.h
        val px = img.px
        val plane = res * res
        val sx = sw / res
        val sy = sh / res
        val area = sx > 1.25f || sy > 1.25f
        for (oy in 0 until res) {
            for (ox in 0 until res) {
                var r = 0f
                var g = 0f
                var b = 0f
                if (area) {
                    val ax = x0 + ox * sx
                    val ay = y0 + oy * sy
                    val xa = floor(ax).toInt()
                    val xb = max(xa + 1, ceil(ax + sx).toInt())
                    val ya = floor(ay).toInt()
                    val yb = max(ya + 1, ceil(ay + sy).toInt())
                    var n = 0
                    for (yy in ya until yb) for (xx in xa until xb) {
                        if (xx < 0 || yy < 0 || xx >= w || yy >= h) {
                            r += GREY; g += GREY; b += GREY
                        } else {
                            val c = px[yy * w + xx]
                            r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF
                        }
                        n++
                    }
                    r /= n; g /= n; b /= n
                } else {
                    val fx = x0 + (ox + 0.5f) * sx - 0.5f
                    val fy = y0 + (oy + 0.5f) * sy - 0.5f
                    val xa = floor(fx).toInt()
                    val ya = floor(fy).toInt()
                    val tx = fx - xa
                    val ty = fy - ya
                    for (k in 0 until 4) {
                        val xx = xa + (k and 1)
                        val yy = ya + (k shr 1)
                        val wgt = (if (k and 1 == 1) tx else 1f - tx) * (if (k shr 1 == 1) ty else 1f - ty)
                        if (xx < 0 || yy < 0 || xx >= w || yy >= h) {
                            r += GREY * wgt; g += GREY * wgt; b += GREY * wgt
                        } else {
                            val c = px[yy * w + xx]
                            r += ((c shr 16) and 0xFF) * wgt; g += ((c shr 8) and 0xFF) * wgt; b += (c and 0xFF) * wgt
                        }
                    }
                }
                val i = off + oy * res + ox
                out[i] = r
                out[i + plane] = g
                out[i + 2 * plane] = b
            }
        }
    }

    /** 장면 낱말 중 '곳' (하늘·바다·산·숲·도시 풍경 같은 배경은 빼고) — 물체 상자의 이름은 될 수 없다. tools/train_student.py PLACES 와 같게 */
    val PLACES = setOf(
        "거리", "골목길", "횡단보도", "공원", "놀이터", "운동장·경기장", "수영장", "무대·공연장", "방", "거실", "부엌",
        "욕실", "사무실", "책상 위", "교실·도서관", "카페", "식당", "가게 안", "시장", "역·공항", "주차장", "캠핑장",
    )

    /** 물체 상자용: place 가 참인 낱말('곳')의 확률을 0 으로 하고 나머지끼리 다시 나눈다 (책상 위 키보드를 '책상 위' 라고 부르지 않게) */
    fun dropPlaces(p: FloatArray, place: BooleanArray) {
        var keep = 0f
        for (k in p.indices) if (place[k]) p[k] = 0f else keep += p[k]
        if (keep > 1e-6f) for (k in p.indices) p[k] /= keep
    }

    /** 점수(logits) → 확률 (합 1) */
    fun softmax(lg: FloatArray): FloatArray {
        var mx = Float.NEGATIVE_INFINITY
        for (v in lg) if (v > mx) mx = v
        val p = FloatArray(lg.size)
        var sum = 0.0
        for (k in lg.indices) {
            val e = kotlin.math.exp((lg[k] - mx).toDouble())
            p[k] = e.toFloat()
            sum += e
        }
        for (k in p.indices) p[k] = (p[k] / sum).toFloat()
        return p
    }
}
