package io.github.baliboyish.browsai

/**
 * Abstraction over the embedded browser engine.
 * v1 uses Android WebView; keeping this boundary lets GeckoView drop in later
 * without changing the MCP contract or Go traffic layer.
 */
interface BrowserEngine {
    val currentUrl: String
    val currentTitle: String

    fun navigate(url: String): ActionOutcome
    fun goBack(): ActionOutcome
    fun goForward(): ActionOutcome
    fun reload(): ActionOutcome
    fun snapshot(
        onlyInteractive: Boolean = true,
        maxNodes: Int = 120,
        offset: Int = 0,
        viewportOnly: Boolean = false,
        onResult: (String) -> Unit,
    )
    fun click(ref: String, onResult: (ActionOutcome) -> Unit)
    fun type(ref: String, text: String, clear: Boolean = true, submit: Boolean = false, onResult: (ActionOutcome) -> Unit)
    fun scroll(direction: String, amount: Int, ref: String? = null, onResult: (ActionOutcome) -> Unit)
}

data class ActionOutcome(
    val outcome: String, // "sent" | "not_sent" | "unknown"
    val errorCode: String? = null,
    val hint: String? = null,
    val value: String? = null,
)
