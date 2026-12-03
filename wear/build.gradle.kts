plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

val sharedAppId = project.property("portalrelay.applicationId").toString()
val appVersionCode = project.property("portalrelay.versionCode").toString().toInt()
val appVersionName = project.property("portalrelay.versionName").toString()

android {
    namespace = "io.github.portalrelay.wear"
    compileSdk = 35

    defaultConfig {
        // Must match :phone applicationId identically for Wearable Data Layer!
        applicationId = sharedAppId
        minSdk = 30
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
    }

    flavorDimensions += "mode"
    productFlavors {
        create("standard") {
            dimension = "mode"
            // Never use applicationIdSuffix — breaks Wearable Data Layer pairing
            buildConfigField("boolean", "ENABLE_PLAN_B", "false")
        }
        create("advanced") {
            dimension = "mode"
            // Recommended for Samsung Galaxy Watch (One UI Watch): adds transactional Plan B shield
            buildConfigField("boolean", "ENABLE_PLAN_B", "true")
        }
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

    buildFeatures {
        buildConfig = true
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
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.wear)
    implementation(libs.androidx.wear.tiles)
    implementation(libs.androidx.wear.protolayout)
    implementation(libs.androidx.wear.protolayout.material)
    implementation(libs.androidx.concurrent.futures.ktx)
    implementation(libs.guava.android)
    implementation(libs.play.services.wearable)
}
