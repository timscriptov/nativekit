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

- Root Gradle must add `api(project(":ui"))` and coroutine test support to webview. The generic UI
  hook draft is `/tmp/nativekit-webview-ui.patch` for root review/integration.
- `native/CMakeLists.txt` builds one real static backend and its engine dependencies. Root packaging
  owns the toolchain invocation and final application/runtime link.
- Create `nativeEmbeddedMain` depending on commonMain, consumed only by AndroidNative, Linux and
  mingwX64. Do not include it in Apple targets (appleMain already supplies the factory).
- Add `webview` cinterop from `src/nativeInterop/cinterop/webview.def`, include directory
  `src/nativeInterop/include`, and link exactly one backend into the SDK/application.
- Linux x64/arm64: compile C++17 `native/linux/WebViewGtk.cpp` against `gtk+-3.0` and
  `webkit2gtk-4.1`; link their pkg-config libraries. The SDK must supply a live `GtkFixed*` parent
  under its GTK window/overlay and a distinct renderer child native surface. This supports GTK's
  X11 and Wayland backends. Raw SDL X11/Wayland handles intentionally fail: they are not GTK
  containers. Platform GTK integration remains an explicit pending gate.
- AndroidNative arm64/x64: compile C++17 `native/android/WebViewAndroid.cpp` with the NDK. Package
  `src/androidHost/java/com/mcal/nativekit/webview/NativeKitWebView.java` in the generated SDK host.
  The host handle is `ANativeActivity*`; the SDK class loader loads the Java helper. JNI native
  callbacks use a main-looper numeric registry; removing an owner makes late calls inert.
- Windows x64: compile C++17 `native/windows/WebViewWindows.cpp` with Microsoft WebView2 SDK
  headers, link the WebView2 loader and Windows COM/User32 libraries, and initialize COM STA on the
  host UI thread. The host handle is `HWND`. A dedicated clipped child window embeds the controller.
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
