# Renderer Wasm registry notices

The captured renderer source build's `cargo.jsonl` has 72 distinct compiled
packages: the local `nativekit-renderer` root and 71 registry packages. Comparing
those registry packages with their locked cached crate archives and extracted
Cargo manifests found one compiled package with no packaged license document:
`profiling 1.0.18` (`MIT OR Apache-2.0`). Its complete alternatives are supplied
in `profiling-1.0.18/` from the exact release commit recorded in the crate's
`.cargo_vcs_info.json`.

The registry archive SHA-256 matches `renderer/Cargo.lock`:
`3d595e54a326bc53c1c197b32d295e14b169e3cfeaa8dc82b529f947fba6bcf5`. The archive
VCS metadata pins commit `8271551172eb6fa4cba47369aedd93790c623df9`, path
`profiling`, in [aclysma/profiling](https://github.com/aclysma/profiling/tree/8271551172eb6fa4cba47369aedd93790c623df9).
That release commit's tree contains root `LICENSE-MIT` and `LICENSE-APACHE`;
their Git blob IDs and SHA-256 hashes are in `profiling-1.0.18/upstream-audit.json`.
The archived `Cargo.toml.orig` has the same SHA-256 as the pinned upstream
`profiling/Cargo.toml`, which declares version `1.0.18` and `MIT OR Apache-2.0`.

## Reproduction

With the same Cargo registry cache and captured renderer build log, verify the
source and payload identities with:

```sh
nativekit-task sha256sum \
  /home/desktop/.cargo/registry/cache/index.crates.io-1949cf8c6b5b557f/profiling-1.0.18.crate \
  rhi/native/wasm-notices/registry/profiling-1.0.18/LICENSE-MIT \
  rhi/native/wasm-notices/registry/profiling-1.0.18/LICENSE-APACHE
nativekit-task git hash-object \
  rhi/native/wasm-notices/registry/profiling-1.0.18/LICENSE-MIT \
  rhi/native/wasm-notices/registry/profiling-1.0.18/LICENSE-APACHE
```

Expected SHA-256 values, in order, are the registry checksum above,
`c8167fdeeed46d3f244d3f85c5bf998ce889343691c32be2c61a8bc4b5c08333`, and
`10d30a673cd5e9349bdc02aeb48f14b3386d27d0da32df8f0a555d4aa16aa551`.
Expected Git blob IDs are `6a84e059ad8b43e03c2b06bc2af4dc1d8442808d` and
`139dce95d473c201a8561ef17536314d8b8cda65`.

The captured build log SHA-256 is
`155d76b1ab10333a919572cd03a1ac0b63c3cc3c8b9b3a57bacffbde51adce56`; its lock
SHA-256 is `de65fa1554be371b6436fdd912095cae84bd9fae6deba3556ded66c953c6023e`.
The supplement is tied to those captured inputs; a changed compiled closure
requires a fresh legal-file audit. This notice audit does not claim a new build,
packaging run, or browser test.
