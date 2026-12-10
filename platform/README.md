# Application host

The SDK supplies Android, browser and Linux window hosts. Windows and macOS SDL
hosts exist in source; their launcher packaging remains under development.
An initial UIKit rendering, touch, text and accessibility host is also present
in source. iOS capture is not yet wired. Apple host and
service execution has not been validated.

`ApplicationWindow.system` exposes a common service boundary. Browser hosts
can request notification permission, show notifications, open links, select files
and receive dropped files. Android hosts open links, request notification
permission, show notifications, select documents and receive dropped files, copying
up to 16 files and 256 MiB in total into owned private cache files; Linux and
Windows desktop hosts can open links and receive dropped files through SDL;
Linux also sends notifications and selects files through desktop services over
the session D-Bus. Windows selects files through a native dialog and displays
tray notifications; MIME filters use registered file extensions. The macOS
source host uses AppKit file selection and notifications. Wayland picker dialogs currently have no exported
parent window handle. The UIKit source host supplies notification permission,
document selection and file drops with bounded temporary copies. Other host services are incomplete; unavailable operations report that
condition instead of reporting success. Browser prompts and link opening are
subject to browser permission and user-activation rules. Each selected or
delivered file is an owned random-access source and must be closed. Dropped
files are delivered to one collector through a bounded queue; excess files are
discarded and queued files are released when the window closes.

Application code implements `NativeKitApplication` in `commonMain` and receives
an `ApplicationWindow`. The window supplies its UI scene, normalized input,
coroutine scope and lifecycle. Screens call `window.setContent { ... }`; they do
not implement a graphics canvas or handle Android NDK callbacks.

The Android host owns the NativeActivity window, Rust/wgpu surface, bundled font
engine, input queue and frame callbacks. It translates touch, mouse, trackpad,
physical keyboard and controller events into the shared input API. The scene
survives surface replacement. Native surfaces close synchronously when Android
destroys them; CPU font resources remain alive until cancelled application jobs
finish on the UI looper. Pending frame and coroutine callbacks retain the code
they execute after Activity destruction.

The application Gradle plugin generates the native launcher and packages the
matching runtime, fonts and licenses. The standalone
[hello sample](../samples/hello) consumes the published SDK and contains only
common application source. See the [application setup](../README.md#android-application).

Android text fields use the SDK-owned system editor for software keyboard input,
IME composition, physical text keys and plain-text clipboard operations.
The visible field and touch selection remain in the shared UI. Snapshots carry
UTF-16 selection/composition ranges and integer session/edit identifiers; stale
IME connections cannot access another field. Pause finishes composition and
invalidates the connection. Password fields disable personalized learning and
copy/cut actions. The plugin packages this host and preserves its JNI methods
when R8 is enabled. Applications provide no Java or Android source for this.

Android and browser camera/microphone access and recording use the window-owned
[capture provider](../capture/README.md). WebView and other system services are
still pending. Geometric IME cursor-anchor updates and autofill
are not supplied by this text host.

`FileSystem.applicationData(applicationId)` uses the Android app-private system
directory. The host initializes it before `NativeKitApplication.create`, copying
the path without retaining Activity or JNI references. Screens use the common
I/O API and do not install a storage adapter.

The browser host owns its DOM canvas, Rust/wgpu context, bundled font
engine, input bindings and native text editor. It uses the same
`NativeKitApplication.create(ApplicationWindow)` screen API as Android. It handles
resizing, visual viewport changes, IME composition, asynchronous clipboard
operations, visibility, pointer/keyboard/controller input and window teardown.
Closing waits for application coroutine cleanup before releasing fonts. WebGL
surface recovery preserves the scene and application state.

The browser Gradle plugin generates the launcher and packages the versioned
renderer/text engines, fonts and licenses. A fresh public Maven-only application at `0.1.0-alpha.9`
passed WebGPU/WebGL2 presentation, pointer/text input, QR/ZIP, storage and
failed-download recovery checks. See the [browser setup](../README.md#browser-application).
A compiled target alone does not establish that every OS integration exists.

The Linux host uses the same common application class. The desktop Gradle plugin
generates the native entrypoint and installs the pinned Rust runtime, fonts and
licenses. NativeKit supplies an SDL2 window and event loop, Xlib/Wayland surface
descriptors, input/IME/clipboard handling and visibility/focus lifecycle. SDL2 is
a dynamically loaded system runtime (2.26 or newer); applications need no SDL
headers, native launcher or platform-specific application source.

An optional GTK-enabled SDK build also supplies a GTK host with separate native
renderer and WebKit overlay children. `LinuxWindowOptions.hostBackend` selects
SDL, GTK, or capability-probed Auto; SDL remains the default. Auto may fall back
only before a scene or renderer is created. GTK source and capability probing do
not establish that Wayland, input, IME, accessibility or WebKit execution has
passed host validation; those gates remain pending.

Coroutines resume on the window/GPU owner. Closing destroys the lifecycle,
cancels application work and pumps its finalizers before releasing GPU/font
resources, the window, dispatcher and system libraries. A failed initialization
releases resources acquired before the failure. Native viewport sizes follow the
actual drawable rather than browser canvas downsampling. Linux x64 has real
window/render/input/resize/teardown checks; Linux arm64 has compilation checks.
Wayland execution, physical input devices and default Linux capture are not yet
validated. See the [Linux setup](../README.md#linux-application).

Source builds regenerate the SDL2 CInterop bindings with the SDK's Kotlin/Native
compiler. Publication hosts may set `-PusePrebuiltSdlInterop=true` to consume the
same compiler-generated bindings from checksum-pinned component archives. This
mode preserves KMP's unpacked CInterop output and publication metadata. It checks
the source header, definition, compiler, ABI, architecture and payload before
replacing the derived output. Changing the header, definition or compiler requires
regenerating the component and updating its pins. Application projects need no
such flag or binding-generation task.

Linux publications carry the SDL ABI as an automatic native KLIB dependency.
Its separate Maven identity avoids classifier collisions in repository metadata;
application builds need no additional dependency or metadata rule. SDK publishers
run `:platform:verifyLinuxPublications` before publishing.
The desktop plugin also sets the executable runtime search path to `$ORIGIN/lib`,
so common QR/ZIP factories can locate the installed engine from another working
directory without configuring `LD_LIBRARY_PATH`.

A public Maven-only Linux x64 consumer at `0.1.0-alpha.19` passed window/input,
resize/state retention, QR, ZIP/CRC, storage and awaited-close checks from one
`commonMain` application. It launched outside its installation without an
application adapter or runtime path setting. The check used X11 and a software
GPU; the hardware and other OS execution limits above still apply.

The `0.1.0-alpha.11` host built a signed APK for ARM64 and x86_64 in an isolated
public Maven application with only common source. Its signature, native
entrypoints, runtime/font/license packaging and 16 KiB alignment passed
inspection. All fourteen system-text JNI methods survived R8 with their
original descriptors. Shared UI/input, editing protocol, JNI ABI and plugin
tests passed; both Android Native targets compiled. Physical Android device execution has not been verified.

Browser `Auto` selects WebGPU, WebGL 2, then Canvas 2D when neither GPU API is
available. The compatibility driver uses the same UI layout, Rust font rasterization,
input and image commands. Capabilities report `Canvas2D`; acceleration remains
unknown. Its drawable/image dimensions are limited to 4096 and 64 MiB per resource
budget. Glass uses Canvas blur/tint; GPU refraction is unavailable. An explicit
WebGPU/WebGL 2 request still reports failure instead of silently changing backend.
The host replaces an irreversibly GPU-bound canvas while retaining the window,
application state, input handlers and lifecycle before opening the fallback.
