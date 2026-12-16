package kr.photocoach.app.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.hypot

fun Context.dp(v: Float): Float = v * resources.displayMetrics.density
fun Context.dpi(v: Float): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
fun View.dp(v: Float): Float = context.dp(v)
fun View.dpi(v: Float): Int = context.dpi(v)

object Palette {
    const val PANEL = 0xEE141519.toInt()
    const val PANEL_LINE = 0x33FFFFFF
    const val TEXT = Color.WHITE
    const val SUB = 0xFFB8BCC8.toInt()
    const val GOOD = 0xFF6EE7A8.toInt()
    const val AMBER = 0xFFFFD54F.toInt()
    val RAINBOW = intArrayOf(0xFFFF8A65.toInt(), 0xFFF06292.toInt(), 0xFF64B5F6.toInt(), 0xFF81C784.toInt(), 0xFFFF8A65.toInt())
}

fun roundBg(color: Int, radius: Float, stroke: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = radius
    if (stroke > 0) setStroke(stroke, strokeColor)
}

/** 카메라 위에 떠 있는 동그란 버튼. 끌어서 옮길 수 있다. */
@SuppressLint("ViewConstructor")
class BubbleView(
    ctx: Context,
    private val onTap: () -> Unit,
    private val onDrag: (dx: Float, dy: Float) -> Unit,
    private val onDragEnd: () -> Unit,
) : View(ctx) {
    var compOn = false
        set(v) { field = v; invalidate() }
    var colorOn = false
        set(v) { field = v; invalidate() }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xD917181F.toInt() }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = ctx.dp(1.5f); color = 0x66FFFFFF }
    private val bracket = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = ctx.dp(2.4f); strokeCap = Paint.Cap.ROUND; color = Color.WHITE
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val active = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = ctx.dp(2.6f) }
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var dragging = false

    init {
        contentDescription = "사진코치 메뉴"
        elevation = ctx.dp(6f)
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val cx = w / 2f
        val cy = height / 2f
        val r = w / 2f - context.dp(3f)
        c.drawCircle(cx, cy, r, fill)
        if (compOn || colorOn) {
            active.shader = if (colorOn) SweepGradient(cx, cy, Palette.RAINBOW, null) else null
            active.color = if (colorOn) Color.WHITE else Palette.GOOD
            c.drawCircle(cx, cy, r - context.dp(1.3f), active)
        } else {
            c.drawCircle(cx, cy, r, ring)
        }
        // 뷰파인더 모서리 모양
        val s = context.dp(10.5f)
        val l = context.dp(6f)
        bracket.alpha = if (compOn) 255 else 170
        for ((sx, sy) in listOf(-1f to -1f, 1f to -1f, -1f to 1f, 1f to 1f)) {
            val x = cx + sx * s
            val y = cy + sy * s
            c.drawLine(x, y, x - sx * l, y, bracket)
            c.drawLine(x, y, x, y - sy * l, bracket)
        }
        if (colorOn) {
            dot.shader = SweepGradient(cx, cy, Palette.RAINBOW, null)
            dot.alpha = 255
        } else {
            dot.shader = null
            dot.color = Color.WHITE
            dot.alpha = 140
        }
        c.drawCircle(cx, cy, context.dp(4.2f), dot)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.rawX; downY = e.rawY; lastX = e.rawX; lastY = e.rawY; dragging = false
                animate().scaleX(0.92f).scaleY(0.92f).setDuration(90).start()
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && hypot(e.rawX - downX, e.rawY - downY) > slop) dragging = true
                if (dragging) {
                    onDrag(e.rawX - lastX, e.rawY - lastY)
                    lastX = e.rawX; lastY = e.rawY
                }
            }
            MotionEvent.ACTION_UP -> {
                animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                if (dragging) onDragEnd() else { performClick() }
                dragging = false
            }
            MotionEvent.ACTION_CANCEL -> {
                animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                if (dragging) onDragEnd()
                dragging = false
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        onTap()
        return true
    }
}

/** 동그라미를 누르면 나오는 메뉴: 구도 조정 / 색감 조정. */
@SuppressLint("ViewConstructor")
class MenuView(
    ctx: Context,
    private val onComp: () -> Unit,
    private val onSubject: () -> Unit,
    private val onColor: () -> Unit,
    private val onSettings: () -> Unit,
    private val onOutside: () -> Unit,
) : LinearLayout(ctx) {
    private val compRow: Row
    private val subjRow: Row
    private val colorRow: Row

    private inner class Row(title: String, sub: String, click: () -> Unit) {
        val root = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dpi(14f), context.dpi(11f), context.dpi(12f), context.dpi(11f))
            background = roundBg(0x14FFFFFF, context.dp(14f))
            isClickable = true
            setOnClickListener { click() }
        }
        val state = TextView(context).apply {
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(context.dpi(9f), context.dpi(4f), context.dpi(9f), context.dpi(4f))
        }

        init {
            val texts = LinearLayout(context).apply { orientation = VERTICAL }
            texts.addView(TextView(context).apply {
                text = title; textSize = 16f; setTextColor(Palette.TEXT); typeface = Typeface.DEFAULT_BOLD
            })
            texts.addView(TextView(context).apply { text = sub; textSize = 12f; setTextColor(Palette.SUB) })
            root.addView(texts, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            root.addView(state)
        }

        fun set(on: Boolean, accent: Int, onText: String = "켜짐", offText: String = "꺼짐") {
            state.text = if (on) onText else offText
            state.setTextColor(if (on) Color.BLACK else Palette.SUB)
            state.background = roundBg(if (on) accent else 0, context.dp(10f), if (on) 0 else context.dpi(1f), 0x55FFFFFF)
            root.background = roundBg(if (on) 0x26FFFFFF else 0x14FFFFFF, context.dp(14f))
        }
    }

    init {
        orientation = VERTICAL
        setPadding(dpi(10f), dpi(10f), dpi(10f), dpi(8f))
        background = roundBg(Palette.PANEL, dp(20f), dpi(1f), Palette.PANEL_LINE)
        elevation = dp(8f)
        compRow = Row("구도 조정", "잘 나오는 영역을 흰 박스로", onComp)
        subjRow = Row("대상 고르기", "주변을 둘러보며 찍을 것 찾기", onSubject)
        colorRow = Row("색감 조정", "장면에 맞게 자동 보정", onColor)
        addView(compRow.root, LayoutParams(dpi(236f), LayoutParams.WRAP_CONTENT))
        addView(View(context), LayoutParams(1, dpi(8f)))
        addView(subjRow.root, LayoutParams(dpi(236f), LayoutParams.WRAP_CONTENT))
        addView(View(context), LayoutParams(1, dpi(8f)))
        addView(colorRow.root, LayoutParams(dpi(236f), LayoutParams.WRAP_CONTENT))
        addView(TextView(context).apply {
            text = "설정 · 사용법"
            textSize = 12f
            setTextColor(Palette.SUB)
            gravity = Gravity.CENTER
            setPadding(0, dpi(9f), 0, dpi(3f))
            isClickable = true
            setOnClickListener { onSettings() }
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    fun set(comp: Boolean, color: Boolean, locked: Boolean) {
        compRow.set(comp, Palette.GOOD)
        subjRow.set(locked, Palette.AMBER, "고정됨", "고르기")
        colorRow.set(color, 0xFFFFB38A.toInt())
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) { onOutside(); return true }
        return super.onTouchEvent(e)
    }
}

/** 색감 카드: 장면 이름 · 보정 내용 · 보정 전/후 미리보기 · 강도. */
@SuppressLint("ViewConstructor")
class ColorCardView(
    ctx: Context,
    private val onStrength: (Int) -> Unit,
    private val onToggleCollapse: () -> Unit,
) : LinearLayout(ctx) {
    private val full = LinearLayout(ctx)
    private val chip = TextView(ctx)
    private val before = ImageView(ctx)
    private val after = ImageView(ctx)
    private val title = TextView(ctx)
    private val summary = TextView(ctx)
    private val foot = TextView(ctx)
    private val chips = ArrayList<TextView>()
    var collapsed = false
        private set

    init {
        orientation = VERTICAL
        full.orientation = HORIZONTAL
        full.gravity = Gravity.CENTER_VERTICAL
        full.setPadding(dpi(10f), dpi(10f), dpi(12f), dpi(10f))
        full.background = roundBg(Palette.PANEL, dp(18f), dpi(1f), Palette.PANEL_LINE)
        full.elevation = dp(6f)

        val thumbs = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setOnClickListener { onToggleCollapse() }
        }
        for (iv in listOf(before, after)) {
            iv.scaleType = ImageView.ScaleType.CENTER_CROP
            iv.clipToOutline = true
            iv.background = roundBg(0xFF2A2C34.toInt(), dp(10f))
        }
        thumbs.addView(before, LayoutParams(dpi(50f), dpi(50f)))
        thumbs.addView(TextView(ctx).apply {
            text = "›"; textSize = 20f; setTextColor(Palette.SUB); setPadding(dpi(3f), 0, dpi(3f), dpi(2f))
        })
        thumbs.addView(after, LayoutParams(dpi(50f), dpi(50f)))
        full.addView(thumbs)

        val col = LinearLayout(ctx).apply { orientation = VERTICAL; setPadding(dpi(12f), 0, 0, 0) }
        title.textSize = 14f; title.setTextColor(Palette.TEXT); title.typeface = Typeface.DEFAULT_BOLD
        title.maxLines = 1; title.ellipsize = TextUtils.TruncateAt.END
        summary.textSize = 12f; summary.setTextColor(0xFFFFC9A8.toInt()); summary.maxLines = 1
        col.addView(title)
        col.addView(summary)
        val chipRow = LinearLayout(ctx).apply { orientation = HORIZONTAL; setPadding(0, dpi(6f), 0, 0) }
        for (i in 0..2) {
            val t = TextView(ctx).apply {
                text = arrayOf("약", "중", "강")[i]
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(dpi(11f), dpi(3f), dpi(11f), dpi(3f))
                isClickable = true
                setOnClickListener { onStrength(i) }
            }
            chips.add(t)
            chipRow.addView(t, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = dpi(5f) })
        }
        col.addView(chipRow)
        foot.textSize = 10.5f; foot.setTextColor(Palette.SUB); foot.setPadding(0, dpi(5f), 0, 0)
        col.addView(foot)
        full.addView(col, LayoutParams(dpi(170f), LayoutParams.WRAP_CONTENT))

        chip.textSize = 12.5f
        chip.setTextColor(Palette.TEXT)
        chip.typeface = Typeface.DEFAULT_BOLD
        chip.setPadding(dpi(12f), dpi(7f), dpi(12f), dpi(7f))
        chip.background = roundBg(Palette.PANEL, dp(16f), dpi(1f), Palette.PANEL_LINE)
        chip.isClickable = true
        chip.setOnClickListener { onToggleCollapse() }

        addView(full)
        addView(chip)
        setCollapsed(false)
    }

    fun setCollapsed(c: Boolean) {
        collapsed = c
        full.visibility = if (c) GONE else VISIBLE
        chip.visibility = if (c) VISIBLE else GONE
    }

    fun setStrength(i: Int) {
        chips.forEachIndexed { k, t ->
            val on = k == i
            t.setTextColor(if (on) Color.BLACK else Palette.TEXT)
            t.background = roundBg(if (on) Color.WHITE else 0, dp(10f), if (on) 0 else dpi(1f), 0x55FFFFFF)
        }
    }

    fun show(sceneKo: String, look: String, sum: String, b: Bitmap?, a: Bitmap?, footText: String) {
        title.text = "$sceneKo · $look"
        summary.text = sum
        foot.text = footText
        if (b != null) before.setImageBitmap(b)
        if (a != null) after.setImageBitmap(a)
        chip.text = "🎨 $sceneKo · $sum"
    }
}

/** 잠깐 뜨는 알림 (보정본 저장됨). 누르면 사진 열기. */
@SuppressLint("ViewConstructor")
class ToastView(ctx: Context, private val onTap: () -> Unit) : LinearLayout(ctx) {
    private val thumb = ImageView(ctx)
    private val text = TextView(ctx)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dpi(8f), dpi(8f), dpi(14f), dpi(8f))
        background = roundBg(Palette.PANEL, dp(16f), dpi(1f), Palette.PANEL_LINE)
        elevation = dp(6f)
        thumb.scaleType = ImageView.ScaleType.CENTER_CROP
        thumb.clipToOutline = true
        thumb.background = roundBg(0xFF2A2C34.toInt(), dp(8f))
        addView(thumb, LayoutParams(dpi(36f), dpi(36f)))
        text.textSize = 13f
        text.setTextColor(Palette.TEXT)
        text.setPadding(dpi(10f), 0, 0, 0)
        addView(text)
        isClickable = true
        setOnClickListener { onTap() }
    }

    fun set(b: Bitmap?, msg: String) {
        if (b != null) { thumb.setImageBitmap(b); thumb.visibility = VISIBLE } else thumb.visibility = GONE
        text.text = msg
    }
}

/** 사각형을 부드럽게 따라가게 */
fun lerpRect(a: RectF, b: RectF, t: Float) = RectF(
    a.left + (b.left - a.left) * t, a.top + (b.top - a.top) * t,
    a.right + (b.right - a.right) * t, a.bottom + (b.bottom - a.bottom) * t,
)

fun nearRect(a: RectF, b: RectF, eps: Float) =
    abs(a.left - b.left) < eps && abs(a.top - b.top) < eps && abs(a.right - b.right) < eps && abs(a.bottom - b.bottom) < eps
