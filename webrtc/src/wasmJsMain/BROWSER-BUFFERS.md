# Browser WebRTC buffers

The browser driver applies one `maximumBufferBytes` ledger across all peers in
the runtime. It accounts for SDK-managed local video canvases, temporary browser
bridge copies, queued Web Audio input buffers, queued remote PCM, and remote video
canvas/readback storage. Video admission fails with `Limit`; PCM input applies
backpressure and remote PCM drops blocks if no budget is available. Removing a
track or closing its peer/runtime releases its reservations and queued sources.

This is not a process memory or GPU limit. Browser-managed WebRTC/codec buffers,
Web Audio and DOM implementation overhead, and snapshots already returned to a
caller are outside that accounting. Common code currently copies input before
calling the browser driver, so those temporary common copies also precede browser
admission. The encoded-frame size option is validated, but browser encoded-frame
ingress is explicitly unavailable rather than silently accepting frames.
