plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.xiongzhipeng.enchron"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.xiongzhipeng.enchron"
        minSdk = 35
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    val releaseStoreFile = System.getenv("ENCHRON_RELEASE_STORE_FILE")?.takeIf { it.isNotBlank() }?.let(::file)
    val releaseStorePassword = System.getenv("ENCHRON_RELEASE_STORE_PASSWORD")
    val releaseKeyAlias = System.getenv("ENCHRON_RELEASE_KEY_ALIAS")
    val releaseKeyPassword = System.getenv("ENCHRON_RELEASE_KEY_PASSWORD")
    val hasReleaseSigning = releaseStoreFile != null &&
        releaseStoreFile.isFile &&
        !releaseStorePassword.isNullOrBlank() &&
        !releaseKeyAlias.isNullOrBlank() &&
        !releaseKeyPassword.isNullOrBlank()

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    kotlinOptions {
        jvmTarget = "11"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        noCompress += "bundle"
    }
}

dependencies {
    implementation(project(":core:media-source"))
    implementation(project(":core:design-system"))
    implementation(project(":core:native-media"))
    implementation(project(":core:playback-core"))
    implementation(project(":core:environment-contract"))
    implementation(project(":scene:quiet-room"))
    implementation(project(":scene:tidal"))
    implementation(project(":feature:media-library"))
    implementation(project(":feature:playback"))
    implementation(project(":feature:media-server"))
    implementation(project(":feature:game-streaming"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.appcompat)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(platform(libs.spatial.bom))
    implementation(libs.spatial.core)
    implementation(libs.spatial.foundation)
    implementation(libs.spatial.ui.platform)
    implementation(libs.spatial.ui.foundation)
    implementation(libs.spatial.ui.design)
    implementation(libs.spatial.ui.sense)
    implementation(libs.spatial.ui.tracking)

    testImplementation(libs.junit)
    testImplementation(libs.okhttp)
    testImplementation(libs.okhttp.mockwebserver)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}

val isCloudBuildEnvironment = !System.getenv("CI").isNullOrBlank() ||
    !System.getenv("JENKINS_HOME").isNullOrBlank() ||
    !System.getenv("JENKINS_URL").isNullOrBlank() ||
    !System.getenv("BUILD_ID").isNullOrBlank() ||
    rootProject.projectDir.absolutePath.contains("jenkins", ignoreCase = true) ||
    rootProject.projectDir.absolutePath.contains("vibelab", ignoreCase = true) ||
    gradle.startParameter.initScripts.any { it.name.contains("vibelab", ignoreCase = true) }

val consoleStaticGate = tasks.register<Exec>("consoleStaticGate") {
    workingDir = rootProject.projectDir
    commandLine("python3", "scripts/pico_console.py", "tier", "static", "--code-only", "--gate")
}

if (!isCloudBuildEnvironment && rootProject.file("scripts/pico_console.py").isFile) {
    tasks.named("preBuild") {
        dependsOn(consoleStaticGate)
    }
}
