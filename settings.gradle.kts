pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "PhotoCoach"
include(":core")   // 순수 Kotlin 분석 엔진 (PC/안드로이드 공용)
if (file("lab").exists()) include(":lab")   // PC 전용: 사진 데이터로 엔진 학습·검증 (저장소에는 없음)
include(":app")    // 안드로이드 앱
