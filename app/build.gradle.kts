import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val signProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "kr.photocoach.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "kr.photocoach.app"
        minSdk = 30          // 접근성 화면 캡처(takeScreenshot)가 안드로이드 11부터
        targetSdk = 35
        versionCode = 10
        versionName = "1.9"
        // 라이브러리에 딸린 수십 개 언어 문자열은 빼고 한국어·영어만
        resourceConfigurations += listOf("ko", "en")
    }

    // 폰용(arm64)과 에뮬레이터용(x86_64)을 따로 만든다
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "x86_64")
            isUniversalApk = false
        }
    }

    signingConfigs {
        create("release") {
            if (signProps.isNotEmpty()) {
                storeFile = rootProject.file(signProps.getProperty("storeFile"))
                storePassword = signProps.getProperty("storePassword")
                keyAlias = signProps.getProperty("keyAlias")
                keyPassword = signProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (signProps.isNotEmpty()) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
        // 네이티브 라이브러리(인식 엔진 36MB 등)를 압축해서 넣는다 → APK 가 훨씬 작아짐 (설치할 때 풀림)
        jniLibs { useLegacyPackaging = true }
    }
    // 인식 모델은 압축하지 않고 넣는다 (처음 한 번 파일로 꺼낼 때 빠르게)
    androidResources {
        noCompress += listOf("onnx")
    }
}

dependencies {
    implementation(project(":core"))

    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")

    // 온디바이스 AI (구글 ML Kit, 무료·오프라인, 모델 내장)
    implementation("com.google.mlkit:face-detection:16.1.7")
    implementation("com.google.mlkit:object-detection:17.0.2")
    implementation("com.google.mlkit:image-labeling:17.0.9")
    // 학습한 인식 모델 (물체 이름 864개) 돌리기
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
}
