NativeKit carries symphonia-format-isomp4 0.6.1 from crates.io with this local correction: Convert dOps big-endian fields to the little-endian OpusHead representation. Upstream MPL-2.0 licensing is unchanged. Remove the patch after verifying an upstream release with equivalent behavior.

Additional NativeKit video-container corrections preserve signed/unsigned CTTS
and TRUN composition offsets, TFDT epochs and sync-sample flags. MP4 DTS stays on
the raw container clock; PTS includes the composition offset. Tracks interleave
by exact rational decode time, fragment defaults resolve by track ID, and video
seeks restart at an indexed sync sample. Malformed counts, versions, flags and
timestamp overflow are rejected. The independent corpus and limitations are
documented in `../../README.md`.

# Symphonia ISO/MP4 Demuxer

[<img alt="Docs.rs" src="https://img.shields.io/badge/docs.rs-symphonia_format_isomp4-brightgreen?style=for-the-badge" height="22"/>](https://docs.rs/symphonia-format-isomp4)

ISO/MP4 demuxer for Project Symphonia.

> [!NOTE]
> This crate is part of Project Symphonia. Please use the [`symphonia`](https://crates.io/crates/symphonia) crate instead of this one directly.

## License

Symphonia is provided under the MPL v2.0 license. Please refer to the LICENSE file for more details.

## Contributing

Symphonia is a free and open-source project that welcomes contributions! To get started, please read our [Contribution Guidelines](https://github.com/pdeljanov/Symphonia/blob/main/CONTRIBUTING.md).
