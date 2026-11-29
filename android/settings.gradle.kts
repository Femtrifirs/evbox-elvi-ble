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

// :app braucht das Android-SDK (ANDROID_HOME oder local.properties mit sdk.dir). Nur wer
// ausdrücklich ELVI_CORE_ONLY=1 setzt, bekommt den Kern allein, z. B. für Tests auf einem
// Rechner ohne SDK: ELVI_CORE_ONLY=1 ./gradlew :core:test
if (System.getenv("ELVI_CORE_ONLY") != "1") include(":app")
