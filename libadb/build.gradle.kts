// libadb —— vendor 自 MuntashirAmon/libadb-android 3.1.1 + spake2-java 2.2.1（纯 Java，
// 上游仓库已 404，源码缓存自 jitpack sources.jar，见 doc/13 R8；GPL-3.0 OR Apache-2.0 双许可选 Apache-2.0）
plugins {
    id("com.android.library")
}

android {
    namespace = "io.github.muntashirakon.adb"
    compileSdk = 34
    defaultConfig {
        minSdk = 21
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.annotation:annotation:1.9.1")
    // PairingAuthCtx（AES-GCM/HKDF）与 AndroidPubkey（Base64）编译依赖
    implementation("org.bouncycastle:bcprov-jdk15to18:1.86")
    // SPAKE2 native 实现（spake2-android aar 含 4 架构 libspake2.so；
    // BoringSSL 同源曲线，纯 Java/ed25519 版与 adbd 不兼容已实证——doc/13 1.4d 坑 4）
    implementation("com.github.MuntashirAkon.spake2-java:spake2-android:2.2.1")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}
