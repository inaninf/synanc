package dev.synanc.reader

import java.nio.file.FileSystemException
import java.nio.file.Path
import java.text.Normalizer

private val digestPattern = Regex("[0-9a-f]{64}")
internal const val MAX_NAME_BYTES = 255
internal const val MAX_PATH_BYTES = 4095 // Leave room for the terminating NUL in PATH_MAX.

// MediaProvider checks every component of a rename destination, even with
// all-files access. Use full-width punctuation and Unicode control pictures.
private fun readerChar(c: Char): Char = when (c) {
    in "\"*:<>?\\|" -> c + 0xfee0
    in '\u0001'..'\u001f' -> c + 0x2400
    '\u007f' -> '\u2421'
    else -> c
}

private fun readerName(part: String): String {
    // FAT can treat trailing dots as absent and reject trailing spaces.
    val end = part.indexOfLast { it != '.' && it != ' ' }
    if (end == part.lastIndex && part.none { readerChar(it) != it }) return part
    return buildString(part.length) {
        for ((i, c) in part.withIndex()) {
            if (i <= end) append(readerChar(c))
            else append(if (c == '.') '\uff0e' else '\u2420')
        }
    }
}

internal fun readerPath(parts: List<String>) = parts.joinToString("/", transform = ::readerName)

internal class ManifestPaths(
    val books: List<Book>,
    val originalByLocalPath: Map<String, Book>,
    val files: Map<String, String>,
    val directories: Map<String, String>,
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

// Check translation even at pairing. Only the destination's root, staging
// directory and case rules must wait until the user selects a folder.
internal fun Manifest.validate() {
    validatePaths(this, null) { it }
}

internal fun validatePaths(manifest: Manifest, stage: Path?, key: (String) -> String): ManifestPaths {
    val reserved = stage?.let { key(it.fileName.toString()) }
    val rootBytes = stage?.parent?.toString()?.toByteArray()?.size ?: 0
    fun partsOf(path: String): List<String> {
        require(Normalizer.isNormalized(path, Normalizer.Form.NFC) &&
            (!path.any { it.isSurrogate() } || Charsets.UTF_8.newEncoder().canEncode(path))) {
            "Expected an NFC Unicode path"
        }
        return components(path)
    }

    val files = HashMap<String, String>()
    val directories = HashMap<String, String>()
    val sourceByKey = HashMap<String, String>()
    val originalByLocalPath = HashMap<String, Book>()
    val ignored = HashSet<String>()
    for (path in manifest.ignored) {
        val parts = partsOf(path)
        require(key(parts.first()) != reserved) { "Reserved staging directory" }
        // Older readers may still own the original spelling.
        ignored.add(key(path))
        ignored.add(key(readerPath(parts)))
    }
    val books = manifest.files.map { book ->
        // Bound the path before retaining its directory prefixes. Translation
        // never shortens a component, and separators count toward the limit.
        fun tooLong(): Nothing = throw FileSystemException(
            book.path.take(160), null, "Shorten the path to fit $MAX_PATH_BYTES bytes on Android."
        )
        if (book.path.length > MAX_PATH_BYTES) tooLong()
        val parts = partsOf(book.path)
        require(book.size >= 0 && digestPattern.matches(book.sha256)) { "Invalid entry for ${book.path}" }
        val names = parts.map(::readerName)
        var bytes = rootBytes
        for ((i, name) in names.withIndex()) {
            val length = name.toByteArray().size
            if (length > MAX_NAME_BYTES) {
                val reason = "Shorten '${parts[i]}' on the laptop to fit $MAX_NAME_BYTES bytes on Android."
                throw FileSystemException(book.path, null, reason)
            }
            bytes += 1 + length
            if (bytes > MAX_PATH_BYTES) tooLong()
        }
        val translated = names != parts
        var prefix = ""
        var source = ""
        for ((index, local) in names.withIndex()) {
            prefix = if (index == 0) local else "$prefix/$local"
            source = when {
                !translated -> prefix
                index == 0 -> parts.first()
                else -> "$source/${parts[index]}"
            }
            val spelling = key(prefix)
            require(index != 0 || spelling != reserved) { "Reserved staging directory" }
            // Distinct folders must not merge even when their children have different names.
            val prior = sourceByKey.putIfAbsent(spelling, source)
            require(prior == null || prior == source) {
                "Laptop paths '$prior' and '$source' share a reader name. Rename one on the laptop."
            }
            if (index == parts.lastIndex) {
                // Ignored names refer to former files. A visible directory can reuse a name.
                require(spelling !in ignored) { "Ignored path overlaps $prefix" }
                require(files.put(spelling, prefix) == null && spelling !in directories) { "Conflicting path: $prefix" }
            } else {
                require(spelling !in files) { "File used as a directory: $prefix" }
                directories[spelling] = prefix
            }
        }
        if (!translated) book else {
            originalByLocalPath[prefix] = book
            book.copy(path = prefix)
        }
    }
    return ManifestPaths(books, originalByLocalPath, files, directories, ignored, key)
}
