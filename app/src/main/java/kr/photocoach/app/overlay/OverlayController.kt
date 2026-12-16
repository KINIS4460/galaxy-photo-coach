package kr.photocoach.app.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import kr.photocoach.app.App
import kotlin.math.abs

/**
 * 카메라 위에 뜨는 창들 관리 (접근성 오버레이 — 다른 앱 위에 그리기 권한 불필요).
 * 모두 메인 스레드에서만 부른다.
 */
class OverlayController(private val ctx: Context, private val cb: Callbacks) {
    interface Callbacks {
        fun onToggleComp()
        fun onToggleColor()
        fun onOpenSettings()
        fun onStrength(i: Int)
        fun onToastTap()
        fun onPickSubject()
        fun onPickDone(points: List<PointF>, tap: Boolean)
        fun onPickCancel()
        fun onPickClear()
        /** 메뉴의 "대상 고르기": 둘러보기 시작 (고정된 대상이 있으면 결과 목록) */
        fun onSubjectMenu()
        fun onScanFinish()
        fun onScanCancel()
        fun onScanManual()
        fun onScanChoose(id: Int)
        fun onScanAgain()
        fun onScanClose()
        fun onScanClear()
    }

    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val prefs = App.prefs
    private val main = Handler(Looper.getMainLooper())
    private val bubbleSize = ctx.dpi(54f)

    val guide = GuideView(ctx)
    private val bubble = BubbleView(ctx, onTap = { toggleMenu() }, onDrag = { dx, dy -> dragBubble(dx, dy) }, onDragEnd = { snapBubble() })
    private val menu = MenuView(ctx,
        onComp = { cb.onToggleComp(); closeMenuSoon() },
        onSubject = { hideMenu(); cb.onSubjectMenu() },
        onColor = { cb.onToggleColor(); closeMenuSoon() },
        onSettings = { hideMenu(); cb.onOpenSettings() },
        onOutside = { hideMenu() })
    private val card = ColorCardView(ctx, onStrength = { cb.onStrength(it); if (!cardIsCollapsed()) scheduleCollapse(8000) }, onToggleCollapse = { toggleCard() })
    private val toast = ToastView(ctx) { hideToast(); cb.onToastTap() }
    private val picker = PickerView(ctx, object : PickerView.Callbacks {
        override fun onPickDone(points: List<PointF>, tap: Boolean) = cb.onPickDone(points, tap)
        override fun onPickCancel() = cb.onPickCancel()
        override fun onPickClear() = cb.onPickClear()
    })

    private val scan = ScanView(ctx, object : ScanView.Callbacks {
        override fun onScanFinish() = cb.onScanFinish()
        override fun onScanCancel() = cb.onScanCancel()
        override fun onScanManual() = cb.onScanManual()
        override fun onScanChoose(id: Int) = cb.onScanChoose(id)
        override fun onScanAgain() = cb.onScanAgain()
        override fun onScanClose() = cb.onScanClose()
        override fun onScanClear() = cb.onScanClear()
    })

    private val bubbleLp = lp(bubbleSize, bubbleSize, touchable = true)
    private val guideLp = lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, touchable = false)
    private val menuLp = lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, touchable = true, outside = true)
    private val cardLp = lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, touchable = true)
    private val toastLp = lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, touchable = true)
    private val pickerLp = lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, touchable = true)
    private val scanLp = lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, touchable = true)

    private val added = HashSet<View>()
    var shown = false
        private set
    private var compOn = false
    private var colorOn = false
    private var locked = false
    private var previewTop = -1
    private var previewBottom = -1
    /** 카메라 앱 버튼들 (화면 좌표) — 동그라미·카드·안내 문구가 가리지 않게 */
    private var buttons: List<Rect> = emptyList()

    private fun lp(w: Int, h: Int, touchable: Boolean, outside: Boolean = false) = WindowManager.LayoutParams(
        w, h,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
            (if (!touchable) WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0) or
            (if (outside) WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH else 0),
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        fitInsetsTypes = 0
        title = "PhotoCoach"
    }

    fun screen(): Rect = wm.maximumWindowMetrics.bounds

    /**
     * 삼성 폰 (Freecess) 은 보이는 창이 없는 배경 앱을 3초쯤 뒤에 얼린다. 얼면 카메라를 다시 켜도 알림을
     * 0.02초만 받고 다시 얼어서 동그라미가 안 뜨고, 방금 찍은 사진의 보정본 저장도 멈춘다.
     * 눈에 안 보이는 1화소 창을 늘 띄워 두면 화면에 나와 있는 앱이라 얼리지 않는다 (터치는 통과, 하는 일 없음).
     */
    private val keeper = View(ctx)
    private val keeperLp = lp(1, 1, touchable = false)

    fun keepAwake(on: Boolean) {
        if (on) add(keeper, keeperLp) else remove(keeper)
    }

    private fun add(v: View, p: WindowManager.LayoutParams) {
        if (v in added) return
        runCatching { wm.addView(v, p); added.add(v) }
    }

    private fun remove(v: View) {
        if (v !in added) return
        runCatching { wm.removeViewImmediate(v) }
        added.remove(v)
    }

    private fun relayout(v: View, p: WindowManager.LayoutParams) {
        if (v in added) runCatching { wm.updateViewLayout(v, p) }
    }

    // ---------------- 보이기 / 숨기기 ----------------

    private var lastScreen = Rect()

    private fun placeBubble() {
        val sc = screen()
        lastScreen = Rect(sc)
        val margin = ctx.dpi(8f)
        bubbleLp.x = if (prefs.bubbleRight) sc.width() - bubbleSize - margin else margin
        bubbleLp.y = (prefs.bubbleYf * sc.height()).toInt().coerceIn(ctx.dpi(40f), sc.height() - bubbleSize - ctx.dpi(56f))
        updateObstacles()
    }

    /** 화면이 돌아갔으면 (가로/세로) 동그라미·카드 자리 다시 잡기 */
    fun refreshLayout(): Boolean {
        if (!shown || screen() == lastScreen) return false
        hideMenu()
        hideToast()
        hidePicker()
        if (scanShown) { hideScan(); cb.onScanCancel() }
        // 돌아가기 전 화면 기준으로 그린 것은 지운다 (다음 분석에서 다시)
        guide.update(null)
        buttons = emptyList()
        placeBubble()
        relayout(bubble, bubbleLp)
        previewTop = -1; previewBottom = -1
        placeCard()
        return true
    }

    /** 안내 문구가 피할 곳 = 카메라 버튼 + 동그라미 */
    private fun updateObstacles() {
        val list = ArrayList<RectF>(buttons.size + 1)
        for (b in buttons) list.add(RectF(b))
        if (shown) list.add(RectF(bubbleLp.x.toFloat(), bubbleLp.y.toFloat(), (bubbleLp.x + bubbleSize).toFloat(), (bubbleLp.y + bubbleSize).toFloat()))
        guide.obstacles = list
    }

    /** 카메라 버튼 위치가 새로 잡혔을 때 */
    fun setButtons(btns: List<Rect>) {
        val changed = btns != buttons
        buttons = btns
        avoidControls(btns)
        updateObstacles()
        if (changed) {
            placeCard()
            if (scan in added && scan.mode == ScanView.Mode.SCAN) placeScan(center = false)
        }
    }

    fun show(comp: Boolean, color: Boolean) {
        shown = true
        placeBubble()
        setModes(comp, color)
        add(guide, guideLp)   // 그림판은 늘 아래쪽에
        add(bubble, bubbleLp)
    }

    fun hide() {
        shown = false
        cardHiddenForScan = false
        guide.avoid = null
        hideMenu()
        hideToast()
        hidePicker()
        hideScan()
        main.removeCallbacks(collapseRun)
        guide.update(null)
        remove(card)
        remove(guide)
        remove(bubble)
    }

    fun setModes(comp: Boolean, color: Boolean) {
        compOn = comp
        colorOn = color
        bubble.compOn = comp
        bubble.colorOn = color
        menu.set(comp, color, locked)
        if (!comp) guide.update(null)
        if (shown && color) {
            card.setStrength(prefs.strength)
            if (scan in added) cardHiddenForScan = true   // 둘러보는 중에 켰으면 둘러보기를 닫을 때 나온다
            if (!cardHiddenForScan) {
                if (card !in added) {
                    // 처음엔 펼쳐서 보여 주고 잠시 뒤 작은 칩으로 접는다 (화면을 덜 가리게)
                    card.setCollapsed(false)
                    scheduleCollapse(5000)
                }
                placeCard()
                add(card, cardLp)
            }
        } else {
            main.removeCallbacks(collapseRun)
            remove(card)
            guide.avoid = null
        }
    }

    fun setLocked(on: Boolean) {
        locked = on
        menu.set(compOn, colorOn, on)
    }

    // ---------------- 대상 고르기 ----------------

    private val hidePickerRun = Runnable { hidePicker() }

    fun showPicker(b: Bitmap, dst: RectF, preview: RectF, rot: Int) {
        if (!shown) { b.recycle(); return }
        main.removeCallbacks(hidePickerRun)
        hideMenu()
        hideToast()
        picker.set(b, dst, preview, rot, locked)
        if (picker in added) picker.invalidate() else add(picker, pickerLp)
    }

    /** 고른 결과를 잠깐 보여 주고 닫기 */
    fun pickerResult(r: RectF?) {
        if (picker !in added) return
        picker.showResult(r)
        main.removeCallbacks(hidePickerRun)
        main.postDelayed(hidePickerRun, if (r != null) 550L else 1400L)
    }

    fun hidePicker() {
        main.removeCallbacks(hidePickerRun)
        if (picker in added) remove(picker)
        picker.clear()
    }

    val pickerShown get() = picker in added

    // ---------------- 둘러보기 ----------------

    /** 결과 목록: 그 방향이 지금 어느 쪽인지 */
    var scanDirText: ((FloatArray) -> String?)?
        get() = scan.dirText
        set(v) { scan.dirText = v }

    val scanShown get() = scan in added
    val scanMode get() = scan.mode

    /** 둘러보는 동안 색감 카드는 위쪽 띠와 겹치므로 잠시 내려 둔다 (둘러보기를 닫으면 접힌 그대로 다시) */
    private var cardHiddenForScan = false

    private fun restoreCard() {
        if (!cardHiddenForScan) return
        cardHiddenForScan = false
        if (shown && colorOn) {
            placeCard()
            add(card, cardLp)
        }
    }

    fun showScan() {
        if (!shown) return
        hideMenu()
        hideToast()
        hidePicker()
        if (card in added) {
            remove(card)
            cardHiddenForScan = true
            guide.avoid = null
        }
        scan.showScan()
        placeScan(center = false)
        if (scan !in added) add(scan, scanLp)
    }

    /** pct = 반 바퀴 중 본 만큼 (0..100) */
    fun scanProgress(pct: Int, names: List<String>) {
        if (scan !in added) return
        val h0 = scan.height
        scan.progress(pct, names)
        scan.measure(View.MeasureSpec.makeMeasureSpec(scanLp.width, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        if (scan.measuredHeight != h0) placeScan(center = false)
    }

    fun scanSpeed(tooFast: Boolean) {
        if (scan in added) scan.speed(tooFast)
    }

    fun scanBusy(msg: String) {
        if (!shown) return
        scan.showBusy(msg)
        placeScan(center = scan.mode != ScanView.Mode.SCAN && previewTop >= 0)
        if (scan !in added) add(scan, scanLp)
    }

    fun showScanResults(items: List<ScanView.Item>, lockedName: String?) {
        if (!shown) return
        hideMenu()
        hideToast()
        hidePicker()
        scan.showResults(items, lockedName)
        placeScan(center = true)
        if (scan !in added) add(scan, scanLp)
    }

    fun hideScan() {
        if (scan in added) remove(scan)
        restoreCard()
    }

    /**
     * 둘러보는 중에는 미리보기 맨 위 얇은 띠 (카메라 버튼·동그라미와 안 겹치는 가장 위 자리) — 본 곳을 덮는 초록을
     * 덜 가리게. 결과 목록·기다림은 가운데.
     */
    private fun placeScan(center: Boolean) {
        val sc = screen()
        val w = minOf(sc.width() - ctx.dpi(24f), ctx.dpi(if (center) 352f else 420f))
        scan.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        val h = scan.measuredHeight
        scanLp.width = w
        scanLp.x = (sc.width() - w) / 2
        val top = if (previewTop >= 0) previewTop else (sc.height() * 0.1f).toInt()
        val bottom = if (previewBottom > previewTop && previewTop >= 0) previewBottom else (sc.height() * 0.72f).toInt()
        if (center) {
            scanLp.y = (top + bottom) / 2 - h / 2
        } else {
            val base = top + ctx.dpi(10f)
            val limit = (top + bottom) / 2
            val pad = ctx.dpi(4f)
            val bub = Rect(bubbleLp.x, bubbleLp.y, bubbleLp.x + bubbleSize, bubbleLp.y + bubbleSize)
            fun clear(yy: Int): Boolean {
                val r = Rect(scanLp.x - pad, yy - pad, scanLp.x + w + pad, yy + h + pad)
                return buttons.none { Rect.intersects(it, r) } && !Rect.intersects(bub, r)
            }
            var y = base
            var pick = -1
            while (y <= limit) {
                if (clear(y)) { pick = y; break }
                y += ctx.dpi(12f)
            }
            scanLp.y = if (pick >= 0) pick else base
        }
        scanLp.y = scanLp.y.coerceIn(ctx.dpi(24f), maxOf(ctx.dpi(24f), sc.height() - h - ctx.dpi(24f)))
        relayout(scan, scanLp)
    }

    fun setStrength(i: Int) = card.setStrength(i)

    // ---------------- 동그라미 ----------------

    private var lastDragAt = 0L

    /** 동그라미가 카메라 버튼(셔터 등)을 가리면 빈 곳으로 비킨다: 같은 가장자리 위아래 → 반대쪽 가장자리 (저장된 위치는 그대로) */
    fun avoidControls(ctrls: List<Rect>) {
        if (!shown || ctrls.isEmpty() || android.os.SystemClock.uptimeMillis() - lastDragAt < 1500) return
        val pad = ctx.dpi(6f)
        fun hits(x: Int, y: Int): Boolean {
            val r = Rect(x - pad, y - pad, x + bubbleSize + pad, y + bubbleSize + pad)
            return ctrls.any { Rect.intersects(it, r) }
        }
        if (!hits(bubbleLp.x, bubbleLp.y)) return
        val sc = screen()
        val margin = ctx.dpi(8f)
        val minY = ctx.dpi(40f)
        val maxY = sc.height() - bubbleSize - ctx.dpi(56f)
        val step = ctx.dpi(12f)
        val sameX = bubbleLp.x
        val otherX = if (sameX + bubbleSize / 2 > sc.width() / 2) margin else sc.width() - bubbleSize - margin
        val switchCost = (sc.height() * 0.2f).toInt()
        var best: Pair<Int, Int>? = null
        var bestCost = Int.MAX_VALUE
        for (x in intArrayOf(sameX, otherX)) {
            var y = minY
            while (y <= maxY) {
                if (!hits(x, y)) {
                    val cost = abs(y - bubbleLp.y) + if (x == sameX) 0 else switchCost
                    if (cost < bestCost) { bestCost = cost; best = x to y }
                }
                y += step
            }
            if (x == otherX && !hits(x, bubbleLp.y) && switchCost < bestCost) { bestCost = switchCost; best = x to bubbleLp.y }
        }
        val b = best ?: return
        hideMenu()
        bubbleLp.x = b.first
        bubbleLp.y = b.second
        relayout(bubble, bubbleLp)
        updateObstacles()
    }

    private fun dragBubble(dx: Float, dy: Float) {
        lastDragAt = android.os.SystemClock.uptimeMillis()
        hideMenu()
        val sc = screen()
        bubbleLp.x = (bubbleLp.x + dx).toInt().coerceIn(0, sc.width() - bubbleSize)
        bubbleLp.y = (bubbleLp.y + dy).toInt().coerceIn(0, sc.height() - bubbleSize)
        relayout(bubble, bubbleLp)
    }

    private fun snapBubble() {
        val sc = screen()
        val margin = ctx.dpi(8f)
        val toX = if (bubbleLp.x + bubbleSize / 2 < sc.width() / 2) margin else sc.width() - bubbleSize - margin
        val from = bubbleLp.x
        ValueAnimator.ofInt(from, toX).apply {
            duration = 180
            interpolator = DecelerateInterpolator()
            addUpdateListener { bubbleLp.x = it.animatedValue as Int; relayout(bubble, bubbleLp) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) = updateObstacles()
            })
            start()
        }
        prefs.bubbleRight = toX > margin
        prefs.bubbleYf = bubbleLp.y.toFloat() / sc.height()
    }

    // ---------------- 메뉴 ----------------

    private val hideMenuRun = Runnable { hideMenu() }

    /** 켜짐/꺼짐이 바뀐 걸 잠깐 보여주고 닫기 */
    private fun closeMenuSoon() {
        main.removeCallbacks(hideMenuRun)
        main.postDelayed(hideMenuRun, 650)
    }

    private fun bumpMenuTimer() {
        main.removeCallbacks(hideMenuRun)
        main.postDelayed(hideMenuRun, 6000)
    }

    fun toggleMenu() {
        if (menu in added) { hideMenu(); return }
        menu.set(compOn, colorOn, locked)
        menu.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val mw = menu.measuredWidth
        val mh = menu.measuredHeight
        val sc = screen()
        val gap = ctx.dpi(8f)
        val right = bubbleLp.x + bubbleSize / 2 > sc.width() / 2
        menuLp.x = if (right) bubbleLp.x - mw - gap else bubbleLp.x + bubbleSize + gap
        menuLp.y = (bubbleLp.y + bubbleSize / 2 - mh / 2).coerceIn(ctx.dpi(24f), sc.height() - mh - ctx.dpi(24f))
        menuLp.x = menuLp.x.coerceIn(0, sc.width() - mw)
        menu.alpha = 0f
        menu.scaleX = 0.94f; menu.scaleY = 0.94f
        add(menu, menuLp)
        menu.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(140).start()
        bumpMenuTimer()
    }

    fun hideMenu() {
        main.removeCallbacks(hideMenuRun)
        remove(menu)
    }

    // ---------------- 색감 카드 ----------------

    private val collapseRun = Runnable {
        if (!card.collapsed) { card.setCollapsed(true); placeCard() }
    }

    private fun scheduleCollapse(ms: Long) {
        main.removeCallbacks(collapseRun)
        main.postDelayed(collapseRun, ms)
    }

    private fun cardIsCollapsed(): Boolean = card.collapsed

    /** 칩을 누르면 잠깐 펼쳤다가 다시 접힌다 */
    private fun toggleCard() {
        val c = !card.collapsed
        card.setCollapsed(c)
        if (c) main.removeCallbacks(collapseRun) else scheduleCollapse(8000)
        placeCard()
    }

    /** 미리보기 위치가 바뀌면 카드/알림 위치도 맞춘다 */
    fun setPreviewBounds(top: Int, bottom: Int) {
        if (abs(top - previewTop) < ctx.dpi(6f) && abs(bottom - previewBottom) < ctx.dpi(6f)) return
        previewTop = top
        previewBottom = bottom
        placeCard()
        if (scan in added) placeScan(center = scan.mode != ScanView.Mode.SCAN)
    }

    private fun placeCard() {
        val sc = screen()
        card.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val ch = card.measuredHeight
        val cw = card.measuredWidth
        cardLp.x = (sc.width() - cw) / 2
        // 미리보기 위 검은 띠에 자리가 있으면 거기 (카메라 앱 위쪽 아이콘 자리는 비워 둠), 아니면 미리보기 맨 위부터
        // 아래로 내려가며 카메라 버튼·동그라미와 안 겹치는 첫 자리
        val cands = ArrayList<Int>()
        if (previewTop >= 0 && previewTop - ch - ctx.dpi(8f) >= ctx.dpi(72f)) cands.add(previewTop - ch - ctx.dpi(8f))
        val base = (if (previewTop >= 0) previewTop else (sc.height() * 0.12f).toInt()) + ctx.dpi(10f)
        val limit = if (previewBottom > previewTop && previewTop >= 0) (previewTop + previewBottom) / 2 else sc.height() / 2
        var y = base
        while (y <= limit) { cands.add(y); y += ctx.dpi(12f) }
        val pad = ctx.dpi(4f)
        val bub = Rect(bubbleLp.x, bubbleLp.y, bubbleLp.x + bubbleSize, bubbleLp.y + bubbleSize)
        fun clear(yy: Int): Boolean {
            val r = Rect(cardLp.x - pad, yy - pad, cardLp.x + cw + pad, yy + ch + pad)
            return buttons.none { Rect.intersects(it, r) } && !Rect.intersects(bub, r)
        }
        cardLp.y = cands.firstOrNull { clear(it) } ?: cands.firstOrNull() ?: base
        relayout(card, cardLp)
        guide.avoid = if (colorOn && shown && !cardHiddenForScan) RectF(
            cardLp.x.toFloat(), cardLp.y.toFloat(),
            (cardLp.x + card.measuredWidth).toFloat(), (cardLp.y + card.measuredHeight).toFloat(),
        ) else null
    }

    fun showColor(sceneKo: String, look: String, summary: String, before: Bitmap?, after: Bitmap?, foot: String) {
        val wasW = card.measuredWidth
        card.show(sceneKo, look, summary, before, after, foot)
        card.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        if (card.measuredWidth != wasW) placeCard()
    }

    // ---------------- 알림 ----------------

    private val hideToastRun = Runnable { hideToast() }

    fun showToast(thumb: Bitmap?, msg: String) {
        if (!shown) return
        toast.set(thumb, msg)
        toast.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val sc = screen()
        val bottom = if (previewBottom > 0) previewBottom else (sc.height() * 0.72f).toInt()
        toastLp.x = (sc.width() - toast.measuredWidth) / 2
        toastLp.y = bottom - toast.measuredHeight - ctx.dpi(70f)
        if (toast in added) relayout(toast, toastLp) else add(toast, toastLp)
        guide.avoid2 = RectF(toastLp.x.toFloat(), toastLp.y.toFloat(),
            (toastLp.x + toast.measuredWidth).toFloat(), (toastLp.y + toast.measuredHeight).toFloat())
        toast.alpha = 0f
        toast.animate().alpha(1f).setDuration(160).start()
        main.removeCallbacks(hideToastRun)
        main.postDelayed(hideToastRun, 3500)
    }

    fun hideToast() {
        main.removeCallbacks(hideToastRun)
        remove(toast)
        guide.avoid2 = null
    }

    // ---------------- 분석에서 뺄 영역 ----------------

    /** 전체 화면 캡처일 때 우리 표시가 분석을 망치지 않게 — 지금 떠 있는 것들의 화면 좌표 */
    fun maskRects(): List<Rect> {
        val out = ArrayList<Rect>()
        fun addView(v: View, p: WindowManager.LayoutParams) {
            if (v !in added) return
            val w = if (v.width > 0) v.width else v.measuredWidth
            val h = if (v.height > 0) v.height else v.measuredHeight
            out.add(Rect(p.x, p.y, p.x + w, p.y + h).apply { inset(-ctx.dpi(4f), -ctx.dpi(4f)) })
        }
        addView(bubble, bubbleLp)
        addView(menu, menuLp)
        addView(card, cardLp)
        addView(toast, toastLp)
        addView(scan, scanLp)
        guide.drawnPill?.let { out.add(it.toRect()) }
        guide.drawnBox?.let { b ->
            val e = ctx.dp(7f)
            out.add(RectF(b.left - e, b.top - e, b.right + e, b.top + e).toRect())
            out.add(RectF(b.left - e, b.bottom - e, b.right + e, b.bottom + e).toRect())
            out.add(RectF(b.left - e, b.top - e, b.left + e, b.bottom + e).toRect())
            out.add(RectF(b.right - e, b.top - e, b.right + e, b.bottom + e).toRect())
        }
        return out
    }

    private fun RectF.toRect() = Rect(left.toInt(), top.toInt(), right.toInt() + 1, bottom.toInt() + 1)
}
