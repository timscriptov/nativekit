//! Source-only conformance cases. Package worker does not execute these; root controls host runs.
use super::*;
use webrtc::rtp::{
    codecs::h264::H264Payloader, header::Header, packet::Packet, packetizer::Payloader,
};

fn test_budget(maximum: usize) -> Arc<Budget> {
    Arc::new(Budget {
        used: AtomicUsize::new(0),
        maximum,
    })
}

#[test]
fn opus_pcm_roundtrip_and_bounded_queue() {
    let mut sender = codecs::Sender::audio().unwrap();
    let mut receiver =
        codecs::Receiver::new("audio/opus", 4 * 1024 * 1024, test_budget(32 * 1024 * 1024))
            .unwrap();
    for block in 0..12u16 {
        let input: Vec<f32> = (0..960)
            .map(|i| {
                ((i as f32 + block as f32 * 960.) * 440. * std::f32::consts::TAU / 48000.).sin()
                    * 0.25
            })
            .collect();
        let packets = sender.pcm(&input, 1).unwrap();
        assert_eq!(packets.len(), 1);
        receiver
            .push(Packet {
                header: Header {
                    sequence_number: block,
                    timestamp: block as u32 * 960,
                    ..Default::default()
                },
                payload: packets[0].data.clone(),
            })
            .unwrap();
    }
    let mut count = 0;
    while let Some(block) = receiver.audio_ref() {
        assert_eq!(block.samples.len(), 1920);
        assert!(block.samples.iter().all(|v| v.is_finite() && v.abs() <= 1.));
        let energy = block.samples.iter().map(|v| v * v).sum::<f32>() / block.samples.len() as f32;
        assert!(energy > 0.005 && energy < 0.08);
        assert!(block.dropped > 0);
        receiver.drop_audio();
        count += 1;
    }
    assert_eq!(
        count, 4,
        "Receiver must retain only its bounded recent audio blocks"
    );
}
#[test]
fn h264_rgba_rtp_roundtrip() {
    let mut sender = codecs::Sender::video(64, 48, 30).unwrap();
    let mut receiver =
        codecs::Receiver::new("video/H264", 4 * 1024 * 1024, test_budget(32 * 1024 * 1024))
            .unwrap();
    let mut payloader = H264Payloader::default();
    let mut sequence = 0u16;
    let rgba: Vec<u8> = (0..64 * 48)
        .flat_map(|i| {
            if i % 64 < 32 {
                [210, 40, 30, 255]
            } else {
                [20, 170, 60, 255]
            }
        })
        .collect();
    for n in 0..4 {
        if let Some(sample) = sender.rgba(&rgba, 64, 48, 4 * 1024 * 1024).unwrap() {
            let packets = payloader.payload(1200, &sample.data).unwrap();
            for (i, payload) in packets.iter().enumerate() {
                receiver
                    .push(Packet {
                        header: Header {
                            sequence_number: sequence,
                            timestamp: n * 3000,
                            marker: i + 1 == packets.len(),
                            ..Default::default()
                        },
                        payload: payload.clone(),
                    })
                    .unwrap();
                sequence = sequence.wrapping_add(1);
            }
        }
    }
    let frame = receiver
        .video_ref()
        .expect("Real H264 decoder must produce RGBA");
    assert_eq!((frame.width, frame.height), (64, 48));
    assert_eq!(frame.rgba.len(), rgba.len());
    let error = frame
        .rgba
        .iter()
        .zip(&rgba)
        .enumerate()
        .filter(|(i, _)| i % 4 != 3)
        .map(|(_, (&a, &b))| (a as f64 - b as f64).abs())
        .sum::<f64>()
        / (64. * 48. * 3.);
    assert!(
        error < 25.,
        "Independent colored-frame pixel oracle: {error}"
    );
    receiver.drop_video();
    assert!(receiver.video_ref().is_none());
}
async fn job_value(id: u64) -> Value {
    assert_ne!(id, 0);
    let timeout = tokio::time::Instant::now() + Duration::from_secs(10);
    loop {
        assert!(
            tokio::time::Instant::now() < timeout,
            "C ABI job did not complete"
        );
        let size = unsafe { nk_webrtc_job_poll(id, std::ptr::null_mut(), 0) };
        if size == -1 {
            tokio::time::sleep(Duration::from_millis(2)).await;
            continue;
        }
        assert!(size > 0);
        let mut bytes = vec![0; size as usize];
        assert_eq!(
            unsafe { nk_webrtc_job_poll(id, bytes.as_mut_ptr(), bytes.len()) },
            size
        );
        let value: Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(value["ok"], true, "{value}");
        while nk_webrtc_job_release(id) == 0 {
            tokio::task::yield_now().await
        }
        return value["value"].clone();
    }
}
#[tokio::test]
async fn ffi_runtime_close_drains_owned_jobs() {
    let options=br#"{"maximumPeers":2,"maximumTracksPerPeer":4,"eventCapacity":32,"maximumEncodedFrameBytes":4194304,"maximumBufferBytes":268435456}"#;
    let runtime = unsafe { nk_webrtc_open(options.as_ptr(), options.len()) };
    assert_ne!(runtime, 0);
    let request = br#"{"op":"peer","configuration":{"iceServers":[],"relayOnly":false}}"#;
    let peer = job_value(unsafe { nk_webrtc_request(runtime, request.as_ptr(), request.len()) })
        .await["id"]
        .as_u64()
        .unwrap();
    let owner = owner(runtime).unwrap();
    let owned = owner.peer(peer).await.unwrap();
    job_value(nk_webrtc_close(runtime)).await;
    assert!(owned.closed.load(Ordering::Acquire));
    assert!(owner.peers.lock().await.is_empty());
    assert_eq!(owner.budget.used.load(Ordering::Acquire), 0);
    assert!(!lock(owners()).contains_key(&runtime));
    assert!(lock(jobs()).values().all(|j| j.runtime != runtime));
}

async fn ffi_request(runtime: u64, value: Value) -> Value {
    let bytes = serde_json::to_vec(&value).unwrap();
    job_value(unsafe { nk_webrtc_request(runtime, bytes.as_ptr(), bytes.len()) }).await
}

#[tokio::test]
async fn passive_decoded_answer_filters_video_while_rtp_preserves_vp8() {
    let options = br#"{"maximumPeers":3,"maximumTracksPerPeer":4,"eventCapacity":32,"maximumEncodedFrameBytes":4194304,"maximumBufferBytes":33554432}"#;
    let runtime = unsafe { nk_webrtc_open(options.as_ptr(), options.len()) };
    assert_ne!(runtime, 0);
    let caps = ffi_request(runtime, json!({"op":"capabilities"})).await;
    assert_eq!(caps["receiveModes"], json!(["automatic","decoded","rtp"]));
    let sender = ffi_request(runtime, json!({"op":"peer","configuration":{"iceServers":[],"relayOnly":false}})).await["id"].as_u64().unwrap();
    let track = ffi_request(runtime, json!({"op":"addEncoded","peer":sender,"codec":"video/VP8"})).await["id"].as_str().unwrap().to_owned();
    let offer = ffi_request(runtime, json!({"op":"offer","peer":sender})).await;
    let section = video_section_for_track(&offer, &track);
    let mid = video_section_mid(section).to_owned();
    assert!(section.lines().any(|line| line.to_ascii_lowercase().contains(" vp8/90000")));
    for mode in ["decoded", "rtp"] {
        let receiver = ffi_request(runtime, json!({"op":"peer","configuration":{"iceServers":[],"relayOnly":false,"receiveMode":mode}})).await["id"].as_u64().unwrap();
        ffi_request(runtime, json!({"op":"remoteDescription","peer":receiver,"description":offer})).await;
        let answer = ffi_request(runtime, json!({"op":"answer","peer":receiver})).await;
        let video = video_section_for_mid(&answer, &mid);
        if mode == "decoded" { assert_h264_section(video); }
        else { assert!(video.lines().any(|line|line.to_ascii_lowercase().contains(" vp8/90000"))); }
        job_value(nk_webrtc_peer_close(runtime, receiver)).await;
    }
    job_value(nk_webrtc_close(runtime)).await;
}
fn assert_decoded_offer_codecs(description: &Value) {
    let sdp = description["sdp"].as_str().expect("Missing offer SDP");
    let mut kind = "";
    let mut audio = false;
    let mut opus_parameters = false;
    let mut video = false;
    let mut h264_packetization_one = false;
    for line in sdp.lines() {
        if line.starts_with("m=audio ") { kind = "audio"; }
        else if line.starts_with("m=video ") { kind = "video"; }
        else if line.starts_with("m=") { kind = ""; }
        if let Some(value) = line.strip_prefix("a=rtpmap:") {
            let codec = value.split_whitespace().nth(1).unwrap_or("").to_ascii_lowercase();
            match kind {
                "audio" => { assert!(codec.starts_with("opus/48000/"), "Unexpected decoded audio codec"); audio = true; }
                "video" => { assert!(codec.starts_with("h264/90000"), "Unexpected decoded video codec"); video = true; }
                _ => {}
            }
        }
        if kind == "video" && line.starts_with("a=fmtp:") && line.contains("packetization-mode=1") && line.contains("profile-level-id=") {
            h264_packetization_one = true;
        }
        if kind == "audio" && line.starts_with("a=fmtp:") && line.contains("minptime=10") && line.contains("useinbandfec=1") {
            opus_parameters = true;
        }
    }
    assert!(audio && video && opus_parameters && h264_packetization_one, "Decoded codec offer is incomplete");
    for section in sdp.split("\nm=").skip(1).filter_map(|s| s.strip_prefix("video ")) {
        assert_h264_section(section);
    }
}

fn video_section_for_track<'a>(offer: &'a Value, track: &str) -> &'a str {
    let sdp = offer["sdp"].as_str().expect("Missing offer SDP");
    let marker = format!("msid:nativekit {track}");
    sdp.split("\nm=")
        .skip(1)
        .filter_map(|section| section.strip_prefix("video "))
        .find(|section| section.contains(&marker))
        .expect("Video sender m-line is missing")
}
fn video_section_mid(section: &str) -> &str {
    section.lines().find_map(|line| line.trim().strip_prefix("a=mid:"))
        .expect("Video m-line has no mid")
}
fn video_section_for_mid<'a>(offer: &'a Value, mid: &str) -> &'a str {
    let sdp = offer["sdp"].as_str().expect("Missing offer SDP");
    sdp.split("\nm=").skip(1).filter_map(|section| section.strip_prefix("video "))
        .find(|section| video_section_mid(section) == mid)
        .expect("Retained video m-line is missing")
}
fn assert_h264_section(section: &str) {
    let codecs: Vec<_> = section.lines().filter_map(|line| {
        let mut fields = line.strip_prefix("a=rtpmap:")?.split_whitespace();
        Some((fields.next()?, fields.next()?))
    }).collect();
    assert!(!codecs.is_empty() && codecs.iter().all(|(_,codec)| codec.eq_ignore_ascii_case("H264/90000")), "Raw video m-line advertised an unsupported codec");
    for (payload, _) in codecs {
        let prefix = format!("a=fmtp:{payload} ");
        let fmtp = section.lines().find_map(|line| line.strip_prefix(&prefix)).expect("H264 payload has no fmtp");
        assert_supported_h264_fmtp(fmtp);
    }
    assert!(section.lines().any(|line| line.starts_with("a=rtcp-fb:") && line.contains("nack")), "H264 feedback disappeared");
}
fn assert_supported_h264_fmtp(fmtp: &str) {
    let parameters: Vec<_> = fmtp.split(';').filter_map(|part| part.trim().split_once('='))
        .map(|(key,value)| (key.trim(), value.trim())).collect();
    assert!(parameters.iter().any(|(key,value)| key.eq_ignore_ascii_case("packetization-mode") && *value == "1"), "H264 payload must use packetization mode 1");
    let profile = parameters.iter().find(|(key,_)| key.eq_ignore_ascii_case("profile-level-id"))
        .map(|(_,value)| *value).expect("H264 payload has no profile");
    assert!(profile.len() == 6 && profile.bytes().all(|c| c.is_ascii_hexdigit()) &&
        (profile[..4].eq_ignore_ascii_case("4200") || profile[..4].eq_ignore_ascii_case("42e0")), "H264 payload profile is not supported by the raw encoder");
}
async fn negotiate_codec_offer(runtime: u64, sender: u64, offer: &Value) {
    let receiver = ffi_request(runtime, json!({"op":"peer","configuration":{"iceServers":[],"relayOnly":false}})).await["id"].as_u64().unwrap();
    ffi_request(runtime, json!({"op":"localDescription","peer":sender,"description":offer})).await;
    ffi_request(runtime, json!({"op":"remoteDescription","peer":receiver,"description":offer})).await;
    let answer = ffi_request(runtime, json!({"op":"answer","peer":receiver})).await;
    ffi_request(runtime, json!({"op":"localDescription","peer":receiver,"description":answer})).await;
    ffi_request(runtime, json!({"op":"remoteDescription","peer":sender,"description":answer})).await;
}
async fn negotiated_sender_codecs(runtime: u64, peer: u64, track: &str) -> Vec<webrtc::rtp_transceiver::rtp_codec::RTCRtpCodecParameters> {
    let owner = owner(runtime).unwrap();
    let peer = owner.peer(peer).await.unwrap();
    let sender = peer.locals.lock().await.get(track).unwrap().sender.clone();
    sender.get_parameters().await.rtp_parameters.codecs
}

#[tokio::test]
async fn encoded_vp8_passthrough_remains_available_in_offers() {
    let options = br#"{"maximumPeers":2,"maximumTracksPerPeer":4,"eventCapacity":32,"maximumEncodedFrameBytes":4194304,"maximumBufferBytes":33554432}"#;
    let runtime = unsafe { nk_webrtc_open(options.as_ptr(), options.len()) };
    assert_ne!(runtime, 0);
    let peer = ffi_request(
        runtime,
        json!({"op":"peer","configuration":{"iceServers":[],"relayOnly":false}}),
    )
    .await["id"]
        .as_u64()
        .unwrap();
    let raw = ffi_request(
        runtime,
        json!({"op":"addVideo","peer":peer,"width":64,"height":48,"frameRate":30}),
    )
    .await["id"]
        .as_str()
        .unwrap()
        .to_owned();
    let initial = ffi_request(runtime, json!({"op":"offer","peer":peer})).await;
    assert_h264_section(video_section_for_track(&initial, &raw));
    let raw_mid = video_section_mid(video_section_for_track(&initial, &raw)).to_owned();
    ffi_request(runtime, json!({"op":"removeTrack","peer":peer,"track":raw})).await;
    let encoded = ffi_request(runtime, json!({"op":"addEncoded","peer":peer,"codec":"video/VP8"})).await["id"].as_str().unwrap().to_owned();
    let offer = ffi_request(runtime, json!({"op":"offer","peer":peer})).await;
    assert_h264_section(video_section_for_mid(&offer, &raw_mid));
    assert!(
        video_section_for_track(&offer, &encoded)
            .lines()
            .any(|line| line.to_ascii_lowercase().contains(" vp8/90000")),
        "Encoded VP8 offer disappeared after removing a raw track"
    );
    negotiate_codec_offer(runtime, peer, &offer).await;
    assert!(negotiated_sender_codecs(runtime, peer, &encoded).await.iter().any(|codec| codec.capability.mime_type.eq_ignore_ascii_case("video/vp8")), "Negotiated encoded sender lost VP8");
    job_value(nk_webrtc_close(runtime)).await;
}

#[tokio::test]
async fn raw_h264_offer_remains_filtered_after_encoded_vp8_removal() {
    let options = br#"{"maximumPeers":2,"maximumTracksPerPeer":4,"eventCapacity":32,"maximumEncodedFrameBytes":4194304,"maximumBufferBytes":33554432}"#;
    let runtime = unsafe { nk_webrtc_open(options.as_ptr(), options.len()) };
    assert_ne!(runtime, 0);
    let peer = ffi_request(runtime, json!({"op":"peer","configuration":{"iceServers":[],"relayOnly":false}})).await["id"].as_u64().unwrap();
    let encoded = ffi_request(runtime, json!({"op":"addEncoded","peer":peer,"codec":"video/VP8"})).await["id"].as_str().unwrap().to_owned();
    let initial = ffi_request(runtime, json!({"op":"offer","peer":peer})).await;
    assert!(video_section_for_track(&initial, &encoded).lines().any(|line| line.to_ascii_lowercase().contains(" vp8/90000")));
    let encoded_mid = video_section_mid(video_section_for_track(&initial, &encoded)).to_owned();
    ffi_request(runtime, json!({"op":"removeTrack","peer":peer,"track":encoded})).await;
    let raw = ffi_request(runtime, json!({"op":"addVideo","peer":peer,"width":64,"height":48,"frameRate":30})).await["id"].as_str().unwrap().to_owned();
    let offer = ffi_request(runtime, json!({"op":"offer","peer":peer})).await;
    assert_h264_section(video_section_for_track(&offer, &raw));
    assert!(video_section_for_mid(&offer, &encoded_mid).lines().any(|line| line.to_ascii_lowercase().contains(" vp8/90000")), "Encoded recvonly m-line lost VP8");
    negotiate_codec_offer(runtime, peer, &offer).await;
    let codecs = negotiated_sender_codecs(runtime, peer, &raw).await;
    assert!(!codecs.is_empty() && codecs.iter().all(|codec| codec.capability.mime_type.eq_ignore_ascii_case("video/h264")), "Negotiated raw sender codec changed");
    for codec in &codecs { assert_supported_h264_fmtp(&codec.capability.sdp_fmtp_line); }
    job_value(nk_webrtc_close(runtime)).await;
}
fn ffi_events(runtime: u64, peer: u64) -> Vec<Value> {
    let mut events = Vec::new();
    for _ in 0..256 {
        let size = unsafe { nk_webrtc_event(runtime, peer, std::ptr::null_mut(), 0) };
        if size == 0 {
            return events;
        }
        assert!((1..=1048576).contains(&size), "Invalid public event length");
        let mut bytes = vec![0; size as usize];
        let copied = unsafe { nk_webrtc_event(runtime, peer, bytes.as_mut_ptr(), bytes.len()) };
        // State coalescing may replace the head between peek/copy. A larger event remains queued.
        if copied > bytes.len() as i64 {
            continue;
        }
        assert!(copied > 0);
        let event: Value = serde_json::from_slice(&bytes[..copied as usize]).unwrap();
        assert_ne!(
            event["type"], "error",
            "Public peer event failure: {}",
            event["kind"]
        );
        events.push(event);
    }
    panic!("Public event queue did not drain within its bounded capacity");
}
#[tokio::test]
async fn local_ice_dtls_srtp_pcm_and_video_loopback() {
    // Match the public Kotlin caller exactly; 256MiB previously hid a fixed 1920x1920
    // receiver reservation that could never fit a 64x48 stream into this owner budget.
    let options = br#"{"maximumPeers":2,"maximumTracksPerPeer":4,"eventCapacity":256,"maximumEncodedFrameBytes":4194304,"maximumBufferBytes":33554432}"#;
    let runtime = unsafe { nk_webrtc_open(options.as_ptr(), options.len()) };
    assert_ne!(runtime, 0);
    let owned = owner(runtime).unwrap();
    let a = ffi_request(
        runtime,
        json!({"op":"peer","configuration":{"iceServers":[],"relayOnly":false}}),
    )
    .await["id"]
        .as_u64()
        .unwrap();
    let b = ffi_request(
        runtime,
        json!({"op":"peer","configuration":{"iceServers":[],"relayOnly":false}}),
    )
    .await["id"]
        .as_u64()
        .unwrap();
    let audio = ffi_request(runtime, json!({"op":"addAudio","peer":a})).await["id"]
        .as_str()
        .unwrap()
        .to_owned();
    let video = ffi_request(
        runtime,
        json!({"op":"addVideo","peer":a,"width":64,"height":48,"frameRate":30}),
    )
    .await["id"]
        .as_str()
        .unwrap()
        .to_owned();
    let offer = ffi_request(runtime, json!({"op":"offer","peer":a})).await;
    assert_decoded_offer_codecs(&offer);
    ffi_request(
        runtime,
        json!({"op":"localDescription","peer":a,"description":offer}),
    )
    .await;
    ffi_request(
        runtime,
        json!({"op":"remoteDescription","peer":b,"description":offer}),
    )
    .await;
    let answer = ffi_request(runtime, json!({"op":"answer","peer":b})).await;
    ffi_request(
        runtime,
        json!({"op":"localDescription","peer":b,"description":answer}),
    )
    .await;
    ffi_request(
        runtime,
        json!({"op":"remoteDescription","peer":a,"description":answer}),
    )
    .await;
    let mut remote_audio = None;
    let mut remote_video = None;
    let deadline = tokio::time::Instant::now() + Duration::from_secs(15);
    loop {
        for (from, to) in [(a, b), (b, a)] {
            for event in ffi_events(runtime, from) {
                if from == b && event["type"] == "track" {
                    let id = event["track"].as_str().unwrap().to_owned();
                    if event["kind"] == "audio" {
                        remote_audio = Some(id);
                    } else if event["kind"] == "video" {
                        remote_video = Some(id);
                    }
                }
                if event["type"] == "ice" {
                    ffi_request(
                        runtime,
                        json!({"op":"ice","peer":to,"candidate":event["candidate"]}),
                    )
                    .await;
                }
            }
        }
        let sender = ffi_request(runtime, json!({"op":"state","peer":a})).await;
        let receiver = ffi_request(runtime, json!({"op":"state","peer":b})).await;
        if sender["connection"] == "connected" && receiver["connection"] == "connected" {
            break;
        }
        assert!(
            tokio::time::Instant::now() < deadline,
            "Public ABI ICE/DTLS must connect without public services"
        );
        tokio::time::sleep(Duration::from_millis(5)).await;
    }
    let mut heard = false;
    let mut seen = false;
    let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
    for block in 0..100 {
        let mut pcm: Vec<f32> = (0..960)
            .map(|i| ((i + block * 960) as f32 * 440. * std::f32::consts::TAU / 48000.).sin() * 0.2)
            .collect();
        let job = unsafe {
            nk_webrtc_write_audio(
                runtime,
                a,
                audio.as_ptr(),
                audio.len(),
                pcm.as_ptr(),
                pcm.len(),
                1,
            )
        };
        pcm.fill(0.); // Public ABI must own input before returning an asynchronous job.
        assert_eq!(job_value(job).await, true);
        let mut rgba: Vec<u8> = (0..64 * 48).flat_map(|_| [30, 150, 210, 255]).collect();
        let job = unsafe {
            nk_webrtc_write_video(
                runtime,
                a,
                video.as_ptr(),
                video.len(),
                rgba.as_ptr(),
                rgba.len(),
                64,
                48,
            )
        };
        rgba.fill(0);
        job_value(job).await;
        for event in ffi_events(runtime, b) {
            if event["type"] == "track" {
                let id = event["track"].as_str().unwrap().to_owned();
                if event["kind"] == "audio" {
                    remote_audio = Some(id);
                } else if event["kind"] == "video" {
                    remote_video = Some(id);
                }
            }
        }
        ffi_events(runtime, a);
        if let Some(track) = &remote_audio {
            let mut bytes = vec![0u8; 32 + 5760 * 2 * 4];
            let size = unsafe {
                nk_webrtc_read_audio(
                    runtime,
                    b,
                    track.as_ptr(),
                    track.len(),
                    bytes.as_mut_ptr(),
                    bytes.len(),
                )
            };
            if size > 0 {
                assert!((32..=bytes.len() as i64).contains(&size));
                assert_eq!(u32::from_le_bytes(bytes[0..4].try_into().unwrap()), 2);
                assert_eq!(u32::from_le_bytes(bytes[4..8].try_into().unwrap()), 48000);
                let count = u32::from_le_bytes(bytes[24..28].try_into().unwrap()) as usize;
                assert_eq!(size as usize, 32 + count * 4);
                let samples: Vec<f32> = bytes[32..size as usize]
                    .chunks_exact(4)
                    .map(|v| f32::from_le_bytes(v.try_into().unwrap()))
                    .collect();
                assert!(samples.iter().all(|v| v.is_finite() && v.abs() <= 1.));
                heard |= samples.iter().any(|v| v.abs() > 0.05);
            }
        }
        if let Some(track) = &remote_video {
            let mut bytes = vec![0u8; 16 + 64 * 48 * 4];
            let size = unsafe {
                nk_webrtc_read_video(
                    runtime,
                    b,
                    track.as_ptr(),
                    track.len(),
                    bytes.as_mut_ptr(),
                    bytes.len(),
                )
            };
            if size > 0 {
                assert_eq!(size as usize, bytes.len());
                assert_eq!(u32::from_le_bytes(bytes[0..4].try_into().unwrap()), 64);
                assert_eq!(u32::from_le_bytes(bytes[4..8].try_into().unwrap()), 48);
                assert!(bytes[16..].chunks_exact(4).all(|p| p[0].abs_diff(30) < 25
                    && p[1].abs_diff(150) < 25
                    && p[2].abs_diff(210) < 25));
                seen = true;
            }
        }
        assert!(owned.budget.used.load(Ordering::Acquire) <= 33554432);
        if heard && seen {
            break;
        }
        assert!(
            tokio::time::Instant::now() < deadline,
            "Public ABI encrypted RTP must deliver decoded PCM/RGBA within 32MiB"
        );
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    assert!(
        heard && seen,
        "Public ABI decoder did not produce both media kinds"
    );
    job_value(nk_webrtc_close(runtime)).await;
    assert!(owned.closed.load(Ordering::Acquire));
    assert!(owned.peers.lock().await.is_empty());
    assert_eq!(owned.budget.used.load(Ordering::Acquire), 0);
    assert!(lock(jobs()).values().all(|job| job.runtime != runtime));
}
