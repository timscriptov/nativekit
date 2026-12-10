# Combined-runtime Rustls provider regression

The fresh public Kotlin Linux gate reached ICE `connected` but remained at peer connection
`connecting` until its unchanged deadline. Its JUnit system output showed the WebRTC worker
panicking in Rustls 0.23.48 `crypto/mod.rs`: automatic CryptoProvider selection is ambiguous.
The standalone Rust loopback used only the `ring` feature and did not expose this boundary.
The combined Root dependency graph also enables `aws_lc_rs`; Cargo features are additive.

The locked dtls 0.17.3 `DTLSConn::new` uses
`rustls::client::WebPkiServerVerifier::builder`, including on the WebRTC fingerprint-verified
DTLS path. Its public Config and WebRTC SettingEngine do not expose a per-connection Rustls
provider. NativeKit therefore initializes the process default before creating the first peer,
only if no default has been installed. The fallback is the existing standalone `ring` provider.
Rustls `install_default` is atomic: an app/SDK initializer that wins a concurrent install keeps
its provider. Repeated peers and closed runtimes do not replace or reset it. Net uses an explicit
provider in its own TLS builder, so this fallback does not change Net TLS policy. No Kotlin,
C ABI, peer state, signaling, verification or media assertion changes are required.

Production adds an explicit direct dependency on the already locked `rustls = 0.23.48`, with
`default-features = false`, features `std` and `ring`. These are already DTLS dependencies on all
NativeKit native targets; no new native crypto dependency is enabled in the normal standalone
artifact. Root must add `rustls` to the `nativekit-webrtc` dependency list in its own Cargo.lock.
No runtime manifest, Rustls version, upstream DTLS code or public contract is changed here.

The nondefault `combined-runtime-crypto` feature enables `rustls/aws_lc_rs` for a Linux host
regression. Its standalone lock adds the same exact aws-lc-rs 1.19.0, aws-lc-sys 0.47.0,
dunce 1.0.5, fs_extra 1.3.0 and pkg-config 0.3.34 blocks/checksums already present in Root,
and the AWS dependency edges in rustls and rustls-webpki. No existing package versions change.
Those optional fixture dependencies are not added to normal standalone packaging. Notices were
not regenerated in this source-only lane; any distribution built with this diagnostic feature
must include the corresponding existing Root notices or rerun the notice collector.

`tests/crypto_provider.rs` is a feature-required integration test binary. Calling its explicit
Cargo test target without the feature fails instead of producing an empty successful suite.
Each of its two cases launches the same test binary in a fresh bounded child process, because
Rustls defaults cannot be reset. A completion marker and one-passed-test assertion reject an
empty or wrongly filtered child. Public C ABI jobs are bounded and joined, and runtime close
joins both created peers.

The first case deliberately catches the uninitialized verifier panic as a control, then creates
a runtime/peers through the public native ABI, verifies that the same verifier builder now
works, and checks that repeated peers/close retain one provider Arc. The second preinstalls the
AWS provider as an application choice, creates repeated public-ABI peers, exercises the verifier
builder and verifies that the exact original provider Arc remains installed after joined close.
The existing real ICE/DTLS/SRTP PCM/H264 loopback must also run with the dual-provider feature;
provider initialization by itself is not a media-conformance claim.

Root verification commands (this source worker has not executed them):

```sh
nativekit-task cargo test --manifest-path webrtc/native/Cargo.toml --locked --offline \
  --features combined-runtime-crypto --test crypto_provider -- --test-threads=1
nativekit-task cargo test --manifest-path webrtc/native/Cargo.toml --locked --offline \
  --features combined-runtime-crypto --lib -- --test-threads=1
```

Root owns resolver/compiler verification of the copied lock additions, its combined lock update,
and a fresh combined runtime build. Snapshot and independently hash that fresh combined library,
then rerun the existing `:webrtc:verifyWebRtcNativeRuntime` gate with `webrtcNativeTests=true`,
`webrtcTestRuntime` and `webrtcTestRuntimeSha256`. Do not reuse the previous failing snapshot,
increase its deadlines, suppress provider panics or change the connection/media oracles. Browser
PCM/RGBA delivery investigation is a separate driver issue and is untouched by this patch.
