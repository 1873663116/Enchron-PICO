plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

val hasNativePrebuilts = file("prebuilt/arm64-v8a/lib/libavformat.a").isFile

android {
    namespace = "com.xiongzhipeng.enchron.nativemedia"
    compileSdk = 35
    if (hasNativePrebuilts) {
        ndkVersion = "27.3.13750724"
    }

    defaultConfig {
        minSdk = 35
        ndk {
            abiFilters += "arm64-v8a"
        }
        if (hasNativePrebuilts) {
            externalNativeBuild {
                cmake {
                    abiFilters("arm64-v8a")
                    arguments(
                        "-DANDROID_STL=c++_shared",
                        "-DENCHRON_PREBUILT_DIR=${projectDir.absolutePath}/prebuilt/arm64-v8a"
                    )
                }
            }
        }
    }

    if (hasNativePrebuilts) {
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "3.31.6"
            }
        }
        sourceSets {
            getByName("main") {
                jniLibs.setSrcDirs(emptyList<java.io.File>())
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
}

dependencies {
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
}
