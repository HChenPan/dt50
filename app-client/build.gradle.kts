// app-client —— 控制端（吉利 8155 Android 11 / 小米 16 模拟机，doc/13 1.1b）
plugins {
    id("com.android.application")
}

android {
    namespace = "com.hchenpan.carplay.client"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.hchenpan.carplay.client"
        minSdk = 30
        targetSdk = 30
        versionCode = 1
        versionName = "0.1.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":common"))
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}
