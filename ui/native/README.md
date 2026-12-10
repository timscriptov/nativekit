# Native accessibility bridge

This module owns the UI Automation, AT-SPI, NSAccessibility and UIKit accessibility adapters.
Android uses `ui/src/androidHost/java/.../NativeKitAccessibility.java`; the browser uses its native DOM tree.

AccessKit is pinned to official commit [`ce8164ba92995cfa86005b6259115e08c8244253`](https://github.com/AccessKit/accesskit/tree/ce8164ba92995cfa86005b6259115e08c8244253):
core 0.25.1, Windows 0.35.1, Unix 0.24.0, macOS 0.27.1, iOS 0.2.1.
The pinned iOS source implements real UIKit container/element exposure through dynamic UIView subclassing.
The upstream project uses MIT OR Apache-2.0 licensing. Dependencies must be locked when integrating this crate into the runtime.

The runtime owner adds this crate and routes the seven exports listed in `include/nativekit_ui_accessibility.h`.
The Kotlin owner uses `NativeUiAccessibilityBridge.open` on its UI dispatcher, publishes snapshots,
and polls actions on each event-loop turn, including idle turns. Window/generation IDs identify one host lifetime.
Close before destroying the HWND/NSView/UIView. Windows requires installation before the first window show.
Linux window coordinates come from the host; Wayland global screen coordinates require compositor support.

OS threads only hold shared, bounded Rust snapshots and queues. They never call Kotlin userdata.
Disposal marks shared state closed and empties pending requests before dropping the platform adapter.
Late OS references see closed state. The code library stays process-pinned because those retained objects
may still execute their Rust release methods after window teardown.

Input snapshots are capped at 2 MiB /4096 declared nodes; generated text runs are capped at8192 nodes.
Action queues are capped at256 requests /2 MiB serialized payload, and native text values at256 KiB.
Text runs use the same pinned Unicode grapheme segmentation as the shaping engine and translate AccessKit
character indices back to UTF-16. Per-character screen magnifier geometry is not yet included in snapshots.

Source tests cover stable IDs, UTF-16/grapheme selection, transactional rejection, bounded queues and late references.
No compiler, test runner, device or OS execution was performed by this worker; integration and host execution remain pending.
