package kr.photocoach.app.vision

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.app.ActivityManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kr.photocoach.app.L
import kr.photocoach.core.Img
import kr.photocoach.core.RecogPrep
import kr.photocoach.core.RectN
import kr.photocoach.core.SubjectClass
import kr.photocoach.core.Vocab
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import kotlin.math.min

/**
 * 인식 모델: 화면 한 부분이 이름 목록(Vocab, 864개) 중 무엇인지.
 * 두 가지가 있다 (같은 이름 목록 · 같은 점수 눈금):
 *  - 작은 모델 (student.onnx, 224px, 30MB) — 큰 모델을 흉내 내도록 학습한 것. 빨라서 실시간 구도에 쓴다.
 *  - 큰 모델 (big.onnx, 256px) — 학습 없이 그대로 가져온 SigLIP2 SO400M 의 그림 부분 (Apache-2.0).
 *    훨씬 잘 맞히지만 느려서, 대상 고르기·직접 고르기에서 이름을 붙일 때만 쓴다.
 * 모델 안에서 정규화 · 이름표 비교까지 하므로 여기서는 잘라서 넣고 확률만 계산한다.
 * 한 모델을 여러 스레드가 동시에 부르면 차례로 돈다 (모델마다 잠금).
 */
class Recognizer private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    private val vocab: Vocab,
    /** 모델이 받는 한 변 */
    val res: Int,
    private val maxBatch: Int,
    private val label: String,
    /** 물체 상자 밖을 회색으로 가리고 본다 (큰 모델) — 아니면 상자 둘레 정사각형 그대로 (작은 모델: 학습 때와 같게) */
    private val letter: Boolean,
    private val leaf: Float,
    private val wide: Float,
) {
    class Guess(
        /** 가장 그럴듯한 이름과 그 확률 */
        val word: Vocab.Word,
        val p: Float,
        val second: Vocab.Word?,
        val p2: Float,
        /** 보여 줄 이름: 확실하면 그 이름, 아니면 넓은 이름 (참새 → 새), 그것도 모르면 null */
        val named: Vocab.Named?,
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
        override fun toString() = "${named?.ko} ← ${word.ko} %.2f · ${second?.ko} %.2f · bg %.2f · 면 %.2f".format(p, p2, bgP, surfaceP)
    }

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
        L.d { "recog[$label]: n=$n ${(System.nanoTime() - t0) / 1_000_000}ms ${out.joinToString(" | ")}" }
        out
    }

    private fun guess(lg: FloatArray, emb: FloatArray, objects: Boolean): Guess {
        val p = vocab.probs(lg, objects)
        val words = vocab.words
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
        return Guess(words[b1], p[b1], if (b2 >= 0) words[b2] else null, if (b2 >= 0) p[b2] else 0f,
            vocab.name(p, leaf, wide), group, bg, surf, emb)
    }

    /** 내려놓기 — 돌고 있는 것이 끝난 뒤에 닫는다 */
    private fun close() {
        synchronized(runLock) {
            closed = true
            runCatching { session.close() }
        }
    }

    /** 한 모델을 부르고 · 미리 부르고 · (큰 모델은) 한동안 안 쓰면 내려놓는 자리 */
    private class Slot(
        val asset: String, val res: Int, val maxBatch: Int, val threads: Int, val label: String, val mapped: Boolean, val letter: Boolean,
        /** 목록의 이름을 그대로 쓸 만큼 · 넓은 이름을 쓸 만큼 확신 */
        val leaf: Float, val wide: Float,
        /** 이만큼(MB) 남아 있을 때만 부른다 (0 = 따지지 않음) */
        val needMb: Int = 0,
    ) {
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
                if (needMb > 0 && !roomFor(ctx)) return null
                try {
                    inst = load(ctx.applicationContext, this)
                } catch (t: Throwable) {
                    // OutOfMemoryError 도 여기로 — 큰 모델이 없어도 작은 모델로 계속 돈다
                    failed = true
                    L.w("recog[$label]: load failed", t)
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

        /**
         * 메모리가 넉넉한가. 모자란데 억지로 부르면 안드로이드가 카메라나 이 앱을 꺼 버린다 → 부르지 않고 작은 모델로 한다.
         * 폰 자체의 메모리가 작으면 앞으로도 부르지 않고, 지금만 모자라면 다음에 다시 본다.
         */
        private fun roomFor(ctx: Context): Boolean {
            val am = ctx.getSystemService(ActivityManager::class.java) ?: return true
            val m = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            val total = m.totalMem / MB
            val free = (m.availMem - m.threshold) / MB
            if (total < BIG_MIN_TOTAL_MB) failed = true
            val ok = !failed && !m.lowMemory && free >= needMb
            if (!ok) L.w("recog[$label]: not loaded, memory total ${total}MB free ${free}MB")
            return ok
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
            L.d { "recog[$label]: released" }
        }
    }

    companion object {
        const val RES = RecogPrep.RES
        private const val MB = 1L shl 20
        /** 큰 모델이 새로 차지하는 메모리 (재 보니 0.5GB) + 여유 */
        private const val BIG_NEED_MB = 650
        /** 이보다 메모리가 작은 폰(4GB 이하)에서는 큰 모델을 아예 부르지 않는다 (6GB 폰은 5.3GB 쯤으로 보인다) */
        private const val BIG_MIN_TOTAL_MB = 4_700
        /** 큰 모델이 받는 한 변 (tools/export_teacher.py BIG_RES) */
        const val BIG_RES = 256

        private val SMALL = Slot("recog/student.onnx", RES, 6, 4, "small", mapped = false, letter = false, leaf = 0.45f, wide = 0.7f)
        /** 큰 모델은 상자 밖을 회색으로 가리면 더 잘 맞힌다 (Open Images 480 상자: 0.56 → 0.63, 긴 키보드가 특히) */
        private val BIG = Slot("recog/big.onnx", BIG_RES, 2, 4, "big", mapped = true, letter = true, leaf = 0.4f, wide = 0.7f, needMb = BIG_NEED_MB)

        @Volatile private var vocab: Vocab? = null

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

        private fun vocabOf(ctx: Context): Vocab =
            vocab ?: Vocab(ctx.assets.open("recog/vocab.tsv").bufferedReader(Charsets.UTF_8).use { it.readLines() }).also { vocab = it }

        private fun load(ctx: Context, slot: Slot): Recognizer {
            val t0 = System.nanoTime()
            val names = vocabOf(ctx)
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
            val r = Recognizer(env, session, names, slot.res, slot.maxBatch, slot.label, slot.letter, slot.leaf, slot.wide)
            L.d { "recog[${slot.label}]: loaded ${names.words.size} words in ${(System.nanoTime() - t0) / 1_000_000}ms" }
            return r
        }
    }
}
