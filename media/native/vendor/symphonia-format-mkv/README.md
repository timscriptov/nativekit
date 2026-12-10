NativeKit carries symphonia-format-mkv 0.6.1 from crates.io with this local correction: Preserve Opus codec delay and DiscardPadding at 48 kHz sample precision, including laced blocks and seek resets. Derive exact laced packet offsets from Opus headers when container durations are absent or coarse. End unknown-size masters at the stable source boundary, while rejecting truncated headers/payloads. Upstream MPL-2.0 licensing is unchanged. Remove the patch after verifying an upstream release with equivalent behavior.

Video packets also preserve SimpleBlock key-frame flags and BlockGroup random
access status (absence of ReferenceBlock). Matroska carries presentation timing;
the demuxer does not invent a separate decode timestamp for reordered codecs.

# Symphonia MKV/WebM Demuxer

[<img alt="Docs.rs" src="https://img.shields.io/badge/docs.rs-symphonia_format_mkv-brightgreen?style=for-the-badge" height="22"/>](https://docs.rs/symphonia-format-mkv)

MKV/WebM demuxer for Project Symphonia.

> [!NOTE]
> This crate is part of Symphonia. Please use the [`symphonia`](https://crates.io/crates/symphonia) crate instead of this one directly.

## License

Symphonia is provided under the MPL v2.0 license. Please refer to the LICENSE file for more details.

## Contributing

Symphonia is a free and open-source project that welcomes contributions! To get started, please read our [Contribution Guidelines](https://github.com/pdeljanov/Symphonia/blob/main/CONTRIBUTING.md).
