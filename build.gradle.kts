plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.jvm") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21" apply false
}

// 빌드 산출물은 소스 폴더 밖(사용자 홈)에 둔다.
val outRoot = File(System.getProperty("user.home"), ".gradle-builds/photocoach")
allprojects {
    layout.buildDirectory.set(File(outRoot, name))
}
