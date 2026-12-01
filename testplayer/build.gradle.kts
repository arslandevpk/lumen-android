plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.lumen.testplayer"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.lumen.testplayer"
        minSdk = 31
        targetSdk = 33
        versionCode = 1
        versionName = "1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    sourceSets["main"].res.srcDir(layout.buildDirectory.dir("fixture/res"))
}
