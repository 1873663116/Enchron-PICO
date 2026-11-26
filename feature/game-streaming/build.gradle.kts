plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "com.xiongzhipeng.enchron.gamestreaming"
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
    api(project(":core:design-system"))
    api(project(":feature:playback"))
    api(project(":core:native-media"))
    implementation(platform(libs.spatial.bom))
    implementation(libs.spatial.ui.sense)
    implementation(libs.spatial.ui.tracking)
    testImplementation(libs.junit)
}
