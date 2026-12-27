package host.vorv.selfupdate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The build workflow and the app must agree on TWO names, or the in-app
 * updater cannot install the build that CI published:
 *
 *  1. the FILE the release carries. `SelfUpdate.APK_ASSET` is what the app
 *     looks for; the workflow is what puts a file on the release. When they
 *     drifted apart (the workflow published "Vorv-<version>.apk" while the
 *     app looked for "app-debug.apk"), the phone reported "the release
 *     carries no debug APK" while a finished, signed, installable APK sat on
 *     the same release.
 *
 *  2. the COMMIT the release names. `Release.commitSha()` reads it from the
 *     notes; the workflow is what writes it. When the notes stopped naming
 *     it, `buildMatches` was false for every commit and the phone refused
 *     to install a build it could not name.
 *
 * Both were checked by reading the app's own source and were found broken
 * only against the LIVE release — no test bound the two files together.
 * This file is that binding: it reads `.github/workflows/build.yml` from the
 * repository and fails when the two sides disagree.
 *
 * The workflow file is read from the repository, not from a copy, so the
 * test cannot pass against a stale fixture.
 */
class UpdateContractTest {

    /** The repository root: the directory that holds `.github/workflows/build.yml`. */
    private fun repoRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            if (File(dir, ".github/workflows/build.yml").isFile) return dir
            dir = dir.parentFile
        }
        error("no repository root found above ${File("").absolutePath}")
    }

    private fun workflow(): String =
        File(repoRoot(), ".github/workflows/build.yml").readText()

    /** The asset name the publish step uploads, as the workflow writes it. */
    private fun publishedAssetName(): String {
        val text = workflow()
        val match = Regex("ASSET=\"([^\"]+)\"").find(text)
            ?: error("the workflow publishes no ASSET=\"…\" name any more — the contract test must be rewritten")
        return match.groupValues[1]
    }

    // ------------------------------------------------------------ the file name

    @Test
    fun `the workflow publishes the file the app looks for`() {
        assertEquals(
            "the build workflow publishes '${publishedAssetName()}' but the app looks for " +
                "'${SelfUpdate.APK_ASSET}'. The release would carry a build the in-app updater " +
                "cannot find, and the phone would say there is no debug APK to install.",
            SelfUpdate.APK_ASSET,
            publishedAssetName(),
        )
    }

    @Test
    fun `the workflow copies the APK under the name it publishes`() {
        val name = publishedAssetName()
        assertTrue(
            "the workflow must copy the built APK to artifact/$name before uploading it",
            workflow().contains("\"artifact/$name\""),
        )
    }

    @Test
    fun `the app selects the asset the workflow publishes`() {
        val name = publishedAssetName()
        val release = GitHubRepo.Release(
            tag = "ci-latest",
            title = "Vorv - latest build",
            notes = "Automated CI output of commit 1a2b3c4d5e6f7a8b9c0d1e2f3a4b5c6d7e8f9a0b",
            assets = listOf(
                GitHubRepo.Asset(name, "https://example/$name", 281_619_231),
                GitHubRepo.Asset("build-facts.txt", "https://example/facts", 200),
            ),
        )
        val chosen = SelfUpdate.apkAsset(release)
        assertNotNull("the published APK must be selectable", chosen)
        assertEquals(name, chosen!!.name)
    }

    @Test
    fun `a release still carrying the versioned name is usable`() {
        // The release published before the name was fixed carries
        // "Vorv-0.9.89-beta.apk". The phone must be able to install that one
        // too, or the fix would only work from the next build onwards.
        val release = GitHubRepo.Release(
            tag = "ci-latest",
            title = "Vorv - latest build",
            notes = "",
            assets = listOf(
                GitHubRepo.Asset("Vorv-0.9.89-beta.apk", "https://example/a", 281_619_231),
                GitHubRepo.Asset("build-facts.txt", "https://example/facts", 200),
            ),
        )
        val chosen = SelfUpdate.apkAsset(release)
        assertNotNull("the versioned APK of the live release must be selectable", chosen)
        assertEquals("Vorv-0.9.89-beta.apk", chosen!!.name)
    }

    @Test
    fun `two APKs are never guessed between`() {
        val release = GitHubRepo.Release(
            tag = "ci-latest",
            title = "Vorv - latest build",
            notes = "",
            assets = listOf(
                GitHubRepo.Asset("Vorv-0.9.89-beta.apk", "https://example/a", 281_619_231),
                GitHubRepo.Asset("Vorv-0.9.90-beta.apk", "https://example/b", 281_619_232),
            ),
        )
        assertEquals(
            "with two APKs on the release there is no safe choice",
            null,
            SelfUpdate.apkAsset(release),
        )
    }

    @Test
    fun `an unsigned release APK is never selected`() {
        val release = GitHubRepo.Release(
            tag = "ci-latest",
            title = "Vorv - latest build",
            notes = "",
            assets = listOf(
                GitHubRepo.Asset("app-release-unsigned.apk", "https://example/a", 100),
            ),
        )
        assertNull("an unsigned APK cannot update the installed app", SelfUpdate.apkAsset(release))
    }

    // ------------------------------------------------------------ the commit

    @Test
    fun `the workflow names the commit the release was built from`() {
        val text = workflow()
        assertTrue(
            "the release notes must name the commit, or the phone cannot prove which build it is",
            text.contains("commit \$GITHUB_SHA"),
        )
    }

    @Test
    fun `notes in the workflow's own format name the commit`() {
        val sha = "d8f07b11ee89e0712c9626eb19230c1c4dd03a6e"
        val notes = "Vorv 0.9.89-beta (code 136).\n\n" +
            "Automated CI output of commit $sha — the commit this APK was built from.\n"
        val release = GitHubRepo.Release(
            tag = "ci-latest",
            title = "Vorv - latest build",
            notes = notes,
            assets = emptyList(),
        )
        assertEquals(sha, release.commitSha())
        assertTrue(
            "a build must be able to match the commit the workflow named",
            SelfUpdate.buildMatches(release, "d8f07b1"),
        )
    }

    @Test
    fun `the tag's commit is used when the notes name none`() {
        val sha = "d8f07b11ee89e0712c9626eb19230c1c4dd03a6e"
        val release = GitHubRepo.Release(
            tag = "ci-latest",
            title = "Vorv - latest build",
            notes = "Vorv 0.9.89-beta (code 136).",
            assets = emptyList(),
            tagCommit = sha,
        )
        assertEquals(sha, release.commitSha())
        assertTrue(SelfUpdate.buildMatches(release, "d8f07b1"))
    }

    @Test
    fun `a release with no commit anywhere still matches nothing`() {
        val release = GitHubRepo.Release(
            tag = "ci-latest",
            title = "Vorv - latest build",
            notes = "Vorv 0.9.89-beta (code 136).",
            assets = emptyList(),
        )
        assertEquals(null, release.commitSha())
        assertFalse(SelfUpdate.buildMatches(release, "d8f07b1"))
    }
}
