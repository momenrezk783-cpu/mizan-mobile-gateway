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
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "MizanMobileGateway"

// Pure JVM modules (no Android dependency; unit-testable on the host)
include(":voice-api")
include(":sip")
include(":gateway")
include(":agent-core")

// Android modules
include(":telephony")
include(":mizan")
include(":agent")
include(":privileged")
include(":sip-pjsua2")
include(":app")
