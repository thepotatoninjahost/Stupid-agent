package host.vorv.ui.screen

import android.content.Intent
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A-87: the picker's persistable flags come from the result Intent, not from a
 * hardcoded READ|WRITE, and the Files screen may only claim "granted" when the
 * folder is actually in the persisted set — an unpersisted grant dies at the
 * next device restart.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WorkspaceGrantTest {

    private val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADocuments")
    private val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
    private val write = Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    @Test
    fun `a read-only offer is persisted as read only`() {
        val offered = WorkspaceGrant.offeredModes(
            read or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK,
        )
        assertEquals(read, offered)
        assertEquals(
            "the old hardcoded READ|WRITE made takePersistableUriPermission throw",
            0,
            offered and write,
        )
    }

    @Test
    fun `both modes are kept when the picker offered both`() {
        assertEquals(read or write, WorkspaceGrant.offeredModes(read or write or 0x10000000))
    }

    @Test
    fun `a pick with no read grant is not usable`() {
        assertTrue(WorkspaceGrant.offersRead(read))
        assertFalse(WorkspaceGrant.offersRead(write))
        assertFalse(WorkspaceGrant.offersRead(0))
    }

    @Test
    fun `only a persisted folder is announced as granted`() {
        val granted = WorkspaceGrant.state(tree.toString(), listOf(tree))
        assertFalse("a persisted grant is durable", granted.temporary)
        assertEquals("Workspace granted", granted.title)
    }

    @Test
    fun `an unpersisted folder is announced as temporary`() {
        val temporary = WorkspaceGrant.state(tree.toString(), emptyList())
        assertTrue("the grant dies at restart and the screen must say so", temporary.temporary)
        assertEquals("Workspace access is temporary", temporary.title)
        assertTrue(
            "the detail must explain why: ${temporary.detail}",
            temporary.detail.contains("restart"),
        )
    }

    @Test
    fun `a persisted grant for another folder does not count`() {
        val other = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADownload")
        assertTrue(WorkspaceGrant.state(tree.toString(), listOf(other)).temporary)
    }
}
