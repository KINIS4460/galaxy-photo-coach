package kr.photocoach.app.vision

import android.graphics.Bitmap
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import kr.photocoach.app.L
import kr.photocoach.core.Face
import kr.photocoach.core.Obj
import kr.photocoach.core.RectN
import kr.photocoach.core.SceneLabel
import java.io.Closeable
import java.util.concurrent.TimeUnit

/**
 * 구글 ML Kit (휴대폰 안에서 도는 무료 AI, 모델 내장 · 인터넷 불필요).
 * 얼굴 / 물체 / 장면 라벨. 반드시 메인 스레드가 아닌 곳에서 부른다.
 */
class Detectors {
    /**
     * 검출기 하나. ML Kit 은 검출기를 만드는 순간 뒤에서 모델을 부르기 시작한다. 여러 개를 한꺼번에 부르면
     * 아주 드물게 그 라이브러리 안에서 앱이 통째로 꺼져서 (바쁜 에뮬레이터에서 봤음), 처음 쓸 때 하나씩만 만들고
     * 첫 그림을 다 볼 때까지 다른 검출기는 만들지 않는다.
     */
    private class Client<C : Closeable, R>(make: () -> C, private val look: (C, InputImage) -> Task<R>) {
        private val made = lazy(make)
        @Volatile private var warm = false

        fun see(bmp: Bitmap): R? {
            val img = InputImage.fromBitmap(bmp, 0)
            if (warm) return wait(look(made.value, img), 3)
            return synchronized(STARTING) { wait(look(made.value, img), 10).also { if (it != null) warm = true } }
        }

        fun close() {
            if (made.isInitialized()) runCatching { made.value.close() }
        }

        private fun <T> wait(t: Task<T>, seconds: Long): T? = try {
            Tasks.await(t, seconds, TimeUnit.SECONDS)
        } catch (e: Exception) {
            L.w("mlkit", e)
            null
        }
    }

    private val face = Client({
        FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
                .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
                .setContourMode(FaceDetectorOptions.CONTOUR_MODE_NONE)
                .setMinFaceSize(0.06f)
                .build()
        )
    }, { c, i -> c.process(i) })
    /**
     * 항상 한 장씩 따로 보는 모드. 흐름 모드(STREAM_MODE)는 카메라가 초당 여러 장을 이어서 줄 때 쓰는 것이라,
     * 0.4초마다 화면을 한 장씩 캡처하는 이 앱에서는 물체를 한 번도 확정하지 못한다 (1.7까지의 실시간 구도 조정이 그랬음).
     */
    private val objects = Client({
        ObjectDetection.getClient(
            ObjectDetectorOptions.Builder()
                .setDetectorMode(ObjectDetectorOptions.SINGLE_IMAGE_MODE)
                .enableMultipleObjects()
                .enableClassification()
                .build()
        )
    }, { c, i -> c.process(i) })
    private val labeler = Client({
        ImageLabeling.getClient(ImageLabelerOptions.Builder().setConfidenceThreshold(0.45f).build())
    }, { c, i -> c.process(i) })
    /** 고른 대상 부분만 잘라 무엇인지 볼 때 (조금 낮은 문턱) — 인식 모델을 못 부른 폰에서만 쓴다 */
    private val subjLabeler = Client({
        ImageLabeling.getClient(ImageLabelerOptions.Builder().setConfidenceThreshold(0.3f).build())
    }, { c, i -> c.process(i) })

    fun faces(bmp: Bitmap): List<Face> {
        val w = bmp.width.toFloat()
        val h = bmp.height.toFloat()
        val res = face.see(bmp) ?: return emptyList()
        return res.map {
            val b = it.boundingBox
            Face(RectN(b.left / w, b.top / h, b.right / w, b.bottom / h).clip01(), it.headEulerAngleY, 1f)
        }.filter { it.box.w > 0.01f && it.box.h > 0.01f }
    }

    fun objects(bmp: Bitmap): List<Obj> {
        val w = bmp.width.toFloat()
        val h = bmp.height.toFloat()
        val res = objects.see(bmp) ?: return emptyList()
        return res.map { o ->
            val b = o.boundingBox
            val top = o.labels.maxByOrNull { it.confidence }
            Obj(RectN(b.left / w, b.top / h, b.right / w, b.bottom / h).clip01(), top?.text, top?.confidence ?: 0.5f)
        }.filter { it.box.w > 0.01f && it.box.h > 0.01f }
    }

    fun labels(bmp: Bitmap): List<SceneLabel> {
        val res = labeler.see(bmp) ?: return emptyList()
        return res.map { SceneLabel(it.text, it.confidence) }
    }

    fun subjectLabels(bmp: Bitmap): List<SceneLabel> {
        val res = subjLabeler.see(bmp) ?: return emptyList()
        return res.map { SceneLabel(it.text, it.confidence) }
    }

    fun close() {
        subjLabeler.close()
        face.close()
        objects.close()
        labeler.close()
    }

    companion object {
        /** 검출기는 앱을 통틀어 한 번에 하나씩만 켠다 (실시간 화면·찍은 사진 보정·미리 해보기가 겹쳐도) */
        private val STARTING = Any()
    }
}
