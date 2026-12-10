pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google()
    }
}

rootProject.name = "healthcheck"
include(":shared", ":frontend", ":backend:api", ":backend:sync", ":backend:storage", ":androidApp")
