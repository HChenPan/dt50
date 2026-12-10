// scrcpy-server —— vendor 自 Genymobile/scrcpy v2.4 server/（包名保持上游，doc/00 #25；
// 隐藏 API 全走内部反射，public SDK 可编译；阶段一补丁 3 项见 doc/13 1.3b-d）
plugins {
    id("com.android.library")
}

android {
    namespace = "com.genymobile.scrcpy"
    compileSdk = 34
    defaultConfig {
        minSdk = 21
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        aidl = true  // IRotationWatcher / IDisplayFoldListener / IOnPrimaryClipChangedListener（AGP 9 默认关闭）
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}
