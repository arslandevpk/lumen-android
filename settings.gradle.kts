pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "lumen"
if (providers.gradleProperty("lumenEmulatorCi").orNull == "true") {
    include(":testplayer")
} else {
    include(":app")
}
