package kr.photocoach.app.vision

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kr.photocoach.core.Img
import kr.photocoach.core.RecogPrep
import kr.photocoach.core.RectN
import kr.photocoach.core.SubjectClass
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import kotlin.math.min

/**
 * 인식 모델: 화면 한 부분이 한국어 이름 490개 중 무엇인지.
 * 두 가지가 있다 (같은 어휘 · 같은 점수 눈금):
 *  - 작은 모델 (student.onnx, 224px, 30MB) — 큰 모델을 흉내 내도록 학습한 것. 빨라서 실시간 구도에 쓴다.
 *  - 큰 모델 (big.onnx, 256px) — 학습 없이 그대로 가져온 SigLIP2 SO400M 의 그림 부분 (Apache-2.0).
 *    훨씬 잘 맞히지만 느려서, 대상 고르기·직접 고르기에서 이름을 붙일 때만 쓴다.
 * 모델 안에서 정규화 · 어휘 비교까지 하므로 여기서는 잘라서 넣고 확률만 계산한다.
 * 한 모델을 여러 스레드가 동시에 부르면 차례로 돈다 (모델마다 잠금).
 */
class Recognizer private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    val words: List<Word>,
    /** 모델이 받는 한 변 */
    val res: Int,
    private val maxBatch: Int,
    private val label: String,
    /** 물체 상자 밖을 회색으로 가리고 본다 (큰 모델) — 아니면 상자 둘레 정사각형 그대로 (작은 모델: 학습 때와 같게) */
    private val letter: Boolean,
) {
    class Word(val ko: String, val cls: SubjectClass, val bg: Boolean, val doc: Boolean, val screen: Boolean, val scene: String) {
        /** 벽·바닥·천장·문처럼 찍을 대상이 될 수 없는 실내 면 (산·바다 같은 풍경은 아님) */
        val surface = bg && ko in SURFACES
        /** 책상 위·거실·거리처럼 물건이 놓이는 '곳' — 물체 상자의 이름은 될 수 없다 (화면 전체를 볼 때만 쓴다) */
        val place = ko in RecogPrep.PLACES
    }

    class Guess(
        val word: Word,
        /** 가장 그럴듯한 이름의 확률 */
        val p: Float,
        val second: Word?,
        val p2: Float,
        /** 갈래별 확률 합 (UNKNOWN = 장면·배경 낱말) */
        val group: Map<SubjectClass, Float>,
        /** 벽·바닥·하늘 같은 배경 낱말 확률 합 */
        val bgP: Float,
        /** 그중 벽·바닥·천장·문 같은 실내 면 확률 합 */
        val surfaceP: Float,
        /** 단위 벡터 (같은 것끼리 비교용) */
        val emb: FloatArray,
    ) {
        val topGroup: Pair<SubjectClass, Float> get() = group.maxByOrNull { it.value }?.toPair() ?: (SubjectClass.UNKNOWN to 0f)
        override fun toString() = "${word.ko} %.2f · ${second?.ko} %.2f · bg %.2f · 면 %.2f".format(p, p2, bgP, surfaceP)
    }

    private val placeMask = BooleanArray(words.size) { words[it].place }
    private val per = 3 * res * res
    private var buf: FloatBuffer? = null
    private var scratch: FloatArray? = null
    private val runLock = Any()
    @Volatile private var closed = false

    /** img 의 정규화 상자들을 한 번에 본다 (상자 가운데 정사각형, 긴 변의 1.1배 · 큰 모델은 상자 밖을 회색으로) */
    fun classify(img: Img, boxes: List<RectN>): List<Guess> {
        if (boxes.isEmpty()) return emptyList()
        val out = ArrayList<Guess>(boxes.size)
        var i = 0
        while (i < boxes.size) {
            val part = boxes.subList(i, min(boxes.size, i + maxBatch))
            out.addAll(run(part.size, true) { k, a, off -> sampleBox(img, part[k], a, off) })
            i += maxBatch
        }
        return out
    }

    /** 화면 전체 (학습 때처럼 정사각형으로 눌러서) */
    fun classifyWhole(img: Img): Guess = run(1, false) { _, a, off -> RecogPrep.sampleWhole(img, a, off, res) }[0]

    /** 미리 잘라 둔 물체 그림 하나 (cropOf 로 만든 것) — 원래 화면이 사라진 뒤에도 볼 수 있게 */
    fun classifyCrop(crop: FloatArray): Guess = run(1, true) { _, a, off -> System.arraycopy(crop, 0, a, off, per) }[0]

    /** 물체 상자를 이 모델 크기로 잘라 둔다 (classifyCrop 용) */
    fun cropOf(img: Img, box: RectN): FloatArray = FloatArray(per).also { sampleBox(img, box, it, 0) }

    private fun sampleBox(img: Img, box: RectN, a: FloatArray, off: Int) =
        if (letter) RecogPrep.sampleBoxLetter(img, box, a, off, res) else RecogPrep.sampleBox(img, box, a, off, res)

    private inline fun run(n: Int, objects: Boolean, fill: (Int, FloatArray, Int) -> Unit): List<Guess> = synchronized(runLock) {
        check(!closed) { "recognizer closed" }
        val a = scratch ?: FloatArray(maxBatch * per).also { scratch = it }
        val b = buf ?: ByteBuffer.allocateDirect(maxBatch * per * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().also { buf = it }
        for (k in 0 until n) fill(k, a, k * per)
        b.clear()
        b.put(a, 0, n * per)
        b.flip()
        val t0 = System.nanoTime()
        val out = OnnxTensor.createTensor(env, b, longArrayOf(n.toLong(), 3, res.toLong(), res.toLong())).use { t ->
            session.run(mapOf("image" to t)).use { r ->
                @Suppress("UNCHECKED_CAST")
                val emb = r[0].value as Array<FloatArray>
                @Suppress("UNCHECKED_CAST")
                val logits = r[1].value as Array<FloatArray>
                List(n) { guess(logits[it], emb[it], objects) }
            }
        }
        Log.d(Detectors.TAG, "recog[$label]: n=$n ${(System.nanoTime() - t0) / 1_000_000}ms ${out.joinToString(" | ")}")
        out
    }

    private fun guess(lg: FloatArray, emb: FloatArray, objects: Boolean): Guess {
        val p = RecogPrep.softmax(lg)
        // 물체 상자는 '곳' 낱말을 빼고 나머지끼리 다시 나눈다 — 책상 위 키보드를 '책상 위' 라고 부르거나 배경으로 버리지 않게
        if (objects) RecogPrep.dropPlaces(p, placeMask)
        var b1 = 0
        var b2 = -1
        val group = HashMap<SubjectClass, Float>()
        var bg = 0f
        var surf = 0f
        for (k in p.indices) {
            val w = words[k]
            group[w.cls] = (group[w.cls] ?: 0f) + p[k]
            if (w.bg) bg += p[k]
            if (w.surface) surf += p[k]
            if (p[k] > p[b1]) { b2 = b1; b1 = k } else if (k != b1 && (b2 < 0 || p[k] > p[b2])) b2 = k
        }
        return Guess(words[b1], p[b1], if (b2 >= 0) words[b2] else null, if (b2 >= 0) p[b2] else 0f, group, bg, surf, emb)
    }

    /** 내려놓기 — 돌고 있는 것이 끝난 뒤에 닫는다 */
    private fun close() {
        synchronized(runLock) {
            closed = true
            runCatching { session.close() }
        }
    }

    /** 한 모델을 부르고 · 미리 부르고 · (큰 모델은) 한동안 안 쓰면 내려놓는 자리 */
    private class Slot(val asset: String, val res: Int, val maxBatch: Int, val threads: Int, val label: String, val mapped: Boolean, val letter: Boolean) {
        @Volatile var inst: Recognizer? = null
        @Volatile var failed = false
        @Volatile var lastUse = 0L
        @Volatile var loading = false
        val lock = Any()

        fun get(ctx: Context): Recognizer? {
            lastUse = SystemClock.uptimeMillis()
            inst?.let { return it }
            if (failed) return null
            synchronized(lock) {
                inst?.let { return it }
                if (failed) return null
                try {
                    inst = load(ctx.applicationContext, this)
                } catch (t: Throwable) {
                    // OutOfMemoryError 도 여기로 — 큰 모델이 없어도 작은 모델로 계속 돈다
                    failed = true
                    Log.w(Detectors.TAG, "recog[$label]: load failed", t)
                }
                lastUse = SystemClock.uptimeMillis()
                return inst
            }
        }

        fun preload(ctx: Context) {
            lastUse = SystemClock.uptimeMillis()
            if (inst != null || failed || loading) return
            loading = true
            val app = ctx.applicationContext
            Thread({
                try {
                    get(app)
                } finally {
                    loading = false
                }
            }, "recog-load-$label").apply { priority = Thread.MIN_PRIORITY }.start()
        }

        /** 불러 오는 중이면 ms 까지 기다린다 (메인 스레드에서 부르지 말 것). 못 불렀으면 null */
        fun await(ms: Long): Recognizer? {
            val end = SystemClock.uptimeMillis() + ms
            while (true) {
                inst?.let { lastUse = SystemClock.uptimeMillis(); return it }
                if (failed || !loading || SystemClock.uptimeMillis() >= end) return inst
                Thread.sleep(40)
            }
        }

        /** idleMs 동안 안 썼으면 내려놓는다 (메모리) */
        fun releaseIfIdle(idleMs: Long) {
            val r = inst ?: return
            if (loading || SystemClock.uptimeMillis() - lastUse < idleMs) return
            synchronized(lock) {
                if (inst !== r) return
                inst = null
            }
            r.close()
            Log.i(Detectors.TAG, "recog[$label]: released")
        }
    }

    companion object {
        const val RES = RecogPrep.RES
        /** 큰 모델이 받는 한 변 (tools/export_teacher.py BIG_RES) */
        const val BIG_RES = 256
        private val SURFACES = setOf("벽", "바닥", "천장", "문", "창문", "커튼", "카펫", "마우스패드", "잔디")

        private val SMALL = Slot("recog/student.onnx", RES, 6, 4, "small", mapped = false, letter = false)
        /** 큰 모델은 상자 밖을 회색으로 가리면 더 잘 맞힌다 (Open Images 480 상자: 0.56 → 0.63, 긴 키보드가 특히) */
        private val BIG = Slot("recog/big.onnx", BIG_RES, 2, 4, "big", mapped = true, letter = true)

        @Volatile private var words: List<Word>? = null

        /** 작은 모델 — 이미 불러 둔 것 (없으면 null — 부르지는 않는다) */
        val ready: Recognizer? get() = SMALL.inst

        /** 작은 모델을 불러 둔다 (처음 한 번은 1초쯤) — 메인 스레드에서 부르지 말 것 */
        fun get(ctx: Context): Recognizer? = SMALL.get(ctx)

        /** 작은 모델을 뒤에서 미리 불러 둔다 */
        fun preload(ctx: Context) = SMALL.preload(ctx)

        /** 큰 모델 — 이미 불러 둔 것 (없으면 null). 볼 때마다 '최근에 씀' 으로 친다 */
        val bigReady: Recognizer? get() = BIG.inst?.also { BIG.lastUse = SystemClock.uptimeMillis() }

        /** 큰 모델을 불러 둔다 (처음 몇 초) — 메인 스레드에서 부르지 말 것 */
        fun big(ctx: Context): Recognizer? = BIG.get(ctx)

        /** 큰 모델을 뒤에서 미리 불러 둔다 (대상 고르기를 시작할 때) */
        fun preloadBig(ctx: Context) = BIG.preload(ctx)

        /** 큰 모델을 불러 오는 중이면 ms 까지 기다린다 (메인 스레드에서 부르지 말 것) */
        fun awaitBig(ms: Long): Recognizer? = BIG.await(ms)

        /** 큰 모델을 한동안 안 썼으면 내려놓는다 */
        fun releaseBigIfIdle(idleMs: Long) = BIG.releaseIfIdle(idleMs)

        /** 큰 모델을 안 쓰고 이만큼 지나면 내려놓는다 (메모리 ~0.5GB) */
        const val BIG_IDLE_MS = 120_000L
        private val releaser by lazy { Handler(Looper.getMainLooper()) }
        private val releaseRun = Runnable { Thread({ BIG.releaseIfIdle(BIG_IDLE_MS) }, "recog-release").start() }

        /** 큰 모델을 다 썼을 때: BIG_IDLE_MS 동안 다시 안 쓰면 내려놓는다 (어느 스레드에서나) */
        fun releaseBigLater() {
            releaser.removeCallbacks(releaseRun)
            releaser.postDelayed(releaseRun, BIG_IDLE_MS + 1_000)
        }

        private fun wordsOf(ctx: Context): List<Word> {
            words?.let { return it }
            val w = ctx.assets.open("recog/vocab.tsv").bufferedReader(Charsets.UTF_8).readLines().filter { it.isNotBlank() }.map { line ->
                val c = line.split('\t')
                val flags = c.getOrElse(2) { "" }.split(',')
                Word(c[0], groupOf(c.getOrElse(1) { "" }), "bg" in flags, "doc" in flags, "screen" in flags, c.getOrElse(3) { "" })
            }
            words = w
            return w
        }

        private fun load(ctx: Context, slot: Slot): Recognizer {
            val t0 = System.nanoTime()
            val words = wordsOf(ctx)
            val env = OrtEnvironment.getEnvironment()
            // 앱에 인터넷 권한이 없어 어차피 못 보내지만, 엔진의 사용 통계 기능도 끈다
            runCatching { env.setTelemetry(false) }
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(slot.threads)
                setInterOpNumThreads(1)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                // 쉬는 동안 일꾼 스레드가 CPU 를 붙잡고 돌지 않게 (카메라·배터리)
                addConfigEntry("session.intra_op.allow_spinning", "0")
                addConfigEntry("session.inter_op.allow_spinning", "0")
            }
            val session = if (slot.mapped) {
                // 큰 모델은 APK 안의 파일을 그대로 메모리에 비춰 읽는다 (압축 안 함 — build.gradle noCompress) → 복사본을 따로 안 만든다
                val buf = ctx.assets.openFd(slot.asset).use { fd ->
                    FileInputStream(fd.fileDescriptor).channel.use { ch -> ch.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength) }
                }
                env.createSession(buf, opts)
            } else {
                // 모델은 앱을 깔거나 고칠 때마다 한 번 파일로 꺼내 둔다 (세션은 파일에서 읽음)
                val stamp = ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime
                val dir = File(ctx.noBackupFilesDir, "recog").apply { mkdirs() }
                val f = File(dir, "student-$stamp.onnx")
                if (!f.exists()) {
                    dir.listFiles()?.forEach { it.delete() }
                    val tmp = File(dir, "student.part")
                    ctx.assets.open(slot.asset).use { i -> tmp.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
                    if (!tmp.renameTo(f)) throw IllegalStateException("model copy failed")
                }
                env.createSession(f.absolutePath, opts)
            }
            val r = Recognizer(env, session, words, slot.res, slot.maxBatch, slot.label, slot.letter)
            Log.i(Detectors.TAG, "recog[${slot.label}]: loaded ${words.size} words in ${(System.nanoTime() - t0) / 1_000_000}ms")
            return r
        }

        private fun groupOf(g: String): SubjectClass = when (g) {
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
