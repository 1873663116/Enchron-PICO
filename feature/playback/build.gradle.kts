plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "com.xiongzhipeng.enchron.playback"
    compileSdk = 35

    defaultConfig {
        minSdk = 35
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
    }
}

dependencies {
    api(project(":core:media-source"))
    api(project(":core:design-system"))
    api(project(":core:playback-core"))
    api(project(":core:environment-contract"))
    api(project(":scene:quiet-room"))
    api(project(":scene:tidal"))
    implementation(platform(libs.spatial.bom))
    implementation(libs.spatial.core)
    testImplementation(libs.junit)
}
