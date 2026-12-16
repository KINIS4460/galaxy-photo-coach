package kr.photocoach.app.vision

import android.util.Log
import kr.photocoach.core.Img
import kr.photocoach.core.RectN
import kr.photocoach.core.SubjectClass

/**
 * 화면의 한 부분이 무엇인지 (갈래 + 한국어 이름 + 확신도).
 * 인식 모델(Recognizer)이 있으면 그것으로, 없으면 ML Kit 이미지 라벨을 그 부분만 잘라서 본다.
 * names / name = 작은 모델 (빠름), nameBest = 큰 모델을 불러 뒀으면 그것으로 (정확).
 * exec 스레드에서만.
 */
object Namer {
    class Naming(
        val cls: SubjectClass,
        /** 구체적인 이름 (모를 때 null) */
        val name: String?,
        val conf: Float,
        val labels: String = "",
        /** 벽·바닥·천장·하늘·산처럼 배경인 곳 (둘러보기에서 뺀다) */
        val bg: Boolean = false,
        /** 그중 벽·바닥·천장·문 같은 실내 면 ("구도 좋아요" 를 막는다 — 풍경은 막지 않음) */
        val surface: Boolean = false,
        /** 이름은 모르겠고 배경 쪽에 가까운 것 (둘러보기에서 뺀다) */
        val vague: Boolean = false,
    )

    val NONE = Naming(SubjectClass.UNKNOWN, null, 0f)

    /** 이름을 붙일 만큼 확신 (가장 그럴듯한 이름의 확률) */
    private const val NAME_MIN = 0.22f
    /** 갈래(사람·음식·물건 …)를 정할 만큼 확신 (같은 갈래 이름들의 확률 합) */
    private const val CLASS_MIN = 0.45f
    /** 배경으로 볼 만큼 (배경 낱말들의 확률 합) */
    private const val BG_MIN = 0.5f
    /** 이름을 모를 때 이만큼만 배경 같아도 뺀다 */
    private const val VAGUE_BG = 0.2f

    fun name(d: Detectors, img: Img, box: RectN): Naming = names(d, img, listOf(box))[0]

    /**
     * 한 부분을 가장 정확하게 (직접 고르기): 큰 모델로 — 불러 오는 중이면 waitMs 까지 기다린다.
     * 큰 모델이 없으면 (못 불렀거나 메모리가 모자라면) name 과 같게.
     */
    fun nameBest(d: Detectors, img: Img, box: RectN, waitMs: Long = 0): Naming {
        val big = Recognizer.bigReady ?: if (waitMs > 0) Recognizer.awaitBig(waitMs) else null
        val b = box.clip01()
        if (big != null && b.w * img.w >= 12f && b.h * img.h >= 12f) {
            try {
                return fromGuess(big.classify(img, listOf(box))[0])
            } catch (t: Throwable) {
                Log.w(Detectors.TAG, "recog: big classify", t)
            }
        }
        return name(d, img, box)
    }

    fun names(d: Detectors, img: Img, boxes: List<RectN>): List<Naming> {
        if (boxes.isEmpty()) return emptyList()
        val r = Recognizer.ready
        if (r != null) {
            val ok = boxes.map { it.clip01() }.map { it.w * img.w >= 12f && it.h * img.h >= 12f }
            val gs = try {
                r.classify(img, boxes.filterIndexed { i, _ -> ok[i] })
            } catch (t: Throwable) {
                Log.w(Detectors.TAG, "recog: classify", t)
                null
            }
            if (gs != null) {
                // 너무 작아서 못 본 자리는 NONE
                val iter = gs.iterator()
                return ok.map { good -> if (good) fromGuess(iter.next()) else NONE }
            }
        }
        return boxes.map { mlkit(d, img, it) }
    }

    fun fromGuess(g: Recognizer.Guess): Naming {
        val bg = g.bgP >= BG_MIN || (g.word.bg && g.p >= 0.3f)
        val (topCls, topP) = g.topGroup
        val cls = if (bg) SubjectClass.UNKNOWN else if (topP >= CLASS_MIN) topCls else if (g.p >= NAME_MIN) g.word.cls else SubjectClass.UNKNOWN
        // 이름의 갈래가 확실한 갈래와 다르면 (물건 쪽이 확실한데 1등 이름은 '소주') 그 이름은 믿지 않는다 → 갈래 이름만
        val clash = topP >= CLASS_MIN && topCls != SubjectClass.UNKNOWN && g.word.cls != topCls
        val name = if (!bg && !g.word.bg && g.p >= NAME_MIN && !clash) g.word.ko else null
        val surface = g.surfaceP >= BG_MIN || (g.word.surface && g.p >= 0.3f)
        val vague = !bg && name == null && (g.word.bg || g.bgP >= VAGUE_BG)
        return Naming(cls, name, g.p, g.toString(), bg, surface, vague)
    }

    private fun mlkit(d: Detectors, img: Img, box: RectN): Naming {
        val b = box.clip01()
        val pw = 0.12f * b.w
        val ph = 0.12f * b.h
        val x0 = ((b.l - pw).coerceIn(0f, 1f) * img.w).toInt()
        val y0 = ((b.t - ph).coerceIn(0f, 1f) * img.h).toInt()
        val x1 = ((b.r + pw).coerceIn(0f, 1f) * img.w).toInt()
        val y1 = ((b.b + ph).coerceIn(0f, 1f) * img.h).toInt()
        if (x1 - x0 < 24 || y1 - y0 < 24) return NONE
        val bmp = img.crop(x0, y0, x1 - x0, y1 - y0).toBitmap()
        val labels = try { d.subjectLabels(bmp) } finally { bmp.recycle() }
        val (cls, nm, conf) = SubjectClass.fromLabelsScored(labels)
        return Naming(cls, nm, conf, labels.take(5).joinToString { "${it.text} %.2f".format(it.conf) })
    }

    /** ML Kit 물체 검출의 큰 갈래 → 대상 갈래 */
    fun coarseClass(label: String?): SubjectClass = when (label) {
        "Food" -> SubjectClass.FOOD
        "Plant" -> SubjectClass.PLANT
        "Place" -> SubjectClass.BUILDING
        else -> SubjectClass.THING
    }

    /** ML Kit 물체 검출의 큰 갈래 이름 → 보여 줄 말 */
    fun objectName(label: String?, cls: SubjectClass): String = when (label) {
        "Food" -> "음식"
        "Plant" -> "식물"
        "Place" -> "장소"
        "Fashion good" -> "패션 소품"
        "Home good" -> "물건"
        else -> if (cls != SubjectClass.UNKNOWN) cls.ko else "물건"
    }
}
