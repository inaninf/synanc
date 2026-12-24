package dev.synanc.reader

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.nio.file.Files
import java.nio.file.Path

internal class Index(context: Context) : SQLiteOpenHelper(context, "index.sqlite3", null, 6) {
    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE folders (root TEXT PRIMARY KEY, library TEXT NOT NULL, stage TEXT NOT NULL)")
        db.execSQL("CREATE TABLE books (root TEXT, path TEXT, sha256 TEXT NOT NULL, PRIMARY KEY (root, path))")
        createPending(db)
        createCreations(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion in 1..5 && newVersion == 6) { "Unknown index version $oldVersion" }
        if (oldVersion == 5) {
            // An older plan could have omitted other spellings that were also vacant.
            db.execSQL("ALTER TABLE creations ADD COLUMN legacy INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE creations SET legacy = 1")
            return
        }
        if (oldVersion < 4) upgradePending(db, oldVersion)
        createCreations(db)
        // The old journal did not distinguish a vacant addition from a
        // first-sync replacement. Preserve any unclaimed file on retry.
        db.execSQL("INSERT INTO creations (root, path, legacy) " +
            "SELECT root, target, 1 FROM pending WHERE target IS NOT NULL")
    }

    private fun createCreations(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE creations (root TEXT, path TEXT, legacy INTEGER NOT NULL DEFAULT 0, " +
            "PRIMARY KEY (root, path))")
    }

    private fun upgradePending(db: SQLiteDatabase, oldVersion: Int) {
        if (oldVersion == 3) {
            db.execSQL("ALTER TABLE pending ADD COLUMN direct_move INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE pending SET direct_move = 1 WHERE source IS NOT NULL AND target IS NOT NULL")
            return
        }
        createPending(db)
        if (oldVersion == 2) {
            db.execSQL("INSERT INTO pending SELECT root, source, target, size, sha256, 1 FROM moves")
            db.execSQL("DROP TABLE moves")
        }
        // Earlier versions left an invalid digest after unlinking a file. Without a move
        // record we cannot tell a surviving book from a reader file that reused the name.
        db.execSQL("DELETE FROM books WHERE sha256 = '' AND NOT EXISTS " +
            "(SELECT 1 FROM pending WHERE root = books.root AND source = books.path)")
    }

    private fun createPending(db: SQLiteDatabase) {
        // A missing source means publication from staging. A missing target means retirement.
        db.execSQL("CREATE TABLE pending (root TEXT PRIMARY KEY, source TEXT, target TEXT, " +
            "size INTEGER, sha256 TEXT, direct_move INTEGER NOT NULL DEFAULT 0, " +
            "CHECK (source IS NOT NULL OR target IS NOT NULL))")
    }

    // A folder whose staging directory is gone will get a fresh index on its next sync.
    private fun activeRoots(db: SQLiteDatabase, volume: Path): List<Path> {
        val roots = mutableListOf<Path>()
        db.rawQuery("SELECT root, stage FROM folders", null).use { rows ->
            folders@ while (rows.moveToNext()) {
                val root = volume.fileSystem.getPath(rows.getString(0))
                if (!root.startsWith(volume)) continue
                val marker = root.resolve(rows.getString(1))
                var path = volume
                for (name in volume.relativize(marker)) {
                    path = path.resolve(name)
                    if (attributes(path)?.isDirectory != true) continue@folders
                }
                roots.add(root)
            }
        }
        return roots
    }

    private fun selectRoot(db: SQLiteDatabase, volume: Path, folder: String): Path {
        val active = activeRoots(db, volume)
        var root = volume
        for (part in components(folder)) {
            // Check before creating anything inside another destination, including its stage.
            for (other in active) {
                require(!Files.isSameFile(root, other)) { "Choose a folder outside $other." }
            }
            root = ensureDirectory(root, part)
        }
        for (other in active) {
            if (other == root) continue
            val ancestors = generateSequence(other) { it.parent }.takeWhile { it != volume }
            require(ancestors.none { Files.isSameFile(root, it) }) {
                "Choose a folder that does not overlap $other."
            }
        }
        return root
    }

    fun bind(
        volume: Path,
        folder: String,
        library: String,
        timings: SyncTimings? = null,
    ): Destination = timings.measure(Step.INDEX) {
        val db = writableDatabase
        db.beginTransaction()
        val root: Path
        val key: String
        val stage = try {
            root = selectRoot(db, volume, folder)
            key = root.toString()
            val name = db.rawQuery("SELECT library, stage FROM folders WHERE root = ?", arrayOf(key)).use {
                if (it.moveToFirst()) {
                    require(library == it.getString(0)) { "This destination is paired with another library." }
                    it.getString(1)
                } else null
            }
            val existing = name?.let { root.resolve(it) }
            val attrs = existing?.let(::attributes)
            val path = if (existing != null && attrs != null) {
                require(attrs.isDirectory) { "Staging directory was replaced" }
                existing
            } else {
                val created = Files.createTempDirectory(root, ".synanc-")
                db.delete("books", "root = ?", arrayOf(key))
                db.delete("pending", "root = ?", arrayOf(key))
                db.delete("creations", "root = ?", arrayOf(key))
                db.execSQL("INSERT OR REPLACE INTO folders VALUES (?, ?, ?)",
                    arrayOf(key, library, created.fileName.toString()))
                created
            }
            db.setTransactionSuccessful()
            path
        } finally {
            db.endTransaction()
        }
        val records = object : Records {
            override fun transaction(update: () -> Unit) {
                db.beginTransaction()
                try {
                    update()
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }

            override var pending: PendingChange?
                get() {
                    val sql = "SELECT source, target, size, sha256, direct_move FROM pending WHERE root = ?"
                    return db.rawQuery(sql, arrayOf(key)).use {
                        if (!it.moveToFirst()) return null
                        if (it.isNull(1)) return PendingRemoval(it.getString(0))
                        val book = Book(it.getString(1), it.getLong(2), it.getString(3))
                        if (it.isNull(0)) return PendingAddition(book)
                        PendingMove(it.getString(0), book, direct = it.getInt(4) != 0)
                    }
                }
                set(value) {
                    val row = ContentValues().apply { put("root", key) }
                    fun target(book: Book) {
                        row.put("target", book.path)
                        row.put("size", book.size)
                        row.put("sha256", book.sha256)
                    }
                    when (value) {
                        null -> {
                            db.delete("pending", "root = ?", arrayOf(key))
                            return
                        }
                        is PendingRemoval -> row.put("source", value.path)
                        is PendingAddition -> target(value.book)
                        is PendingMove -> {
                            row.put("source", value.from)
                            row.put("direct_move", value.direct)
                            target(value.book)
                        }
                    }
                    db.insertOrThrow("pending", null, row)
                }

            override fun plannedCreations(): Set<PlannedCreation> {
                val names = HashSet<PlannedCreation>()
                db.rawQuery("SELECT path, legacy FROM creations WHERE root = ?", arrayOf(key)).use {
                    while (it.moveToNext()) names.add(PlannedCreation(it.getString(0), it.getInt(1) != 0))
                }
                return names
            }

            override fun planCreations(paths: Collection<String>) = transaction {
                db.compileStatement("INSERT INTO creations (root, path) VALUES (?, ?)").use { insert ->
                    insert.bindString(1, key)
                    for (path in paths) {
                        insert.bindString(2, path)
                        insert.executeInsert()
                    }
                }
            }

            override fun clearCreations() {
                db.delete("creations", "root = ?", arrayOf(key))
            }

            override fun entries(): Map<String, String> {
                val rows = HashMap<String, String>()
                db.rawQuery("SELECT path, sha256 FROM books WHERE root = ?", arrayOf(key)).use {
                    while (it.moveToNext()) rows[it.getString(0)] = it.getString(1)
                }
                return rows
            }

            override fun invalidate(path: String) {
                db.execSQL("UPDATE books SET sha256 = '' WHERE root = ? AND path = ?", arrayOf(key, path))
            }

            override fun changeSpelling(from: String, to: String) {
                db.execSQL("UPDATE OR REPLACE books SET path = ?, sha256 = '' WHERE root = ? AND path = ?",
                    arrayOf(to, key, from))
            }

            override fun restoreInvalidated(book: Book) {
                db.execSQL("UPDATE books SET sha256 = ? WHERE root = ? AND path = ? AND sha256 = ''",
                    arrayOf(book.sha256, key, book.path))
            }

            override fun record(book: Book) {
                val values = ContentValues().apply {
                    put("root", key)
                    put("path", book.path)
                    put("sha256", book.sha256)
                }
                db.replaceOrThrow("books", null, values)
            }

            override fun forget(path: String) {
                db.delete("books", "root = ? AND path = ?", arrayOf(key, path))
            }
        }
        Destination(root, stage, records, timings)
    }
}
