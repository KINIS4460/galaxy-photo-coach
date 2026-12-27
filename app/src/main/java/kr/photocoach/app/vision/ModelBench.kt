package kr.photocoach.app.vision

import android.content.Context
import java.io.File
import kr.photocoach.app.L

/**
 * 시험용 속도 재기 (logcat "PhotoCoach" bench:): 앱에 든 모델을 실제로 쓰는 길 그대로 불러서
 * 불러오는 시간, 늘어난 메모리, 물체 하나 보는 시간을 잰다. 앱에 든 모델 말고는 아무 파일도 읽지 않는다.
 * 시험용 기록을 켠 폰(L.on — 컴퓨터에 연결해야만 켤 수 있다)에서
 * `am start -n kr.photocoach.app/.ui.MainActivity --ez bench true` 로 열 때만 돈다. 다른 앱은 부를 수 없다.
 */
object ModelBench {
    @Volatile private var running = false

    fun runAsync(ctx: Context) {
        if (!L.on || running) return
        running = true
        val app = ctx.applicationContext
        Thread({
            try {
                run(app)
            } catch (t: Throwable) {
                L.w("bench: failed", t)
            } finally {
                running = false
            }
        }, "bench").start()
    }

    private fun run(ctx: Context) {
        appSmall(ctx)
        appModel(ctx)
        L.d { "bench: done" }
    }

    /** 앱에 든 작은 모델 — 실시간 구도와 둘러보기 중간 이름에서 쓰는 그대로 */
    private fun appSmall(ctx: Context) {
        val had = Recognizer.ready != null
        val t0 = System.nanoTime()
        val r = Recognizer.get(ctx)
        val loadMs = (System.nanoTime() - t0) / 1_000_000
        if (r == null) {
            L.w("bench: app student.onnx failed to load (${loadMs}ms)")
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
        L.d { "bench: app small ${if (had) "이미 올라와 있음" else "load ${loadMs}ms"}, " +
            "물체 하나 ${ms[2]}ms (최소 ${ms[0]}, 최대 ${ms[4]})" }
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
            L.w("bench: app big.onnx failed to load (${loadMs}ms)")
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
        L.d { "bench: app big load ${loadMs}ms, 물체 하나 ${ms[1]}ms (최소 ${ms[0]}, 최대 ${ms[3]}), " +
            "메모리 anon ${m0.first}→${m1.first}→${m2.first}MB file ${m0.second}→${m1.second}→${m2.second}MB" }
        Recognizer.releaseBigIfIdle(0)
        System.gc()
        L.d { "bench: after release anon ${mem().first}MB" }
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
}
