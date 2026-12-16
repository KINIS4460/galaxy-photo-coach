package kr.photocoach.app.vision

import android.graphics.Bitmap
import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import kr.photocoach.core.Face
import kr.photocoach.core.Obj
import kr.photocoach.core.RectN
import kr.photocoach.core.SceneLabel
import java.util.concurrent.TimeUnit

/**
 * 구글 ML Kit (휴대폰 안에서 도는 무료 AI, 모델 내장 · 인터넷 불필요).
 * 얼굴 / 물체 / 장면 라벨. 반드시 메인 스레드가 아닌 곳에서 부른다.
 */
class Detectors {
    private val face = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
            .setContourMode(FaceDetectorOptions.CONTOUR_MODE_NONE)
            .setMinFaceSize(0.06f)
            .build()
    )
    /**
     * 항상 한 장씩 따로 보는 모드. 흐름 모드(STREAM_MODE)는 카메라가 초당 여러 장을 이어서 줄 때 쓰는 것이라,
     * 0.4초마다 화면을 한 장씩 캡처하는 이 앱에서는 물체를 한 번도 확정하지 못한다 (1.7까지의 실시간 구도 조정이 그랬음).
     */
    private val objects = ObjectDetection.getClient(
        ObjectDetectorOptions.Builder()
            .setDetectorMode(ObjectDetectorOptions.SINGLE_IMAGE_MODE)
            .enableMultipleObjects()
            .enableClassification()
            .build()
    )
    private val labeler = ImageLabeling.getClient(
        ImageLabelerOptions.Builder().setConfidenceThreshold(0.45f).build()
    )
    /** 고른 대상 부분만 잘라 무엇인지 볼 때 (조금 낮은 문턱) */
    private val subjLabeler = ImageLabeling.getClient(
        ImageLabelerOptions.Builder().setConfidenceThreshold(0.3f).build()
    )

    private fun <T> wait(t: Task<T>): T? = try {
        Tasks.await(t, 3, TimeUnit.SECONDS)
    } catch (e: Exception) {
        Log.w(TAG, "mlkit: ${e.message}")
        null
    }

    fun faces(bmp: Bitmap): List<Face> {
        val w = bmp.width.toFloat()
        val h = bmp.height.toFloat()
        val res = wait(face.process(InputImage.fromBitmap(bmp, 0))) ?: return emptyList()
        return res.map {
            val b = it.boundingBox
            Face(RectN(b.left / w, b.top / h, b.right / w, b.bottom / h).clip01(), it.headEulerAngleY, 1f)
        }.filter { it.box.w > 0.01f && it.box.h > 0.01f }
    }

    fun objects(bmp: Bitmap): List<Obj> {
        val w = bmp.width.toFloat()
        val h = bmp.height.toFloat()
        val res = wait(objects.process(InputImage.fromBitmap(bmp, 0))) ?: return emptyList()
        return res.map { o ->
            val b = o.boundingBox
            val top = o.labels.maxByOrNull { it.confidence }
            Obj(RectN(b.left / w, b.top / h, b.right / w, b.bottom / h).clip01(), top?.text, top?.confidence ?: 0.5f)
        }.filter { it.box.w > 0.01f && it.box.h > 0.01f }
    }

    fun labels(bmp: Bitmap): List<SceneLabel> {
        val res = wait(labeler.process(InputImage.fromBitmap(bmp, 0))) ?: return emptyList()
        return res.map { SceneLabel(it.text, it.confidence) }
    }

    fun subjectLabels(bmp: Bitmap): List<SceneLabel> {
        val res = wait(subjLabeler.process(InputImage.fromBitmap(bmp, 0))) ?: return emptyList()
        return res.map { SceneLabel(it.text, it.confidence) }
    }

    fun close() {
        runCatching { subjLabeler.close() }
        runCatching { face.close() }
        runCatching { objects.close() }
        runCatching { labeler.close() }
    }

    companion object { const val TAG = "PhotoCoach" }
}
