# Native dependency notice evidence

The native package stage inventories the actual compiled package IDs from the
current Cargo build. Registry inputs are checked against the exact lock entry,
cached `.crate` SHA256, optional `.cargo-checksum.json` package field, and
archive bytes for manifests, VCS metadata and copied notices. Git inputs are
checked against the locked commit and `git show` for each copied file. Local
SDK crate licenses must be present at the crate root, explicitly declared with
`license_file`, or use the SDK root MIT license for SDK-owned MIT crates.
Nested third-party notices do not independently establish a crate's own license.

When a registry package omits its own license, `registry/<name>-<version>` may
contain complete upstream license texts plus `provenance.json`. Its checksum,
crate, version, license expression, VCS commit, source URL and all payload
hashes are checked at packaging; no text is synthesized from SPDX expressions.
The existing RHI, text and image inventories use the same schema and are reused.
The committed evidence records an exact upstream revision and a byte-for-byte
match of its package manifest to the registry archive's Cargo.toml.orig. A crate
whose exact upstream evidence cannot be established remains a hard package error.

`test_inventory.py` checks the committed supplement identities, lock checksums,
path containment and file hashes without network or compiler access. It does not
establish that a native runtime was built or that every target's dependencies
have available notice evidence.
