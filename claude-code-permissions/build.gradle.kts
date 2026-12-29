plugins { `java-library` }

dependencies {
    testImplementation(testFixtures(project(":claude-code-core")))
    implementation(project(":claude-code-core"))
    api(libs.commons.lang3)
    api(libs.jackson.databind)
}
