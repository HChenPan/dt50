// app-host —— 被控端（小米澎湃 OS / Android 17，doc/13 1.1b）
plugins {
    id("com.android.application")
}

android {
    namespace = "com.hchenpan.carplay.host"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.hchenpan.carplay.host"
        minSdk = 30
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
}

dependencies {
    implementation(project(":common"))
    implementation(project(":libadb"))
    implementation(project(":scrcpy-server"))
    // SslUtils 反射加载 org.conscrypt.OpenSSLProvider（配对/TLS 必需）
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    // AdbKeyManager 自签 X.509 证书（xlzhen AdbKeyManager 实证路线）
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.86")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}
