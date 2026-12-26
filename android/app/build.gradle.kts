plugins {
    id("com.android.application") version "8.9.2"
    id("org.jetbrains.kotlin.android") version "2.1.20"
}

dependencies {
    implementation("com.google.code.gson:gson:2.15.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.google.jimfs:jimfs:1.3.2")
    testImplementation("org.robolectric:robolectric:4.18")
}

// Host tests load the same JNI entry point as the APK. Only the APK needs the Android NDK.
val rustRoot = rootDir.parentFile
val cargoOutput = rustRoot.resolve("target")
val androidTarget = "aarch64-linux-android"
val library = "libsynanc_pairing.so"
val sdkDirectory = androidComponents.sdkComponents.sdkDirectory

fun Exec.buildPairing() {
    workingDir(rustRoot)
    commandLine("cargo", "build", "--locked", "--release", "-p", "synanc-pairing",
        "--features", "jni", "--target-dir", cargoOutput)
    if (gradle.startParameter.isOffline) args("--offline")
}

val buildHostPairing = tasks.register<Exec>("buildHostPairing") {
    buildPairing()
}

val buildAndroidPairing = tasks.register<Exec>("buildAndroidPairing") {
    buildPairing()
    args("--target", androidTarget)
    val ndkHome = providers.environmentVariable("ANDROID_NDK_HOME")
    doFirst {
        val ndk = ndkHome.orNull?.let { file(it) }
            ?: sdkDirectory.get().asFile.resolve("ndk/31.0.16996043")
        val toolchain = ndk.resolve("toolchains/llvm/prebuilt").listFiles()
            ?.singleOrNull { it.isDirectory }?.resolve("bin")
            ?: error("Set ANDROID_NDK_HOME to the Android NDK directory")
        val clang = toolchain.resolve("aarch64-linux-android30-clang")
        environment("CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER", clang)
        environment("CC_aarch64_linux_android", clang)
        environment("AR_aarch64_linux_android", toolchain.resolve("llvm-ar"))
    }
}

abstract class PairingLibraries : Sync() {
    @get:OutputDirectory abstract val jniDirectory: DirectoryProperty
}

androidComponents.onVariants { variant ->
    val build = variant.name.replaceFirstChar { it.uppercase() }
    val libraries = tasks.register<PairingLibraries>("prepare${build}Pairing") {
        dependsOn(buildAndroidPairing)
        from(cargoOutput.resolve("$androidTarget/release/$library")) { into("arm64-v8a") }
        into(jniDirectory)
    }
    variant.sources.jniLibs?.addGeneratedSourceDirectory(libraries, PairingLibraries::jniDirectory)
}

tasks.withType<Test>().configureEach {
    dependsOn(buildHostPairing)
    val host = cargoOutput.resolve("release")
    inputs.file(host.resolve(System.mapLibraryName("synanc_pairing")))
    systemProperty("java.library.path", host.absolutePath)
    systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
    val server = providers.environmentVariable("SYNANC_TEST_SERVER")
    inputs.property("synancServer", server.orElse(""))
    if (server.isPresent) inputs.file(server.get())
    inputs.property("upgradeDirectory", providers.environmentVariable("SYNANC_UPGRADE_DIR").orElse(""))
    inputs.property("upgradePhase", providers.environmentVariable("SYNANC_UPGRADE_PHASE").orElse(""))
    for (name in listOf("SYNANC_TEST_SEED", "SYNANC_TEST_CASES", "SYNANC_STORAGE_TESTS")) {
        inputs.property(name, providers.environmentVariable(name).orElse("unset"))
    }
}

android {
    namespace = "dev.synanc.reader"
    compileSdk = 35
    buildFeatures.buildConfig = true
    testOptions.unitTests.isIncludeAndroidResources = true

    defaultConfig {
        applicationId = "dev.synanc.reader"
        minSdk = 30
        targetSdk = 35
        versionCode = 4
        versionName = "0.2.2"
    }

    buildTypes {
        create("probe") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".probe"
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
