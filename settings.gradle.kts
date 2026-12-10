pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "Submarine"
include(":app")
include(":firebase-admin")
if (file("turnlab/build.gradle.kts").isFile) include(":turnlab")
