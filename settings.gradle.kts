pluginManagement {
    repositories {
        // 2026-11-08: Maven Central redirects cold fetches of GitHub-hosted
        // artifacts (e.g. kotlin-compiler-embeddable) to GitHub's release CDN,
        // which is returning 504 globally. Google's official read-only Central
        // mirror serves the same artifacts directly. A-224: google() goes
        // first so AGP and AndroidX are not looked up in a Central mirror that
        // does not host them; the mirror still sits ahead of mavenCentral() so
        // the broken redirect path is never reached. Temporary — remove the
        // mirror when GitHub's release CDN heals.
        google()
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2") }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // Same ordering and reason as pluginManagement above (A-224).
        google()
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2") }
        mavenCentral()
    }
}

rootProject.name = "Vorv"
include(":app")
