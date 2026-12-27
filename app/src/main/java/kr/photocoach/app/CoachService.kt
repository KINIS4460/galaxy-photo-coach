package kr.photocoach.app

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.Display
import android.view.OrientationEventListener
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kr.photocoach.app.overlay.GuideView
import kr.photocoach.app.overlay.OverlayController
import kr.photocoach.app.overlay.ScanView
import kr.photocoach.app.photo.PhotoProcessor
import kr.photocoach.app.photo.PhotoWatcher
import kr.photocoach.app.ui.MainActivity
import kr.photocoach.app.vision.Detectors
import kr.photocoach.app.vision.FrameGrabber
import kr.photocoach.app.vision.Namer
import kr.photocoach.app.vision.PickRefine
import kr.photocoach.app.vision.Recognizer
import kr.photocoach.app.vision.PreviewLocator
import kr.photocoach.app.vision.SceneAnalyzer
import kr.photocoach.app.vision.SceneScan
import kr.photocoach.app.vision.SubjectLock
import kr.photocoach.app.vision.rotPointCw
import kr.photocoach.app.vision.toNorm
import kr.photocoach.app.vision.toScreen
import kr.photocoach.core.Cam
import kr.photocoach.core.Hint
import kr.photocoach.core.Img
import kr.photocoach.core.RectN
import kr.photocoach.core.SceneType
import kr.photocoach.core.Sharpness
import kr.photocoach.core.Subject
import kr.photocoach.core.SubjectClass
import kr.photocoach.core.SubjectKind
import kr.photocoach.app.vision.toBitmap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tan

/**
 * 핵심 서비스: 카메라 앱이 앞에 오면 동그라미를 띄우고,
 * 켜진 기능에 따라 카메라 화면을 주기적으로 캡처·분석해서 구도 박스 / 색감 카드를 갱신한다.
 */
class CoachService : AccessibilityService(), OverlayController.Callbacks, SharedPreferences.OnSharedPreferenceChangeListener {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var ov: OverlayController
    private lateinit var grabber: FrameGrabber
    private lateinit var orient: OrientationTracker
    private lateinit var lock: SubjectLock
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "coach-analyze") }
    private val photoExec = Executors.newSingleThreadExecutor { r -> Thread(r, "coach-photo") }
    /** 큰 인식 모델 (대상 고르기 이름) — 느려서 따로 돈다 */
    private val bigExec = Executors.newSingleThreadExecutor { r -> Thread(r, "coach-big").apply { priority = Thread.NORM_PRIORITY - 1 } }
    private val locator = PreviewLocator()
    private var detectors: Detectors? = null
    private var analyzer: SceneAnalyzer? = null
    private var watcher: PhotoWatcher? = null
    private var processor: PhotoProcessor? = null
    private var connected = false

    // 카메라 상태 (메인 스레드)
    private var camActive = false
    private var camPkg: String? = null
    private var camWindowId = -1
    private val camBounds = Rect()

    // 분석 반복
    @Volatile private var looping = false
    @Volatile private var loopToken = 0
    private var lastNodeScan = 0L
    @Volatile private var blackFrames = 0
    private var notGoodFrames = 0
    /** exec 스레드: 직전 구도 안내 (바뀔 때만 기록) */
    private var lastHint: Hint? = null
    /** exec 스레드: 직전 화면이 "구도 좋아요" 였나 (자세 판단에 여유) */
    private var poseGood = false
    private var lastVibe = 0L
    private var lastSaved: Uri? = null
    private var lastLog = 0L
    /** exec 스레드: 흐림 판별 기록 간격 */
    private var lastBlurLog = 0L
    private var pendingShots = 0

    // 대상 고르기
    @Volatile private var picking = false
    private class PickCtx(val info: SceneAnalyzer.PickInfo, val geo: SubjectLock.ViewGeo, val R: FloatArray?)
    /** exec 스레드에서만 */
    private var pickCtx: PickCtx? = null

    // 둘러보기 (scanning·scanBusy·scanKeys = 메인 스레드, scan = exec 스레드)
    @Volatile private var scanning = false
    private var scanBusy = false
    private var scanStartAt = 0L
    /** 둘러보기 회차 — 늦게 끝난 컷·결과를 버린다 */
    @Volatile private var scanGen = 0
    /** 컷을 찍은 자세들 (같은 방향을 또 찍지 않게) */
    private val scanKeys = ArrayList<FloatArray>()
    /** 컷마다 본 범위 (세상 방향 네 모서리) — 지금 화면에서 이미 본 곳을 초록으로 덮는다 */
    private val scanFrusta = ArrayList<FloatArray>()
    /** 마지막 컷의 미리보기 자리 / 찾은 것 이름표 */
    private var scanGeo: SubjectLock.ViewGeo? = null
    private var scanTags: List<SceneScan.Tag> = emptyList()
    private val scan = SceneScan()

    private class Snap(
        val token: Int, val windowId: Int, val bounds: Rect, val pkg: String?, val rot: Int,
        val comp: Boolean, val color: Boolean, val strength: Float, val grid: Boolean,
        val masks: List<Rect>, val scanNodes: Boolean, val screen: Rect,
        /** 캡처를 요청한 순간 (elapsedRealtimeNanos) / 화면 회전 */
        val tNs: Long, val disp: Int,
    )

    override fun onServiceConnected() {
        super.onServiceConnected()
        prefs = App.prefs
        ov = OverlayController(this, this)
        grabber = FrameGrabber(this, exec, ::cameraInFront)
        orient = OrientationTracker(this)
        lock = SubjectLock(this)
        lock.onRotation = { ov.guide.postInvalidateOnAnimation() }
        // 고른 대상 모드: 화면이 고정 구도 박스에 맞는 순간 (lock 이 자세로 매 순간 판단)
        lock.onAligned = { if (camActive && prefs.compOn && !picking) vibrateTick() }
        ov.guide.lockProvider = { p, rot, disp -> lock.geometry(p, rot, disp, PREVIEW_LAG_NS) }
        ov.guide.scanProvider = { scanCover() }
        ov.scanDirText = { d -> scanDirText(d) }
        ov.keepAwake(true)
        prefs.sp.registerOnSharedPreferenceChangeListener(this)
        connected = true
        running = true
        main.post { checkForeground() }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!connected) return
        main.removeCallbacks(checkRun)
        // 카메라가 앞으로 왔으면 미루지 않고 바로 본다: 앱이 얼어 있다가 이 알림으로 잠깐 깬 것일 수 있어서
        // (동그라미 창이 뜨면 더는 얼리지 않는다)
        val pkg = event?.packageName?.toString()
        if (!camActive && event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg != null && pkg in prefs.cameraPkgs) {
            checkForeground()
            return
        }
        main.postDelayed(checkRun, 120)
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        shutdown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun shutdown() {
        if (!connected) return
        connected = false
        running = false
        main.removeCallbacksAndMessages(null)
        stopLoop()
        runCatching { ov.hide() }
        runCatching { ov.keepAwake(false) }
        runCatching { orient.disable() }
        runCatching { lock.clear(); lock.stopSensor() }
        watcher?.stop()
        prefs.sp.unregisterOnSharedPreferenceChangeListener(this)
        exec.execute { detectors?.close(); detectors = null; analyzer = null }
        photoExec.execute { processor?.close(); processor = null }
        bigExec.execute { Recognizer.releaseBigIfIdle(0) }
    }

    // ---------------- 카메라가 앞에 있나 ----------------

    private val checkRun = Runnable { checkForeground() }
    private val periodicRun = Runnable { checkForeground() }
    private val stopWatcherRun = Runnable { if (!camActive) watcher?.stop() }

    /**
     * 카메라 창(id)이 지금 정말 맨 앞에 있나 — 전체 화면을 찍기 직전·직후에 다시 본다 (아무 스레드에서나).
     * checkForeground 는 창이 바뀐 뒤 조금 늦게 돌아서, 그 사이에 찍힌 다른 앱 화면이나 알림창이 끼어들 수 있다.
     */
    private fun cameraInFront(id: Int): Boolean {
        if (!connected || id < 0) return false
        val ws = try { windows } catch (e: Exception) { return false }
        val r = Rect()
        var over = 0L
        for (w in ws.sortedByDescending { it.layer }) {
            w.getBoundsInScreen(r)
            val area = r.width().toLong() * r.height()
            when (w.type) {
                AccessibilityWindowInfo.TYPE_SYSTEM -> over = max(over, area)
                AccessibilityWindowInfo.TYPE_APPLICATION -> return w.id == id && over <= area / 2
                else -> {}
            }
        }
        return false
    }

    private fun checkForeground() {
        if (!connected) return
        val ws: List<AccessibilityWindowInfo> = try { windows } catch (e: Exception) { emptyList() }
        val sc = ov.screen()
        val screenArea = sc.width().toLong() * sc.height()
        var app: AccessibilityWindowInfo? = null
        var covered = false
        val r = Rect()
        for (w in ws.sortedByDescending { it.layer }) {
            when (w.type) {
                AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> continue
                AccessibilityWindowInfo.TYPE_APPLICATION -> { app = w; break }
                AccessibilityWindowInfo.TYPE_SYSTEM -> {
                    // 알림창을 끌어내린 경우처럼 시스템 창이 화면 대부분을 덮음
                    w.getBoundsInScreen(r)
                    if (r.width().toLong() * r.height() > screenArea * 0.5f) covered = true
                }
                else -> {}
            }
        }
        val root = app?.root
        val pkg = root?.packageName?.toString()
        recycle(root)
        val isCam = pkg != null && pkg in prefs.cameraPkgs
        if (isCam && !covered && app != null) {
            camWindowId = app.id
            app.getBoundsInScreen(camBounds)
            camPkg = pkg
            if (!camActive) activate() else if (ov.refreshLayout()) main.postDelayed({ scanControls() }, 500)
            main.removeCallbacks(periodicRun)
            main.postDelayed(periodicRun, 1500)
        } else {
            deactivate()
        }
    }

    @Suppress("DEPRECATION")
    private fun recycle(n: AccessibilityNodeInfo?) {
        if (n != null && Build.VERSION.SDK_INT < 33) runCatching { n.recycle() }
    }

    private fun activate() {
        camActive = true
        notGoodFrames = 0
        exec.execute { analyzer?.reset() }
        ov.show(prefs.compOn, prefs.colorOn)
        orient.enable()
        // 대상 고르기를 누를 때 이미 자세 값이 자리 잡혀 있게 미리 켜 둔다 (회전 센서는 전력이 아주 적음)
        lock.startSensor()
        // 물체 이름 모델도 뒤에서 미리 불러 둔다 (처음 한 번 1초쯤)
        Recognizer.preload(this)
        updateWatcher()
        updateLoop()
        main.postDelayed({ scanControls() }, 400)
    }

    /** 카메라 버튼 위치를 훑어서 동그라미가 가리지 않게 (분석이 꺼져 있어도) */
    private fun scanControls() {
        if (!camActive) return
        val id = camWindowId
        val pkg = camPkg
        val sc = ov.screen()
        exec.execute {
            val root = windowRoot(id)
            locator.scanNodes(root, sc, pkg)
            recycle(root)
            val btns = locator.buttons
            main.post { if (camActive) ov.setButtons(btns) }
        }
    }

    private fun deactivate() {
        main.removeCallbacks(periodicRun)
        if (!camActive) return
        camActive = false
        ov.hide()
        orient.disable()
        stopLoop()
        // 카메라를 나가면 고른 대상도 잊는다
        picking = false
        cancelScan()
        lock.clear()
        lock.stopSensor()
        ov.setLocked(false)
        exec.execute { pickCtx = null }
        // 방금 찍은 사진이 늦게 저장될 수 있어 잠깐 더 지켜본다
        main.removeCallbacks(stopWatcherRun)
        main.postDelayed(stopWatcherRun, 15000)
    }

    // ---------------- 설정 변경 ----------------

    override fun onSharedPreferenceChanged(sp: SharedPreferences?, key: String?) {
        if (!connected) return
        when (key) {
            Prefs.K_COMP, Prefs.K_COLOR -> {
                if (camActive) ov.setModes(prefs.compOn, prefs.colorOn)
                if (!prefs.compOn) notGoodFrames = 0
                updateLoop()
                updateWatcher()
            }
            Prefs.K_STRENGTH -> ov.setStrength(prefs.strength)
            Prefs.K_PKGS -> checkForeground()
        }
    }

    override fun onToggleComp() { prefs.compOn = !prefs.compOn }
    override fun onToggleColor() {
        prefs.colorOn = !prefs.colorOn
        if (prefs.colorOn && !hasPhotoPermission()) ov.showToast(null, "사진 권한이 없어서 보정본 저장은 꺼져 있어요 · 앱에서 허용")
    }
    override fun onStrength(i: Int) { prefs.strength = i }

    override fun onOpenSettings() {
        runCatching {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    // ---------------- 대상 고르기 ----------------

    override fun onPickSubject() {
        L.d { "pick: start cam=$camActive picking=$picking" }
        if (!camActive || picking) return
        if (!prefs.compOn) prefs.compOn = true
        picking = true
        lock.startSensor()
        ov.guide.update(null)
        // 고른 것의 이름은 큰 모델로 (고르는 동안 뒤에서 불러 둔다)
        Recognizer.preloadBig(this)
        // 메뉴가 사라진 뒤 한 컷
        main.postDelayed({ grabForPick(0) }, 150)
    }

    private fun grabForPick(attempt: Int, waited: Int = 0) {
        L.d { "pick: grab #$attempt cam=$camActive picking=$picking win=$camWindowId sensor=${lock.ready}" }
        if (!camActive || !picking) return
        // 자세 센서가 자리 잡을 때까지 잠깐 기다린다 (멈춘 화면과 자세가 같은 순간이어야 함)
        if (!lock.ready && lock.hasSensor && waited < 700) {
            main.postDelayed({ grabForPick(attempt, waited + 100) }, 100)
            return
        }
        val id = camWindowId
        val bounds = Rect(camBounds)
        val rot = orient.contentRotation()
        val disp = orient.displayRotation()
        val tNs = SystemClock.elapsedRealtimeNanos()
        grabber.grab(id, bounds) { frame, err ->
            if (frame == null) {
                L.d { "pick: grab failed err=$err" }
                main.post {
                    if (attempt < 4) main.postDelayed({ grabForPick(attempt + 1) }, if (err == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) 200L else 400L)
                    else { picking = false; ov.showToast(null, "카메라 화면을 가져오지 못했어요 · 다시 해 주세요") }
                }
                return@grab
            }
            try {
                val u = upright(frame, bounds, rot, null)
                if (u == null) {
                    L.d { "pick: no preview in ${frame.bmp.width}x${frame.bmp.height}" }
                    main.post { picking = false; ov.showToast(null, "카메라 화면을 찾지 못했어요") }
                    return@grab
                }
                val pf = u.pf
                val an = ensureAnalyzer()
                val info = an.pickInfo(u.bmp, u.masks)
                u.bmp.recycle()
                val R = FloatArray(9)
                val hasR = lock.rotationAt(tNs - PREVIEW_LAG_NS, R)
                val geo = SubjectLock.ViewGeo(pf, rot, disp)
                pickCtx = PickCtx(info, geo, if (hasR) R else null)
                // 보여 줄 멈춘 화면 (절반 크기면 충분)
                val show = Bitmap.createScaledBitmap(frame.bmp, max(1, frame.bmp.width / 2), max(1, frame.bmp.height / 2), true)
                val dst = RectF(frame.originX.toFloat(), frame.originY.toFloat(),
                    (frame.originX + frame.bmp.width).toFloat(), (frame.originY + frame.bmp.height).toFloat())
                L.d { "pick: ready faces=${info.det.faces.size} objs=${info.det.objects.size} gyro=$hasR preview=$pf rot=$rot disp=$disp" }
                main.post {
                    if (!camActive || !picking) { L.d { "pick: dropped cam=$camActive picking=$picking" }; show.recycle(); return@post }
                    ov.showPicker(show, dst, pf, rot)
                    L.d { "pick: picker shown=${ov.pickerShown}" }
                }
            } catch (t: Throwable) {
                L.w("pick", t)
                main.post { picking = false }
            } finally {
                frame.bmp.recycle()
            }
        }
    }

    /** 캡처에서 미리보기만 잘라 똑바로 세운 분석 이미지 (긴 변 ≤ 720) + 분석에서 뺄 곳 (세운 이미지 기준) */
    private class Upright(val bmp: Bitmap, val pv: Rect, val pf: RectF, val masks: List<RectN>)

    /** exec 스레드. extra = 전체 화면 캡처일 때 가릴 우리 표시 (화면 좌표) */
    private fun upright(frame: FrameGrabber.Frame, bounds: Rect, rot: Int, extra: List<Rect>?): Upright? {
        val preview = locator.locate(frame, bounds)
        val crop = Rect(preview)
        crop.offset(-frame.originX, -frame.originY)
        if (!crop.intersect(0, 0, frame.bmp.width, frame.bmp.height) || crop.width() < 64 || crop.height() < 64) return null
        val pv = Rect(crop).apply { offset(frame.originX, frame.originY) }
        val pf = RectF(pv)
        // 많이 줄여야 하면 먼저 반씩 (2×2 평균) 줄인다: 쌍선형으로 한 번에 줄이면 계단 무늬가 생겨
        // 흐린 화면도 또렷해 보이고 (초점 판별) 물체 모습도 거칠어진다
        var src = frame.bmp
        var cx = crop.left
        var cy = crop.top
        var cw = crop.width()
        var ch = crop.height()
        var half: Bitmap? = null
        while (max(cw, ch) >= 2 * 720) {
            val hb = Bitmap.createBitmap(src, cx, cy, cw, ch, Matrix().apply { setScale(0.5f, 0.5f) }, true)
            half?.recycle()
            half = hb
            src = hb
            cx = 0; cy = 0; cw = hb.width; ch = hb.height
        }
        val s = min(1f, 720f / max(cw, ch))
        val m = Matrix().apply { postScale(s, s); postRotate(rot.toFloat()) }
        val up = Bitmap.createBitmap(src, cx, cy, cw, ch, m, true)
        if (half != null && half !== up) half.recycle()
        val masks = ArrayList<RectN>()
        fun addMask(r: Rect) {
            val n = r.toNorm(pf)
            if (n.r <= 0f || n.b <= 0f || n.l >= 1f || n.t >= 1f) return
            masks.add(n.clip01().rotateCw(rot))
        }
        for (r in locator.controls) addMask(r)
        if (frame.wholeScreen && extra != null) for (r in extra) addMask(r)
        return Upright(up, pv, pf, masks)
    }

    private fun ensureAnalyzer(): SceneAnalyzer =
        analyzer ?: SceneAnalyzer(Detectors().also { detectors = it }).also { analyzer = it }

    // ---------------- 둘러보기 ----------------

    /** 메뉴의 "대상 고르기" */
    override fun onSubjectMenu() {
        L.d { "scan: menu cam=$camActive picking=$picking scanning=$scanning locked=${lock.active}" }
        if (!camActive || picking) return
        if (scanning) return
        // 고정된 대상이 있으면 결과 목록 (다른 것 고르기 · 해제 · 다시 둘러보기)
        if (lock.active) { showScanList(); return }
        // 회전 센서가 없으면 방향을 기억할 수 없어서 바로 동그라미로 고르기
        if (!lock.hasSensor) { onPickSubject(); return }
        startScan()
    }

    private fun startScan() {
        if (!camActive) return
        if (!prefs.compOn) prefs.compOn = true
        lock.clear()
        ov.setLocked(false)
        scanGen++
        scanning = true
        scanBusy = false
        scanStartAt = SystemClock.uptimeMillis()
        scanKeys.clear()
        scanFrusta.clear()
        scanGeo = null
        scanTags = emptyList()
        lock.startSensor()
        lock.watch = true
        ov.guide.update(null)
        ov.guide.setScan(true)
        exec.execute { scan.reset() }
        // 찾은 것의 이름은 큰 모델이 다시 본다 — 둘러보는 동안 뒤에서 불러 둔다 (몇 초)
        Recognizer.preloadBig(this)
        ov.showScan()
        main.removeCallbacks(scanTickRun)
        main.postDelayed(scanTickRun, 300)
    }

    private val scanTickRun = Runnable { scanTick() }

    /** 메인 스레드, 0.12초마다: 레이더를 돌리고, 아직 안 본 방향이고 폰이 천천히 돌 때 한 컷 */
    private fun scanTick() {
        if (!scanning || !camActive) return
        main.postDelayed(scanTickRun, SCAN_TICK_MS)
        val R = FloatArray(9)
        val have = lock.rotationAt(SystemClock.elapsedRealtimeNanos() - PREVIEW_LAG_NS, R)
        val speed = if (have) lock.angularSpeed() else 0f
        val rot = orient.contentRotation()
        val disp = orient.displayRotation()
        ov.scanSpeed(speed > SCAN_FAST)
        if (SystemClock.uptimeMillis() - scanStartAt > SCAN_MAX_MS || scanKeys.size >= SCAN_MAX_KEYS) { finishScan(); return }
        pokeBig()
        if (scanBusy || !have || speed > SCAN_GRAB_SPEED) return
        val near = scanKeys.minOfOrNull { Cam.angleDeg(it, R) } ?: Float.MAX_VALUE
        if (near < SCAN_KEY_DEG) return
        grabScanKey(rot, disp)
    }

    private fun grabScanKey(rot: Int, disp: Int) {
        scanBusy = true
        val gen = scanGen
        val id = camWindowId
        val bounds = Rect(camBounds)
        val extra = ov.maskRects()
        val tNs = SystemClock.elapsedRealtimeNanos()
        grabber.grab(id, bounds) { frame, err ->
            if (frame == null) {
                main.postDelayed({ if (gen == scanGen) scanBusy = false }, if (err == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) 150L else 400L)
                return@grab
            }
            var prog: SceneScan.Progress? = null
            var keyR: FloatArray? = null
            var keyFr: FloatArray? = null
            var keyGeo: SubjectLock.ViewGeo? = null
            try {
                if (gen == scanGen && scanning) {
                    val up = upright(frame, bounds, rot, extra)
                    if (up != null) {
                        try {
                            if (frame.wholeScreen || !isBlack(up.bmp)) {
                                val an = ensureAnalyzer()
                                val info = an.scanInfo(up.bmp, up.masks)
                                val R = FloatArray(9)
                                val d = detectors
                                if (lock.rotationAt(tNs - PREVIEW_LAG_NS, R) && gen == scanGen) {
                                    val geo = SubjectLock.ViewGeo(up.pf, rot, disp)
                                    prog = scan.addKey(info, geo, R) { boxes ->
                                        if (d != null) Namer.names(d, info.img, boxes) else boxes.map { Namer.NONE }
                                    }
                                    pumpBig(gen)
                                    keyR = R
                                    keyFr = SceneScan.frustum(geo, R)
                                    keyGeo = geo
                                }
                            }
                        } finally {
                            up.bmp.recycle()
                        }
                    }
                }
            } catch (t: Throwable) {
                L.w("scan: key", t)
            } finally {
                frame.bmp.recycle()
            }
            val p = prog
            val r = keyR
            val fr = keyFr
            val kg = keyGeo
            main.post {
                if (gen != scanGen) return@post
                scanBusy = false
                if (!scanning) return@post
                if (r != null) scanKeys.add(r)
                if (fr != null && kg != null) {
                    scanFrusta.add(fr)
                    scanGeo = kg
                }
                if (p != null) {
                    scanTags = p.tags
                    ov.scanProgress(p.pct, p.names)
                    // 반 바퀴 다 봤으면 알아서 정리
                    if (p.done && p.keys >= SCAN_MIN_KEYS) finishScan()
                }
                ov.guide.postInvalidateOnAnimation()
            }
        }
    }

    // ---------------- 큰 모델로 이름 다시 보기 (exec 스레드) ----------------

    /** 큰 모델이 보고 있는 것 (한 번에 하나) — 메인 스레드도 쉬는지 본다 */
    @Volatile private var bigJob: Future<*>? = null
    /** 메인 스레드: 마지막으로 큰 모델을 깨운 때 */
    private var bigPokeAt = 0L

    /**
     * 메인 스레드 (둘러보기 틱): 새 컷이 와야만 큰 모델에 일을 맡기면, 큰 모델이 늦게 올라온 뒤 폰을
     * 멈추고 있을 때 이름표가 작은 모델 것 그대로 남는다 → 큰 모델이 쉬고 있으면 가끔 깨운다
     */
    private fun pokeBig() {
        val now = SystemClock.uptimeMillis()
        if (now - bigPokeAt < BIG_POKE_MS || bigJob?.isDone == false || Recognizer.bigReady == null) return
        bigPokeAt = now
        val gen = scanGen
        exec.execute { if (gen == scanGen) pumpBig(gen) }
    }
    /** 큰 모델의 답 — bigExec 가 넣고 exec 가 꺼낸다 */
    private val bigDone = ConcurrentLinkedQueue<Pair<SceneScan.BigAsk, Namer.Naming?>>()

    /** 둘러보는 동안: 큰 모델이 쉬고 있으면 다음 것을 맡긴다 (점수 높은 것부터) */
    private fun pumpBig(gen: Int) {
        drainBig(gen)
        if (bigJob?.isDone == false || gen != scanGen || !scanning) return
        val r = Recognizer.bigReady ?: return
        val ask = scan.nextBigAsk(r) ?: return
        bigJob = bigExec.submit {
            val n = try {
                Namer.fromGuess(r.classifyCrop(ask.crop))
            } catch (t: Throwable) {
                L.w("scan: big", t)
                null
            }
            bigDone.add(ask to n)
            exec.execute { if (gen == scanGen) pumpBig(gen) }
        }
    }

    /** 온 답을 반영하고, 이름이 바뀌었으면 화면의 이름표 · 목록도 바꾼다 */
    private fun drainBig(gen: Int) {
        var changed = false
        while (true) {
            val (a, n) = bigDone.poll() ?: break
            if (gen == scanGen && scan.bigAnswer(a, n)) {
                changed = true
                L.d { "scan: big #${a.thing.id} → ${a.thing.name}${if (a.thing.isBg) " (배경)" else ""} ${n?.labels ?: ""}" }
            }
        }
        if (changed && scanning) {
            val p = scan.progress()
            main.post {
                if (gen != scanGen || !scanning) return@post
                scanTags = p.tags
                ov.scanProgress(p.pct, p.names)
            }
        }
    }

    /** 큰 모델은 한동안 안 쓰면 내려놓는다 (메모리 ~0.5GB) */
    private fun scheduleBigRelease() = Recognizer.releaseBigLater()

    private fun finishScan() {
        if (!scanning) return
        scanning = false
        lock.watch = false
        ov.guide.setScan(false)
        main.removeCallbacks(scanTickRun)
        val gen = scanGen
        ov.scanBusy("찾은 것 정리 중…")
        exec.execute {
            // 찍을 만한 것 중 큰 모델이 아직 안 본 것을 마저 본다 (모델을 불러 오는 중이면 기다림)
            try {
                val big = Recognizer.big(this)
                if (big != null && gen == scanGen) {
                    main.post { if (gen == scanGen) ov.scanBusy("이름 확인 중…") }
                    runCatching { bigJob?.get(BIG_JOB_WAIT_MS, TimeUnit.MILLISECONDS) }
                    drainBig(gen)
                    scan.finishBig(big, SystemClock.uptimeMillis() + BIG_FINISH_MS)
                }
            } catch (t: Throwable) {
                L.w("scan: big finish", t)
            }
            scheduleBigRelease()
            val an = analyzer
            val picks = try {
                scan.finish { info, sub -> an?.frameOnce(info, sub) }
            } catch (t: Throwable) {
                L.w("scan: finish", t)
                emptyList()
            }
            main.post {
                if (gen != scanGen || !camActive) return@post
                ov.showScanResults(picks.map { ScanView.Item(it.id, it.name, it.dir, it.thumb, it.advice) }, lock.lockedName)
            }
        }
    }

    /** 지난 둘러보기 결과 목록 다시 보기 */
    private fun showScanList() {
        val gen = scanGen
        exec.execute {
            val picks = scan.lastPicks
            main.post {
                if (gen != scanGen || !camActive || scanning) return@post
                ov.showScanResults(picks.map { ScanView.Item(it.id, it.name, it.dir, it.thumb, it.advice) }, lock.lockedName)
            }
        }
    }

    private fun cancelScan() {
        scanning = false
        scanBusy = false
        scanGen++
        main.removeCallbacks(scanTickRun)
        scheduleBigRelease()
        if (::lock.isInitialized) lock.watch = false
        if (::ov.isInitialized) {
            ov.guide.setScan(false)
            ov.hideScan()
        }
    }

    /**
     * 둘러보는 동안 GuideView 가 매 순간 부른다 (메인 스레드): 이미 본 곳 (컷마다 본 범위를 지금 자세로 비춘 것) 을
     * 초록으로 덮고, 찾은 것은 그 자리에 이름표. 자세는 미리보기가 늦게 보이는 만큼 앞선 것을 쓴다.
     */
    private fun scanCover(): GuideView.ScanCover? {
        // 전체 화면 캡처로 바뀌었으면 초록이 분석 이미지에 섞이므로 그리지 않는다
        if (!scanning || !grabber.windowCapture) return null
        val g = scanGeo ?: return null
        val disp = orient.displayRotation()
        if (disp != g.disp) return null
        val R = FloatArray(9)
        if (!lock.rotationAt(SystemClock.elapsedRealtimeNanos() - PREVIEW_LAG_NS, R)) return null
        val p = g.p
        val f = SceneScan.focalOf(g)
        val cx = p.centerX()
        val cy = p.centerY()
        val polys = scanFrusta.mapNotNull { SceneScan.coverPoly(it, R, f, disp, cx, cy) }
        val o = FloatArray(2)
        val mg = 14f * resources.displayMetrics.density
        val tags = ArrayList<Pair<PointF, String>>()
        for (t in scanTags) {
            if (!SceneScan.toScreen(t.dir, R, f, disp, cx, cy, o)) continue
            if (o[0] < p.left + mg || o[0] > p.right - mg || o[1] < p.top + mg || o[1] > p.bottom - mg) continue
            tags.add(PointF(o[0], o[1]) to t.name)
        }
        return GuideView.ScanCover(RectF(p), polys, tags, orient.contentRotation())
    }

    override fun onScanFinish() = finishScan()

    override fun onScanCancel() {
        L.d { "scan: cancel" }
        cancelScan()
    }

    override fun onScanManual() {
        cancelScan()
        onPickSubject()
    }

    override fun onScanAgain() {
        cancelScan()
        startScan()
    }

    override fun onScanClose() {
        ov.hideScan()
    }

    override fun onScanClear() {
        lock.clear()
        ov.setLocked(false)
        ov.guide.update(null)
        ov.hideScan()
    }

    override fun onScanChoose(id: Int) {
        if (!camActive) return
        val gen = scanGen
        exec.execute {
            val t = scan.thing(id)
            var ok = false
            var name: String? = null
            var dir: FloatArray? = null
            val info = t?.best?.key?.info
            if (t != null && info != null) {
                val s = t.best
                val k = s.key
                val faces = info.det.faces.filter { it.conf >= 0.45f }.map { it.box }
                val food = t.cls == SubjectClass.FOOD || info.scene == SceneType.FOOD
                ok = lock.begin(info.img, s.box, k.geo, k.R, faces, s.yaw, food, t.cls, if (t.cls == SubjectClass.PERSON) null else t.name)
                if (ok) t.comp?.let { lock.setTarget(it, k.geo) }
                name = scan.lastPicks.firstOrNull { it.id == id }?.name ?: t.name
                dir = t.dir
            }
            L.d { "scan: choose #$id ok=$ok name=$name" }
            val ok2 = ok
            main.post {
                if (gen != scanGen || !camActive) return@post
                ov.hideScan()
                ov.setLocked(lock.active)
                if (!ok2) { ov.showToast(null, "고르지 못했어요 · 다시 둘러봐 주세요"); return@post }
                // 지금 화면 밖이면 화살표를 따라가라고
                val R = FloatArray(9)
                val d = dir
                val away = d != null && lock.rotationAt(SystemClock.elapsedRealtimeNanos() - PREVIEW_LAG_NS, R) &&
                    SceneScan.angle(floatArrayOf(-R[2], -R[5], -R[8]), d) > 25f
                ov.showToast(null, if (away) "대상: $name · 화살표를 따라 카메라를 돌리세요" else "대상: $name · 흰 박스에 맞춰 찍으세요")
            }
        }
    }

    /** 대상 (조금 넓혀서) 이 흐린가 (exec 스레드). 판단할 수 없으면 false */
    private fun isBlurry(img: Img, sub: Subject?, masks: List<RectN>): Boolean {
        val b = sub?.box ?: return false
        val e = 0.08f
        val box = RectN(b.l - e * b.w, b.t - e * b.h, b.r + e * b.w, b.b + e * b.h).clip01()
        val r = Sharpness.measure(img, box, masks) ?: return false
        val now = SystemClock.uptimeMillis()
        if (r.blurry || now - lastBlurLog > 3000) {
            lastBlurLog = now
            L.d { "blur: $r box=$box" }
        }
        return r.blurry
    }

    /**
     * 바닥이나 천장을 똑바로 보고 있을 때 (폰을 책상에 눕혀 둔 채 등): 위에서 내려다보며 찍는 게 자연스러운 것
     * (음식·문서·꽃·반려동물·사람) 이나 올려다보며 찍는 것 (하늘·풍경·건물·꽃) 이 아니면 아직 "구도 좋아요" 가 아니다.
     */
    private fun facingIssue(p: SubjectLock.Pose?, scene: SceneType, sub: Subject?): String? {
        val f = p?.facing ?: return null
        if (f == 0) return null
        val k = sub?.kind
        if (k == SubjectKind.FACE || k == SubjectKind.GROUP || k == SubjectKind.FOOD) return null
        val c = sub?.cls
        return if (f < 0) {
            if (scene in TOP_DOWN_OK || c == SubjectClass.FOOD || c == SubjectClass.ANIMAL || c == SubjectClass.PLANT ||
                c == SubjectClass.PERSON) null
            else "아래를 똑바로 내려다보고 있어요 · 폰을 세워서 찍을 것을 담아 보세요"
        } else {
            if (scene in LOOK_UP_OK || c == SubjectClass.BUILDING || c == SubjectClass.PLANT) null
            else "위를 똑바로 올려다보고 있어요 · 폰을 세워서 찍을 것을 담아 보세요"
        }
    }

    // 자동 구도의 대상이 배경인지 (exec 스레드) — 같은 자리면 1.5초 동안 다시 보지 않는다
    private var bgBox: RectN? = null
    private var bgAt = 0L
    private var bgWas = false

    private fun subjectIsBackground(img: Img, sub: Subject?): Boolean {
        if (sub == null || sub.kind == SubjectKind.FACE || sub.kind == SubjectKind.GROUP) return false
        val r = Recognizer.ready ?: return false
        val now = SystemClock.uptimeMillis()
        val last = bgBox
        if (last != null && now - bgAt < 1500 && last.iou(sub.box) > 0.5f) return bgWas
        val g = try { r.classify(img, listOf(sub.box)).firstOrNull() } catch (t: Throwable) { null } ?: return false
        val n = Namer.fromGuess(g)
        bgBox = sub.box
        bgAt = now
        if (n.surface != bgWas) L.d { "comp: subject surface=${n.surface} ($g)" }
        bgWas = n.surface
        return bgWas
    }

    /** 결과 목록의 방향 문구 (메인 스레드) */
    private fun scanDirText(d: FloatArray): String? {
        val R = FloatArray(9)
        if (!lock.rotationAt(SystemClock.elapsedRealtimeNanos() - PREVIEW_LAG_NS, R)) return null
        return SceneScan.relText(R, orient.contentRotation(), orient.displayRotation(), d)
    }

    override fun onPickDone(points: List<PointF>, tap: Boolean) {
        L.d { "pick: done n=${points.size} tap=$tap" }
        exec.execute {
            val ctx = pickCtx
            var shown: RectF? = null
            var ok = false
            if (ctx != null) {
                val box = PickRefine.refine(points, tap, ctx.info, ctx.geo)
                if (box != null) {
                    val faces = ctx.info.det.faces.filter { it.conf >= 0.45f }
                    val inFaces = faces.filter { box.inter(it.box) > 0.5f * it.box.area }
                    val yaw = inFaces.maxByOrNull { it.box.h }?.yaw ?: 0f
                    val n = if (inFaces.isNotEmpty()) Namer.Naming(SubjectClass.PERSON, null, 1f) else subjectWhat(ctx.info.img, box)
                    whatName = n.label
                    ok = lock.begin(ctx.info.img, box, ctx.geo, ctx.R, faces.map { it.box }, yaw, ctx.info.scene == SceneType.FOOD, n.cls, n.name)
                    if (ok) {
                        shown = lock.boxToScreen(box, ctx.geo)
                        // 구도는 지금 한 번만 정해서 대상 기준으로 붙여 둔다 (화면마다 다시 계산하지 않음 → 박스가 한 곳에)
                        val sub = lock.subjectFor(box, ctx.info.img.w.toFloat() / ctx.info.img.h)
                        val an = analyzer
                        if (sub != null && an != null) {
                            runCatching { an.frameOnce(ctx.info, sub) }
                                .onSuccess { lock.setTarget(it, ctx.geo) }
                                .onFailure { L.w("pick: framing", it) }
                        }
                    }
                }
            }
            pickCtx = null
            L.d { "pick: result ok=$ok shown=$shown ctx=${ctx != null}" }
            val ok2 = ok
            val r = shown
            main.post {
                picking = false
                ov.pickerResult(r)
                ov.setLocked(lock.active)
                val nm = whatName
                if (ok2) main.postDelayed({
                    if (camActive) ov.showToast(null, if (nm != null) "대상: $nm · 흰 박스에 맞춰 찍으세요" else "대상을 기억했어요 · 흰 박스에 맞춰 찍으세요")
                }, 650)
            }
        }
    }

    @Volatile private var whatName: String? = null

    /** exec 스레드: 고른 부분만 잘라 무엇인지 본다 (사람·동물·음식 … + 한국어 이름) */
    private fun subjectWhat(img: kr.photocoach.core.Img, box: RectN): Namer.Naming {
        val d = detectors ?: return Namer.NONE
        return try {
            val n = Namer.nameBest(d, img, box, BIG_PICK_WAIT_MS)
            scheduleBigRelease()
            L.d { "pick: what=${n.cls} name=${n.label} labels=${n.labels}" }
            n
        } catch (t: Throwable) {
            L.w("pick: label", t)
            Namer.NONE
        }
    }

    override fun onPickCancel() {
        picking = false
        ov.hidePicker()
        scheduleBigRelease()
        exec.execute { pickCtx = null }
    }

    override fun onPickClear() {
        picking = false
        ov.hidePicker()
        scheduleBigRelease()
        lock.clear()
        ov.setLocked(false)
        ov.guide.update(null)
        exec.execute { pickCtx = null }
    }

    override fun onToastTap() {
        val uri = lastSaved ?: return
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/jpeg")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }
    }

    // ---------------- 촬영 사진 자동 보정 ----------------

    private fun hasPhotoPermission(): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE
        return checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
    }

    private fun updateWatcher() {
        if (camActive && prefs.colorOn && hasPhotoPermission()) {
            main.removeCallbacks(stopWatcherRun)
            val w = watcher ?: PhotoWatcher(this, main, { prefs.cameraPkgs }) { onShot(it) }.also { watcher = it }
            w.start()
        } else if (camActive) {
            watcher?.stop()
        }
    }

    private fun onShot(s: PhotoWatcher.Shot) {
        if (!prefs.colorOn || pendingShots >= 4) return
        pendingShots++
        val strength = prefs.strengthValue
        photoExec.execute {
            val p = processor ?: PhotoProcessor(this).also { processor = it }
            val r = p.process(s.uri, s.name, strength)
            main.post {
                pendingShots--
                if (r != null) {
                    prefs.savedCount = prefs.savedCount + 1
                    lastSaved = r.uri
                    ov.showToast(r.thumb, "보정본 저장됨 · ${r.scene.ko} · ${r.summary}")
                }
            }
        }
    }

    // ---------------- 분석 반복 ----------------

    private fun updateLoop() {
        if (camActive && (prefs.compOn || prefs.colorOn)) startLoop() else stopLoop()
    }

    private fun startLoop() {
        if (looping) return
        looping = true
        val tok = ++loopToken
        main.post { requestFrame(tok) }
    }

    private fun stopLoop() {
        looping = false
        loopToken++
        if (::ov.isInitialized) ov.guide.update(null)
    }

    private fun requestFrame(tok: Int) {
        if (tok != loopToken || !looping || !camActive || !connected) return
        if (picking || scanning || ov.pickerShown || ov.scanShown) { main.postDelayed({ requestFrame(tok) }, 300); return }
        val t0 = SystemClock.uptimeMillis()
        val scan = t0 - lastNodeScan > 1200
        if (scan) lastNodeScan = t0
        val snap = Snap(
            tok, camWindowId, Rect(camBounds), camPkg, orient.contentRotation(),
            prefs.compOn, prefs.colorOn, prefs.strengthValue, prefs.grid,
            ov.maskRects(), scan, ov.screen(),
            SystemClock.elapsedRealtimeNanos(), orient.displayRotation(),
        )
        grabber.grab(snap.windowId, snap.bounds) { frame, err ->
            var next = if (snap.comp) 420L else 1400L
            if (frame == null) {
                next = when (err) {
                    ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> 200L
                    ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> { postNotice(tok, snap, "이 화면은 보안 때문에 분석할 수 없어요"); 1500L }
                    else -> 800L
                }
            } else {
                try {
                    process(frame, snap)
                } catch (t: Throwable) {
                    L.w("analyze", t)
                } finally {
                    frame.bmp.recycle()
                }
            }
            val wait = (next - (SystemClock.uptimeMillis() - t0)).coerceAtLeast(40L)
            main.postDelayed({ requestFrame(tok) }, wait)
        }
    }

    private fun postNotice(tok: Int, snap: Snap, text: String) {
        main.post {
            if (tok != loopToken || !snap.comp) return@post
            ov.guide.update(GuideView.State(RectF(snap.bounds), null, false, "", "", snap.rot, false, false, null, 0f, text))
        }
    }

    /** exec 스레드 */
    private fun process(frame: FrameGrabber.Frame, snap: Snap) {
        // 찍는 사이에 카메라를 나갔으면 보지 않고 버린다
        if (snap.token != loopToken) return
        if (snap.scanNodes) {
            val root = windowRoot(snap.windowId)
            locator.scanNodes(root, snap.screen, snap.pkg)
            recycle(root)
            val btns = locator.buttons
            main.post { if (camActive) ov.setButtons(btns) }
        }
        // 돌리는 도중에 찍힌 화면 (가로/세로가 안 맞음) 은 버린다
        val expect = if (frame.wholeScreen) snap.screen else snap.bounds
        if (expect.width() > 0 && expect.height() > 0 && (frame.bmp.width > frame.bmp.height) != (expect.width() > expect.height())) return
        val rot = snap.rot
        val u = upright(frame, snap.bounds, rot, snap.masks) ?: return
        val pv = u.pv
        val pf = u.pf
        val up = u.bmp

        // 창 캡처가 까맣게만 나오면 (기기에 따라) 전체 화면 캡처로 바꾼다
        if (!frame.wholeScreen) {
            if (isBlack(up)) {
                if (++blackFrames >= 3) { grabber.windowCapture = false; L.d { "window capture black → whole screen" } }
                up.recycle()
                return
            }
            blackFrames = 0
        }

        val masks = u.masks

        val an = ensureAnalyzer()
        val t0 = SystemClock.uptimeMillis()
        val lockOn = lock.active && snap.comp
        val geo = SubjectLock.ViewGeo(pf, rot, snap.disp)
        val tShown = snap.tNs - PREVIEW_LAG_NS
        val res = an.analyze(up, masks, snap.comp, snap.color, snap.strength, live = true, lutSize = 17, thumbSide = if (snap.color) 150 else 0,
            lockFn = if (lockOn) { img, dets -> lock.trackFrame(img, dets, geo, tShown) } else null)
        val aspect = up.width.toFloat() / up.height
        if (t0 - lastLog > 3000) {
            lastLog = t0
            L.d { "frame ${frame.bmp.width}x${frame.bmp.height} whole=${frame.wholeScreen} preview=$pv rot=$rot " +
                "scene=${res.scene} faces=${res.det.faces.size} objs=${res.det.objects.size} hint=${res.comp?.hint} " +
                "hz=${res.horizon} ${SystemClock.uptimeMillis() - t0}ms" }
        }
        up.recycle()

        var state: GuideView.State? = null
        var becameGood = false
        val comp = res.comp
        var line: Pair<PointF, PointF>? = null
        var tilt = 0f
        val hz = res.horizon
        // 수평선은 풍경류에서만 (실내에서는 책상 모서리 등을 수평선으로 착각)
        if (hz != null && res.scene in HORIZON_SCENES && hz.strength >= 2.4f && abs(hz.angleDeg) <= 10f) {
            tilt = hz.angleDeg
            val slope = tan(Math.toRadians(hz.angleDeg.toDouble())).toFloat() * aspect
            val p1 = rotPointCw(0f, hz.y - 0.5f * slope, (360 - rot) % 360)
            val p2 = rotPointCw(1f, hz.y + 0.5f * slope, (360 - rot) % 360)
            line = PointF(pf.left + p1.first * pf.width(), pf.top + p1.second * pf.height()) to
                PointF(pf.left + p2.first * pf.width(), pf.top + p2.second * pf.height())
        }
        if (lockOn) {
            // 고른 대상: 구도는 고를 때 한 번 정해 두었고, 박스·문구·"구도 좋아요"는 lock 이 자세로 매 순간 계산
            state = GuideView.State(pf, null, false, "", "", rot, !frame.wholeScreen, snap.grid, line, tilt, lock = true, disp = snap.disp)
            poseGood = false
        } else if (comp != null) {
            val back = comp.box.rotateCw((360 - rot) % 360)
            var target: RectF? = back.toScreen(pf)
            var reason = comp.reason
            if (frame.wholeScreen && abs(tilt) >= 2f) {
                val t = (if (tilt > 0) "↻ " else "↺ ") + "수평 %.0f°".format(abs(tilt))
                reason = if (reason.isEmpty()) t else "$reason · $t"
            }
            // 구도가 좋아도 폰이 기울었거나 움직이는 중이면 아직 "구도 좋아요" 라고 하지 않는다
            var keep = comp.keep
            var msg = comp.message
            if (keep && comp.hint == Hint.NONE) {
                // 대상도 수평선도 없음 (빈 벽·천장·바닥 …) → 초록 모서리("좋아요")를 그리지 않고 진동도 안 한다
                keep = false
                target = null
                msg = "찍을 대상이 안 보여요"
                if (reason.isEmpty()) reason = "대상 고르기로 주변에서 찾아볼 수 있어요"
            } else if (comp.hint != Hint.NONE && subjectIsBackground(res.img, comp.subject)) {
                // 대상이라고 잡은 곳이 벽·바닥·천장·문 같은 배경이면 "구도 좋아요" 도, 거기에 맞춘 박스도 소용없다
                keep = false
                target = null
                msg = "찍을 대상이 안 보여요"
                reason = "벽·바닥 같은 배경만 보여요 · 대상 고르기로 찾아볼 수 있어요"
            } else if (keep && comp.hint == Hint.GOOD) {
                val pose = lock.pose(tShown)
                val issue = SubjectLock.poseIssue(pose, poseGood) ?: facingIssue(pose, res.scene, comp.subject)
                if (issue != null) {
                    keep = false
                    msg = issue
                } else if (isBlurry(res.img, comp.subject, masks)) {
                    // 너무 가까이 댔거나 초점이 다른 데 맞아서 대상이 흐리면 "구도 좋아요" 라고 하지 않는다
                    // (박스는 지금 화면 그대로라 그리지 않음)
                    keep = false
                    target = null
                    msg = "초점이 안 맞았어요"
                    reason = "찍을 것을 눌러 초점을 맞추거나 조금 떨어져 보세요"
                }
            }
            poseGood = keep
            state = GuideView.State(pf, target, keep, msg, reason, rot, !frame.wholeScreen, snap.grid, line, tilt, disp = snap.disp)
            becameGood = keep
            if (comp.hint != lastHint) {
                L.d { "comp: $lastHint → ${comp.hint} gain=%.2f".format(comp.score - comp.currentScore) }
                lastHint = comp.hint
            }
        }
        val tok = snap.token
        main.post {
            if (tok != loopToken || !camActive || picking || scanning) return@post
            // 분석하는 사이 화면이 돌아갔으면 옛 좌표로 그리지 않는다
            if (snap.screen != ov.screen()) return@post
            ov.setPreviewBounds(pv.top, pv.bottom)
            if (state != null && prefs.compOn) {
                ov.guide.update(state)
                // 고른 대상 모드의 진동은 lock.onAligned 가 맡는다
                if (!state.lock) {
                    if (becameGood) {
                        if (notGoodFrames >= 2) vibrateTick()
                        notGoodFrames = 0
                    } else notGoodFrames++
                }
            }
            if (snap.color && prefs.colorOn) {
                val foot = if (hasPhotoPermission()) "찍으면 보정본이 사진코치 앨범에 저장돼요" else "사진 권한을 허용해야 보정본이 저장돼요"
                ov.showColor(res.scene.ko, res.scene.look, res.grade?.summary ?: "", res.before, res.after, foot)
            }
        }
    }

    private fun windowRoot(id: Int): AccessibilityNodeInfo? = try {
        windows.firstOrNull { it.id == id }?.root
    } catch (e: Exception) { null }

    private fun isBlack(b: Bitmap): Boolean {
        var maxY = 0
        val n = 15
        for (j in 0 until n) for (i in 0 until n) {
            val x = ((i + 0.5f) * b.width / n).toInt().coerceAtMost(b.width - 1)
            val y = ((j + 0.5f) * b.height / n).toInt().coerceAtMost(b.height - 1)
            val p = b.getPixel(x, y)
            val v = ((p shr 16) and 255) + ((p shr 8) and 255) + (p and 255)
            if (v > maxY) maxY = v
        }
        return maxY < 24
    }

    private fun vibrateTick() {
        if (!prefs.vibrate) return
        val now = SystemClock.uptimeMillis()
        if (now - lastVibe < 2500) return
        lastVibe = now
        runCatching {
            val v = getSystemService(Vibrator::class.java)
            v?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
        }
    }

    companion object {
        const val TAG = "PhotoCoach"
        /** 카메라 미리보기가 실제보다 늦게 보이는 정도 (자세와 화면 맞추기) */
        const val PREVIEW_LAG_NS = 70_000_000L
        /** 둘러보기: 확인 간격, 이만큼(도) 돌면 새 컷, 이보다 빠르면(도/초) 안 찍음 / "천천히" 알림, 최대 컷 수·시간 */
        const val SCAN_TICK_MS = 120L
        const val SCAN_KEY_DEG = 20f
        const val SCAN_GRAB_SPEED = 40f
        const val SCAN_FAST = 70f
        const val SCAN_MAX_KEYS = 24
        const val SCAN_MIN_KEYS = 5
        const val SCAN_MAX_MS = 60_000L
        /** 큰 모델: 끝낼 때 돌고 있던 것을 기다리는 한도, 남은 것을 마저 보는 한도 */
        const val BIG_JOB_WAIT_MS = 6_000L
        const val BIG_FINISH_MS = 10_000L
        /** 둘러보는 동안 쉬고 있는 큰 모델을 깨우는 간격 */
        const val BIG_POKE_MS = 500L
        /** 직접 고르기: 큰 모델을 불러 오는 중이면 이만큼 기다린다 */
        const val BIG_PICK_WAIT_MS = 5_000L
        val HORIZON_SCENES = setOf(SceneType.LANDSCAPE, SceneType.SUNSET, SceneType.BEACH, SceneType.SNOW, SceneType.NIGHT)
        /** 위에서 똑바로 내려다보며 찍어도 되는 장면 / 올려다보며 찍어도 되는 장면 */
        val TOP_DOWN_OK = setOf(SceneType.FOOD, SceneType.DOCUMENT, SceneType.FLOWER, SceneType.PET, SceneType.PORTRAIT, SceneType.GROUP)
        val LOOK_UP_OK = setOf(SceneType.LANDSCAPE, SceneType.SUNSET, SceneType.NIGHT, SceneType.CITY, SceneType.FLOWER,
            SceneType.SNOW, SceneType.BEACH)
        /** 화면(MainActivity)에서 상태 표시용 */
        @Volatile var running = false
            private set
    }
}

/** 기기를 어느 방향으로 들고 있는지 (카메라 앱 화면은 세로로 고정이라 직접 센서로 본다) */
class OrientationTracker(ctx: Context) {
    private val dm = ctx.getSystemService(DisplayManager::class.java)
    @Volatile private var orient = 0
    private val listener = object : OrientationEventListener(ctx, SensorManager.SENSOR_DELAY_UI) {
        override fun onOrientationChanged(o: Int) {
            if (o == ORIENTATION_UNKNOWN) return
            val cand = ((o + 45) / 90 % 4) * 90
            if (cand != orient) {
                val d = abs(o - cand).let { min(it, 360 - it) }
                if (d <= 32) orient = cand   // 경계(45°) 근처에서 왔다갔다 하지 않게
            }
        }
    }

    fun enable() { if (listener.canDetectOrientation()) listener.enable() }
    fun disable() = listener.disable()

    /** 화면 회전 (0..3) */
    fun displayRotation(): Int = runCatching { dm.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: 0 }.getOrDefault(0)

    /** 분석 이미지를 똑바로 세우려면 시계방향으로 몇 도 돌려야 하나 */
    fun contentRotation(): Int {
        val disp = runCatching { dm.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: 0 }.getOrDefault(0)
        return (orient + disp * 90) % 360
    }
}
