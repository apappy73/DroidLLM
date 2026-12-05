pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "DroidLLM"

// Only modules that currently have code are included. Remaining modules (:app, :feature:*) are added
// when their milestone starts -- see docs/00-architecture.md §2.
include(":core:model")
include(":core:gguf")
include(":data:store")
include(":data:sources")
include(":engine:api")
include(":engine:impl")
include(":engine:remote")

include(":feature:chat")
include(":feature:library")
include(":app")
