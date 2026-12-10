# Navigation ownership and rendering adapters

Navigation is common Kotlin code on Android Native, Apple, Linux, Windows and Wasm. Route keys contain immutable arguments. Each stack occurrence has its own `NavEntryOwner`, ViewModel store, DI screen scope, registry, and UI state.

## Transitions and predictive back

On the host dispatcher, await `host.beginTransition()` **before** changing the navigator. Render `host.entries` and `host.retainedEntries` during the animation. Drive the lease's `updateProgress` and await `complete()` in the animation's final cleanup. Removed outgoing owners stay at least Started while the host is Started; they are destroyed after their last lease finishes. Inactive hosts still follow their host lifecycle. At most 32 transition leases may be active at once.

For platform predictive back, await `host.beginPredictiveBack()`. A null result means the root cannot go back. Render its destination and outgoing entry IDs and forward gesture progress. Cancellation awaits `cancel()` and leaves the stack unchanged. Release calls are idempotent and finish resource cleanup even if their caller is cancelled. On commit, await `commit()`; it returns false if the original stack sequence changed. After a successful commit, keep rendering the outgoing entry until the settle animation finishes, then await `complete()`. Host close finishes all leases and awaits every owner.

## Tabs and UI restoration

`NavigationTabs` owns a navigator for each stable tab key. Keep a separate host alive for each navigator. Selection changes set inactive hosts to Created and the selected host to the window's current lifecycle. This preserves independent histories and live scopes.

Capture focus using `owner.uiState.focusKey`, a stable widget key. Capture scroll using `setScrollPosition(widgetKey, NavScrollPosition(x, y))`. The UI adapter applies these values when the view is attached and focusable. Values describe widgets, not platform pointers. Before a process snapshot, call `save(routeSerializer)` on **every** tab host to flush its registry, then call `tabs.saveState(routeSerializer)`. Restore the tabs before recreating their hosts.

## Deep links

`NavDeepLink("https://example.test/chat/{id}") { match -> ... }` matches the entire scheme, authority and path. Absolute path patterns such as `/chat/{id}` are also supported. Placeholders occupy whole path segments; duplicate names, pattern query constraints and pattern fragments are rejected. Path and repeated query values are strictly decoded as UTF-8. Query `+` denotes space. Scheme and authority are case insensitive; path values are case sensitive. Fragments are validated and ignored for routing.

`navigator.openDeepLink(uri, links)` takes the first full match. The route factory returns the entire new stack, including its root. Matching, decoding and route creation finish before the atomic replacement; a malformed URI or no match returns false. Route factory failures propagate without replacing the stack. Platform URI events and transition rendering are forwarded by SDK platform/UI adapters.
