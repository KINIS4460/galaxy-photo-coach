package kr.photocoach.app.vision

import android.graphics.Bitmap
import android.os.SystemClock
import kr.photocoach.app.L
import kr.photocoach.core.Cam
import kr.photocoach.core.CompositionResult
import kr.photocoach.core.RectN
import kr.photocoach.core.SceneType
import kr.photocoach.core.Subject
import kr.photocoach.core.SubjectClass
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 둘러보기: 폰을 천천히 돌리는 동안 방향마다 한 컷씩 보고, 무엇이 어느 방향에 있는지 모아서
 * 찍을 만한 것을 골라 준다 (어디서 · 어떤 구도로 찍으면 좋은지까지).
 *
 * 방향은 회전 센서(폰 자세)로 "세상 기준"으로 기억한다 → 같은 물건을 여러 컷에서 보면 하나로 합치고,
 * 고른 뒤에는 SubjectLock 의 화살표가 그쪽으로 안내한다.
 * exec 스레드에서만 부른다 (메인 스레드로는 복사본만 넘긴다).
 */
class SceneScan {
    /** 한 컷. info 는 그 컷이 어떤 대상의 가장 좋은 모습일 때만 남겨 둔다 (메모리) */
    class Key(val id: Int, var info: SceneAnalyzer.PickInfo?, val geo: SubjectLock.ViewGeo, val R: FloatArray, val heading: Float?, val pitch: Float)

    /** 한 컷에서 본 것 하나 */
    class Seen(
        val key: Key,
        /** 세운 분석 이미지 기준 정규화 */
        val box: RectN,
        val cls: SubjectClass,
        val name: String,
        /** 이름이 구체적인가 (물건·전자제품·새 같은 넓은 이름이면 false) */
        val specific: Boolean,
        val conf: Float,
        val face: Boolean,
        val yaw: Float,
        /** 세상 방향 (단위 벡터) */
        val dir: FloatArray,
        /** 대각선 절반 각도 (도) */
        val rad: Float,
        /** 화면 가장자리에 걸려 잘렸나 */
        val cut: Boolean,
        /** 화면 가운데에서 떨어진 정도 0..1 */
        val off: Float,
    ) {
        /** 이 모습이 얼마나 좋은가 (가운데 · 안 잘림 · 확신) */
        val q: Float get() = (0.3f + 0.7f * conf) * (if (cut) 0.45f else 1f) * (1f - 0.55f * off)
    }

    class Thing(val id: Int, first: Seen) {
        private val sum = FloatArray(3)
        private var wsum = 0f
        private var radSum = 0f
        private var radW = 0f
        private val votes = HashMap<String, Float>()
        private val clsOf = HashMap<String, SubjectClass>()
        val keys = HashSet<Int>()
        val face = first.face
        var best: Seen = first
            private set
        var count = 0
            private set
        /** 작은 모델(실시간) 이름 투표 결과 */
        private var smallName = first.name
        private var smallCls = first.cls
        private var smallSpecific = false
        /** 큰 모델이 bigFor (그때의 가장 좋은 모습) 를 보고 붙인 이름 — 있으면 작은 모델 투표보다 먼저 */
        var big: Namer.Naming? = null
            private set
        var bigFor: Seen? = null
            private set
        /** 큰 모델에 맡겨 둔 모습 (답을 기다리는 중) */
        var bigAsked: Seen? = null
        /** 끝낼 때 정한 구도 (가장 좋은 컷 기준) */
        var comp: CompositionResult? = null
        var advice = ""

        init { add(first) }

        val name: String get() = big?.let { b -> b.name ?: Namer.objectName(null, cls) } ?: smallName
        /** 목록에 보여 줄 말 — 확실하지 않으면 "전자제품 (컴퓨터 본체?)" */
        val label: String get() = Namer.withGuess(name, big?.guess)
        val cls: SubjectClass get() = big?.cls?.takeIf { it != SubjectClass.UNKNOWN } ?: smallCls
        /** 구체적인 이름으로 알아봤나 (큰 모델이 봤으면 그 답) */
        val specific: Boolean get() = big?.exact ?: smallSpecific
        /** 큰 모델이 벽·바닥·하늘 같은 배경으로 본 것 — 찍을 대상이 아니다 */
        val isBg: Boolean get() = big?.let { it.bg || it.vague } ?: false
        /** 이름 확신 (큰 모델이 이름을 붙였으면 그 확신) */
        val conf: Float get() = big?.takeIf { it.name != null }?.let { max(it.conf, 0.35f) } ?: best.conf

        /** 큰 모델이 지금 가장 좋은 모습을 (아직) 안 봤나 — 모습이 꽤 나아졌을 때만 다시 본다 */
        val needsBig: Boolean get() {
            if (face) return false
            val f = bigFor ?: return true
            return best !== f && best.q >= f.q * BIG_REASK
        }

        fun setBig(s: Seen, n: Namer.Naming?) {
            // 전에 딱 알아본 것을, 다른 모습에서 갈래만 알아봤다고 넓은 이름으로 되돌리지 않는다
            val b = big
            if (n != null && !(b != null && b.exact && !n.exact && !n.bg && !n.vague && n.cls == b.cls)) big = n
            bigFor = s
            if (bigAsked === s) bigAsked = null
        }

        val dir: FloatArray get() {
            val n = sqrt(sum[0] * sum[0] + sum[1] * sum[1] + sum[2] * sum[2]).coerceAtLeast(1e-6f)
            return floatArrayOf(sum[0] / n, sum[1] / n, sum[2] / n)
        }

        /** 대각선 절반 각도 (안 잘린 모습 위주로) */
        val rad: Float get() = if (radW > 0f) radSum / radW else best.rad

        fun add(s: Seen) {
            val w = s.q.coerceAtLeast(0.05f)
            for (i in 0..2) sum[i] += s.dir[i] * w
            wsum += w
            val rw = if (s.cut) 0.15f * w else w
            radSum += s.rad * rw
            radW += rw
            votes[s.name] = (votes[s.name] ?: 0f) + s.conf * (if (s.specific) 1f else 0.3f)
            clsOf[s.name] = s.cls
            if (s !== best && s.q > best.q) best = s
            keys.add(s.key.id)
            if (s.specific) smallSpecific = true
            count++
            val top = votes.maxByOrNull { it.value }?.key ?: s.name
            smallName = top
            smallCls = clsOf[top] ?: s.cls
        }
    }

    /** 메인 스레드로 넘기는 결과 한 줄 */
    class Pick(
        val id: Int,
        val name: String,
        val cls: SubjectClass,
        /** 세상 방향 (단위) */
        val dir: FloatArray,
        val thumb: Bitmap?,
        /** 어디서 · 어떤 구도로 */
        val advice: String,
        val score: Float,
    )

    /** 찾은 것 하나 — 둘러보는 동안 화면의 그 자리에 이름표 (세상 방향, 단위) */
    class Tag(val name: String, val dir: FloatArray)

    /** 큰 모델에 물어볼 것: 대상, 그 모습, 미리 잘라 둔 그림 (원래 화면이 사라져도 되게) */
    class BigAsk(val thing: Thing, val seen: Seen, val crop: FloatArray)

    /** 메인 스레드로 넘기는 진행 상황 */
    class Progress(
        /** 둘러본 방향 (SECTORS 칸, 북쪽부터 시계 방향) */
        val covered: BooleanArray,
        /** 찾은 것 (점수 순) — 화면 이름표 */
        val tags: List<Tag>,
        /** 찾은 것 이름 (점수 순) */
        val names: List<String>,
        val keys: Int,
    ) {
        /** 가장 길게 이어서 둘러본 칸 수 */
        val span: Int get() = spanOf(covered)
        /** 반 바퀴 중 얼마나 봤나 (0..100) */
        val pct: Int get() = min(100, span * 100 / GOAL_SECTORS)
        /** 반 바퀴 (180°) 를 이어서 다 봤나 */
        val done: Boolean get() = span >= GOAL_SECTORS
    }

    private val keys = ArrayList<Key>()
    private val things = ArrayList<Thing>()
    private val covered = BooleanArray(SECTORS)
    private var nextThing = 1
    private var picks: List<Pick> = emptyList()

    val keyCount: Int get() = keys.size

    fun reset() {
        keys.clear()
        things.clear()
        covered.fill(false)
        nextThing = 1
        picks = emptyList()
    }

    // ---------------- 컷 더하기 ----------------

    /**
     * 한 컷을 더한다. info = 그 컷의 얼굴·물체·눈에 띄는 곳, R = 그 컷을 찍을 때 자세.
     * name = 화면 부분들이 무엇인지 한 번에 보는 함수 (Namer.names).
     */
    fun addKey(info: SceneAnalyzer.PickInfo, g: SubjectLock.ViewGeo, R: FloatArray, name: (List<RectN>) -> List<Namer.Naming>): Progress {
        val heading = facing(R, g.rot, g.disp)
        val pitch = pitchOf(R)
        val k = Key(keys.size, info, g, R.clone(), heading, pitch)
        keys.add(k)
        markCovered(k)
        val f = focalOf(g)
        val seen = ArrayList<Seen>()

        // 1) 얼굴 → 사람 (머리와 어깨까지)
        val faces = info.det.faces.filter { it.conf >= 0.45f && it.box.h >= 0.04f }
        val heads = faces.map { headBox(it.box) }
        for ((i, fc) in faces.withIndex()) {
            see(k, heads[i], f, SubjectClass.PERSON, "사람", true, 0.6f + 0.4f * fc.conf, face = true, yaw = fc.yaw, cutBox = fc.box)?.let { seen.add(it) }
        }

        // 2) 물체: 부분만 잘라서 무엇인지 본다 (한 번에)
        val cand = info.det.objects.filter { o ->
            // 얼굴과 거의 같은 자리 (옷 등) 는 사람으로 이미 셌다
            o.box.area in 0.012f..0.85f && heads.none { h -> o.box.inter(h) > 0.6f * min(o.box.area, h.area) }
        }
        val nms = if (cand.isEmpty()) emptyList() else
            runCatching { name(cand.map { it.box }) }.getOrNull()?.takeIf { it.size == cand.size } ?: cand.map { Namer.NONE }
        var objs = 0
        for ((i, pair) in cand.zip(nms).withIndex()) {
            val (o, nm) = pair
            // 벽·바닥·천장 같은 배경, 이름 모를 배경 같은 것은 찍을 대상이 아니다
            if (nm.bg || nm.vague) continue
            // 이름 있는 물체 안에 거의 다 들어가는 이름 모를 부분 (집의 창문, 모니터 속 화면 …) 은 따로 세지 않는다
            if (nm.name == null && cand.indices.any { j ->
                    j != i && nms[j].name != null && !nms[j].bg && cand[j].box.area > o.box.area &&
                        o.box.inter(cand[j].box) >= 0.8f * o.box.area
                }) continue
            val cls = if (nm.cls != SubjectClass.UNKNOWN) nm.cls else Namer.coarseClass(o.label)
            val specific = nm.exact
            val display = nm.name ?: Namer.objectName(o.label, cls)
            val conf = if (nm.name != null) max(nm.conf, 0.35f) else 0.25f * o.conf.coerceIn(0f, 1f) + 0.1f
            see(k, o.box, f, cls, display, specific, conf, face = false, yaw = 0f, cutBox = o.box)?.let { seen.add(it); objs++ }
        }

        // 3) 얼굴·물체가 없으면 가장 눈에 띄는 덩어리
        if (faces.isEmpty() && objs == 0) {
            val reg = info.sal.mainRegion()
            if (reg != null && reg.box.area in 0.02f..0.6f) {
                val nm = runCatching { name(listOf(reg.box))[0] }.getOrDefault(Namer.NONE)
                if (!nm.bg && !nm.vague) {
                    val display = nm.name ?: "눈에 띄는 것"
                    see(k, reg.box, f, nm.cls, display, nm.exact, 0.2f + 0.4f * nm.conf, face = false, yaw = 0f, cutBox = reg.box)?.let { seen.add(it) }
                }
            }
        }

        for (s in seen) merge(s)
        release()
        L.d { "scan: key ${k.id} heading=${heading?.roundToInt()} pitch=${pitch.roundToInt()} seen=${seen.joinToString { it.name }} things=${things.size}" }
        return progress()
    }

    private fun see(k: Key, box: RectN, f: Float, cls: SubjectClass, name: String, specific: Boolean, conf: Float,
                    face: Boolean, yaw: Float, cutBox: RectN): Seen? {
        val b = box.clip01()
        if (b.w <= 0.005f || b.h <= 0.005f) return null
        val d = FloatArray(3)
        dirOf(b.cx, b.cy, k.geo, k.R, f, d)
        val a = FloatArray(3)
        val c = FloatArray(3)
        dirOf(b.l, b.t, k.geo, k.R, f, a)
        dirOf(b.r, b.b, k.geo, k.R, f, c)
        val rad = 0.5f * angle(a, c)
        val e = 0.012f
        val cut = cutBox.l < e || cutBox.t < e || cutBox.r > 1f - e || cutBox.b > 1f - e
        val off = (hypot(b.cx - 0.5f, b.cy - 0.5f) / 0.7071f).coerceIn(0f, 1f)
        return Seen(k, b, cls, name, specific, conf.coerceIn(0f, 1f), face, yaw, d, max(0.5f, rad), cut, off)
    }

    /** 이미 본 것과 같은 것인지 (방향·크기·이름) 보고 합치거나 새로 더한다 */
    private fun merge(s: Seen) {
        var bestT: Thing? = null
        var bestD = Float.MAX_VALUE
        for (t in things) {
            if (t.face != s.face) continue
            val tr = t.rad
            val ratio = s.rad / max(0.1f, tr)
            if (ratio < 0.45f || ratio > 2.2f) continue
            val d = angle(t.dir, s.dir)
            val r = max(s.rad, tr)
            val same = s.name == t.name || (s.cls == t.cls && s.cls != SubjectClass.UNKNOWN) ||
                s.cls == SubjectClass.UNKNOWN || t.cls == SubjectClass.UNKNOWN || !s.specific || !t.specific
            val lim = if (same) max(MERGE_MIN_DEG, 0.5f * r) else min(MERGE_MIN_DEG, 0.3f * r)
            if (d > lim) continue
            // 같은 컷 안의 두 검출은 거의 같은 자리일 때만 하나로
            if (s.key.id in t.keys && d > 0.3f * r) continue
            if (d < bestD) { bestD = d; bestT = t }
        }
        val t = bestT
        if (t == null) things.add(Thing(nextThing++, s)) else t.add(s)
    }

    /** 어떤 대상의 가장 좋은 모습도 아닌 컷은 이미지를 버린다 */
    private fun release() {
        val used = HashSet<Int>()
        for (t in things) used.add(t.best.key.id)
        for (k in keys) if (k.id !in used) k.info = null
    }

    private fun markCovered(k: Key) {
        val h = k.heading ?: return
        if (abs(k.pitch) > 55f) return
        val g = k.geo
        val uw = if (g.rot % 180 == 0) g.p.width() else g.p.height()
        val half = Math.toDegrees(atan(uw / 2f / focalOf(g)).toDouble()).toFloat()
        val reach = max(SECTOR_DEG / 2f, half - 4f)
        for (i in 0 until SECTORS) {
            val c = (i + 0.5f) * SECTOR_DEG
            if (abs(norm180(c - h)) <= reach) covered[i] = true
        }
    }

    // ---------------- 큰 모델로 이름 다시 보기 ----------------

    /**
     * 큰 모델에 다음으로 물어볼 것 (exec 스레드) — 점수 높은 것부터, 큰 모델이 지금 모습을 아직 안 본 대상.
     * 한 번에 하나씩만 맡긴다 (답이 오면 다음 것).
     */
    fun nextBigAsk(r: Recognizer): BigAsk? {
        var pick: Thing? = null
        var ps = -1f
        for (t in things) {
            if (t.bigAsked != null || t.isBg || !t.needsBig || t.best.key.info == null) continue
            val sc = score(t)
            if (sc > ps) { ps = sc; pick = t }
        }
        val t = pick ?: return null
        val s = t.best
        val img = s.key.info?.img ?: return null
        t.bigAsked = s
        return BigAsk(t, s, r.cropOf(img, s.box))
    }

    /** 큰 모델의 답 (exec 스레드). 그사이 대상이 없어졌거나 다른 둘러보기면 버린다. 이름이 바뀌었으면 true */
    fun bigAnswer(a: BigAsk, n: Namer.Naming?): Boolean {
        val t = a.thing
        if (things.none { it === t }) return false
        val before = t.name to t.isBg
        t.setBig(a.seen, n)
        return (t.name to t.isBg) != before
    }

    /**
     * 끝낼 때 (exec 스레드): 찍을 만한 것 중 큰 모델이 지금 모습으로 안 본 것을 마저 본다 (점수 순, deadline 까지).
     * 이름이 바뀌면 순위도 바뀌므로 매번 다시 고른다.
     */
    fun finishBig(r: Recognizer, deadline: Long) {
        while (SystemClock.uptimeMillis() < deadline) {
            val t = things.filter { !it.isBg && it.best.key.info != null }
                .sortedByDescending { score(it) }.take(MAX_PICKS + 2)
                .firstOrNull { it.needsBig } ?: break
            val s = t.best
            val img = s.key.info?.img ?: break
            val n = runCatching { Namer.fromGuess(r.classifyCrop(r.cropOf(img, s.box))) }
                .onFailure { L.w("scan: big", it) }.getOrNull()
            t.setBig(s, n)
            L.d { "scan: big #${t.id} → ${t.name}${if (t.isBg) " (배경)" else ""} ${n?.labels ?: ""}" }
        }
    }

    fun progress(): Progress {
        val ranked = things.sortedByDescending { score(it) }
        val shown = ranked.filter { score(it) >= MIN_SCORE }
        val tags = shown.take(MAX_TAGS).map { Tag(it.name, it.dir) }
        return Progress(covered.clone(), tags, shown.map { it.name }.distinct(), keys.size)
    }

    // ---------------- 끝내기 ----------------

    /**
     * 둘러보기 끝: 찍을 만한 것을 점수 순으로 골라, 가장 좋은 컷에서 구도를 정하고 조언을 만든다.
     * frame = 그 컷과 대상으로 구도를 한 번 정하는 함수 (SceneAnalyzer.frameOnce).
     */
    fun finish(frame: (SceneAnalyzer.PickInfo, Subject) -> CompositionResult?): List<Pick> {
        val ranked = things.filter { it.best.key.info != null }.sortedByDescending { score(it) }
        val top = ranked.filter { score(it) >= MIN_SCORE }.take(MAX_PICKS)
        // 같은 이름은 번호를 붙여 구별 (의자, 의자 2)
        val seenNames = HashMap<String, Int>()
        val out = ArrayList<Pick>()
        for (t in top) {
            val s = t.best
            val k = s.key
            val info = k.info ?: continue
            val faces = info.det.faces.filter { it.conf >= 0.45f }.map { it.box }
            val food = t.cls == SubjectClass.FOOD || info.scene == SceneType.FOOD
            val sh = SubjectLock.shapeOf(s.box, faces, food)
            val cls = SubjectLock.clsOf(sh, t.cls)
            val sub = SubjectLock.subjectOf(sh, s.box, info.img.w.toFloat() / info.img.h, s.yaw, cls, if (cls == SubjectClass.PERSON) null else t.name)
            val comp = runCatching { frame(info, sub) }.onFailure { L.w("scan: framing", it) }.getOrNull()
            t.comp = comp
            t.advice = advice(cls, sub, comp, k)
            val n = (seenNames[t.label] ?: 0) + 1
            seenNames[t.label] = n
            val label = if (n == 1) t.label else "${t.label} $n"
            out.add(Pick(t.id, label, cls, t.dir, thumbOf(info, s.box), t.advice, score(t)))
            L.d { "scan: pick #${t.id} $label cls=$cls score=${"%.2f".format(score(t))} seen=${t.count} rad=${"%.1f".format(t.rad)} cut=${s.cut} heading=${headingOf(t.dir)?.roundToInt()} advice=${t.advice}" }
        }
        // 뽑히지 않은 것들의 이미지는 버린다
        val keep = top.map { it.id }.toHashSet()
        things.removeAll { it.id !in keep }
        release()
        picks = out
        return out
    }

    /** 고른 결과 (finish 뒤) */
    fun thing(id: Int): Thing? = things.firstOrNull { it.id == id }

    val lastPicks: List<Pick> get() = picks

    /** 찍을 만한 정도 */
    private fun score(t: Thing): Float {
        // 큰 모델이 벽·바닥 같은 배경으로 본 것은 찍을 대상이 아니다
        if (t.isBg) return 0f
        val prior = PRIOR[t.cls] ?: 0.35f
        val conf = 0.45f + 0.55f * t.conf
        val a = 2f * t.rad
        val size = when {
            a < 4f -> 0.25f
            a < 10f -> 0.25f + 0.75f * (a - 4f) / 6f
            a <= 60f -> 1f
            else -> max(0.45f, 60f / a)
        }
        val cut = if (t.best.cut) 0.7f else 1f
        val seen = 1f + 0.08f * min(t.count - 1, 3)
        // 무엇인지 알아본 것을 이름 모를 것보다 먼저
        val named = if (t.specific) 1f else 0.75f
        return prior * conf * size * cut * seen * named
    }

    /** 어디서 · 어떤 구도로 찍으면 좋은지 한 줄 */
    private fun advice(cls: SubjectClass, sub: Subject, c: CompositionResult?, k: Key): String {
        val parts = ArrayList<String>()
        if (c != null && !c.keep) {
            if (c.box.w > 1.06f) parts.add("한 걸음 물러나서")
            else if (c.box.w < 0.75f) parts.add("조금 다가가서")
        }
        val p = k.pitch
        val tip = when (cls) {
            SubjectClass.PERSON -> when { p < -15f -> "카메라를 눈높이로 올려서"; p > 15f -> "카메라를 눈높이로 내려서"; else -> "눈높이에서" }
            SubjectClass.ANIMAL -> "자세를 낮춰 눈높이에서"
            SubjectClass.FOOD -> if (p > -20f) "위에서 비스듬히 내려다보며" else "위에서 45°쯤 기울여"
            SubjectClass.PLANT -> "가까이 다가가 배경을 단순하게"
            SubjectClass.VEHICLE -> "앞쪽 비스듬히 (3/4 각도)"
            SubjectClass.BUILDING -> "조금 떨어져서 세로선을 곧게"
            SubjectClass.THING -> "뒤 배경을 단순하게"
            SubjectClass.UNKNOWN -> ""
        }
        if (tip.isNotEmpty()) parts.add(tip)
        val box = if (c == null || c.keep) RectN.FULL else c.box
        val xr = (sub.keyX - box.l) / max(1e-3f, box.w)
        val yr = (sub.keyY - box.t) / max(1e-3f, box.h)
        val fill = sub.box.clip01().area / max(1e-4f, box.area)
        val h = when { xr < 0.42f -> "왼쪽"; xr > 0.58f -> "오른쪽"; else -> "" }
        val v = when { yr < 0.36f -> "위"; yr > 0.64f -> "아래"; else -> "" }
        val place = when {
            h.isEmpty() && v.isEmpty() -> "가운데에"
            h.isEmpty() -> "${v}쪽에"
            v.isEmpty() -> "$h 1/3에"
            else -> "$h ${v}에"
        }
        val size = when { fill > 0.35f -> " 크게"; fill < 0.08f -> " 작게 · 주변과 함께"; else -> "" }
        parts.add(place + size)
        return parts.joinToString(" · ")
    }

    private fun thumbOf(info: SceneAnalyzer.PickInfo, box: RectN): Bitmap? = runCatching {
        val img = info.img
        val b = box.clip01()
        val side = max(b.w * img.w, b.h * img.h) * 1.3f
        val cx = b.cx * img.w
        val cy = b.cy * img.h
        val s = min(side, min(img.w, img.h).toFloat())
        val x0 = (cx - s / 2f).coerceIn(0f, img.w - s).toInt()
        val y0 = (cy - s / 2f).coerceIn(0f, img.h - s).toInt()
        val n = s.toInt().coerceAtLeast(8)
        img.crop(x0, y0, min(n, img.w - x0), min(n, img.h - y0)).fit(THUMB).toBitmap()
    }.getOrNull()

    companion object {
        const val SECTORS = 24
        const val SECTOR_DEG = 360f / SECTORS
        /** 반 바퀴 (180°) 를 이어서 보면 끝 */
        const val GOAL_SECTORS = SECTORS / 2
        /** 둘러보는 동안 화면에 보여 줄 이름표 수 */
        const val MAX_TAGS = 8
        /** 본 범위를 지금 화면에 비출 때 카메라 앞쪽으로 남길 깊이 (단위 벡터 기준, 약 84° 안쪽) */
        const val ZMIN = 0.1f
        const val MAX_PICKS = 6
        const val MIN_SCORE = 0.1f
        const val THUMB = 120
        /** 이만큼 (도) 안이면 같은 것으로 본다 (대상이 크면 더 넓게) */
        const val MERGE_MIN_DEG = 6f
        /** 가장 좋은 모습이 이만큼 (배) 나아지면 큰 모델이 다시 본다 */
        const val BIG_REASK = 1.4f

        val PRIOR = mapOf(
            SubjectClass.PERSON to 1f, SubjectClass.ANIMAL to 0.95f, SubjectClass.FOOD to 0.85f, SubjectClass.PLANT to 0.8f,
            SubjectClass.VEHICLE to 0.75f, SubjectClass.BUILDING to 0.7f, SubjectClass.THING to 0.6f, SubjectClass.UNKNOWN to 0.35f,
        )

        /** 둘러본 칸 중 가장 길게 이어진 구간 (한 바퀴 다 보면 SECTORS) */
        fun spanOf(c: BooleanArray): Int {
            val n = c.size
            if (n == 0) return 0
            if (c.all { it }) return n
            var best = 0
            var run = 0
            for (i in 0 until 2 * n) {
                if (c[i % n]) { run++; if (run > best) best = run } else run = 0
            }
            return min(best, n)
        }

        /** 한 컷이 본 범위: 미리보기 네 모서리의 세상 방향 (왼위 · 오른위 · 오른아래 · 왼아래, 3×4) */
        fun frustum(g: SubjectLock.ViewGeo, R: FloatArray): FloatArray {
            val f = focalOf(g)
            val hw = g.p.width() / 2f
            val hh = g.p.height() / 2f
            val cs = floatArrayOf(-hw, -hh, hw, -hh, hw, hh, -hw, hh)
            val d = FloatArray(3)
            val w = FloatArray(3)
            val out = FloatArray(12)
            for (i in 0 until 4) {
                Cam.ray(cs[2 * i], cs[2 * i + 1], f, g.disp, d)
                Cam.mul(R, d, w)
                System.arraycopy(w, 0, out, 3 * i, 3)
            }
            return out
        }

        /**
         * 그 범위가 지금 자세 R 의 화면에서 어디인가 (화면 좌표 다각형 x0,y0,x1,y1,…, 안 보이면 null).
         * 카메라 뒤쪽은 잘라 낸다 (네 모서리가 한 평면 위라 잘라도 볼록 다각형).
         */
        fun coverPoly(fr: FloatArray, R: FloatArray, f: Float, disp: Int, cx: Float, cy: Float): FloatArray? {
            val v = Array(4) { FloatArray(3) }
            val w = FloatArray(3)
            for (i in 0 until 4) {
                w[0] = fr[3 * i]; w[1] = fr[3 * i + 1]; w[2] = fr[3 * i + 2]
                Cam.mulT(R, w, v[i])
            }
            val pts = ArrayList<FloatArray>(8)
            for (i in 0 until 4) {
                val a = v[i]
                val b = v[(i + 1) % 4]
                val za = -a[2]
                val zb = -b[2]
                if (za >= ZMIN) pts.add(a)
                if ((za >= ZMIN) != (zb >= ZMIN)) {
                    val t = (ZMIN - za) / (zb - za)
                    pts.add(floatArrayOf(a[0] + t * (b[0] - a[0]), a[1] + t * (b[1] - a[1]), a[2] + t * (b[2] - a[2])))
                }
            }
            if (pts.size < 3) return null
            val out = FloatArray(pts.size * 2)
            val o = FloatArray(2)
            for ((k, d) in pts.withIndex()) {
                if (!Cam.project(d, f, disp, o, minZ = ZMIN * 0.5f)) return null
                out[2 * k] = cx + o[0]
                out[2 * k + 1] = cy + o[1]
            }
            return out
        }

        /** 세상 방향 → 지금 화면 좌표 (카메라 앞쪽이 아니면 false) */
        fun toScreen(dir: FloatArray, R: FloatArray, f: Float, disp: Int, cx: Float, cy: Float, out: FloatArray): Boolean {
            val d = FloatArray(3)
            Cam.mulT(R, dir, d)
            if (!Cam.project(d, f, disp, out, minZ = 0.2f)) return false
            out[0] += cx
            out[1] += cy
            return true
        }

        /** 얼굴 → 머리와 어깨까지 (PickRefine 과 같은 비율) */
        fun headBox(f: RectN) = RectN(f.cx - 1.0f * f.w, f.t - 0.35f * f.h, f.cx + 1.0f * f.w, f.b + 1.1f * f.h).clip01()

        fun focalOf(g: SubjectLock.ViewGeo) = Cam.f0(max(g.p.width(), g.p.height()), min(g.p.width(), g.p.height()))

        /** 세운 이미지 정규화 점 → 세상 방향 */
        fun dirOf(u: Float, v: Float, g: SubjectLock.ViewGeo, R: FloatArray, f: Float, out: FloatArray) {
            val s = rotPointCw(u, v, (360 - g.rot) % 360)
            val sx = g.p.left + s.first * g.p.width()
            val sy = g.p.top + s.second * g.p.height()
            val d = FloatArray(3)
            Cam.ray(sx - g.p.centerX(), sy - g.p.centerY(), f, g.disp, d)
            Cam.mul(R, d, out)
        }

        fun angle(a: FloatArray, b: FloatArray): Float =
            Math.toDegrees(acos((a[0] * b[0] + a[1] * b[1] + a[2] * b[2]).coerceIn(-1f, 1f).toDouble())).toFloat()

        /** 카메라가 위(+)/아래(−)로 기운 각도 (도) */
        fun pitchOf(R: FloatArray): Float = Math.toDegrees(asin((-R[8]).coerceIn(-1f, 1f).toDouble())).toFloat()

        /** 세상 방향의 방위 (도, 북쪽 0 · 시계 방향). 거의 바로 위·아래면 null */
        fun headingOf(d: FloatArray): Float? {
            if (hypot(d[0], d[1]) < 0.15f) return null
            return wrap360(Math.toDegrees(atan2(d[0].toDouble(), d[1].toDouble())).toFloat())
        }

        /**
         * 사용자가 향한 방위 (도). 카메라가 수평 쪽이면 카메라 방향, 바닥·천장을 보면 화면 위쪽 방향으로 이어서
         * (바닥을 볼 때 화면 위쪽 = 앞, 천장을 볼 때 화면 아래쪽 = 앞).
         */
        fun facing(R: FloatArray, rot: Int, disp: Int): Float? {
            val fx = -R[2]
            val fy = -R[5]
            val fz = -R[8]
            // 세운 화면의 위쪽이 기기에서 어느 방향인지 → 세상 방향
            val r = (360 - rot) % 360
            val a = rotPointCw(0.5f, 0f, r)
            val b = rotPointCw(0.5f, 0.5f, r)
            val d = FloatArray(3)
            Cam.ray(a.first - b.first, a.second - b.second, 1e-4f, disp, d)
            val w = FloatArray(3)
            Cam.mul(R, d, w)
            val x = fx - fz * w[0]
            val y = fy - fz * w[1]
            if (hypot(x, y) < 1e-3f) return null
            return wrap360(Math.toDegrees(atan2(x.toDouble(), y.toDouble())).toFloat())
        }

        fun norm180(a: Float): Float {
            var x = a % 360f
            if (x >= 180f) x -= 360f
            if (x < -180f) x += 360f
            return x
        }

        fun wrap360(a: Float): Float = ((a % 360f) + 360f) % 360f

        /** 지금 자세에서 그 방향이 어느 쪽인지 (예: "→ 오른쪽 60° · 아래쪽") */
        fun relText(R: FloatArray, rot: Int, disp: Int, d: FloatArray): String {
            val h = facing(R, rot, disp)
            val th = headingOf(d)
            val el = Math.toDegrees(asin(d[2].coerceIn(-1f, 1f).toDouble())).toFloat()
            val dv = el - pitchOf(R)
            val ver = when { dv > 22f -> "위쪽"; dv < -22f -> "아래쪽"; else -> "" }
            if (h == null || th == null) return if (ver.isEmpty()) "● 지금 보는 쪽" else (if (dv > 0) "↑ $ver" else "↓ $ver")
            val dh = norm180(th - h)
            val ad = abs(dh)
            val hor = when {
                ad < 15f -> ""
                ad > 150f -> "뒤쪽 (돌아서세요)"
                else -> "${if (dh > 0) "오른쪽" else "왼쪽"} ${(ad / 10f).roundToInt() * 10}°"
            }
            val arrow = when {
                hor.isEmpty() && ver.isEmpty() -> "●"
                hor.isEmpty() -> if (dv > 0) "↑" else "↓"
                ad > 150f -> "↶"
                dh > 0 -> "→"
                else -> "←"
            }
            val text = listOf(hor, ver).filter { it.isNotEmpty() }.joinToString(" · ")
            return if (text.isEmpty()) "● 지금 보는 쪽" else "$arrow $text"
        }
    }
}
