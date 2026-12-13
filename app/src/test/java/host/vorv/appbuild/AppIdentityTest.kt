package host.vorv.appbuild

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppIdentityTest {

    @Test
    fun `a folder name becomes a valid package and a readable label`() {
        val id = AppIdentity.derive("unit-converter")
        assertEquals("host.vorv.app.unit_converter", id.packageName)
        assertEquals("Unit Converter", id.label)
        assertTrue(AppIdentity.validPackage(id.packageName))
    }

    @Test
    fun `two different names get two different ids`() {
        assertFalse(
            AppIdentity.derive("notes").packageName == AppIdentity.derive("notes2").packageName,
        )
    }

    @Test
    fun `dots, spaces and a leading digit are made valid`() {
        assertEquals("host.vorv.app.a1_notes", AppIdentity.derive("1.notes").packageName)
        assertTrue(AppIdentity.validPackage(AppIdentity.derive("   ").packageName))
    }

    @Test
    fun `the slug is cut to twenty four characters`() {
        val slug = AppIdentity.slug("a".repeat(60))
        assertEquals(24, slug.length)
        assertTrue(AppIdentity.validPackage("host.vorv.app.$slug"))
    }

    @Test
    fun `the label is never empty and never longer than forty`() {
        assertEquals("Vorv app", AppIdentity.label("___"))
        assertEquals(40, AppIdentity.label("a".repeat(80)).length)
    }

    @Test
    fun `a package owned by another project is refused`() {
        val id = AppIdentity.derive("notes")
        val claim = AppIdentity.claim(mapOf(id.packageName to "notes"), id, "notes")
        assertTrue(claim is AppIdentity.Claim.Allowed)
        val other = AppIdentity.claim(mapOf(id.packageName to "notes"), id, "notes2")
        assertTrue(other is AppIdentity.Claim.Refused)
        assertTrue((other as AppIdentity.Claim.Refused).reason.contains("already used"))
    }

    @Test
    fun `the launcher class is fixed by the template`() {
        assertEquals("host.vorv.app.Main", AppIdentity.LAUNCHER_CLASS)
    }
}
