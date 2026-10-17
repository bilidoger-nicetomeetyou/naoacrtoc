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
        // AAR 资产本地优先（见 ADR-004），不可达时回落到公开仓库
        flatDir { dirs("rootProject.file(\"third_party/sherpa\")") }
        google()
        mavenCentral()
    }
}

rootProject.name = "naoacrtoc"

include(":app")
include(":core")
include(":llamacpp")