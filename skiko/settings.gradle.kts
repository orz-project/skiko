dependencyResolutionManagement {
    versionCatalogs {
        register("libs") {
            from(files("../dependencies.toml"))
        }
    }
}

pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
        google()
    }
}
rootProject.name = "skiko"
include("docs")
include("import-generator")
include("test-utils")
include("skiko-skottie")
include("skiko-graphite")
include("runtime-publications")
