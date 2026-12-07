package host.vorv.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DialGuardTest {

    @Test fun `normal numbers accepted`() {
        assertNull(DialGuard.validate("+1 555 123 4567"))
        assertNull(DialGuard.validate("5551234567"))
        assertNull(DialGuard.validate("+44 20 7946 0958"))
        assertNull(DialGuard.validate("(555) 123-4567"))
    }

    // A-194: the reasons were interchangeable to the suite, and the 15/16
    // boundary and the dot separator had no case.
    @Test fun `the refusal reason is the one the model must repeat`() {
        assertEquals("empty phone number", DialGuard.validate("   "))
        assertTrue(DialGuard.validate("555;rm -rf")!!.contains("invalid characters"))
        assertTrue(DialGuard.validate("123")!!.contains("too short"))
        assertTrue(DialGuard.validate("1-900-555-0199")!!.contains("premium-rate"))
        assertTrue(DialGuard.validate("1234567890123456")!!.contains("too long"))
    }

    @Test fun `fifteen digits are allowed and sixteen are not`() {
        assertNull("the 15-digit ceiling is valid", DialGuard.validate("123456789012345"))
        assertNotNull("16 digits must be refused", DialGuard.validate("1234567890123456"))
    }

    @Test fun `a dotted number is accepted`() {
        assertNull(DialGuard.validate("555.123.4567"))
    }

    @Test fun `us premium 900 refused`() {
        assertNotNull(DialGuard.validate("1-900-555-0199"))
    }

    @Test fun `us premium 976 refused`() {
        assertNotNull(DialGuard.validate("19765551234"))
    }

    @Test fun `uk premium 09 refused - when it is not a JP mobile shape`() {
        // M12: 11-digit 090… numbers are EXACTLY Japanese mobiles
        // (090-XXXX-XXXX) and are now accepted — see the JP test below.
        // UK premium that is NOT JP-shaped is still refused:
        assertNotNull(DialGuard.validate("09123456789"))   // 091… not a JP prefix
        assertNotNull(DialGuard.validate("0912345678"))    // 10 digits, not a JP shape
        assertNotNull(DialGuard.validate("09876543210"))   // 098… not a JP prefix
    }

    @Test fun `italian 89x refused`() {
        assertNotNull(DialGuard.validate("899123456"))
    }

    @Test fun `australian 190x refused`() {
        assertNotNull(DialGuard.validate("1900123456"))
    }

    @Test fun `too short refused`() {
        assertNotNull(DialGuard.validate("123"))
    }

    @Test fun `too long refused`() {
        assertNotNull(DialGuard.validate("+1" + "9".repeat(20)))
    }

    @Test fun `invalid characters refused`() {
        assertNotNull(DialGuard.validate("555;rm -rf"))
        assertNotNull(DialGuard.validate("tel:5551234567"))
    }

    @Test fun `empty refused`() {
        assertNotNull(DialGuard.validate("   "))
    }

    @Test fun `uk directory 118 refused`() {
        assertNotNull(DialGuard.validate("118118"))
    }

    // -------------------------------------------------- M12: JP mobiles

    @Test fun `japanese 090 080 070 mobiles are accepted`() {
        // The exact false positive from the code review: an ordinary
        // Japanese mobile was refused as premium-rate.
        assertNull(DialGuard.validate("090-1234-5678"))
        assertNull(DialGuard.validate("09012345678"))
        assertNull(DialGuard.validate("08012345678"))
        assertNull(DialGuard.validate("07012345678"))
    }

    @Test fun `japanese mobiles in international format are accepted`() {
        assertNull(DialGuard.validate("+81 90 1234 5678"))
        assertNull(DialGuard.validate("+819012345678"))
    }

    @Test fun `0900 is refused as premium even though it is also a JP shape`() {
        // A-27: 09001234567 is both a German 0900 premium number and a
        // Japanese 090-0123-4567 shape. The tool promises premium numbers are
        // refused outright, so the 0900 prefix is refused before the JP
        // mobile rule; +81 90… stays allowed and the dialog is the backstop.
        assertNotNull(DialGuard.validate("09001234567"))
    }

    @Test fun `german 0900 premium-rate still refused`() {
        // The M12-corrected pattern: 0900 with fewer than 8 trailing digits
        // is not a JP mobile and stays blocked.
        assertNotNull(DialGuard.validate("0900123456"))
        assertNotNull(DialGuard.validate("09001234567".dropLast(1))) // 10 digits, not JP-shaped
    }

    // ------------------------------------------------ L-2: HK 166 anchor

    @Test fun `us area codes 660-669 in international form are accepted`() {
        // The exact L-2 false positive: "1-660-…" normalized to "1660…"
        // matched the old '^166\d' prefix and was refused as HK adult.
        assertNull(DialGuard.validate("1-660-555-0123"))
        assertNull(DialGuard.validate("1-669-555-0123"))
        assertNull(DialGuard.validate("16605550123"))
        assertNull(DialGuard.validate("+1 660 555 0123"))
    }

    @Test fun `real eight-digit HK 166 adult numbers are still refused`() {
        // HK numbers are 8 digits: 166xxxxx stays blocked after the anchor.
        assertNotNull(DialGuard.validate("16681234"))
        assertNotNull(DialGuard.validate("166 812 34"))
    }

    /**
     * A-27: an 11-digit German 0900 number has the same shape as a Japanese
     * mobile and used to be accepted. The 0900 prefix is now refused first.
     */
    @Test fun `eleven-digit german 0900 is refused as premium`() {
        assertNotNull(DialGuard.validate("09001234567"))
        assertNotNull(DialGuard.validate("0900 123 4567"))
        assertNull("a Japanese 090 number is not 0900", DialGuard.validate("090-1234-5678"))
    }
}
