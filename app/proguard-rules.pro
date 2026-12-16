# ML Kit 은 자체 consumer rules 가 있다.
-keep class kr.photocoach.core.** { *; }
-dontwarn com.google.android.gms.**
# ONNX Runtime: 네이티브 코드가 자바 클래스를 이름으로 찾는다
-keep class ai.onnxruntime.** { *; }
