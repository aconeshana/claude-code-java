plugins {
    `java-library`
}

// Self-contained tooling module. Intentionally NOT wired into the root subprojects{}
// block: it pulls rewrite-java / rewrite-templating at versions that clash with the
// strict runtime convergence, and it must not be scanned by PMD or the rewrite plugin.
// It produces the OpenRewrite recipe jar consumed via the `rewrite(...)` configuration.

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

dependencies {
    implementation(enforcedPlatform(libs.jackson.bom))
    implementation(libs.jackson.databind)
    implementation(platform(libs.rewrite.bom))
    implementation(libs.rewrite.java)
    implementation(libs.rewrite.migrate.java)
    implementation(libs.rewrite.static.analysis)
    implementation(libs.commons.lang3)
    implementation(libs.lanterna)

    testImplementation(platform(libs.rewrite.bom))
    testImplementation("org.openrewrite:rewrite-test")
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

configurations.configureEach {
    resolutionStrategy.force(
        "org.ow2.asm:asm:${libs.versions.asm.get()}",
        "org.ow2.asm:asm-analysis:${libs.versions.asm.get()}",
        "org.ow2.asm:asm-commons:${libs.versions.asm.get()}",
        "org.ow2.asm:asm-tree:${libs.versions.asm.get()}",
        "org.ow2.asm:asm-util:${libs.versions.asm.get()}",
        "commons-codec:commons-codec:${libs.versions.commons.codec.get()}",
        "com.google.guava:guava:${libs.versions.guava.get()}",
        "io.micrometer:micrometer-core:${libs.versions.micrometer.get()}",
    )
}

tasks.test {
    useJUnitPlatform()
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}
