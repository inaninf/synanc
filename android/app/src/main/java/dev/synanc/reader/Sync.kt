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
internal data class PendingMove(val from: String, val book: Book)

internal interface Records {
    var pendingMove: PendingMove?
    // An empty digest keeps the path managed but forces verification before reuse.
    fun entries(): Map<String, String>
    fun invalidate(path: String)
    fun restoreInvalidated(book: Book)
    fun record(book: Book)
    fun forget(path: String)
}

internal data class Counts(
    var downloaded: Int = 0,
    var adopted: Int = 0,
    var removed: Int = 0,
    var moved: Int = 0,
)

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

internal data class Progress(val position: Int, val path: String, val totalMoves: Int = 0)

internal class Destination(val root: Path, val stage: Path, val records: Records)

private fun Destination.recoverMove(verified: (Path, Book) -> Boolean): Book? {
    val move = records.pendingMove ?: return null
    val source = destination(root, move.from, false)
    var recovered: Book? = null
    if (verified(source, move.book)) {
        // After forget(), even an identical copy at the old name belongs to the reader.
        records.restoreInvalidated(move.book.copy(path = move.from))
    } else {
        // A reader app may have reused the old name after the move.
        val target = destination(root, move.book.path, false)
        if (verified(target, move.book)) {
            records.record(move.book)
            recovered = move.book
        }
        records.forget(move.from)
    }
    records.pendingMove = null
    return recovered
}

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
    val counts = Counts()
    val buffer = ByteArray(128 * 1024)
    fun verified(path: Path, book: Book, attrs: BasicFileAttributes? = attributes(path)): Boolean {
        if (attrs == null) return false
        require(attrs.isRegularFile) { "Expected a regular file at $path" }
        return attrs.size() == book.size && Files.newInputStream(path, NOFOLLOW_LINKS).use {
            matches(it, null, book, buffer, checkRunning)
        }
    }

    checkRunning()
    val recovered = recoverMove { path, book -> verified(path, book) }
    if (recovered != null && recovered in manifest.files) counts.adopted++
    val previous = records.entries().toMutableMap()
    val ignored = manifest.ignored.mapTo(HashSet(), ::key)
    val retired = HashMap<String, ArrayDeque<String>>()
    for ((path, digest) in previous) {
        val name = key(path)
        if (name !in desired && name !in ignored && digest.isNotEmpty()) {
            retired.getOrPut(digest) { ArrayDeque() }.add(path)
        }
    }
    fun takeMoveSource(book: Book): String? {
        val candidates = retired[book.sha256] ?: return null
        while (candidates.isNotEmpty()) {
            checkRunning()
            val from = candidates.removeFirst()
            if (verified(destination(root, from, createParents = false), book)) return from
        }
        return null
    }

    val moves = mutableListOf<PendingMove>()
    val partial = stage.resolve("partial")
    Files.deleteIfExists(partial)
    for ((index, book) in manifest.files.withIndex()) {
        checkRunning()
        val indexedDigest = previous.remove(book.path)
        val indexMatches = indexedDigest == book.sha256
        if (!verifyAll && indexMatches) continue
        progress(Progress(index + 1, book.path))
        val target = destination(root, book.path, true)
        val attrs = attributes(target)
        if (verified(target, book, attrs)) {
            if (!indexMatches) {
                records.record(book)
                counts.adopted++
            }
            continue
        }
        if (indexMatches) {
            // Remember the mismatch even if the download fails and the next sync skips rechecking.
            records.invalidate(book.path)
        } else if (indexedDigest == null && attrs == null) {
            val from = takeMoveSource(book)
            if (from != null) {
                moves.add(PendingMove(from, book))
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
            if (indexedDigest != null && !indexMatches) records.invalidate(book.path)
            Files.move(partial, target, ATOMIC_MOVE, REPLACE_EXISTING)
            records.record(book)
            counts.downloaded++
        } finally {
            Files.deleteIfExists(partial)
        }
    }
    // Keep every old path in place until all downloads have succeeded.
    for ((index, move) in moves.withIndex()) {
        checkRunning()
        progress(Progress(index + 1, move.book.path, moves.size))
        val source = destination(root, move.from, false)
        val target = destination(root, move.book.path, false)
        check(attributes(target) == null) { "Reader file appeared at $target. Run sync again." }
        // Other downloads may have taken minutes. An edit can preserve size and timestamp.
        check(verified(source, move.book)) { "Reader file changed at $source. Run sync again." }
        checkRunning()
        records.pendingMove = move
        records.invalidate(move.from)
        Files.move(source, target)
        records.record(move.book)
        records.forget(move.from)
        records.pendingMove = null
        previous.remove(move.from)
        counts.moved++
    }
    for (path in previous.keys) {
        checkRunning()
        if (key(path) !in ignored) {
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
