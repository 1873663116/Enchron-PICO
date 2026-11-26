pluginManagement {
    repositories {
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        maven { url = uri("https://artifact.bytedance.com/repository/Volcengine") }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        maven { url = uri("https://artifact.bytedance.com/repository/Volcengine") }
        google()
        mavenCentral()
    }
}

rootProject.name = "Enchron-PICO"

include(":app")
include(":core:media-source")
include(":core:design-system")
include(":core:native-media")
include(":core:playback-core")
include(":core:environment-contract")
include(":scene:quiet-room")
include(":scene:tidal")
include(":feature:media-library")
include(":feature:playback")
include(":feature:media-server")
include(":feature:game-streaming")
