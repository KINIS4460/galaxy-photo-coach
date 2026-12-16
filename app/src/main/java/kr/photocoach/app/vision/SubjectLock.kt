package kr.photocoach.app.vision

import android.content.Context
import android.graphics.PointF
import android.graphics.RectF
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kr.photocoach.core.Cam
import kr.photocoach.core.CompositionResult
import kr.photocoach.core.Detections
import kr.photocoach.core.Hint
import kr.photocoach.core.Img
import kr.photocoach.core.RectN
import kr.photocoach.core.Subject
import kr.photocoach.core.SubjectClass
import kr.photocoach.core.SubjectKind
import kr.photocoach.core.TemplateTracker
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 사용자가 고른 대상 기억하기.
 * 3D 스캔 대신 폰 자세(회전 센서)로 대상이 "세상 어느 방향"에 있는지 기억하고,
 * 분석 화면이 올 때마다 대상 모습(템플릿)으로 위치를 바로잡는다.
 * → 카메라를 돌려도 박스가 대상에 붙어 있고, 화면 밖으로 나가면 방향 화살표.
 *
 * 구도(흰 박스)는 고를 때 한 번만 정해서 대상 기준으로 붙여 둔다. 화면마다 다시 계산하지 않으니 박스가 한 곳에 있고,
 * 확대하거나 다가가면 (대상이 커 보이면) 박스도 같은 비율로 커진다.
 * "구도 좋아요"는 화면이 그 박스에 맞고, 수평이 맞고, 폰이 멈춰 있을 때만.
 */
class SubjectLock(ctx: Context) : SensorEventListener {
    /** 화면 기하: 미리보기 영역(화면 좌표), 분석 이미지를 세우는 회전, 화면 회전(0..3) */
    class ViewGeo(val p: RectF, val rot: Int, val disp: Int)

    /** 세상에 붙은 사각형: 가운데 + 네 모서리의 세상 방향 */
    private class Anchor(val dirs: Array<FloatArray>)

    /** 새 위치로 바뀔 때 0.18초 동안 미끄러지듯 옮겨 가게 */
    private class Glide(val from: Anchor?, val to: Anchor, val t0: Long) {
        fun now(t: Long): Anchor {
            val f = from ?: return to
            val a = ((t - t0) / 180f).coerceIn(0f, 1f)
            if (a >= 1f) return to
            return Anchor(Array(5) { i ->
                val x = f.dirs[i][0] + (to.dirs[i][0] - f.dirs[i][0]) * a
                val y = f.dirs[i][1] + (to.dirs[i][1] - f.dirs[i][1]) * a
                val z = f.dirs[i][2] + (to.dirs[i][2] - f.dirs[i][2]) * a
                val n = sqrt(x * x + y * y + z * z).coerceAtLeast(1e-6f)
                floatArrayOf(x / n, y / n, z / n)
            })
        }
    }

    private fun glide(old: Glide?, to: Anchor): Glide {
        val t = SystemClock.uptimeMillis()
        val cur = old?.now(t)
        // 너무 멀리 뛰면 (다른 곳에서 다시 찾음) 바로 옮긴다
        val far = cur == null || cur.dirs[0][0] * to.dirs[0][0] + cur.dirs[0][1] * to.dirs[0][1] + cur.dirs[0][2] * to.dirs[0][2] < 0.985f
        return Glide(if (far) null else cur, to, t)
    }

    class Tracked(val subject: Subject?)

    /** 지금 그릴 것 (화면 좌표) */
    class Geom(
        val subject: RectF?,
        val frame: RectF?,
        /** 대상이 화면 밖이면: 화살표 위치와 방향(단위 벡터) */
        val arrowAt: PointF?,
        val arrowDir: PointF?,
        val uncertain: Boolean,
        val keep: Boolean,
        /** 안내 문구 (null 이면 문구 없음) */
        val message: String?,
        /** 문구 아래 작은 글씨 (null 이면 없음) */
        val reason: String? = null,
    )

    /** 폰 자세: 수평에서 기운 각도 (도, null = 바닥·천장을 보고 있어 수평이 없음) 와 도는 속도 (도/초) */
    /** facing: −1 = 바닥을 똑바로 내려다봄, +1 = 천장·하늘을 똑바로 올려다봄, 0 = 그 사이 (수평 roll 은 이때만 있음) */
    class Pose(val roll: Float?, val speed: Float, val facing: Int = 0)

    /**
     * 고를 때 정한 구도. 대상 기준 상대 위치라서 대상이 화면에서 움직이면 같이 움직이고,
     * 대상이 커 보이면 (확대·다가가기) 같은 비율로 커진다. 화면 좌표.
     */
    private class Target(
        /** 정할 때 대상 가운데와 대각선 길이 */
        val subC: PointF,
        val subD: Float,
        /** 정할 때 구도 박스 (그 화면 전체가 좋았으면 미리보기 전체) */
        val box: RectF,
        /** 박스에 아직 안 맞을 때 / 맞았을 때 작은 글씨 */
        val why: String,
        val name: String?,
    )

    private val sm = ctx.getSystemService(SensorManager::class.java)
    private val sensor: Sensor? = sm?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) ?: sm?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val main = Handler(Looper.getMainLooper())
    private var listening = false
    /** 센서를 켠 시각: 켠 직후 값은 아직 자리를 못 잡아서 버린다 */
    private var regAt = 0L

    /** 회전 센서가 올 때마다 (메인 스레드) — 박스 다시 그리기 (대상이 있거나 watch 일 때) */
    var onRotation: (() -> Unit)? = null
    /** 대상이 없어도 onRotation 을 부른다 (둘러보는 동안 본 곳을 다시 그리기) */
    @Volatile var watch = false
    /** 한동안 안 맞다가 박스에 맞았을 때 (메인 스레드) — 진동 */
    var onAligned: (() -> Unit)? = null

    // 자세 기록 (최근 1초쯤)
    private val N = 48
    private val times = LongArray(N)
    private val mats = Array(N) { FloatArray(9) }
    private var head = 0
    private var count = 0
    private val tmpR = FloatArray(9)

    // ---- 대상 상태 (lk 로 보호) ----
    private val lk = Any()
    @Volatile var active = false
        private set
    private var tracker: TemplateTracker? = null
    private var kind = SubjectKind.OBJECT
    /** 고른 영역 안에서 얼굴(들) 위치 (FACE/GROUP 일 때, 영역 기준 정규화) */
    private var faceRel: RectN? = null
    private var yaw = 0f
    /** 고른 대상이 무엇인지 (고를 때 한 번 본다) */
    private var cls = SubjectClass.UNKNOWN
    private var label: String? = null
    private var subj: Glide? = null
    private var target: Target? = null
    /** 지금 박스에 맞았나 (그리기 때 계산) / 마지막으로 안 맞게 된 때 / 직전 안내 종류 */
    private var aligned = false
    private var notAlignedSince = 0L
    private var lastHint: Hint? = null
    /** 회전 센서 없을 때: 마지막 측정 그대로 */
    private var lastBoxU: RectN? = null
    private var lastGeo: ViewGeo? = null
    private var misses = 0
    /** 자이로로는 화면 밖인 화면 수 (그동안 가끔 화면 전체에서 찾아 본다) */
    private var offFrames = 0
    /** 대상 크기가 커졌다(+)/작아졌다(−)는 측정이 몇 번 이어졌나 */
    private var sizeVotes = 0
    private var uncertain = false
    private var lastRefresh = 0L
    /** 화면 픽셀 초점거리 = zoomK × 기본값 */
    private var zoomK = 1f
    private val fEst = ArrayList<Float>()
    private var lastMeasR: FloatArray? = null
    private var lastMeasX = 0f
    private var lastMeasY = 0f
    private var lastMeasF0 = 0f
    private var lastMeasT = 0L

    val hasSensor get() = sensor != null

    // ---------------- 센서 ----------------

    fun startSensor() {
        if (listening || sensor == null) return
        synchronized(times) { count = 0 }
        regAt = SystemClock.elapsedRealtimeNanos()
        listening = sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME, main)
    }

    /** 자세 값을 쓸 수 있나 (센서를 켜고 자리 잡을 시간이 지났나) */
    val ready: Boolean get() = listening && synchronized(times) { count > 0 }

    fun stopSensor() {
        if (!listening) return
        sm.unregisterListener(this)
        listening = false
        synchronized(times) { count = 0 }
    }

    override fun onSensorChanged(e: SensorEvent) {
        if (SystemClock.elapsedRealtimeNanos() - regAt < WARMUP_NS) return
        runCatching { SensorManager.getRotationMatrixFromVector(tmpR, e.values) }.onFailure { return }
        synchronized(times) {
            head = (head + 1) % N
            times[head] = e.timestamp
            System.arraycopy(tmpR, 0, mats[head], 0, 9)
            if (count < N) count++
        }
        if (active || watch) onRotation?.invoke()
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    /** tNs (elapsedRealtimeNanos 기준) 때의 자세. 기록이 없으면 false */
    fun rotationAt(tNs: Long, out: FloatArray): Boolean = synchronized(times) {
        if (count == 0) return false
        var bi = head
        var bd = Long.MAX_VALUE
        for (k in 0 until count) {
            val i = (head - k + N) % N
            val d = abs(times[i] - tNs)
            if (d < bd) { bd = d; bi = i }
        }
        // 시간 기준이 다르면(드묾) 최신 값
        System.arraycopy(mats[if (bd > 800_000_000L) head else bi], 0, out, 0, 9)
        true
    }

    /** 최근 0.1초쯤 폰이 돈 속도 (도/초). 기록이 모자라면 0 */
    fun angularSpeed(): Float = synchronized(times) {
        if (count < 2) return 0f
        val t1 = times[head]
        for (k in 1 until count) {
            val i = (head - k + N) % N
            val dt = t1 - times[i]
            if (dt >= 90_000_000L) return if (dt > 400_000_000L) 0f else Cam.angleDeg(mats[i], mats[head]) / (dt / 1e9f)
        }
        0f
    }

    /** tNs 때의 폰 자세 (센서가 없으면 null) — 자동 구도에서도 "구도 좋아요" 전에 본다 */
    fun pose(tNs: Long): Pose? {
        val R = FloatArray(9)
        if (!rotationAt(tNs, R)) return null
        // 하늘 방향(R 셋째 행)이 화면에 거의 수직이면 카메라가 위나 아래를 똑바로 보고 있다. R[8] > 0 = 화면이 위 = 카메라는 아래
        val facing = if (hypot(R[6], R[7]) < 0.45f) (if (R[8] > 0f) -1 else 1) else 0
        return Pose(rollDev(R), angularSpeed(), facing)
    }

    /**
     * 가장 가까운 똑바로 선 방향(세로·가로)에서 기운 각도 (도). − = 시계 방향으로 기움 → 반시계로 돌려야.
     * 바닥이나 천장을 보고 있으면 (화면이 거의 수평) 수평이 없으니 null.
     */
    private fun rollDev(R: FloatArray): Float? {
        // 하늘 방향을 기기 좌표로 = R 의 셋째 행
        val ux = R[6]
        val uy = R[7]
        if (hypot(ux, uy) < 0.45f) return null
        val roll = Math.toDegrees(atan2(ux.toDouble(), uy.toDouble())).toFloat()
        return roll - 90f * Math.round(roll / 90f)
    }

    // ---------------- 기하 ----------------

    private fun f0(g: ViewGeo) = Cam.f0(max(g.p.width(), g.p.height()), min(g.p.width(), g.p.height()))
    private fun focal(g: ViewGeo) = zoomK * f0(g)

    /** 세운 이미지 정규화 점 → 화면 좌표 */
    private fun uToS(u: Float, v: Float, g: ViewGeo): PointF {
        val b = rotPointCw(u, v, (360 - g.rot) % 360)
        return PointF(g.p.left + b.first * g.p.width(), g.p.top + b.second * g.p.height())
    }

    /** 화면 좌표 → 세운 이미지 정규화 */
    private fun sToU(x: Float, y: Float, g: ViewGeo): Pair<Float, Float> =
        rotPointCw((x - g.p.left) / g.p.width(), (y - g.p.top) / g.p.height(), g.rot)

    fun boxToScreen(b: RectN, g: ViewGeo): RectF {
        val a = uToS(b.l, b.t, g)
        val c = uToS(b.r, b.b, g)
        return RectF(min(a.x, c.x), min(a.y, c.y), max(a.x, c.x), max(a.y, c.y))
    }

    fun screenToBox(r: RectF, g: ViewGeo): RectN {
        val a = sToU(r.left, r.top, g)
        val c = sToU(r.right, r.bottom, g)
        return RectN(min(a.first, c.first), min(a.second, c.second), max(a.first, c.first), max(a.second, c.second))
    }

    private fun anchorOf(b: RectN, g: ViewGeo, R: FloatArray): Anchor {
        val f = focal(g)
        val pts = arrayOf(b.cx to b.cy, b.l to b.t, b.r to b.t, b.r to b.b, b.l to b.b)
        val d = FloatArray(3)
        val dirs = Array(5) { i ->
            val s = uToS(pts[i].first, pts[i].second, g)
            Cam.ray(s.x - g.p.centerX(), s.y - g.p.centerY(), f, g.disp, d)
            FloatArray(3).also { Cam.mul(R, d, it) }
        }
        return Anchor(dirs)
    }

    /** 세상에 붙은 사각형 → 화면 사각형 (모서리가 카메라 뒤면 null) */
    private fun projectS(a: Anchor, R: FloatArray, g: ViewGeo): RectF? {
        val f = focal(g)
        val d = FloatArray(3)
        val o = FloatArray(2)
        var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
        for (i in 1..4) {
            Cam.mulT(R, a.dirs[i], d)
            if (!Cam.project(d, f, g.disp, o, 0.15f)) return null
            val x = g.p.centerX() + o[0]
            val y = g.p.centerY() + o[1]
            l = min(l, x); r = max(r, x); t = min(t, y); b = max(b, y)
        }
        return RectF(l, t, r, b)
    }

    private fun projectU(a: Anchor, R: FloatArray, g: ViewGeo): RectN? = projectS(a, R, g)?.let { screenToBox(it, g) }

    /** 세상에 붙은 사각형의 화면 대각선 길이 (두 대각선 평균 — 폰을 조금 기울여도 거의 안 변함). 카메라 뒤면 null */
    private fun diagOf(a: Anchor, R: FloatArray, g: ViewGeo): Float? {
        val f = focal(g)
        val d = FloatArray(3)
        val o = Array(4) { FloatArray(2) }
        for (i in 1..4) {
            Cam.mulT(R, a.dirs[i], d)
            if (!Cam.project(d, f, g.disp, o[i - 1], 0.15f)) return null
        }
        // 모서리 순서: 왼위, 오른위, 오른아래, 왼아래
        return (hypot(o[2][0] - o[0][0], o[2][1] - o[0][1]) + hypot(o[3][0] - o[1][0], o[3][1] - o[1][1])) / 2f
    }

    // ---------------- 고르기 / 해제 ----------------

    /**
     * exec 스레드. box = 세운 분석 이미지 기준 정규화. R = 그 화면을 찍을 때 자세 (없으면 null).
     * faces = 그 화면의 얼굴들 (정규화)
     */
    fun begin(img: Img, box: RectN, g: ViewGeo, R: FloatArray?, faces: List<RectN>, faceYaw: Float, food: Boolean,
              what: SubjectClass = SubjectClass.UNKNOWN, name: String? = null): Boolean {
        val tr = TemplateTracker.create(img, box)
        if (tr == null) Log.i(Detectors.TAG, "subject: flat template, gyro only")
        val sh = shapeOf(box, faces, food)
        val k = sh.kind
        val rel = sh.faceRel
        if (tr == null && R == null) return false
        synchronized(lk) {
            tracker = tr
            kind = k
            faceRel = rel
            yaw = faceYaw
            cls = clsOf(sh, what)
            label = if (k == SubjectKind.FACE || k == SubjectKind.GROUP) null else name
            // 초점거리를 먼저 1배로 (방향을 그 값으로 계산해야 나중에 화면에 다시 비출 때와 맞는다)
            zoomK = 1f
            fEst.clear()
            subj = R?.let { Glide(null, anchorOf(box, g, it), SystemClock.uptimeMillis()) }
            target = null
            aligned = false
            notAlignedSince = SystemClock.uptimeMillis()
            lastHint = null
            lastBoxU = box
            lastGeo = g
            misses = 0
            offFrames = 0
            sizeVotes = 0
            uncertain = false
            lastRefresh = SystemClock.uptimeMillis()
            lastMeasR = R?.clone()
            val c = uToS(box.cx, box.cy, g)
            lastMeasX = c.x - g.p.centerX()
            lastMeasY = c.y - g.p.centerY()
            lastMeasF0 = f0(g)
            lastMeasT = SystemClock.uptimeMillis()
            active = true
        }
        Log.i(Detectors.TAG, "subject locked kind=$k what=$what name=$name box=$box template=${tr != null} gyro=${R != null}")
        return true
    }

    /** exec 스레드: 고른 상자로 구도 계산용 Subject (고른 직후 구도를 한 번 정할 때) */
    fun subjectFor(box: RectN, aspect: Float): Subject? = synchronized(lk) { if (active) subjectOf(box, aspect) else null }

    /**
     * exec 스레드: 고른 화면에서 한 번 계산한 구도를 대상 기준으로 기억한다 (이후 화면마다 다시 계산하지 않음).
     * c.subject.box = 그 화면의 대상 위치, c.box = 구도 (유지면 그 화면 전체).
     */
    fun setTarget(c: CompositionResult, g: ViewGeo) {
        val sb = c.subject?.box ?: return
        val sS = boxToScreen(sb, g)
        val tS = boxToScreen(if (c.keep) RectN.FULL else c.box, g)
        synchronized(lk) {
            if (!active) return
            val nm = label ?: when {
                kind == SubjectKind.FACE || kind == SubjectKind.GROUP -> "인물"
                cls != SubjectClass.UNKNOWN -> cls.ko
                else -> null
            }
            val why = if (c.keep) (if (nm != null) "$nm · 고른 화면 그대로가 좋아요" else "고른 화면 그대로가 좋아요") else c.reason
            target = Target(PointF(sS.centerX(), sS.centerY()), max(1f, hypot(sS.width(), sS.height())), tS, why, nm)
            aligned = false
            notAlignedSince = SystemClock.uptimeMillis()
            lastHint = null
        }
        Log.i(Detectors.TAG, "subject target keep=${c.keep} hint=${c.hint} box=${c.box} sub=$sb why=${c.reason}")
    }

    /** 지금 고정된 대상 이름 (없으면 null) */
    val lockedName: String? get() = synchronized(lk) {
        if (!active) null
        else target?.name ?: label ?: if (kind == SubjectKind.FACE || kind == SubjectKind.GROUP) "인물" else if (cls != SubjectClass.UNKNOWN) cls.ko else "대상"
    }

    fun clear() {
        synchronized(lk) {
            active = false
            tracker = null
            subj = null
            target = null
            aligned = false
            lastBoxU = null
        }
    }

    // ---------------- 화면마다 (exec 스레드) ----------------

    /**
     * 이번 분석 화면에서 대상 위치 갱신 (구도는 다시 계산하지 않는다).
     * tNs = 그 화면이 보여 준 순간 (자세 찾기용)
     */
    fun trackFrame(img: Img, det: Detections, g: ViewGeo, tNs: Long): Tracked? {
        if (!active) return null
        val R = FloatArray(9)
        val hasR = rotationAt(tNs, R)
        var meas: RectN? = null
        class Snap(val pred: RectN?, val tr: TemplateTracker?, val k: SubjectKind, val misses: Int, val off: Int)
        val sn = synchronized(lk) {
            if (!active) null
            else Snap(if (hasR) subj?.let { projectU(it.to, R, g) } else lastBoxU, tracker, kind, misses, offFrames)
        } ?: return null
        val p = sn.pred
        val tr = sn.tr
        val k = sn.k
        val missesNow = sn.misses
        val visible = p != null && p.area > 0f && p.clip01().area / p.area >= 0.8f
        var score = 0f
        /** 예상 위치 근처에서 찾았나 (멀리서 다시 찾은 건 줌 맞추기에 쓰지 않는다) */
        var local = false
        if (tr != null) {
            if (visible || (!hasR && missesNow >= 3)) {
                val wide = missesNow >= 3
                val r = tr.track(img, if (wide) null else p, wide = wide)
                if (r != null && r.score >= (if (wide) 0.62f else 0.52f)) { meas = r.box; score = r.score; local = !wide }
            } else if (sn.off % 2 == 0) {
                // 자이로로는 화면 밖: 자세가 틀렸을 수도 있으니 화면 전체에서 엄격하게 찾아 본다 (크기는 지금 그대로)
                val r = tr.track(img, null, wide = false)
                if (r != null && r.score >= 0.72f) {
                    meas = r.box; score = r.score
                    Log.d(Detectors.TAG, "subject: re-found off-gyro score=${"%.2f".format(r.score)}")
                }
            }
        }
        // 인물: 템플릿이 놓치면 얼굴 검출로
        if (meas == null && p != null && (k == SubjectKind.FACE || k == SubjectKind.GROUP)) {
            val rel = synchronized(lk) { faceRel }
            if (rel != null) {
                val fx = p.l + (rel.l + rel.r) / 2f * p.w
                val fy = p.t + (rel.t + rel.b) / 2f * p.h
                val fh = (rel.b - rel.t) * p.h
                val near = det.faces.filter { it.conf >= 0.45f }.minByOrNull { hypot(it.box.cx - fx, it.box.cy - fy) }
                if (near != null && hypot(near.box.cx - fx, near.box.cy - fy) < max(0.12f, 2f * fh) && near.box.h in fh * 0.6f..fh * 1.6f) {
                    val sc = near.box.h / max(1e-3f, fh)
                    val w = p.w * sc
                    val h = p.h * sc
                    val l = near.box.cx - (rel.l + rel.r) / 2f * w
                    val t = near.box.cy - (rel.t + rel.b) / 2f * h
                    meas = RectN(l, t, l + w, t + h)
                    score = 0.6f
                }
            }
        }
        if (DEBUG) {
            val lat = FloatArray(9)
            val dt = synchronized(times) { if (count > 0) (times[head] - SystemClock.elapsedRealtimeNanos()) / 1_000_000 else 0L }
            rotationAt(Long.MAX_VALUE / 2, lat)
            val m0 = meas
            Log.d(Detectors.TAG, "trk: vis=$visible miss=$missesNow p=${p?.let { "%.2f,%.2f".format(it.cx, it.cy) }} m=${m0?.let { "%.2f,%.2f".format(it.cx, it.cy) }} sc=${"%.2f".format(score)} local=$local hasR=$hasR dRlatest=${"%.1f".format(Cam.angleDeg(R, lat))}° sensorAhead=${dt}ms")
        }
        synchronized(lk) {
            if (!active) return null
            var m = meas
            val pm = lastBoxU
            // 크기는 두 번 이어서 같은 쪽으로 바뀌었을 때만 따라간다 (템플릿 크기 단계가 한 번 튀어서 박스가 커졌다 작아졌다 하지 않게).
            // 확대 버튼처럼 크게 바뀐 건 바로.
            if (m != null && pm != null && pm.area > 0f) {
                val ratio = sqrt(m.area / pm.area)
                val d = if (ratio > 1.07f) 1 else if (ratio < 0.935f) -1 else 0
                sizeVotes = if (d == 0) 0 else if (sizeVotes * d > 0) sizeVotes + d else d
                if (abs(ratio - 1f) > 0.35f || abs(sizeVotes) >= 2) sizeVotes = 0
                else m = RectN(m.cx - pm.w / 2f, m.cy - pm.h / 2f, m.cx + pm.w / 2f, m.cy + pm.h / 2f)
            }
            offFrames = if (m == null && !visible) offFrames + 1 else 0
            if (m != null) {
                misses = 0
                uncertain = false
                lastBoxU = m
                lastGeo = g
                if (hasR) {
                    subj = glide(subj, anchorOf(m, g, R))
                    if (local) calibrate(m, g, R, score) else lastMeasR = null
                }
                val now = SystemClock.uptimeMillis()
                if (score >= 0.8f && now - lastRefresh > 1500 && tr != null) {
                    if (!tr.refresh(img, m) && DEBUG) Log.d(Detectors.TAG, "trk: refresh refused (would drift)")
                    lastRefresh = now
                }
            } else {
                if (visible) misses++
                uncertain = visible && misses >= 2
            }
            val cur = m ?: p
            if (cur == null || cur.cx < -0.3f || cur.cx > 1.3f || cur.cy < -0.3f || cur.cy > 1.3f) return Tracked(null)
            return Tracked(subjectOf(cur, img.w.toFloat() / img.h))
        }
    }

    /** lk 안: 대상 상자 → 구도 계산용 Subject */
    private fun subjectOf(cur: RectN, aspect: Float): Subject = subjectOf(Shape(kind, faceRel), cur, aspect, yaw, cls, label)

    /** 카메라를 충분히 돌린 두 측정으로 줌(초점거리) 맞추기 — lk 안 */
    private fun calibrate(m: RectN, g: ViewGeo, R: FloatArray, score: Float) {
        val c = uToS(m.cx, m.cy, g)
        val x = c.x - g.p.centerX()
        val y = c.y - g.p.centerY()
        val Ra = lastMeasR
        val base = f0(g)
        if (score < 0.7f) return
        val now = SystemClock.uptimeMillis()
        // 기준점에서 3° 넘게 돌 때까지 모았다가 한 번 맞춘다. 2초가 넘으면 새로 시작 (그새 대상이 움직였을 수 있음)
        if (Ra != null && abs(base - lastMeasF0) < base * 0.02f && now - lastMeasT <= 2000) {
            if (Cam.angleDeg(Ra, R) < 3f) return
            // 갤럭시 초광각 0.6배까지
            val f = Cam.fitFChecked(Ra, lastMeasX, lastMeasY, R, x, y, g.disp, base * 0.5f, base * 12f)
            if (f != null) {
                fEst.add(f / base)
                if (fEst.size > 5) fEst.removeAt(0)
                if (fEst.size >= 3) {
                    val med = fEst.sorted()[fEst.size / 2]
                    if (abs(med - zoomK) > zoomK * 0.08f) {
                        Log.d(Detectors.TAG, "subject: zoom ${"%.2f".format(zoomK)} → ${"%.2f".format(med)}")
                        zoomK = med
                        // 초점거리가 바뀌면 같은 측정으로 방향을 다시 계산 (구도 박스는 대상 기준이라 그대로)
                        subj = Glide(null, anchorOf(m, g, R), SystemClock.uptimeMillis())
                    }
                }
            }
        }
        lastMeasR = R.clone()
        lastMeasX = x
        lastMeasY = y
        lastMeasF0 = base
        lastMeasT = now
    }

    // ---------------- 그리기 (메인 스레드) ----------------

    fun geometry(p: RectF, rot: Int, disp: Int, lagNs: Long): Geom? {
        if (!active) return null
        val g = ViewGeo(p, rot, disp)
        val R = FloatArray(9)
        val hasR = rotationAt(SystemClock.elapsedRealtimeNanos() - lagNs, R)
        val speed = if (hasR) angularSpeed() else 0f
        synchronized(lk) {
            if (!active) return null
            val tNow = SystemClock.uptimeMillis()
            val s = subj?.now(tNow)
            if (!hasR || s == null) {
                // 회전 센서 없음: 마지막 측정 그대로
                val lg = lastGeo ?: g
                val sb = lastBoxU?.let { boxToScreen(it, lg) }
                val fb = sb?.let { targetBox(it.centerX(), it.centerY(), hypot(it.width(), it.height())) }
                val gd = guide(fb, g, if (hasR) Pose(rollDev(R), speed) else null, tNow)
                return Geom(sb, fb, null, null, uncertain, gd.keep, gd.msg, gd.why)
            }
            val sR = projectS(s, R, g)
            // 대상 가운데가 화면 안인가
            val d = FloatArray(3)
            val o = FloatArray(2)
            Cam.mulT(R, s.dirs[0], d)
            val f = focal(g)
            val inFront = Cam.project(d, f, g.disp, o, 0.15f)
            val cx = g.p.centerX() + o[0]
            val cy = g.p.centerY() + o[1]
            val fR = if (inFront) diagOf(s, R, g)?.let { targetBox(cx, cy, it) } else null
            val inside = inFront && g.p.contains(cx, cy)
            if (inside) {
                val gd = guide(fR, g, Pose(rollDev(R), speed), tNow)
                return Geom(sR, fR, null, null, uncertain, gd.keep, gd.msg, gd.why)
            }
            setAligned(false, tNow)
            // 화면 밖: 가장자리에 방향 화살표
            var vx: Float
            var vy: Float
            if (inFront) { vx = o[0]; vy = o[1] } else { Cam.toScreen(d[0], d[1], g.disp, o); vx = o[0]; vy = o[1] }
            val n = hypot(vx, vy)
            if (n < 1e-3f) { vx = 0f; vy = -1f } else { vx /= n; vy /= n }
            val inset = 0.12f * min(g.p.width(), g.p.height())
            val hw = g.p.width() / 2f - inset
            val hh = g.p.height() / 2f - inset
            val tt = min(if (abs(vx) > 1e-4f) hw / abs(vx) else Float.MAX_VALUE, if (abs(vy) > 1e-4f) hh / abs(vy) else Float.MAX_VALUE)
            val at = PointF(g.p.centerX() + vx * tt, g.p.centerY() + vy * tt)
            // 사용자가 보는 방향 기준 말
            val up = rotVec(vx, vy, g.rot)
            val dir = if (abs(up.x) >= abs(up.y)) (if (up.x > 0) "오른쪽" else "왼쪽") else (if (up.y > 0) "아래" else "위")
            val shownBox = fR?.takeIf { RectF.intersects(it, g.p) }
            return Geom(if (inFront) sR else null, shownBox, at, PointF(vx, vy), uncertain, false, "대상이 $dir 밖에 있어요 · 카메라를 ${dirTo(dir)}")
        }
    }

    /** lk 안: 지금 대상 가운데(화면)·대각선 길이로 고정 구도 박스. 구도를 아직 못 정했으면 null */
    private fun targetBox(cx: Float, cy: Float, diag: Float): RectF? {
        val t = target ?: return null
        val k = diag / t.subD
        val bx = cx + k * (t.box.centerX() - t.subC.x)
        val by = cy + k * (t.box.centerY() - t.subC.y)
        val hw = t.box.width() * k / 2f
        val hh = t.box.height() * k / 2f
        return RectF(bx - hw, by - hh, bx + hw, by + hh)
    }

    private class Guide(val keep: Boolean, val msg: String?, val why: String?)

    /**
     * lk 안 (그리기 때마다): 고정 구도 박스와 지금 화면을 비교해서 안내.
     * 박스에 맞고 + 수평이 맞고 + 폰이 멈춰 있어야 "구도 좋아요". 들어갈 때보다 나올 때 여유를 둬서 깜빡이지 않게.
     */
    private fun guide(fb: RectF?, g: ViewGeo, pose: Pose?, now: Long): Guide {
        val t = target
        if (fb == null || t == null) { setAligned(false, now); return Guide(false, null, null) }
        val p = g.p
        val boxOk = !uncertain && iou(fb, p) >= (if (aligned) ALIGN_OUT else ALIGN_IN)
        val issue = if (boxOk) poseIssue(pose, aligned) else null
        val ok = boxOk && issue == null
        setAligned(ok, now)
        val good = t.name ?: ""
        if (ok) { lastHint = Hint.GOOD; return Guide(true, "구도 좋아요 · 지금 찍으세요", good) }
        if (boxOk) return Guide(false, issue, good)
        // 박스 쪽으로: 크기가 다르면 확대 / 물러나기, 같으면 카메라 돌리기 (사용자가 보는 방향 기준 말)
        val s = sqrt(fb.width() * fb.height() / max(1f, p.width() * p.height()))
        val up = rotVec((fb.centerX() - p.centerX()) / p.width(), (fb.centerY() - p.centerY()) / p.height(), g.rot)
        val off = max(abs(up.x), abs(up.y))
        val dir = if (off < 0.03f) "" else if (abs(up.x) >= abs(up.y)) (if (up.x > 0) "오른쪽" else "왼쪽") else (if (up.y > 0) "아래" else "위")
        val far = off > 0.25f
        // 경계에서 안내가 왔다 갔다 하지 않게 직전 안내 쪽에 여유
        val lh = lastHint
        val backAt = if (lh == Hint.STEP_BACK) 1.04f else 1.075f
        val zoomAt = if (lh == Hint.ZOOM_IN) 0.96f else 0.93f
        val h = when {
            s > backAt -> Hint.STEP_BACK
            s < zoomAt -> Hint.ZOOM_IN
            dir.isNotEmpty() -> Hint.MOVE
            s < 1f -> Hint.ZOOM_IN
            else -> Hint.STEP_BACK
        }
        lastHint = h
        val msg = when (h) {
            Hint.STEP_BACK -> if (dir.isEmpty() || !far) "뒤로 물러나거나 줌아웃" else "${dirTo(dir)} 돌리고 뒤로 물러나세요"
            Hint.ZOOM_IN -> {
                val z = "약 %.1f배".format(1f / max(0.05f, s))
                if (dir.isEmpty() || off < 0.08f) "박스만큼 확대 · $z" else "${dirTo(dir)} 옮기며 박스만큼 확대 · $z"
            }
            else -> "카메라를 ${dirTo(dir)}" + if (far) "" else " 살짝"
        }
        return Guide(false, msg, t.why)
    }

    /** lk 안: 맞음/안 맞음이 바뀔 때. 한동안 안 맞다가 맞으면 진동 */
    private fun setAligned(ok: Boolean, now: Long) {
        if (ok == aligned) return
        aligned = ok
        if (ok) {
            if (now - notAlignedSince >= 700) main.post { onAligned?.invoke() }
        } else notAlignedSince = now
    }

    private fun iou(a: RectF, b: RectF): Float {
        val iw = min(a.right, b.right) - max(a.left, b.left)
        val ih = min(a.bottom, b.bottom) - max(a.top, b.top)
        if (iw <= 0f || ih <= 0f) return 0f
        val i = iw * ih
        return i / (a.width() * a.height() + b.width() * b.height() - i)
    }

    private fun dirTo(d: String) = when (d) { "위" -> "위로"; "아래" -> "아래로"; "" -> "가운데로"; else -> "${d}으로" }

    companion object {
        /** 고른 상자가 어떤 모양의 대상인지: 종류(얼굴·단체·음식·물건) + 그 안 얼굴 위치 (상자 기준 정규화) */
        class Shape(val kind: SubjectKind, val faceRel: RectN?)

        /** begin() 과 둘러보기가 같은 규칙으로: 상자 안에 얼굴이 있고 얼굴·상반신 위주면 인물 구도, 몸 전체면 사물처럼 */
        fun shapeOf(box: RectN, faces: List<RectN>, food: Boolean): Shape {
            val inside = faces.filter { f -> f.area > 0f && box.inter(f) / f.area >= 0.6f }
            if (inside.isNotEmpty()) {
                var u = inside[0]
                for (f in inside) u = u.union(f)
                val bigH = inside.maxOf { it.h }
                if (box.h < bigH * 3.2f) {
                    val k = if (inside.size >= 2) SubjectKind.GROUP else SubjectKind.FACE
                    return Shape(k, RectN((u.l - box.l) / box.w, (u.t - box.t) / box.h, (u.r - box.l) / box.w, (u.b - box.t) / box.h))
                }
            }
            return Shape(if (food) SubjectKind.FOOD else SubjectKind.OBJECT, null)
        }

        fun clsOf(sh: Shape, what: SubjectClass): SubjectClass = when {
            sh.kind == SubjectKind.FACE || sh.kind == SubjectKind.GROUP -> SubjectClass.PERSON
            what == SubjectClass.UNKNOWN && sh.kind == SubjectKind.FOOD -> SubjectClass.FOOD
            else -> what
        }

        /** 대상 상자 → 구도 계산용 Subject (얼굴이면 눈 높이를 기준점으로) */
        fun subjectOf(sh: Shape, cur: RectN, aspect: Float, yaw: Float, cls: SubjectClass, label: String?): Subject {
            val sa = sqrt(aspect)
            val rel = sh.faceRel
            val k = sh.kind
            return when {
                (k == SubjectKind.FACE || k == SubjectKind.GROUP) && rel != null -> {
                    val f = RectN(cur.l + rel.l * cur.w, cur.t + rel.t * cur.h, cur.l + rel.r * cur.w, cur.t + rel.b * cur.h)
                    if (k == SubjectKind.FACE) Subject(SubjectKind.FACE, cur, f.cx, f.t + 0.4f * f.h, f.h / sa, yaw, SubjectClass.PERSON)
                    else Subject(SubjectKind.GROUP, cur, f.cx, f.t + 0.4f * f.h, f.w * sa, 0f, SubjectClass.PERSON)
                }
                else -> Subject(k, cur, cur.cx, cur.cy, sqrt(max(1e-4f, cur.area)), 0f, cls, label)
            }
        }

        const val WARMUP_NS = 250_000_000L
        /** 추적 자세한 기록 (시험용) */
        const val DEBUG = false
        /** 화면과 구도 박스가 이만큼 겹치면 맞음 (IoU). 맞은 뒤에는 OUT 까지 봐 준다 */
        const val ALIGN_IN = 0.86f
        const val ALIGN_OUT = 0.78f
        /** 수평 (도) */
        const val LEVEL_IN = 3f
        const val LEVEL_OUT = 5f
        /** 폰이 도는 속도 (도/초) */
        const val SPEED_IN = 15f
        const val SPEED_OUT = 35f

        /** 자세 때문에 아직 찍기 이르면 그 이유 (괜찮으면 null). wasGood = 직전에 "구도 좋아요" 였나 (여유) */
        fun poseIssue(p: Pose?, wasGood: Boolean): String? {
            if (p == null) return null
            val r = p.roll
            if (r != null && abs(r) > (if (wasGood) LEVEL_OUT else LEVEL_IN))
                return "수평을 맞추세요 · ${if (r < 0f) "↺" else "↻"} ${abs(r).roundToInt()}°"
            if (p.speed > (if (wasGood) SPEED_OUT else SPEED_IN)) return "잠깐 멈추세요"
            return null
        }
    }

    /** 화면 방향 벡터를 세운 이미지 기준으로 */
    private fun rotVec(x: Float, y: Float, rot: Int): PointF = when (((rot % 360) + 360) % 360) {
        90 -> PointF(-y, x)
        180 -> PointF(-x, -y)
        270 -> PointF(y, -x)
        else -> PointF(x, y)
    }
}
