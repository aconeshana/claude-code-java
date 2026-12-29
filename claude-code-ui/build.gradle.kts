plugins { `java-library` }

dependencies {
    testImplementation(testFixtures(project(":claude-code-core")))
    implementation(project(":claude-code-core"))
    implementation(project(":claude-code-commands"))
    implementation(project(":claude-code-permissions"))
    implementation(project(":claude-code-tools"))
    implementation(project(":claude-code-lsp"))
    implementation(project(":claude-code-runtime"))
    api(libs.commons.lang3)
    api(libs.commonmark)
    api(libs.commonmark.gfm.tables)
    api(libs.caffeine)
    api(libs.lanterna)
    implementation(libs.jna)
    implementation(libs.jna.platform)
    api(libs.tm4e)
    implementation(libs.commons.io)
    implementation(libs.gson)
    implementation(libs.snakeyaml.engine)
    api(libs.joni)
    api(libs.icu4j)

    testImplementation(project(":claude-code-services"))
    testImplementation(project(":claude-code-mcp"))
}
