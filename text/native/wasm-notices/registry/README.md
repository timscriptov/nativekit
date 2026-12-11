# Text Wasm registry notice audit

The actual `buildTextBrowserResources/cargo.jsonl` closure contains 47 package IDs:
one local `nativekit-text` root and 46 registry dependencies. This audit verifies
all 46 cached `.crate` archives against `text/native/Cargo.lock`, then compares
all 2084 archived files byte-for-byte (SHA-256) with Cargo's extracted packages.
The producer's depth-three LICENSE/COPYING/NOTICE search yields 89 registry legal
files. Only `harfrust 0.5.2` needs an upstream supplement; with its complete
LICENSE, the closure has 90 legal payload files. No unresolved package remains
in this captured closure. The root SDK license remains the producer's separate
input.

Evidence is in `closure-audit.json`, including every package's version, SPDX
expression, locked/archive checksum, VCS information, legal file byte lengths and
hashes. The actual input log SHA-256 is
`e02cf5ed51d114d5fcad6f03575b229ad19c372b7075d9bcce9f9baad9650538`;
the lock SHA-256 is
`52221bc32606361002470e2600a0d55c784102ac13692a89a9016d97025f4d58`.
The audit does not invoke Cargo, a compiler, or a browser, and is not a build or
runtime-test success claim. The fresh source producer and browser gate must be
rerun centrally after this notice payload is integrated.

## harfrust 0.5.2

The registry archive SHA-256 is
`9da2e5ae821f6e96664977bf974d6d6a2d6682f9ccee23e62ec1d134246845f9`.
Its `.cargo_vcs_info.json` identifies commit
`efdae3142ab76a2f1524d72cff9e3dfdc5afd7ca` and `path_in_vcs = harfrust` in
[harfbuzz/harfrust](https://github.com/harfbuzz/harfrust/tree/efdae3142ab76a2f1524d72cff9e3dfdc5afd7ca).
The official Git commit object resolves to tree `a5526bef42e5043336e0ffea7199d8029abbb38f`.

The archived `Cargo.toml.orig` is byte-identical to that commit's
[`harfrust/Cargo.toml`](https://github.com/harfbuzz/harfrust/blob/efdae3142ab76a2f1524d72cff9e3dfdc5afd7ca/harfrust/Cargo.toml).
All inherited package fields match the pinned workspace manifest, including
version `0.5.2` and license `MIT`. Every one of the 78 nongenerated packaged files
matches an official pinned Git blob; the relocated README matches the repository
root README. Cargo's generated `Cargo.toml`, `Cargo.lock` and VCS metadata are
instead bound to the exact registry archive, not falsely claimed as Git blobs.
`harfrust-0.5.2/upstream-audit.json` records each mapping and digest.

That commit contains one upstream legal file, the root
[`LICENSE`](https://github.com/harfbuzz/harfrust/blob/efdae3142ab76a2f1524d72cff9e3dfdc5afd7ca/LICENSE).
The supplied 1117-byte file is its complete, unmodified MIT license, retaining
both HarfBuzz developers and Yevhenii Reizner copyright lines. SHA-256:
`3a7c3f0b887abb7c638faf022d29257418458614c6724b120ceeffb279f9c7d2`.
`provenance.json` uses the existing `copyRegistryNotices` schema; the producer
copies this LICENSE and provenance without weakening its checksum/VCS checks.
No SPDX-derived text, moving tag, or current-HEAD license is substituted.

## Other closure packages

Their legal files already exist in the exact locked archives and the producer
copies those files. In particular, `unicode-ident` includes its complete
`LICENSE-UNICODE` in addition to MIT/Apache texts for its `AND Unicode-3.0`
expression. `memchr`'s short COPYING file identifies alternatives; its complete
LICENSE-MIT supplies the MIT alternative. No missing Unlicense text is fabricated.
`fontdb` also carries the complete public-domain dedication for its bundled test
font. Full per-package legal inventories and archive byte identity are recorded
rather than inferring content from filenames or SPDX strings alone.

## Reproduction

Run with Python 3.11+ and the same Cargo registry cache and actual producer log:

```sh
nativekit-task python3 text/native/wasm-notices/registry/audit_notices.py \
  --cargo-log /absolute/path/to/buildTextBrowserResources/cargo.jsonl
```

This default is offline: it verifies locked archives, extracted packages, stored
upstream evidence and payload hashes, then refreshes the closure report beside
this script. Add `--refresh-upstream` to recheck the official GitHub commit/tree
objects and raw manifests/README/LICENSE at the exact pinned commit. Network
responses are bounded, archives are never extracted, and output is confined to
this registry notices directory. A changed compiled closure requires a fresh
audit; this report is evidence for its recorded input log, not future dependencies.
