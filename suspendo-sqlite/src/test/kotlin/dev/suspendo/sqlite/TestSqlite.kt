package dev.suspendo.sqlite

import java.nio.file.Files
import java.nio.file.Path

/** File-backed SQLite databases shared by the claim and concurrency specs. */
internal object TestSqlite {

    /** Creates a fresh temp directory to hold one file-backed journal database. */
    fun newDirectory(tag: String): Path = Files.createTempDirectory("suspendo-sqlite-$tag")

    /** JDBC url of the journal database inside [dir] (forward slashes — JDBC-safe on Windows). */
    fun fileUrl(dir: Path): String =
        "jdbc:sqlite:" + dir.resolve("journal.db").toAbsolutePath().toString().replace('\\', '/')
}
