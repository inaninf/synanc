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
import java.util.UUID

internal data class Book(val path: String, val size: Long, val sha256: String)
internal data class Manifest(val library: String, val files: List<Book>, val ignored: Set<String>)

internal sealed interface PendingChange
internal data class PendingMove(val from: String, val book: Book, val direct: Boolean = false) : PendingChange
internal data class PendingAddition(val book: Book) : PendingChange
internal data class PendingRemoval(val path: String) : PendingChange

internal interface Records {
    // One outstanding filesystem change per destination. Clear it before starting another.
    var pending: PendingChange?
    // Commit related index writes together. Keep filesystem work outside this transaction.
    fun transaction(update: () -> Unit)
    // An empty digest keeps the path managed but forces verification before reuse.
    fun entries(): Map<String, String>
    fun invalidate(path: String) // Only an existing row can be invalidated or restored.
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

internal fun ensureDirectory(parent: Path, name: String): Path {
    val child = childPath(parent, name)
    val attrs = attributes(child)
    if (attrs == null) Files.createDirectory(child)
    else require(attrs.isDirectory) { "Expected a directory at $child" }
    return child
}

private fun Destination.resolveBook(path: String, createParents: Boolean = false): Path {
    var parent = root
    val parts = components(path)
    for (name in parts.dropLast(1)) {
        if (createParents) {
            parent = ensureDirectory(parent, name)
        } else {
            parent = childPath(parent, name)
            val attrs = attributes(parent)
            require(attrs == null || attrs.isDirectory) { "Expected a directory at $parent" }
        }
    }
    return childPath(parent, parts.last())
}

private class ManifestPaths(
    val files: Map<String, String>,
    val directories: Set<String>,
    val ignored: Set<String>,
    val key: (String) -> String,
) {
    fun fileAbove(name: String): String? {
        var slash = name.indexOf('/')
        while (slash >= 0) {
            files[name.substring(0, slash)]?.let { return it }
            slash = name.indexOf('/', slash + 1)
        }
        return null
    }
}

private fun validatePaths(manifest: Manifest, stage: Path, key: (String) -> String): ManifestPaths {
    val names = HashMap<String, String>()
    val files = HashMap<String, String>()
    val directories = HashSet<String>()
    val ignored = manifest.ignored.mapTo(HashSet(), key)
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
            if (prefix == book.path) {
                // Ignored names refer to former files. A visible directory can reuse a name.
                require(spelling !in ignored) { "Ignored path overlaps $prefix" }
                require(files.put(spelling, prefix) == null && spelling !in directories) { "Conflicting path: $prefix" }
            } else {
                require(spelling !in files) { "File used as a directory: $prefix" }
                directories.add(spelling)
            }
        }
    }
    return ManifestPaths(files, directories, ignored, key)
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

private fun verifyContents(
    input: InputStream,
    book: Book,
    buffer: ByteArray,
    checkRunning: () -> Unit,
    copyTo: OutputStream? = null,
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
        copyTo?.write(buffer, 0, count)
    }
    return total == book.size && hex(digest.digest()) == book.sha256
}

internal data class Progress(val position: Int, val path: String, val totalMoves: Int = 0)

internal class Destination(val root: Path, val stage: Path, val records: Records) {
    val partial: Path = stage.resolve("partial")
    val moving: Path = stage.resolve("moving")
    val retired: Path = stage.resolve("retired")
}

private fun requireVacant(target: Path) {
    check(attributes(target) == null) { "Move the conflicting file at $target aside and run sync again." }
}

// Keep the intent while a requested target holds someone else's file. Otherwise
// the next sync could mistake the conflict for an ordinary first-sync copy.
private fun Destination.requireVacantIfRequested(path: String, paths: ManifestPaths) {
    val requested = paths.files[paths.key(path)] ?: return
    requireVacant(resolveBook(requested))
}

// Forget the old name while our copy is still in staging. A crash can then
// never leave a published move indistinguishable from a move that hasn't begun.
private fun Destination.publishMove(move: PendingMove, target: Path) {
    requireVacant(target)
    records.forget(move.from)
    Files.move(moving, target)
    records.record(move.book)
}

private fun Destination.recover(paths: ManifestPaths, verified: (Path, Book) -> Boolean): Book? {
    val change = records.pending ?: return null
    when (change) {
        is PendingRemoval -> recoverRemoval(change.path, paths, verified)
        is PendingAddition -> {
            // Until the atomic rename consumes the partial file, the target isn't ours.
            if (attributes(partial) == null) return reconcilePublished(change.book, paths, verified)
        }
        is PendingMove -> return recoverMove(change, paths, verified)
    }
    records.pending = null
    return null
}

// An ancestor can already be a file in the new layout. Check it before
// trying to open an obsolete child, even when the old operation is pending.
private fun Destination.recoveryPath(path: String, paths: ManifestPaths): Path? =
    if (layoutChanged(path, paths.key(path), paths)) null else resolveBook(path)

private fun Destination.recoverRemoval(
    name: String,
    paths: ManifestPaths,
    verified: (Path, Book) -> Boolean,
) {
    val staged = attributes(retired) != null
    val digest = if (staged) null else records.entries()[name]
    if (!digest.isNullOrEmpty()) {
        val path = recoveryPath(name, paths) ?: return records.forget(name)
        val attrs = attributes(path)
        if (attrs?.isRegularFile == true && verified(path, Book(name, attrs.size(), digest))) return
    }
    requireVacantIfRequested(name, paths)
    if (staged) finishRemoval(name) else records.forget(name)
}

private fun Destination.reconcilePublished(
    book: Book,
    paths: ManifestPaths,
    verified: (Path, Book) -> Boolean,
    source: String? = null,
): Book? {
    val target = recoveryPath(book.path, paths)
    val matches = target != null && verified(target, book)
    if (!matches) requireVacantIfRequested(book.path, paths)
    records.transaction {
        if (source != null) records.forget(source)
        if (matches) records.record(book) else records.forget(book.path)
        records.pending = null
    }
    return book.takeIf { matches }
}

private fun Destination.redirectStagedMove(move: PendingMove, paths: ManifestPaths): PendingMove {
    val path = move.book.path
    val name = paths.key(path)
    if (!layoutChanged(path, name, paths) && name !in paths.ignored) return move

    // The obsolete target is ignored or blocks the new layout. Use a
    // private name so the normal planner can reuse it or retire it after all
    // downloads succeed. Journal that name before moving the only copy.
    val held = move.book.copy(path = "${stage.fileName}/held-${UUID.randomUUID()}")
    val redirected = move.copy(book = held)
    records.transaction {
        records.pending = null
        records.pending = redirected
    }
    return redirected
}

private fun Destination.recoverMove(
    move: PendingMove,
    paths: ManifestPaths,
    verified: (Path, Book) -> Boolean,
): Book? {
    val entries = records.entries()
    val staged = !move.direct && attributes(moving) != null
    // Old direct moves recorded the target before forgetting the source.
    // New moves forget the source while the book is still in staging.
    val published = if (move.direct) move.book.path in entries else !staged && move.from !in entries
    if (staged || published) requireVacantIfRequested(move.from, paths)
    if (published) return reconcilePublished(move.book, paths, verified, move.from)
    if (staged) {
        check(verified(moving, move.book)) { "Staged book changed at $moving" }
        val current = redirectStagedMove(move, paths)
        publishMove(current, resolveBook(current.book.path, createParents = true))
        records.pending = null
        return current.book
    }

    requireVacantIfRequested(move.book.path, paths)
    val ambiguous = if (move.direct) {
        val target = recoveryPath(move.book.path, paths)
        target == null || attributes(target) != null
    } else false
    val source = recoveryPath(move.from, paths)
    val intact = !ambiguous && move.from in entries && source != null && verified(source, move.book)
    if (!intact) requireVacantIfRequested(move.from, paths)
    // Forgetting an unverified source without clearing the intent would make a
    // second recovery mistake an abandoned move for a published one.
    records.transaction {
        if (intact) records.restoreInvalidated(move.book.copy(path = move.from))
        else records.forget(move.from)
        records.pending = null
    }
    return null
}

private fun Destination.finishRemoval(path: String) {
    records.forget(path)
    Files.delete(retired)
}

// Once the user has moved a conflicting file or directory aside, the old file
// cannot still be there. Forget its row before indexing anything in the new layout.
private fun Destination.layoutChanged(path: String, name: String, paths: ManifestPaths): Boolean {
    if (name in paths.directories) {
        val directory = resolveBook(path)
        val attrs = attributes(directory)
        require(attrs == null || attrs.isDirectory) { "Expected a directory at $directory" }
    } else {
        val file = resolveBook(paths.fileAbove(name) ?: return false)
        val attrs = attributes(file)
        require(attrs == null || attrs.isRegularFile) { "Expected a regular file at $file" }
    }
    return true
}

private fun Destination.deleteRetiredCopy(path: String, newSpelling: String?): Boolean {
    val target = resolveBook(path)
    val attrs = attributes(target) ?: return false
    require(attrs.isRegularFile) { "Managed path is no longer a file: $target" }
    // A case-only rename may still refer to the same file on this volume.
    if (newSpelling != null && Files.isSameFile(target, resolveBook(newSpelling))) return false

    check(attributes(retired) == null) { "Unexpected file in staging: $retired" }
    records.pending = PendingRemoval(path)
    Files.move(target, retired, ATOMIC_MOVE)
    finishRemoval(path)
    records.pending = null
    return true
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
    val paths = validatePaths(manifest, stage, ::key)
    val counts = Counts()
    val buffer = ByteArray(128 * 1024)
    fun verified(path: Path, book: Book, attrs: BasicFileAttributes? = attributes(path)): Boolean {
        if (attrs == null) return false
        require(attrs.isRegularFile) { "Expected a regular file at $path" }
        return attrs.size() == book.size && Files.newInputStream(path, NOFOLLOW_LINKS).use {
            verifyContents(it, book, buffer, checkRunning)
        }
    }

    checkRunning()
    val recovered = recover(paths) { path, book ->
        val attrs = attributes(path)
        attrs?.isRegularFile == true && verified(path, book, attrs)
    }
    if (recovered != null && recovered in manifest.files) counts.adopted++
    val unmatched = records.entries().toMutableMap()
    val moveSources = HashMap<String, ArrayDeque<String>>()
    val entries = unmatched.iterator()
    for ((path, digest) in entries) {
        val name = key(path)
        if (name in paths.files) continue
        checkRunning()
        if (layoutChanged(path, name, paths)) {
            records.forget(path)
            entries.remove()
        } else if (name !in paths.ignored && digest.isNotEmpty()) {
            moveSources.getOrPut(digest) { ArrayDeque() }.add(path)
        }
    }
    fun takeMoveSource(book: Book): String? {
        val candidates = moveSources[book.sha256] ?: return null
        while (candidates.isNotEmpty()) {
            checkRunning()
            val from = candidates.removeFirst()
            if (verified(resolveBook(from), book)) return from
        }
        return null
    }

    val moves = mutableListOf<PendingMove>()
    Files.deleteIfExists(partial)
    for ((index, book) in manifest.files.withIndex()) {
        checkRunning()
        val indexedDigest = unmatched.remove(book.path)
        val indexMatches = indexedDigest == book.sha256
        if (!verifyAll && indexMatches) continue
        progress(Progress(index + 1, book.path))
        val target = resolveBook(book.path, createParents = true)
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
            val downloadMatches = openBlob(book).use { input ->
                Files.newOutputStream(partial, CREATE_NEW, WRITE).use { output ->
                    verifyContents(input, book, buffer, checkRunning, copyTo = output)
                }
            }
            check(downloadMatches) { "Downloaded content did not match ${book.path}. Run sync again." }
            checkRunning()
        } catch (e: Exception) {
            Files.deleteIfExists(partial)
            throw e
        }
        // From here on, a surviving partial file is evidence that publication never happened.
        if (indexedDigest == null) records.pending = PendingAddition(book)
        else if (!indexMatches) records.invalidate(book.path)
        Files.move(partial, target, ATOMIC_MOVE, REPLACE_EXISTING)
        records.record(book)
        if (indexedDigest == null) records.pending = null
        counts.downloaded++
    }
    // Keep every old path in place until all downloads have succeeded.
    for ((index, move) in moves.withIndex()) {
        checkRunning()
        progress(Progress(index + 1, move.book.path, moves.size))
        check(attributes(moving) == null) { "Unexpected file in staging: $moving" }
        records.pending = move
        val source = resolveBook(move.from)
        val target = resolveBook(move.book.path)
        requireVacant(target)
        // Other downloads may have taken minutes. An edit can preserve size and timestamp.
        check(verified(source, move.book)) { "Reader file changed at $source. Run sync again." }
        checkRunning()
        records.invalidate(move.from)
        Files.move(source, moving, ATOMIC_MOVE)
        publishMove(move, target)
        records.pending = null
        unmatched.remove(move.from)
        counts.moved++
    }
    for (path in unmatched.keys) {
        checkRunning()
        val name = key(path)
        if (name !in paths.ignored && deleteRetiredCopy(path, newSpelling = paths.files[name])) {
            counts.removed++
        } else {
            records.forget(path)
        }
    }
    return counts
}
