// Tool versions are pinned by ci/toolchain.json and app-android/gradle/libs.versions.toml.
plugins {
    alias(libs.plugins.android)
    alias(libs.plugins.kotlin)
    alias(libs.plugins.compose)
}

val prepareLicenseAssets by tasks.registering(Exec::class) {
    workingDir(rootDir.parentFile)
    val python = providers.environmentVariable("OMS_PYTHON").orElse("python3").get()
    val runtimeArchivesFile = layout.buildDirectory.file("generated/license-assets-inputs/runtime-archives.txt")
    commandLine(python, "ci/prepare-licenses.py", "--maven-artifacts", runtimeArchivesFile.get().asFile.absolutePath)
    inputs.file(rootDir.parentFile.resolve("Cargo.lock"))
    inputs.dir(rootDir.parentFile.resolve("crates"))
    inputs.file(rootDir.parentFile.resolve("ci/prepare-licenses.py"))
    inputs.file(rootDir.parentFile.resolve("ci/data/licenses/runtime-licenses.json"))
    inputs.dir("src/main/assets/licenses/upstream")
    outputs.dir(layout.buildDirectory.dir("generated/license-assets"))
}

val keycardBip86Acceptance = when (val value = providers.gradleProperty("oms.keycardBip86Acceptance").orNull) {
    null, "false" -> false
    "true" -> true
    else -> error("Invalid oms.keycardBip86Acceptance value: $value")
}
if (keycardBip86Acceptance) {
    gradle.taskGraph.whenReady {
        require(allTasks.none { it.name.contains("release", ignoreCase = true) }) {
            "Keycard BIP86 acceptance is restricted to debug builds"
        }
    }
}
val releaseTest = providers.gradleProperty("oms.releaseTest").orNull == "true"
val omsApplicationId = rootDir.parentFile.resolve("ci/android-package-id.txt").readText().trim()
require(omsApplicationId.isNotBlank()) {
    "The Android application ID must be configured"
}

val prepareBindingFixtures by tasks.registering(Exec::class) {
    workingDir(rootDir.parentFile)
    val python = providers.environmentVariable("OMS_PYTHON").orElse("python3").get()
    commandLine(python, "ci/prepare-binding-fixtures.py")
    inputs.file(rootDir.parentFile.resolve("test-vectors/psbt/seedsigner.json"))
    inputs.file(rootDir.parentFile.resolve("test-vectors/psbt/shieldsigner.json"))
    inputs.file(rootDir.parentFile.resolve("ci/prepare-binding-fixtures.py"))
    inputs.file(rootDir.parentFile.resolve("test-vectors/input/seed-ui.bin"))
    outputs.dir(layout.buildDirectory.dir("generated/binding-fixtures"))
}

val prepareQrFixtures by tasks.registering(Exec::class) {
    workingDir(rootDir.parentFile)
    val python = providers.environmentVariable("OMS_PYTHON").orElse("python3").get()
    commandLine(python, "ci/prepare-qr-fixtures.py")
    inputs.dir(rootDir.parentFile.resolve("test-vectors/qr"))
    inputs.file(rootDir.parentFile.resolve("test-vectors/bip/bip84.json"))
    inputs.file(rootDir.parentFile.resolve("test-vectors/bip/single-sig-accounts.json"))
    inputs.file(rootDir.parentFile.resolve("test-vectors/bip/single-sig-sources.json"))
    inputs.file(rootDir.parentFile.resolve("test-vectors/psbt/multisig-core.json"))
    inputs.file(rootDir.parentFile.resolve("test-vectors/psbt/multisig-sparrow.json"))
    inputs.file(rootDir.parentFile.resolve("ci/prepare-qr-fixtures.py"))
    outputs.dir(layout.buildDirectory.dir("generated/qr-fixtures"))
}

android {
    namespace = "org.oms.signer"
    compileSdk = 36
    buildToolsVersion = "35.0.0"
    ndkVersion = "30.0.16248370"
    buildFeatures {
        compose = true
        buildConfig = true
    }
    dependenciesInfo {
        // F-Droid rejects AGP's encrypted dependency information signing block.
        includeInApk = false
        includeInBundle = false
    }
    androidResources {
        generateLocaleConfig = true
        localeFilters += listOf("en", "b+zh+Hans")
    }
    sourceSets["androidTest"].assets.srcDir(files(layout.buildDirectory.dir("generated/qr-fixtures")).builtBy(prepareQrFixtures))
    sourceSets["main"].java.srcDir("src/main/generated")
    if (keycardBip86Acceptance) {
        sourceSets["main"].jniLibs.setSrcDirs(listOf(layout.buildDirectory.dir("keycard-bip86-acceptance/jniLibs")))
    }
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/license-assets"))
    sourceSets["androidTest"].assets.srcDir(files(layout.buildDirectory.dir("generated/binding-fixtures")).builtBy(prepareBindingFixtures))
    defaultConfig {
        applicationId = omsApplicationId
        testApplicationId = "$omsApplicationId.test"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        // The acceptance build is distinguishable from the candidate package.
        versionName = if (keycardBip86Acceptance) "0.1.0-keycard-bip86-acceptance" else "0.1.0"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        testInstrumentationRunner = "org.oms.signer.BindingInstrumentation"
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (releaseTest) {
                versionNameSuffix = "-release-test"
                proguardFiles("proguard-release-test.pro")
                signingConfig = signingConfigs.getByName("debug")
            }
        }
    }
    testBuildType = if (releaseTest) "release" else "debug"
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    bundle {
        // In-app language switching needs every locale in the base module.
        language { enableSplit = false }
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
    // Keep the dedicated internal acceptance build in its isolated output directory.
    environment("OMS_KEYCARD_BIP86_ACCEPTANCE", if (keycardBip86Acceptance) "1" else "0")
    inputs.property("keycardBip86Acceptance", keycardBip86Acceptance)
    inputs.dir(rootDir.parentFile.resolve("crates"))
    inputs.file(rootDir.parentFile.resolve("Cargo.lock"))
    inputs.file(rootDir.parentFile.resolve("Cargo.toml"))
    inputs.file(rootDir.parentFile.resolve("scripts/build-android.sh"))
    // The script reads tool versions (bindgen, NDK) and cargo reads the pinned
    // toolchain; both must re-run the native build when they change.
    inputs.file(rootDir.parentFile.resolve("ci/toolchain.json"))
    inputs.file(rootDir.parentFile.resolve("rust-toolchain.toml"))
    outputs.dir("src/main/generated")
    outputs.dir(if (keycardBip86Acceptance) "build/keycard-bip86-acceptance/jniLibs" else "src/main/jniLibs")
}
tasks.named("preBuild") { dependsOn(buildRust, prepareLicenseAssets) }
// Pass only the resolved releaseRuntimeClasspath archives to ci/prepare-licenses.py
// so cached test/lint variants (such as JNA's JVM .jar) never perturb release assets.
configurations.matching { it.name == "releaseRuntimeClasspath" }.configureEach {
    val runtimeClasspath = this
    prepareLicenseAssets.configure {
        inputs.files(runtimeClasspath)
        doFirst {
            val manifest = layout.buildDirectory.file("generated/license-assets-inputs/runtime-archives.txt").get().asFile
            manifest.parentFile.mkdirs()
            val lines = runtimeClasspath.resolvedConfiguration.resolvedArtifacts
                .map { "${it.moduleVersion.id.group}:${it.moduleVersion.id.name}:${it.moduleVersion.id.version}\t${it.file.absolutePath}" }
                .sorted()
                .distinct()
            manifest.writeText(lines.joinToString("\n", postfix = "\n"))
        }
    }
}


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

// AGP's legacy asset source set does not retain the FileCollection producer.
tasks.matching { it.name.contains("AndroidTest") }.configureEach {
    dependsOn(prepareQrFixtures, prepareBindingFixtures)
}

// Plain assertions avoid adding a test framework to the approved dependency set.
// Each check is a JVM main in src/test run against the host Rust library in target/debug.
val jvmChecks = tasks.register("jvmChecks")

fun registerJvmChecks(name: String, main: String, vararg fixtures: Any, inProjectDir: Boolean = false) =
    tasks.register<JavaExec>(name) {
        dependsOn("compileDebugUnitTestKotlin", buildRust, *fixtures)
        mainClass.set(main)
        classpath = tasks.named<Test>("testDebugUnitTest").get().classpath
        systemProperty("jna.library.path", rootDir.parentFile.resolve("target/debug").absolutePath)
        if (inProjectDir) workingDir(projectDir)
    }.also { task -> jvmChecks.configure { dependsOn(task) } }

registerJvmChecks("languageChecks", "org.oms.signer.i18n.LanguageChecksKt")
registerJvmChecks("sessionChecks", "org.oms.signer.session.SessionChecksKt")
registerJvmChecks("inputChecks", "org.oms.signer.input.InputChecksKt")
registerJvmChecks("qrChecks", "org.oms.signer.qr.QrChecksKt", prepareQrFixtures, inProjectDir = true)
registerJvmChecks("cameraChecks", "org.oms.signer.camera.CameraChecksKt", inProjectDir = true)
registerJvmChecks("accountChecks", "org.oms.signer.account.AccountChecksKt", prepareQrFixtures, inProjectDir = true)
registerJvmChecks("reviewChecks", "org.oms.signer.transaction.ReviewChecksKt", prepareBindingFixtures, inProjectDir = true)
registerJvmChecks("signingChecks", "org.oms.signer.transaction.SigningChecksKt", prepareBindingFixtures, inProjectDir = true)
registerJvmChecks("lifecycleChecks", "org.oms.signer.transaction.LifecycleChecksKt", prepareBindingFixtures, inProjectDir = true)
registerJvmChecks("cardChannelChecks", "org.oms.signer.card.CardChannelChecksKt")
registerJvmChecks("nfcChecks", "org.oms.signer.card.NfcChecksKt")
registerJvmChecks("pinChecks", "org.oms.signer.session.PinChecksKt")
registerJvmChecks("cardCopyChecks", "org.oms.signer.session.CardCopyChecksKt", inProjectDir = true)
registerJvmChecks("cardIdentityChecks", "org.oms.signer.session.CardIdentityChecksKt", prepareBindingFixtures, inProjectDir = true)
registerJvmChecks("walletProfileRegistryChecks", "org.oms.signer.session.WalletProfileRegistryChecksKt", inProjectDir = true)
registerJvmChecks("keycardRegistryChecks", "org.oms.signer.session.KeycardRegistryChecksKt", inProjectDir = true)
registerJvmChecks("cardErrorChecks", "org.oms.signer.session.CardErrorChecksKt")
registerJvmChecks("cardInitChecks", "org.oms.signer.session.CardInitChecksKt", inProjectDir = true)
registerJvmChecks("cardResetChecks", "org.oms.signer.session.CardResetChecksKt")
registerJvmChecks("keycardManageChecks", "org.oms.signer.session.KeycardManageChecksKt")
registerJvmChecks("cardPinManageChecks", "org.oms.signer.session.CardPinManageChecksKt", inProjectDir = true)
