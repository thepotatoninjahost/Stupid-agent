package host.vorv.nativeapp

import android.accessibilityservice.AccessibilityService
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/**
 * The eyes and fingers the agent uses on a real app.
 *
 * An [AccessibilityService] is the only supported way for a non-rooted app to
 * read another app's screen and click its buttons. It is off by default and
 * the user turns it on in Settings — it can see what is on screen, so that
 * consent is not something this app can or should skip.
 *
 * Used for one purpose: exercising an app the agent just built and installed,
 * so "it works" means someone actually tapped through it.
 */
class UiAutomationService : AccessibilityService() {

    override fun onServiceConnected() {
        instance.set(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            e.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            val pkg = e.packageName?.toString() ?: return
            // #164: a keyboard, SystemUI or a permission controller also emits
            // window events. None of them is an app the owner switched to, and
            // recording one made native_test abort a valid run with "the
            // foreground is com.google.android.inputmethod…, it likely crashed".
            if (session.get() != null && !isAppTheOwnerCanOpen(pkg)) return
            currentPackage.set(pkg)
        }
    }

    /**
     * The apps a person can switch to have a launcher activity. A keyboard, a
     * system panel or a permission dialog does not, so a window event naming one
     * of those is not a change of foreground app.
     */
    private fun isAppTheOwnerCanOpen(pkg: String): Boolean = try {
        packageManager.getLaunchIntentForPackage(pkg) != null
    } catch (t: Throwable) {
        // Cannot tell: keep the old behaviour rather than freezing the value.
        true
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        instance.compareAndSet(this, null)
        super.onDestroy()
    }

    /**
     * Scroll the visible form forward one page. Long generated forms keep Save
     * below the fold, so the phone test scrolls like a person would before
     * deciding a button is missing.
     */
    fun scrollForward(): Boolean {
        if (!scopedToSession()) return false
        val root = rootInActiveWindow ?: return false
        val scrollable = findScrollable(root) ?: return false
        return scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
    }

    private fun findScrollable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isScrollable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val found = findScrollable(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    /** A flattened, readable picture of what is on screen right now. */
    data class Node(
        val packageName: String,
        val text: String,
        val description: String,
        val viewId: String,
        val className: String,
        val visible: Boolean,
        val enabled: Boolean,
        val clickable: Boolean,
        val editable: Boolean,
        val checkable: Boolean,
        val checked: Boolean,
    )

    /**
     * Snapshot of the active window. Bounded: an unreadable screen is better
     * than a 2 MB string that silently truncates mid-sentence.
     */
    fun snapshot(maxNodes: Int = 120): List<Node> {
        // Finding 22: an accessibility service can read whatever is on
        // screen, including a password manager. It is only ever allowed to
        // look at the app the agent just installed and opened.
        if (!scopedToSession()) return emptyList()
        val target = session.get() ?: return emptyList()
        val root = rootInActiveWindow ?: return emptyList()
        val out = ArrayList<Node>(maxNodes)
        walk(root, out, maxNodes, target)
        return out
    }

    private fun walk(node: AccessibilityNodeInfo?, out: MutableList<Node>, max: Int, target: String) {
        if (node == null || out.size >= max) return
        val pkg = node.packageName?.toString().orEmpty()
        val visible = node.isVisibleToUser
        // A-64: a window can host views from more than one package (an IME,
        // a system dialog) and a tree carries off-screen nodes. Only nodes
        // that belong to the app under test and are actually visible count.
        if (nodeInSession(pkg, target, visible)) {
            out += Node(
                packageName = pkg,
                text = node.text?.toString().orEmpty(),
                description = node.contentDescription?.toString().orEmpty(),
                viewId = node.viewIdResourceName.orEmpty(),
                className = node.className?.toString().orEmpty(),
                visible = visible,
                enabled = node.isEnabled,
                clickable = node.isClickable,
                editable = node.isEditable,
                checkable = node.isCheckable,
                checked = node.isChecked,
            )
        }
        for (i in 0 until node.childCount) {
            if (out.size >= max) return
            walk(node.getChild(i), out, max, target)
        }
    }

    /** Clicks the first node whose text, description or id matches. */
    fun click(lookup: Lookup): Boolean {
        val pkg = session.get() ?: return false
        val node = find(lookup) ?: return false
        var target: AccessibilityNodeInfo? = node
        // Many UI trees put the label on a child of the clickable container.
        while (target != null && !target.isClickable) target = target.parent
        val action = target ?: return false
        // A-64: never act on an off-screen or disabled view, and never leave
        // the app under test by climbing into another window's decor.
        if (!nodeInSession(action.packageName?.toString(), pkg, action.isVisibleToUser)) return false
        if (!canClick(action.isVisibleToUser, action.isEnabled, action.isClickable)) return false
        return action.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    /** Types into the matching editable field. */
    fun type(lookup: Lookup, text: String): Boolean {
        val node = find(lookup) ?: return false
        // A-64: text goes only into a field the user could actually edit.
        if (!canType(node.isEditable, node.isVisibleToUser, node.isEnabled)) return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun exists(lookup: Lookup): Boolean = find(lookup) != null

    private fun find(lookup: Lookup): AccessibilityNodeInfo? {
        if (!scopedToSession()) return null
        val target = session.get() ?: return null
        val root = rootInActiveWindow ?: return null
        // Id lookups are precise and cheap: try them first.
        if (lookup.viewId != null) {
            root.findAccessibilityNodeInfosByViewId(lookup.viewId)
                .firstOrNull { nodeInSession(it.packageName?.toString(), target, it.isVisibleToUser) }
                ?.let { return it }
        }
        val candidates = buildList {
            if (lookup.text != null) addAll(root.findAccessibilityNodeInfosByText(lookup.text))
        }.filter { nodeInSession(it.packageName?.toString(), target, it.isVisibleToUser) }
        if (lookup.text != null) {
            // A sentence may contain the button label ("...then tap Save.").
            // Prefer the node whose own label IS the wanted words.
            bestLabelMatch(lookup.text, lookup.exact, candidates) { node ->
                listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
            }?.let { return it }
        }
        // Fall back to a full scan for descriptions the API does not index.
        return if (lookup.text == null) null else firstMatching(root, lookup, target, exactOnly = true)
            ?: if (lookup.exact) null else firstMatching(root, lookup, target, exactOnly = false)
    }

    private fun firstMatching(
        node: AccessibilityNodeInfo?,
        lookup: Lookup,
        target: String,
        exactOnly: Boolean,
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        if (nodeInSession(node.packageName?.toString(), target, node.isVisibleToUser)) {
            val t = node.text?.toString().orEmpty()
            val d = node.contentDescription?.toString().orEmpty()
            val h = if (node.isEditable) node.hintText?.toString().orEmpty() else ""
            val needle = lookup.text ?: ""
            val hit = labelMatches(t, needle, exactOnly) || labelMatches(d, needle, exactOnly) ||
                (node.isEditable && labelMatches(h, needle, exactOnly))
            if (hit) return node
        }
        for (i in 0 until node.childCount) {
            firstMatching(node.getChild(i), lookup, target, exactOnly)?.let { return it }
        }
        return null
    }

    /**
     * True only while a test session is open AND the app under test is the
     * one in front. Anything else — Settings, the launcher, another app the
     * user switched to — reads as an empty screen.
     */
    private fun scopedToSession(): Boolean = allowsRead(session.get(), currentPackage.get())

    /** What to look for: any of text, description or view id. */
    data class Lookup(
        val text: String? = null,
        val viewId: String? = null,
        val exact: Boolean = false,
    )

    companion object {
        private val instance = AtomicReference<UiAutomationService?>(null)
        private val currentPackage = AtomicReference<String?>(null)
        private val session = AtomicReference<String?>(null)

        val isEnabled: Boolean get() = instance.get() != null

        /**
         * Android button themes can upper-case a label on screen ("New note"
         * is drawn as "NEW NOTE"). Screen matching ignores case so a test
         * step named from the app's own title still finds that label.
         */
        internal fun labelMatches(actual: String?, wanted: String, exact: Boolean): Boolean {
            if (actual == null) return false
            return if (exact) actual.equals(wanted, ignoreCase = true) else actual.contains(wanted, ignoreCase = true)
        }

        /**
         * A substring lookup must still prefer an item whose label equals the
         * wanted words. "Fill in the fields below, then tap Save." is not the
         * Save button, even though it contains "Save".
         */
        internal fun <T> bestLabelMatch(
            wanted: String,
            exact: Boolean,
            items: List<T>,
            labels: (T) -> List<String>,
        ): T? {
            fun isExact(item: T) = labels(item).any { labelMatches(it, wanted, true) }
            fun isLoose(item: T) = labels(item).any { labelMatches(it, wanted, false) }
            if (exact) return items.firstOrNull(::isExact)
            return items.firstOrNull(::isExact) ?: items.firstOrNull(::isLoose)
        }

        fun foregroundPackage(): String? = currentPackage.get()

        /**
         * Starts a test session for [pkg]. Until [endSession], the service
         * reports and taps nothing that is not [pkg].
         */
        fun beginSession(pkg: String) = session.set(pkg)

        fun endSession() = session.set(null)

        fun sessionTargetForTest(): String? = session.get()

        /** The rule itself, kept pure so it can be pinned by a plain unit test. */
        internal fun allowsRead(target: String?, foreground: String?): Boolean =
            target != null && target == foreground

        /** A-64: a node counts only if it is the tested app's and on screen. */
        internal fun nodeInSession(nodePackage: String?, target: String?, visible: Boolean): Boolean =
            target != null && nodePackage == target && visible

        /** A-64: clicking needs a view the user could actually press. */
        internal fun canClick(visible: Boolean, enabled: Boolean, clickable: Boolean): Boolean =
            visible && enabled && clickable

        /** A-64: typing needs a field the user could actually edit. */
        internal fun canType(editable: Boolean, visible: Boolean, enabled: Boolean): Boolean =
            editable && visible && enabled

        /** Null when the service is not enabled by the user. */
        fun service(): UiAutomationService? = instance.get()

        suspend fun awaitScreen(timeoutMs: Long = 5_000): List<Node>? {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val nodes = service()?.snapshot()
                if (!nodes.isNullOrEmpty()) return nodes
                kotlinx.coroutines.delay(250)
            }
            return null
        }
    }
}
