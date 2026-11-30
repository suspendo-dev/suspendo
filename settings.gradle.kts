dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

rootProject.name = "suspendo"

include(
    "suspendo-core",
    "suspendo-postgres",
    "suspendo-ktor",
    "suspendo-test",
    "suspendo-micrometer",
)
