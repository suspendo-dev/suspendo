dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

rootProject.name = "suspendo"

include(
    "suspendo-core",
    "suspendo-postgres",
    "suspendo-sqlite",
    "suspendo-ktor",
    "suspendo-console",
    "suspendo-test",
    "suspendo-micrometer",
    "suspendo-spring",
    "suspendo-spring-boot-starter",
    "suspendo-detekt",
    "suspendo-bench",
)
