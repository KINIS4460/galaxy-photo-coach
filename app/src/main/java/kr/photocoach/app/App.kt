package kr.photocoach.app

import android.app.Application
import android.content.Context
import android.content.SharedPreferences

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
    }

    companion object {
        lateinit var prefs: Prefs
            private set
    }
}

/** 사용자 설정 (서비스와 화면이 함께 씀). */
class Prefs(ctx: Context) {
    val sp: SharedPreferences = ctx.getSharedPreferences("coach", Context.MODE_PRIVATE)

    var compOn: Boolean
        get() = sp.getBoolean(K_COMP, false)
        set(v) = sp.edit().putBoolean(K_COMP, v).apply()

    var colorOn: Boolean
        get() = sp.getBoolean(K_COLOR, false)
        set(v) = sp.edit().putBoolean(K_COLOR, v).apply()

    /** 0 약 / 1 중 / 2 강 */
    var strength: Int
        get() = sp.getInt(K_STRENGTH, 1)
        set(v) = sp.edit().putInt(K_STRENGTH, v.coerceIn(0, 2)).apply()

    val strengthValue: Float get() = STRENGTHS[strength]

    var vibrate: Boolean
        get() = sp.getBoolean("vibrate", true)
        set(v) = sp.edit().putBoolean("vibrate", v).apply()

    var grid: Boolean
        get() = sp.getBoolean(K_GRID, true)
        set(v) = sp.edit().putBoolean(K_GRID, v).apply()

    var cameraPkgs: Set<String>
        get() = sp.getStringSet(K_PKGS, null) ?: setOf(SAMSUNG_CAMERA)
        set(v) = sp.edit().putStringSet(K_PKGS, HashSet(v)).apply()

    /** 동그라미 위치: 오른쪽/왼쪽 가장자리 + 화면 높이 비율 (화면이 돌아가도 같은 자리) */
    var bubbleRight: Boolean
        get() = sp.getBoolean("bubble_right", true)
        set(v) = sp.edit().putBoolean("bubble_right", v).apply()

    var bubbleYf: Float
        get() = sp.getFloat("bubble_yf", 0.42f)
        set(v) = sp.edit().putFloat("bubble_yf", v).apply()

    var cardCollapsed: Boolean
        get() = sp.getBoolean("card_collapsed", false)
        set(v) = sp.edit().putBoolean("card_collapsed", v).apply()

    var savedCount: Int
        get() = sp.getInt("saved_count", 0)
        set(v) = sp.edit().putInt("saved_count", v).apply()

    companion object {
        const val SAMSUNG_CAMERA = "com.sec.android.app.camera"
        const val K_COMP = "comp_on"
        const val K_COLOR = "color_on"
        const val K_STRENGTH = "strength"
        const val K_GRID = "grid"
        const val K_PKGS = "camera_pkgs"
        val STRENGTHS = floatArrayOf(0.45f, 0.7f, 1f)
        val STRENGTH_NAMES = arrayOf("약", "중", "강")
        const val SAVE_DIR = "DCIM/사진코치"
    }
}
