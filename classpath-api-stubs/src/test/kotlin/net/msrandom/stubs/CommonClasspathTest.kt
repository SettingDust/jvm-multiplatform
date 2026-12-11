package net.msrandom.stubs

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.tree.ClassNode
import java.io.File
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import kotlin.test.*

class CommonClasspathTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun jar(file: File, vararg classes: Pair<String, List<String>>) {
        file.parentFile.mkdirs()
        JarOutputStream(file.outputStream()).use { jar ->
            for ((name, methods) in classes) {
                val writer = ClassWriter(0)
                writer.visit(V1_8, ACC_PUBLIC, "fixture/$name", null, "java/lang/Object", null)
                for (method in methods) writer.visitMethod(ACC_PUBLIC or ACC_STATIC or ACC_NATIVE, method, "()I", null, null).visitEnd()
                writer.visitEnd()
                jar.putNextEntry(JarEntry("fixture/$name.class"))
                jar.write(writer.toByteArray())
                jar.closeEntry()
            }
        }
    }

    private fun fixture(): File {
        val root = temporary.newFolder()
        File(root, "settings.gradle").writeText("rootProject.name = 'common-classpath-test'")
        val pluginClasspath = System.getProperty("stubs.test.classpath").split(File.pathSeparator).joinToString(",") {
            "'" + it.replace("\\", "/").replace("'", "\\'") + "'"
        }
        File(root, "build.gradle").writeText(
            """
            buildscript { dependencies { classpath files($pluginClasspath) } }
            import net.msrandom.stubs.GenerateStubApi
            apply plugin: 'java'
            def gameJar = tasks.register('prepareGameJar', Copy) {
                from('right/base.jar')
                into(layout.buildDirectory.dir('game'))
            }
            def artifact = { path, id ->
                def a = objects.newInstance(GenerateStubApi.ResolvedArtifact)
                a.file.set(layout.projectDirectory.file(path))
                a.componentId.set(id)
                a.type.set(GenerateStubApi.ResolvedArtifact.Type.Module)
                a.moduleVersion.set(id.tokenize(':').last())
                a
            }
            def left = []
            if (file('patch.jar').exists()) left << artifact('patch.jar', 'test:patch:1')
            if (file('patch-classes').isDirectory()) left << artifact('patch-classes', 'test:patch:1')
            def game = artifact('build/game/base.jar', 'test:base:1')
            game.file.set(layout.file(gameJar.map { new File(it.destinationDir, 'base.jar') }))
            left << game << artifact('left/version.jar', 'test:version:1')
            def right = [artifact('right/base.jar', 'test:base:1'), artifact('right/version.jar', 'test:version:2')]
            def generate = tasks.register('generate', GenerateStubApi) {
                classpaths.set([left, right])
                excludes.set([])
                if (providers.gradleProperty('reuse').isPresent()) reuseIdenticalArtifacts.set(true)
                outputDirectory.set(layout.buildDirectory.dir('generated'))
            }
            def common = sourceSets.create('common')
            def results = configurations.dependencyScope('intersectionResults')
            dependencies.add(results.name, files(generate.map { it.commonClasspath }).builtBy(generate))
            configurations.named(common.compileClasspathConfigurationName) { extendsFrom(results.get()) }
            abstract class ObserveClasspath extends DefaultTask {
                @InputFiles abstract ConfigurableFileCollection getObservedClasspath()
                @OutputFile abstract RegularFileProperty getReportFile()

                @TaskAction void observe() {
                    reportFile.get().asFile.text = observedClasspath.files.collect { it.canonicalPath }.join('\n')
                }
            }
            tasks.register('observe', ObserveClasspath) {
                observedClasspath.from(common.compileClasspath)
                reportFile.set(layout.projectDirectory.file('classpath.txt'))
            }
            """.trimIndent(),
        )
        jar(File(root, "right/base.jar"), "Base" to listOf("shared", "originalOnly"), "Sibling" to listOf("value"))
        jar(File(root, "left/version.jar"), "Version" to listOf("both", "oldApi"), "LeftOnly" to emptyList())
        jar(File(root, "right/version.jar"), "Version" to listOf("both", "newApi"), "RightOnly" to emptyList())
        return root
    }

    private fun build(root: File, reuse: Boolean, replay: Boolean = false): List<File> {
        val clean = !File(root, "build/game/base.jar").exists()
        val report = File(root, "classpath.txt")
        // Force a fresh observation even when the generating task is up to date.
        if (report.exists()) assertTrue(report.delete())
        val args = mutableListOf("observe", "--configuration-cache", "--offline", "--no-build-cache", "--stacktrace")
        if (reuse) args += "-Preuse"
        val result = GradleRunner.create().withProjectDir(root).apply {
            System.getenv("STUBS_TEST_GRADLE_HOME")?.let { withGradleInstallation(File(it)) }
            System.getenv("STUBS_TEST_KIT_HOME")?.let { withTestKitDir(File(it)) }
        }.withArguments(args).build()
        if (replay) assertTrue("Configuration cache entry reused" in result.output, result.output)
        val expectedGeneration = if (replay) TaskOutcome.UP_TO_DATE else TaskOutcome.SUCCESS
        assertEquals(expectedGeneration, result.task(":generate")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":observe")?.outcome)
        assertNull(result.task(":compileCommonJava"), "Inspecting the classpath must not compile common sources")
        if (clean) assertEquals(TaskOutcome.SUCCESS, result.task(":prepareGameJar")?.outcome)
        return report.readLines().map(::File)
    }

    private fun verify(root: File, classpath: List<File>, reused: Boolean, patched: Boolean = false) {
        val stub = File(root, "build/generated/api-stub.jar").canonicalFile
        val originals = listOf("build/game/base.jar", "right/base.jar").map { File(root, it).canonicalFile }
        assertTrue(stub in classpath, "Stub missing from $classpath")
        assertEquals(if (reused) 1 else 0, classpath.count { it in originals }, "Expected original JAR reference: $classpath")
        assertEquals(if (reused) 2 else 1, classpath.size, "Unexpected extra JAR: $classpath")

        val classes = mutableMapOf<String, Pair<File, List<String>>>()
        for (file in classpath) JarFile(file).use { archive ->
            for (entry in archive.entries().asSequence().filter { it.name.endsWith(".class") }) {
                val node = ClassNode()
                archive.getInputStream(entry).use { ClassReader(it).accept(node, ClassReader.SKIP_CODE) }
                val previous = classes.put(node.name, file to node.methods.map { it.name + it.desc }.sorted())
                assertNull(previous, "Duplicate definition of ${node.name} in $file and ${previous?.first}")
            }
        }
        assertEquals(setOf("fixture/Base", "fixture/Sibling", "fixture/Version"), classes.keys)
        val baseOrigin = if (reused) classpath.single { it in originals } else stub
        val baseMethods = if (patched) listOf("shared()I") else listOf("originalOnly()I", "shared()I")
        assertEquals(baseOrigin to baseMethods, classes.getValue("fixture/Base"))
        assertEquals(baseOrigin to listOf("value()I"), classes.getValue("fixture/Sibling"))
        assertEquals(stub to listOf("both()I"), classes.getValue("fixture/Version"))
    }

    @Test fun identicalOriginalIsReusedUnlessShadowed() {
        val root = fixture()
        verify(root, build(root, reuse = true), reused = true)
        verify(root, build(root, reuse = true, replay = true), reused = true)
        val patch = File(root, "patch.jar")
        jar(patch, "Base" to listOf("shared", "patchOnly"))
        verify(root, build(root, reuse = true), reused = false, patched = true)
        val patchDir = File(root, "patch-classes")
        val classFile = File(patchDir, "fixture/Base.class")
        classFile.parentFile.mkdirs()
        JarFile(patch).use { archive ->
            archive.getInputStream(archive.getJarEntry("fixture/Base.class")).use { classFile.writeBytes(it.readBytes()) }
        }
        assertTrue(patch.delete())
        verify(root, build(root, reuse = true), reused = false, patched = true)
        assertTrue(patchDir.deleteRecursively())
        verify(root, build(root, reuse = true), reused = true)
    }

    @Test fun defaultClasspathRemainsTheStandaloneStub() {
        val root = fixture()
        verify(root, build(root, reuse = false), reused = false)
    }
}
