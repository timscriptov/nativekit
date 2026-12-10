# SDK input policy leases

`AudioSession.acquireInputLease(): AudioInputLease` acquires microphone permission and SDK session/focus policy without opening PCM. `AudioInputLease.active: StateFlow<Boolean>` becomes false permanently when released, interrupted, deactivated, closed, or revoked by the owning window. A session admits at most 64 active/pending leases.

SDK hosts use `@AudioHostApi suspend AudioOwner.acquireInputSession(): AudioInputLease`. The facade binds permission, acquisition, and disposal to the window input epoch. It owns a small runtime/session, opens no PCM, and removes that runtime from the owner registry when the lease ends. A stopped window cancels and joins pending permission/focus work; a resumed epoch waits for prior input teardown. There is also a 64-lease window budget.

Custom `AudioSession` implementations retain source compatibility through a default typed `Unsupported` implementation. Custom leases may similarly reject SDK shutdown registration.

## External microphone shutdown

Before starting an external device, install exactly one callback with `@AudioHostApi AudioInputLease.installInputShutdown(stopInput: suspend () -> Unit): AutoCloseable`. Register while the lease is active, then check `active` again before device use. The backend must serialize start with its stop callback: a registration cannot make a later independent device start atomic with revocation.

Revocation first publishes `active=false`, cancels/joins pending acquisitions, stops owned PCM streams, invokes/joins external shutdown callbacks, then deactivates/releases native session policy. Callbacks run outside owner/session locks under `NonCancellable` in the revoking coroutine context; dispatch to the device owner queue inside the callback. A callback must stop/join its backend and must not acquire from or close its own lease, session, or audio owner; SDK reentry throws typed `InvalidInput`. Cleanup continues after callback failure and reports the failure.

Closing a registration before revocation snapshots it removes the callback. Closing it while a callback is running leaves that callback running. `lease.closeAndJoin()` always joins an in-flight callback, including after concurrent registration disposal. Normal manual shutdown can stop/join the backend first, unregister, then close the lease. A lease holds only one registration; another registration throws typed `Limit`, and registration after revocation throws typed `Closed`.

## Platform policy

On iOS, one process-wide coordinator aggregates active owners under a lock. Compatible `Automatic` playback owners promote to PlayAndRecord while an input owner is active and return to Playback after the last input owner leaves. Explicit Playback conflicts with input, and conflicting route/mixing flags produce typed `DeviceBusy`. Failed OS policy changes roll back before admitting an owner; inactive configuration never mutates other active owners. AVAudioSession remains owned by audio, including external capture input.

Android retains the SDK audio-focus broker and requests recording focus only when needed. Linux, Windows, macOS, and browser leases own input lifetime without inventing OS categories or route controls; capabilities and typed `Unsupported` remain authoritative. Browser device activation still follows browser gesture/permission restrictions. Stream input uses the same policy token and releases it after native stream teardown.

## Validation gates

Source tests cover aggregate Apple overlap/rollback, compatible configuration, permission denial/cancellation, delayed focus cancellation, lifecycle/parent cancellation, bounded repeated opens, external shutdown ordering, callback failure/reentry, and concurrent unregister/join. They have not been executed in this source lane. Root integration must compile/run common tests, then verify fresh Android focus, Apple device capture/interruption, browser permission/activation, and Linux/Windows input close matrices. Native OS permission prompts themselves may outlive cancellation; canceled callbacks cannot admit leases or mutate closed driver state.
