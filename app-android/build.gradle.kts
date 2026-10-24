// Versions follow the stage 0.5 approved toolchain (Gradle 8.13, AGP 8.13.2, Kotlin 2.3.20, JDK 17).
plugins {
    alias(libs.plugins.android)
    alias(libs.plugins.kotlin)
    alias(libs.plugins.compose)
}

val prepareLicenseAssets by tasks.registering(Exec::class) {
    workingDir(rootDir.parentFile)
    commandLine("/usr/bin/python3", "ci/prepare-licenses.py")
    inputs.file(rootDir.parentFile.resolve("Cargo.lock"))
    inputs.dir(rootDir.parentFile.resolve("crates"))
    inputs.file(rootDir.parentFile.resolve("ci/prepare-licenses.py"))
    inputs.file(rootDir.parentFile.resolve("docs/reports/evidence/stage3-dependencies/runtime-licenses.json"))
    inputs.dir("src/main/assets/licenses/upstream")
    outputs.dir(layout.buildDirectory.dir("generated/license-assets"))
}

val prepareBindingFixtures by tasks.registering(Exec::class) {
    workingDir(rootDir.parentFile)
    commandLine("/usr/bin/python3", "ci/prepare-binding-fixtures.py")
    inputs.file(rootDir.parentFile.resolve("test-vectors/psbt/seedsigner.json"))
    inputs.file(rootDir.parentFile.resolve("test-vectors/psbt/shieldsigner.json"))
    inputs.file(rootDir.parentFile.resolve("ci/prepare-binding-fixtures.py"))
    inputs.file(rootDir.parentFile.resolve("test-vectors/input/seed-ui.bin"))
    outputs.dir(layout.buildDirectory.dir("generated/binding-fixtures"))
}

val prepareQrFixtures by tasks.registering(Exec::class) {
    workingDir(rootDir.parentFile)
    commandLine("/usr/bin/python3", "ci/prepare-qr-fixtures.py")
    inputs.dir(rootDir.parentFile.resolve("test-vectors/qr"))
    inputs.dir(rootDir.parentFile.resolve("test-vectors/preparation/qr"))
    inputs.file(rootDir.parentFile.resolve("ci/prepare-qr-fixtures.py"))
    outputs.dir(layout.buildDirectory.dir("generated/qr-fixtures"))
}

android {
    sourceSets["androidTest"].assets.srcDir(rootDir.parentFile.resolve("test-vectors/seedqr-images"))
    namespace = "org.oms.signer"
    compileSdk = 36
    buildToolsVersion = "35.0.0"
    ndkVersion = "30.0.16248370"
    buildFeatures { compose = true }
    sourceSets["androidTest"].assets.srcDir(files(layout.buildDirectory.dir("generated/qr-fixtures")).builtBy(prepareQrFixtures))
    sourceSets["main"].java.srcDir("src/main/generated")
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/license-assets"))
    sourceSets["androidTest"].assets.srcDir(files(layout.buildDirectory.dir("generated/binding-fixtures")).builtBy(prepareBindingFixtures))
    defaultConfig {
        applicationId = "org.oms.signer"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        testInstrumentationRunner = "org.oms.signer.BindingInstrumentation"
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (providers.gradleProperty("oms.releaseTest").isPresent) {
                signingConfig = signingConfigs.getByName("debug")
            }
        }
    }
    testBuildType = if (providers.gradleProperty("oms.releaseTest").isPresent) "release" else "debug"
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

val runtimeInventory by tasks.registering {
    val inventory = layout.buildDirectory.file("reports/runtime-coordinates.json")
    outputs.file(inventory)
    outputs.upToDateWhen { false }
    doLast {
        val coordinates = configurations.getByName("releaseRuntimeClasspath").incoming.resolutionResult
            .allComponents.filter { it.id is org.gradle.api.artifacts.component.ModuleComponentIdentifier }
            .mapNotNull { it.moduleVersion?.toString() }.sorted()
        inventory.get().asFile.apply {
            parentFile.mkdirs()
            writeText(coordinates.joinToString(",\n", "[\n", "\n]\n") { "\"$it\"" })
        }
    }
}

val buildRust by tasks.registering(Exec::class) {
    workingDir(rootDir.parentFile)
    commandLine("sh", "scripts/build-android.sh", "--native-only")
    inputs.dir(rootDir.parentFile.resolve("crates"))
    inputs.file(rootDir.parentFile.resolve("Cargo.lock"))
    inputs.file(rootDir.parentFile.resolve("Cargo.toml"))
    inputs.file(rootDir.parentFile.resolve("scripts/build-android.sh"))
    outputs.dir("src/main/generated")
    outputs.dir("src/main/jniLibs")
}
tasks.named("preBuild") { dependsOn(buildRust, prepareLicenseAssets) }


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
    testRuntimeOnly(libs.jna)
    implementation(libs.hummingbird)
    implementation(libs.zxing)
    implementation(libs.zxingcpp)
}

// Plain assertions avoid adding a test framework to the approved dependency set.
val sessionChecks by tasks.registering(JavaExec::class) {
    dependsOn("compileDebugUnitTestKotlin", buildRust)
    mainClass.set("org.oms.signer.session.SessionChecksKt")
    classpath = tasks.named<Test>("testDebugUnitTest").get().classpath
    systemProperty("jna.library.path", rootDir.parentFile.resolve("target/debug").absolutePath)
}

val inputChecks by tasks.registering(JavaExec::class) {
    dependsOn("compileDebugUnitTestKotlin", buildRust)
    mainClass.set("org.oms.signer.input.InputChecksKt")
    classpath = tasks.named<Test>("testDebugUnitTest").get().classpath
    systemProperty("jna.library.path", rootDir.parentFile.resolve("target/debug").absolutePath)
}

val qrChecks by tasks.registering(JavaExec::class) {
    dependsOn("compileDebugUnitTestKotlin", buildRust, prepareQrFixtures)
    mainClass.set("org.oms.signer.qr.QrChecksKt")
    classpath = tasks.named<Test>("testDebugUnitTest").get().classpath
    systemProperty("jna.library.path", rootDir.parentFile.resolve("target/debug").absolutePath)
    workingDir(projectDir)
}
// AGP's legacy asset source set does not retain the FileCollection producer.
tasks.matching { it.name.contains("AndroidTest") }.configureEach {
    dependsOn(prepareQrFixtures,prepareBindingFixtures)
}

val cameraChecks by tasks.registering(JavaExec::class) {
    dependsOn("compileDebugUnitTestKotlin",buildRust)
    mainClass.set("org.oms.signer.camera.CameraChecksKt")
    classpath=tasks.named<Test>("testDebugUnitTest").get().classpath
    systemProperty("jna.library.path",rootDir.parentFile.resolve("target/debug").absolutePath)
    workingDir(projectDir)
}

val accountChecks by tasks.registering(JavaExec::class) {
    dependsOn("compileDebugUnitTestKotlin",buildRust,prepareQrFixtures)
    mainClass.set("org.oms.signer.account.AccountChecksKt")
    classpath=tasks.named<Test>("testDebugUnitTest").get().classpath
    systemProperty("jna.library.path",rootDir.parentFile.resolve("target/debug").absolutePath)
    workingDir(projectDir)
}

val reviewChecks by tasks.registering(JavaExec::class) {
    dependsOn("compileDebugUnitTestKotlin",buildRust,prepareBindingFixtures)
    mainClass.set("org.oms.signer.transaction.ReviewChecksKt")
    classpath=tasks.named<Test>("testDebugUnitTest").get().classpath
    systemProperty("jna.library.path",rootDir.parentFile.resolve("target/debug").absolutePath)
    workingDir(projectDir)
}

val signingChecks by tasks.registering(JavaExec::class) {
    dependsOn("compileDebugUnitTestKotlin",buildRust,prepareBindingFixtures)
    mainClass.set("org.oms.signer.transaction.SigningChecksKt")
    classpath=tasks.named<Test>("testDebugUnitTest").get().classpath
    systemProperty("jna.library.path",rootDir.parentFile.resolve("target/debug").absolutePath)
    workingDir(projectDir)
}

val lifecycleChecks by tasks.registering(JavaExec::class) {
    dependsOn("compileDebugUnitTestKotlin",buildRust,prepareBindingFixtures)
    mainClass.set("org.oms.signer.transaction.LifecycleChecksKt")
    classpath=tasks.named<Test>("testDebugUnitTest").get().classpath
    systemProperty("jna.library.path",rootDir.parentFile.resolve("target/debug").absolutePath)
    workingDir(projectDir)
}

val cardChannelChecks by tasks.registering(JavaExec::class) {
    dependsOn("compileDebugUnitTestKotlin", buildRust)
    mainClass.set("org.oms.signer.card.CardChannelChecksKt")
    classpath = tasks.named<Test>("testDebugUnitTest").get().classpath
    systemProperty("jna.library.path", rootDir.parentFile.resolve("target/debug").absolutePath)
}

val nfcChecks by tasks.registering(JavaExec::class) {
    dependsOn("compileDebugUnitTestKotlin", buildRust)
    mainClass.set("org.oms.signer.card.NfcChecksKt")
    classpath = tasks.named<Test>("testDebugUnitTest").get().classpath
    systemProperty("jna.library.path", rootDir.parentFile.resolve("target/debug").absolutePath)
}

val pinChecks by tasks.registering(JavaExec::class) {
    dependsOn("compileDebugUnitTestKotlin", buildRust)
    mainClass.set("org.oms.signer.session.PinChecksKt")
    classpath = tasks.named<Test>("testDebugUnitTest").get().classpath
    systemProperty("jna.library.path", rootDir.parentFile.resolve("target/debug").absolutePath)
}

val cardIdentityChecks by tasks.registering(JavaExec::class) {
    dependsOn("compileDebugUnitTestKotlin", buildRust)
    mainClass.set("org.oms.signer.session.CardIdentityChecksKt")
    classpath = tasks.named<Test>("testDebugUnitTest").get().classpath
    systemProperty("jna.library.path", rootDir.parentFile.resolve("target/debug").absolutePath)
}

val cardErrorChecks by tasks.registering(JavaExec::class) {
    dependsOn("compileDebugUnitTestKotlin", buildRust)
    mainClass.set("org.oms.signer.session.CardErrorChecksKt")
    classpath = tasks.named<Test>("testDebugUnitTest").get().classpath
    systemProperty("jna.library.path", rootDir.parentFile.resolve("target/debug").absolutePath)
}
