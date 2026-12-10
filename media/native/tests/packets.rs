#![cfg(feature = "system-tests")]
use serde_json::Value;
use std::{
    fs,
    io::Cursor,
    path::{Path, PathBuf},
};
use symphonia::core::{
    common::Limit,
    formats::{FormatOptions, TrackType, probe::Hint},
    io::{MediaSourceStream, MediaSourceStreamOptions},
    meta::MetadataOptions,
};

fn fixtures() -> PathBuf {
    std::env::var_os("NATIVEKIT_VIDEO_FIXTURES")
        .expect("Run tests/fixtures-video.mjs and set NATIVEKIT_VIDEO_FIXTURES")
        .into()
}
fn reader(
    bytes: Vec<u8>,
) -> symphonia::core::errors::Result<Box<dyn symphonia::core::formats::FormatReader>> {
    let source = MediaSourceStream::new(
        Box::new(Cursor::new(bytes)),
        MediaSourceStreamOptions::default(),
    );
    symphonia::default::get_probe().probe(
        &Hint::new(),
        source,
        FormatOptions::default(),
        MetadataOptions::default(),
    )
}
fn find_atom(bytes: &[u8], tag: &[u8; 4]) -> usize {
    bytes
        .windows(4)
        .enumerate()
        .find_map(|(i, value)| {
            if value != tag || i < 4 {
                return None;
            }
            let length = u32::from_be_bytes(bytes[i - 4..i].try_into().unwrap()) as usize;
            (length >= 8 && i - 4 + length <= bytes.len()).then_some(i - 4)
        })
        .expect("fixture atom")
}

#[test]
fn video_packets_preserve_reference_timestamps_payload_and_track_configuration() {
    let directory = std::env::var_os("NATIVEKIT_VIDEO_FIXTURES")
        .expect("Run tests/fixtures-video.mjs and set NATIVEKIT_VIDEO_FIXTURES");
    let directory = Path::new(&directory);
    let mut failures = Vec::new();
    for name in [
        "bframes.mp4",
        "signed-offsets.mp4",
        "fragments.mp4",
        "signed-fragments.mp4",
        "delayed-fragments.mp4",
        "av.mp4",
        "av-fragments.mp4",
        "av-reordered-defaults.mp4",
        "vp8.webm",
        "vp9.webm",
        "bframes.mkv",
    ] {
        let run = || -> std::result::Result<(), String> {
            let reference: Value =
                serde_json::from_slice(&fs::read(directory.join(format!("{name}.json"))).unwrap())
                    .unwrap();
            let source = MediaSourceStream::new(
                Box::new(fs::File::open(directory.join(name)).unwrap()),
                MediaSourceStreamOptions::default(),
            );
            let meta = MetadataOptions::default()
                .limit_tag_bytes(Limit::Maximum(65536))
                .limit_visual_bytes(Limit::Maximum(0));
            let mut reader = symphonia::default::get_probe()
                .probe(&Hint::new(), source, FormatOptions::default(), meta)
                .map_err(|e| e.to_string())?;
            let track = reader
                .default_track(TrackType::Video)
                .ok_or("Missing video track")?;
            let id = track.id;
            let tb = track.time_base.ok_or("Missing timebase")?;
            let params = track
                .codec_params
                .as_ref()
                .and_then(|p| p.video())
                .ok_or("Missing codec configuration")?;
            if params.width != Some(160) || params.height != Some(96) {
                return Err(format!("Wrong dimensions {params:?}"));
            }
            if let Some(extra) = reference["streams"][0]["extradata"].as_str().filter(|value| !value.trim().is_empty()) {
                let hex = extra
                    .lines()
                    .filter(|line| line.as_bytes().get(8) == Some(&b':'))
                    .map(|line| line[10..].split("  ").next().unwrap().replace(' ', ""))
                    .collect::<String>();
                let expected = hex
                    .as_bytes()
                    .chunks_exact(2)
                    .map(|pair| u8::from_str_radix(std::str::from_utf8(pair).unwrap(), 16).unwrap())
                    .collect::<Vec<_>>();
                if !params
                    .extra_data
                    .iter()
                    .any(|value| value.data.as_ref() == expected)
                {
                    return Err("Codec configuration differs from independent probe".into());
                }
            }
            let timebase = format!("{}/{}", tb.numer, tb.denom);
            if reference["streams"][0]["time_base"].as_str() != Some(&timebase) {
                return Err(format!("Wrong timebase {timebase}"));
            }
            let mut count = 0;
            while let Some(packet) = reader.next_packet().map_err(|e| e.to_string())? {
                if packet.track_id != id {
                    continue;
                }
                let expected = reference["packets"].get(count).ok_or("Extra packet")?;
                if packet.key_frame != expected["key"].as_bool() {
                    return Err(format!(
                        "packet{count} key {:?} != {}",
                        packet.key_frame, expected["key"]
                    ));
                }
                if packet.pts.get() != expected["pts"].as_i64().unwrap() {
                    return Err(format!(
                        "packet{count} pts {} != {}",
                        packet.pts, expected["pts"]
                    ));
                }
                // MP4 uses an independent box timeline oracle (unshifted DTS). Matroska
                // stores presentation timestamps; FFprobe may infer decode timestamps.
                if name.ends_with(".mp4") && packet.dts.get() != expected["dts"].as_i64().unwrap() {
                    return Err(format!(
                        "packet{count} dts {} != {}",
                        packet.dts, expected["dts"]
                    ));
                }
                if let Some(duration) = expected["duration"].as_u64() {
                    if packet.dur.get() != duration {
                        return Err(format!(
                            "packet{count} duration {} != {duration}",
                            packet.dur
                        ));
                    }
                }
                let hex = expected["hex"].as_str().unwrap().as_bytes();
                let payload: Vec<u8> = hex
                    .chunks_exact(2)
                    .map(|p| u8::from_str_radix(std::str::from_utf8(p).unwrap(), 16).unwrap())
                    .collect();
                if packet.data.as_ref() != payload {
                    return Err(format!("packet{count} payload changed"));
                }
                count += 1;
            }
            if count != 30 {
                return Err(format!("Wrong packet count {count}"));
            }
            println!("MEDIA_VIDEO_PACKETS_DONE file={name} packets={count}");
            Ok(())
        };
        if let Err(error) = run() {
            println!("MEDIA_VIDEO_PACKET_FAILURE {name}: {error}");
            failures.push(format!("{name}: {error}"));
        }
    }
    assert!(failures.is_empty(), "{}", failures.join("\n"));
}

#[test]
fn mp4_seek_restarts_at_a_sync_sample_and_reports_its_presentation_time() {
    use symphonia::core::{
        formats::{SeekMode, SeekTo},
        units::Timestamp,
    };
    let root = fixtures();
    let mut seeks = 0;
    for name in [
        "bframes.mp4",
        "signed-offsets.mp4",
        "fragments.mp4",
        "signed-fragments.mp4",
        "delayed-fragments.mp4",
        "av.mp4",
        "av-fragments.mp4",
        "av-reordered-defaults.mp4",
    ] {
        let reference: Value =
            serde_json::from_slice(&fs::read(root.join(format!("{name}.json"))).unwrap()).unwrap();
        let packets = reference["packets"].as_array().unwrap();
        let first = packets
            .iter()
            .map(|p| p["pts"].as_i64().unwrap())
            .min()
            .unwrap();
        let mut format = reader(fs::read(root.join(name)).unwrap()).unwrap();
        let id = format.default_track(TrackType::Video).unwrap().id;
        // Backward and forward seeks use the same reader and span multiple fragments.
        for offset in [0, 4000, 10000, 3000, 14000, 0, 7000, 12500] {
            let target = first + offset;
            let expected = packets
                .iter()
                .filter(|p| p["key"] == true && p["pts"].as_i64().unwrap() <= target)
                .max_by_key(|p| p["pts"].as_i64().unwrap())
                .unwrap();
            let seek = format
                .seek(
                    SeekMode::Accurate,
                    SeekTo::Timestamp {
                        ts: Timestamp::new(target),
                        track_id: id,
                    },
                )
                .unwrap();
            let packet = format.next_packet().unwrap().unwrap();
            assert_eq!(
                seek.actual_ts.get(),
                expected["pts"].as_i64().unwrap(),
                "{name}, target={target}"
            );
            assert_eq!(packet.pts, seek.actual_ts);
            assert_eq!(packet.key_frame, Some(true));
            let actual_hex = packet
                .data
                .iter()
                .map(|b| format!("{b:02x}"))
                .collect::<String>();
            assert_eq!(
                actual_hex,
                expected["hex"].as_str().unwrap(),
                "{name}, target={target}"
            );
            seeks += 1;
        }
    }
    println!("MEDIA_VIDEO_SEEKS_DONE seeks={seeks}");
}

#[test]
fn interleaved_audio_video_preserves_each_track_and_decode_order() {
    use std::collections::BTreeMap;
    let root = fixtures();
    let mut total = 0;
    for name in ["av.mp4", "av-fragments.mp4", "av-reordered-defaults.mp4"] {
        let reference: Value =
            serde_json::from_slice(&fs::read(root.join(format!("{name}.json"))).unwrap()).unwrap();
        let id = |v: &Value| {
            u32::from_str_radix(v.as_str().unwrap().trim_start_matches("0x"), 16).unwrap()
        };
        let mut tracks = BTreeMap::from([
            (
                id(&reference["streams"][0]["id"]),
                (reference["packets"].as_array().unwrap().as_slice(), 0),
            ),
            (
                id(&reference["audio"]["stream"]["id"]),
                (
                    reference["audio"]["packets"].as_array().unwrap().as_slice(),
                    0,
                ),
            ),
        ]);
        let mut format = reader(fs::read(root.join(name)).unwrap()).unwrap();
        let timebases: BTreeMap<_, _> = format
            .tracks()
            .iter()
            .map(|track| (track.id, track.time_base.unwrap()))
            .collect();
        let mut previous: Option<(i128, u32)> = None;
        while let Some(packet) = format.next_packet().unwrap() {
            let (packets, index) = tracks.get_mut(&packet.track_id).expect("unexpected track");
            let expected = &packets[*index];
            *index += 1;
            assert_eq!(
                packet.pts.get(),
                expected["pts"].as_i64().unwrap(),
                "{name}"
            );
            assert_eq!(
                packet.dts.get(),
                expected["dts"].as_i64().unwrap(),
                "{name}"
            );
            assert_eq!(
                packet.dur.get(),
                expected["duration"].as_u64().unwrap(),
                "{name}"
            );
            let hex = packet
                .data
                .iter()
                .map(|b| format!("{b:02x}"))
                .collect::<String>();
            assert_eq!(hex, expected["hex"].as_str().unwrap(), "{name}");
            let tb = timebases[&packet.track_id];
            let current = (
                i128::from(packet.dts.get()) * i128::from(tb.numer.get()),
                tb.denom.get(),
            );
            if let Some(previous) = previous {
                assert!(
                    previous.0 * i128::from(current.1) <= current.0 * i128::from(previous.1),
                    "{name} decode order"
                );
            }
            previous = Some(current);
            total += 1;
        }
        for (_, (packets, index)) in tracks {
            assert_eq!(packets.len(), index, "{name}");
        }
    }
    println!("MEDIA_VIDEO_INTERLEAVE_DONE packets={total} tracks=6");
}

#[test]
fn malformed_sample_tables_fail_without_panicking_or_reading_media_forever() {
    let root = fixtures();
    let mut rejected = 0;
    for (name, tag, field, value) in [
        ("bframes.mp4", b"ctts", 8, 0x02000000),
        ("bframes.mp4", b"ctts", 8, 1),
        ("bframes.mp4", b"ctts", 12, u32::MAX),
        ("bframes.mp4", b"ctts", 16, 0),
        ("bframes.mp4", b"ctts", 16, u32::MAX),
        ("bframes.mp4", b"stss", 8, 0x01000000),
        ("bframes.mp4", b"stss", 12, u32::MAX),
        ("bframes.mp4", b"stss", 16, 0),
        ("bframes.mp4", b"stss", 20, 1),
        ("bframes.mp4", b"stss", 16, 31),
        ("fragments.mp4", b"trun", 8, 2),
        ("fragments.mp4", b"trun", 8, 0x02000000),
        ("fragments.mp4", b"trun", 12, u32::MAX),
        ("fragments.mp4", b"tfdt", 8, 0x02000000),
        ("fragments.mp4", b"tfdt", 12, u32::MAX),
        ("fragments.mp4", b"tfdt", 12, 0x7fffffff),
        ("av-reordered-defaults.mp4", b"trex", 12, 999),
    ] {
        let mut bytes = fs::read(root.join(name)).unwrap();
        let at = find_atom(&bytes, tag);
        bytes[at + field..at + field + 4].copy_from_slice(&value.to_be_bytes());
        if tag == b"tfdt" && field == 12 && value == 0x7fffffff {
            bytes[at + 16..at + 20].fill(0xff);
        }
        let run = || -> symphonia::core::errors::Result<()> {
            let mut format = reader(bytes)?;
            for _ in 0..100 {
                if format.next_packet()?.is_none() {
                    return Ok(());
                }
            }
            panic!("malformed fixture did not terminate");
        };
        assert!(
            run().is_err(),
            "accepted {name} {tag:?} field={field} value={value}"
        );
        rejected += 1;
    }
    println!("MEDIA_VIDEO_INVALID_DONE rejected={rejected}");
}
