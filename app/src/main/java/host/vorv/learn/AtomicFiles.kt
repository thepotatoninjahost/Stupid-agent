package host.vorv.learn

import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Crash-safe file replacement, used by the model files and the generation
 * index.
 *
 * Oracle's `Files` javadoc, `ATOMIC_MOVE`: "The move is performed as an atomic
 * file system operation and all other options are ignored." On the Linux
 * kernel under Android that is `rename(2)`, which replaces an existing
 * destination atomically, so a reader sees the old file or the new one — never
 * a half-written one. Writing a separate file and renaming it is also the
 * pattern Android documents for `AtomicFile`: "a file has been completely
 * written and sync'd to disk before renaming it to the original file."
 *
 * This is what the old delete-then-rename sequences were missing: between the
 * delete and the rename there was no file at all, so a phone that stopped in
 * that gap lost the model or the version pointer it had a moment before.
 */
internal fun replaceAtomically(part: File, target: File) {
    try {
        Files.move(
            part.toPath(),
            target.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
    } catch (e: AtomicMoveNotSupportedException) {
        // Same directory, same filesystem: if the provider still refuses, say
        // so and leave the old file in place. Falling back to a copy would
        // reintroduce the window this helper exists to close.
        throw java.io.IOException("cannot atomically replace ${target.path}; nothing was changed", e)
    }
}

/**
 * Writes [text] to [target] through a synced part file, then replaces it in one rename.
 *
 * The part gets a name of its own per call, and `createTempFile` never returns
 * a path that already existed, so two writers cannot open and truncate one
 * file: every rename publishes one writer's complete text. The part is created
 * in [target]'s directory so the rename stays on one filesystem.
 */
internal fun writeAtomically(target: File, text: String) {
    val part = File.createTempFile("part-${target.name}", ".part", target.absoluteFile.parentFile)
    try {
        FileOutputStream(part).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        replaceAtomically(part, target)
    } catch (t: Throwable) {
        // A failed publish leaves no part behind for the next reader to
        // mistake for data; the target itself is untouched by the failure.
        part.delete()
        throw t
    }
}
