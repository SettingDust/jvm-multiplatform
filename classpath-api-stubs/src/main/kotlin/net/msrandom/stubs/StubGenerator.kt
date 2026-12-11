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
import java.nio.file.FileVisitOption
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile
import java.util.jar.Manifest
import kotlin.io.path.createDirectories
import kotlin.io.path.createDirectory
import kotlin.io.path.deleteIfExists
import kotlin.io.path.outputStream
import kotlin.io.path.writeBytes

internal fun directoryClassEntries(directory: File): List<String> {
    val root = directory.toPath()
    return Files.walk(root, FileVisitOption.FOLLOW_LINKS).use { paths ->
        paths.iterator().asSequence()
            .filter { it.fileName.toString().endsWith(".class") && Files.isRegularFile(it) }
            .map { root.relativize(it).toFile().invariantSeparatorsPath }
            .sorted().toList()
    }
}

object StubGenerator {
    internal data class ArtifactSpec(
        val file: File,
        val componentId: String?,
        val type: GenerateStubApi.ResolvedArtifact.Type?,
        val moduleId: String?,
        val moduleVersion: String?,
    ) : java.io.Serializable {
        fun isExcluded(excludes: List<String>): Boolean =
            componentId != null && type == GenerateStubApi.ResolvedArtifact.Type.Module && excludes.any(componentId::startsWith)
    }

    private fun createIntersection(
        streams: List<Pair<ClasspathLoader, ClassNode>>,
        preserveMethodBodies: Boolean,
    ): ByteArray {
        val node = intersectClassNodes(streams.map { it.second }, streams.map { it.first }, preserveMethodBodies)
        val writer = ClassWriter(0)
        node.accept(writer)
        return writer.toByteArray()
    }

    internal fun generateStub(
        classpaths: Iterable<List<ArtifactSpec>>,
        extraExcludes: List<String>,
        output: Path,
        preserveMethodBodies: Boolean = false,
    ) = generateStub(classpaths, extraExcludes, output, preserveMethodBodies, emptyList())

    internal fun generateStub(
        classpaths: Iterable<List<ArtifactSpec>>,
        extraExcludes: List<String>,
        output: Path,
        preserveMethodBodies: Boolean,
        reusedFiles: List<File>,
    ) {
        val loaders = mutableListOf<ClasspathLoader>()
        try {
            for (artifacts in classpaths) {
                val (excluded, included) = artifacts.partition { it.isExcluded(extraExcludes) }
                loaders += ClasspathLoader(included.map(ArtifactSpec::file), excluded)
            }

            val first = loaders.first()
            // Keep every archive in the loaders for superclass and member resolution. Only
            // remove class names from emission; later, shadowed jars may list them as well.
            val reusedClasses = reusedFiles.flatMapTo(mutableSetOf()) { file ->
                first.classEntries(file).asIterable()
            }
            val entries = first.intersectionIncluded.asSequence().flatMap(first::classEntries)

            output.deleteIfExists()
            FileSystems.newFileSystem(URI.create("jar:${output.toUri()}"), mapOf("create" to true.toString())).use { fileSystem ->
                val manifestPath = fileSystem.getPath(JarFile.MANIFEST_NAME)
                manifestPath.parent.createDirectory()
                manifestPath.outputStream().use(Manifest()::write)
                for (entry in entries.distinct()) {
                    if (entry in reusedClasses) continue
                    val resources = loaders.map { it.loader.getResource(entry) }
                    if (resources.any { it == null }) continue
                    val target = fileSystem.getPath(entry)
                    if (loaders.size == 1) {
                        target.parent?.createDirectories()
                        first.resourceStream(resources.first()!!).use { stream ->
                            target.outputStream().use { stream.copyTo(it) }
                        }
                    } else {
                        val bytes = createIntersection(loaders.mapIndexed { index, loader ->
                            loader to loader.entry(resources[index]!!, preserveMethodBodies)
                        }, preserveMethodBodies)
                        target.parent?.createDirectories()
                        target.writeBytes(bytes)
                    }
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

        fun classEntries(file: File): Sequence<String> =
            if (file.isDirectory) directoryClassEntries(file).asSequence()
            else jar(file).entries().asSequence().map { it.name }.filter { it.endsWith(".class") }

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
            resourceStream(url).use { parse(ClassReader(it), preserveMethodBodies) }

        fun parse(reader: ClassReader, preserveMethodBodies: Boolean): ClassNode =
                object : ClassNode(Opcodes.ASM9) {
                    override fun visitMethod(
                        access: Int,
                        name: String,
                        descriptor: String,
                        signature: String?,
                        exceptions: Array<out String>?,
                    ): CodeMethodNode = CodeMethodNode(access, name, descriptor, signature, exceptions).also(methods::add)
                }.also { node -> reader.accept(node, if (preserveMethodBodies) 0 else ClassReader.SKIP_CODE) }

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
