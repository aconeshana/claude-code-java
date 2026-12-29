import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.application.tasks.CreateStartScripts

plugins {
    `java-library`
    application
    alias(libs.plugins.shadow)
    alias(libs.plugins.graalvm.native)
}

application {
    mainClass = "com.claudecode.cli.ClaudeCodeCli"
    // Interactive sessions favor predictable first-use latency over peak C2
    // throughput. Tier 3 keeps fully optimized C1 code without the cold C2
    // compilation spikes seen in the PTY model/config/send cases; Serial GC
    // avoids concurrent collector noise in this small, latency-sensitive CLI.
    applicationDefaultJvmArgs = listOf(
        "--enable-native-access=ALL-UNNAMED",
        "-XX:TieredStopAtLevel=3",
        "-XX:+UseSerialGC",
    )
}

val isWindowsHost = System.getProperty("os.name", "").lowercase().contains("windows")
val windowsManifest = layout.projectDirectory.file("src/main/windows/poco.manifest")

graalvmNative {
    binaries {
        // GraalVM's native entry point receives narrow argv and loads JNI libraries
        // before Java can change the console encoding. Set the process code page at link time.
        if (isWindowsHost) {
            configureEach {
                buildArgs.addAll(
                    "-H:NativeLinkerOption=/MANIFEST:EMBED",
                    "-H:NativeLinkerOption=/MANIFESTINPUT:${windowsManifest.asFile.absolutePath}",
                )
            }
        }
        named("main") {
            imageName = "poco"
            mainClass = "com.claudecode.cli.ClaudeCodeCli"
            // Without this the plugin defaults to a shared library, likely because this module
            // also applies `java-library` alongside `application`.
            sharedLibrary = false
            // tasks.jar is disabled for this module (see below) and shadowJar writes its fat jar
            // to that same conventional path, so the plugin's default classpath resolution would
            // otherwise pick up the shaded jar as this project's own artifact. That fat jar merges
            // org.graalvm.sdk:word's classes without its module descriptor, which breaks native-image's
            // ForceOnModulePath handling for that module. Point the classpath at the raw sourceSet
            // output plus the normal per-dependency runtimeClasspath instead, bypassing the shadow jar.
            classpath.setFrom(sourceSets.main.get().output, configurations.runtimeClasspath)
        }
        create("quick") {
            imageName = "poco"
            mainClass = "com.claudecode.cli.ClaudeCodeCli"
            sharedLibrary = false
            classpath.setFrom(sourceSets.main.get().output, configurations.runtimeClasspath)
            buildArgs.add("-Ob")
            // Local quick builds skip CycloneDX SBOM scanning/embedding; release keeps it.
            buildArgs.add("--enable-sbom=false")
            // Optional local resource caps (e.g. from scripts/build-native-local.sh) to keep
            // 16 GB developer machines responsive and avoid swap thrashing.
            providers.gradleProperty("nativeQuickParallelism").orNull?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { buildArgs.add("--parallelism=$it") }
            providers.gradleProperty("nativeQuickMaxHeap").orNull?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { buildArgs.add("-J-Xmx$it") }
        }
        create("release") {
            imageName = "poco"
            mainClass = "com.claudecode.cli.ClaudeCodeCli"
            sharedLibrary = false
            classpath.setFrom(sourceSets.main.get().output, configurations.runtimeClasspath)
            buildArgs.add("-Os")
            // native-image defaults -march to x86-64-v3 on AMD64, and the binary
            // refuses to start (not just runs slowly) on any CPU missing AVX2/
            // FMA/BMI2 — e.g. the Celeron J-series in most Synology NAS boxes,
            // which top out at the SSE4.2 baseline. Published binaries cannot
            // assume the build machine's CPU, so target the compatibility
            // baseline and trade a little peak throughput for the ability to
            // run where they are actually deployed.
            buildArgs.add("-march=compatibility")
        }
    }
}

// GraalVM Build Tools 0.11 currently retains Gradle Project/SourceSet objects
// in its native task graph. Gradle 9 cannot serialize those objects into the
// configuration cache, so explicitly opt only the native-image tasks out.
// Regular JVM builds continue to use the repository-wide configuration cache.
// The resources-config task is named after its binary — `generateResourcesConfigFile` for
// `main`, but `generateQuickResourcesConfigFile` and `generateReleaseResourcesConfigFile` for
// the two extra ones — so the predicate has to match the whole family. Matching only the
// `main` spelling left `nativeQuickCompile` and `nativeReleaseCompile` unbuildable with the
// repository's default configuration cache, which are the two the startup smoke asks for.
tasks.configureEach {
    if (isWindowsHost && name.startsWith("native") && name.endsWith("Compile")) {
        inputs.file(windowsManifest).withPathSensitivity(PathSensitivity.RELATIVE)
    }
    val generatesResourcesConfig = name.startsWith("generate") && name.endsWith("ResourcesConfigFile")
    if (generatesResourcesConfig || name.startsWith("native")) {
        notCompatibleWithConfigurationCache(
            "GraalVM Build Tools retains non-serializable Gradle model objects"
        )
    }
}

val nativeAssetManifest = rootProject.layout.projectDirectory.file("gradle/native-assets.properties")
val generatedRipgrepResources = layout.buildDirectory.dir("generated/ripgrep-resources")
val generatedCcConnectResources = layout.buildDirectory.dir("generated/cc-connect-resources")
val generatedOwnedNativeMetadata = layout.buildDirectory.dir("generated/owned-native-metadata")
val detectedDistributionTarget = providers.provider {
    val platform = when {
        System.getProperty("os.name").lowercase().contains("mac") -> "darwin"
        System.getProperty("os.name").lowercase().contains("linux") -> "linux"
        System.getProperty("os.name").lowercase().contains("win") -> "windows"
        else -> error("unsupported distribution platform: ${System.getProperty("os.name")}")
    }
    val architecture = when (System.getProperty("os.arch").lowercase()) {
        "aarch64", "arm64" -> "arm64"
        "amd64", "x86_64" -> "amd64"
        else -> error("unsupported distribution architecture: ${System.getProperty("os.arch")}")
    }
    "$platform-$architecture"
}
val distributionTarget = nativeDistributionTarget(
    providers.gradleProperty("distributionTarget")
        .orElse(detectedDistributionTarget)
        .get(),
)
val moduleArchitectureInputs = rootProject.fileTree(rootProject.projectDir) {
    include("claude-code-*/build.gradle.kts")
    include("claude-code-*/src/main/java/**/*.java")
    include("claude-code-*/src/test/java/**/*.java")
}

// GuideOwnershipTest reads the agent guides and every source tree they cite from disk;
// VerificationMapStructureTest reads the verify-poco feature map.
val agentGuideInputs = rootProject.fileTree(rootProject.projectDir) {
    include("settings.gradle.kts", "CLAUDE.md", "docs/*.md", "webui/UPSTREAM.md")
    include(".claude/skills/verify-poco/features/*.md")
    include("claude-code-*/**/README.md", "claude-code-*/src/**/*.kt")
    include("formal/**/*.lean", "buildSrc/**/*.kt", "build-recipes/**/*.java")
    include("webui/src/**/*.ts", "webui/src/**/*.tsx", "webui/vendor/**/*.ts", "webui/vendor/**/*.tsx")
    include("webui/vendor/dsh-context/styles/tailwind.css")
    exclude("docs/archive-*.md", "**/build/**", "**/node_modules/**", "formal/.lake/**")
}

// NativeReachabilityMetadataTest reads this file from the source tree rather than the
// classpath, so edits to it are invisible to Gradle's up-to-date check without this.
val nativeReachabilityMetadata = layout.projectDirectory.file(
    "src/main/resources/META-INF/native-image/com.claudecode/claude-code-app/reachability-metadata.json"
)

val vendorRipgrep = tasks.register<VendorRipgrepTask>("vendorRipgrep") {
    group = "native assets"
    description = "Downloads and verifies ripgrep for ${distributionTarget.name}."
    manifestFile = nativeAssetManifest
    targets.set(listOf(distributionTarget.ripgrepTarget))
    outputDirectory = generatedRipgrepResources
    downloadCacheDirectory = file("${gradle.gradleUserHomeDir}/caches/ripgrep")
}

val vendorCcConnect = distributionTarget.ccConnectTarget?.let { ccConnectTarget ->
    tasks.register<VendorCcConnectTask>("vendorCcConnect") {
        group = "native assets"
        description = "Downloads and verifies cc-connect for ${distributionTarget.name}."
        manifestFile = nativeAssetManifest
        targets.set(listOf(ccConnectTarget))
        outputDirectory = generatedCcConnectResources
        downloadCacheDirectory = file("${gradle.gradleUserHomeDir}/caches/cc-connect")
        providers.gradleProperty("ccConnectAssetDir").orNull?.let {
            localAssetDirectory = file(it)
        }
    }
}

// The webui React frontend (see webui/). Built by pnpm into webui/dist and
// served by the gateway at /webui/**. The Gradle task only shells out to
// pnpm when it is available; a machine without node/pnpm produces a JAR
// without the bundle, and the gateway serves its "not packaged" landing page.
val webuiDir = rootProject.layout.projectDirectory.dir("webui")
val buildWebui = tasks.register<Exec>("buildWebui") {
    group = "webui"
    description = "Installs and builds the webui React frontend into webui/dist."
    workingDir = webuiDir.asFile
    // One shell invocation so the working directory stays put between steps.
    // Windows has no /bin/sh — cmd.exe runs the same pnpm pipeline.
    commandLine(*(if (isWindowsHost)
        arrayOf("cmd", "/c", "pnpm install --silent && pnpm build")
    else
        arrayOf("sh", "-c", "pnpm install --silent && pnpm build")))
    // Rebuild only when the sources change; node_modules and dist are both
    // gitignored outputs of this task.
    inputs.files(fileTree(webuiDir) {
        include("package.json", "pnpm-lock.yaml", "index.html", "vite.config.ts",
            "tsconfig.json", "UPSTREAM.md")
        include("src/**")
        include("vendor/**")
        // Brand assets. vite copies public/ verbatim
        // into dist, so an icon edit changes the bundle without touching any
        // file listed above — without this the task stays up-to-date and the
        // JAR packages the previous icons.
        include("public/**")
    })
    outputs.dir(webuiDir.dir("dist/webui"))
    // Skip (rather than fail) where pnpm is absent — the JAR then packages
    // without the bundle and the gateway explains that at runtime. A probe
    // that cannot even start (no sh/cmd) also means "absent". The closure reads
    // a local copy: referencing the script-level val would capture the script
    // object, which the configuration cache cannot serialize.
    val windowsProbe = isWindowsHost
    onlyIf {
        try {
            val probe = if (windowsProbe)
                ProcessBuilder("cmd", "/c", "where pnpm >nul 2>nul")
            else
                ProcessBuilder("sh", "-c", "command -v pnpm >/dev/null 2>&1")
            probe.start().waitFor() == 0
        } catch (_: Exception) {
            false
        }
    }
}

val generateOwnedNativeMetadata = tasks.register<GenerateOwnedNativeMetadataTask>("generateOwnedNativeMetadata") {
    group = "native assets"
    description = "Generates GraalVM native-image reachability metadata for all Jackson-bound com.claudecode.* types."
    runtimeClasspath.from(configurations.runtimeClasspath)
    productionSources.from(
        rootProject.fileTree(rootProject.projectDir) {
            include("claude-code-*/src/main/java/**/*.java")
        }
    )
    outputDirectory = generatedOwnedNativeMetadata
}

sourceSets.main {
    resources.srcDir(vendorRipgrep)
    vendorCcConnect?.let { resources.srcDir(it) }
    resources.srcDir(generateOwnedNativeMetadata)
    // The vite build emits dist/webui/** (the classpath prefix the gateway's
    // static routes expect). srcDir must take the buildWebui task's dist
    // directory as a provider — a plain srcDir(webuiDir.dir("dist")) would
    // read whatever stale bundle sits in dist (the task would never join the
    // graph), while mapping to the task's outputs alone would flatten
    // dist/webui/** into the jar root and lose the webui/ prefix. Mapping to
    // the enclosing dist directory keeps both: the task dependency and the
    // layout. When the task is skipped (no pnpm) it produces nothing and the
    // directory is simply empty.
    resources.srcDir(buildWebui.map { webuiDir.dir("dist") })
}

dependencies {
    implementation(project(":claude-code-cli"))
    // Not runtimeOnly: ProcessIdPropertyDefiner extends logback-core's PropertyDefinerBase,
    // so this module compiles against logback as well as shipping it.
    implementation(libs.logback.classic)
    // NativeReachabilityMetadataTest reflects over the Jackson binding closure and
    // parses the committed reachability metadata; jackson reaches this module only
    // transitively at runtime, so the test needs it declared directly.
    testImplementation(libs.jackson.databind)
    // The repository's PMD strict gate requires commons-lang3's null-safe Strings for every
    // string comparison, which the smoke harness does plenty of. It arrives here transitively
    // through claude-code-cli's api dependency; declared directly so the test source does not
    // depend on that staying an api one.
    testImplementation(libs.commons.lang3)
}

tasks.jar {
    enabled = false
}

tasks.shadowJar {
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
    eachFile {
        if (!path.startsWith("META-INF/services/") && !path.endsWith(".kotlin_module")) {
            duplicatesStrategy = DuplicatesStrategy.EXCLUDE
        }
    }
    archiveBaseName = "poco"
    archiveClassifier = ""
    archiveVersion = project.version.toString()
    mergeServiceFiles()
    exclude(
        "META-INF/*.SF",
        "META-INF/*.DSA",
        "META-INF/*.RSA",
        "META-INF/*.EC",
        "META-INF/sig-*",
    )
    manifest {
        attributes["Main-Class"] = "com.claudecode.cli.ClaudeCodeCli"
        attributes["Enable-Native-Access"] = "ALL-UNNAMED"
        attributes["Claude-Code-Distribution-Target"] = distributionTarget.name
    }
}

tasks.check {
    vendorCcConnect?.let { dependsOn(it) }
}

tasks.named<Test>("test") {
    dependsOn(generateOwnedNativeMetadata)
    inputs.files(moduleArchitectureInputs)
        .withPropertyName("moduleArchitectureInputs")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(agentGuideInputs)
        .withPropertyName("agentGuideInputs")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(nativeReachabilityMetadata)
        .withPropertyName("nativeReachabilityMetadata")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

val nativeAgentTraceOutputDir = layout.buildDirectory.dir("native-agent-trace")

val nativeReflectionAgentTrace = tasks.register<Test>("nativeReflectionAgentTrace") {
    group = "verification"
    description = "Runs NativeReflectionProbeTest under GraalVM's native-image-agent to record real runtime reflection."
    val testSourceSet = sourceSets.named("test").get()
    testClassesDirs = testSourceSet.output.classesDirs
    classpath = testSourceSet.runtimeClasspath
    include("**/NativeReflectionProbeTest.class")
    filter.isFailOnNoMatchingTests = true
    maxParallelForks = 1
    outputs.dir(nativeAgentTraceOutputDir)
    outputs.upToDateWhen { false }
    val outDir = nativeAgentTraceOutputDir
    doFirst {
        val dir = outDir.get().asFile
        dir.deleteRecursively()
        dir.mkdirs()
        jvmArgs("-agentlib:native-image-agent=config-output-dir=${dir.absolutePath}")
    }
    testLogging {
        events("passed", "failed", "skipped")
    }
}

tasks.register<VerifyNativeAgentMetadataTask>("verifyNativeAgentMetadata") {
    group = "verification"
    description = "Verifies that every com.claudecode.* reflection access recorded by GraalVM's tracing agent is covered by reachability metadata."
    dependsOn(nativeReflectionAgentTrace, generateOwnedNativeMetadata)
    agentOutputDir = nativeAgentTraceOutputDir
    metadataFiles.from(
        nativeReachabilityMetadata,
        generateOwnedNativeMetadata.map {
            it.outputDirectory.file("META-INF/native-image/com.claudecode/claude-code-app-owned/reachability-metadata.json")
        },
    )
}

tasks.assemble {
    dependsOn(tasks.shadowJar)
}

// `tasks.jar` is disabled for this module and shadowJar writes to the conventional
// jar path, so generated launchers consume shadowJar's output without a declared edge. Make the
// ordering explicit and keep the Windows console aligned with Java's UTF-8 output.
tasks.withType<CreateStartScripts>().configureEach {
    dependsOn(tasks.shadowJar)
    doLast {
        val current = windowsScript.readText(Charsets.UTF_8)
        windowsScript.writeText(configureWindowsUtf8StartScript(current), Charsets.UTF_8)
    }
}

val jarContentManifest = tasks.register<JarContentManifestTask>("jarContentManifest") {
    group = "verification"
    description = "Writes a normalized path/size/SHA-256 manifest for the Gradle fat JAR."
    jarFile = tasks.shadowJar.flatMap { it.archiveFile }
    manifestFile = layout.buildDirectory.file("reports/jar-contents.sha256")
}

// Process-level startup smoke (FlagStartupSmoke). Deliberately NOT wired into `check`: every case
// spawns a real process against a real socket, and the native targets it covers are neither on the
// default build path nor buildable without GRAALVM_HOME. `test` never picks the class up either,
// because the repository-wide filter includes only *Test/*Tests/*Properties.
val flagStartupSmokeCases = listOf(
    rootProject.layout.projectDirectory.file("gradle/cli-flag-matrix.json"),
    rootProject.layout.projectDirectory.file("gradle/cli-flag-smoke.json"),
)

tasks.register<Test>("flagStartupSmoke") {
    group = "verification"
    description = "Runs startup flags against the built distributions or a single -PsmokeNativeBinary=<file>."
    val testSourceSet = sourceSets.named("test").get()
    testClassesDirs = testSourceSet.output.classesDirs
    classpath = testSourceSet.runtimeClasspath
    include("**/FlagStartupSmoke.class")
    filter.isFailOnNoMatchingTests = true
    // Cases of one target share a home directory and a recorded session, so they run in sequence.
    maxParallelForks = 1
    val smokeBuildDirectory = layout.buildDirectory
    val requireNative = providers.gradleProperty("smokeRequireNative")
    val binary = providers.gradleProperty("smokeNativeBinary").orNull
    val selected = providers.gradleProperty("smokeTargets").orNull
    require(binary == null || selected == null) { "Use either smokeNativeBinary or smokeTargets." }
    if (binary != null) {
        val executable = rootProject.file(binary)
        inputs.file(executable).withPropertyName("smokeNativeBinary")
        systemProperty("smoke.nativeBinary", executable.absolutePath)
        systemProperty("smoke.targets", "external")
    } else {
        selected?.let { systemProperty("smoke.targets", it) }
        val targets = selected.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (targets.isEmpty() || "jar" in targets) {
            val smokeJar = tasks.shadowJar.flatMap { it.archiveFile }
            dependsOn(tasks.shadowJar)
            doFirst { systemProperty("smoke.jar", smokeJar.get().asFile.absolutePath) }
        }
    }
    doFirst {
        systemProperty("smoke.buildDir", smokeBuildDirectory.get().asFile.absolutePath)
        requireNative.orNull?.let { systemProperty("smoke.requireNative", it) }
    }
    inputs.files(flagStartupSmokeCases)
        .withPropertyName("flagStartupSmokeCases")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // A native image is discovered, not built: it lives outside this task's declared inputs, so a
    // rebuilt binary must not be masked by an up-to-date result from the previous one.
    outputs.upToDateWhen { false }
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = true
    }
}
