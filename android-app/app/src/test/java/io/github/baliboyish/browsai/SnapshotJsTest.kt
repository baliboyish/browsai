package io.github.baliboyish.browsai

import org.junit.Assert.assertTrue
import org.junit.Test

class SnapshotJsTest {
    @Test
    fun clampsMaxNodesAndNegativeOffset() {
        val low = SnapshotJs.buildSnapshotScript(maxNodes = 1, offset = -5, viewportOnly = true)
        assertTrue(low.contains("const limit = ${SnapshotJs.MIN_NODES};"))
        assertTrue(low.contains("const startOffset = 0;"))
        assertTrue(low.contains("const viewportOnly = true;"))

        val high = SnapshotJs.buildSnapshotScript(maxNodes = 9999, offset = 150, viewportOnly = false)
        assertTrue(high.contains("const limit = ${SnapshotJs.MAX_NODES};"))
        assertTrue(high.contains("const startOffset = 150;"))
        assertTrue(high.contains("const viewportOnly = false;"))
    }

    @Test
    fun includesShadowDomTraversalAndPaginationMetadata() {
        val script = SnapshotJs.buildSnapshotScript()
        assertTrue(script.contains("node.shadowRoot"))
        assertTrue(script.contains("total_matched: matched"))
        assertTrue(script.contains("has_more: hasMore"))
        assertTrue(script.contains("next_offset: hasMore ? nextOffset : null"))
        assertTrue(script.contains("returned: nodes.length"))
    }

    @Test
    fun preservesSensitiveInputRedaction() {
        val script = SnapshotJs.buildSnapshotScript()
        assertTrue(script.contains("'[REDACTED]'"))
        assertTrue(script.contains("cc-number"))
        assertTrue(script.contains("cc-csc"))
        assertTrue(script.contains("one-time-code"))
        assertTrue(script.contains("password"))
    }

    @Test
    fun clickScriptChecksConnectedElement() {
        val script = SnapshotJs.buildClickScript("g1_3")
        assertTrue(script.contains("!el || !el.isConnected"))
        assertTrue(script.contains("stale_ref"))
    }

    @Test
    fun includesPlaintextOnlyContentEditableAndModernAriaRoles() {
        val script = SnapshotJs.buildSnapshotScript(onlyInteractive = true)
        assertTrue(script.contains("contenteditable=\"plaintext-only\""))
        assertTrue(script.contains("[role=tab]"))
        assertTrue(script.contains("[role=combobox]"))
        assertTrue(script.contains("[role=searchbox]"))
    }

    @Test
    fun emitsReadableValueFieldWithSensitiveRedaction() {
        val script = SnapshotJs.buildSnapshotScript()
        assertTrue(script.contains("value: currentValue"))
        assertTrue(script.contains("currentValue = '[REDACTED]'"))
        assertTrue(script.contains("isContentEditable"))
        assertTrue(script.contains("isFormField"))
    }
}
