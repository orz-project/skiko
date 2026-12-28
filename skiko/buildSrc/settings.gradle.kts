pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google {
            mavenContent {
                includeGroupByRegex(".*android.*")
                includeGroupByRegex(".*google.*")
            }
        }

        gradlePluginPortal {
            content {
                includeGroupByRegex(".*com\\.gradle.*")
                includeGroupByRegex(".*org\\.gradle.*")
                includeModule("org.jetbrains.kotlinx", "kotlinx-benchmark-plugin")
            }
        }

        mavenCentral()
    }

    versionCatalogs {
        register("libs") {
            from(files("../../dependencies.toml"))
        }
    }
}
