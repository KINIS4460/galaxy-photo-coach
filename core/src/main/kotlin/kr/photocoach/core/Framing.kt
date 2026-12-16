package kr.photocoach.core

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.tanh

/** 고른 대상이 무엇인지 — 구도를 배울 때 대상 종류로 쓴다. */
enum class SubjectClass(val ko: String) {
    PERSON("사람"), ANIMAL("동물"), FOOD("음식"), PLANT("꽃·식물"), VEHICLE("탈것"),
    BUILDING("건물"), THING("물건"), UNKNOWN("대상");

    companion object {
        private val COCO: Map<String, SubjectClass> = buildMap {
            put("person", PERSON)
            for (a in listOf("bird", "cat", "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe")) put(a, ANIMAL)
            for (a in listOf("banana", "apple", "sandwich", "orange", "broccoli", "carrot", "hot dog", "pizza", "donut", "cake")) put(a, FOOD)
            put("potted plant", PLANT); put("vase", PLANT)
            for (a in listOf("bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat")) put(a, VEHICLE)
        }

        /** PC 학습용 검출기(COCO 이름) → 갈래. 모르는 물건은 THING. */
        fun fromCoco(label: String?): SubjectClass = if (label == null) UNKNOWN else COCO[label] ?: THING

        /** 물체 검출 이름 → 갈래 (앱 ML Kit 물체 검출의 큰 갈래 5개 + lab 검출기의 COCO 이름) */
        fun fromObject(label: String?): SubjectClass = when (label) {
            "Food" -> FOOD
            "Plant" -> PLANT
            "Place" -> BUILDING
            "Fashion good", "Home good" -> THING
            else -> fromCoco(label)
        }

        /** 대상을 고르지 않았을 때 (자동 구도 · lab 학습 자료): 알아서 찾은 주인공이 무엇인지 — 검출 결과와 장면으로 */
        fun of(sub: Subject, det: Detections, scene: SceneType): SubjectClass = when (sub.kind) {
            SubjectKind.FACE, SubjectKind.GROUP -> PERSON
            SubjectKind.FOOD -> FOOD
            SubjectKind.OBJECT -> fromObject(det.objects.filter { it.conf >= 0.3f }.maxByOrNull { it.box.iou(sub.box) }?.label)
            SubjectKind.SALIENT -> when (scene) {
                SceneType.FLOWER -> PLANT
                SceneType.PET -> ANIMAL
                SceneType.CITY -> BUILDING
                else -> UNKNOWN
            }
        }

        /** ML Kit 이미지 라벨 → (갈래, 한국어 이름). 장면 말(하늘·바다 …)은 대상이 아니라 뺀다. */
        private val MLKIT: Map<String, Pair<SubjectClass, String>> = buildMap {
            fun p(c: SubjectClass, vararg kv: String) { var i = 0; while (i < kv.size) { put(kv[i], c to kv[i + 1]); i += 2 } }
            p(PERSON, "Person", "사람", "Human", "사람", "Child", "아이", "Baby", "아기", "Selfie", "사람", "Dude", "사람",
                "Groom", "신랑", "Bride", "신부", "Youth", "사람", "Team", "사람들", "Crowd", "사람들", "Musician", "연주자",
                "Singer", "가수", "Skateboarder", "사람", "Grandparent", "사람", "Smile", "사람", "Beard", "사람", "Hair", "사람")
            p(ANIMAL, "Cat", "고양이", "Dog", "강아지", "Bird", "새", "Horse", "말", "Animal", "동물", "Pet", "반려동물",
                "Bear", "곰", "Cattle", "소", "Bull", "소", "Duck", "오리", "Penguin", "펭귄", "Monkey", "원숭이",
                "Primate", "원숭이", "Turtle", "거북이", "Crocodile", "악어", "Butterfly", "나비", "Insect", "곤충", "Seal", "물개",
                "Waterfowl", "물새", "Herd", "동물들", "Himalayan", "고양이", "Ragdoll", "고양이", "Sphynx", "고양이",
                "Pixie-bob", "고양이", "Shetland sheepdog", "강아지", "Dalmatian", "강아지", "Cairn terrier", "강아지",
                "Basset hound", "강아지", "Shikoku", "강아지", "Cavalier", "강아지", "Pomacentridae", "물고기", "Gerbil", "작은 동물")
            p(FOOD, "Food", "음식", "Fruit", "과일", "Cake", "케이크", "Coffee", "커피", "Cappuccino", "커피", "Bread", "빵",
                "Pizza", "피자", "Sushi", "초밥", "Cookie", "쿠키", "Juice", "주스", "Cola", "음료", "Wine", "와인",
                "Alcohol", "술", "Gelato", "아이스크림", "Cheeseburger", "햄버거", "Hot dog", "핫도그", "Fast food", "음식",
                "Pie", "파이", "Vegetable", "채소", "Meal", "음식", "Lunch", "음식", "Supper", "음식", "Cuisine", "음식",
                "Bento", "도시락", "Pho", "쌀국수", "Couscous", "음식", "Pasteles", "음식", "Icing", "케이크")
            p(PLANT, "Flower", "꽃", "Plant", "식물", "Petal", "꽃", "Flora", "식물", "Flowerpot", "화분", "Branch", "나뭇가지",
                "Twig", "나뭇가지", "Wreath", "화환", "Centrepiece", "꽃장식")
            p(VEHICLE, "Car", "자동차", "Bicycle", "자전거", "Motorcycle", "오토바이", "Boat", "배", "Airplane", "비행기",
                "Aircraft", "비행기", "Airliner", "비행기", "Helicopter", "헬리콥터", "Train", "기차", "Bus", "버스", "Van", "승합차",
                "Vehicle", "차", "Tractor", "트랙터", "Sailboat", "요트", "Speedboat", "보트", "Kayak", "카약", "Canoe", "카누",
                "Rocket", "로켓", "Submarine", "잠수함", "Unicycle", "자전거", "Rickshaw", "인력거", "Skiff", "보트",
                "Brig", "범선", "Clipper", "범선", "Frigate", "배", "Shipwreck", "난파선")
            p(BUILDING, "Building", "건물", "Tower", "탑", "Skyscraper", "고층 건물", "Church", "교회", "Cathedral", "성당",
                "Castle", "성", "Temple", "사원", "Mosque", "모스크", "Palace", "궁전", "Monument", "기념물", "Statue", "동상",
                "Bridge", "다리", "Lighthouse", "등대", "Barn", "헛간", "Ruins", "유적", "Museum", "박물관",
                "Ferris wheel", "관람차", "Stadium", "경기장", "Factory", "공장", "Dam", "댐")
            p(THING, "Cup", "컵", "Toy", "장난감", "Doll", "인형", "Stuffed toy", "인형", "Plush", "인형", "Lego", "레고",
                "Shoe", "신발", "Sneakers", "운동화", "Bag", "가방", "Handbag", "가방", "Glasses", "안경", "Sunglasses", "선글라스",
                "Hat", "모자", "Cap", "모자", "Beanie", "모자", "Clock", "시계", "Mobile phone", "휴대폰", "Computer", "컴퓨터",
                "Television", "TV", "Piano", "피아노", "Musical instrument", "악기", "Chair", "의자", "Couch", "소파",
                "Loveseat", "소파", "Bench", "벤치", "Umbrella", "우산", "Balloon", "풍선", "Necklace", "목걸이", "Bracelet", "팔찌",
                "Bangle", "팔찌", "Ring", "반지", "Jewellery", "장신구", "Lampshade", "조명", "Cushion", "쿠션", "Pillow", "베개",
                "Porcelain", "도자기", "Tableware", "그릇", "Cutlery", "수저", "Cookware and bakeware", "그릇", "Saucer", "그릇",
                "Helmet", "헬멧", "Surfboard", "서핑보드", "Skateboard", "스케이트보드", "Longboard", "보드", "Flag", "깃발",
                "Poster", "포스터", "Newspaper", "신문", "Product", "물건", "Tire", "바퀴", "Wheel", "바퀴", "Desk", "책상",
                "Bunk bed", "침대", "Subwoofer", "스피커", "Sink", "세면대", "Miniature", "미니어처", "Mascot", "인형",
                "Wine glass", "잔", "Scarf", "목도리", "Jacket", "옷", "Dress", "옷", "Jeans", "옷", "Shorts", "옷")
        }

        /** 대상 부분만 잘라 돌린 라벨 → (갈래, 한국어 이름). 아는 말이 없으면 (UNKNOWN, null). */
        fun fromLabels(labels: List<SceneLabel>): Pair<SubjectClass, String?> {
            val (c, n, _) = fromLabelsScored(labels)
            return c to n
        }

        /** fromLabels + 고른 라벨의 확신도 (0..1, 못 찾으면 0) */
        fun fromLabelsScored(labels: List<SceneLabel>): Triple<SubjectClass, String?, Float> {
            var best: Pair<SubjectClass, String>? = null
            var bestC = 0f
            var bestConf = 0f
            for (l in labels) {
                val m = MLKIT[l.text] ?: continue
                // 같은 점수면 구체적인 말(고양이) > 넓은 말(동물)
                val generic = l.text in GENERIC
                val c = l.conf - if (generic) 0.08f else 0f
                if (c > bestC) { bestC = c; best = m; bestConf = l.conf }
            }
            val b = best ?: return Triple(UNKNOWN, null, 0f)
            return Triple(b.first, b.second, bestConf)
        }

        private val GENERIC = setOf("Animal", "Pet", "Food", "Meal", "Plant", "Flora", "Vehicle", "Building", "Product", "Person", "Human")
    }
}

/**
 * 화면 밖은 가장자리 값이 그대로 이어진다고 보는 적분 지도.
 * 박스가 화면 밖으로 나가도 (모르는 곳 = 가장 가까운 화면 끝과 비슷) 합을 매끄럽게 잴 수 있다.
 * 좌표는 픽셀 단위 실수 (0..w, 0..h 밖도 됨).
 */
class ExtMap(val w: Int, val h: Int, v: FloatArray) {
    private val ii = Maps.integral(v, w, h)
    private val colL = DoubleArray(h + 1)
    private val colR = DoubleArray(h + 1)
    private val rowT = DoubleArray(w + 1)
    private val rowB = DoubleArray(w + 1)
    private val cTL = v[0].toDouble()
    private val cTR = v[w - 1].toDouble()
    private val cBL = v[(h - 1) * w].toDouble()
    private val cBR = v[h * w - 1].toDouble()

    init {
        for (y in 0 until h) {
            colL[y + 1] = colL[y] + v[y * w]
            colR[y + 1] = colR[y] + v[y * w + w - 1]
        }
        for (x in 0 until w) {
            rowT[x + 1] = rowT[x] + v[x]
            rowB[x + 1] = rowB[x] + v[(h - 1) * w + x]
        }
    }

    private fun lin(a: DoubleArray, t: Double): Double {
        val n = a.size - 1
        val i = t.toInt().coerceIn(0, n - 1)
        val f = t - i
        return a[i] + (a[i + 1] - a[i]) * f
    }

    /** (0,0)~(x,y) 부호 있는 적분 */
    private fun J(x: Double, y: Double): Double {
        val xc = x.coerceIn(0.0, w.toDouble())
        val yc = y.coerceIn(0.0, h.toDouble())
        val x0 = xc.toInt().coerceIn(0, w - 1)
        val y0 = yc.toInt().coerceIn(0, h - 1)
        val fx = xc - x0
        val fy = yc - y0
        val s = w + 1
        val a = ii[y0 * s + x0]
        val b = ii[y0 * s + x0 + 1]
        val c = ii[(y0 + 1) * s + x0]
        val d = ii[(y0 + 1) * s + x0 + 1]
        var r = a + (b - a) * fx + (c - a) * fy + (a - b - c + d) * fx * fy
        val dx = x - xc
        val dy = y - yc
        if (dx != 0.0) r += dx * lin(if (x < 0) colL else colR, yc)
        if (dy != 0.0) r += dy * lin(if (y < 0) rowT else rowB, xc)
        if (dx != 0.0 && dy != 0.0) r += dx * dy * (if (x < 0) (if (y < 0) cTL else cBL) else (if (y < 0) cTR else cBR))
        return r
    }

    fun sum(x0: Double, y0: Double, x1: Double, y1: Double): Double {
        if (x1 <= x0 || y1 <= y0) return 0.0
        return J(x1, y1) - J(x0, y1) - J(x1, y0) + J(x0, y0)
    }
}

/** 한 화면에서 구도 박스를 고를 때 쓰는 지도들 (화면마다 한 번 만든다). */
class FrameCtx(
    val sal: SaliencyMap,
    val det: Detections,
    val scene: SceneType,
    horizon: Horizon?,
    /** 화면 가로÷세로 */
    val aspect: Float,
) {
    val w = sal.w
    val h = sal.h
    val hz: Horizon? = horizon?.takeIf { it.strength >= 2.2f }
    /** 지도 값 그대로 (lab 측정용) */
    val rawS: FloatArray = sal.s
    val rawE: FloatArray
    /** 눈에 띄는 정도 */
    val S: ExtMap
    /** 질감·잡동사니 (밝기 경계 세기, 가장자리까지 같은 방식으로) */
    val E: ExtMap
    /** 밝기 */
    val L = ExtMap(w, h, sal.L)
    val meanS: Double
    val meanE: Double
    val stdL: Double

    init {
        val l = sal.L
        val e = FloatArray(w * h)
        for (y in 0 until h) {
            val ym = max(0, y - 1) * w
            val y0 = y * w
            val yp = min(h - 1, y + 1) * w
            for (x in 0 until w) {
                val xm = max(0, x - 1)
                val xp = min(w - 1, x + 1)
                val gx = (l[ym + xp] + 2 * l[y0 + xp] + l[yp + xp]) - (l[ym + xm] + 2 * l[y0 + xm] + l[yp + xm])
                val gy = (l[yp + xm] + 2 * l[yp + x] + l[yp + xp]) - (l[ym + xm] + 2 * l[ym + x] + l[ym + xp])
                e[y0 + x] = sqrt(gx * gx + gy * gy)
            }
        }
        rawE = Maps.gauss(e, w, h, 1f)
        // 화면 밖은 끝 값을 이어 붙인다. 같은 픽셀을 더 넓은 화면 안쪽에서 잰 값과 비교해 보면
        // (lab framectx, 사진 2,000장) 계산 방식 때문에 끝이 낮아지는 치우침은 거의 없다 — 그래서 보정 없이 쓴다.
        S = ExtMap(w, h, sal.s)
        E = ExtMap(w, h, rawE)
        val n = (w * h).toDouble()
        meanS = max(1e-3, S.sum(0.0, 0.0, w.toDouble(), h.toDouble()) / n)
        meanE = max(1e-4, E.sum(0.0, 0.0, w.toDouble(), h.toDouble()) / n)
        var m = 0.0
        for (v in l) m += v
        m /= n
        var vv = 0.0
        for (v in l) vv += (v - m) * (v - m)
        stdL = sqrt(vv / n)
    }
}

/**
 * 구도 후보 박스 하나를 숫자 특징으로 바꾼다 — 대상(무엇·어디·얼마나 큰지)과 배경(다른 물체, 잡동사니,
 * 빈 공간, 수평선, 밝기, 대칭). 화면 크기에 대한 박스 크기는 일부러 넣지 않는다 (학습이 "무조건 넓게"로 새지 않게).
 */
class FrameFeatures(private val c: FrameCtx, private val sub: Subject) {
    private val sb = sub.box
    private val look = if (sub.kind == SubjectKind.FACE && abs(sub.yaw) > 8f) sign(sub.yaw) * min(1f, abs(sub.yaw) / 35f) else 0f
    private val otherFaces: List<RectN>
    private val otherObjs: List<RectN>
    private val consts = FloatArray(N_CONST)

    init {
        otherFaces = c.det.faces.filter { it.conf >= 0.45f && it.box.h >= 0.03f && !(sb.inter(it.box) > 0.5f * it.box.area) }.map { it.box }
        otherObjs = c.det.objects.filter { it.conf >= 0.3f && it.box.clip01().area >= 0.004f && it.box.iou(sb) < 0.5f && !(sb.inter(it.box) > 0.7f * it.box.area) }
            .map { it.box }
        val k = 0
        consts[k] = if (sub.kind == SubjectKind.FACE) 1f else 0f
        consts[k + 1] = if (sub.kind == SubjectKind.GROUP) 1f else 0f
        val cls = if (sub.kind == SubjectKind.FACE || sub.kind == SubjectKind.GROUP) SubjectClass.PERSON else sub.cls
        consts[k + 2 + cls.ordinal] = 1f
        consts[k + 2 + SubjectClass.entries.size + sceneGroup(c.scene)] = 1f
        consts[N_CONST - 1] = ln(c.aspect)
    }

    private fun px(x: Float) = x.toDouble() * c.w
    private fun py(y: Float) = y.toDouble() * c.h

    private fun sumS(l: Float, t: Float, r: Float, b: Float) = c.S.sum(px(l), py(t), px(r), py(b))
    private fun sumE(l: Float, t: Float, r: Float, b: Float) = c.E.sum(px(l), py(t), px(r), py(b))
    private fun meanL(l: Float, t: Float, r: Float, b: Float): Double {
        val a = (px(r) - px(l)) * (py(b) - py(t))
        return if (a <= 1e-9) 0.0 else c.L.sum(px(l), py(t), px(r), py(b)) / a
    }
    private fun areaPx(l: Float, t: Float, r: Float, b: Float) = max(1e-6, (px(r) - px(l)) * (py(b) - py(t)))

    /** 사각형 안에서 대상 박스 부분을 뺀 눈에 띄는 정도 합 */
    private fun bgS(l: Float, t: Float, r: Float, b: Float): Double {
        val all = sumS(l, t, r, b)
        val il = max(l, sb.l); val it = max(t, sb.t); val ir = min(r, sb.r); val ib = min(b, sb.b)
        return if (ir > il && ib > it) max(0.0, all - sumS(il, it, ir, ib)) else all
    }

    fun compute(B: RectN, f: FloatArray) {
        val bw = B.w
        val bh = B.h
        // --- 대상 자리·크기 ---
        f[0] = (sub.keyX - B.l) / bw
        f[1] = (sub.keyY - B.t) / bh
        f[2] = ln(max(1e-3f, sub.size) / bw)
        f[3] = ((sb.l - B.l) / bw).coerceIn(-0.5f, 1.5f)
        f[4] = ((B.r - sb.r) / bw).coerceIn(-0.5f, 1.5f)
        f[5] = ((sb.t - B.t) / bh).coerceIn(-0.5f, 1.5f)
        f[6] = ((B.b - sb.b) / bh).coerceIn(-0.5f, 1.5f)
        f[7] = if (sb.area > 1e-6f) (1f - sb.inter(B) / sb.area).coerceIn(0f, 1f) else 0f
        f[8] = look
        // --- 배경: 3×3 칸마다 다른 볼거리(대상 뺀 눈에 띄는 정도), 전체 무게중심 ---
        var tot = 0.0
        var mx = 0.0
        var my = 0.0
        val mS = c.meanS
        for (i in 0..2) for (j in 0..2) {
            val cl = B.l + bw * j / 3f
            val cr = B.l + bw * (j + 1) / 3f
            val ct = B.t + bh * i / 3f
            val cb = B.t + bh * (i + 1) / 3f
            val all = sumS(cl, ct, cr, cb)
            val bg = bgS(cl, ct, cr, cb)
            f[9 + i * 3 + j] = ln(0.05 + bg / (areaPx(cl, ct, cr, cb) * mS)).toFloat()
            tot += all; mx += (j - 1) * all; my += (i - 1) * all
        }
        // --- 가장자리: 잡동사니(질감)와 잘리는 볼거리 ---
        val aB = areaPx(B.l, B.t, B.r, B.b)
        val eBox = sumE(B.l, B.t, B.r, B.b) / aB + 0.15 * c.meanE
        val sBox = sumS(B.l, B.t, B.r, B.b) / aB + 0.15 * mS
        val bx = 0.08f * bw
        val by = 0.08f * bh
        for (k in 0..3) {
            val l: Float; val t: Float; val r: Float; val b: Float
            when (k) {
                0 -> { l = B.l; t = B.t; r = B.r; b = B.t + by }
                1 -> { l = B.l; t = B.b - by; r = B.r; b = B.b }
                2 -> { l = B.l; t = B.t; r = B.l + bx; b = B.b }
                else -> { l = B.r - bx; t = B.t; r = B.r; b = B.b }
            }
            val a = areaPx(l, t, r, b)
            f[18 + k] = ln((sumE(l, t, r, b) / a + 0.15 * c.meanE) / eBox).toFloat()
            f[22 + k] = ln((bgS(l, t, r, b) / a + 0.15 * mS) / sBox).toFloat()
        }
        // --- 수평선 ---
        val hz = c.hz
        if (hz != null) {
            val yc = hz.y + tan(Math.toRadians(hz.angleDeg.toDouble())).toFloat() * (B.cx - 0.5f) * c.aspect
            f[26] = 1f
            f[27] = ((yc - B.t) / bh).coerceIn(-0.5f, 1.5f)
        } else { f[26] = 0f; f[27] = 0f }
        // --- 밝기 배치 (하늘·바닥, 좌우) ---
        val sd = c.stdL + 0.02
        f[28] = ((meanL(B.l, B.t, B.r, B.t + bh / 3f) - meanL(B.l, B.b - bh / 3f, B.r, B.b)) / sd).toFloat()
        f[29] = ((meanL(B.l, B.t, B.cx, B.b) - meanL(B.cx, B.t, B.r, B.b)) / sd).toFloat()
        // --- 좌우 대칭 (건물·길 같은 대칭 장면이면 가운데가 어울림) ---
        f[30] = symmetry(B)
        // --- 대상 둘레의 빈 공간 (질감이 적은 쪽) ---
        val minW = 0.03f * bw
        val minH = 0.03f * bh
        fun side(l: Float, t: Float, r: Float, b: Float, ok: Boolean): Float =
            if (!ok) 0f else ln((sumE(l, t, r, b) / areaPx(l, t, r, b) + 0.15 * c.meanE) / eBox).toFloat()
        val sl = min(max(sb.l, B.l), B.r)
        val sr = max(min(sb.r, B.r), B.l)
        val st = min(max(sb.t, B.t), B.b)
        val sbb = max(min(sb.b, B.b), B.t)
        f[31] = side(B.l, B.t, sl, B.b, sl - B.l > minW)
        f[32] = side(sr, B.t, B.r, B.b, B.r - sr > minW)
        f[33] = side(B.l, B.t, B.r, st, st - B.t > minH)
        f[34] = side(B.l, sbb, B.r, B.b, B.b - sbb > minH)
        // --- 다른 사람·물체: 다 들어오나, 잘리나 ---
        var fi = 0f; var fc = 0f; var oi = 0f; var oc = 0f
        for (o in otherFaces) {
            val a = o.area
            if (a <= 0f) continue
            val ins = o.inter(B) / a
            val wt = sqrt(a) * 4f
            if (ins >= 0.95f) fi += wt else if (ins > 0.05f) fc += wt
        }
        for (o in otherObjs) {
            val a = o.area
            if (a <= 0f) continue
            val ins = o.inter(B) / a
            val wt = sqrt(a) * 2f
            if (ins >= 0.95f) oi += wt else if (ins > 0.05f) oc += wt
        }
        f[35] = min(fi, 3f); f[36] = min(fc, 3f); f[37] = min(oi, 3f); f[38] = min(oc, 3f)
        f[39] = if (tot > 1e-9) (mx / tot).toFloat() else 0f
        f[40] = if (tot > 1e-9) (my / tot).toFloat() else 0f
        System.arraycopy(consts, 0, f, N_VAR, N_CONST)
    }

    private val symA = DoubleArray(36)

    private fun symmetry(B: RectN): Float {
        val n = 6
        var m = 0.0
        for (i in 0 until n) for (j in 0 until n) {
            val v = meanL(B.l + B.w * j / n, B.t + B.h * i / n, B.l + B.w * (j + 1) / n, B.t + B.h * (i + 1) / n)
            symA[i * n + j] = v; m += v
        }
        m /= n * n
        var num = 0.0
        var da = 0.0
        for (i in 0 until n) for (j in 0 until n / 2) {
            val a = symA[i * n + j] - m
            val b = symA[i * n + (n - 1 - j)] - m
            num += a * b; da += 0.5 * (a * a + b * b)
        }
        return if (da < 1e-7) 0f else (num / da).toFloat().coerceIn(-1f, 1f)
    }

    companion object {
        /** 후보마다 달라지는 특징 수 */
        const val N_VAR = 41
        /** 화면마다 같은 특징: 얼굴/단체, 대상 갈래 8, 장면 12, 화면 비율 */
        const val N_CONST = 2 + 8 + 12 + 1
        const val N = N_VAR + N_CONST

        fun sceneGroup(s: SceneType): Int = when (s) {
            SceneType.PORTRAIT -> 0
            SceneType.GROUP -> 1
            SceneType.FOOD -> 2
            SceneType.LANDSCAPE, SceneType.SNOW -> 3
            SceneType.BEACH -> 4
            SceneType.SUNSET -> 5
            SceneType.NIGHT -> 6
            SceneType.CITY -> 7
            SceneType.FLOWER -> 8
            SceneType.PET -> 9
            SceneType.INDOOR -> 10
            else -> 11
        }

        /** 이유 설명용 특징 묶음 */
        val GROUPS: Map<String, IntArray> = linkedMapOf(
            "place" to intArrayOf(0, 1, 8),
            "size" to intArrayOf(2, 3, 4, 5, 6),
            "cut" to intArrayOf(7),
            "space" to intArrayOf(31, 32, 33, 34, 9, 10, 11, 12, 13, 14, 15, 16, 17, 39, 40),
            "clutter" to intArrayOf(18, 19, 20, 21, 22, 23, 24, 25),
            "horizon" to intArrayOf(26, 27, 28),
            "symmetry" to intArrayOf(30),
            "others" to intArrayOf(35, 36, 37, 38),
        )
    }
}

/** 잘 찍은 사진으로 배운 구도 점수 (작은 신경망: 특징 → 점수). lab LearnFraming 이 만든다. */
class FramingModel(
    val mean: FloatArray,
    val std: FloatArray,
    val w1: FloatArray, val b1: FloatArray,
    val w2: FloatArray, val b2: FloatArray,
    val w3: FloatArray, val b3: Float,
    /** 지금 화면보다 이만큼 이상 나아야 박스를 제안 */
    val keepMargin: Float,
    val source: String,
) {
    val nIn = mean.size
    val h1 = b1.size
    val h2 = b2.size

    /** 스레드마다 하나 */
    class Buf(m: FramingModel) {
        val x = FloatArray(m.nIn)
        val a1 = FloatArray(m.h1)
        val a2 = FloatArray(m.h2)
    }

    fun score(f: FloatArray, buf: Buf): Float {
        val x = buf.x
        for (i in 0 until nIn) x[i] = (f[i] - mean[i]) / std[i]
        for (j in 0 until h1) {
            var s = b1[j]
            val o = j * nIn
            for (i in 0 until nIn) s += w1[o + i] * x[i]
            buf.a1[j] = tanh(s)
        }
        for (j in 0 until h2) {
            var s = b2[j]
            val o = j * h1
            for (i in 0 until h1) s += w2[o + i] * buf.a1[i]
            buf.a2[j] = tanh(s)
        }
        var s = b3
        for (i in 0 until h2) s += w3[i] * buf.a2[i]
        return s
    }
}

/** 배운 점수로 고른 대상 둘레의 박스를 찾는다 (거친 격자 → 좋은 곳 둘레를 촘촘히). */
class LearnedFramer(private val model: FramingModel, ctx: FrameCtx, private val sub: Subject) {
    val feats = FrameFeatures(ctx, sub)
    private val f = FloatArray(FrameFeatures.N)
    private val buf = FramingModel.Buf(model)

    fun score(B: RectN): Float {
        feats.compute(B, f)
        return model.score(f, buf)
    }

    private fun boxAt(s: Float, u: Float, v: Float): RectN {
        val l = sub.keyX - u * s
        val t = sub.keyY - v * s
        return RectN(l, t, l + s, t + s)
    }

    class Found(val box: RectN, val score: Float)

    fun search(scales: FloatArray): Found {
        // 1) 거친 격자
        data class C(val si: Int, val u: Float, val v: Float, val sc: Float)
        val top = ArrayList<C>()
        for (si in scales.indices) {
            val s = scales[si]
            var v = 0.1f
            while (v <= 0.901f) {
                var u = 0.1f
                while (u <= 0.901f) {
                    top.add(C(si, u, v, score(boxAt(s, u, v))))
                    u += 0.08f
                }
                v += 0.08f
            }
        }
        top.sortByDescending { it.sc }
        // 2) 상위 몇 곳 둘레를 촘촘히 (크기도 사이값까지)
        val best = top[0]
        var bestBox = boxAt(scales[best.si], best.u, best.v)
        var bestSc = best.sc
        val seeds = ArrayList<C>()
        for (cnd in top) {
            if (seeds.size >= 4) break
            if (seeds.any { it.si == cnd.si && abs(it.u - cnd.u) < 0.1f && abs(it.v - cnd.v) < 0.1f }) continue
            seeds.add(cnd)
        }
        for (sd in seeds) {
            val s0 = scales[sd.si]
            val sLo = if (sd.si > 0) (scales[sd.si - 1] + s0) / 2f else s0
            val sHi = if (sd.si < scales.size - 1) (scales[sd.si + 1] + s0) / 2f else s0
            for (s in floatArrayOf(sLo, s0, sHi)) {
                for (dv in -2..2) for (du in -2..2) {
                    val u = sd.u + du * 0.025f
                    val v = sd.v + dv * 0.025f
                    if (u < 0.04f || u > 0.96f || v < 0.04f || v > 0.96f) continue
                    val b = boxAt(s, u, v)
                    val sc = score(b)
                    if (sc > bestSc) { bestSc = sc; bestBox = b }
                }
            }
        }
        return Found(bestBox, bestSc)
    }

    /** 지금 화면(a) 대신 박스(b)가 좋은 가장 큰 이유 묶음 */
    fun mainReason(a: RectN, b: RectN): String {
        val fa = FloatArray(FrameFeatures.N)
        val fb = FloatArray(FrameFeatures.N)
        feats.compute(a, fa)
        feats.compute(b, fb)
        val sb = model.score(fb, buf)
        var bestG = ""
        var bestD = 0f
        val mix = FloatArray(FrameFeatures.N)
        for ((g, idx) in FrameFeatures.GROUPS) {
            System.arraycopy(fb, 0, mix, 0, mix.size)
            for (i in idx) mix[i] = fa[i]
            val d = sb - model.score(mix, buf)
            if (d > bestD) { bestD = d; bestG = g }
        }
        return bestG
    }

    companion object {
        /** 점수 → 0..1 (한 화면 안 후보들끼리의 비교용) */
        fun soft(x: Float) = 1f / (1f + exp(-x))
    }
}
