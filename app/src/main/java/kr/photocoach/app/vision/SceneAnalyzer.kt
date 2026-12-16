package kr.photocoach.app.vision

import android.graphics.Bitmap
import android.os.SystemClock
import kr.photocoach.core.ColorAnalyzer
import kr.photocoach.core.ColorGrader
import kr.photocoach.core.ColorStats
import kr.photocoach.core.CompositionEngine
import kr.photocoach.core.CompositionResult
import kr.photocoach.core.Detections
import kr.photocoach.core.GradeParams
import kr.photocoach.core.Horizon
import kr.photocoach.core.HorizonDetector
import kr.photocoach.core.Lut3D
import kr.photocoach.core.RectN
import kr.photocoach.core.Img
import kr.photocoach.core.Saliency
import kr.photocoach.core.SaliencyMap
import kr.photocoach.core.SceneClassifier
import kr.photocoach.core.SceneLabel
import kr.photocoach.core.SceneType

/**
 * 한 장면(카메라 화면 한 컷 또는 사진 한 장)을 분석: 얼굴·물체·장면 → 구도 추천 + 색감 보정 계획.
 * 카메라 화면용(live)은 장면 판정을 시간에 걸쳐 부드럽게 해서 깜빡이지 않게 한다.
 */
class SceneAnalyzer(private val det: Detectors) {
    private val engine = CompositionEngine()
    private var labels: List<SceneLabel> = emptyList()
    private var labelsAt = 0L
    private val votes = HashMap<SceneType, Float>()
    private var scene = SceneType.GENERAL
    private var prevBox: RectN? = null
    /** 직전 구도 결과 (고른 대상 / 자동 구도 따로 — 모드가 바뀌면 처음부터) */
    private var lastComp: CompositionResult? = null
    /** 직전 화면의 수평선 (실시간) */
    private var prevHorizon: Horizon? = null
    private var gainLock = false

    class Result(
        /** 분석한 그림 (세운 것) */
        val img: Img,
        val det: Detections,
        val stats: ColorStats,
        val scene: SceneType,
        val comp: CompositionResult?,
        val horizon: Horizon?,
        val grade: GradeParams?,
        val lut: Lut3D?,
        val before: Bitmap?,
        val after: Bitmap?,
    )

    fun reset() {
        votes.clear(); scene = SceneType.GENERAL; prevBox = null; lastComp = null; prevHorizon = null; labelsAt = 0L
    }

    /**
     * @param bmp 똑바로 세운 분석용 이미지 (긴 변 ≤ 720)
     * @param ignore 분석에서 뺄 곳 (카메라 버튼, 우리가 그린 표시) — bmp 기준 정규화 좌표
     */
    fun analyze(
        bmp: Bitmap,
        ignore: List<RectN>,
        wantComp: Boolean,
        wantColor: Boolean,
        strength: Float,
        live: Boolean,
        lutSize: Int = 17,
        thumbSide: Int = 0,
        /** 고른 대상 모드: 이번 화면에서 대상 위치를 찾아 주는 함수 (null 이면 보통 구도) */
        lockFn: ((Img, Detections) -> SubjectLock.Tracked?)? = null,
    ): Result {
        val now = SystemClock.uptimeMillis()
        fun masked(b: RectN) = ignore.any { m -> b.area > 0f && b.inter(m) / b.area > 0.5f }
        val faces = det.faces(bmp).filterNot { masked(it.box) }
        // 고른 대상을 따라가는 동안(lockFn)에는 물체 목록을 쓰지 않으므로 찾지 않는다 (그만큼 빨리 따라간다)
        val objs = if (wantComp && lockFn == null) det.objects(bmp).filterNot { masked(it.box) } else emptyList()
        if (!live || now - labelsAt > 1500) {
            labels = det.labels(bmp)
            labelsAt = now
        }
        val dets = Detections(faces, objs, labels)
        val img = bmp.toImg()
        val stats = ColorAnalyzer.analyze(img)
        val sc = SceneClassifier.classify(dets, stats.meanL, stats.warmSky)
        val sceneNow = if (live) smoothScene(sc) else sc.type

        var comp: CompositionResult? = null
        var horizon: Horizon? = null
        if (wantComp) {
            val small = img.fit(128)
            val ig = grid(small.w, small.h, ignore)
            val sal = Saliency.compute(small, ig)
            horizon = HorizonDetector.detect(sal.L, sal.w, sal.h, ig, if (live) prevHorizon else null)
            if (live) prevHorizon = horizon
            if (lockFn != null) {
                // 고른 대상: 위치만 따라간다. 구도는 고를 때 한 번 정해 둔 것 (화면마다 다시 계산하면 박스가 이리저리 옮겨 다님)
                gainLock = true
                lockFn(img, dets)
                lastComp = null
                prevBox = null
            } else {
                if (gainLock) { lastComp = null; gainLock = false }
                val c = engine.analyze(
                    CompositionEngine.Input(sal, dets, sceneNow, horizon, img.w.toFloat() / img.h,
                        if (live) prevBox else null, if (live) lastComp else null, live)
                )
                comp = c
                lastComp = if (live) c else null
                // 유지였으면 화면 전체를 넘긴다 → 다음 화면에서 "계속 유지" 쪽으로 조금 더 기운다
                if (live) prevBox = if (c.keep) RectN.FULL else c.box
            }
        }

        var grade: GradeParams? = null
        var lut: Lut3D? = null
        var before: Bitmap? = null
        var after: Bitmap? = null
        if (wantColor) {
            grade = ColorGrader.plan(stats, sceneNow, strength, faces.isNotEmpty())
            lut = ColorGrader.buildLut(grade, lutSize)
            if (thumbSide > 0) {
                val th = img.fit(thumbSide)
                before = th.toBitmap()
                after = lut.applied(th).toBitmap()
            }
        }
        return Result(img, dets, stats, sceneNow, comp, horizon, grade, lut, before, after)
    }

    /** 대상 고르기 화면용: 멈춘 한 컷의 얼굴·물체·눈에 띄는 곳 (ig = 분석에서 뺄 곳, sal 격자 기준) */
    class PickInfo(val img: Img, val det: Detections, val sal: SaliencyMap, val scene: SceneType, val ig: BooleanArray? = null)

    fun pickInfo(bmp: Bitmap, ignore: List<RectN>): PickInfo {
        fun masked(b: RectN) = ignore.any { m -> b.area > 0f && b.inter(m) / b.area > 0.5f }
        val faces = det.faces(bmp).filterNot { masked(it.box) }
        val objs = det.objects(bmp).filterNot { masked(it.box) }
        val dets = Detections(faces, objs, labels)
        val img = bmp.toImg()
        val small = img.fit(128)
        val ig = grid(small.w, small.h, ignore)
        val sal = Saliency.compute(small, ig)
        return PickInfo(img, dets, sal, scene, ig)
    }

    /**
     * 둘러보기 한 컷: pickInfo 와 같지만 장면 라벨·장면 종류를 그 방향 화면으로 새로 본다
     * (실시간 화면의 부드럽게 한 판정과 섞지 않는다).
     */
    fun scanInfo(bmp: Bitmap, ignore: List<RectN>): PickInfo {
        fun masked(b: RectN) = ignore.any { m -> b.area > 0f && b.inter(m) / b.area > 0.5f }
        val faces = det.faces(bmp).filterNot { masked(it.box) }
        val objs = det.objects(bmp).filterNot { masked(it.box) }
        val lab = det.labels(bmp)
        val dets = Detections(faces, objs, lab)
        val img = bmp.toImg()
        val stats = ColorAnalyzer.analyze(img)
        val sc = SceneClassifier.classify(dets, stats.meanL, stats.warmSky).type
        val small = img.fit(128)
        val ig = grid(small.w, small.h, ignore)
        val sal = Saliency.compute(small, ig)
        return PickInfo(img, dets, sal, sc, ig)
    }

    /** 고른 순간의 한 컷으로 구도를 한 번 정한다 (대상이 무엇인지, 배경에 무엇이 있는지 보고) */
    fun frameOnce(info: PickInfo, sub: kr.photocoach.core.Subject): CompositionResult {
        val hz = HorizonDetector.detect(info.sal.L, info.sal.w, info.sal.h, info.ig, null)
        return engine.frameSubject(CompositionEngine.Input(info.sal, info.det, info.scene, hz, info.img.w.toFloat() / info.img.h), sub)
    }

    private fun smoothScene(sc: SceneClassifier.Result): SceneType {
        for (k in votes.keys.toList()) votes[k] = votes[k]!! * 0.6f
        for ((k, v) in sc.votes) votes[k] = (votes[k] ?: 0f) + v * 0.4f
        val best = votes.maxByOrNull { it.value }
        val cur = votes[scene] ?: 0f
        val cand = if (best == null || best.value < 0.45f) SceneType.GENERAL else best.key
        if (cand != scene) {
            val candV = if (cand == SceneType.GENERAL) 0.45f else (votes[cand] ?: 0f)
            if (scene == SceneType.GENERAL || candV > cur + 0.1f || cur < 0.3f) scene = cand
        }
        return scene
    }

    private fun grid(w: Int, h: Int, rects: List<RectN>): BooleanArray? {
        if (rects.isEmpty()) return null
        val g = BooleanArray(w * h)
        var any = false
        for (r in rects) {
            val x0 = (r.l * w).toInt().coerceIn(0, w)
            val x1 = (r.r * w + 0.999f).toInt().coerceIn(0, w)
            val y0 = (r.t * h).toInt().coerceIn(0, h)
            val y1 = (r.b * h + 0.999f).toInt().coerceIn(0, h)
            for (y in y0 until y1) for (x in x0 until x1) { g[y * w + x] = true; any = true }
        }
        return if (any) g else null
    }
}
