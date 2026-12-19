pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositories {
        google(); mavenCentral()
        maven("https://jitpack.io") { content { includeGroupByRegex("cz\\.adaptech.*|com\\.github\\..*") } }
    }
}
rootProject.name = "mandarin-translator"
include(":app")
