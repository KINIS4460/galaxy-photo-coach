package kr.photocoach.app

import android.util.Log

/**
 * 시험용 기록 (logcat "PhotoCoach").
 * 평소에는 남기지 않는다 — 카메라에 비친 물건 이름, 화면 자리, 사진 이름 같은 것이 폰의 기록에 쌓이지 않게.
 * 고칠 때만 폰을 컴퓨터에 연결해서 켠다. 폰을 껐다 켜면 다시 꺼진다:
 *   adb shell setprop log.tag.PhotoCoach DEBUG
 */
object L {
    const val TAG = "PhotoCoach"

    /** 시험용 기록이 켜져 있나 (컴퓨터에 연결해야만 켤 수 있다) */
    val on: Boolean get() = Log.isLoggable(TAG, Log.DEBUG)

    inline fun d(msg: () -> String) {
        if (on) Log.d(TAG, msg())
    }

    /** 고장 기록: 평소에는 어디서 어떤 종류의 고장인지만 (사진 이름이나 주소가 들었을 수 있는 설명은 뺀다) */
    fun w(what: String, t: Throwable? = null) {
        if (on) Log.w(TAG, what, t) else Log.w(TAG, if (t == null) what else "$what (${t.javaClass.simpleName})")
    }
}
