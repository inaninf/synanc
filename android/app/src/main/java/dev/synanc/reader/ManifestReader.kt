package dev.synanc.reader

import com.google.gson.JsonParser
import com.google.gson.JsonSyntaxException
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.MalformedJsonException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.CharacterCodingException

private val releaseNumber = Regex("[0-9]+(?:\\.[0-9]+)*")
private val libraryId = Regex("[0-9a-f]{32}")

// A second files or ignored field could otherwise silently replace the first.
private inline fun JsonReader.fields(read: (String) -> Unit) {
    require(peek() == JsonToken.BEGIN_OBJECT) { "Expected an object at $path" }
    beginObject()
    val seen = HashSet<String>()
    while (hasNext()) {
        val name = nextName()
        require(seen.add(name)) { "Duplicate manifest field at $path" }
        read(name)
    }
    endObject()
}

// skipValue can skip malformed strings even in strict mode. Fully consume
// optional fields, including fields whose meaning changed in a future version.
@Suppress("CheckResult")
private fun JsonReader.discard(): Nothing? {
    JsonParser.parseReader(this)
    return null
}

// A future protocol can change any v1 field and put "version" last.
// Consume wrong types as invalid and check v1 requirements after the version.
private fun JsonReader.text(): String? = if (peek() == JsonToken.STRING) nextString() else discard()
private fun JsonReader.number(): String? = if (peek() == JsonToken.NUMBER) nextString() else discard()

private inline fun <T : Any> JsonReader.list(item: JsonReader.() -> T?): List<T>? {
    if (peek() != JsonToken.BEGIN_ARRAY) return discard()
    beginArray()
    val result = mutableListOf<T>()
    var valid = true
    while (hasNext()) {
        val value = item()
        if (value == null) valid = false else result.add(value)
    }
    endArray()
    return result.takeIf { valid }
}

private fun JsonReader.book(): Book? {
    if (peek() != JsonToken.BEGIN_OBJECT) return discard()
    var name: String? = null
    var size: Long? = null
    var digest: String? = null
    fields {
        when (it) {
            "path" -> name = text()
            "size" -> size = number()?.toLongOrNull()
            "sha256" -> digest = text()
            else -> discard()
        }
    }
    return Book(name ?: return null, size ?: return null, digest ?: return null)
}

internal fun readManifest(input: InputStream): Manifest {
    val json = JsonReader(InputStreamReader(input, Charsets.UTF_8.newDecoder()))
    json.strictness = Strictness.STRICT
    return try {
        parseManifest(json)
    } catch (error: MalformedJsonException) {
        throw IllegalArgumentException("Invalid JSON in the laptop manifest at ${json.path}", error)
    } catch (error: JsonSyntaxException) {
        throw IllegalArgumentException("Invalid JSON in the laptop manifest at ${json.path}", error)
    } catch (error: CharacterCodingException) {
        throw IllegalArgumentException("Invalid UTF-8 in the laptop manifest", error)
    }
}

private fun parseManifest(json: JsonReader): Manifest {
    var version: Int? = null
    var library: String? = null
    var release: String? = null
    var files: List<Book>? = null
    var ignored: List<String>? = null
    json.fields {
        when (it) {
            "version" -> {
                version = json.number()?.toIntOrNull()
                require(version == SYNC_PROTOCOL) { compatibilityError(version) }
            }
            "library" -> library = json.text()
            "server_version" -> release = json.text()?.takeIf { s -> s.length <= 32 && releaseNumber.matches(s) }
            "files" -> files = json.list { book() }
            "ignored" -> ignored = json.list { text() }
            else -> json.discard()
        }
    }
    require(json.peek() == JsonToken.END_DOCUMENT) { "Unexpected data after the manifest" }
    require(version != null) { compatibilityError(null) }
    val id = requireNotNull(library) { "Missing library identity" }
    require(libraryId.matches(id)) { "Invalid library identity" }
    val books = requireNotNull(files) { "Missing or invalid file list" }
    val names = requireNotNull(ignored) { "Missing or invalid ignored path list" }
    val unique = names.toSet()
    require(unique.size == names.size) { "Duplicate ignored path" }
    return Manifest(id, books, unique, release).also { it.validate() }
}
