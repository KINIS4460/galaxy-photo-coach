package kr.photocoach.app.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import kr.photocoach.app.vision.SubjectLock
import kr.photocoach.app.vision.rotPointCw
import kr.photocoach.app.vision.toNorm
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * 카메라 화면 전체를 덮는 투명한 그림판 (터치는 그대로 카메라로 통과).
 * 추천 구도 흰 박스, 안내 문구, 수평 안내를 그린다. 둘러보는 동안에는 이미 본 곳을 초록으로 덮는다.
 */
@SuppressLint("ViewConstructor")
class GuideView(ctx: Context) : View(ctx) {
    class State(
        /** 미리보기 영역 (화면 좌표) */
        val preview: RectF,
        /** 추천 박스 (화면 좌표). null 이면 박스 없음 */
        val target: RectF?,
        val keep: Boolean,
        val message: String,
        val reason: String,
        /** 사용자가 보는 방향으로 글자를 돌릴 각도 (기기 회전) */
        val rot: Int,
        /** 카메라 창만 캡처 중 (우리 표시가 분석에 안 섞임) → 박스 바깥 어둡게 + 수평선 그리기 허용 */
        val clean: Boolean,
        val grid: Boolean,
        /** 수평선 (화면 좌표 두 점) 과 기울기 */
        val horizon: Pair<PointF, PointF>?,
        val tiltDeg: Float,
        val notice: String? = null,
        /** 고른 대상 모드: 박스는 lockProvider 가 자이로로 매 순간 계산 */
        val lock: Boolean = false,
        /** 화면 회전 (0..3) */
        val disp: Int = 0,
    )

    /** 둘러보기: 이미 본 곳 (화면 좌표 다각형들) 과 찾은 것 이름표 */
    class ScanCover(
        val preview: RectF,
        val polys: List<FloatArray>,
        val tags: List<Pair<PointF, String>>,
        /** 글자를 사용자가 보는 방향으로 돌릴 각도 */
        val rot: Int,
    )

    private var st: State? = null
    private var cur: RectF? = null
    private var lastFrame = 0L
    private val loc = IntArray(2)

    /** 마지막으로 그린 안내 문구 / 박스 테두리 (화면 좌표) — 전체 화면 캡처 때 분석에서 빼려고 */
    @Volatile var drawnPill: RectF? = null
        private set
    @Volatile var drawnBox: RectF? = null
        private set

    /** 안내 문구가 피해야 할 곳 (색감 카드 / 저장 알림, 화면 좌표) */
    @Volatile var avoid: RectF? = null
    @Volatile var avoid2: RectF? = null
    /** 카메라 버튼·동그라미 (안내 문구가 가리면 안 됨) */
    @Volatile var obstacles: List<RectF> = emptyList()

    /** 고른 대상 모드에서 지금 그릴 박스들 (미리보기, 분석 회전, 화면 회전) → 화면 좌표 */
    var lockProvider: ((RectF, Int, Int) -> SubjectLock.Geom?)? = null
    /** 둘러보는 동안 지금 자세로 본 곳을 계산 (회전 센서가 올 때마다 다시 그림) */
    var scanProvider: (() -> ScanCover?)? = null
    private var scanOn = false
    private val scanPath = Path()
    private val coverP = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Palette.GOOD; alpha = 0x5C }
    private val tagNameT = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = dp(12.5f); isFakeBoldText = true; textAlign = Paint.Align.CENTER
    }
    private val tagRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC111216.toInt() }

    private val box = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dp(2.4f); color = Color.WHITE
        setShadowLayer(dp(3f), 0f, 0f, 0x88000000.toInt())
    }
    private val corner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dp(5f); strokeCap = Paint.Cap.ROUND; color = Color.WHITE
    }
    private val gridP = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = dp(1f); color = 0x66FFFFFF }
    private val dimP = Paint().apply { color = 0x4D000000 }
    private val pillBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC111216.toInt() }
    private val pillLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1f); color = 0x33FFFFFF }
    private val mainT = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = dp(15.5f); isFakeBoldText = true; textAlign = Paint.Align.CENTER
    }
    private val subT = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFC9CDD6.toInt(); textSize = dp(12f); textAlign = Paint.Align.CENTER }
    private val dotP = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hzP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dp(1.8f); color = Palette.AMBER
        pathEffect = DashPathEffect(floatArrayOf(dp(9f), dp(6f)), 0f)
    }
    private val hzT = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.AMBER; textSize = dp(12.5f); isFakeBoldText = true; textAlign = Paint.Align.CENTER
    }
    private val subjP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dp(2f); color = Palette.AMBER
        pathEffect = DashPathEffect(floatArrayOf(dp(7f), dp(5f)), 0f)
        setShadowLayer(dp(2f), 0f, 0f, 0x88000000.toInt())
    }
    private val tagBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.AMBER }
    private val tagT = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; textSize = dp(11.5f); isFakeBoldText = true; textAlign = Paint.Align.CENTER
    }
    private val arrowP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.AMBER; style = Paint.Style.FILL
        setShadowLayer(dp(4f), 0f, 0f, 0xAA000000.toInt())
    }

    /** 둘러보기 초록 덮개 켜기/끄기 */
    fun setScan(on: Boolean) {
        scanOn = on
        postInvalidateOnAnimation()
    }

    fun update(s: State?) {
        st = s
        if (s?.target == null) cur = null
        if (s == null) { drawnPill = null; drawnBox = null }
        postInvalidateOnAnimation()
    }

    override fun onDraw(c: Canvas) {
        if (scanOn) {
            scanProvider?.invoke()?.let { sc ->
                getLocationOnScreen(loc)
                c.save()
                c.translate(-loc[0].toFloat(), -loc[1].toFloat())
                drawScan(c, sc)
                c.restore()
            }
        }
        val s = st ?: return
        getLocationOnScreen(loc)
        c.save()
        c.translate(-loc[0].toFloat(), -loc[1].toFloat())
        if (s.lock) {
            drawLock(c, s)
            c.restore()
            return
        }
        val t = s.target
        var drawnB: RectF? = null
        if (t != null) {
            val now = SystemClock.uptimeMillis()
            val dt = if (lastFrame == 0L) 16L else min(80L, now - lastFrame)
            lastFrame = now
            val a = (1.0 - exp(-dt / 120.0)).toFloat()
            val r = cur?.let { lerpRect(it, t, a) } ?: RectF(t)
            cur = r
            if (!nearRect(r, t, dp(0.6f))) postInvalidateOnAnimation() else lastFrame = 0L
            drawBox(c, s, r, s.keep)
            drawnB = r
        }
        drawnBox = drawnB
        s.horizon?.let { drawHorizon(c, s, it) }
        drawnPill = drawPill(c, s, drawnB, null, s.keep)
        c.restore()
    }

    /**
     * 둘러보기: 컷마다 본 범위를 한 경로에 같은 방향으로 모아 칠한다 (겹쳐도 한 번만 칠해져 진하기가 고르다).
     * 미리보기 밖은 안 칠한다.
     */
    private fun drawScan(c: Canvas, sc: ScanCover) {
        c.save()
        c.clipRect(sc.preview)
        scanPath.reset()
        scanPath.fillType = Path.FillType.WINDING
        for (pg in sc.polys) {
            val n = pg.size / 2
            if (n < 3) continue
            var area = 0f
            for (i in 0 until n) {
                val j = (i + 1) % n
                area += pg[2 * i] * pg[2 * j + 1] - pg[2 * j] * pg[2 * i + 1]
            }
            if (abs(area) < 1f) continue
            if (area > 0f) {
                scanPath.moveTo(pg[0], pg[1])
                for (i in 1 until n) scanPath.lineTo(pg[2 * i], pg[2 * i + 1])
            } else {
                scanPath.moveTo(pg[2 * n - 2], pg[2 * n - 1])
                for (i in n - 2 downTo 0) scanPath.lineTo(pg[2 * i], pg[2 * i + 1])
            }
            scanPath.close()
        }
        c.drawPath(scanPath, coverP)
        for ((at, name) in sc.tags) drawScanTag(c, at, name, sc.rot)
        c.restore()
    }

    /** 찾은 것 자리: 노란 점 + 그 위에 이름 */
    private fun drawScanTag(c: Canvas, at: PointF, name: String, rot: Int) {
        c.save()
        c.translate(at.x, at.y)
        c.rotate(-rot.toFloat())
        c.drawCircle(0f, 0f, dp(6.5f), tagRing)
        dotP.color = Palette.AMBER
        c.drawCircle(0f, 0f, dp(4.5f), dotP)
        val w = tagNameT.measureText(name) + dp(16f)
        val h = dp(24f)
        val rect = RectF(-w / 2, -h - dp(10f), w / 2, -dp(10f))
        c.drawRoundRect(rect, h / 2, h / 2, pillBg)
        c.drawText(name, 0f, rect.centerY() + tagNameT.textSize * 0.36f, tagNameT)
        c.restore()
    }

    /** 고른 대상 모드: 자세(회전 센서)로 지금 이 순간 위치를 계산해서 그린다 → 카메라를 돌려도 대상에 붙어 있음 */
    private fun drawLock(c: Canvas, s: State) {
        val g = lockProvider?.invoke(s.preview, s.rot, s.disp)
        if (g == null) {
            drawnBox = null
            drawnPill = drawPill(c, s, null, null, s.keep)
            return
        }
        g.frame?.let { drawBox(c, s, it, g.keep) }
        drawnBox = g.frame
        g.subject?.let { drawSubject(c, s, it, g.uncertain) }
        if (g.arrowAt != null && g.arrowDir != null) drawArrow(c, s, g.arrowAt, g.arrowDir)
        s.horizon?.let { drawHorizon(c, s, it) }
        drawnPill = drawPill(c, s, g.frame ?: g.subject, g.message, g.keep, g.reason)
    }

    private fun drawSubject(c: Canvas, s: State, r: RectF, uncertain: Boolean) {
        val a = if (uncertain) 110 else 235
        subjP.alpha = a
        val rr = dp(10f)
        c.drawRoundRect(r, rr, rr, subjP)
        // "대상" 꼬리표 (사용자가 보는 방향으로 왼쪽 위)
        val p = s.preview
        val n = r.toNorm(p)
        val corners = listOf(rotPointCw(n.l, n.t, s.rot), rotPointCw(n.r, n.b, s.rot))
        val ul = min(corners[0].first, corners[1].first)
        val ut = min(corners[0].second, corners[1].second)
        val back = rotPointCw(ul, ut, (360 - s.rot) % 360)
        val ax = p.left + back.first * p.width()
        val ay = p.top + back.second * p.height()
        val txt = if (uncertain) "대상?" else "대상"
        val w = tagT.measureText(txt) + dp(12f)
        val h = dp(19f)
        c.save()
        c.translate(ax, ay)
        c.rotate(-s.rot.toFloat())
        val rect = RectF(dp(2f), -h - dp(3f), dp(2f) + w, -dp(3f))
        tagBg.alpha = a
        c.drawRoundRect(rect, h / 2, h / 2, tagBg)
        c.drawText(txt, rect.centerX(), rect.centerY() + tagT.textSize * 0.36f, tagT)
        c.restore()
    }

    private fun drawArrow(c: Canvas, s: State, at: PointF, dir: PointF) {
        val len = dp(30f)
        val half = dp(17f)
        val tip = PointF(at.x + dir.x * len * 0.6f, at.y + dir.y * len * 0.6f)
        val base = PointF(at.x - dir.x * len * 0.4f, at.y - dir.y * len * 0.4f)
        val nx = -dir.y
        val ny = dir.x
        val path = Path().apply {
            moveTo(tip.x, tip.y)
            lineTo(base.x + nx * half, base.y + ny * half)
            lineTo(base.x - dir.x * dp(4f), base.y - dir.y * dp(4f))
            lineTo(base.x - nx * half, base.y - ny * half)
            close()
        }
        c.drawPath(path, arrowP)
        // 화살표 뒤쪽에 "대상"
        val lx = at.x - dir.x * dp(34f)
        val ly = at.y - dir.y * dp(34f)
        c.save()
        c.translate(lx, ly)
        c.rotate(-s.rot.toFloat())
        val txt = "대상"
        val w = tagT.measureText(txt) + dp(12f)
        val h = dp(19f)
        val rect = RectF(-w / 2, -h / 2, w / 2, h / 2)
        tagBg.alpha = 235
        c.drawRoundRect(rect, h / 2, h / 2, tagBg)
        c.drawText(txt, 0f, tagT.textSize * 0.36f, tagT)
        c.restore()
    }

    private fun drawBox(c: Canvas, s: State, r: RectF, keep: Boolean) {
        val p = s.preview
        if (s.clean && !keep) {
            val path = Path().apply {
                fillType = Path.FillType.EVEN_ODD
                addRect(p, Path.Direction.CW)
                addRect(RectF(r).apply { intersect(p) }, Path.Direction.CW)
            }
            c.drawPath(path, dimP)
        }
        box.color = Color.WHITE
        box.alpha = if (keep) 200 else 245
        val rr = dp(6f)
        c.drawRoundRect(r, rr, rr, box)
        if (s.grid && !keep) {
            for (k in 1..2) {
                val x = r.left + r.width() * k / 3f
                val y = r.top + r.height() * k / 3f
                c.drawLine(x, r.top, x, r.bottom, gridP)
                c.drawLine(r.left, y, r.right, y, gridP)
            }
        }
        corner.color = if (keep) Palette.GOOD else Color.WHITE
        val l = min(dp(26f), min(r.width(), r.height()) / 4f)
        val pts = listOf(r.left to r.top, r.right to r.top, r.left to r.bottom, r.right to r.bottom)
        for ((x, y) in pts) {
            val sx = if (x == r.left) 1f else -1f
            val sy = if (y == r.top) 1f else -1f
            c.drawLine(x, y, x + sx * l, y, corner)
            c.drawLine(x, y, x, y + sy * l, corner)
        }
    }

    private fun drawHorizon(c: Canvas, s: State, line: Pair<PointF, PointF>) {
        if (!s.clean || abs(s.tiltDeg) < 1.5f) return
        c.drawLine(line.first.x, line.first.y, line.second.x, line.second.y, hzP)
        val mx = (line.first.x + line.second.x) / 2f
        val my = (line.first.y + line.second.y) / 2f
        c.save()
        c.translate(mx, my)
        c.rotate(-s.rot.toFloat())
        val txt = (if (s.tiltDeg > 0) "↻ " else "↺ ") + "수평 %.0f°".format(abs(s.tiltDeg))
        val w = hzT.measureText(txt) + dp(16f)
        val h = dp(24f)
        val rect = RectF(-w / 2, -h - dp(6f), w / 2, -dp(6f))
        c.drawRoundRect(rect, h / 2, h / 2, pillBg)
        c.drawText(txt, 0f, rect.centerY() + hzT.textSize * 0.36f, hzT)
        c.restore()
    }

    /** 사용자가 보는 방향 기준으로 박스 위(공간 없으면 아래)에 안내 문구. 카메라 버튼·카드·동그라미는 피하고 화면 안에 둔다 */
    /**
     * @param msgOverride 고른 대상 모드에서 lock 이 매 순간 만든 문구
     * @param reasonOverride 그 문구의 작은 글씨 — 주면 문구를 보통 안내처럼 (박스 옆 자리, 초록 점) 그린다.
     *   null 이면 대상이 화면 밖일 때 같은 알림 (가운데 위, 작은 글씨 없음)
     */
    private fun drawPill(c: Canvas, s: State, r: RectF?, msgOverride: String?, keep: Boolean, reasonOverride: String? = null): RectF? {
        val msg = s.notice ?: msgOverride ?: s.message
        if (msg.isEmpty()) return null
        // lock 이 문구와 이유를 다 준 경우: 보통 안내와 똑같이
        val full = msgOverride != null && reasonOverride != null
        val p = s.preview
        val rot = s.rot
        // 박스를 "똑바로 선" 좌표로
        val bn = (r ?: p).toNorm(p)
        val corners = listOf(rotPointCw(bn.l, bn.t, rot), rotPointCw(bn.r, bn.b, rot))
        val uT = min(corners[0].second, corners[1].second).coerceIn(0f, 1f)
        val uB = max(corners[0].second, corners[1].second).coerceIn(0f, 1f)
        val uCx = (corners[0].first + corners[1].first) / 2f
        val boxed = !keep && s.notice == null && (msgOverride == null || full) && r != null
        val uy = when {
            s.notice != null -> 0.5f
            !boxed -> 0.1f
            uT > 0.16f -> uT - 0.07f
            uB < 0.84f -> uB + 0.07f
            else -> 0.1f
        }
        val ux = if (!boxed) 0.5f else uCx.coerceIn(0.3f, 0.7f)
        fun anchor(u: Float): PointF {
            val back = rotPointCw(ux, u, (360 - rot) % 360)
            return PointF(p.left + back.first * p.width(), p.top + back.second * p.height())
        }

        val sub = when {
            s.notice != null -> ""
            full -> reasonOverride ?: ""
            msgOverride == null -> s.reason
            else -> ""
        }
        val good = keep && s.notice == null && (msgOverride == null || full)
        val tw = max(mainT.measureText(msg) + (if (good) dp(18f) else 0f), if (sub.isNotEmpty()) subT.measureText(sub) else 0f)
        val w = tw + dp(30f)
        val h = if (sub.isNotEmpty()) dp(52f) else dp(36f)
        val rect = RectF(-w / 2, -h / 2, w / 2, h / 2)
        fun onScreen(a: PointF) = RectF(rect).also { Matrix().apply { setRotate(-rot.toFloat()); postTranslate(a.x, a.y) }.mapRect(it) }
        // 화면 밖으로 잘리지 않게 밀어 넣기
        val scr = RectF(loc[0].toFloat(), loc[1].toFloat(), (loc[0] + width).toFloat(), (loc[1] + height).toFloat())
        val mg = dp(8f)
        fun fit(a: PointF): PointF {
            val o = onScreen(a)
            var dx = 0f
            var dy = 0f
            if (o.left < scr.left + mg) dx = scr.left + mg - o.left else if (o.right > scr.right - mg) dx = scr.right - mg - o.right
            if (o.top < scr.top + mg) dy = scr.top + mg - o.top else if (o.bottom > scr.bottom - mg) dy = scr.bottom - mg - o.bottom
            return PointF(a.x + dx, a.y + dy)
        }
        val blocks = ArrayList<RectF>(obstacles)
        avoid?.let { blocks.add(it) }
        avoid2?.let { blocks.add(it) }
        val tmp = RectF()
        fun overlap(a: PointF): Float {
            val o = onScreen(a)
            var sum = 0f
            for (b in blocks) if (tmp.setIntersect(o, b)) sum += tmp.width() * tmp.height()
            return sum
        }
        var a = fit(anchor(uy))
        if (blocks.isNotEmpty()) {
            var bestOv = overlap(a)
            if (bestOv > 0f) {
                // 박스 위/아래 → 원래 자리에서 가까운 높이부터
                val cands = ArrayList<Float>()
                if (boxed) {
                    if (uT > 0.1f) cands.add(uT - 0.07f)
                    if (uB < 0.9f) cands.add(uB + 0.07f)
                }
                for (k in 1..19) cands.add(k * 0.05f)
                cands.sortBy { abs(it - uy) + (if (boxed && (it == uT - 0.07f || it == uB + 0.07f)) -1f else 0f) }
                for (u in cands) {
                    val cand = fit(anchor(u))
                    val ov = overlap(cand)
                    if (ov < bestOv) { a = cand; bestOv = ov; if (ov <= 0f) break }
                }
            }
        }
        val ax = a.x
        val ay = a.y
        c.save()
        c.translate(ax, ay)
        c.rotate(-rot.toFloat())
        c.drawRoundRect(rect, dp(18f), dp(18f), pillBg)
        c.drawRoundRect(rect, dp(18f), dp(18f), pillLine)
        val mainY = if (sub.isNotEmpty()) -dp(3f) else mainT.textSize * 0.36f
        if (good) {
            dotP.color = Palette.GOOD
            val mw = mainT.measureText(msg)
            c.drawCircle(-mw / 2 - dp(4f), mainY - mainT.textSize * 0.33f, dp(4.5f), dotP)
            c.drawText(msg, dp(9f), mainY, mainT)
        } else {
            c.drawText(msg, 0f, mainY, mainT)
        }
        if (sub.isNotEmpty()) c.drawText(sub, 0f, dp(16f), subT)
        c.restore()
        // 화면에서 차지하는 영역 (돌린 뒤 바깥 사각형)
        val m = Matrix().apply { setRotate(-rot.toFloat()); postTranslate(ax, ay) }
        val out = RectF(rect)
        m.mapRect(out)
        out.inset(-dp(4f), -dp(4f))
        return out
    }
}
