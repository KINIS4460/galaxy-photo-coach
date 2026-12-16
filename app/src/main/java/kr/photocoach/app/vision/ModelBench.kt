package kr.photocoach.app.vision

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 시험용 속도 재기 (logcat "PhotoCoach" bench:).
 *  1. 앱에 든 큰 모델을 실제로 쓰는 길 그대로 불러서: 불러오는 시간, 늘어난 메모리, 물체 하나 보는 시간.
 *  2. 앱 바깥 폴더(Android/data/kr.photocoach.app/files/bench)에 adb 로 넣은 .onnx 가 있으면 그것도 (작은 것부터).
 * 앱을 `am start -n kr.photocoach.app/.ui.MainActivity --ez bench true` 로 열 때만 돈다.
 */
object ModelBench {
    @Volatile private var running = false

    fun runAsync(ctx: Context) {
        if (running) return
        running = true
        val app = ctx.applicationContext
        Thread({
            try {
                run(app)
            } catch (t: Throwable) {
                Log.w(Detectors.TAG, "bench: failed", t)
            } finally {
                running = false
            }
        }, "bench").start()
    }

    private fun run(ctx: Context) {
        appSmall(ctx)
        appModel(ctx)
        val dir = ctx.getExternalFilesDir("bench")
        val files = dir?.listFiles { f -> f.name.endsWith(".onnx") }?.sortedBy { it.length() }.orEmpty()
        if (files.isNotEmpty()) Log.i(Detectors.TAG, "bench: ${files.size} models in $dir")
        val env = OrtEnvironment.getEnvironment()
        for (threads in intArrayOf(4, 6)) {
            for (f in files) {
                try {
                    one(env, f, if (f.name.startsWith("big")) 256 else 224, threads)
                } catch (t: Throwable) {
                    Log.w(Detectors.TAG, "bench: ${f.name} t$threads failed", t)
                }
                System.gc()
            }
        }
        Log.i(Detectors.TAG, "bench: done")
    }

    /** 앱에 든 작은 모델 — 실시간 구도와 둘러보기 중간 이름에서 쓰는 그대로 */
    private fun appSmall(ctx: Context) {
        val had = Recognizer.ready != null
        val t0 = System.nanoTime()
        val r = Recognizer.get(ctx)
        val loadMs = (System.nanoTime() - t0) / 1_000_000
        if (r == null) {
            Log.w(Detectors.TAG, "bench: app student.onnx failed to load (${loadMs}ms)")
            return
        }
        val crop = FloatArray(3 * r.res * r.res) { ((it * 37) % 256).toFloat() }
        r.classifyCrop(crop)
        val ms = LongArray(5) {
            val a = System.nanoTime()
            r.classifyCrop(crop)
            (System.nanoTime() - a) / 1_000_000
        }
        ms.sort()
        Log.i(Detectors.TAG, "bench: app small ${if (had) "이미 올라와 있음" else "load ${loadMs}ms"}, " +
            "물체 하나 ${ms[2]}ms (최소 ${ms[0]}, 최대 ${ms[4]})")
    }

    /** 앱에 든 큰 모델 — 대상 고르기에서 쓰는 그대로 */
    private fun appModel(ctx: Context) {
        Recognizer.releaseBigIfIdle(0)
        val m0 = mem()
        val t0 = System.nanoTime()
        val r = Recognizer.big(ctx)
        val loadMs = (System.nanoTime() - t0) / 1_000_000
        val m1 = mem()
        if (r == null) {
            Log.w(Detectors.TAG, "bench: app big.onnx failed to load (${loadMs}ms)")
            return
        }
        val crop = FloatArray(3 * r.res * r.res) { ((it * 37) % 256).toFloat() }
        r.classifyCrop(crop)
        val ms = LongArray(4) {
            val a = System.nanoTime()
            r.classifyCrop(crop)
            (System.nanoTime() - a) / 1_000_000
        }
        ms.sort()
        val m2 = mem()
        Log.i(Detectors.TAG, "bench: app big load ${loadMs}ms, 물체 하나 ${ms[1]}ms (최소 ${ms[0]}, 최대 ${ms[3]}), " +
            "메모리 anon ${m0.first}→${m1.first}→${m2.first}MB file ${m0.second}→${m1.second}→${m2.second}MB")
        Recognizer.releaseBigIfIdle(0)
        System.gc()
        Log.i(Detectors.TAG, "bench: after release anon ${mem().first}MB")
    }

    /** 이 프로세스의 (익명 메모리, 파일에 비춘 메모리) MB — /proc/self/status */
    private fun mem(): Pair<Long, Long> {
        var anon = -1L
        var file = -1L
        runCatching {
            File("/proc/self/status").forEachLine { l ->
                val v = l.substringAfter(':').trim().substringBefore(' ').toLongOrNull() ?: return@forEachLine
                if (l.startsWith("RssAnon:")) anon = v / 1024
                if (l.startsWith("RssFile:")) file = v / 1024
            }
        }
        return anon to file
    }

    private fun one(env: OrtEnvironment, f: File, res: Int, threads: Int) {
        val m0 = mem()
        val t0 = System.nanoTime()
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            addConfigEntry("session.intra_op.allow_spinning", "0")
            addConfigEntry("session.inter_op.allow_spinning", "0")
        }
        env.createSession(f.absolutePath, opts).use { s ->
            val loadMs = (System.nanoTime() - t0) / 1_000_000
            val line = StringBuilder("bench: ${f.name} ${f.length() / 1_000_000}MB t$threads load ${loadMs}ms anon +${mem().first - m0.first}MB")
            for (n in intArrayOf(1, 2)) {
                val per = 3 * res * res
                val buf = ByteBuffer.allocateDirect(n * per * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                for (i in 0 until n * per) buf.put(((i * 37) % 256).toFloat())
                buf.flip()
                OnnxTensor.createTensor(env, buf, longArrayOf(n.toLong(), 3, res.toLong(), res.toLong())).use { t ->
                    s.run(mapOf("image" to t)).close()
                    val ms = LongArray(3) {
                        val a = System.nanoTime()
                        s.run(mapOf("image" to t)).close()
                        (System.nanoTime() - a) / 1_000_000
                    }
                    ms.sort()
                    line.append(" | n=$n ${ms[1]}ms (${ms[1] / n}ms/장, 최소 ${ms[0]})")
                }
            }
            Log.i(Detectors.TAG, line.toString())
        }
    }
}
