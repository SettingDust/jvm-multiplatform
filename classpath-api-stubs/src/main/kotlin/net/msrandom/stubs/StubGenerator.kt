package net.msrandom.stubs

import net.msrandom.stubs.ClassNodeIntersector.intersectClassNodes
import org.objectweb.asm.ClassReader
import java.net.JarURLConnection
import java.net.URL
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import java.io.File
import java.net.URI
import java.net.URLClassLoader
import java.nio.file.FileSystems
import java.nio.file.Path
import java.util.jar.JarFile
import java.util.jar.Manifest
import kotlin.io.path.createDirectories
import kotlin.io.path.createDirectory
import kotlin.io.path.deleteIfExists
import kotlin.io.path.outputStream
import kotlin.io.path.writeBytes

object StubGenerator {
    internal data class ArtifactSpec(
        val file: File,
        val componentId: String?,
        val type: GenerateStubApi.ResolvedArtifact.Type?,
        val moduleId: String?,
        val moduleVersion: String?,
    )

    private fun createFileIntersection(
        streams: List<Pair<ClasspathLoader, ClassNode>>,
        output: Path,
        preserveMethodBodies: Boolean,
    ) {
        output.parent?.createDirectories()

        val node = intersectClassNodes(streams.map { it.second }, streams.map { it.first }, preserveMethodBodies)

        val writer = ClassWriter(0)
        node.accept(writer)
        output.writeBytes(writer.toByteArray())
    }

    internal fun generateStub(
        classpaths: Iterable<List<ArtifactSpec>>,
        extraExcludes: List<String>,
        output: Path,
        preserveMethodBodies: Boolean = false,
    ): List<ArtifactSpec> {
        val exclude =
            listOf(
                "org.jetbrains",
                "org.apache",
                "org.codehaus",
                "org.ow2",
                "org.lwjgl",
                "com.google",
                "net.java",
                "ca.weblite",
                "com.ibm",
                "org.scala-lang",
                "org.clojure",
                "io.netty",
                "org.slf4j",
                "org.lz4",
                "org.joml",
                "net.sf",
                "it.unimi",
                "commons-",
                "com.github",
                "org.antlr",
                "org.openjdk",
                "net.minecrell",
                "org.jline",
                "net.jodah",
                "org.checkerframework",
                "org.spongepowered",
                "net.fabricmc:sponge",
            ) + extraExcludes

        val loaders = mutableListOf<ClasspathLoader>()
        try {
            for (artifacts in classpaths) {
                val (excluded, included) =
                    artifacts.partition {
                        val id = it.componentId ?: return@partition false
                        it.type == GenerateStubApi.ResolvedArtifact.Type.Module && exclude.any(id::startsWith)
                    }
                loaders += ClasspathLoader(included.map(ArtifactSpec::file), excluded)
            }

            val first = loaders.first()
            val entries =
                first.intersectionIncluded.asSequence().flatMap { file ->
                    first.jar(file).entries().asSequence().map { it.name }.filter { it.endsWith(".class") }
                }


            output.deleteIfExists()
            FileSystems.newFileSystem(URI.create("jar:${output.toUri()}"), mapOf("create" to true.toString())).use { fileSystem ->
                val manifestPath = fileSystem.getPath(JarFile.MANIFEST_NAME)
                manifestPath.parent.createDirectory()
                manifestPath.outputStream().use(Manifest()::write)
                for (entry in entries.distinct()) {
                    val resources = loaders.map { it.loader.getResource(entry) }
                    if (resources.any { it == null }) continue
                    val target = fileSystem.getPath(entry)
                    if (loaders.size == 1) {
                        target.parent?.createDirectories()
                        first.resourceStream(resources.first()!!).use { stream ->
                            target.outputStream().use { stream.copyTo(it) }
                        }
                    } else {
                        val streams = loaders.mapIndexed { index, loader -> loader to loader.entry(resources[index]!!, preserveMethodBodies) }
                        createFileIntersection(streams, target, preserveMethodBodies)
                    }
                }
            }

            return loaders.map { it.intersectionExcluded }.reduce { a, b ->
                val artifactsA = a.groupBy { it.moduleId }
                val artifactsB = b.groupBy { it.moduleId }
                artifactsA.keys.intersect(artifactsB.keys).flatMap { id ->
                    val relevantA = artifactsA[id] ?: return@flatMap emptyList()
                    val relevantB = artifactsB[id] ?: return@flatMap emptyList()
                    listOf(relevantA, relevantB).minBy { it[0].moduleVersion ?: "" }
                }
            }
        } finally {
            loaders.asReversed().forEach { it.close() }
        }
    }

    internal class ClasspathLoader(
        val intersectionIncluded: List<File>,
        val intersectionExcluded: List<ArtifactSpec>,
    ) : AutoCloseable {
        val loader =
            URLClassLoader(
                (intersectionIncluded + intersectionExcluded.map(ArtifactSpec::file))
                    .map { it.toURI().toURL() }
                    .toTypedArray(),
            )

        private val jars = mutableMapOf<File, JarFile>()
        private val headers = mutableMapOf<String, Header?>()

        fun jar(file: File) = jars.getOrPut(file) { JarFile(file) }

        fun resourceStream(url: URL): java.io.InputStream {
            val connection = url.openConnection().apply { useCaches = false }
            if (connection is JarURLConnection && connection.jarFileURL.protocol == "file") {
                val archive = jar(File(connection.jarFileURL.toURI()))
                val entry = archive.getJarEntry(connection.entryName)
                if (entry != null) return archive.getInputStream(entry)
            }
            return connection.getInputStream()
        }

        fun entry(name: String): ClassNode? = loader.getResource(name)?.let { entry(it, true) }

        fun entry(url: URL, preserveMethodBodies: Boolean): ClassNode =
            resourceStream(url).use { stream ->
                object : ClassNode(Opcodes.ASM9) {
                    override fun visitMethod(
                        access: Int,
                        name: String,
                        descriptor: String,
                        signature: String?,
                        exceptions: Array<out String>?,
                    ): CodeMethodNode = CodeMethodNode(access, name, descriptor, signature, exceptions).also(methods::add)
                }.also { node -> ClassReader(stream).accept(node, if (preserveMethodBodies) 0 else ClassReader.SKIP_CODE) }
            }

        data class Header(
            val superName: String?,
        )

        fun header(name: String): Header? {
            if (name in headers) return headers[name]
            val header = loader.getResource(name)?.let { url ->
                resourceStream(url).use { Header(ClassReader(it).superName) }
            }
            headers[name] = header
            return header
        }

        override fun close() {
            try {
                jars.values.forEach { it.close() }
            } finally {
                loader.close()
            }
        }
    }
}
