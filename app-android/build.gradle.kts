// Versions follow the stage 0.5 approved toolchain (Gradle 8.13, AGP 8.13.2, Kotlin 2.3.20, JDK 17).
plugins {
    alias(libs.plugins.android)
    alias(libs.plugins.kotlin)
    alias(libs.plugins.compose)
}

android {
    namespace = "org.oms.signer"
    compileSdk = 36
    buildFeatures { compose = true }
    defaultConfig {
        applicationId = "org.oms.signer"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint {
        warningsAsErrors = true
        abortOnError = true
        // Versions are pinned on purpose; upgrades go through dependency approval, not lint.
        // OldTargetApi: AGP 8.13 supports API 36 at most, so target stays at compileSdk.
        disable += listOf("AndroidGradlePluginVersion", "NewerVersionAvailable", "GradleDependency", "OldTargetApi")
    }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencyLocking { lockAllConfigurations() }

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material)
    implementation(libs.activity)
    implementation(libs.lifecycle.viewmodel)
    implementation(libs.lifecycle.runtime)
    implementation(libs.coroutines)
    implementation(libs.camera.core)
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view)
    implementation(libs.jna) { artifact { type = "aar" } }
    implementation(libs.hummingbird)
    implementation(libs.zxing)
    implementation(libs.zxingcpp)
}
