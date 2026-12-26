package dev.synanc.reader

import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.InvalidPathException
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
internal data class Manifest(
    val library: String,
    val files: List<Book>,
    val ignored: Set<String>,
    val serverVersion: String? = null,
)

internal sealed interface PendingChange
internal data class PendingMove(val from: String, val book: Book, val direct: Boolean = false) : PendingChange
internal data class PendingAddition(val book: Book) : PendingChange
internal data class PendingRemoval(val path: String) : PendingChange

// Older indexes saved just one spelling for an entire case-folded group.
internal data class PlannedCreation(val path: String, val legacy: Boolean = false)

internal interface Records {
    // One outstanding filesystem change per destination. Clear it before starting another.
    var pending: PendingChange?
    // Commit related index writes together. Keep filesystem work outside this transaction.
    fun transaction(update: () -> Unit)
    // Protect these names through failed batches. Only a book index entry establishes ownership.
    fun plannedCreations(): Set<PlannedCreation>
    fun planCreations(paths: Collection<String>)
    fun clearCreations()
    // An empty digest keeps the path managed but forces verification before reuse.
    fun entries(): Map<String, String>
    fun invalidate(path: String) // Only an existing row can be invalidated or restored.
    // Merge two names for one file atomically. Neither cached digest is trustworthy.
    fun changeSpelling(from: String, to: String)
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
        if (decomposed != name && decomposed.toByteArray().size <= MAX_NAME_BYTES) {
            val alternate = parent.resolve(decomposed)
            if (alternate.toString().toByteArray().size <= MAX_PATH_BYTES && attributes(alternate) != null) {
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

// An obsolete spelling cannot refer to a book below an ordinary file.
// Keep rejecting symlinks and unreadable paths even when checking aliases.
private fun Destination.bookPath(path: String, createParents: Boolean = false): Path? {
    var parent = root
    val parts = components(path)
    for (name in parts.dropLast(1)) {
        if (createParents) {
            parent = ensureDirectory(parent, name)
        } else {
            parent = childPath(parent, name)
            val attrs = attributes(parent)
            if (attrs?.isRegularFile == true) return null
            require(attrs == null || attrs.isDirectory) { "Expected a directory at $parent" }
        }
    }
    return childPath(parent, parts.last())
}

private fun Destination.resolveBook(path: String, createParents: Boolean = false): Path =
    requireNotNull(bookPath(path, createParents)) { "Expected a directory above ${root.resolve(path)}" }

// On some cards "book." opens "book". Neither a matching digest nor an old
// index entry is enough to move or delete the plain name through that alias.
private fun Destination.ambiguousEnding(path: String): Boolean {
    if (path.last() !in ". " && "./" !in path && " /" !in path) return false
    var parent = root
    for (part in components(path)) {
        val file = childPath(parent, part)
        val attrs = attributes(file) ?: return false
        if (attrs.isSymbolicLink) return true
        val plain = part.trimEnd('.', ' ')
        if (plain.isEmpty()) return true
        if (plain != part) {
            val other = childPath(parent, plain)
            val alias = attributes(other)
            if (alias != null && (alias.isSymbolicLink || Files.isSameFile(file, other))) return true
        }
        if (!attrs.isDirectory) return false
        parent = file
    }
    return false
}

// Some volumes reject even a lookup using the original spelling. Only probe
// this exact name. Errors reading an actual book still abort verification.
private fun Destination.originalCopy(book: Book): Path? {
    return try {
        if (ambiguousEnding(book.path)) return null
        val path = bookPath(book.path) ?: return null
        path.takeIf { attributes(it)?.isRegularFile == true }
    } catch (_: FileSystemException) {
        null
    } catch (_: InvalidPathException) {
        null
    }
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
    timings: SyncTimings?,
    copyTo: OutputStream? = null,
): Boolean {
    val digest = MessageDigest.getInstance("SHA-256")
    var total = 0L
    while (true) {
        checkRunning()
        val count = input.read(buffer)
        if (count < 0) break
        if (timings != null) {
            if (copyTo == null) timings.verifiedBytes += count
            else timings.downloadedBytes += count
        }
        total += count
        if (total > book.size) return false
        digest.update(buffer, 0, count)
        copyTo?.write(buffer, 0, count)
    }
    return total == book.size && hex(digest.digest()) == book.sha256
}

internal enum class SyncPhase { RECOVERY, PATHS, FILES, MOVES, CLEANUP }

// Position is the current item in this pass. Cached files that need no work do not count.
internal data class Progress(
    val phase: SyncPhase,
    val position: Int,
    val total: Int,
    val path: String,
    val size: Long = 0,
    val overallPercent: Int,
)

internal class Destination(
    val root: Path,
    val stage: Path,
    records: Records,
    val timings: SyncTimings? = null,
) {
    val records = if (timings == null) records else TimedRecords(records, timings)
    val partial: Path = stage.resolve("partial")
    val moving: Path = stage.resolve("moving")
    val retired: Path = stage.resolve("retired")
}

private fun conflict(target: Path): Nothing =
    error("Move the conflicting file at $target aside and run sync again.")

private fun requireVacant(target: Path) {
    if (attributes(target) != null) conflict(target)
}

private enum class InstallMode { CREATE, ADOPT_OR_REPLACE, MANAGED }

// The operation journal describes a single rename. The plan covers every
// target, including moves waiting for unrelated downloads to finish.
private class InstallPlan(private val destination: Destination, private val paths: ManifestPaths) {
    private val records = destination.records
    private val creations = records.plannedCreations().groupByTo(HashMap()) { paths.key(it.path) }

    private fun planned(path: String) = creations[paths.key(path)].orEmpty().any { it.path == path }

    private fun remember(path: String) {
        creations.getOrPut(paths.key(path)) { mutableListOf() }.add(PlannedCreation(path))
    }

    fun pathsToCheck(indexed: Set<String>) = paths.books.filter {
        // A translated name may have become occupied since the previous attempt.
        it.path !in indexed && (!planned(it.path) || it.path in paths.originalByLocalPath)
    }

    fun migrationCandidates(indexed: Map<String, String>, verifyAll: Boolean): Map<String, Book> {
        if (paths.originalByLocalPath.isEmpty()) return emptyMap()
        val owned = indexed.keys.mapTo(HashSet(), paths.key)
        return paths.originalByLocalPath.filter { (local, original) ->
            // A recheck or an edition change can discover a missing destination.
            if (!verifyAll && indexed[local] == original.sha256) return@filter false
            val name = paths.key(original.path)
            val reserved = name in owned || name in creations
            name !in paths.ignored && (original.path in indexed || !reserved)
        }
    }

    fun prepare(
        candidates: List<Book>,
        checkRunning: () -> Unit,
        checking: (Int, String) -> Unit,
    ): List<Book> {
        val additions = mutableListOf<String>()
        val existingTranslations = mutableSetOf<String>()
        for ((index, book) in candidates.withIndex()) {
            checkRunning()
            checking(index + 1, book.path)
            if (attributes(destination.resolveBook(book.path)) == null) {
                if (planned(book.path)) continue
                additions.add(book.path)
                remember(book.path)
            } else if (book.path in paths.originalByLocalPath) {
                existingTranslations.add(book.path)
            }
        }
        if (additions.isNotEmpty()) records.planCreations(additions)
        // Detect unrelated reader files at translated names before starting transfers.
        if (existingTranslations.isEmpty()) return paths.books
        val (existing, rest) = paths.books.partition { it.path in existingTranslations }
        return existing + rest
    }

    private fun reserve(path: String) {
        if (planned(path)) return
        records.planCreations(listOf(path))
        remember(path)
    }

    fun reserveVacatedName(path: String) = reserve(path)

    fun relinquish(path: String) = relinquish(listOf(path))

    // Reserve names as we give up ownership. A surviving alias must not
    // claim a file that appears at a released name during a retry.
    fun relinquish(names: Collection<String>) = records.transaction {
        for (path in names) {
            reserve(path)
            records.forget(path)
        }
    }

    fun authorize(path: String, indexedDigest: String?, target: Path, attrs: BasicFileAttributes?): InstallMode {
        if (attrs == null) {
            if (indexedDigest == null) reserve(path) else relinquish(path)
            return InstallMode.CREATE
        }
        // A previous attempt may have installed this book before it stopped.
        if (indexedDigest != null) return InstallMode.MANAGED
        // A folding match alone cannot tell whether this is the reserved location.
        for (plan in creations[paths.key(path)].orEmpty()) {
            if (plan.legacy || plan.path == path) conflict(target)
            val original = destination.bookPath(plan.path) ?: continue
            if (sameRegularFile(original, target)) conflict(target)
        }
        return InstallMode.ADOPT_OR_REPLACE
    }

    // Keep a relinquished name protected through failed batches, even when
    // this manifest does not list it. A later manifest may restore the name.
    fun protectVacatedName(path: String) {
        val key = paths.key(path)
        fun couldBeSameName(name: String): Boolean {
            if (name == path) return true
            val candidate = recoveryPath(name) ?: return true
            if (attributes(candidate) == null) return true
            val original = recoveryPath(path) ?: return false
            return sameRegularFile(original, candidate)
        }
        paths.files[key]?.takeIf(::couldBeSameName)?.let { requested ->
            requireVacant(destination.resolveBook(requested))
            reserve(requested)
        }
        reserve(path)
        for (alias in records.entries().keys) {
            if (alias != path && paths.key(alias) == key && couldBeSameName(alias)) {
                reserve(alias)
                records.forget(alias)
            }
        }
    }

    fun mustRedirect(move: PendingMove): Boolean {
        val path = move.book.path
        val name = paths.key(path)
        // A migration moved the ignored book itself into staging. Finish that
        // rename into a vacant reader name so cleanup can relinquish it there.
        if (name in paths.ignored && readerPath(components(move.from)) == path) return false
        return destination.layoutChanged(path, name, paths) || paths.files[name] != path
    }

    // Check the new layout before trying to traverse an obsolete ancestor.
    fun recoveryPath(path: String): Path? =
        if (destination.layoutChanged(path, paths.key(path), paths)) null else destination.bookPath(path)

    fun finish() {
        if (creations.isNotEmpty()) records.clearCreations()
    }
}

private fun publishCreation(staged: Path, target: Path) {
    requireVacant(target)
    Files.move(staged, target)
}

// Forget the old name while our copy is still in staging. A crash can then
// never leave a published move indistinguishable from a move that hasn't begun.
private fun Destination.publishMove(move: PendingMove, target: Path) {
    records.forget(move.from)
    publishCreation(moving, target)
    records.record(move.book)
}

private fun Destination.recover(plan: InstallPlan, verified: (Path, Book) -> Boolean): Book? {
    val change = records.pending ?: return null
    when (change) {
        is PendingRemoval -> recoverRemoval(change.path, plan, verified)
        is PendingAddition -> {
            // Until publication consumes the partial file, the target isn't ours.
            if (attributes(partial) == null) return reconcilePublished(change.book, plan, verified)
        }
        is PendingMove -> return recoverMove(change, plan, verified)
    }
    records.pending = null
    return null
}

private fun Destination.recoverRemoval(
    name: String,
    plan: InstallPlan,
    verified: (Path, Book) -> Boolean,
) {
    val staged = attributes(retired) != null
    val digest = if (staged) null else records.entries()[name]
    if (!digest.isNullOrEmpty()) {
        val path = plan.recoveryPath(name)
        if (path != null) {
            val attrs = attributes(path)
            if (attrs?.isRegularFile == true && verified(path, Book(name, attrs.size(), digest))) return
        }
    }
    plan.protectVacatedName(name)
    if (staged) finishRemoval(name) else records.forget(name)
}

private fun Destination.reconcilePublished(
    book: Book,
    plan: InstallPlan,
    verified: (Path, Book) -> Boolean,
    source: String? = null,
): Book? {
    val target = plan.recoveryPath(book.path)
    val matches = target != null && verified(target, book)
    if (!matches) plan.protectVacatedName(book.path)
    records.transaction {
        if (source != null) records.forget(source)
        if (matches) records.record(book) else records.forget(book.path)
        records.pending = null
    }
    return book.takeIf { matches }
}

private fun Destination.redirectStagedMove(move: PendingMove): PendingMove {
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
    plan: InstallPlan,
    verified: (Path, Book) -> Boolean,
): Book? {
    val entries = records.entries()
    val staged = !move.direct && attributes(moving) != null
    // Old direct moves recorded the target before forgetting the source.
    // New moves forget the source while the book is still in staging.
    val published = if (move.direct) move.book.path in entries else !staged && move.from !in entries
    if (staged || published) plan.protectVacatedName(move.from)
    if (published) return reconcilePublished(move.book, plan, verified, move.from)
    if (staged) {
        check(verified(moving, move.book)) { "Staged book changed at $moving" }
        val current = if (plan.mustRedirect(move)) redirectStagedMove(move) else move
        publishMove(current, resolveBook(current.book.path, createParents = true))
        records.pending = null
        return current.book
    }

    plan.protectVacatedName(move.book.path)
    val ambiguous = if (move.direct) {
        val target = plan.recoveryPath(move.book.path)
        target == null || attributes(target) != null
    } else false
    val source = plan.recoveryPath(move.from)
    val intact = !ambiguous && move.from in entries && source != null && verified(source, move.book)
    if (!intact) plan.protectVacatedName(move.from)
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

// Check the requested spelling first. If it can take the new shape while the old
// spelling still has the opposite kind, the volume stores the names separately.
private fun Destination.layoutChanged(path: String, name: String, paths: ManifestPaths): Boolean {
    val requestedDirectory = paths.directories[name]
    if (requestedDirectory != null) {
        val directory = resolveBook(requestedDirectory)
        val attrs = attributes(directory)
        require(attrs == null || attrs.isDirectory) { "Expected a directory at $directory" }
        return path == requestedDirectory || bookPath(path)?.let(::attributes)?.isRegularFile != true
    }

    val requestedFile = paths.fileAbove(name) ?: return false
    val file = resolveBook(requestedFile)
    val attrs = attributes(file)
    require(attrs == null || attrs.isRegularFile) { "Expected a regular file at $file" }
    if (path.startsWith("$requestedFile/")) return true
    // Case mapping can change the length of each component.
    val depth = requestedFile.count { it == '/' } + 1
    val oldDirectory = components(path).take(depth).joinToString("/")
    return bookPath(oldDirectory)?.let(::attributes)?.isDirectory != true
}

private fun sameRegularFile(a: Path, b: Path): Boolean =
    attributes(a)?.isRegularFile == true && attributes(b)?.isRegularFile == true && Files.isSameFile(a, b)

// Older interrupted syncs can leave two rows for the same physical file.
// Consolidate those even if the laptop has since retired both spellings.
private fun Destination.reconcileSpellings(
    indexed: MutableMap<String, String>,
    paths: ManifestPaths,
    plan: InstallPlan,
    checkRunning: () -> Unit,
) {
    val originalNames = paths.originalByLocalPath.values.associate { paths.key(it.path) to it.path }
    for ((key, spellings) in indexed.keys.groupBy(paths.key)) {
        val requested = paths.files[key] ?: originalNames[key]
        if (spellings.size == 1 && (requested == null || requested == spellings.single())) continue
        checkRunning()

        // A folded key can cover several physical files. Prefer the requested
        // spelling for its file and keep one name for each other file.
        val names = mutableMapOf<String, Path>()
        val missing = mutableListOf<String>()
        if (requested != null) names[requested] = resolveBook(requested)
        for (path in spellings) {
            if (layoutChanged(path, key, paths)) {
                missing.add(path)
                continue
            }
            val old = names[path] ?: bookPath(path)
            if (old == null || attributes(old) == null) {
                missing.add(path)
                continue
            }
            if (path == requested) continue
            val match = names.entries.firstOrNull { sameRegularFile(old, it.value) }
            if (match == null) {
                names[path] = old
            } else {
                records.changeSpelling(path, match.key)
                indexed.remove(path)
                indexed[match.key] = ""
            }
        }
        if (missing.isNotEmpty()) {
            plan.relinquish(missing)
            for (path in missing) indexed.remove(path)
        }
    }
}

private fun Destination.retireCopy(
    path: String,
    newSpelling: String?,
    plan: InstallPlan,
    matchesIndex: (Path, BasicFileAttributes) -> Boolean,
): Boolean {
    val target = resolveBook(path)
    val attrs = attributes(target)
    if (attrs == null) {
        plan.relinquish(path)
        return false
    }
    require(attrs.isRegularFile) { "Managed path is no longer a file: $target" }
    // A case-only rename may still refer to the same file on this volume.
    if (newSpelling != null && Files.isSameFile(target, resolveBook(newSpelling))) {
        records.forget(path)
        return false
    }
    // An interrupted upgrade may never have reached this original. The
    // current snapshot alone cannot tell us whether the reader edited it.
    if (readerPath(components(path)) != path && !matchesIndex(target, attrs)) {
        plan.relinquish(path)
        return false
    }

    check(attributes(retired) == null) { "Unexpected file in staging: $retired" }
    records.pending = PendingRemoval(path)
    Files.move(target, retired, ATOMIC_MOVE)
    plan.reserveVacatedName(path)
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
): Counts = timings.measure(Step.FILES) {
    val upperStage = stage.resolveSibling(stage.fileName.toString().uppercase(Locale.ROOT))
    val foldCase = Files.exists(upperStage, NOFOLLOW_LINKS) && Files.isSameFile(upperStage, stage)
    fun key(path: String) = if (foldCase) path.uppercase(Locale.ROOT).lowercase(Locale.ROOT) else path
    val paths = validatePaths(manifest, stage, ::key)
    val counts = Counts()
    val buffer = ByteArray(128 * 1024)
    fun verified(path: Path, book: Book, attrs: BasicFileAttributes? = attributes(path)): Boolean {
        if (attrs == null) return false
        require(attrs.isRegularFile) { "Expected a regular file at $path" }
        return attrs.size() == book.size && timings.measure(Step.VERIFY) {
            Files.newInputStream(path, NOFOLLOW_LINKS).use {
                verifyContents(it, book, buffer, checkRunning, timings)
            }
        }
    }

    checkRunning()
    val plan = InstallPlan(this, paths)
    val recovered = recover(plan) { path, book ->
        val attrs = attributes(path)
        if (attrs?.isRegularFile != true) return@recover false
        // The journal covers at most one file. Its outcome determines the remaining work.
        progress(Progress(SyncPhase.RECOVERY, 1, 1, book.path, book.size, overallPercent = 0))
        verified(path, book, attrs)
    }
    if (recovered != null && recovered in paths.books) counts.adopted++
    val unmatched = records.entries().toMutableMap()
    if (foldCase) reconcileSpellings(unmatched, paths, plan, checkRunning)
    // An old spelling is only a candidate for its own translation. A differing
    // copy stays on the reader even if an older version had indexed it.
    val preserve = paths.originalByLocalPath.values.mapTo(paths.ignored.toMutableSet()) { key(it.path) }
    val moveSources = HashMap<String, ArrayDeque<String>>()
    val entries = unmatched.iterator()
    for ((path, digest) in entries) {
        val name = key(path)
        if (name in paths.files) continue
        checkRunning()
        if (ambiguousEnding(path) || layoutChanged(path, name, paths)) {
            plan.relinquish(path)
            entries.remove()
        } else if (name !in preserve && digest.isNotEmpty()) {
            moveSources.getOrPut(digest) { ArrayDeque() }.add(path)
        }
    }
    val missingSources = HashSet<String>()
    fun takeMoveSource(book: Book): String? {
        val candidates = moveSources[book.sha256] ?: return null
        while (candidates.isNotEmpty()) {
            checkRunning()
            val from = candidates.removeFirst()
            val source = resolveBook(from)
            val attrs = attributes(source)
            if (attrs == null) {
                plan.relinquish(from)
                missingSources.add(from)
                continue
            }
            if (verified(source, book, attrs)) return from
            records.invalidate(from)
        }
        return null
    }

    // Each old path outside the manifest will be handled once, either by a move or by
    // cleanup. Discovering which during verification leaves the overall total unchanged.
    val checks = plan.pathsToCheck(unmatched.keys)
    val migrationCandidates = plan.migrationCandidates(unmatched, verifyAll)
    val unindexed = migrationCandidates.values.count { it.path !in unmatched }
    val filesToSync = paths.books.count { verifyAll || unmatched[it.path] != it.sha256 }
    val oldPaths = unmatched.size - paths.books.count { it.path in unmatched }
    val totalWork = checks.size.toLong() + filesToSync + oldPaths + unindexed
    var started = 0L
    fun begin(phase: SyncPhase, position: Int, total: Int, path: String, size: Long = 0) {
        // Only preceding items are complete. A read followed by a download is still one item.
        val percent = (started * 100 / totalWork).toInt()
        progress(Progress(phase, position, total, path, size, percent))
        started++
    }
    val books = plan.prepare(checks, checkRunning) { position, path ->
        begin(SyncPhase.PATHS, position, checks.size, path)
    }
    Files.deleteIfExists(partial)
    val moves = mutableListOf<PendingMove>()
    var position = 0
    for (book in books) {
        checkRunning()
        val indexedDigest = unmatched.remove(book.path)
        val indexMatches = indexedDigest == book.sha256
        if (!verifyAll && indexMatches) continue
        position++
        begin(SyncPhase.FILES, position, filesToSync, book.path, book.size)
        val target = resolveBook(book.path, createParents = true)
        val attrs = attributes(target)
        val mode = plan.authorize(book.path, indexedDigest, target, attrs)
        val original = paths.originalByLocalPath[book.path]
        val matches = verified(target, book, attrs)
        if (!matches && original != null && mode == InstallMode.ADOPT_OR_REPLACE) conflict(target)
        val candidate = migrationCandidates[book.path]
        if (candidate != null) {
            val source = if (mode == InstallMode.CREATE) originalCopy(candidate) else null
            if (source != null && verified(source, candidate)) {
                moves.add(PendingMove(candidate.path, book))
                continue
            }
            // Relinquish an unused legacy spelling before any download can
            // interrupt us. The next manifest may no longer mention it.
            if (unmatched.remove(candidate.path) != null) plan.relinquish(candidate.path)
            started++
        }
        if (matches) {
            if (!indexMatches) {
                records.record(book)
                counts.adopted++
            }
            continue
        }
        // A failed recheck must survive a download error even if the laptop
        // later reverts to the edition still in the index.
        val invalidateBeforeDownload = mode == InstallMode.MANAGED && verifyAll
        if (invalidateBeforeDownload) {
            records.invalidate(book.path)
        } else if (mode == InstallMode.CREATE) {
            val from = takeMoveSource(book)
            if (from != null) {
                moves.add(PendingMove(from, book))
                continue
            }
        }
        try {
            val downloadMatches = timings.measure(Step.DOWNLOAD) {
                openBlob(original ?: book).use { input ->
                    Files.newOutputStream(partial, CREATE_NEW, WRITE).use { output ->
                        verifyContents(input, book, buffer, checkRunning, timings, copyTo = output)
                    }
                }
            }
            check(downloadMatches) { "Downloaded content did not match ${book.path}. Run sync again." }
            checkRunning()
        } catch (e: Exception) {
            Files.deleteIfExists(partial)
            throw e
        }
        // From here on, a surviving partial file is evidence that publication never happened.
        if (mode != InstallMode.MANAGED) records.pending = PendingAddition(book)
        else if (!invalidateBeforeDownload) records.invalidate(book.path)
        if (mode == InstallMode.CREATE) publishCreation(partial, target)
        else Files.move(partial, target, ATOMIC_MOVE, REPLACE_EXISTING)
        records.record(book)
        if (mode != InstallMode.MANAGED) records.pending = null
        counts.downloaded++
    }
    // Keep every old path in place until all downloads have succeeded.
    for ((index, move) in moves.withIndex()) {
        checkRunning()
        begin(SyncPhase.MOVES, index + 1, moves.size, move.book.path, move.book.size)
        check(attributes(moving) == null) { "Unexpected file in staging: $moving" }
        if (move.from in unmatched) {
            records.pending = move
        } else {
            // Adopt a verified original only with its move intent. Recovery will
            // recheck the source if the operation stops before staging.
            records.transaction {
                records.record(move.book.copy(path = move.from))
                records.pending = move
            }
        }
        val source = resolveBook(move.from)
        val target = resolveBook(move.book.path)
        requireVacant(target)
        // Other downloads may have taken minutes. An edit can preserve size and timestamp.
        check(verified(source, move.book)) { "Reader file changed at $source. Run sync again." }
        checkRunning()
        records.invalidate(move.from)
        Files.move(source, moving, ATOMIC_MOVE)
        plan.reserveVacatedName(move.from)
        publishMove(move, target)
        records.pending = null
        unmatched.remove(move.from)
        counts.moved++
    }
    for ((index, path) in unmatched.keys.withIndex()) {
        checkRunning()
        begin(SyncPhase.CLEANUP, index + 1, unmatched.size, path)
        val name = key(path)
        if (path in missingSources) continue
        if (name in preserve) {
            records.forget(path)
        } else {
            val removed = retireCopy(path, paths.files[name], plan) { target, attrs ->
                val digest = unmatched.getValue(path)
                digest.isNotEmpty() && verified(target, Book(path, attrs.size(), digest), attrs)
            }
            if (removed) counts.removed++
        }
    }
    plan.finish()
    counts
}
