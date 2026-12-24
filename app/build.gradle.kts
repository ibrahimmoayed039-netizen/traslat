plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
// رقم الإصدار يزيد تلقائياً (دقائق منذ بداية 2026)
val autoCode = ((System.currentTimeMillis() - 1767225600000L) / 60000).toInt()
val keyFile = rootProject.file("dublive.jks")
val keyProps = rootProject.file("keystore.properties")

android {
    if (keyFile.exists() && keyProps.exists()) {
        val pw = keyProps.readLines().first { it.startsWith("storePassword=") }.substringAfter("=").trim()
        signingConfigs.getByName("debug") {
            storeFile = keyFile; storePassword = pw; keyAlias = "dublive"; keyPassword = pw
        }
    }
    namespace = "com.ibrahim.dublive"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.ibrahim.dublive"
        minSdk = 29
        targetSdk = 35
        versionCode = autoCode
        versionName = "1.1.$autoCode"
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("com.alphacephei:vosk-android:0.3.47")
}
