pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    // Spotless resolves ktlint in an isolated formatter configuration.
    components.withModule("com.pinterest.ktlint:ktlint-cli") {
        allVariants {
            withDependencyConstraints {
                add("ch.qos.logback:logback-classic:1.5.34")
            }
        }
    }
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "Frigate Viewer"
include(":app")
