plugins {
    `java-library`
    `java-test-fixtures`
}

dependencies {
    api(libs.commons.lang3)
    api(libs.jackson.databind)
    api(libs.jackson.jdk8)
    api(libs.jackson.jsr310)
    api(libs.jackson.yaml)
    api(libs.icu4j)

    testFixturesImplementation(enforcedPlatform(libs.junit.bom))
    testFixturesImplementation(libs.junit.jupiter)
}
