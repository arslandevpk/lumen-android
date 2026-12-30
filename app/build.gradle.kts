import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    // Disabled: id("sh.measure.android.gradle") version "0.15.0"
    id("io.sentry.android.gradle") version "5.8.0"
}

val bitdriftKey = providers.environmentVariable("BITDRIFT_SDK_KEY").orNull
    ?: Properties().apply {
        val local = rootProject.file("local.properties")
        if (local.isFile) local.inputStream().use { load(it) }
    }.getProperty("BITDRIFT_SDK_KEY", "")
require(bitdriftKey.matches(Regex("[A-Za-z0-9+/=_-]*"))) { "Invalid Bitdrift key format" }

android {
    namespace = "com.lumen.viz"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    androidResources {
        noCompress += "spv"
    }

    sourceSets {
        getByName("main") {
            kotlin.srcDir("../src/kotlin")
            assets.srcDir("../assets")
        }
        getByName("test") {
            kotlin.srcDir("../src/test/kotlin")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    defaultConfig {
        applicationId = "com.lumen.viz"
        minSdk = 31          // Android 12
        targetSdk = 35       // Android 15
        versionCode = 2
        buildConfigField("String", "BITDRIFT_SDK_KEY", "\"$bitdriftKey\"")
        versionName = "0.2.0"
        buildConfigField("String", "GIT_SHA", "\"${System.getenv("CIRCLE_SHA1") ?: "unknown"}\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += providers.gradleProperty("lumenAbi").getOrElse("arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_STL=c++_shared"
                targets += listOf("lumen_milkdrop", "lumen_mic", "lumen_vulkan")
            }
        }
    }

    providers.gradleProperty("lumenSigningKeystore").orNull?.let { keystorePath ->
        // Keep the diagnostic APK debuggable while using a stable sideload identity.
        val persistentSigning = signingConfigs.create("persistentDebug") {
            storeFile = file(keystorePath)
            storeType = "PKCS12"
            storePassword = providers.environmentVariable("LUMEN_KEYSTORE_PASSWORD").get()
            keyAlias = providers.environmentVariable("LUMEN_KEY_ALIAS").get()
            keyPassword = storePassword
        }
        buildTypes.named("debug") {
            signingConfig = persistentSigning
        }
    }

    buildFeatures {
        compose = true
        prefab = true
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // Disabled: implementation("com.posthog:posthog-android:4.+")
    implementation("io.sentry:sentry-android:8.54.0")
    implementation("io.bitdrift:capture:0.53.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.1") // Logger.start exposes HttpUrl
    // Disabled: implementation("sh.measure:measure-android:0.24.1")
    implementation("com.google.oboe:oboe:1.10.0")
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation("org.tukaani:xz:1.10")
    testImplementation("junit:junit:4.13.2")
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

sentry {
    org.set("eaglenet")
    projectName.set("lumen")
    val token = providers.environmentVariable("SENTRY_AUTH_TOKEN")
    authToken.set(token)
    val upload = !token.orNull.isNullOrBlank()
    uploadNativeSymbols.set(upload)
    autoUploadNativeSymbols.set(upload)
    includeProguardMapping.set(upload)
    autoUploadProguardMapping.set(upload)
    autoInstallation { enabled.set(false) }
    tracingInstrumentation { enabled.set(false) }
}
