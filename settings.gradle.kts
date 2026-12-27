rootProject.name = "Jav-Brain"

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

// A brain links to the proxy as a device (capability "ai"), with the device module's link + engine: ../Jav-DCM.
includeBuild("../Jav-DCM")

include(":core", ":debug-ui", ":app-desktop")
// Linux installer (Jav-Javy/installer): -Pjav.desktopOnly=true builds the PC app with no Android SDK / NDK.
if (providers.gradleProperty("jav.desktopOnly").orNull != "true") include(":app-android", ":android-host")
