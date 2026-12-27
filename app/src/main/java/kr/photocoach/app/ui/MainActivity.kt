package kr.photocoach.app.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kr.photocoach.app.App
import kr.photocoach.app.BuildConfig
import kr.photocoach.app.CoachService
import kr.photocoach.app.Prefs

val Bg = Color(0xFF101014)
val CardBg = Color(0xFF1A1B21)
val Line = Color(0x22FFFFFF)
val Sub = Color(0xFFA9ADB8)
val Accent = Color(0xFFFFB38A)
val Good = Color(0xFF6EE7A8)
val Bad = Color(0xFFFF8A80)

class MainActivity : ComponentActivity() {
    private var resumeTick by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra("bench", false) == true) kr.photocoach.app.vision.ModelBench.runAsync(this)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Accent, background = Bg, surface = CardBg)) {
                Box(Modifier.fillMaxSize().background(Bg)) {
                    Root(resumeTick)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra("bench", false)) kr.photocoach.app.vision.ModelBench.runAsync(this)
    }

    override fun onResume() {
        super.onResume()
        resumeTick++
    }
}

@Composable
private fun Root(tick: Int) {
    var testUri by remember { mutableStateOf<Uri?>(null) }
    val uri = testUri
    if (uri != null) {
        BackHandler { testUri = null }
        TestScreen(uri) { testUri = null }
    } else {
        MainScreen(tick) { testUri = it }
    }
}

fun a11yEnabled(ctx: Context): Boolean {
    val s = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
    val me = ComponentName(ctx, CoachService::class.java)
    return s.split(':').any { ComponentName.unflattenFromString(it) == me }
}

private fun photoPerms(): Array<String> = if (Build.VERSION.SDK_INT >= 33)
    arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.ACCESS_MEDIA_LOCATION)
else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.ACCESS_MEDIA_LOCATION)

fun photoGranted(ctx: Context): Boolean =
    ctx.checkSelfPermission(photoPerms()[0]) == PackageManager.PERMISSION_GRANTED

private fun partialPhotos(ctx: Context): Boolean = Build.VERSION.SDK_INT >= 34 && !photoGranted(ctx) &&
    ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED

private fun cameraApps(ctx: Context): List<Pair<String, String>> {
    val pm = ctx.packageManager
    val pkgs = LinkedHashSet<String>()
    for (a in listOf(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA, MediaStore.ACTION_IMAGE_CAPTURE)) {
        runCatching { pm.queryIntentActivities(Intent(a), 0) }.getOrNull()?.forEach { pkgs.add(it.activityInfo.packageName) }
    }
    pkgs.addAll(App.prefs.cameraPkgs)
    return pkgs.map { p ->
        val label = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(p, 0)).toString() }.getOrNull()
        p to (label ?: p)
    }.filter { (p, l) -> l != p || p in App.prefs.cameraPkgs }
        .sortedByDescending { it.first == Prefs.SAMSUNG_CAMERA }
}

private fun openCamera(ctx: Context) {
    val pm = ctx.packageManager
    val pkgs = App.prefs.cameraPkgs
    val pick = (listOf(Prefs.SAMSUNG_CAMERA) + pkgs).firstOrNull { p ->
        p in pkgs && runCatching { pm.getApplicationInfo(p, 0) }.isSuccess
    }
    val i = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (pick != null) i.setPackage(pick)
    runCatching { ctx.startActivity(i) }.onFailure {
        pick?.let { p -> pm.getLaunchIntentForPackage(p)?.let { ctx.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
    }
}

@Composable
private fun MainScreen(tick: Int, onTest: (Uri) -> Unit) {
    val ctx = LocalContext.current
    val prefs = App.prefs
    var refresh by remember { mutableIntStateOf(0) }
    val key = tick + refresh
    val a11y = remember(key) { a11yEnabled(ctx) }
    val photos = remember(key) { photoGranted(ctx) }
    val partial = remember(key) { partialPhotos(ctx) }
    var grid by remember { mutableStateOf(prefs.grid) }
    var vibrate by remember { mutableStateOf(prefs.vibrate) }
    var strength by remember { mutableIntStateOf(prefs.strength) }
    var pkgs by remember { mutableStateOf(prefs.cameraPkgs) }
    val apps = remember(key) { cameraApps(ctx) }
    val saved = remember(key) { prefs.savedCount }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh++ }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { u -> if (u != null) onTest(u) }

    Column(
        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(Modifier.padding(top = 8.dp, bottom = 2.dp)) {
            Text("사진코치", fontSize = 30.sp, fontWeight = FontWeight.Bold, color = Color.White)
            Text("갤럭시 카메라 위에 구도 박스와 색감 보정을 띄워줘요", fontSize = 14.sp, color = Sub)
        }

        Section("준비") {
            SetupRow(
                title = "접근성 권한",
                desc = "카메라 화면 위에 동그라미를 띄우고 화면을 분석하는 데 필요해요",
                ok = a11y,
                action = if (a11y) "설정" else "켜기",
            ) { ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            if (!a11y) {
                Hint(
                    "접근성 → 설치된 앱 → '사진코치 카메라 도우미' → 켜기\n" +
                        "회색으로 막혀서 '제한된 설정'이라고 나오면: 아래 버튼 → 오른쪽 위 ⋮ → '제한된 설정 허용' → 다시 접근성에서 켜기"
                )
                SmallButton("앱 정보 열기 (제한된 설정 풀기)") {
                    ctx.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.packageName))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
            Divider()
            SetupRow(
                title = "사진 권한",
                desc = "찍은 사진의 색감 보정본을 만들 때만 써요 (원본은 그대로)",
                ok = photos,
                action = if (photos) "허용됨" else "허용",
                enabled = !photos,
            ) {
                if (partial) {
                    ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } else permLauncher.launch(photoPerms())
            }
            if (partial) Hint("'사진 선택'으로 허용돼 있어서 새로 찍은 사진을 볼 수 없어요. 권한 → 사진 및 동영상 → '모두 허용'으로 바꿔 주세요.")
        }

        Button(
            onClick = { openCamera(ctx) },
            modifier = Modifier.fillMaxWidth().height(56.dp),
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
        ) { Text(if (a11y) "카메라 열기" else "카메라 열기 (접근성 먼저 켜 주세요)", fontSize = 16.sp, fontWeight = FontWeight.Bold) }

        Section("쓰는 법") {
            Step(1, "카메라를 열면 화면 오른쪽에 동그란 버튼이 생겨요 (끌어서 옮길 수 있어요)")
            Step(2, "누르면 '구도 조정' / '대상 고르기' / '색감 조정' 메뉴")
            Step(3, "구도 조정: 지금 화면에서 잘 나오는 영역을 흰 박스로 보여줘요. 박스가 화면에 꽉 차게 확대하거나 그쪽으로 옮겨서 찍으면 돼요. 이미 좋으면 '구도 좋아요'")
            Step(4, "대상 고르기: 폰을 들고 천천히 반 바퀴 둘러보면 주변에 무엇이 있는지 찾아서 보여줘요. 하나를 고르면 그쪽으로 화살표가 나오고, 그 대상에 맞춘 흰 박스 한 곳에 맞춰 찍으면 돼요")
            Step(5, "색감 조정: 장면(인물·음식·노을·야경…)을 알아보고, 찍을 때마다 그 장면에 맞게 보정한 사본을 '사진코치' 앨범에 따로 저장해요")
        }

        Section("구도") {
            ToggleRow("3분할 선 표시", "박스 안에 가이드 선", grid) { grid = it; prefs.grid = it }
            ToggleRow("좋은 구도가 되면 진동", "짧게 톡", vibrate) { vibrate = it; prefs.vibrate = it }
        }

        Section("색감") {
            Text("보정 강도", color = Color.White, fontSize = 15.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (i in 0..2) {
                    Chip(Prefs.STRENGTH_NAMES[i], strength == i) { strength = i; prefs.strength = i }
                }
            }
            Hint("보정본은 갤러리의 '사진코치' 앨범(DCIM/사진코치)에 저장돼요. 지금까지 ${saved}장")
        }

        Section("사진으로 미리 해보기") {
            Text("갤러리 사진 한 장으로 구도 박스와 색감 보정을 바로 볼 수 있어요", color = Sub, fontSize = 13.sp)
            OutlinedButton(
                onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                shape = RoundedCornerShape(12.dp),
            ) { Text("사진 고르기", color = Color.White) }
        }

        Section("어떤 카메라 앱에서 띄울까요") {
            for ((p, label) in apps) {
                Row(
                    Modifier.fillMaxWidth().clickable {
                        val n = if (p in pkgs) pkgs - p else pkgs + p
                        pkgs = n; prefs.cameraPkgs = n
                    },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = p in pkgs, onCheckedChange = null, colors = CheckboxDefaults.colors(checkedColor = Accent, checkmarkColor = Bg, uncheckedColor = Sub))
                    Column(Modifier.padding(start = 8.dp)) {
                        Text(label, color = Color.White, fontSize = 15.sp)
                        Text(p, color = Sub, fontSize = 11.sp)
                    }
                }
            }
        }

        Text(
            "인터넷 권한이 없는 앱이에요. 카메라 화면과 사진은 휴대폰 안에서만 분석하고 어디에도 보내지 않아요.\n" +
                "구도·색감 기준은 잘 찍은 사진 수천 장, 물체 이름은 사진 속 물체 수십만 개로 학습했어요. · v${BuildConfig.VERSION_NAME}" +
                if (CoachService.running) " · 서비스 작동 중" else "",
            color = Sub, fontSize = 11.5.sp, modifier = Modifier.padding(vertical = 8.dp),
        )
    }
}

@Composable
fun Section(title: String, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(CardBg).border(1.dp, Line, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(title, color = Accent, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        content()
    }
}

@Composable
private fun SetupRow(title: String, desc: String, ok: Boolean, action: String, enabled: Boolean = true, onClick: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(if (ok) Good else Bad))
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(title + if (ok) " · 켜짐" else " · 꺼짐", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(desc, color = Sub, fontSize = 12.sp)
        }
        Button(
            onClick = onClick, enabled = enabled, shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(containerColor = if (ok) Color(0xFF2A2C34) else Accent, contentColor = if (ok) Color.White else Color.Black),
        ) { Text(action, fontSize = 13.sp) }
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, color = Sub, fontSize = 12.sp, lineHeight = 17.sp)
}

@Composable
private fun SmallButton(text: String, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, shape = RoundedCornerShape(12.dp)) { Text(text, color = Color.White, fontSize = 13.sp) }
}

@Composable
private fun Divider() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(Line))
}

@Composable
private fun Step(n: Int, text: String) {
    Row {
        Box(Modifier.size(22.dp).clip(CircleShape).background(Color(0xFF2A2C34)), contentAlignment = Alignment.Center) {
            Text("$n", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.width(10.dp))
        Text(text, color = Color(0xFFDADCE2), fontSize = 13.5.sp, lineHeight = 19.sp)
    }
}

@Composable
private fun ToggleRow(title: String, desc: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!value) }, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 15.sp)
            Text(desc, color = Sub, fontSize = 12.sp)
        }
        Switch(
            checked = value, onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedTrackColor = Accent, checkedThumbColor = Bg, checkedBorderColor = Accent),
        )
    }
}

@Composable
fun Chip(text: String, on: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(12.dp)).background(if (on) Color.White else Color.Transparent)
            .border(1.dp, if (on) Color.White else Color(0x55FFFFFF), RoundedCornerShape(12.dp))
            .clickable(onClick = onClick).padding(horizontal = 18.dp, vertical = 8.dp),
    ) { Text(text, color = if (on) Color.Black else Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
}
