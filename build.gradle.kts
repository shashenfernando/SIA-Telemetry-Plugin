plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.1.0"
    id("org.jetbrains.intellij.platform") version "2.7.1"
}

group = "com.example"
version = "1.0-SNAPSHOT"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

// Plain, lightweight JUnit 5 source set for pure plugin-side logic (hashing,
// validation, config resolution, AI-struggle classification) that does NOT
// require a running IDE instance. Kept as a dedicated source set (rather than
// the default `test` source set) because `testFramework(Platform)` below
// reconfigures the default `test` task to launch inside a full IDE sandbox
// JVM (IntelliJ's isolated PathClassLoader, module-descriptor based
// classpath), which is intended for heavyweight platform fixtures
// (BasePlatformTestCase, etc.) and is incompatible with plain JUnit 5 engine
// discovery. Pure unit tests therefore run as an ordinary JVM test task.
sourceSets {
    create("unitTest") {
        java.srcDir("src/unitTest/java")
        // Pull in the main source set's full compile/runtime classpath (which
        // includes the IntelliJ Platform jars resolved via the
        // `intellijPlatform { ... }` dependency block below) in addition to
        // its compiled output, since AiInsertionTrackingService references
        // platform types even though only its pure static helper methods are
        // exercised here.
        compileClasspath += sourceSets.main.get().output + sourceSets.main.get().compileClasspath
        // IntelliJ Platform jars are declared compileOnly-style (normally only
        // needed inside the IDE sandbox JVM at plugin runtime), so they must
        // be added explicitly here too, or class verification of
        // AiInsertionTrackingService (which implements platform interfaces)
        // fails at test-JVM runtime even though only its static helpers run.
        runtimeClasspath += sourceSets.main.get().output + sourceSets.main.get().runtimeClasspath + sourceSets.main.get().compileClasspath
    }
}

val unitTestImplementation: Configuration by configurations.getting {
    extendsFrom(configurations.implementation.get())
}
val unitTestRuntimeOnly: Configuration by configurations.getting {
    extendsFrom(configurations.runtimeOnly.get())
}

// Configure IntelliJ Platform Gradle Plugin
// Read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin.html
dependencies {
    implementation("com.google.code.gson:gson:2.11.0")

    intellijPlatform {
        create("IC", "2025.1.4.1")
        testFramework(org.jetbrains.intellij.platform.gradle.TestFrameworkType.Platform)

        // Required for XDebuggerManagerListener, DaemonCodeAnalyzer, etc.
        bundledPlugin("com.intellij.java")
    }

    unitTestImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    unitTestRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.10.2")

    // BasePlatformTestCase (used by src/test platform integration tests)
    // extends junit.framework.TestCase, but testFramework(Platform) does not
    // itself put the full org.junit.Assert primitive-overload surface on the
    // `test` source set's compile classpath. Add it explicitly.
    testImplementation("junit:junit:4.13.2")
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "251"
        }

        changeNotes = """
            Initial version
        """.trimIndent()
    }
}

tasks {
    // Set the JVM compatibility versions
    withType<JavaCompile> {
        sourceCompatibility = "21"
        targetCompatibility = "21"
    }

    val unitTest = register<Test>("unitTest") {
        description = "Runs plain JUnit 5 unit tests for pure plugin-side logic (no IDE sandbox required)."
        group = "verification"
        testClassesDirs = sourceSets["unitTest"].output.classesDirs
        classpath = sourceSets["unitTest"].runtimeClasspath
        useJUnitPlatform()
    }

    named("check") {
        dependsOn(unitTest)
    }

    // Dev sandbox: tell ConfigResolver to also read application.local.properties.
    // buildPlugin (production artifact) never sets this, so that file is
    // never consulted outside a local runIde session.
    named<JavaExec>("runIde") {
        systemProperty("sia.telemetry.env", "local")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}
