package kr.photocoach.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sqrt

enum class SubjectKind { FACE, GROUP, OBJECT, FOOD, SALIENT }

/** 구도의 주인공. key = 분포로 위치를 평가할 점, size = 프레임 단위 크기. */
data class Subject(
    val kind: SubjectKind,
    val box: RectN,
    val keyX: Float,
    val keyY: Float,
    val size: Float,
    val yaw: Float = 0f,
    /** 무엇인지 (사람·동물·음식 …) — 구도 학습에 쓴다 */
    val cls: SubjectClass = SubjectClass.UNKNOWN,
    /** 화면에 보여 줄 이름 (예: 고양이). 모르면 null */
    val label: String? = null,
)

/** 잘리면 안 되는 것들 (얼굴, 사물 …). sideOnly = 좌우로 잘릴 때만 문제 (몸통). */
data class CutItem(val box: RectN, val weight: Float, val primary: Boolean, val sideOnly: Boolean = false)

enum class Hint { GOOD, ZOOM_IN, MOVE, STEP_BACK, NONE }

data class CompositionResult(
    /** 추천 프레이밍 (현재 화면 정규화 좌표, 화면 밖으로 조금 나갈 수 있음). keep 이면 FULL. */
    val box: RectN,
    val keep: Boolean,
    val hint: Hint,
    val score: Float,
    val currentScore: Float,
    val subject: Subject?,
    /** 한 줄 안내 (한국어) */
    val message: String,
    /** 이유 (한국어, 짧게) */
    val reason: String,
    /** 배운 점수: 지금 화면보다 박스가 나은 정도 (여러 화면에 걸쳐 고른 값). 결과를 다음 화면 Input.last 로 넘긴다 */
    val gain: Float? = null,
    /** 유지/제안을 바꾸자는 판단이 몇 화면째 이어지는지 (아직 안 바꿨으면 1 이상) */
    val pending: Int = 0,
)

/** 점수 가중치 — lab 에서 데이터로 조정. */
data class CompWeights(
    // 사진 4,606장(원본 + 일부러 어긋나게 자른 화면)으로 자동 튜닝한 값 (lab: eval 600 tune)
    val place: Float = 0.48f,
    val size: Float = 0.67f,
    val cut: Float = 1.28f,
    val mass: Float = 0.56f,
    val edge: Float = 0.18f,
    val horizon: Float = 0.75f,
    val out: Float = 1.6f,
    val zoom: Float = 0.32f,
    val stab: Float = 0.25f,
    val keepMargin: Float = 0.12f,
)

class CompositionEngine(
    private val priors: CompositionPriors = Priors.composition,
    var weights: CompWeights = CompWeights(),
    /** 잘 찍은 사진으로 배운 구도 점수를 쓸지 (false = 예전 규칙 점수, lab 비교용) */
    private val useLearned: Boolean = true,
) {
    class Input(
        val sal: SaliencyMap,
        val det: Detections,
        val scene: SceneType,
        val horizon: Horizon?,
        /** 프레임 가로÷세로 (크기 비교를 화면 비율과 무관하게) */
        val aspect: Float,
        /** 이전 추천 (같은 화면 좌표) — 박스가 덜 흔들리게 */
        val prev: RectN? = null,
        /** 직전 화면의 결과 (실시간일 때) — 카메라 잡음에 유지/제안·안내가 화면마다 뒤바뀌지 않게 */
        val last: CompositionResult? = null,
        /** 실시간 미리보기면 true: 처음 화면도 "구도 좋아요"에서 시작해 확실할 때만 바꾸자고 한다 */
        val live: Boolean = false,
    )

    private class Terms(var place: Float = 0f, var size: Float = 0f, var cut: Float = 0f, var mass: Float = 0f,
                        var edge: Float = 0f, var horizon: Float = 0f, var out: Float = 0f, var zoom: Float = 0f,
                        var stab: Float = 0f) {
        fun copyFrom(o: Terms) { place = o.place; size = o.size; cut = o.cut; mass = o.mass; edge = o.edge; horizon = o.horizon; out = o.out; zoom = o.zoom; stab = o.stab }
    }

    fun analyze(inp: Input): CompositionResult {
        val subject = pickSubject(inp)
        val model = if (useLearned) learned else null
        if (model != null && subject != null) {
            return frameLearned(inp, subject.copy(cls = SubjectClass.of(subject, inp.det, inp.scene)), model, auto = true)
        }
        val items = cutItems(inp, subject)
        // 실내에서는 벽·천장·책상 모서리를 수평선으로 착각하기 쉽다 → 풍경류가 아니면 대상 없이 수평선만으로 구도를 잡지 않는다
        val useHorizon = inp.horizon != null && inp.horizon.strength >= 2.2f &&
            ((subject == null || subject.kind == SubjectKind.SALIENT) && inp.scene !in NO_HORIZON_SCENES || inp.scene in HORIZON_SCENES)

        val tmp = Terms()
        val bestT = Terms()
        val fullT = Terms()
        val full = score(RectN.FULL, inp, subject, items, useHorizon, fullT)

        var best = full
        var bestBox = RectN.FULL
        bestT.copyFrom(fullT)
        for (s in SCALES) {
            val maxOut = if (s > 0.99f) 0.10f else 0.06f
            val step = if (s > 0.8f) 0.02f else 0.025f
            var y0 = -maxOut
            while (y0 <= 1f - s + maxOut + 1e-4f) {
                var x0 = -maxOut
                while (x0 <= 1f - s + maxOut + 1e-4f) {
                    val box = RectN(x0, y0, x0 + s, y0 + s)
                    val sc = score(box, inp, subject, items, useHorizon, tmp)
                    if (sc > best) { best = sc; bestBox = box; bestT.copyFrom(tmp) }
                    x0 += step
                }
                y0 += step
            }
        }

        val w = weights
        val gain = best - full
        val keep = subject == null && !useHorizon || gain < w.keepMargin || bestBox.iou(RectN.FULL) > 0.86f

        // 너무 꽉 차서 잘린 경우 → 뒤로
        val stepBack = subject != null && fullT.cut > 0.45f && bestT.cut > 0.45f && subject.size > 0.5f
        if (stepBack) {
            return CompositionResult(RectN.FULL, false, Hint.STEP_BACK, best, full, subject,
                "한 걸음 뒤로 물러나세요", cutReason(subject))
        }
        if (keep) {
            val msg = if (subject == null && !useHorizon) "" else "구도 좋아요 · 지금 찍으세요"
            return CompositionResult(RectN.FULL, true, if (msg.isEmpty()) Hint.NONE else Hint.GOOD, best, full, subject, msg, "")
        }
        val s = bestBox.w
        val dx = bestBox.cx - 0.5f
        val dy = bestBox.cy - 0.5f
        val dir = if (abs(dx) < 0.04f && abs(dy) < 0.04f) "" else if (abs(dx) >= abs(dy)) (if (dx < 0) "왼쪽" else "오른쪽") else (if (dy < 0) "위" else "아래")
        val hint: Hint
        val msg: String
        if (s < 0.9f) {
            hint = Hint.ZOOM_IN
            msg = if (dir.isEmpty()) "박스만큼 확대하세요" else "${dir}으로 옮기며 박스만큼 확대".replace("위으로", "위로").replace("아래으로", "아래로")
        } else {
            hint = Hint.MOVE
            msg = "카메라를 ${dir}으로 살짝".replace("위으로", "위로").replace("아래으로", "아래로")
        }
        return CompositionResult(bestBox, false, hint, best, full, subject, msg, reasonFor(subject, fullT, bestT, useHorizon, box = bestBox))
    }

    /**
     * 사용자가 고른 대상 기준 구도. 대상이 화면 가장자리·밖에 있어도 그 주변으로 박스를 잡는다
     * (박스는 화면 밖으로 크게 나갈 수 있음 → "카메라를 오른쪽으로" 같은 안내).
     */
    fun frameSubject(inp: Input, sub: Subject, useLearned: Boolean = this.useLearned): CompositionResult {
        val model = if (useLearned) learned else null
        if (model != null) return frameLearned(inp, sub, model, auto = false)
        val useHorizon = inp.horizon != null && inp.horizon.strength >= 2.2f && inp.scene in HORIZON_SCENES
        val items = ArrayList<CutItem>()
        items.add(CutItem(sub.box, 1.2f, true))
        for (f in inp.det.faces) {
            if (f.conf < 0.45f || f.box.h < 0.03f) continue
            val b = f.box
            if (sub.box.inter(b) > 0.5f * b.area) {
                // 고른 영역 안의 얼굴은 꼭 지킨다
                items.add(CutItem(RectN(b.l - 0.1f * b.w, b.t - 0.25f * b.h, b.r + 0.1f * b.w, b.b + 0.05f * b.h), 1.0f, false))
            } else {
                items.add(CutItem(RectN(b.l - 0.1f * b.w, b.t - 0.25f * b.h, b.r + 0.1f * b.w, b.b + 0.05f * b.h), 0.5f, false))
            }
        }
        val tmp = Terms()
        val bestT = Terms()
        val fullT = Terms()
        val full = score(RectN.FULL, inp, sub, items, useHorizon, fullT, picked = true)
        var best = full
        var bestBox = RectN.FULL
        bestT.copyFrom(fullT)
        for (s in SUBJ_SCALES) {
            var v = 0.12f
            while (v <= 0.881f) {
                var u = 0.12f
                while (u <= 0.881f) {
                    val l = sub.keyX - u * s
                    val t = sub.keyY - v * s
                    val box = RectN(l, t, l + s, t + s)
                    val sc = score(box, inp, sub, items, useHorizon, tmp, picked = true)
                    if (sc > best) { best = sc; bestBox = box; bestT.copyFrom(tmp) }
                    u += 0.04f
                }
                v += 0.04f
            }
        }
        val gain = best - full
        val keep = gain < weights.keepMargin || bestBox.iou(RectN.FULL) > 0.86f
        if (keep) {
            return CompositionResult(RectN.FULL, true, Hint.GOOD, best, full, sub, "구도 좋아요 · 지금 찍으세요", "")
        }
        val s = bestBox.w
        val dx = bestBox.cx - 0.5f
        val dy = bestBox.cy - 0.5f
        val dir = if (abs(dx) < 0.05f && abs(dy) < 0.05f) "" else if (abs(dx) >= abs(dy)) (if (dx < 0) "왼쪽" else "오른쪽") else (if (dy < 0) "위" else "아래")
        val far = abs(dx) > 0.25f || abs(dy) > 0.25f
        val hint: Hint
        val msg: String
        when {
            s > 1.06f -> {
                hint = Hint.STEP_BACK
                msg = if (dir.isEmpty() || !far) "뒤로 물러나거나 줌아웃" else "${dirTo(dir)} 돌리고 뒤로 물러나세요"
            }
            s < 0.9f -> {
                hint = Hint.ZOOM_IN
                val z = "약 %.1f배".format(1f / s)
                msg = if (dir.isEmpty()) "박스만큼 확대 · $z" else "${dirTo(dir)} 옮기며 박스만큼 확대 · $z"
            }
            else -> {
                hint = Hint.MOVE
                msg = "카메라를 ${dirTo(dir)}" + if (far) "" else " 살짝"
            }
        }
        return CompositionResult(bestBox, false, hint, best, full, sub, msg, reasonFor(sub, fullT, bestT, useHorizon, picked = true, box = bestBox))
    }

    /**
     * 잘 찍은 사진으로 배운 점수로 박스를 고른다: 대상이 무엇인지(사람·동물·음식 …), 어디에 얼마나 큰지,
     * 배경에 무엇이 있는지(다른 물체, 가장자리 잡동사니, 빈 공간, 수평선, 하늘·바닥 밝기, 대칭)를 함께 본다.
     * 미리 정한 비율(1/3 선, 크기 표)은 쓰지 않는다.
     */
    /**
     * 배운 구도 점수로 박스 찾기. 고른 대상(auto=false)과 자동 구도(auto=true, 알아서 찾은 주인공) 둘 다 —
     * 화면 밖으로 넓힌 박스(뒤로 물러나기)까지 같은 방식으로 본다.
     */
    private fun frameLearned(inp: Input, sub: Subject, model: FramingModel, auto: Boolean): CompositionResult {
        val ctx = FrameCtx(inp.sal, inp.det, inp.scene, inp.horizon, inp.aspect)
        val fr = LearnedFramer(model, ctx, sub)
        val found = fr.search(SUBJ_SCALES_LEARNED)
        val full = fr.score(RectN.FULL)
        var bestBox = found.box
        var best = found.score
        // 이전 박스가 거의 같은 점수면 그대로 둔다 (화면마다 박스가 흔들리지 않게)
        val prev = inp.prev
        if (prev != null && prev.w > 0.2f && prev.w < 2f) {
            val ps = fr.score(prev)
            if (ps >= best - STICK) { bestBox = prev; best = ps }
        }
        val name = sub.label ?: when {
            sub.kind == SubjectKind.FACE || sub.kind == SubjectKind.GROUP -> "인물"
            sub.cls != SubjectClass.UNKNOWN -> sub.cls.ko
            else -> null
        }
        // 화면 잡음(노출·수평선 검출 흔들림)에 점수가 출렁이므로, 나은 정도는 직전 값과 섞어서 본다
        val last = inp.last
        val pg = last?.gain
        val gain = if (pg != null) GAIN_SMOOTH * pg + (1f - GAIN_SMOOTH) * (best - full) else best - full
        // 유지 ↔ 제안이 화면마다 뒤바뀌지 않게: 직전이 "구도 좋아요"였으면 더 확실할 때만 바꾸자고 하고,
        // 바꾸자고 하던 중이면 조금 덜 확실해도 이어 간다 (prev = 직전 박스, 유지였으면 화면 전체)
        val m0 = model.keepMargin * (if (auto) AUTO_MARGIN else 1f)
        // 직전 상태: 직전 결과가 있으면 그것 (자이로로 옮긴 prev 는 카메라가 움직이면 화면 전체와 달라 보일 수 있다)
        val hist = inp.live || last != null || prev != null
        val wasKeep = last?.keep ?: (prev == null || prev.iou(RectN.FULL) > 0.86f)
        val margin = when {
            !hist -> m0
            wasKeep -> m0 * (1f + KEEP_HYST)
            else -> m0 * (1f - KEEP_HYST)
        }
        val nearFull = bestBox.iou(RectN.FULL) > 0.86f
        val want = gain < margin || nearFull
        // 그래도 한 화면만 튀는 건 무시: 바꾸자는 판단이 CONFIRM 화면 이어져야 바꾼다 (박스가 화면 전체와 같아진 건 바로)
        val pend = if (hist && want != wasKeep && !nearFull) (last?.pending ?: 0) + 1 else 0
        val hold = pend in 1 until CONFIRM
        val keep = if (hold) wasKeep else want
        // 바꿨으면 셈을 처음부터 (안 그러면 다음 화면에 바로 되돌아갈 수 있다)
        val pending = if (hold) pend else 0
        if (keep) {
            return CompositionResult(RectN.FULL, true, Hint.GOOD, best, full, sub, "구도 좋아요 · 지금 찍으세요", name ?: "", gain, pending)
        }
        val s = bestBox.w
        val dx = bestBox.cx - 0.5f
        val dy = bestBox.cy - 0.5f
        val dir = if (abs(dx) < 0.05f && abs(dy) < 0.05f) "" else if (abs(dx) >= abs(dy)) (if (dx < 0) "왼쪽" else "오른쪽") else (if (dy < 0) "위" else "아래")
        val far = abs(dx) > 0.25f || abs(dy) > 0.25f
        val hint: Hint
        val msg: String
        // 물러나기 / 확대 / 옮기기 사이도 경계에서 화면마다 바뀌지 않게 직전 안내 쪽에 여유를 준다
        val lh = last?.hint
        val backAt = when (lh) { null -> 1.06f; Hint.STEP_BACK -> 1.06f - HINT_HYST; else -> 1.06f + HINT_HYST }
        val zoomAt = when (lh) { null -> 0.9f; Hint.ZOOM_IN -> 0.9f + HINT_HYST; else -> 0.9f - HINT_HYST }
        when {
            s > backAt -> {
                hint = Hint.STEP_BACK
                msg = if (dir.isEmpty() || !far) "뒤로 물러나거나 줌아웃" else "${dirTo(dir)} 돌리고 뒤로 물러나세요"
            }
            s < zoomAt -> {
                hint = Hint.ZOOM_IN
                val z = "약 %.1f배".format(1f / s)
                msg = if (dir.isEmpty()) "박스만큼 확대 · $z" else "${dirTo(dir)} 옮기며 박스만큼 확대 · $z"
            }
            else -> {
                hint = Hint.MOVE
                msg = "카메라를 ${dirTo(dir)}" + if (far) "" else " 살짝"
            }
        }
        val why0 = learnedReason(fr.mainReason(RectN.FULL, bestBox), sub, bestBox, ctx)
        // 자동 구도는 사용자가 대상을 고른 게 아니라 "주인공"이라고 부른다
        val why = if (auto) why0.replace("대상", "주인공") else why0
        val reason = if (name != null) "$name · $why" else why
        return CompositionResult(bestBox, false, hint, best, full, sub, msg, reason, gain, pending)
    }

    /** 배운 점수에서 가장 크게 작용한 묶음 → 짧은 이유 */
    private fun learnedReason(group: String, sub: Subject, box: RectN, ctx: FrameCtx): String {
        val u = (sub.keyX - box.l) / box.w
        return when (group) {
            "place" -> if (sub.kind == SubjectKind.FACE && abs(sub.yaw) > 12f && sign(sub.yaw) * (0.5f - u) > 0.06f) "바라보는 쪽에 여백"
                else placeText(sub, box).replace("주인공", "대상")
            "size" -> if (box.w < 1f) "대상을 더 크게" else "주변을 더 담아서"
            "cut" -> "대상이 잘리지 않게"
            "space" -> {
                val left = sub.box.l - box.l
                val right = box.r - sub.box.r
                if (abs(left - right) > 0.12f * box.w) "빈 공간 쪽에 여유" else "배경 균형 맞추기"
            }
            "clutter" -> "가장자리 잡동사니 빼기"
            "horizon" -> {
                val hz = ctx.hz
                if (hz == null) "하늘·바닥 비율 맞추기" else {
                    val hv = (hz.y - box.t) / box.h
                    when {
                        hv in 0.24f..0.43f -> "수평선을 위쪽 1/3에"
                        hv in 0.57f..0.76f -> "수평선을 아래쪽 1/3에"
                        else -> "수평선 높이 맞추기"
                    }
                }
            }
            "symmetry" -> "대칭이라 가운데에"
            "others" -> "다른 물체가 잘리지 않게"
            else -> placeText(sub, box).replace("주인공", "대상")
        }
    }

    private fun dirTo(d: String) = when (d) { "위" -> "위로"; "아래" -> "아래로"; "" -> "가운데로"; else -> "${d}으로" }

    private fun reasonFor(sub: Subject?, a: Terms, b: Terms, hz: Boolean, picked: Boolean = false, box: RectN? = null): String {
        val r = reasonFor0(sub, a, b, hz, box)
        return if (picked) r.replace("주인공", "대상").replace("피사체", "대상").replace("빈 공간 줄이기", "대상을 더 크게") else r
    }

    private fun reasonFor0(sub: Subject?, a: Terms, b: Terms, hz: Boolean, box: RectN?): String {
        val w = weights
        val d = listOf(
            "place" to (b.place - a.place) * w.place,
            "size" to (b.size - a.size) * w.size,
            "cut" to (a.cut - b.cut) * w.cut,
            "edge" to (a.edge - b.edge) * w.edge,
            "horizon" to (b.horizon - a.horizon) * w.horizon,
        ).maxBy { it.second }
        return when (d.first) {
            "place" -> when (sub?.kind) {
                SubjectKind.FACE -> "눈높이를 위쪽 1/3 선에"
                SubjectKind.GROUP -> "인물들을 가운데로"
                SubjectKind.FOOD -> "음식을 중심에"
                null -> "균형 맞추기"
                else -> placeText(sub, box)
            }
            "size" -> when (sub?.kind) {
                SubjectKind.FACE, SubjectKind.GROUP -> "인물을 더 크게"
                SubjectKind.FOOD -> "음식을 화면 가득"
                else -> "빈 공간 줄이기"
            }
            "cut" -> sub?.let { cutReason(it) } ?: "가장자리 잘림 피하기"
            "edge" -> "가장자리 잡동사니 빼기"
            "horizon" -> if (hz) "수평선을 1/3 높이에" else "균형 맞추기"
            else -> ""
        }
    }

    /** 새 박스 안에서 주인공이 실제로 가는 자리대로 말한다 (1/3 선 / 가운데 / 그 밖) */
    private fun placeText(sub: Subject, box: RectN?): String {
        if (box == null || box.w <= 0f || box.h <= 0f) return "주인공 자리 잡기"
        val u = (sub.keyX - box.l) / box.w
        val v = (sub.keyY - box.t) / box.h
        fun third(t: Float) = abs(t - 1f / 3f) < 0.07f || abs(t - 2f / 3f) < 0.07f
        return when {
            third(u) || third(v) -> "주인공을 1/3 지점에"
            abs(u - 0.5f) < 0.09f && abs(v - 0.5f) < 0.12f -> "주인공을 가운데에"
            abs(u - 0.5f) < 0.09f -> "주인공을 가운데 줄에"
            else -> "주인공 자리 잡기"
        }
    }

    private fun cutReason(s: Subject) = when (s.kind) {
        SubjectKind.FACE, SubjectKind.GROUP -> "얼굴이 잘리지 않게"
        else -> "피사체가 잘리지 않게"
    }

    private fun score(W: RectN, inp: Input, sub: Subject?, items: List<CutItem>, useHorizon: Boolean, t: Terms, picked: Boolean = false): Float {
        val w = weights
        val s = W.w
        val sal = inp.sal
        t.place = 0f; t.size = 0f; t.cut = 0f; t.mass = 0f; t.edge = 0f; t.horizon = 0f
        if (sub != null) {
            val u = (sub.keyX - W.l) / s
            val v = (sub.keyY - W.t) / s
            var p = placeGrid(sub.kind).at(u, v)
            if (sub.kind == SubjectKind.FACE && abs(sub.yaw) > 12f) {
                // 바라보는 쪽에 여백 (yaw>0: 오른쪽을 봄 → 인물은 왼쪽에)
                val lead = (sign(sub.yaw) * (0.5f - u) * 3f).coerceIn(-1f, 1f)
                p *= 1f + 0.35f * lead
            }
            t.place = p
            t.size = sizeHist(sub.kind).at(sub.size / s)
        }
        for (it in items) {
            val bw = it.box.w
            val bh = it.box.h
            if (bw <= 0f || bh <= 0f) continue
            val inside = if (it.sideOnly) {
                val iw = min(it.box.r, W.r) - max(it.box.l, W.l)
                (iw / bw).coerceIn(0f, 1f)
            } else it.box.inter(W) / (bw * bh)
            if (inside >= 0.97f) continue
            t.cut += when {
                inside <= 0.02f -> if (it.primary) it.weight * 1.2f else 0f
                inside < 0.3f -> it.weight * 0.6f          // 조금만 걸쳐서 튀어나옴
                else -> it.weight * min(1f, (1f - inside) * 3.5f)
            }
        }
        if (sal.total > 1e-3) {
            val inFrameW = W.clip01()
            val m = (sal.mass(inFrameW) / sal.total).toFloat()
            t.mass = sqrt(m)
            // 가장자리 띠의 밀도가 평균보다 높으면 감점
            val band = 0.06f * s
            val inner = RectN(W.l + band, W.t + band, W.r - band, W.b - band).clip01()
            val edgeMass = (sal.mass(inFrameW) - sal.mass(inner)).toFloat()
            val bandArea = max(1e-4f, inFrameW.area - inner.area)
            val dens = edgeMass / bandArea
            val avg = sal.total.toFloat() // 프레임 넓이(=1)당 평균 질량
            t.edge = ((dens / max(1e-4f, avg)) - 0.8f).coerceIn(0f, 2f)
        }
        if (useHorizon && inp.horizon != null) {
            val hv = (inp.horizon.y - W.t) / s
            t.horizon = priors.horizon.at(hv)
        }
        val inFrac = W.inter(RectN.FULL) / W.area
        t.out = 1f - inFrac
        t.zoom = if (picked) (if (s < 1f) 1f - s else (s - 1f) * 1.6f) else 1f - s
        t.stab = if (inp.prev != null) 1f - W.iou(inp.prev) else 0f
        // 고른 대상 모드: 카메라를 돌리는 건 괜찮다 (화면 밖 감점 약하게), 화면 밖 시선 정보는 모르니 질량은 반만
        val outW = if (picked) 0.35f else w.out
        val massW = if (picked) w.mass * 0.5f else w.mass
        return w.place * t.place + w.size * t.size - w.cut * t.cut + massW * t.mass - w.edge * t.edge +
            w.horizon * t.horizon - outW * t.out - w.zoom * t.zoom - w.stab * t.stab
    }

    private fun placeGrid(k: SubjectKind) = when (k) {
        SubjectKind.FACE -> priors.facePlace
        SubjectKind.GROUP -> priors.groupPlace
        SubjectKind.OBJECT -> priors.objPlace
        SubjectKind.FOOD -> priors.foodPlace
        SubjectKind.SALIENT -> priors.salPlace
    }

    private fun sizeHist(k: SubjectKind) = when (k) {
        SubjectKind.FACE -> priors.faceSize
        SubjectKind.GROUP -> priors.groupSize
        SubjectKind.OBJECT -> priors.objSize
        SubjectKind.FOOD -> priors.foodSize
        SubjectKind.SALIENT -> priors.salSize
    }

    companion object {
        val SCALES = floatArrayOf(1f, 0.93f, 0.86f, 0.8f, 0.74f, 0.68f, 0.62f, 0.57f, 0.52f, 0.48f)
        /** 고른 대상 모드: 크게 확대 ~ 뒤로 물러나기까지 */
        val SUBJ_SCALES = floatArrayOf(0.3f, 0.35f, 0.4f, 0.45f, 0.5f, 0.56f, 0.62f, 0.68f, 0.75f, 0.82f, 0.9f, 1f, 1.1f, 1.22f, 1.35f, 1.5f)
        /** 배운 점수 검색용 크기 (거친 격자) */
        val SUBJ_SCALES_LEARNED = floatArrayOf(0.3f, 0.34f, 0.38f, 0.43f, 0.48f, 0.54f, 0.6f, 0.67f, 0.75f, 0.84f, 0.93f, 1f, 1.1f, 1.22f, 1.36f, 1.52f, 1.7f)
        /** 유지 문턱의 위아래 여유 (화면마다 뒤바뀜 방지) */
        const val KEEP_HYST = 0.2f
        /** 나은 정도를 직전 값과 섞는 비율 */
        const val GAIN_SMOOTH = 0.5f
        /** 유지 ↔ 제안을 바꾸려면 이만큼 화면이 이어서 같은 판단이어야 한다 */
        const val CONFIRM = 2
        /** 물러나기·확대 경계의 여유 (박스 크기 비율) */
        const val HINT_HYST = 0.04f
        /** 자동 구도의 유지 문턱 배율 (lab eval 로 맞춤: 1 = 예전 방식보다 잘 찍은 원본을 더 잘 그대로 두고, 제안 방향도 더 잘 맞음) */
        var AUTO_MARGIN = 1f
        /** 이전 박스 점수가 최고점보다 이만큼 안쪽이면 그대로 둔다 */
        const val STICK = 0.35f
        /** 들어 있는 학습 모델 (없으면 예전 방식) */
        val learned: FramingModel? by lazy { runCatching { LearnedFraming.model() }.getOrNull() }
        val HORIZON_SCENES = setOf(SceneType.LANDSCAPE, SceneType.BEACH, SceneType.SUNSET, SceneType.SNOW)
        /** 대상 없이 보이는 "수평선" 은 거의 벽·책상 모서리인 장면 */
        val NO_HORIZON_SCENES = setOf(
            SceneType.INDOOR, SceneType.DOCUMENT, SceneType.OBJECT, SceneType.FOOD,
            SceneType.PORTRAIT, SceneType.GROUP, SceneType.PET,
        )

        /** 주인공 고르기: 얼굴 > 사물 > 눈에 띄는 영역. lab 과 앱이 같은 규칙을 쓴다. */
        fun pickSubject(inp: Input): Subject? = pickSubject(inp.det, inp.sal, inp.scene, inp.aspect)

        /**
         * size 는 화면 비율에 무관한 크기: 얼굴 = 얼굴높이/√(넓이), 단체 = 묶음폭/√(넓이), 그 외 = √(넓이 비율).
         */
        fun pickSubject(det: Detections, sal: SaliencyMap, scene: SceneType, aspect: Float): Subject? {
            val sa = sqrt(aspect)
            val faces = det.faces.filter { it.conf >= 0.45f && it.box.h >= 0.04f }.sortedByDescending { it.box.h }
            if (faces.isNotEmpty()) {
                val big = faces[0]
                val sig = faces.filter { it.box.h >= big.box.h * 0.5f }
                if (sig.size >= 2) {
                    var box = sig[0].box
                    for (f in sig) box = box.union(f.box)
                    val kx = sig.map { it.box.cx }.average().toFloat()
                    val ky = sig.map { it.box.t + 0.4f * it.box.h }.average().toFloat()
                    return Subject(SubjectKind.GROUP, box, kx, ky, box.w * sa)
                }
                val b = big.box
                return Subject(SubjectKind.FACE, b, b.cx, b.t + 0.4f * b.h, b.h / sa, big.yaw)
            }
            val food = scene == SceneType.FOOD
            val objs = det.objects.filter { it.conf >= 0.3f && it.box.clip01().area >= 0.008f && it.box.clip01().area <= 0.85f }
            if (objs.isNotEmpty()) {
                fun objScore(ob: Obj): Float {
                    val r = ob.box.clip01()
                    val dens = if (sal.total > 0) (sal.mass(r) / sal.total).toFloat() / max(0.02f, r.area) else 1f
                    val cd = abs(r.cx - 0.5f) + abs(r.cy - 0.5f)
                    // 화면 가장자리에 붙은 물체는 주인공일 가능성이 낮다
                    val touch = (if (ob.box.l < 0.01f) 1 else 0) + (if (ob.box.r > 0.99f) 1 else 0) +
                        (if (ob.box.t < 0.01f) 1 else 0) + (if (ob.box.b > 0.99f) 1 else 0)
                    val edge = when (touch) { 0 -> 1f; 1 -> 0.55f; else -> 0.3f }
                    return ob.conf * sqrt(r.area) * (0.3f + min(2.5f, dens)) * (1f - 0.35f * cd) * edge
                }
                val ranked = objs.map { it to objScore(it) }.sortedByDescending { it.second }
                val top = ranked[0]
                var box = top.first.box
                if (food) {
                    // 음식은 접시 전체 배치가 주인공 → 비슷한 무게의 음식들을 묶는다
                    for ((o, sc) in ranked.drop(1)) if (sc >= top.second * 0.25f && o.box.clip01().area < 0.6f) box = box.union(o.box)
                } else {
                    // 바로 붙어 있는 비슷한 물체(같은 종류)는 하나로
                    for ((o, sc) in ranked.drop(1)) {
                        if (sc < top.second * 0.6f) continue
                        val gap = max(max(o.box.l - box.r, box.l - o.box.r), max(o.box.t - box.b, box.t - o.box.b))
                        if (gap < 0.04f && (o.label == null || o.label == top.first.label)) box = box.union(o.box)
                    }
                }
                val b = box.clip01()
                return Subject(if (food) SubjectKind.FOOD else SubjectKind.OBJECT, box, b.cx, b.cy, sqrt(b.area))
            }
            val reg = sal.mainRegion() ?: return null
            if (reg.box.area > 0.7f) return null
            // 가로로 길게 걸친 띠(노을빛 수평선, 산 능선)는 주인공이 아니라 배경 → 수평선 규칙에 맡긴다
            val pxW = reg.box.w * aspect
            if (reg.box.w > 0.6f && pxW > 3.5f * reg.box.h) return null
            // 눈에 띄는 정도: 덩어리가 전체 시선의 얼마나 차지하고, 주변보다 얼마나 진한가
            val massFrac = (reg.mass / sal.total).toFloat()
            val inside = sal.mass(reg.box).toFloat() / max(1e-4f, reg.box.area)
            val outside = (sal.total - sal.mass(reg.box)).toFloat() / max(1e-4f, 1f - reg.box.area)
            val contrast = inside / max(1e-4f, outside)
            val wide = scene in setOf(SceneType.LANDSCAPE, SceneType.SNOW, SceneType.BEACH, SceneType.SUNSET, SceneType.NIGHT, SceneType.CITY)
            val needMass = if (wide) 0.42f else 0.3f
            val needContrast = if (wide) 3.2f else 2.4f
            if (massFrac < needMass || contrast < needContrast) return null
            return Subject(if (food) SubjectKind.FOOD else SubjectKind.SALIENT, reg.box, reg.cx, reg.cy, sqrt(reg.box.area))
        }

        fun cutItems(inp: Input, sub: Subject?): List<CutItem> {
            val list = ArrayList<CutItem>()
            for (f in inp.det.faces) {
                if (f.conf < 0.45f || f.box.h < 0.03f) continue
                val b = f.box
                val primary = sub != null && (sub.kind == SubjectKind.FACE || sub.kind == SubjectKind.GROUP) && sub.box.inter(b) > 0.5f * b.area
                // 머리카락까지 조금 넓게
                val head = RectN(b.l - 0.1f * b.w, b.t - 0.25f * b.h, b.r + 0.1f * b.w, b.b + 0.05f * b.h)
                list.add(CutItem(head, if (primary) 1.4f else 0.7f, primary))
                // 몸통: 좌우로만 잘리지 않게
                val body = RectN(b.cx - 1.4f * b.w, b.b, b.cx + 1.4f * b.w, b.b + 3f * b.h)
                list.add(CutItem(body, if (primary) 0.35f else 0.15f, false, sideOnly = true))
            }
            for (o in inp.det.objects) {
                if (o.conf < 0.3f) continue
                val primary = sub != null && sub.kind in setOf(SubjectKind.OBJECT, SubjectKind.FOOD) && o.box.iou(sub.box) > 0.7f
                list.add(CutItem(o.box, if (primary) 1.0f else 0.4f, primary))
            }
            if (sub != null && sub.kind != SubjectKind.FACE && sub.kind != SubjectKind.GROUP && list.none { it.primary }) {
                // 눈에 띄는 영역/묶음 피사체 자체도 잘리지 않게
                list.add(CutItem(sub.box, if (sub.kind == SubjectKind.SALIENT) 0.6f else 0.9f, true))
            }
            return list
        }
    }
}
