package host.vorv.project

import java.security.MessageDigest

/**
 * Walks a workspace and produces an index it can rebuild for milliseconds.
 *
 * Two decisions matter. First, the change check hashes the WHOLE file. A
 * (size, mtime, first-4KB hash) check can miss a same-size edit past the first
 * 4 KB when the timestamp is preserved, which would reuse a stale parse and
 * report unchanged content as current (code review finding 8). The price is
 * one full read per file per index; the gain is that "unchanged" is a fact
 * about the bytes, not about a sample. Only files whose hash changed are
 * re-parsed. Second, the walk is bounded by the storage caps in the plan —
 * skipping a file is recorded with the reason, never silent.
 */
class ProjectIndexer(
    private val source: FileSource,
    private val embedder: Embedder = HashedEmbedder(),
) {

    fun build(previous: IndexSnapshot? = null): IndexSnapshot {
        val metas = source.list().sortedBy { it.path }
        val ignores = Ignores.from(source)
        val prior = previous?.files?.associateBy { it.path }.orEmpty()
        val files = mutableListOf<IndexedFile>()
        val skipped = mutableMapOf<String, String>()
        var totalChunks = 0

        for (meta in metas) {
            val ignored = ignores.reason(meta.path)
            if (ignored != null) { skipped[meta.path] = ignored; continue }
            if (meta.size > MAX_FILE_BYTES) { skipped[meta.path] = "larger than ${MAX_FILE_BYTES / 1024} KB"; continue }
            if (files.size >= MAX_FILES) { skipped[meta.path] = "file cap reached"; continue }

            val old = prior[meta.path]
            val bytes = source.readBytes(meta)
            if (bytes == null) { skipped[meta.path] = "unreadable"; continue }
            if (bytes.any { it == 0.toByte() }) { skipped[meta.path] = "binary"; continue }
            val fp = fingerprint(meta, bytes)

            // M-12 (code review, 2026-11-20): reused chunks count against the
            // chunk cap too. They did not, so an incremental rebuild of a large
            // project added a full cap of new chunks on top of everything it
            // reused and the "cap" measured only the edited files.
            if (old != null && old.fingerprint == fp) {
                if (totalChunks + old.chunks.size > MAX_CHUNKS) {
                    skipped[meta.path] = "chunk cap reached"
                    continue
                }
                totalChunks += old.chunks.size
                files += old
                continue
            }

            val text = String(bytes, Charsets.UTF_8)
            val symbols = SymbolExtractor.extract(meta.path, text)
            val all = Chunker.chunk(meta.path, text, symbols, embedder)
            val room = MAX_CHUNKS - totalChunks
            val chunks = if (all.size > room) all.take(room) else all
            if (all.size > room) skipped[meta.path] = "chunk cap reached"
            totalChunks += chunks.size
            files += IndexedFile(
                path = meta.path,
                size = meta.size,
                mtime = meta.mtime,
                fingerprint = fp,
                lang = SymbolExtractor.languageOf(meta.path),
                lines = text.count { it == '\n' } + if (text.endsWith("\n") || text.isEmpty()) 0 else 1,
                symbols = symbols,
                chunks = chunks,
            )
        }
        return IndexSnapshot(
            revision = (previous?.revision ?: 0) + 1,
            files = files,
            skipped = skipped,
            walkProblem = source.walkProblem,
        )
    }

    private fun fingerprint(meta: FileMeta, bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-1")
        md.update(bytes)
        md.update("|${meta.size}|${meta.mtime}".toByteArray())
        return md.digest().joinToString("") { "%02x".format(it) }.take(20)
    }

    companion object {
        const val MAX_FILE_BYTES = 512L * 1024
        const val MAX_FILES = 20_000
        const val MAX_CHUNKS = 50_000
    }
}

/**
 * The ignore rules the plan names, plus whatever `.gitignore` says.
 *
 * `.gitignore` support is deliberately small — comments, negations, directory
 * rules and `*` globs — because a half-implemented git matcher is worse than a
 * documented subset, and the generated-file directories are excluded by name
 * regardless of what a repository's ignore file says.
 */
class Ignores private constructor(
    private val dirNames: Set<String>,
    private val patterns: List<Regex>,
    private val dirPatterns: List<Regex>,
    private val negations: List<Regex>,
) {
    /** Non-null when the path must not be indexed, holding the reason. */
    fun reason(path: String): String? {
        val segments = path.split('/')
        for (s in segments.dropLast(1)) {
            if (s in dirNames) return "ignored directory: $s"
            if (dirPatterns.any { it.matches(s) }) return "ignored directory: $s"
        }
        val normalised = path.removePrefix("./")
        // A-187: ignore patterns already matched the basename as well; a
        // negation like "!keep.log" must keep sub/keep.log too, or the two
        // rules disagree about the same file.
        val base = normalised.substringAfterLast('/')
        if (negations.any { it.matches(normalised) || it.matches(base) }) return null
        for (p in patterns) if (p.matches(normalised) || p.matches(base)) {
            return "ignored by .gitignore"
        }
        return null
    }

    companion object {
        val ALWAYS = setOf(".git", "build", "node_modules", ".gradle", ".idea", "dist", "__pycache__", ".venv", "venv")

        fun from(source: FileSource): Ignores {
            // read through readHead: an ignore file is small, and it must not
            // count as a re-parse of the project on an incremental index
            val gitignore = source.list().firstOrNull { it.path == ".gitignore" }
                ?.let { source.readHead(it, 64 * 1024) }
                ?.toString(Charsets.UTF_8)
                .orEmpty()
            val patterns = mutableListOf<Regex>()
            val dirPatterns = mutableListOf<Regex>()
            val negations = mutableListOf<Regex>()
            for (raw in gitignore.lines()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val negated = line.startsWith("!")
                val isDir = line.endsWith("/")
                val body = line.removePrefix("!").removePrefix("/").removeSuffix("/")
                if (body.isEmpty()) continue
                val regex = glob(body)
                when {
                    negated -> negations += regex
                    isDir -> dirPatterns += regex
                    else -> patterns += regex
                }
            }
            return Ignores(ALWAYS, patterns, dirPatterns, negations)
        }

        private fun glob(body: String): Regex {
            val sb = StringBuilder()
            var i = 0
            while (i < body.length) {
                when {
                    // A-187: `**/` means zero or more directories, so
                    // src/**/a.tmp must also match src/a.tmp.
                    body.startsWith("**/", i) -> { sb.append("(?:.*/)?"); i += 3 }
                    body.startsWith("**", i) -> { sb.append(".*"); i += 2 }
                    body[i] == '*' -> { sb.append("[^/]*"); i++ }
                    body[i] == '?' -> { sb.append("[^/]"); i++ }
                    else -> { sb.append(Regex.escape(body[i].toString())); i++ }
                }
            }
            return Regex(sb.toString())
        }
    }
}
