package kr.photocoach.app.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 둘러보기 창.
 * SCAN: 반 바퀴 돌리는 동안 미리보기 위쪽의 얇은 띠 (얼마나 봤나 · 찾은 이름 · 취소 / 다 봤어요).
 *   본 곳은 GuideView 가 화면 위에 초록으로 덮고, 찾은 것은 그 자리에 이름표를 단다.
 * RESULTS: 찾은 것 목록 (사진 · 이름 · 지금 기준 방향 · 어디서 어떤 구도로) — 누르면 그 대상으로 안내.
 */
@SuppressLint("ViewConstructor")
class ScanView(ctx: Context, private val cb: Callbacks) : LinearLayout(ctx) {
    interface Callbacks {
        fun onScanFinish()
        fun onScanCancel()
        fun onScanManual()
        fun onScanChoose(id: Int)
        fun onScanAgain()
        fun onScanClose()
        fun onScanClear()
    }

    class Item(val id: Int, val name: String, val dir: FloatArray, val thumb: Bitmap?, val advice: String)

    enum class Mode { SCAN, BUSY, RESULTS }

    var mode = Mode.SCAN
        private set

    /** 결과 목록: 그 방향이 지금 어느 쪽인지 (메인 스레드에서 0.2초마다 부른다) */
    var dirText: ((FloatArray) -> String?)? = null

    private val title = text(15f, Palette.TEXT, bold = true)
    private val sub = text(12.5f, Palette.SUB)
    private val dirs = ArrayList<Pair<TextView, FloatArray>>()

    private val tick = object : Runnable {
        override fun run() {
            if (mode != Mode.RESULTS || !isAttachedToWindow) return
            refreshDirs()
            postDelayed(this, 200)
        }
    }

    init {
        orientation = VERTICAL
        background = roundBg(Palette.PANEL, dp(20f), dpi(1f), Palette.PANEL_LINE)
        elevation = dp(8f)
        isClickable = true
    }

    private fun text(size: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun button(label: String, primary: Boolean = false, click: () -> Unit) = TextView(context).apply {
        text = label
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setTextColor(if (primary) Color.BLACK else Palette.TEXT)
        background = roundBg(if (primary) Palette.GOOD else 0x1FFFFFFF, dp(12f))
        setPadding(dpi(12f), dpi(8f), dpi(12f), dpi(8f))
        isClickable = true
        setOnClickListener { click() }
    }

    private fun buttons(vararg b: TextView) = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.END
        for ((i, v) in b.withIndex()) {
            addView(v, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { if (i > 0) marginStart = dpi(6f) })
        }
    }

    private fun detach(v: View) { (v.parent as? LinearLayout)?.removeView(v) }

    // ---------------- 둘러보는 중 ----------------

    fun showScan() {
        mode = Mode.SCAN
        removeCallbacks(tick)
        removeAllViews()
        dirs.clear()
        setPadding(dpi(14f), dpi(9f), dpi(9f), dpi(9f))
        detach(title); detach(sub)
        title.textSize = 14f
        title.maxLines = 2
        title.ellipsize = TextUtils.TruncateAt.END
        sub.maxLines = 1
        sub.ellipsize = TextUtils.TruncateAt.END
        title.text = WALK
        sub.text = "멈칫멈칫 돌리면 본 곳이 초록색으로 덮여요"
        val row = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val col = LinearLayout(context).apply { orientation = VERTICAL }
        col.addView(title)
        col.addView(sub)
        row.addView(col, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        row.addView(buttons(
            button("취소") { cb.onScanCancel() },
            button("다 봤어요", primary = true) { cb.onScanFinish() },
        ), LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dpi(8f) })
        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    /** 컷이 하나 더해질 때: 반 바퀴 중 얼마나 봤나 (0..100), 찾은 이름 (점수 순) */
    fun progress(pct: Int, names: List<String>) {
        if (mode != Mode.SCAN) return
        sub.text = when {
            pct >= 100 -> "반 바퀴 다 봤어요 · 정리할게요"
            names.isEmpty() -> "반 바퀴 중 $pct% · 본 곳은 초록색"
            else -> "반 바퀴 중 $pct% · " + names.take(4).joinToString(" · ") + if (names.size > 4) " 외 ${names.size - 4}" else ""
        }
    }

    /** 너무 빨리 돌리면 알림 */
    fun speed(tooFast: Boolean) {
        if (mode != Mode.SCAN) return
        val want = if (tooFast) "조금 더 천천히 돌려 주세요" else WALK
        if (title.text != want) title.text = want
    }

    /** 둘러보기 띠에서 바꾼 글자 모양을 목록·기다림 화면용으로 되돌린다 */
    private fun plainText() {
        title.textSize = 15f
        title.maxLines = Int.MAX_VALUE
        title.ellipsize = null
        sub.maxLines = Int.MAX_VALUE
        sub.ellipsize = null
    }

    fun showBusy(msg: String) {
        mode = Mode.BUSY
        removeCallbacks(tick)
        removeAllViews()
        dirs.clear()
        setPadding(dpi(16f), dpi(16f), dpi(16f), dpi(16f))
        detach(title)
        plainText()
        title.text = msg
        addView(title)
    }

    // ---------------- 결과 ----------------

    /** lockedName = 지금 고정된 대상 이름 (없으면 null) */
    fun showResults(items: List<Item>, lockedName: String?) {
        mode = Mode.RESULTS
        removeCallbacks(tick)
        removeAllViews()
        dirs.clear()
        setPadding(dpi(12f), dpi(12f), dpi(12f), dpi(10f))
        detach(title); detach(sub)
        plainText()
        title.text = if (items.isEmpty()) "둘러본 결과" else "찍을 만한 것 ${items.size}개"
        sub.text = if (items.isEmpty()) "아직 둘러본 게 없거나 찍을 만한 걸 못 찾았어요 · 다시 둘러보거나 직접 골라 주세요"
            else "고르면 화살표와 흰 박스로 그 구도까지 안내해요"
        addView(title)
        addView(sub, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dpi(8f) })
        if (lockedName != null) {
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundBg(0x26FFD54F, dp(12f))
                setPadding(dpi(12f), dpi(6f), dpi(6f), dpi(6f))
            }
            row.addView(text(13f, Palette.AMBER, bold = true).apply { text = "지금 대상: $lockedName" }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            row.addView(button("대상 해제") { cb.onScanClear() })
            addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dpi(8f) })
        }
        for ((i, it) in items.withIndex()) {
            addView(row(it, i == 0), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dpi(6f) })
        }
        addView(buttons(
            button("닫기") { cb.onScanClose() },
            button("직접 고르기") { cb.onScanManual() },
            button("다시 둘러보기", primary = items.isEmpty()) { cb.onScanAgain() },
        ), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(4f) })
        refreshDirs()
        if (isAttachedToWindow) postDelayed(tick, 200)
    }

    private fun row(it: Item, best: Boolean): View {
        val r = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundBg(if (best) 0x2EFFFFFF else 0x17FFFFFF, dp(14f))
            setPadding(dpi(8f), dpi(8f), dpi(10f), dpi(8f))
            isClickable = true
            setOnClickListener { _ -> cb.onScanChoose(it.id) }
        }
        val th = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            background = roundBg(0xFF2A2C34.toInt(), dp(10f))
            if (it.thumb != null) setImageBitmap(it.thumb)
        }
        r.addView(th, LayoutParams(dpi(50f), dpi(50f)))
        val col = LinearLayout(context).apply { orientation = VERTICAL; setPadding(dpi(10f), 0, 0, 0) }
        val head = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(text(15f, Palette.TEXT, bold = true).apply { text = it.name; maxLines = 1; ellipsize = TextUtils.TruncateAt.END },
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 1f))
        if (best) head.addView(text(11f, Color.BLACK, bold = true).apply {
            text = "추천"
            background = roundBg(Palette.GOOD, dp(8f))
            setPadding(dpi(7f), dpi(2f), dpi(7f), dpi(2f))
        }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dpi(6f) })
        col.addView(head)
        val d = text(12.5f, Palette.AMBER, bold = true)
        dirs.add(d to it.dir)
        col.addView(d)
        if (it.advice.isNotEmpty()) col.addView(text(12f, Palette.SUB).apply { text = it.advice; maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
        r.addView(col, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        return r
    }

    private fun refreshDirs() {
        val f = dirText ?: return
        for ((tv, d) in dirs) {
            val s = f(d) ?: continue
            if (tv.text != s) tv.text = s
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (mode == Mode.RESULTS) { removeCallbacks(tick); postDelayed(tick, 200) }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        super.onTouchEvent(e)
        return true
    }

    private companion object {
        const val WALK = "천천히 반 바퀴 돌려 보세요"
    }
}
