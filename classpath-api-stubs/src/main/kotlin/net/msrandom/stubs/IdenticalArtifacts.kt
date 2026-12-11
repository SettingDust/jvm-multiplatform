package net.msrandom.stubs

import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.jar.Attributes
import java.util.jar.JarFile

/** Select original files from the first classpath; coordinates are not proof of identity. */
internal fun reusableArtifacts(
    classpaths: List<List<StubGenerator.ArtifactSpec>>,
    excludes: List<String>,
): List<File> {
    if (classpaths.isEmpty()) return emptyList()
    val sharedSizes = classpaths.map { classpath ->
        classpath.filter { it.file.isFile && !it.isExcluded(excludes) }.mapTo(mutableSetOf()) { it.file.length() }
    }.reduce { left, right -> left.apply { retainAll(right) } }
    if (sharedSizes.isEmpty()) return emptyList()
    val indexes = mutableMapOf<File, ArchiveIndex>()
    val directories = mutableMapOf<File, List<String>>()
    val hashes = mutableMapOf<File, String>()
    val parent = ClassLoader.getSystemClassLoader() // The parent used by ClasspathLoader.
    val candidates = classpaths.map { classpath ->
        val seen = mutableSetOf<String>()
        val visible = linkedSetOf<File>()
        for (artifact in classpath) {
            val file = artifact.file
            // A producer may not have run during IDE sync. Its unknown classes can shadow
            // any later archive, but cannot change ownership of earlier classes.
            if (file.isDirectory) {
                seen += directories.getOrPut(file) { directoryClassEntries(file) }
                continue
            }
            if (!file.isFile) break
            val index = indexes.getOrPut(file) { ArchiveIndex.read(file) }
            // URLClassLoader can insert undeclared archives after this point.
            if (index.expandsClasspath) break
            if (!artifact.isExcluded(excludes) && file.length() in sharedSizes &&
                !index.versioned && index.classes.none(seen::contains)
            ) {
                visible += file
            }
            seen += index.classes
        }
        visible
    }

    fun digest(file: File) = hashes.getOrPut(file) {
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(file.inputStream(), digest).use { it.transferTo(OutputStream.nullOutputStream()) }
        Base64.getEncoder().encodeToString(digest.digest())
    }
    fun matches(file: File, sameSize: List<File>): Boolean =
        file in sameSize || sameSize.any { Files.isSameFile(file.toPath(), it.toPath()) } ||
            sameSize.any { digest(file) == digest(it) }

    val otherSides = candidates.drop(1).map { it.groupBy(File::length) }
    val selected = mutableListOf<File>()
    val resourceOnly = mutableMapOf<Long, MutableList<File>>()
    for (file in candidates.first()) {
        val size = file.length()
        val alternatives = otherSides.map { it[size] ?: emptyList() }
        if (alternatives.any { it.isEmpty() } || alternatives.any { !matches(file, it) }) continue
        val classes = indexes.getValue(file).classes
        if (classes.any { parent.getResource(it) != null }) continue
        // Nonempty duplicates were already rejected by first-side class shadowing.
        if (classes.isEmpty()) {
            val sameSize = resourceOnly.getOrPut(size) { mutableListOf() }
            if (matches(file, sameSize)) continue
            sameSize += file
        }
        selected += file
    }
    return selected
}

private data class ArchiveIndex(
    val classes: Set<String>,
    val versioned: Boolean,
    val expandsClasspath: Boolean,
) {
    companion object {
        fun read(file: File): ArchiveIndex = JarFile(file).use { jar ->
            val classes = mutableSetOf<String>()
            var versioned = jar.isMultiRelease
            for (entry in jar.entries()) {
                val name = entry.name
                if (!name.endsWith(".class")) continue
                classes += name
                if (name.startsWith("META-INF/versions/")) {
                    versioned = true
                    // Reserve the logical name too, independent of the target JVM version.
                    classes += name.removePrefix("META-INF/versions/").substringAfter('/')
                }
            }
            val expandsClasspath = jar.manifest?.mainAttributes?.getValue(Attributes.Name.CLASS_PATH) != null ||
                jar.getJarEntry("META-INF/INDEX.LIST") != null
            ArchiveIndex(classes, versioned, expandsClasspath)
        }
    }
}
