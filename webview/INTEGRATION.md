# WebView source handoff

This module owns one common API, a window/coroutine owner, a common UI native-surface attachment,
WKWebView and browser implementations, and SDK native engine source. This source milestone has
not been compiled or run. Runtime packaging and fresh target/host gates are still required.

## Host contract

`WebViewHost` is an SDK coroutine-context element. The SDK supplies a UI dispatcher, thread check,
density, parent handle, UI pump and before-parent-destruction callback. `WebViewOwner` is another
context element; install it in the application window scope. `createWebView()` and
`CoroutineScope.createWebView()` inherit it. `UiScope.WebView` attaches a view through the generic
`UiScope.NativeSurface` hook; the SDK scene supplies bounds, ancestor/viewport clipping, modal
visibility and focus. Application code supplies neither native adapters nor platform handles.

The parent remains alive until `WebViewOwner.closeAndJoin()` returns. `close()` immediately hides
and detaches native views, retires script tokens and revokes userdata/callback gates. Removed views
start joined finalization immediately; the owner retains only running finalizer jobs. Native
callbacks are UI confined. Native `close`/`finished`/`destroy` separates callback revocation from
completion draining; engine libraries must remain loaded until all handles are destroyed.

## Build/packaging handoff

- The generic UI native-surface hook and window-owned lifecycle are integrated independently.
- `native/CMakeLists.txt` builds the optional **shared** `nativekit_webview` helper. Its engine
  dependencies stay in that helper; do not link its archive, import library, GTK, WebKit or C++
  dependencies into generated Native applications. Root packaging owns the toolchain/build/resource gates.
- Create `nativeEmbeddedMain` depending on commonMain, consumed only by AndroidNative, Linux and
  mingwX64. Do not include it in Apple targets (appleMain already supplies the factory).
- Add `posixEmbeddedMain` depending on `nativeEmbeddedMain`, consumed by AndroidNative and Linux only.
  mingwX64 uses its own loader actual. Apple continues to use WKWebView without this helper.
- Keep `webview` cinterop from `src/nativeInterop/cinterop/webview.def`, include directory
  `src/nativeInterop/include`, for **types/constants only**. Platform GTK interop likewise supplies
  types/constants only. Neither cinterop nor the application may carry helper/dependency linker flags.
- Linux x64/arm64: compile C++17 `native/linux/WebViewGtk.cpp` against `gtk+-3.0` and
  `webkit2gtk-4.1`; link their pkg-config libraries privately into the shared helper. The SDK must supply a live `GtkFixed*` parent
  under its GTK window/overlay and a distinct renderer child native surface. This supports GTK's
  X11 and Wayland backends. Raw SDL X11/Wayland handles intentionally fail: they are not GTK
  containers. The native GTK host helper now supplies this window/container/renderer boundary. Kotlin host integration and real rendering/input gates remain pending.
- AndroidNative arm64/x64: compile C++17 `native/android/WebViewAndroid.cpp` with the NDK. Package
  `src/androidHost/java/com/mcal/nativekit/webview/NativeKitWebView.java` in the generated SDK host.
  The host handle is `ANativeActivity*`; the SDK class loader loads the Java helper. JNI native
  callbacks use a main-looper numeric registry; removing an owner makes late calls inert.
- Windows x64: compile C++17 `native/windows/WebViewWindows.cpp` with Microsoft WebView2 SDK
  headers, link the WebView2 loader and Windows COM/User32 libraries, and initialize COM STA on the
  host UI thread. Portable COM wrappers avoid WRL/ATL; use official headers and a loader built for
  the chosen MinGW toolchain (a Microsoft-only static `.lib` is not a portable SDK input). The host handle is `HWND`. A dedicated clipped child window embeds the controller.
  The installed Microsoft Edge WebView2 runtime is required; the SDK loader and headers/libraries
  must be supplied by packaging. Kotlin/Native MinGW/header/toolchain compatibility is unverified.
- iOS/simulator and macOS arm64/x64: host is parent UIView/NSView pointer. The factory owns a clipped
  container, handles top-left scene coordinates on unflipped AppKit parents and removes it on close.
- Wasm: host `elementId` identifies the window-owned positioned DOM mount. iframe CSS clipping also
  clips pointer input. Closing removes DOM listeners and clears callback maps before pending
  JavaScript promises settle.

## Engine differences

| Backend | History | Private session | Policy callback | Script restrictions |
| --- | --- | --- | --- | --- |
| WKWebView | yes | ephemeral data store | action/main-frame/gesture | system WebKit JSON values |
| Android WebView | yes | rejected; WebView storage is process shared | WebViewClient main-frame/gesture | JSON envelope distinguishes undefined; synchronous eval |
| WebKitGTK | yes | ephemeral WebContext | action/gesture; reliable main-frame flag unavailable | JSC JSON values |
| WebView2 | yes | rejected by this backend | top-level navigation/new-window only | JSON envelope distinguishes undefined; synchronous eval |
| browser iframe | no | rejected | requested loads only; document navigations cannot be intercepted | same-origin/CSP/sandbox restrictions; promises supported |

Capabilities report private-session support, scripting, history, policy availability and reliable
main-frame metadata. A policy callback is not a security boundary: engine APIs do not expose all
subresource or frame navigation events. Browser cross-origin documents and opaque sandboxed srcdoc
cannot be inspected/evaluated; iframe-specific user agents are rejected. Native engines own pointer,
keyboard, text/IME and accessibility within the clipped system view. Apple focus observation from
hit-testing/owner transitions still needs real keyboard/IME/tab traversal validation.

## Required fresh gates

Common owner/placement tests are in commonTest. They exercise disposal, inherited scopes, immediate
removed-view finalization, delayed finalizer joining, clip coordinates, focus stability and failures.
The real GTK/WebKit integration source is `native/tests/WebViewGtkIntegration.cpp`; exit 77 means
no display. Run it under both GTK X11 and GTK Wayland hosts on x64/arm64, including input/clip/focus
checks. Android requires real/emulated arm64/x64 activity attach/rotation/destroy and JNI late-callback
checks. Windows requires fresh x64 WebView2 runtime attach/history/JS/close and COM message-pump
checks. Apple targets require main-thread attach, Retina scaling, native editor/IME/tab focus and
cancel+join on owner teardown. Browser tests must cover same-origin/cross-origin, CSP, clipped input,
modal visibility and late promises. No source entry or absent-runtime error counts as these gates.

## GTK host helper source milestone

`native/linux/nativekit_gtk_host.h` is ABI version 1. `NativeKitGtkHost.cpp` builds into the same
real native backend. GTK >= 3.24.25, WebKitGTK >= 2.40 (`webkit2gtk-4.1`), and `wayland-client`
headers/libraries are required. X11 requires an active compositor and RGBA visual. The read-only
application capability probe uses a private transparent, skip-taskbar native test window; it
allocates no application scene, device, swapchain, or persistent host. It checks display/backend,
WebKit type availability, alpha visual and two distinct native children. Actual WebProcess startup,
GPU rendering/embedding and input/IME correctness remain runtime gates, not probe results.

The GTK tree is `GtkWindow -> GtkOverlay -> renderer widget + custom native GtkFixed overlay`.
Both children own distinct native `GdkWindow`s. Wayland uses two sibling `GDK_WINDOW_SUBSURFACE`
windows, renderer created first and transparent GTK/WebKit overlay created second. X11 uses real
native child windows. The overlay's input region is the union of visible clipped WebKit container
allocations; the renderer receives all remaining pointer/touch/scroll input. Native WebKit widgets
receive their own GTK keyboard, pointer, drag and IME events. The helper connects input handlers
only to the renderer widget, preventing duplicate scene events while a native web editor is focused.
GTK renderer invalidation becomes EXPOSE events and its damage is removed so GTK cannot attach a
Cairo buffer over the external GPU swapchain. The WebKit overlay retains normal GTK painting.
GTK Wayland frame-callback tracking includes both subsurfaces; the host commits the renderer surface
while pumping so GTK animations continue when an opaque renderer covers the parent.

Create returns an unrealized host. Call `realize`, acquire a generation-tagged renderer lease, then
create the GPU surface/device/scene. Failed realization is terminal for that host. `Auto` may choose
another host only before application scene/device resources exist. Generated applications continue
to default to SDL until fresh GTK host gates pass. Realized visibility changes iconify/deiconify
rather than GTK hide/unrealize; native renderer handles stay stable for the lease. A window-manager
close request queues CLOSE and never destroys the leased surface. Unexpected unrealization emits
SURFACE_LOST and is a fatal host error; it does not silently substitute the GTK parent surface.

Pump performs at most 64 nonblocking main-context iterations. Poll returns 1 for an event, 0 when
empty and a negative status for error. Copy each UTF-8 payload before `nk_gtk_event_clear`; every
payload is caller-owned and independent of later polling/close. Queue bounds are 512 events,
64 KiB per text payload, 1 MiB queued payload, 64 active contacts and 16 clipboard requests.
Overflow emits RESET with an explicit error and retires keys/contacts/preedit; callers cancel input
and fail outstanding operations. Pointer movement, size and redraw events may coalesce. DROP carries
bounded `text/uri-list` from GTK drag acceptance; the Kotlin host validates local file URIs.

Keys carry GDK keyval and hardware keycode, normalized modifier bits, down/up/repeat and whether
`GtkIMContext.filter_keypress` consumed editing. Text is emitted only through IM commit; preedit and
delete-surrounding are separate events with an immutable session generation. Every IM start creates
a new `GtkIMMulticontext`; stop disconnects its callbacks before reset/unref. Caret coordinates are
renderer-local logical pixels, preedit cursors/delete ranges are Unicode code points, and surrounding
selection offsets are UTF-8 bytes with boundary validation. GTK3 exposes surrounding cursor rather
than an independent selection range; the helper supplies the selection end as its cursor. Password,
no-spellcheck/no-emoji and purpose hints are advisory to the installed input method. Native WebKit
focus bypasses this renderer IM context. The Kotlin host must keep its scene editing state current.

Portal parenting uses `parent_request` and PARENT_HANDLE events. X11 tokens use the actual top-level
window XID; Wayland exports the top-level through GDK's xdg-foreign integration and retains that
export until host close. Compositors without export support return an explicit error. Renderer
child IDs are never used as portal parents. Cancel portal operations before closing their host.

Clipboard reads are asynchronous CLIPBOARD events keyed by caller token. Cancellation retires the
caller's token; late event payloads are freed normally. System requests have no application callback
userdata. Close revokes the host gate first; outstanding GTK clipboard callbacks retain only a small
gate/counter. After closing all WebViews and joining them, destroy the GPU surface and release its
lease, then close the GTK host. BUSY leaves the host alive if a lease or WebKit child remains. Pump
closed hosts until `finished` before the last host unref. The SDK helper remains process-pinned. Ref/unref/wake are thread-safe;
a worker must hold a ref across wake. All GTK calls and polling stay on the creating UI thread.

`native/tests/GtkHostIntegration.cpp` contains real native-window/WebKit tests for leases, clipping,
JS evaluation, normalized keys, IM session/UTF-8 boundaries, overflow, clipboard, wake and teardown.
It must run on both actual X11 and Wayland hosts (exit 77 means unavailable and is not a pass). It
cannot prove GPU/Cairo compositor ordering, physical file dragging, touch/stylus capture, window
manager scaling, native editor tab focus or real multi-language IME candidate positioning; those
remain fresh SDK host/device integration gates. This helper milestone has not been compiled or run.

GTK API references used for the source contract:
[GDK native subsurface type](https://docs.gtk.org/gdk3/enum.WindowType.html),
[GDK invalidation handler](https://docs.gtk.org/gdk3/method.Window.set_invalidate_handler.html),
[GtkIMContext](https://docs.gtk.org/gtk3/class.IMContext.html),
[GTK3 input hints](https://docs.gtk.org/gtk3/flags.InputHints.html).

## Lazy helper ABI and packaging

The only new C ABI export in this loading change is `uint32_t nk_webview_abi_version(void)`, which
returns 1 on Android/Linux/Windows. Existing `nk_gtk_host_abi_version()` remains 1. No existing
function signature, callback, status, or struct layout changes. The exact export manifest is
`native/exports.txt`: all `nk_webview_*` entries are mandatory on each embedded target; the GTK
entries are mandatory only for Linux GTK host selection. Headers mark exports explicitly, including
Windows DLL exports. The helper uses ordinary C calling convention and 64-bit uintptr_t on the
supported Android arm64/x64, Linux arm64/x64, and Windows x64 targets.

`WebViewNativeHelper.open(path, requireGtk)` first checks version exports, then a fixed complete
symbol table before using any native opaque/struct pointers. Missing library, transitive dependency,
version or export throws `WebViewUnsupportedException`. A partial candidate with no created resources
is unloaded; a successfully validated candidate is process-pinned. There are at most eight successful
candidate paths per process; repeated opens reuse their handles. No public finalizer unloads helper
code, so late native engine jobs cannot execute into an unloaded library. Native views still revoke
callbacks immediately and join `finished` before destroy; pinning does not replace device teardown.

`WebViewHost.helperLibraryPath: String?` is an optional SDK host hint naming a helper file or directory.
The candidate list is bounded to that file/directory and then the OS basename. Desktop hosts pass the
parent of their resolved `DesktopWindowOptions.runtimePath`, including custom SDK runtime locations.
Linux basename is `libnativekit_webview.so`; Windows is `nativekit_webview.dll`. Package it beside the
SDK runtime. Android uses `libnativekit_webview.so` in the OS application native-library namespace
(nativeLibDir/APK native libraries); a supplied host hint precedes that name. Package NDK dependencies
including the matching C++ runtime as required by the selected toolchain. Java host packaging and JNI
numeric callback gates remain mandatory. No application `System.loadLibrary` or native adapter is needed.

Default SDL creates no helper handle and has no strong GTK/WebKit symbols. Selecting GTK lazily opens
this same helper and validates the GTK table before probing. `Auto` can return to SDL if helper/WebKit
prerequisites are absent before scene/device resources exist. Actual create/realize errors remain
separate probe/creation failures. GTK forwarding calls are bound to each native host pointer with a
64-host registry and removed at host unref; a later load cannot redirect an existing host to another
library. A present helper is not proof of installed WebView2 Runtime or successful WebKit subprocess
startup; failures remain explicit and actual host gates remain required.

CMake install places Unix shared libraries in `lib/`, Windows DLLs in `bin/`, and headers in `include/`.
Import/archive files are build-side inputs only. Root must remove old strong application links and
package the optional helper per target. Windows uses official WebView2 headers, compatible loader,
`ole32`, `user32`, and `uuid`. MinGW builds require Clang with MS extensions for the official
header COM UUID attributes; they do not depend on WRL or ATL. Linux helper uses GTK >=3.24.25, WebKitGTK >=2.40 (4.1 API), and
wayland-client. A MinGW cross-link and a real Windows STA/WebView2 run are still pending.

Source gates are `WebViewHelperPathsTest`, `nativeEmbeddedTest/WebViewHelperLoadingTest`, and
`native/tests/check_dynamic_loading_source.py`. Wire the new nativeEmbeddedTest set to embedded native
tests. Tests cover missing/partial/wrong-version libraries, pre-opaque GTK validation, process-pinned
ownership, fixed exports, bounded paths/handles and absence of direct calls. None were run in this
source lane. Fresh integration must additionally launch default SDL with the helper and all GTK/WebKit
libraries absent; select GTK Auto with missing WebKit and verify pre-resource fallback; then run the
real helper with views/callbacks/JS cancellation and joined host teardown on all supported targets.


## Opt-in artifact task handoff

The module now wires nativeEmbeddedMain, Android/Linux posixEmbeddedMain, and nativeEmbeddedTest.
`native/PACKAGING.md` defines explicit source build/package/validate tasks for Android arm64/x64,
Linux x64/arm64 and Windows x64, their installed prerequisites, deterministic archive contract,
local validation override and runtime-webview-<targetlowercase> Maven coordinates. The artifact
pipeline uses module-owned Gradle/Kotlin and installed CMake, with no Python generator. These tasks have
no dependency from ordinary KLIB compilation or common tests. No build, test, download or publication
was performed for this source task; root owns all actual artifact and host/device gates.
