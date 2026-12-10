# Browser WebRTC buffers

The browser driver applies one `maximumBufferBytes` ledger across all peers in
the runtime. It accounts for SDK-managed local video canvases, temporary browser
bridge copies, queued Web Audio input buffers, queued remote PCM, and remote video
canvas/readback storage. Video admission fails with `Limit`; PCM input applies
backpressure and remote PCM drops blocks if no budget is available. Removing a
track or closing its peer/runtime releases its reservations and queued sources.
Scheduled PCM sources are also capped at 64 per track and 256 per runtime.

This is not a process memory or GPU limit. Browser-managed WebRTC/codec buffers,
Web Audio and DOM implementation overhead, and snapshots already returned to a
caller are outside that accounting. Input buffers are borrowed until the write
call returns; admitted browser copies are owned by the driver. The encoded-frame
size option is validated, but browser encoded-frame
ingress is explicitly unavailable rather than silently accepting frames.
