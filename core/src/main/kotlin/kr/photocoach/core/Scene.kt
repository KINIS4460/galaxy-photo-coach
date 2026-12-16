package kr.photocoach.core

import kotlin.math.max

/** 검출된 얼굴 (정규화 좌표, 똑바로 세운 프레임 기준). yaw>0 = 화면 오른쪽을 봄. */
data class Face(val box: RectN, val yaw: Float = 0f, val conf: Float = 1f)

/** 검출된 사물. */
data class Obj(val box: RectN, val label: String? = null, val conf: Float = 1f)

/** 장면 라벨 (ML Kit 이미지 라벨 영어 이름). */
data class SceneLabel(val text: String, val conf: Float)

data class Detections(
    val faces: List<Face> = emptyList(),
    val objects: List<Obj> = emptyList(),
    val labels: List<SceneLabel> = emptyList(),
) {
    companion object {
        val NONE = Detections()
    }
}

/** 장면 종류 — 구도 규칙과 색감 프로필을 고르는 기준. */
enum class SceneType(val ko: String, val look: String) {
    PORTRAIT("인물", "화사한 인물"),
    GROUP("단체 사진", "밝은 단체"),
    FOOD("음식", "맛있어 보이게"),
    LANDSCAPE("풍경", "청량한 풍경"),
    SUNSET("노을", "따뜻한 노을"),
    NIGHT("야경", "선명한 야경"),
    CITY("도시·건물", "모던 도시"),
    FLOWER("꽃·식물", "생기있게"),
    PET("반려동물", "포근하게"),
    INDOOR("실내·카페", "감성 카페"),
    SNOW("눈·겨울", "깨끗한 겨울"),
    BEACH("바다", "푸른 바다"),
    OBJECT("사물", "깔끔하게"),
    DOCUMENT("문서·화면", "선명하게"),
    GENERAL("일반", "자연스럽게");
}

/** ML Kit 라벨 + 얼굴 + 밝기 통계로 장면을 고른다. */
object SceneClassifier {
    private val LABEL_VOTES: Map<String, List<Pair<SceneType, Float>>> = buildMap {
        fun put(t: SceneType, w: Float, vararg names: String) {
            for (n in names) {
                val cur = (this[n] ?: emptyList()) + (t to w)
                this[n] = cur
            }
        }
        put(SceneType.FOOD, 1.2f, "Food", "Cuisine", "Fast food", "Meal", "Lunch", "Supper", "Dessert", "Pizza",
            "Sushi", "Cake", "Bread", "Cheeseburger", "Hot dog", "Pho", "Couscous", "Bento", "Pie", "Cookie",
            "Gelato", "Icing", "Pasteles", "Vegetable", "Fruit", "Steaming")
        put(SceneType.FOOD, 0.5f, "Tableware", "Cutlery", "Cookware and bakeware", "Juice", "Cappuccino", "Coffee",
            "Wine", "Cola", "Alcohol", "Saucer", "Placemat", "Tablecloth", "Eating", "Picnic")
        put(SceneType.SUNSET, 1.4f, "Sunset")
        put(SceneType.LANDSCAPE, 1.0f, "Mountain", "Lake", "River", "Forest", "Field", "Prairie", "Canyon", "Cliff",
            "Desert", "Dune", "Glacier", "Waterfall", "Volcano", "Jungle", "Swamp", "Rainbow", "Aurora", "Fog",
            "Storm", "Park", "Farm", "Ranch", "Rock", "Camping", "Backpacking", "Safari", "Cave", "Soil", "Dam")
        put(SceneType.LANDSCAPE, 0.4f, "Sky", "Garden", "Road", "Lightning")
        put(SceneType.BEACH, 1.2f, "Beach", "Sand", "Pier", "Surfing", "Surfboard", "Reef", "Underwater",
            "Snorkeling", "Windsurfing", "Swimwear", "Lighthouse", "Sailboat", "Boat", "Kayak", "Canoe", "Pool")
        put(SceneType.SNOW, 1.3f, "Ice", "Icicle", "Skiing", "Snowboarding", "Sled", "Sledding", "Iceberg", "Glacier")
        put(SceneType.SNOW, 0.5f, "Christmas", "Beanie", "Scarf", "Outerwear")
        put(SceneType.FLOWER, 1.2f, "Flower", "Petal", "Flowerpot", "Butterfly", "Wreath", "Centrepiece")
        put(SceneType.FLOWER, 0.6f, "Plant", "Flora", "Garden", "Twig", "Branch")
        put(SceneType.PET, 1.3f, "Dog", "Cat", "Pet", "Shetland sheepdog", "Dalmatian", "Cairn terrier", "Basset hound",
            "Shikoku", "Cavalier", "Himalayan", "Ragdoll", "Sphynx", "Pixie-bob", "Gerbil")
        put(SceneType.PET, 0.6f, "Bird", "Horse", "Fur", "Duck", "Penguin", "Turtle", "Bear", "Cattle", "Waterfowl")
        put(SceneType.CITY, 1.0f, "Building", "Skyscraper", "Skyline", "Tower", "Bridge", "Infrastructure", "Church",
            "Cathedral", "Temple", "Palace", "Castle", "Mosque", "Monument", "Museum", "Ruins", "Asphalt", "Roof",
            "Ferris wheel", "Factory", "Statue", "Construction")
        put(SceneType.CITY, 0.4f, "Road", "Car", "Bus", "Train", "Vehicle", "Stairs", "Handrail", "Wall", "Brick")
        put(SceneType.NIGHT, 1.0f, "Neon", "Fireworks", "Moon", "Star", "Nebula", "Nightclub", "Concert", "Sparkler",
            "Bonfire", "Fire", "Comet", "Space", "Deejay")
        put(SceneType.INDOOR, 1.0f, "Room", "Bedroom", "Kitchen", "Bathroom", "Couch", "Loveseat", "Cabinetry",
            "Countertop", "Curtain", "Lampshade", "Bar", "Shelf", "Desk", "Drawer", "Bunk bed", "Ballroom",
            "Pillow", "Cushion", "Armrest", "Tile", "Sink", "Television")
        put(SceneType.INDOOR, 0.5f, "Chair", "Cup", "Coffee", "Cappuccino", "Musical instrument", "Piano")
        put(SceneType.OBJECT, 0.9f, "Product", "Toy", "Shoe", "Sneakers", "Handbag", "Bag", "Computer", "Mobile phone",
            "Glasses", "Sunglasses", "Jewellery", "Ring", "Necklace", "Bracelet", "Bangle", "Lego", "Stuffed toy",
            "Plush", "Miniature", "Clock", "Porcelain", "Cup", "Leather", "Metal", "Strap", "Wheel", "Bicycle")
        put(SceneType.DOCUMENT, 1.4f, "Paper", "Receipt", "Menu", "Newspaper", "Poster", "Screenshot", "Whiteboard",
            "Blackboard", "Web page", "Passport", "Money", "Presentation", "Comics", "Icon", "News")
        put(SceneType.PORTRAIT, 0.6f, "Selfie", "Smile", "Beard", "Moustache", "Eyelash", "Laugh", "Bangs", "Lipstick",
            "Model", "Bride", "Groom", "Baby", "Hair", "Skin", "Dude", "Mouth", "Ear")
        put(SceneType.GROUP, 0.8f, "Team", "Crowd", "Community", "Crew", "Party", "Event", "Marriage", "Graduation",
            "Prom", "Class", "Grandparent")
    }

    data class Result(val type: SceneType, val conf: Float, val votes: Map<SceneType, Float>)

    /**
     * @param meanL 프레임 평균 밝기(OKLab L, 0..1)
     * @param warmSky 위쪽 1/3 중 따뜻한 색(노을색) 비율
     */
    fun classify(det: Detections, meanL: Float, warmSky: Float): Result {
        val v = HashMap<SceneType, Float>()
        for (l in det.labels) {
            val votes = LABEL_VOTES[l.text] ?: continue
            for ((t, w) in votes) v[t] = (v[t] ?: 0f) + w * l.conf
        }
        // 얼굴: 크기와 개수로 인물/단체
        val faces = det.faces.filter { it.conf >= 0.4f }
        if (faces.isNotEmpty()) {
            val biggest = faces.maxOf { it.box.h }
            val sig = faces.count { it.box.h >= biggest * 0.45f && it.box.h >= 0.05f }
            if (biggest >= 0.06f) {
                val w = 1.2f + 6f * (biggest - 0.06f).coerceAtMost(0.3f)
                if (sig >= 3) v[SceneType.GROUP] = (v[SceneType.GROUP] ?: 0f) + w
                else v[SceneType.PORTRAIT] = (v[SceneType.PORTRAIT] ?: 0f) + w
            }
        }
        // 밝기: 어두우면 야경, 노을색 하늘이면 노을
        if (meanL < 0.28f) v[SceneType.NIGHT] = (v[SceneType.NIGHT] ?: 0f) + (0.28f - meanL) * 8f
        if (warmSky > 0.18f && meanL in 0.2f..0.8f) v[SceneType.SUNSET] = (v[SceneType.SUNSET] ?: 0f) + warmSky * 2.5f

        val best = v.maxByOrNull { it.value }
        if (best == null || best.value < 0.45f) return Result(SceneType.GENERAL, 0f, v)
        val total = v.values.sum()
        return Result(best.key, best.value / max(total, 1e-3f), v)
    }
}
