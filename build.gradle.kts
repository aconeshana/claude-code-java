// PMD's `ignoreFailures` lives on Gradle's @Incubating AbstractCodeQualityTask.
// It is a long-stable, documented property; suppress the IDE "unstable API" lint.
@file:Suppress("UnstableApiUsage")

import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.javadoc.Javadoc
import org.gradle.api.plugins.quality.Pmd
import org.gradle.api.plugins.quality.PmdExtension
import org.gradle.external.javadoc.JavadocMemberLevel
import org.gradle.external.javadoc.StandardJavadocDocletOptions
import org.gradle.jvm.tasks.Jar
import org.openrewrite.gradle.RewriteExtension

plugins {
    base
    alias(libs.plugins.rewrite) apply false
    alias(libs.plugins.shadow) apply false
}

require(JavaVersion.current().isCompatibleWith(JavaVersion.VERSION_25)) {
    "Gradle must run on Java 25 or newer; current JVM is ${JavaVersion.current()}"
}

group = "com.claudecode"
// The release tag is the only version source: CI passes `-Pversion=` from the pushed tag, and
// every other build derives it from `git describe` (see buildSrc ProjectVersion.kt).
version = providers.projectVersion().get()

/**
 * A set of test classes that must run in their own JVM.
 *
 * @param taskName the Test task to register
 * @param description what the group needs isolating for
 * @param classNames fully-qualified test class names in the group
 * @param configHome when set, a build-directory name whose path is exported as
 *   CLAUDE_CONFIG_DIR for the group, so providers bound at class-load time
 *   (notably ClaudePaths) resolve against an empty configuration tree instead
 *   of the developer's real one
 */
data class IsolatedGroup(
    val taskName: String,
    val description: String,
    val classNames: List<String>,
    val configHome: String? = null,
)

subprojects {
    group = rootProject.group
    version = rootProject.version

    // build-recipes is a build-time OpenRewrite tooling module: it must pull rewrite-java /
    // rewrite-templating at versions that conflict with the strict runtime convergence below,
    // and it must not itself be scanned by PMD or the rewrite plugin. It carries its own
    // self-contained build script instead.
    if (name == "build-recipes") return@subprojects

    apply(plugin = "java-library")
    apply(plugin = "pmd")
    apply(plugin = "org.openrewrite.rewrite")

    extensions.configure<JavaPluginExtension> {
        toolchain {
            languageVersion = JavaLanguageVersion.of(25)
        }
    }

    dependencies {
        add("api", enforcedPlatform(rootProject.libs.jackson.bom))
        add("api", rootProject.libs.slf4j.api)
        add("annotationProcessor", rootProject.libs.picocli.codegen)

        add("testImplementation", enforcedPlatform(rootProject.libs.junit.bom))
        add("testImplementation", rootProject.libs.junit.jupiter)
        add("testImplementation", rootProject.libs.jqwik)
        add("testImplementation", rootProject.libs.assertj.core)
        add("testRuntimeOnly", rootProject.libs.junit.platform.launcher)
        add("rewrite", enforcedPlatform(rootProject.libs.jackson.bom))
        add("rewrite", rootProject.libs.rewrite.testing.frameworks)
        add("rewrite", rootProject.libs.rewrite.migrate.java)
        add("rewrite", rootProject.libs.rewrite.static.analysis)
        add("rewrite", project(":build-recipes"))
    }

    configurations.configureEach {
        resolutionStrategy.failOnVersionConflict()
        resolutionStrategy.force(
            "org.slf4j:slf4j-api:${rootProject.libs.versions.slf4j.get()}",
            "ch.qos.logback:logback-classic:${rootProject.libs.versions.logback.get()}",
            "ch.qos.logback:logback-core:${rootProject.libs.versions.logback.get()}",
            "org.apache.commons:commons-lang3:${rootProject.libs.versions.commons.lang3.get()}",
            "commons-io:commons-io:${rootProject.libs.versions.commons.io.get()}",
            "org.commonmark:commonmark:${rootProject.libs.versions.commonmark.get()}",
            "org.commonmark:commonmark-ext-gfm-tables:${rootProject.libs.versions.commonmark.get()}",
            "com.github.aconeshana:lanterna:${rootProject.libs.versions.lanterna.get()}",
            "com.google.code.gson:gson:${rootProject.libs.versions.gson.get()}",
            "org.eclipse:org.eclipse.tm4e.core:${rootProject.libs.versions.tm4e.get()}",
            "org.snakeyaml:snakeyaml-engine:${rootProject.libs.versions.snakeyaml.engine.get()}",
            "org.jruby.joni:joni:${rootProject.libs.versions.joni.get()}",
            "io.methvin:directory-watcher:${rootProject.libs.versions.directory.watcher.get()}",
            "net.java.dev.jna:jna:${rootProject.libs.versions.jna.get()}",
            "com.squareup.okhttp3:okhttp:${rootProject.libs.versions.okhttp.get()}",
            "com.squareup.okhttp3:okhttp-jvm:${rootProject.libs.versions.okhttp.get()}",
            "com.squareup.okhttp3:okhttp-sse:${rootProject.libs.versions.okhttp.get()}",
            "com.squareup.okhttp3:mockwebserver3:${rootProject.libs.versions.okhttp.get()}",
            "org.graalvm.polyglot:polyglot:${rootProject.libs.versions.graaljs.get()}",
            "org.graalvm.js:js-language:${rootProject.libs.versions.graaljs.get()}",
            "info.picocli:picocli:${rootProject.libs.versions.picocli.get()}",
            "info.picocli:picocli-codegen:${rootProject.libs.versions.picocli.get()}",
            "com.google.errorprone:error_prone_annotations:${rootProject.libs.versions.error.prone.annotations.get()}",
            "org.assertj:assertj-core:${rootProject.libs.versions.assertj.get()}",
            "net.bytebuddy:byte-buddy:${rootProject.libs.versions.byte.buddy.get()}",
            // okhttp-jvm 5.4.0 自带 kotlin-stdlib 2.1.21，而 okio-jvm 3.17.0 需要 2.2.21；
            // 二者在官方 central 解析下会出现版本冲突，靠 failOnVersionConflict 严格暴露。
            // 统一钉到较高版本 2.2.21（okio 用它编译，okhttp 的下限 2.1.21 向上兼容）。
            "org.jetbrains.kotlin:kotlin-stdlib:2.2.21",
            // Security remediation pins for transitive dependencies across product & tooling configs
            "org.ow2.asm:asm:${rootProject.libs.versions.asm.get()}",
            "org.ow2.asm:asm-analysis:${rootProject.libs.versions.asm.get()}",
            "org.ow2.asm:asm-commons:${rootProject.libs.versions.asm.get()}",
            "org.ow2.asm:asm-tree:${rootProject.libs.versions.asm.get()}",
            "org.ow2.asm:asm-util:${rootProject.libs.versions.asm.get()}",
            "commons-codec:commons-codec:${rootProject.libs.versions.commons.codec.get()}",
            "com.google.guava:guava:${rootProject.libs.versions.guava.get()}",
            "io.micrometer:micrometer-core:${rootProject.libs.versions.micrometer.get()}",
        )

        // `-PlanternaLocal` swaps the published JitPack fork for whatever `mvn install`
        // last put in the local Maven repository, so iterating on a local checkout of the
        // lanterna fork does not require cutting a tag per debug cycle. Default builds stay
        // self-contained: a fresh clone resolves from JitPack alone.
        if (providers.gradleProperty("lanternaLocal").isPresent) {
            resolutionStrategy.dependencySubstitution {
                substitute(module("com.github.aconeshana:lanterna"))
                    .using(module("com.googlecode.lanterna:lanterna:3.2.0-SNAPSHOT"))
                    .because("-PlanternaLocal: resolve the fork from mavenLocal")
            }
        }
    }

    extensions.configure<PmdExtension> {
        toolVersion = rootProject.libs.versions.pmd.get()
        ruleSets = emptyList()
        ruleSetConfig = resources.text.fromFile(rootProject.file("config/pmd/ruleset.xml"))
        isConsoleOutput = true
        isIgnoreFailures = true
        incrementalAnalysis.set(true)
        threads = 1
    }
    extensions.configure<RewriteExtension> {
        activeRecipe(
            "org.openrewrite.java.testing.junit5.CleanupAssertions",
            "org.openrewrite.java.testing.junit5.AssertTrueInstanceofToAssertInstanceOf",
            "org.openrewrite.java.RemoveUnusedImports",
            "com.claudecode.recipes.ShortenFullyQualifiedTypeReferencesSafely",
            "org.openrewrite.java.migrate.lang.ReplaceUnusedVariablesWithUnderscore",
            "org.openrewrite.staticanalysis.MissingOverrideAnnotation",
            "com.claudecode.recipes.AvoidBoxedBooleanExpressionsSafely",
            "org.openrewrite.staticanalysis.AtomicPrimitiveEqualsUsesGet",
            "org.openrewrite.staticanalysis.BigDecimalDoubleConstructorRecipe",
            "org.openrewrite.staticanalysis.BigDecimalRoundingConstantsToEnums",
            "org.openrewrite.staticanalysis.CollectionToArrayShouldHaveProperType",
            "org.openrewrite.staticanalysis.IndexOfShouldNotCompareGreaterThanZero",
            "org.openrewrite.staticanalysis.RemoveRedundantNullCheckBeforeInstanceof",
            "org.openrewrite.staticanalysis.RemoveRedundantNullCheckBeforeLiteralEquals",
            "org.openrewrite.staticanalysis.NoValueOfOnStringType",
            "org.openrewrite.staticanalysis.NoToStringOnStringType",
            "com.claudecode.recipes.RemoveUnnecessaryToStringSafely",
            "com.claudecode.recipes.UnnecessaryStringValueOfInLogging",
            "com.claudecode.recipes.RemoveRedundantTypeCastSafely",
            "com.claudecode.recipes.ReplaceAnonymousClassWithLambdaSafely",
            "com.claudecode.recipes.ReplaceLambdaWithMethodReferenceSafely",
            "com.claudecode.recipes.UseComparatorComparingSafely",
            "org.openrewrite.staticanalysis.UnnecessaryCloseInTryWithResources",
            "org.openrewrite.staticanalysis.UnnecessaryPrimitiveAnnotations",
            "org.openrewrite.staticanalysis.UnnecessaryReturnAsLastStatement",
            "org.openrewrite.staticanalysis.UseDiamondOperator",
            "com.claudecode.recipes.UseDiamondOperatorInTypeCastsRecipes\$LinkedHashMapStringObjectRecipe",
            "com.claudecode.recipes.UseBulkCollectionOperations",
            "com.claudecode.recipes.UseCollectionCopyConstructorsSafely",
            "com.claudecode.recipes.UseRecordPatterns",
            "com.claudecode.recipes.UseUnnamedTypePatterns",
            "org.openrewrite.staticanalysis.UseJavaStyleArrayDeclarations",
            "org.openrewrite.staticanalysis.UsePortableNewlines",
            "org.openrewrite.staticanalysis.UseStandardCharset",
            "org.openrewrite.staticanalysis.UseSystemLineSeparator",
            "org.openrewrite.staticanalysis.UseListSort",
            "org.openrewrite.staticanalysis.EqualsToContentEquals",
            "org.openrewrite.staticanalysis.UpperCaseLiteralSuffixes",
            "com.claudecode.recipes.UseStringUtilsBlankRecipes\$NullOrBlankRecipe",
            "com.claudecode.recipes.UseStringUtilsBlankRecipes\$NotNullAndNotBlankRecipe",
            "com.claudecode.recipes.UseStringUtilsBlankRecipes\$IsBlankRecipe",
            "com.claudecode.recipes.UseStringUtilsBlankRecipes\$IsNotBlankRecipe",
            "com.claudecode.recipes.UseStringUtilsEmptyRecipes\$NullOrEmptyRecipe",
            "com.claudecode.recipes.UseStringUtilsEmptyRecipes\$NotNullAndNotEmptyRecipe",
            "com.claudecode.recipes.UseNullSafeStringEquality",
            "com.claudecode.recipes.UseContainsAllRecipes\$StreamAllMatchContainsRecipe",
            "com.claudecode.recipes.UseStringContainsRecipes\$IndexOfLessThanZeroRecipe",
            "com.claudecode.recipes.UseStringContainsRecipes\$IndexOfGreaterThanOrEqualToZeroRecipe",
            "com.claudecode.recipes.UseMultilineTextBlocks",
            "com.claudecode.recipes.UseOptionalMapOrElseGet",
            "com.claudecode.recipes.UseOptionalIfPresent",
            "com.claudecode.recipes.UseStreamOfRecipes\$StringSplitRecipe",
            "com.claudecode.recipes.UseLanternaOfFactoriesRecipes\$TerminalPositionTopLeftCornerRecipe",
            "com.claudecode.recipes.UseLanternaOfFactoriesRecipes\$TerminalSizeZeroRecipe",
            "com.claudecode.recipes.UseLanternaOfFactoriesRecipes\$TextColorToColorRecipe",
            "com.claudecode.recipes.UseJsonNodeProperties",
            "com.claudecode.recipes.UseMathClampSafely",
            "com.claudecode.recipes.UseStringBuilderRepeatSafely",
            "com.claudecode.recipes.ReplaceWhileWithDoWhileSafely",
            "com.claudecode.recipes.ReplaceWhileWithEnhancedForSafely",
            "com.claudecode.recipes.RemoveRedundantInitializerSafely",
            "com.claudecode.recipes.InlineRedundantLocalVariableSafely",
            // Official L1 static-analysis & Java 17/21/25 guardrails (zero/minimal semantic risk)
            "org.openrewrite.staticanalysis.BooleanChecksNotInverted",
            "org.openrewrite.staticanalysis.CatchClauseOnlyRethrows",
            "org.openrewrite.staticanalysis.CompareEnumsWithEqualityOperator",
            "org.openrewrite.staticanalysis.CombineSemanticallyEqualCatchBlocks",
            "org.openrewrite.staticanalysis.DefaultComesLast",
            "org.openrewrite.staticanalysis.ModifierOrder",
            "org.openrewrite.staticanalysis.NoRedundantJumpStatements",
            "org.openrewrite.staticanalysis.PrimitiveWrapperClassConstructorToValueOf",
            "org.openrewrite.staticanalysis.RemoveExtraSemicolons",
            "org.openrewrite.staticanalysis.ReplaceClassIsInstanceWithInstanceof",
            "org.openrewrite.staticanalysis.ReplaceStringBuilderWithString",
            "org.openrewrite.staticanalysis.StaticMethodNotFinal",
            "org.openrewrite.staticanalysis.UnnecessaryExplicitTypeArguments",
            "org.openrewrite.staticanalysis.UseStringReplace",
            "org.openrewrite.staticanalysis.RemoveCallsToSystemGc",
            "org.openrewrite.staticanalysis.UseObjectNotifyAll",
            "org.openrewrite.staticanalysis.ReplaceWeekYearWithYear",
            "org.openrewrite.java.migrate.util.OptionalNotPresentToIsEmpty",
            "org.openrewrite.java.migrate.util.OptionalNotEmptyToIsPresent",
            "org.openrewrite.java.migrate.util.ListFirstAndLast",
            "org.openrewrite.java.migrate.util.MigrateCollectionsEmptyList",
            "org.openrewrite.java.migrate.util.MigrateCollectionsEmptyMap",
            "org.openrewrite.java.migrate.util.MigrateCollectionsEmptySet",
            "org.openrewrite.java.migrate.util.UsePredicateNot",
            "org.openrewrite.java.migrate.util.UseLocaleOf",
            "org.openrewrite.java.migrate.net.URLConstructorToURICreate",
            // Intentionally NOT enabled (evaluated via dry-run; kept commented to prevent accidental re-enabling):
            // 1. MigrateProcessWaitForDuration: mechanically rewrites `process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)`
            //    into verbose `process.waitFor(Duration.of(timeout.toMillis(), TimeUnit.MILLISECONDS.toChronoUnit()))`
            //    even when `timeout` is already a Duration. Prefer manual cleanup to `process.waitFor(timeout)`.
            // "org.openrewrite.java.migrate.lang.MigrateProcessWaitForDuration",
            // 2. SimplifyBooleanExpression: flips guard-first ternaries like `!visible ? 0 : wide || emoji ? 2 : 1`
            //    into harder-to-read nested ternaries `visible ? wide || emoji ? 2 : 1 : 0`.
            // "org.openrewrite.staticanalysis.SimplifyBooleanExpression",
            // 3. ReplaceStreamCollectWithToList: changes mutable `ArrayList` (Collectors.toList()) to an unmodifiable
            //    List (Stream.toList()), which compiles cleanly but throws UnsupportedOperationException at runtime
            //    if any caller mutates (add/sort/removeIf) the returned list.
            // "org.openrewrite.java.migrate.util.ReplaceStreamCollectWithToList",
            // 4. ExplicitInitialization: strips explicit default field initializers (`= 0`, `= false`, `= null`);
            //    purely stylistic and often hurts clarity on stateful fields.
            // "org.openrewrite.staticanalysis.ExplicitInitialization",
            // 5. UnnecessaryThrows (rewrite-static-analysis 2.41.0): upstream bug erroneously deletes valid
            //    `catch (Exception failure)` blocks (e.g. SessionLinkServer.sendSessionEndedAndWait wrapping
            //    IOException/InterruptedException/ExecutionException/TimeoutException), breaking compilation.
            // "org.openrewrite.staticanalysis.UnnecessaryThrows",
        )
        failOnDryRunResults = true
        failOnInvalidActiveRecipes = true
        isEnableExperimentalGradleBuildScriptParsing = false
        throwOnParseFailures = true
        // All active OpenRewrite recipes above are pure Java AST recipes; skip large
        // non-Java resources (e.g. TextMate *.tmLanguage.json grammars), docs, webui,
        // and IDE output directories so OpenRewrite only parses Java sources.
        exclusion(
            "**/coverage.yml",
            "**/build/**",
            "**/bin/**",
            "**/target/**",
            "**/src/main/resources/**",
            "**/src/test/resources/**",
            "**/webui/**",
            "**/docs/**",
            "**/scripts/**",
            "**/formal/**",
            "**/*.json",
            "**/*.md",
            "**/*.yml",
            "**/*.yaml",
            "**/*.xml",
            "**/*.properties",
            "**/*.txt",
            "**/*.gradle",
            "**/*.gradle.kts",
        )
    }
    tasks.named("rewriteDryRun") {
        notCompatibleWithConfigurationCache("OpenRewrite 7.39 uses the Project model at execution time")
    }

    val qualitySourceSets = extensions.getByType<SourceSetContainer>()
    tasks.register<Pmd>("pmdStrictMain") {
        group = "verification"
        description = "Runs the blocking PMD gate over production sources."
        setSource(qualitySourceSets.named("main").get().allJava)
        // Use classesDirs rather than output so PMD does not pull processResources
        // (e.g. :claude-code-app:buildWebui, vendorRipgrep, vendorCcConnect).
        classpath = qualitySourceSets.named("main").get().output.classesDirs +
            qualitySourceSets.named("main").get().compileClasspath
        ignoreFailures = false
    }
    tasks.register<Pmd>("pmdStrictTest") {
        group = "verification"
        description = "Runs the blocking PMD gate over test sources."
        setSource(qualitySourceSets.named("test").get().allJava)
        classpath = qualitySourceSets.named("test").get().output.classesDirs +
            qualitySourceSets.named("test").get().compileClasspath
        // The production ruleset applies to test sources too. A test that genuinely must touch
        // the process streams declares `@SuppressWarnings("PMD.NoDirectProcessStreamAccess")`
        // at the site, which records the reason there. A second ruleset excluding the rule for
        // all of test/ was tried and abandoned: PMD resolves a <rule ref> against the classpath,
        // so the reference to config/pmd/ruleset.xml did not load, and a ruleset that fails to
        // load is skipped without error — the gate reported success having analysed no file.
        ignoreFailures = false
        doFirst {
            // Keeps that failure mode visible: an empty gate prints "0 files".
            logger.lifecycle("PMD test gate: ${source.asFileTree.files.size} files")
        }
    }

    tasks.withType<JavaCompile>().configureEach {
        options.release = 25
        options.encoding = "UTF-8"
    }

    tasks.withType<Javadoc>().configureEach {
        isFailOnError = true
        (options as StandardJavadocDocletOptions).apply {
            encoding = "UTF-8"
            charSet = "UTF-8"
            memberLevel = JavadocMemberLevel.PRIVATE
            addBooleanOption("Xdoclint:reference", true)
            addBooleanOption("quiet", true)
        }
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        jvmArgs("--enable-native-access=ALL-UNNAMED")
        systemProperty("claudecode.no.browser", "true")
        systemProperty("java.awt.headless", "true")
        providers.systemProperty("regen.snapshots").orNull?.let {
            systemProperty("regen.snapshots", it)
        }
        environment("ANTHROPIC_BASE_URL", "")
        environment("ENABLE_TOOL_SEARCH", "")
        environment("CLAUDE_CODE_USE_BEDROCK", "")
        environment("CLAUDE_CODE_USE_VERTEX", "")
        environment("CLAUDE_CODE_DISABLE_EXPERIMENTAL_BETAS", "")
        // A test run launched from inside a Claude Code session inherits these from the
        // parent CLI process. Both must be truly absent (not blank) for the forked test
        // JVM: ProcessCommand keys off key-presence (putIfAbsent), and PromptHistory
        // treats CLAUDE_CODE_CHILD_SESSION as a boolean gate that suppresses persistence
        // whenever the key is present and truthy.
        environment.remove("CLAUDE_CODE_ENTRYPOINT")
        environment.remove("CLAUDE_CODE_CHILD_SESSION")
        // The default-model env overrides shift ModelPicker's standard rows
        // (resolveOption takes the env branch), so a developer machine that sets
        // them would flip ConfigPanel's model-submenu row count. Blank them so
        // tests observe the built-in Opus/Sonnet/Haiku defaults deterministically.
        environment("ANTHROPIC_DEFAULT_OPUS_MODEL", "")
        environment("ANTHROPIC_DEFAULT_SONNET_MODEL", "")
        environment("ANTHROPIC_DEFAULT_HAIKU_MODEL", "")
    }

    // Each entry becomes its own Test task in a fresh JVM, so classes that mutate
// process-wide state (System.in/out, system properties, ClaudePaths' class-load
// snapshots) never observe one another. A group that also needs a hermetic
// configuration home declares one via `configHome`.
    val isolatedGroups = when (name) {
        "claude-code-runtime" -> listOf(
            IsolatedGroup("isolatedStatefulTest",
                "Tests that own process-wide mutable state.",
                listOf("com.claudecode.runtime.query.QueryEngineGitStatus197Test")),
            // ClaudePaths binds CLAUDE_CONFIG_DIR into static finals at class-load
            // time, so reading a user-scoped agent/skill registry can only be made
            // hermetic by giving the whole JVM an empty configuration home.
            IsolatedGroup("isolatedUserConfigTest",
                "Tests that read user-scoped configuration.",
                listOf("com.claudecode.runtime.sessionlink.GoJavaSessionLinkInteropTest"),
                configHome = "isolated-claude-config-runtime"),
        )
        "claude-code-cli" -> listOf(
            IsolatedGroup("isolatedStatefulTest",
                "Tests that own process-wide mutable state.",
                listOf(
                    "com.claudecode.cli.SdkControlBrokerTest",
                    "com.claudecode.commands.impl.context.CompactCommandTest",
                )),
            // Reports the loaded skills/slash-commands/agents in its init frame, so
            // a developer's real ~/.claude content leaks into the assertions unless
            // the JVM is given an empty configuration home. It also restores
            // System.in/System.property state, which is why it must not share a JVM
            // with the group above.
            IsolatedGroup("isolatedUserConfigTest",
                "Tests that read user-scoped configuration.",
                listOf(
                    "com.claudecode.cli.ClaudeCodeCliTest",
                    "com.claudecode.cli.HeadlessConcurrencyAndParityTest",
                ),
                configHome = "isolated-claude-config-cli"),
        )
        "claude-code-tools" -> listOf(
            IsolatedGroup("isolatedStatefulTest",
                "Tests that own process-wide mutable state.",
                listOf("com.claudecode.tools.tasks.teammate.TeammateLeaderCoordinatorTest")),
        )
        "claude-code-ui" -> listOf(
            IsolatedGroup("isolatedStatefulTest",
                "Tests that redirect JVM-global System.out/System.err.",
                listOf("com.claudecode.ui.lanterna.repl.TuiOutputGuardTest")),
        )
        else -> emptyList()
    }
    val mainTest = tasks.named<Test>("test") {
        include("**/*Test.class", "**/*Tests.class", "**/*Properties.class")
        isolatedGroups.flatMap { it.classNames }
            .forEach { exclude("${it.replace('.', '/')}.class") }
        // Only fork claude-code-tools (the single ~70s tail-pole test module) across 2 JVMs;
        // enabling maxParallelForks=2 across all 16 modules oversubscribes 4-vCPU CI runners
        // when Gradle already runs 4 module test tasks concurrently.
        if (project.name == "claude-code-tools") {
            maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 2)
        }
    }
    if (isolatedGroups.isNotEmpty()) {
        val sourceSets = extensions.getByType<SourceSetContainer>()
        isolatedGroups.forEach { isolated ->
            val groupTask = tasks.register<Test>(isolated.taskName) {
                description = "${isolated.description} Runs in a fresh JVM."
                group = "verification"
                testClassesDirs = sourceSets.named("test").get().output.classesDirs
                classpath = sourceSets.named("test").get().runtimeClasspath
                isolated.classNames.forEach { include("${it.replace('.', '/')}.class") }
                filter.isFailOnNoMatchingTests = false
                shouldRunAfter(mainTest)
                isolated.configHome?.let { homeName ->
                    val home = layout.buildDirectory.dir(homeName).get().asFile
                    // Without this, the ~/.claude skills, agents and slash commands
                    // of whoever runs the build leak into the assertions: a machine
                    // with none of them passes while a real one fails.
                    environment("CLAUDE_CONFIG_DIR", home.absolutePath)
                    doFirst { home.mkdirs() }
                }
            }
            mainTest.configure { finalizedBy(groupTask) }
        }
    }

    tasks.withType<Jar>().configureEach {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
        manifest {
            attributes(
                "Implementation-Title" to project.name,
                "Implementation-Version" to project.version,
            )
        }
    }

    tasks.register<VerifyDependencyResolutionTask>("verifyDependencyConvergence") {
        group = "verification"
        description = "Resolves this module's runtime/test classpaths with conflict failure enabled."
        resolvedArtifacts.from(
            configurations.getByName("runtimeClasspath"),
            configurations.getByName("testRuntimeClasspath"),
        )
    }
}

val qualitySubprojects = subprojects.filter { it.name != "build-recipes" }

val verifyDependencyConvergence = tasks.register("verifyDependencyConvergence") {
    group = "verification"
    description = "Resolves production and test classpaths with version-conflict failure enabled."
    dependsOn(qualitySubprojects.map { "${it.path}:verifyDependencyConvergence" })
}

val fastQualityGate = tasks.register("fastQualityGate") {
    group = "verification"
    description = "Runs the parallelizable, cache-friendly commit gates (dependency convergence, PMD, Javadoc)."
    dependsOn(verifyDependencyConvergence)
    dependsOn(qualitySubprojects.flatMap { module ->
        listOf("${module.path}:pmdStrictMain", "${module.path}:pmdStrictTest", "${module.path}:javadoc")
    })
}

// Optional `-PrewriteShard=<1-based-index>/<total>` partitions qualitySubprojects cleanly across
// parallel CI jobs so every module (including future ones) is guaranteed to run in exactly one shard.
val rewriteShardModules: List<Project> = run {
    val shardSpec = providers.gradleProperty("rewriteShard").orNull?.trim().orEmpty()
    if (shardSpec.isEmpty()) {
        qualitySubprojects
    } else {
        val parts = shardSpec.split("/")
        require(parts.size == 2) { "Invalid -PrewriteShard='$shardSpec'; expected '<index>/<total>' (e.g. 1/2)" }
        val shardIndex = parts[0].toIntOrNull()
        val shardTotal = parts[1].toIntOrNull()
        require(shardIndex != null && shardTotal != null && shardTotal >= 1 && shardIndex in 1..shardTotal) {
            "Invalid -PrewriteShard='$shardSpec'; expected 1 <= index <= total"
        }
        // Order heaviest rewriteDryRun modules first so round-robin assignment balances wall time.
        val heavyOrder = listOf(
            "claude-code-tools",
            "claude-code-cli",
            "claude-code-api",
            "claude-code-ui",
            "claude-code-mcp",
            "claude-code-permissions",
            "claude-code-app",
            "claude-code-core",
            "claude-code-services",
        )
        val ordered = qualitySubprojects.sortedWith(
            compareBy<Project> {
                val idx = heavyOrder.indexOf(it.name)
                if (idx >= 0) idx else heavyOrder.size
            }.thenBy { it.name }
        )
        ordered.filterIndexed { idx, _ -> idx % shardTotal == shardIndex - 1 }
    }
}

val rewriteDryRun = tasks.register("rewriteDryRun") {
    group = "verification"
    description = "Runs OpenRewrite assertion recipes across all modules without modifying sources."
    dependsOn(qualitySubprojects.map { "${it.path}:rewriteDryRun" })
    notCompatibleWithConfigurationCache("OpenRewrite 7.39 uses the Project model at execution time")
}

// Distinct root-only task name so invoking `rewriteDryRunShard` without a leading colon can never
// accidentally match every subproject's `:mod:rewriteDryRun` task.
tasks.register("rewriteDryRunShard") {
    group = "verification"
    description = "Runs OpenRewrite assertion recipes for the selected -PrewriteShard=<index>/<total>."
    dependsOn(rewriteShardModules.map { "${it.path}:rewriteDryRun" })
    notCompatibleWithConfigurationCache("OpenRewrite 7.39 uses the Project model at execution time")
}

tasks.register("preCommitQuality") {
    group = "verification"
    description = "Runs the repository PMD, Javadoc reference, dependency, and OpenRewrite commit gates."
    dependsOn(fastQualityGate, rewriteDryRun)
}
