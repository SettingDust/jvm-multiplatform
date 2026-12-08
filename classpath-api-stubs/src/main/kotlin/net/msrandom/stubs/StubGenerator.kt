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
        cacheDirectory: Path? = null,
    ): List<ArtifactSpec> {
        val cache = cacheDirectory?.let(::ClassResultCache)
        val headerCache = cacheDirectory?.resolve("headers")?.let(::ClassResultCache)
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
                        fun intersect() = createIntersection(loaders.mapIndexed { index, loader ->
                            loader to loader.entry(resources[index]!!, preserveMethodBodies)
                        }, preserveMethodBodies)
                        val bytes = if (cache == null) intersect() else {
                            val fingerprints = java.io.ByteArrayOutputStream()
                            val headers = loaders.mapIndexed { index, loader ->
                                val url = resources[index]!!
                                val hash = loader.fingerprint(url)
                                fingerprints.write(hash)
                                val parent = requireNotNull(headerCache).getOrCompute(byteArrayOf(), hash) {
                                    loader.resourceStream(url).use { ClassReader(it).superName.orEmpty().toByteArray() }
                                }
                                ClassNode().apply { superName = parent.toString(Charsets.UTF_8).ifEmpty { null } }
                            }
                            val parent = CommonSuperClassFinder.findCommonSuper(headers, loaders)
                            cache.getOrCompute("$preserveMethodBodies/$parent".toByteArray(), fingerprints.toByteArray(), ::intersect)
                        }
                        target.parent?.createDirectories()
                        target.writeBytes(bytes)
                    }
                }
            }

            cache?.let { org.gradle.api.logging.Logging.getLogger(StubGenerator::class.java).lifecycle("Stub class cache hits {}", it.summary()) }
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

        private val rawArchives = mutableMapOf<File, RawJarHashes>()

        fun fingerprint(url: URL): ByteArray {
            val connection = url.openConnection().apply { useCaches = false }
            if (connection is JarURLConnection && connection.jarFileURL.protocol == "file") {
                val file = File(connection.jarFileURL.toURI())
                return rawArchives.getOrPut(file) { RawJarHashes(file.toPath()) }.fingerprint(connection.entryName)
            }
            val hash = com.dynatrace.hash4j.hashing.Hashing.xxh3_128().hashStream()
            connection.getInputStream().use { stream ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var count = stream.read(buffer)
                while (count >= 0) {
                    hash.putBytes(buffer, 0, count)
                    count = stream.read(buffer)
                }
            }
            return hash.get().toByteArray()
        }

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
                rawArchives.values.forEach { it.close() }
                jars.values.forEach { it.close() }
            } finally {
                loader.close()
            }
        }
    }
}
