package dev.synanc.reader

import java.nio.file.FileSystemException
import java.nio.file.Path
import java.text.Normalizer

private val digestPattern = Regex("[0-9a-f]{64}")
internal const val MAX_NAME_BYTES = 255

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

internal fun readerPath(path: String) = components(path).joinToString("/", transform = ::readerName)

internal class ManifestPaths(
    val books: List<Book>,
    val originals: Map<String, Book>,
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

// Pairing has no destination yet. Check the wire names before saving a
// connection, then apply the destination's own collision rules at sync time.
internal fun Manifest.validate() {
    validatePaths(this, null) { it }
}

internal fun validatePaths(manifest: Manifest, stage: Path?, key: (String) -> String): ManifestPaths {
    val reserved = stage?.let { key(it.fileName.toString()) }
    fun partsOf(path: String): List<String> {
        require(Normalizer.isNormalized(path, Normalizer.Form.NFC) &&
            (!path.any { it.isSurrogate() } || Charsets.UTF_8.newEncoder().canEncode(path))) {
            "Expected an NFC Unicode path"
        }
        return components(path)
    }

    val files = HashMap<String, String>()
    val directories = HashMap<String, String>()
    val originalNames = HashMap<String, String>()
    val originals = HashMap<String, Book>()
    val ignored = HashSet<String>()
    for (path in manifest.ignored) {
        val parts = partsOf(path)
        require(key(parts.first()) != reserved) { "Reserved staging directory" }
        // Older readers may still own the original spelling.
        ignored.add(key(path))
        if (stage != null) ignored.add(key(parts.joinToString("/", transform = ::readerName)))
    }
    val books = manifest.files.map { book ->
        val parts = partsOf(book.path)
        require(book.size >= 0 && digestPattern.matches(book.sha256)) { "Invalid entry for ${book.path}" }
        var prefix = ""
        var source = ""
        for ((index, part) in parts.withIndex()) {
            val local = if (stage == null) part else readerName(part)
            if (stage != null && local.toByteArray().size > MAX_NAME_BYTES) {
                val reason = "Shorten '$part' on the laptop to fit $MAX_NAME_BYTES bytes on Android."
                throw FileSystemException(book.path, null, reason)
            }
            source = if (index == 0) part else "$source/$part"
            prefix = if (index == 0) local else "$prefix/$local"
            val spelling = key(prefix)
            require(index != 0 || spelling != reserved) { "Reserved staging directory" }
            // Distinct folders must not merge even when their children have different names.
            val prior = originalNames.putIfAbsent(spelling, source)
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
        if (prefix == book.path) book else {
            originals[prefix] = book
            book.copy(path = prefix)
        }
    }
    return ManifestPaths(books, originals, files, directories, ignored, key)
}
