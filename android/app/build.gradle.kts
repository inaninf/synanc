plugins {
    id("com.android.application") version "8.9.2"
    id("org.jetbrains.kotlin.android") version "2.1.20"
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

tasks.withType<Test>().configureEach {
    val server = providers.environmentVariable("SYNANC_TEST_SERVER")
    inputs.property("synancServer", server.orElse(""))
    if (server.isPresent) inputs.file(server.get())
    for (name in listOf("SYNANC_TEST_SEED", "SYNANC_TEST_CASES")) {
        inputs.property(name, providers.environmentVariable(name).orElse("unset"))
    }
}

android {
    namespace = "dev.synanc.reader"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.synanc.reader"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}
