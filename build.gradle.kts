import org.gradle.api.artifacts.component.ComponentIdentifier
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import java.util.zip.ZipFile

plugins {
    java
    jacoco
}

val paperApiVersion = "26.1.2.build.66-stable"
val annotationsVersion = "24.1.0"
val junitVersion = "5.11.3"
val assertjVersion = "3.26.3"
val faststatsVersion = "0.23.0"
val playerPointsVersion = "3.3.3"
val taffyTestVersion = "0.4.19"

// Expose shared versions to subprojects via extra properties.
extra["paperApiVersion"] = paperApiVersion
extra["annotationsVersion"] = annotationsVersion
extra["junitVersion"] = junitVersion
extra["assertjVersion"] = assertjVersion
extra["faststatsVersion"] = faststatsVersion
extra["playerPointsVersion"] = playerPointsVersion
extra["taffyTestVersion"] = taffyTestVersion

allprojects {
    group = rootProject.group
    version = rootProject.version
}

// The root project is an aggregator with no sources; suppress its empty jar so
// it is not mistaken for a deliverable.
tasks.named<Jar>("jar") {
    enabled = false
}

// The grouping projects :bridges and :examples have no sources; the shared Java
// conventions apply to leaf projects only, so no empty bridges-*.jar or
// examples-*.jar is built.
configure(subprojects.filter { it.childProjects.isEmpty() }) {
    apply(plugin = "java-library")
    apply(plugin = "jacoco")

    java {
        toolchain {
            // Minecraft/Paper 26.1+ require Java 25 (year.drop.hotfix versioning).
            languageVersion.set(JavaLanguageVersion.of(25))
        }
        withSourcesJar()
        withJavadocJar()
    }

    dependencies {
        "compileOnly"("org.jetbrains:annotations:$annotationsVersion")
        "testCompileOnly"("org.jetbrains:annotations:$annotationsVersion")
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.compilerArgs.add("-Xlint:all,-processing,-serial")
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        testLogging {
            events("passed", "skipped", "failed")
        }
        finalizedBy(tasks.withType<JacocoReport>())
    }

    tasks.withType<JacocoReport>().configureEach {
        dependsOn(tasks.withType<Test>())
        reports {
            xml.required.set(true)
            html.required.set(true)
        }
    }

    tasks.withType<Javadoc>().configureEach {
        (options as StandardJavadocDocletOptions).apply {
            addStringOption("Xdoclint:none", "-quiet")
            encoding = "UTF-8"
        }
    }

    tasks.withType<Jar>().configureEach {
        from(rootProject.file("LICENSE")) {
            into("META-INF")
        }
    }

    // Each project checks only its own configurations. Taffy (taffy-test) is
    // allowed in test scope only, and never on the classpaths or in the POM of
    // the published libraries; no configuration may resolve Vault.
    val publishedLibrary = path == ":conduit-api" || path == ":conduit-test-fixtures"
    val verifyDependencyBoundaries = tasks.register("verifyDependencyBoundaries") {
        description = "Fails when a published library resolves or names Taffy or conduit-core, when a " +
            "runtime classpath holds Taffy, or when any classpath holds Vault."
        group = "verification"
        fun rootOf(name: String) = project.configurations.named(name).flatMap { it.incoming.resolutionResult.rootComponent }
        val compile = rootOf("compileClasspath")
        val runtime = rootOf("runtimeClasspath")
        val testCompile = rootOf("testCompileClasspath")
        val testRuntime = rootOf("testRuntimeClasspath")
        val pom = if (publishedLibrary) {
            project.files(project.tasks.named("generatePomFileForLibraryPublication"))
        } else {
            project.files()
        }
        inputs.files(pom)
        val projectPath = project.path
        val checksLibrary = publishedLibrary
        doLast {
            fun componentsOf(root: ResolvedComponentResult): Set<ComponentIdentifier> {
                val seen = mutableSetOf<ComponentIdentifier>()
                val pending = ArrayDeque(listOf(root))
                while (pending.isNotEmpty()) {
                    val component = pending.removeFirst()
                    if (seen.add(component.id)) {
                        component.dependencies
                            .filterIsInstance<ResolvedDependencyResult>()
                            .forEach { pending.addLast(it.selected) }
                    }
                }
                return seen
            }
            fun isTaffy(id: ComponentIdentifier) = id is ModuleComponentIdentifier && id.group == "so.alaz.taffy"
            fun isVault(id: ComponentIdentifier) = id is ModuleComponentIdentifier &&
                (id.group.equals("net.milkbowl", ignoreCase = true) ||
                    id.group.equals("com.github.MilkBowl", ignoreCase = true))
            fun isCore(id: ComponentIdentifier) = id is ProjectComponentIdentifier && id.projectPath == ":conduit-core"

            val resolved = linkedMapOf(
                "compileClasspath" to componentsOf(compile.get()),
                "runtimeClasspath" to componentsOf(runtime.get()),
                "testCompileClasspath" to componentsOf(testCompile.get()),
                "testRuntimeClasspath" to componentsOf(testRuntime.get()),
            )
            val problems = mutableListOf<String>()
            resolved.forEach { (configuration, ids) ->
                ids.filter(::isVault).forEach { problems += "$configuration holds the Vault module ${it.displayName}" }
            }
            val noTaffy = if (checksLibrary) listOf("compileClasspath", "runtimeClasspath") else listOf("runtimeClasspath")
            noTaffy.forEach { configuration ->
                resolved.getValue(configuration).filter(::isTaffy)
                    .forEach { problems += "$configuration holds the Taffy module ${it.displayName}" }
            }
            if (checksLibrary) {
                listOf("compileClasspath", "runtimeClasspath").forEach { configuration ->
                    resolved.getValue(configuration).filter(::isCore)
                        .forEach { problems += "$configuration holds ${it.displayName}" }
                }
                pom.files.filter { it.readText().contains("so.alaz.taffy") }
                    .forEach { problems += "the published POM ${it.name} names so.alaz.taffy" }
            }
            if (problems.isNotEmpty()) {
                throw GradleException("Dependency boundaries of $projectPath violated: ${problems.joinToString("; ")}")
            }
        }
    }
    tasks.named("check") {
        dependsOn(verifyDependencyBoundaries)
    }

    plugins.withId("maven-publish") {
        extensions.configure<PublishingExtension> {
            repositories {
                // Reposilite at repo.alaz.so. Reads are anonymous; deploys take a
                // token from gradle properties (local) or env vars (CI).
                maven {
                    name = "alazso"
                    url = uri(
                        if (version.toString().endsWith("SNAPSHOT")) {
                            "https://repo.alaz.so/snapshots"
                        } else {
                            "https://repo.alaz.so/releases"
                        }
                    )
                    credentials {
                        username = providers.gradleProperty("alazsoUser")
                            .orElse(providers.environmentVariable("ALAZSO_REPO_USER")).orNull
                        password = providers.gradleProperty("alazsoToken")
                            .orElse(providers.environmentVariable("ALAZSO_REPO_TOKEN")).orNull
                    }
                }
            }
        }
    }
}

// Bridges and examples resolve the Conduit API from the Conduit plugin at
// runtime. The build fails when the plugin jar of one of them contains API or
// fixture classes, or when its runtime classpath holds conduit-api or
// conduit-test-fixtures.
configure(subprojects.filter {
    it.childProjects.isEmpty() && (it.path.startsWith(":bridges:") || it.path.startsWith(":examples:"))
}) {
    val verifyNoBundledConduitApi = tasks.register("verifyNoBundledConduitApi") {
        description = "Fails when the plugin jar contains entries under so/alaz/conduit/api/ or " +
            "so/alaz/conduit/testing/, or when the runtime classpath holds conduit-api or conduit-test-fixtures."
        group = "verification"
        val archiveTask = if ("shadowJar" in project.tasks.names) "shadowJar" else "jar"
        val archive = project.tasks.named<Jar>(archiveTask).flatMap { it.archiveFile }
        val runtime = project.configurations.named("runtimeClasspath")
            .flatMap { it.incoming.resolutionResult.rootComponent }
        inputs.file(archive)
        doLast {
            val jar = archive.get().asFile
            val bundled = ZipFile(jar).use { zip ->
                zip.entries().asSequence()
                    .map { it.name }
                    .filter { it.startsWith("so/alaz/conduit/api/") || it.startsWith("so/alaz/conduit/testing/") }
                    .toList()
            }
            if (bundled.isNotEmpty()) {
                throw GradleException(
                    "${jar.name} bundles ${bundled.size} Conduit API or fixture entries, for example " +
                        "${bundled.take(3)}; depend on conduit-api with compileOnly"
                )
            }

            val conduitModules = setOf("conduit-api", "conduit-test-fixtures")
            val seen = mutableSetOf<ComponentIdentifier>()
            val pending = ArrayDeque(listOf(runtime.get()))
            while (pending.isNotEmpty()) {
                val component = pending.removeFirst()
                if (seen.add(component.id)) {
                    component.dependencies
                        .filterIsInstance<ResolvedDependencyResult>()
                        .forEach { pending.addLast(it.selected) }
                }
            }
            val onRuntime = seen.filter { id ->
                when (id) {
                    is ProjectComponentIdentifier -> id.projectPath.removePrefix(":") in conduitModules
                    is ModuleComponentIdentifier -> id.group == "so.alaz.conduit" && id.module in conduitModules
                    else -> false
                }
            }
            if (onRuntime.isNotEmpty()) {
                throw GradleException(
                    "The runtime classpath holds ${onRuntime.map { it.displayName }}; " +
                        "depend on conduit-api with compileOnly"
                )
            }
        }
    }
    tasks.named("check") {
        dependsOn(verifyNoBundledConduitApi)
    }
}

val verifyReadmeVersion by tasks.registering {
    description = "Fails when a so.alaz.conduit coordinate in README.md does not carry the project version."
    group = "verification"
    val readme = layout.projectDirectory.file("README.md")
    val expected = project.version.toString()
    inputs.file(readme)
    inputs.property("version", expected)
    doLast {
        val pinned = Regex("""so\.alaz\.conduit:[a-z-]+:([^"'\s)]+)""")
            .findAll(readme.asFile.readText())
            .map { it.value to it.groupValues[1] }
            .toList()
        if (pinned.isEmpty()) {
            throw GradleException("README.md names no so.alaz.conduit dependency coordinate")
        }
        val stale = pinned.filter { it.second != expected }.map { it.first }
        if (stale.isNotEmpty()) {
            throw GradleException(
                "README.md pins $stale but gradle.properties has version $expected"
            )
        }
    }
}

tasks.named("check") {
    dependsOn(verifyReadmeVersion)
}

// Runtime-only classes need a live Paper/Folia server and are excluded from the
// coverage gate; the unit-testable runtime core is held to a high bar.
val coverageExclusions = listOf(
    "so/alaz/conduit/core/ConduitPlugin.class",
    "so/alaz/conduit/core/ConduitPlugin\$*.class",
    "so/alaz/conduit/core/ConduitBootstrapper.class",
    "so/alaz/conduit/core/ConduitLoader.class",
    "so/alaz/conduit/core/scheduler/SchedulerAdapterImpl*.class",
    "so/alaz/conduit/core/events/BukkitEventPublisher*.class",
    "so/alaz/conduit/core/metrics/**",
    "so/alaz/conduit/core/papi/**",
    "so/alaz/conduit/core/command/**",
    "so/alaz/conduit/core/update/UpdateChecker*.class",
)

project(":conduit-core") {
    tasks.named<JacocoCoverageVerification>("jacocoTestCoverageVerification") {
        dependsOn(tasks.named("test"))
        classDirectories.setFrom(
            files(classDirectories.files.map { dir -> fileTree(dir) { exclude(coverageExclusions) } })
        )
        violationRules {
            rule {
                limit {
                    counter = "INSTRUCTION"
                    minimum = "0.80".toBigDecimal()
                }
            }
        }
    }
    tasks.named("check") {
        dependsOn(tasks.named("jacocoTestCoverageVerification"))
    }
}
