package kr.photocoach.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kr.photocoach.app.App
import kr.photocoach.app.Prefs
import kr.photocoach.app.photo.PhotoProcessor
import kr.photocoach.app.vision.Detectors
import kr.photocoach.app.vision.Namer
import kr.photocoach.app.vision.Recognizer
import kr.photocoach.app.vision.SceneAnalyzer
import kr.photocoach.core.ColorGrader
import kr.photocoach.core.ColorStats
import kr.photocoach.core.CompositionResult
import kr.photocoach.core.Hint
import kr.photocoach.core.SceneType
import kr.photocoach.core.SubjectClass
import kr.photocoach.core.SubjectKind
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** 갤러리 사진 한 장으로 구도 박스·색감 보정을 미리 보는 화면 */
private class Analyzed(
    val name: String,
    val bmp: Bitmap,
    val px: IntArray,
    val stats: ColorStats,
    val scene: SceneType,
    val faces: Boolean,
    val comp: CompositionResult?,
    /** 자동 구도가 잡은 대상의 이름 (인식 모델) */
    val subjectName: String?,
    /** 그 대상이 벽·바닥 같은 배경 */
    val subjectBg: Boolean,
)

private class Graded(val bmp: Bitmap, val summary: String)

private fun displayName(ctx: Context, uri: Uri): String {
    val n = runCatching {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()
    // 사진 선택기는 이름 대신 번호만 주기도 한다 → 날짜로 이름 짓기
    if (n == null || n.substringBeforeLast('.').all { it.isDigit() }) {
        return "사진_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.KOREA).format(java.util.Date()) + ".jpg"
    }
    return n
}

private fun analyzePhoto(ctx: Context, uri: Uri): Analyzed {
    val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, uri)) { dec, info, _ ->
        dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        dec.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        val w = info.size.width
        val h = info.size.height
        val maxPx = 1600L * 1200L
        if (w.toLong() * h > maxPx) {
            val s = sqrt(maxPx.toDouble() / (w.toLong() * h))
            dec.setTargetSize((w * s).toInt().coerceAtLeast(1), (h * s).toInt().coerceAtLeast(1))
        }
    }.let { if (it.config != Bitmap.Config.ARGB_8888) it.copy(Bitmap.Config.ARGB_8888, false) else it }
    val m = max(bmp.width, bmp.height)
    val small = if (m > 720) Bitmap.createScaledBitmap(bmp, bmp.width * 720 / m, bmp.height * 720 / m, true) else bmp
    val det = Detectors()
    try {
        val res = SceneAnalyzer(det).analyze(small, emptyList(), wantComp = true, wantColor = false, strength = 0f, live = false)
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        // 카메라에서와 같게: 대상이 무엇인지, 배경(벽·바닥)인지
        val sub = res.comp?.subject
        val nm = when {
            sub == null -> null
            sub.kind == SubjectKind.FACE || sub.kind == SubjectKind.GROUP -> Namer.Naming(SubjectClass.PERSON, "사람", 1f)
            // 사진 한 장은 기다려도 되니 큰 모델로 (못 부르면 작은 모델)
            else -> (Recognizer.big(ctx) ?: Recognizer.get(ctx))?.let { r ->
                runCatching { Namer.fromGuess(r.classify(res.img, listOf(sub.box))[0]) }.getOrNull()
            }.also { Recognizer.releaseBigLater() }
        }
        return Analyzed(displayName(ctx, uri), bmp, px, res.stats, res.scene, res.det.faces.isNotEmpty(), res.comp,
            nm?.label ?: nm?.cls?.takeIf { it != SubjectClass.UNKNOWN }?.ko, nm?.surface == true)
    } finally {
        det.close()
        if (small !== bmp) small.recycle()
    }
}

private fun grade(a: Analyzed, strength: Int): Graded {
    val plan = ColorGrader.plan(a.stats, a.scene, Prefs.STRENGTHS[strength], a.faces)
    val lut = ColorGrader.buildLut(plan, 33)
    val out = a.px.copyOf()
    lut.apply(out)
    return Graded(Bitmap.createBitmap(out, a.bmp.width, a.bmp.height, Bitmap.Config.ARGB_8888), plan.summary)
}

@Composable
fun TestScreen(uri: Uri, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var data by remember { mutableStateOf<Analyzed?>(null) }
    var failed by remember { mutableStateOf(false) }
    var strength by remember { mutableIntStateOf(App.prefs.strength) }
    var showOrig by remember { mutableStateOf(false) }
    var showBox by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(uri) {
        val r = withContext(Dispatchers.Default) { runCatching { analyzePhoto(ctx, uri) }.getOrNull() }
        if (r == null) failed = true else data = r
    }
    val graded by produceState<Graded?>(null, data, strength) {
        val a = data ?: return@produceState
        value = withContext(Dispatchers.Default) { grade(a, strength) }
    }

    Column(
        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("‹ 돌아가기", color = Sub, fontSize = 15.sp, modifier = Modifier.clip(RoundedCornerShape(10.dp))
                .pointerInput(Unit) { detectTapGestures { onBack() } }.padding(vertical = 6.dp, horizontal = 2.dp))
        }
        val a = data
        if (a == null) {
            Box(Modifier.fillMaxWidth().height(320.dp), contentAlignment = Alignment.Center) {
                if (failed) Text("사진을 열 수 없어요", color = Bad)
                else Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Accent)
                    Text("장면 분석 중…", color = Sub, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
                }
            }
            return@Column
        }
        val g = graded
        val shown = if (showOrig || g == null) a.bmp else g.bmp
        // 찍을 대상이 없으면 (벽·바닥만, 또는 아무것도 없음) 박스를 그리지 않는다
        val bgOnly = a.comp?.let { a.subjectBg || (it.keep && it.hint == Hint.NONE) } ?: false
        Box(
            Modifier.fillMaxWidth().aspectRatio(a.bmp.width.toFloat() / a.bmp.height).clip(RoundedCornerShape(14.dp))
                .pointerInput(Unit) {
                    detectTapGestures(onPress = { showOrig = true; tryAwaitRelease(); showOrig = false })
                },
        ) {
            Image(shown.asImageBitmap(), contentDescription = null, contentScale = ContentScale.FillBounds, modifier = Modifier.matchParentSize())
            val comp = a.comp
            if (comp != null && showBox && !bgOnly) CompOverlay(comp, comp.keep, Modifier.matchParentSize())
            if (showOrig) {
                Text("원본", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.align(Alignment.TopStart).padding(10.dp).clip(RoundedCornerShape(8.dp))
                        .background(Color(0x99000000)).padding(horizontal = 8.dp, vertical = 3.dp))
            }
        }
        Text("사진을 누르고 있으면 원본이 보여요", color = Sub, fontSize = 12.sp)

        Section("구도") {
            val comp = a.comp
            if (comp == null) Text("분석 결과 없음", color = Sub)
            else {
                Text(
                    if (bgOnly) "찍을 대상이 안 보여요" else if (comp.keep) "구도 좋아요 — 이대로 찍어도 돼요" else comp.message,
                    color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                )
                if (bgOnly) Text(
                    if (a.subjectBg) "벽·바닥 같은 배경만 보여요 · 카메라에서 대상 고르기로 찾아보세요"
                    else "사람·물건 같은 대상도, 수평선도 안 보여요 · 카메라에서 대상 고르기로 찾아보세요",
                    color = Sub, fontSize = 13.sp,
                )
                else if (!comp.keep && comp.reason.isNotEmpty()) Text(comp.reason, color = Sub, fontSize = 13.sp)
                if (!a.subjectBg) a.subjectName?.let { Text("대상: $it", color = Color(0xFFFFC9A8), fontSize = 13.sp) }
                if (!bgOnly) Text(
                    if (comp.keep) "초록 모서리 = 지금 구도 그대로가 좋아요" else "흰 박스 = 이렇게 담으면 더 잘 나오는 영역",
                    color = Sub, fontSize = 12.sp,
                )
                if (!bgOnly) OutlinedButton(onClick = { showBox = !showBox }, shape = RoundedCornerShape(12.dp)) {
                    Text(if (showBox) "박스 숨기기" else "박스 보기", color = Color.White, fontSize = 13.sp)
                }
            }
        }

        Section("색감") {
            Text("${a.scene.ko} · ${a.scene.look}", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Text(g?.summary ?: "보정 중…", color = Color(0xFFFFC9A8), fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (i in 0..2) Chip(Prefs.STRENGTH_NAMES[i], strength == i) { strength = i; saved = null }
            }
            Button(
                onClick = {
                    if (saving) return@Button
                    saving = true
                    val s = Prefs.STRENGTHS[strength]
                    scope.launch {
                        val r = withContext(Dispatchers.IO) {
                            val p = PhotoProcessor(ctx)
                            try { p.process(uri, a.name, s) } finally { p.close() }
                        }
                        saving = false
                        saved = if (r != null) "저장했어요 · 갤러리 '사진코치' 앨범" else "저장하지 못했어요"
                    }
                },
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = Color.Black),
            ) { Text(if (saving) "저장 중…" else "보정본 저장 (원본 크기)", fontSize = 14.sp) }
            saved?.let { Text(it, color = Good, fontSize = 12.sp) }
        }
    }
}

@Composable
private fun CompOverlay(c: CompositionResult, good: Boolean, modifier: Modifier) {
    Canvas(modifier) {
        val b = c.box
        val l = b.l * size.width
        val t = b.t * size.height
        val w = b.w * size.width
        val h = b.h * size.height
        val r = 8.dp.toPx()
        if (!c.keep) {
            val p = Path().apply {
                fillType = PathFillType.EvenOdd
                addRect(androidx.compose.ui.geometry.Rect(0f, 0f, size.width, size.height))
                addRoundRect(androidx.compose.ui.geometry.RoundRect(l, t, l + w, t + h, CornerRadius(r)))
            }
            drawPath(p, Color(0x66000000))
            for (k in 1..2) {
                drawLine(Color(0x66FFFFFF), Offset(l + w * k / 3f, t), Offset(l + w * k / 3f, t + h), 1.dp.toPx())
                drawLine(Color(0x66FFFFFF), Offset(l, t + h * k / 3f), Offset(l + w, t + h * k / 3f), 1.dp.toPx())
            }
        }
        drawRoundRect(Color(0x55000000), Offset(l, t), Size(w, h), CornerRadius(r), style = Stroke(5.dp.toPx()))
        drawRoundRect(Color.White, Offset(l, t), Size(w, h), CornerRadius(r), style = Stroke(2.5.dp.toPx()))
        val acc = if (good) Good else Color.White
        val len = min(w, h) * 0.12f
        val sw = 4.dp.toPx()
        for ((cx, cy, sx, sy) in listOf(
            Quad(l, t, 1f, 1f), Quad(l + w, t, -1f, 1f), Quad(l, t + h, 1f, -1f), Quad(l + w, t + h, -1f, -1f),
        )) {
            drawLine(acc, Offset(cx, cy), Offset(cx + sx * len, cy), sw, StrokeCap.Round)
            drawLine(acc, Offset(cx, cy), Offset(cx, cy + sy * len), sw, StrokeCap.Round)
        }
    }
}

private data class Quad(val a: Float, val b: Float, val c: Float, val d: Float)
