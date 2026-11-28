pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    // Versionen zentral; aufgelöst wird ein Plugin erst, wenn ein Modul es verwendet.
    plugins {
        id("org.jetbrains.kotlin.jvm") version "2.0.21"
        id("org.jetbrains.kotlin.android") version "2.0.21"
        id("com.android.application") version "8.7.3"
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "evbox-elvi"
include(":core")

// :app braucht das Android-SDK. Ohne SDK (z. B. nur Kern-Tests auf einem Server) wird es
// ausgelassen, damit `./gradlew :core:test` trotzdem läuft.
val hasAndroidSdk = System.getenv("ANDROID_HOME") != null ||
    System.getenv("ANDROID_SDK_ROOT") != null ||
    file("local.properties").let { it.exists() && it.readText().contains("sdk.dir") }
if (hasAndroidSdk) include(":app")
