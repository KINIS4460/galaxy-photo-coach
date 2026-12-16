package kr.photocoach.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.tan

/** 수평선(하늘-땅/바다 경계). y = 프레임 중앙 x 에서의 높이(0..1), angle = 도(+ = 오른쪽이 내려감). */
data class Horizon(val y: Float, val angleDeg: Float, val strength: Float)

object HorizonDetector {
    /**
     * L: 블러된 밝기 맵 (SaliencyMap.L). 충분히 뚜렷한 직선 경계가 없으면 null.
     * prev: 직전 화면의 수평선 (실시간일 때). 비슷한 세기의 경계가 둘이면 화면마다 오가지 않게 직전 선 쪽을 고른다.
     */
    fun detect(L: FloatArray, w: Int, h: Int, ignore: BooleanArray? = null, prev: Horizon? = null): Horizon? {
        if (w < 24 || h < 24) return null
        // 세로 방향 밝기 변화 (위가 밝으면 +)
        val gy = FloatArray(w * h)
        var meanAbs = 0.0
        var cnt = 0
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            if (ignore != null && (ignore[i] || ignore[i - w] || ignore[i + w])) continue
            val vy = L[i - w] - L[i + w]
            val vx = L[i - 1] - L[i + 1]
            // 거의 수평인 경계만 (세로 변화가 가로 변화보다 큰 곳)
            if (abs(vy) > 1.3f * abs(vx)) {
                gy[i] = vy
            }
            meanAbs += abs(vy); cnt++
        }
        if (cnt == 0) return null
        meanAbs /= cnt
        if (meanAbs < 1e-4) return null

        var best = 0f
        var bestPick = 0f
        var bestY = 0f
        var bestA = 0f
        val cx = w / 2f
        for (aDeg in -10..10) {
            val slope = tan(Math.toRadians(aDeg.toDouble())).toFloat()
            var y0 = (h * 0.12f)
            while (y0 < h * 0.88f) {
                var sum = 0f
                var strong = 0
                var used = 0
                for (x in 2 until w - 2) {
                    val yy = (y0 + (x - cx) * slope).toInt()
                    if (yy < 1 || yy >= h - 1) continue
                    // 선 주변 ±1 행 중 가장 강한 값
                    val i = yy * w + x
                    var v = gy[i]
                    if (abs(gy[i - w]) > abs(v)) v = gy[i - w]
                    if (abs(gy[i + w]) > abs(v)) v = gy[i + w]
                    sum += v
                    used++
                    if (abs(v) > meanAbs * 2.2) strong++
                }
                if (used > w * 0.7f) {
                    val coverage = strong.toFloat() / used
                    // 부호가 일관된 경계일수록 (위 하늘이 밝음/어두움 일정) 점수 ↑
                    val score = abs(sum) / used * coverage
                    val near = prev != null && abs(y0 / h - prev.y) < PREV_DY && abs(aDeg - prev.angleDeg) <= PREV_DA
                    val pick = if (near) score * PREV_BONUS else score
                    if (pick > bestPick) { bestPick = pick; best = score; bestY = y0; bestA = aDeg.toFloat() }
                }
                y0 += 1f
            }
        }
        val strength = (best / meanAbs).toFloat()
        if (strength < 1.6f) return null
        return Horizon(bestY / h, bestA, strength)
    }

    /** 직전 선으로 보는 범위 (높이 비율, 각도) 와 그 선에 주는 덤 */
    private const val PREV_DY = 0.04f
    private const val PREV_DA = 2f
    private const val PREV_BONUS = 1.3f
}
