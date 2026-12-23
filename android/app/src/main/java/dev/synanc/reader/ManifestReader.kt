package dev.synanc.reader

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

private fun JsonReader.text(): String {
    require(peek() == JsonToken.STRING) { "Expected text at $path" }
    return nextString()
}

// nextLong and nextInt also accept quoted and floating-point values.
private fun JsonReader.number(): String? = if (peek() == JsonToken.NUMBER) nextString() else null

private fun JsonReader.book(): Book {
    var name: String? = null
    var size: Long? = null
    var digest: String? = null
    fields {
        when (it) {
            "path" -> name = text()
            "size" -> size = requireNotNull(number()?.toLongOrNull()) { "Expected an integer at $path" }
            "sha256" -> digest = text()
            else -> skipValue()
        }
    }
    return Book(
        requireNotNull(name) { "Missing file path" },
        requireNotNull(size) { "Missing file size" },
        requireNotNull(digest) { "Missing file digest" },
    )
}

internal fun readManifest(input: InputStream): Manifest {
    val json = JsonReader(InputStreamReader(input, Charsets.UTF_8.newDecoder()))
    json.strictness = Strictness.STRICT
    return try {
        parseManifest(json)
    } catch (error: MalformedJsonException) {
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
    var ignored: Set<String>? = null
    json.fields {
        when (it) {
            "version" -> {
                version = json.number()?.toIntOrNull()
                require(version == SYNC_PROTOCOL) { compatibilityError(version) }
            }
            "library" -> library = json.text()
            "server_version" -> if (json.peek() == JsonToken.STRING) {
                release = json.text().takeIf { s -> s.length <= 32 && releaseNumber.matches(s) }
            } else json.skipValue()
            "files" -> {
                require(json.peek() == JsonToken.BEGIN_ARRAY) { "Expected a file list" }
                json.beginArray()
                files = buildList { while (json.hasNext()) add(json.book()) }
                json.endArray()
            }
            "ignored" -> {
                require(json.peek() == JsonToken.BEGIN_ARRAY) { "Expected an ignored path list" }
                json.beginArray()
                ignored = buildSet {
                    while (json.hasNext()) require(add(json.text())) { "Duplicate ignored path" }
                }
                json.endArray()
            }
            else -> json.skipValue()
        }
    }
    require(json.peek() == JsonToken.END_DOCUMENT) { "Unexpected data after the manifest" }
    require(version != null) { compatibilityError(null) }
    val id = requireNotNull(library) { "Missing library identity" }
    require(libraryId.matches(id)) { "Invalid library identity" }
    return Manifest(
        id,
        requireNotNull(files) { "Missing file list" },
        requireNotNull(ignored) { "Missing ignored path list" },
        release,
    ).also { it.validate() }
}
