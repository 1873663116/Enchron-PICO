plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "com.xiongzhipeng.enchron.designsystem"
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
    api(libs.androidx.annotation)
    api(platform(libs.spatial.bom))
    api(libs.spatial.ui.platform)
    api(libs.spatial.ui.foundation)
    api(libs.spatial.ui.design)
    testImplementation(libs.junit)
}
