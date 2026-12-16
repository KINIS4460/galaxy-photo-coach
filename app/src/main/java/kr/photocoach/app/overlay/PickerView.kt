package kr.photocoach.app.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kr.photocoach.app.vision.rotPointCw
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 대상 고르기 화면: 카메라 화면을 멈춰 보여 주고, 손가락으로 찍을 대상을 동그라미(또는 톡) 하게 한다.
 * 화면이 멈춰 있어서 폰이 흔들려도 정확하게 그릴 수 있다.
 */
@SuppressLint("ViewConstructor")
class PickerView(ctx: Context, private val cb: Callbacks) : View(ctx) {
    interface Callbacks {
        /** 화면 좌표 점들. tap = 짧게 톡 누름 */
        fun onPickDone(points: List<PointF>, tap: Boolean)
        fun onPickCancel()
        fun onPickClear()
    }

    private var bmp: Bitmap? = null
    private val dst = RectF()
    private val pv = RectF()
    private var rot = 0
    private var hasSubject = false
    private val pts = ArrayList<PointF>()
    private val path = Path()
    private var drawing = false
    private var done = false
    private var result: RectF? = null
    private var failed = false
    private var pressed = 0
    private val loc = IntArray(2)
    private val cancelR = RectF()
    private val clearR = RectF()

    private val bmpP = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dimP = Paint().apply { color = 0xB3000000.toInt() }
    private val lineP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dp(4.5f); color = Color.WHITE
        strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        setShadowLayer(dp(3f), 0f, 0f, 0xAA000000.toInt())
    }
    private val resP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dp(3f); color = Palette.AMBER
        setShadowLayer(dp(3f), 0f, 0f, 0xAA000000.toInt())
    }
    private val bgP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6111216.toInt() }
    private val lineThin = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1f); color = 0x33FFFFFF }
    private val titleT = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = dp(16f); isFakeBoldText = true; textAlign = Paint.Align.CENTER
    }
    private val subT = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFC9CDD6.toInt(); textSize = dp(12.5f); textAlign = Paint.Align.CENTER }
    private val btnP = Paint(Paint.ANTI_ALIAS_FLAG)
    private val btnT = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(15f); isFakeBoldText = true; textAlign = Paint.Align.CENTER
    }
    private val tagBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.AMBER }
    private val tagT = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; textSize = dp(12f); isFakeBoldText = true; textAlign = Paint.Align.CENTER
    }

    init {
        contentDescription = "찍을 대상 고르기"
    }

    fun set(b: Bitmap, dst: RectF, preview: RectF, rot: Int, hasSubject: Boolean) {
        bmp?.recycle()
        bmp = b
        this.dst.set(dst)
        pv.set(preview)
        this.rot = rot
        this.hasSubject = hasSubject
        pts.clear()
        path.reset()
        drawing = false
        done = false
        failed = false
        result = null
        pressed = 0
        invalidate()
    }

    /** 고른 결과를 잠깐 보여 준다 (null 이면 못 찾음) */
    fun showResult(r: RectF?) {
        result = r
        failed = r == null
        done = true
        invalidate()
    }

    fun clear() {
        bmp?.recycle()
        bmp = null
        pts.clear()
        path.reset()
        result = null
    }

    /** 사용자가 보는 방향 기준 (u,v) → 화면 좌표 */
    private fun anchor(u: Float, v: Float): PointF {
        val b = rotPointCw(u, v, (360 - rot) % 360)
        return PointF(pv.left + b.first * pv.width(), pv.top + b.second * pv.height())
    }

    override fun onDraw(c: Canvas) {
        getLocationOnScreen(loc)
        c.save()
        c.translate(-loc[0].toFloat(), -loc[1].toFloat())
        c.drawColor(Color.BLACK)
        bmp?.let { if (!it.isRecycled) c.drawBitmap(it, null, dst, bmpP) }
        // 미리보기 바깥은 어둡게
        val scr = RectF(loc[0].toFloat(), loc[1].toFloat(), (loc[0] + width).toFloat(), (loc[1] + height).toFloat())
        val dim = Path().apply {
            fillType = Path.FillType.EVEN_ODD
            addRect(scr, Path.Direction.CW)
            addRect(pv, Path.Direction.CW)
        }
        c.drawPath(dim, dimP)
        if (!path.isEmpty) c.drawPath(path, lineP)
        result?.let { r ->
            c.drawRoundRect(r, dp(10f), dp(10f), resP)
            label(c, r)
        }
        if (!done) {
            val t = anchor(0.5f, 0.075f)
            panel(c, t, "찍을 대상을 손가락으로 동그라미 치세요", "한 번 톡 누르면 그 물체를 골라요 · 화면은 잠깐 멈춰 있어요")
        }
        if (failed) {
            panel(c, anchor(0.5f, 0.5f), "대상을 찾지 못했어요", "조금 더 크게 그려 보세요")
        }
        if (!done) {
            if (hasSubject) {
                button(c, anchor(0.31f, 0.9f), "취소", false, pressed == 1, cancelR)
                button(c, anchor(0.69f, 0.9f), "대상 해제", true, pressed == 2, clearR)
            } else {
                button(c, anchor(0.5f, 0.9f), "취소", false, pressed == 1, cancelR)
                clearR.setEmpty()
            }
        }
        c.restore()
    }

    private fun label(c: Canvas, r: RectF) {
        val txt = "대상"
        val w = tagT.measureText(txt) + dp(14f)
        val h = dp(21f)
        c.save()
        c.translate(r.centerX(), r.top)
        c.rotate(-rot.toFloat())
        val rect = RectF(-w / 2, -h - dp(4f), w / 2, -dp(4f))
        c.drawRoundRect(rect, h / 2, h / 2, tagBg)
        c.drawText(txt, 0f, rect.centerY() + tagT.textSize * 0.36f, tagT)
        c.restore()
    }

    private fun panel(c: Canvas, at: PointF, title: String, sub: String) {
        val w = max(titleT.measureText(title), subT.measureText(sub)) + dp(32f)
        val h = dp(60f)
        c.save()
        c.translate(at.x, at.y)
        c.rotate(-rot.toFloat())
        val rect = RectF(-w / 2, -h / 2, w / 2, h / 2)
        c.drawRoundRect(rect, dp(18f), dp(18f), bgP)
        c.drawRoundRect(rect, dp(18f), dp(18f), lineThin)
        c.drawText(title, 0f, -dp(3f), titleT)
        c.drawText(sub, 0f, dp(17f), subT)
        c.restore()
    }

    private fun button(c: Canvas, at: PointF, text: String, accent: Boolean, down: Boolean, out: RectF) {
        val w = btnT.measureText(text) + dp(40f)
        val h = dp(46f)
        val rect = RectF(-w / 2, -h / 2, w / 2, h / 2)
        c.save()
        c.translate(at.x, at.y)
        c.rotate(-rot.toFloat())
        btnP.color = when {
            accent && down -> 0xFFE0B94A.toInt()
            accent -> Palette.AMBER
            down -> 0xFF3A3C44.toInt()
            else -> 0xE6111216.toInt()
        }
        c.drawRoundRect(rect, h / 2, h / 2, btnP)
        if (!accent) c.drawRoundRect(rect, h / 2, h / 2, lineThin)
        btnT.color = if (accent) Color.BLACK else Color.WHITE
        c.drawText(text, 0f, btnT.textSize * 0.36f, btnT)
        c.restore()
        out.set(rect)
        Matrix().apply { setRotate(-rot.toFloat()); postTranslate(at.x, at.y) }.mapRect(out)
        out.inset(-dp(6f), -dp(6f))
    }

    private fun hit(x: Float, y: Float): Int = when {
        cancelR.contains(x, y) -> 1
        !clearR.isEmpty && clearR.contains(x, y) -> 2
        else -> 0
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (done) return true
        val x = e.rawX
        val y = e.rawY
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressed = hit(x, y)
                if (pressed == 0) {
                    drawing = true
                    pts.clear()
                    pts.add(PointF(x, y))
                    path.reset()
                    path.moveTo(x, y)
                }
            }
            MotionEvent.ACTION_MOVE -> if (drawing) {
                val dx = e.rawX - e.x
                val dy = e.rawY - e.y
                for (i in 0 until e.historySize) add(e.getHistoricalX(i) + dx, e.getHistoricalY(i) + dy)
                add(x, y)
            }
            MotionEvent.ACTION_UP -> {
                if (pressed != 0) {
                    val p = pressed
                    pressed = 0
                    if (hit(x, y) == p) { if (p == 1) cb.onPickCancel() else cb.onPickClear() }
                } else if (drawing) {
                    drawing = false
                    add(x, y)
                    var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
                    for (p in pts) { l = min(l, p.x); r = max(r, p.x); t = min(t, p.y); b = max(b, p.y) }
                    val tap = hypot(r - l, b - t) < dp(28f)
                    done = true
                    cb.onPickDone(ArrayList(pts), tap)
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                drawing = false
                pressed = 0
                pts.clear()
                path.reset()
            }
        }
        invalidate()
        return true
    }

    private fun add(x: Float, y: Float) {
        val last = pts.lastOrNull()
        if (last != null && hypot(x - last.x, y - last.y) < dp(2.5f)) return
        pts.add(PointF(x, y))
        path.lineTo(x, y)
    }
}
