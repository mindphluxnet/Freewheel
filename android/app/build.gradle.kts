import groovy.json.JsonSlurper
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "org.freewheel"
    compileSdk = 37
    compileSdkMinor = 1

    defaultConfig {
        applicationId = "org.freewheel"
        minSdk = 33
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"

        // Optional defaults for the Strava API app, read from ../../strava.json (git-ignored).
        val stravaFile = rootProject.file("../strava.json")
        val strava = if (stravaFile.exists()) JsonSlurper().parse(stravaFile) as Map<*, *> else emptyMap<String, Any>()
        buildConfigField("String", "STRAVA_CLIENT_ID", "\"${strava["client_id"] ?: ""}\"")
        buildConfigField("String", "STRAVA_CLIENT_SECRET", "\"${strava["client_secret"] ?: ""}\"")
    }

    // Release signing from ../../signing/signing.properties (git-ignored); unsigned without it.
    val signingDir = rootProject.file("../signing")
    val signingProps = Properties().apply {
        val f = signingDir.resolve("signing.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
    signingConfigs {
        if (signingProps.isNotEmpty()) create("release") {
            storeFile = signingDir.resolve(signingProps.getProperty("storeFile"))
            storePassword = signingProps.getProperty("storePassword")
            keyAlias = signingProps.getProperty("keyAlias")
            keyPassword = signingProps.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // per-app language picker in Android settings (English default, German)
    androidResources { generateLocaleConfig = true }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.browser)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.nordic.ble.ktx)
    implementation(libs.okhttp)

    testImplementation(libs.junit)
    testImplementation(libs.org.json) // real org.json instead of the android.jar stubs
}
