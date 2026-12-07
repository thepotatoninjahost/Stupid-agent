package host.vorv.learn

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * The CI half of the speed rule: the speeds measured on the owner's phone are
 * kept in `docs/BENCHMARKS.tsv`, and a build more than 20% slower than the one
 * before it must fail this build rather than be written down as fine.
 *
 * The comparison itself is [SpeedRecord.verdict], the same code the phone uses,
 * so CI and the phone cannot disagree about what "a regression" means.
 *
 * #215: the parser used to drop any row whose speed or timestamp did not parse,
 * so a corrupted line silently removed itself from the check. A malformed row
 * is now a hard failure that names its line.
 */
class SpeedRecordFileTest {

    private fun recordsFile(): File? =
        listOf(File("docs/BENCHMARKS.tsv"), File("../docs/BENCHMARKS.tsv"))
            .firstOrNull { it.isFile }

    private fun parseLines(lines: List<String>): List<SpeedRecord.Row> {
        val rows = ArrayList<SpeedRecord.Row>()
        lines.forEachIndexed { index, raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("generation")) return@forEachIndexed
            val parts = line.split('\t')
            val generation = parts.getOrNull(0)?.toIntOrNull()
                ?: throw AssertionError("BENCHMARKS.tsv line ${index + 1} has no generation: '$line'")
            val speed = parts.getOrNull(2)?.toDoubleOrNull()
                ?: throw AssertionError("BENCHMARKS.tsv line ${index + 1} has no speed: '$line'")
            val at = parts.getOrNull(3)?.toLongOrNull()
                ?: throw AssertionError("BENCHMARKS.tsv line ${index + 1} has no timestamp: '$line'")
            rows += SpeedRecord.Row(generation, parts.getOrNull(1) ?: "", speed, at)
        }
        return rows
    }

    // A-144: the real file is still header-only, so the rule above judges
    // nothing. This fixture proves the same comparison does refuse a drop; a
    // recorded regression cannot pass merely because no row exists yet.
    @Test
    fun `a recorded thirty percent drop is refused`() {
        val rows = parseLines(
            listOf(
                "generation\tconfig\ttokens_per_second\tat",
                "1\tphone\t100.0\t1000",
                "2\tphone\t69.0\t2000",
            )
        )
        val verdict = SpeedRecord.verdict(rows[0], rows[1])
        assertTrue("a 31% drop must be refused: ${verdict.sentence}", !verdict.accepted)
        assertTrue(verdict.sentence, verdict.sentence.contains("20"))
    }

    @Test
    fun `no recorded build is more than 20 percent slower than the build before it`() {
        val file = recordsFile()
        assumeTrue(
            "docs/BENCHMARKS.tsv is not in this checkout, so no phone speed has been recorded here.",
            file != null,
        )
        val rows = parseLines(file!!.readLines())
        val judged = ArrayList<String>()
        val regressions = ArrayList<String>()
        rows.map { it.config }.distinct().forEach { config ->
            val previousRow = rows.filter { it.config == config }.sortedBy { it.at }
            previousRow.zipWithNext().forEach { (previous, current) ->
                val verdict = SpeedRecord.verdict(previous, current)
                judged += verdict.sentence
                if (!verdict.accepted) {
                    regressions += "generation ${current.generation}: ${verdict.sentence}"
                }
            }
        }
        assertTrue(
            "A recorded build fell more than 20% below the build before it, so this build must not ship:\n" +
                regressions.joinToString("\n"),
            regressions.isEmpty(),
        )
        println(
            if (judged.isEmpty()) {
                "docs/BENCHMARKS.tsv has no rows yet: no speed has been measured on a phone, so nothing is claimed."
            } else {
                judged.joinToString("\n")
            },
        )
    }

    @Test
    fun `a corrupt row is a failure, not a silent drop`() {
        val error = runCatching {
            parseLines(
                listOf(
                    "generation\tconfig\tspeed\ttimestamp",
                    "7\tphone\t12.5\t1700000000",
                    "8\tphone\tnot-a-number\t1700000100",
                ),
            )
        }.exceptionOrNull()
        assertTrue(
            "a row the check cannot read must fail it: ${error?.message}",
            error is AssertionError,
        )
        assertTrue(
            "the failure must name the line: ${error?.message}",
            error!!.message!!.contains("line 3"),
        )
    }
}
