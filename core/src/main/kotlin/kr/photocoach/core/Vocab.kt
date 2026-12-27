package kr.photocoach.core

/**
 * 인식 모델이 아는 이름 목록 (recog/vocab.tsv) — 앱과 PC 시험 도구가 같은 코드로 이름을 정한다.
 *
 * 한 줄에 하나: 한국어 이름 \t 갈래 \t 표시 \t 장면 \t 설명 수 \t 넓은 이름
 *  - 모델은 이름이 아니라 설명(영어 문구)마다 점수를 준다. 이름의 확률 = 그 이름에 딸린 설명들의 확률 합.
 *  - 넓은 이름: 참새 → 새 → 동물. 무슨 새인지는 몰라도 새인 것은 확실할 때가 많다.
 *  - '@' 로 시작하는 줄은 넓은 이름으로만 쓰는 말 (모델 점수가 없다).
 */
class Vocab(lines: List<String>) {
    class Word(val ko: String, val cls: SubjectClass, flags: Set<String>, val scene: String) {
        /** 벽·하늘·산처럼 배경이 되는 것 */
        val bg = "bg" in flags
        /** 책상 위·거실·거리처럼 물건이 놓이는 '곳' — 물체 상자의 이름은 될 수 없다 (화면 전체를 볼 때만 쓴다) */
        val place = "place" in flags
        /** 이름으로 보여 주지 않고 넓은 이름으로 부른다 (사진만 보고 남의 나이나 사이를 말하지 않게) */
        val hide = "hide" in flags
        val doc = "doc" in flags
        val screen = "screen" in flags
        /** 벽·바닥·천장·문처럼 찍을 대상이 될 수 없는 실내 면 (산·바다 같은 풍경은 아님) */
        val surface = bg && ko in SURFACES
    }

    /** 붙인 이름. exact = 목록의 이름 그대로, 아니면 넓은 이름 */
    class Named(val ko: String, val cls: SubjectClass, val p: Float, val exact: Boolean)

    /** 넓은 이름 하나와 거기 드는 낱말 번호들 */
    private class Wide(val ko: String, val cls: SubjectClass, val members: IntArray)

    val words: List<Word>
    /** 낱말마다 설명 수 — 모델 점수는 이 순서로 이어져 있다 */
    private val phrases: IntArray
    /** 모델이 내는 점수의 수 */
    val scores: Int
    private val places: BooleanArray
    /** 낱말마다 점점 넓은 이름들 */
    private val up: List<List<Wide>>

    init {
        val rows = lines.filter { it.isNotBlank() }.map { l -> l.split('\t').let { c -> List(6) { c.getOrElse(it) { "" } } } }
        val own = rows.filter { !it[0].startsWith("@") }
        words = own.map { Word(it[0], classOf(it[1]), it[2].split(',').toSet(), it[3]) }
        phrases = IntArray(own.size) { own[it][4].toInt() }
        scores = phrases.sum()
        places = BooleanArray(words.size) { words[it].place }
        val parent = rows.associate { it[0].removePrefix("@") to it[5] }
        val cls = rows.associate { it[0].removePrefix("@") to classOf(it[1]) }
        // 자기보다 넓은 이름들 (가까운 것부터)
        val chain = words.map { w -> generateSequence(parent[w.ko]) { parent[it] }.takeWhile { it.isNotEmpty() }.toList() }
        val members = HashMap<String, MutableList<Int>>()
        for ((i, w) in words.withIndex()) for (n in chain[i] + w.ko) members.getOrPut(n) { ArrayList() }.add(i)
        val wide = HashMap<String, Wide>()
        up = chain.map { c -> c.map { n -> wide.getOrPut(n) { Wide(n, cls.getValue(n), members.getValue(n).toIntArray()) } } }
    }

    /**
     * 모델 점수(설명마다) → 이름마다 확률 (합 1).
     * objects = 물체 상자: '곳' 은 빼고 나머지끼리 다시 나눈다 — 책상 위 키보드를 '책상 위' 라고 부르거나 배경으로 버리지 않게.
     */
    fun probs(logits: FloatArray, objects: Boolean): FloatArray {
        require(logits.size == scores) { "점수 ${logits.size}개 · 이름표는 ${scores}개" }
        val s = RecogPrep.softmax(logits)
        val p = FloatArray(words.size)
        var j = 0
        for (k in p.indices) repeat(phrases[k]) { p[k] += s[j++] }
        if (objects) RecogPrep.dropPlaces(p, places)
        return p
    }

    /**
     * 보여 줄 이름: 가장 그럴듯한 이름이 leaf 이상 확실하면 그대로,
     * 아니면 점점 넓은 이름으로 가며 거기 드는 이름들의 확률을 더해 wide 이상이 되는 첫 이름. 그것도 안 되면 null.
     */
    fun name(p: FloatArray, leaf: Float, wide: Float): Named? {
        val top = p.indices.maxByOrNull { p[it] } ?: return null
        val w = words[top]
        if (!w.hide && p[top] >= leaf) return Named(w.ko, w.cls, p[top], true)
        for (u in up[top]) {
            var s = 0f
            for (k in u.members) s += p[k]
            if (s >= wide) return Named(u.ko, u.cls, s, false)
        }
        return null
    }

    companion object {
        private val SURFACES = setOf("벽", "바닥", "천장", "문", "창문", "커튼", "카펫", "마우스패드", "잔디")

        private fun classOf(g: String): SubjectClass = when (g) {
            "PERSON" -> SubjectClass.PERSON
            "ANIMAL" -> SubjectClass.ANIMAL
            "FOOD" -> SubjectClass.FOOD
            "PLANT" -> SubjectClass.PLANT
            "VEHICLE" -> SubjectClass.VEHICLE
            "BUILDING" -> SubjectClass.BUILDING
            "THING" -> SubjectClass.THING
            else -> SubjectClass.UNKNOWN
        }
    }
}
