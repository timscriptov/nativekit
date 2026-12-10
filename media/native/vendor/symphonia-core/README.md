NativeKit carries symphonia-core 0.6.1 from crates.io with two local changes in src/io/media_source_stream.rs: saturate distant buffered seeks at isize::MAX before falling back to an absolute seek; cap the u64 retained-history length before converting to usize. These avoid 32-bit Wasm panics and truncation for large byte sources. Regression tests are in that module. Packet and PacketRef additionally retain optional container key-frame metadata through cloning and borrowing; constructors default to unspecified. The upstream MPL-2.0 license remains in LICENSE. Remove patches when verified upstream releases provide equivalent behavior.

Upstream crate checksum = "01c412864d599d4750d0c3d684d7e093ec05e5309681ef5252cc1096a437f6e0"

# Symphonia Core

[<img alt="Docs.rs" src="https://img.shields.io/badge/docs.rs-symphonia_core-brightgreen?style=for-the-badge" height="22"/>](https://docs.rs/symphonia-core)

Core structs, traits, helpers, and more for Project Symphonia.

> [!NOTE]
> This crate should only be used if developing Project Symphonia decoders and demuxers. For other use cases please use the [`symphonia`](https://crates.io/crates/symphonia) crate.

## License

Symphonia is provided under the MPL v2.0 license. Please refer to the LICENSE file for more details.

## Contributing

Symphonia is a free and open-source project that welcomes contributions! To get started, please read our [Contribution Guidelines](https://github.com/pdeljanov/Symphonia/blob/main/CONTRIBUTING.md).
