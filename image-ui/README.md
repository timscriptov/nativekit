# Image UI

`UiScope.AsyncImage(AssetSource, key, ...)` loads SDK bytes/files/network assets and
renders exact straight-alpha RGBA through the existing UiPixels/GraphicsCanvas
path. It creates no GPU cache. Loading/error slots and skeleton style are optional;
use explicit dimensions in `modifier` to keep loading layout stable. Keys must be
unique within a declarative scope and stable across reorder. Default errors draw
a static placeholder; a custom error slot can present localized failure content.

The host creates one `ImageUiOwner.open(parentUiScope, lifecycle, applicationId,
namespace, ...)`, where namespace identifies both application and account. The
owner creates the SDK AssetLoader and ImagePool. Install it in UiCompositionOwner's
coroutine context, and chain `owner.resolve(resource) ?: otherResolvers(resource)`
into the existing canvas. Dispose the scene/effects, then await the image owner's
closeAndJoin before destroying native runtimes. `dispose()` synchronously gates
publication, clears registry pixels and detaches lifecycle callbacks; the joined
path awaits outstanding acquisitions, decodes, resets and sequence cleanup. An
owned child finalizer also closes the backend on parent-window cancellation,
including cancellation before a factory result reaches its caller.
Lifecycle, composition, resolve and dispose are serialized on the owning UI
dispatcher. No application platform adapter is required.

```kotlin
AsyncImage(
    source = AssetSource.Network(url, partition = accountCredentialVersion),
    key = "avatar",
    modifier = UiModifier().width(64f).height(64f),
    contentDescription = "Profile picture",
    playback = ImagePlayback.Once,
)
```

Default policy is CacheFirst for files with an explicit revision and networks with
an explicit nonblank credential partition, and Bypass otherwise. Namespace and
partition must change when account/credentials change. An explicit policy can
choose OfflineOnly/Refresh/Bypass. Resource IDs contain only owner/slot counters;
widget keys are hashed before entering the diagnostic tree. Errors are sanitized
enums and never include URLs, headers, source objects or exception strings.

Visibility=false draws a static placeholder and does not load or animate. Effect removal/source replacement and
lifecycle stop cancel work; restart waits for prior cleanup through the composition
owner. Delayed old results cannot update a replacement generation. UI state stores
only descriptors/status, never pixel arrays. Each live registry entry retains its
pool lease until pixels are removed. Dimensions and the decoder's eight-workspace
budget are checked before bridge copies; the existing pool reservation includes
bridge/frame copies. Registry count is bounded and full owners fail immediately.
The host serializes command recording/presentation with these UI operations; it
must not retain arbitrary unbudgeted CPU snapshots in a second cache.

The common monotonic clock emits at most one update per 16ms tick and clamps zero
frame durations to 16ms. `animate=false` presents only the first frame. Once is the
honest default. Repeat(count) means total passes including the first; Forever is
explicit. These policies do not interpret embedded GIF/APNG/WebP loop metadata.
`ImageSequence.reset()`/`ImagePool.Lease.reset()` reuse the decoder handle, worker
and existing reservation. Native reset drops old codec state before rebuilding
from a shared immutable encoded allocation. Previously returned snapshots remain
valid. Missing optional ABI1 reset capability throws ImageResetUnsupportedException
and repeat widgets show ResetUnsupported; old binaries never silently claim reset.

Root registration adds `:image-ui` and retains `nk_image_decoder_reset` from the
image module's native/wasm export manifests. Fresh Wasm engine/worker resources
are required for reset support. No platform, UI or RHI source is changed here.

Common source tests cover clocked repeat, straight alpha, opaque identities,
replacement/visibility/disposal, sibling recomposition, close with late acquisition,
and rapid lifecycle stop/resume. Image tests add reset/close/cancel serialization
and real Rust still/animated reset pixels+duration. `imageUiRuntimeTests=true`
adds the actual default asset/image/renderer path using an independently generated
PNG wire fixture on a fresh native runtime or Chrome worker. No builds, compilers,
tests or device/browser execution were run in this source-only lane.
