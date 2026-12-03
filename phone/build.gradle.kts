plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

val sharedAppId = project.property("portalrelay.applicationId").toString()
val appVersionCode = project.property("portalrelay.versionCode").toString().toInt()
val appVersionName = project.property("portalrelay.versionName").toString()

android {
    namespace = "io.github.portalrelay.phone"
    compileSdk = 35

    defaultConfig {
        // Must match :wear applicationId identically for Wearable Data Layer!
        applicationId = sharedAppId
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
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

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation(project(":protocol"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.play.services)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.webkit)
    implementation(libs.material)
    implementation(libs.play.services.wearable)
}
