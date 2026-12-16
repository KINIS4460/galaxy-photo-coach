package kr.photocoach.app.vision

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.Display
import java.util.concurrent.Executor

/**
 * 카메라 화면 한 컷 가져오기 (접근성 화면 캡처).
 * 안드로이드 14+ 는 카메라 창만 캡처해서 우리가 그린 박스가 섞이지 않게 하고,
 * 안 되면 전체 화면 캡처 + 우리 표시 영역을 분석에서 빼는 방식으로 돌아간다.
 */
class FrameGrabber(private val svc: AccessibilityService, private val exec: Executor) {
    /** 창 단위 캡처 사용 여부 (실패가 이어지면 끈다) */
    @Volatile var windowCapture = Build.VERSION.SDK_INT >= 34
    private var windowFails = 0

    class Frame(
        /** 소프트웨어 ARGB_8888 */
        val bmp: Bitmap,
        /** 이 이미지 (0,0) 의 화면 좌표 */
        val originX: Int,
        val originY: Int,
        /** 전체 화면 캡처면 true (우리 표시가 섞여 있음) */
        val wholeScreen: Boolean,
    )

    /** cb 는 exec 스레드에서 불린다. frame 이 null 이면 err 에 이유 코드. */
    fun grab(windowId: Int, windowBounds: Rect, cb: (Frame?, Int) -> Unit) {
        if (windowCapture && windowId >= 0 && Build.VERSION.SDK_INT >= 34) {
            grabWindow(windowId, windowBounds, cb)
            return
        }
        svc.takeScreenshot(Display.DEFAULT_DISPLAY, exec, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                val b = toSoftware(r)
                cb(b?.let { Frame(it, 0, 0, true) }, if (b == null) -1 else 0)
            }

            override fun onFailure(errorCode: Int) = cb(null, errorCode)
        })
    }

    private fun grabWindow(windowId: Int, windowBounds: Rect, cb: (Frame?, Int) -> Unit) {
        if (Build.VERSION.SDK_INT < 34) return
        svc.takeScreenshotOfWindow(windowId, exec, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                windowFails = 0
                val b = toSoftware(r)
                cb(b?.let { Frame(it, windowBounds.left, windowBounds.top, false) }, if (b == null) -1 else 0)
            }

            override fun onFailure(errorCode: Int) {
                if (errorCode != AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && ++windowFails >= 3) {
                    Log.i(Detectors.TAG, "window capture off (err $errorCode)")
                    windowCapture = false
                }
                cb(null, errorCode)
            }
        })
    }

    private fun toSoftware(r: AccessibilityService.ScreenshotResult): Bitmap? {
        val hb = r.hardwareBuffer
        return try {
            val hw = Bitmap.wrapHardwareBuffer(hb, r.colorSpace) ?: return null
            val sw = hw.copy(Bitmap.Config.ARGB_8888, false)
            hw.recycle()
            sw
        } catch (e: Exception) {
            Log.w(Detectors.TAG, "screenshot copy: ${e.message}")
            null
        } finally {
            hb.close()
        }
    }
}
