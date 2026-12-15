import org.gradle.internal.jvm.Jvm
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    kotlin("jvm")
    `java-library`
    `maven-publish`
}

repositories {
    mavenCentral()
}

// Setup Java 8 for main source set
java {
    withSourcesJar()
}

kotlin {
    jvmToolchain(8)
}

// Setup Java 11 for Java 11+ support
val java11 = sourceSets.create("java11") {
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().output
}

@Suppress("UNCHECKED_CAST")
private fun <T> uncheckedNull() = null as T

dependencies {
    val java8Launcher = javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(8))
    }

    val jvm8 = java8Launcher.map {
        Jvm.discovered(
            it.metadata.installationPath.asFile,
            uncheckedNull(),
            it.metadata.languageVersion.asInt(),
        )
    }

    // Include tools Jar to allow using compiler APIs
    compileOnlyApi(files(jvm8.map(Jvm::getToolsJar)))
}

// Select javac internals by the compiler JVM, independently of --release and Gradle metadata.
tasks.jar {
    manifest.attributes("Multi-Release" to "true")
    into("META-INF/versions/11") {
        from(java11.output)
        exclude("META-INF/**")
    }
}

tasks.named<Jar>("sourcesJar") {
    into("META-INF/versions/11") {
        from(java11.allSource)
    }
}

tasks.named<JavaCompile>(java11.compileJavaTaskName) {
    javaCompiler.set(javaToolchains.compilerFor {
        languageVersion.set(JavaLanguageVersion.of(11))
    })
}

tasks.named<KotlinCompile>(java11.getCompileTaskName("kotlin")) {
    kotlinJavaToolchain.toolchain.use(javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(11))
    })
}

// Stage the packaged processor path for the standalone Gradle fixture in src/test/gradle.
val regressionProcessors = configurations.create("regressionProcessors") {
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
    }
}

dependencies {
    regressionProcessors(projects.javaClassExtensionsProcessor)
    regressionProcessors(projects.javaExpectActualProcessor)
}

tasks.register<Sync>("prepareProcessorRegression") {
    from(regressionProcessors)
    into(layout.buildDirectory.dir("regressionProcessors"))
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
        }
    }
}
