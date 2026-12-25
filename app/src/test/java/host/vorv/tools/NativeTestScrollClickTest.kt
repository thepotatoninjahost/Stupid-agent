package host.vorv.tools

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A long generated form can put Save below the fold. The phone test must scroll
 * the form like a person would instead of reporting the button missing.
 */
class NativeTestScrollClickTest {

    @Test
    fun scrollsUntilTheButtonIsClickable() = runBlocking {
        var scrolls = 0
        var clicks = 0
        val clicked = clickAfterScrolling(
            maxScrolls = 4,
            pause = {},
            click = {
                clicks++
                scrolls >= 2
            },
            scroll = {
                scrolls++
                true
            },
        )
        assertTrue("button became clickable after two scrolls", clicked)
        assertTrue("must have scrolled at least twice", scrolls >= 2)
        assertTrue("must retry the click after each scroll", clicks >= 3)
    }

    @Test
    fun stopsWhenTheScreenCannotScroll() = runBlocking {
        var scrolls = 0
        val clicked = clickAfterScrolling(
            maxScrolls = 4,
            pause = {},
            click = { false },
            scroll = {
                scrolls++
                false
            },
        )
        assertFalse(clicked)
        assertTrue("must not keep scrolling a screen that cannot move", scrolls == 1)
    }

    @Test
    fun doesNotScrollWhenTheButtonIsAlreadyThere() = runBlocking {
        var scrolls = 0
        val clicked = clickAfterScrolling(
            maxScrolls = 4,
            pause = {},
            click = { true },
            scroll = {
                scrolls++
                true
            },
        )
        assertTrue(clicked)
        assertTrue("an on-screen button needs no scroll", scrolls == 0)
    }
}
