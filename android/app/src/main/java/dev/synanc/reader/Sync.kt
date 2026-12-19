package dev.synanc.reader

import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

internal data class Book(val path: String, val size: Long, val sha256: String)
internal data class Manifest(val library: String, val files: List<Book>, val ignored: Set<String>)

internal interface Records {
    fun entries(): Map<String, String>
    fun invalidate(path: String)
    fun record(book: Book)
    fun forget(path: String)
}

internal data class Counts(var downloaded: Int = 0, var adopted: Int = 0, var removed: Int = 0)

private val digestPattern = Regex("[0-9a-f]{64}")

internal fun components(path: String): List<String> {
    val parts = path.split('/')
    require(parts.none { it.isEmpty() || it == "." || it == ".." || '\u0000' in it }) {
        "Invalid relative path: $path"
    }
    return parts
}

internal fun attributes(path: Path): BasicFileAttributes? = try {
    Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
} catch (_: NoSuchFileException) {
    null
}

private fun childPath(parent: Path, name: String): Path {
    val child = parent.resolve(name)
    if (name.any { it.code >= 128 }) {
        val decomposed = Normalizer.normalize(name, Normalizer.Form.NFD)
        if (decomposed != name) {
            val alternate = parent.resolve(decomposed)
            if (attributes(alternate) != null) {
                if (attributes(child) == null) return alternate
                require(Files.isSameFile(child, alternate)) {
                    "Two different files have the same normalized name: $child"
                }
            }
        }
    }
    return child
}

internal fun directory(parent: Path, name: String): Path {
    val child = childPath(parent, name)
    val attrs = attributes(child)
    if (attrs == null) Files.createDirectory(child)
    else require(attrs.isDirectory) { "Expected a directory at $child" }
    return child
}

private fun destination(root: Path, path: String, createParents: Boolean): Path {
    var parent = root
    val parts = components(path)
    for (name in parts.dropLast(1)) {
        if (createParents) {
            parent = directory(parent, name)
        } else {
            parent = childPath(parent, name)
            val attrs = attributes(parent)
            require(attrs == null || attrs.isDirectory) { "Expected a directory at $parent" }
        }
    }
    return childPath(parent, parts.last())
}

private fun validate(manifest: Manifest, stage: Path, key: (String) -> String): Map<String, String> {
    val names = HashMap<String, String>()
    val files = HashMap<String, String>()
    val directories = HashSet<String>()
    val preserved = manifest.ignored.mapTo(HashSet(), key)
    for (book in manifest.files) {
        val parts = components(book.path)
        require(key(parts.first()) != key(stage.fileName.toString())) { "Reserved staging directory" }
        require(book.size >= 0 && digestPattern.matches(book.sha256)) { "Invalid entry for ${book.path}" }
        var prefix = ""
        for (part in parts) {
            prefix = if (prefix.isEmpty()) part else "$prefix/$part"
            val spelling = key(prefix)
            val prior = names.put(spelling, prefix)
            require(prior == null || prior == prefix) { "Paths differ only in case: $prior and $prefix" }
            require(spelling !in preserved) { "Ignored path overlaps $prefix" }
            if (prefix == book.path) {
                require(files.put(spelling, prefix) == null && spelling !in directories) { "Conflicting path: $prefix" }
            } else {
                require(spelling !in files) { "File used as a directory: $prefix" }
                directories.add(spelling)
            }
        }
    }
    return files
}

internal fun hex(bytes: ByteArray): String {
    val digits = "0123456789abcdef"
    return buildString(bytes.size * 2) {
        for (byte in bytes) {
            append(digits[(byte.toInt() and 255) ushr 4])
            append(digits[byte.toInt() and 15])
        }
    }
}

private fun matches(
    input: InputStream,
    output: OutputStream?,
    book: Book,
    buffer: ByteArray,
    checkRunning: () -> Unit,
): Boolean {
    val digest = MessageDigest.getInstance("SHA-256")
    var total = 0L
    while (true) {
        checkRunning()
        val count = input.read(buffer)
        if (count < 0) break
        total += count
        if (total > book.size) return false
        digest.update(buffer, 0, count)
        output?.write(buffer, 0, count)
    }
    return total == book.size && hex(digest.digest()) == book.sha256
}

internal data class Progress(val position: Int, val path: String)

internal class Destination(val root: Path, val stage: Path, val records: Records)

internal fun Destination.synchronize(
    manifest: Manifest,
    verifyAll: Boolean,
    openBlob: (Book) -> InputStream,
    checkRunning: () -> Unit,
    progress: (Progress) -> Unit,
): Counts {
    val upperStage = stage.resolveSibling(stage.fileName.toString().uppercase(Locale.ROOT))
    val foldCase = Files.exists(upperStage, NOFOLLOW_LINKS) && Files.isSameFile(upperStage, stage)
    fun key(path: String) = if (foldCase) path.uppercase(Locale.ROOT).lowercase(Locale.ROOT) else path
    val desired = validate(manifest, stage, ::key)
    val previous = records.entries().toMutableMap()
    val counts = Counts()
    val buffer = ByteArray(128 * 1024)
    val partial = stage.resolve("partial")
    Files.deleteIfExists(partial)
    for ((index, book) in manifest.files.withIndex()) {
        checkRunning()
        val old = previous.remove(book.path)
        if (!verifyAll && old == book.sha256) continue
        progress(Progress(index + 1, book.path))
        val target = destination(root, book.path, true)
        val attrs = attributes(target)
        if (attrs != null) {
            require(attrs.isRegularFile) { "Expected a regular file at $target" }
            if (attrs.size() == book.size && Files.newInputStream(target, NOFOLLOW_LINKS).use {
                    matches(it, null, book, buffer, checkRunning)
                }) {
                if (old != book.sha256) {
                    records.record(book)
                    counts.adopted++
                }
                continue
            }
        }
        try {
            val verified = openBlob(book).use { input ->
                Files.newOutputStream(partial, CREATE_NEW, WRITE).use { output ->
                    matches(input, output, book, buffer, checkRunning)
                }
            }
            check(verified) { "Downloaded content did not match ${book.path}. Run sync again." }
            checkRunning()
            // A crash after the rename must not leave the old digest trusted.
            if (old != null) records.invalidate(book.path)
            Files.move(partial, target, ATOMIC_MOVE, REPLACE_EXISTING)
            records.record(book)
            counts.downloaded++
        } finally {
            Files.deleteIfExists(partial)
        }
    }
    for (path in previous.keys) {
        checkRunning()
        if (path !in manifest.ignored) {
            val target = destination(root, path, false)
            val attrs = attributes(target)
            if (attrs != null) {
                require(attrs.isRegularFile) { "Managed path is no longer a file: $target" }
                val renamed = desired[key(path)]
                if (renamed == null || !Files.isSameFile(target, destination(root, renamed, false))) {
                    records.invalidate(path)
                    Files.delete(target)
                    counts.removed++
                }
            }
        }
        records.forget(path)
    }
    return counts
}
