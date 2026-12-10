//! Source-only conformance cases. Package worker does not execute these; root controls host runs.
use super::*;
use webrtc::rtp::{
    codecs::h264::H264Payloader, header::Header, packet::Packet, packetizer::Payloader,
};

#[test]
fn opus_pcm_roundtrip_and_bounded_queue() {
    let mut sender = codecs::Sender::audio().unwrap();
    let mut receiver = codecs::Receiver::new("audio/opus", 4 * 1024 * 1024).unwrap();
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
    let mut receiver = codecs::Receiver::new("video/H264", 4 * 1024 * 1024).unwrap();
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

#[tokio::test]
async fn local_ice_dtls_srtp_pcm_and_video_loopback() {
    let owner = Arc::new(Owner {
        budget: Arc::new(Budget {
            used: AtomicUsize::new(0),
            maximum: 256 * 1024 * 1024,
        }),
        options: Options {
            maximum_peers: 2,
            maximum_tracks_per_peer: 4,
            event_capacity: 128,
            maximum_encoded_frame_bytes: 4 * 1024 * 1024,
            maximum_buffer_bytes: 256 * 1024 * 1024,
        },
        peers: Default::default(),
        closed: AtomicBool::new(false),
    });
    async fn call(owner: &Arc<Owner>, value: Value) -> Value {
        owner.clone().request(value).await.unwrap()
    }
    let a = call(
        &owner,
        json!({"op":"peer","configuration":{"iceServers":[],"relayOnly":false}}),
    )
    .await["id"]
        .as_u64()
        .unwrap();
    let b = call(
        &owner,
        json!({"op":"peer","configuration":{"iceServers":[],"relayOnly":false}}),
    )
    .await["id"]
        .as_u64()
        .unwrap();
    let audio = call(&owner, json!({"op":"addAudio","peer":a})).await["id"]
        .as_str()
        .unwrap()
        .to_owned();
    let video = call(
        &owner,
        json!({"op":"addVideo","peer":a,"width":64,"height":48,"frameRate":30}),
    )
    .await["id"]
        .as_str()
        .unwrap()
        .to_owned();
    let offer = call(&owner, json!({"op":"offer","peer":a})).await;
    call(
        &owner,
        json!({"op":"localDescription","peer":a,"description":offer}),
    )
    .await;
    call(
        &owner,
        json!({"op":"remoteDescription","peer":b,"description":offer}),
    )
    .await;
    let answer = call(&owner, json!({"op":"answer","peer":b})).await;
    call(
        &owner,
        json!({"op":"localDescription","peer":b,"description":answer}),
    )
    .await;
    call(
        &owner,
        json!({"op":"remoteDescription","peer":a,"description":answer}),
    )
    .await;
    let sender = owner.peer(a).await.unwrap();
    let receiver = owner.peer(b).await.unwrap();
    let deadline = tokio::time::Instant::now() + Duration::from_secs(15);
    while sender.pc.connection_state().to_string() != "connected"
        || receiver.pc.connection_state().to_string() != "connected"
    {
        assert!(
            tokio::time::Instant::now() < deadline,
            "ICE/DTLS loopback must connect without public services"
        );
        for (from, to) in [(&sender, &receiver), (&receiver, &sender)] {
            let events = std::mem::take(&mut *lock(&from.events));
            for event in events {
                if event["type"] == "ice" {
                    let candidate = if event["candidate"].is_null() {
                        RTCIceCandidateInit::default()
                    } else {
                        serde_json::from_value(event["candidate"].clone()).unwrap()
                    };
                    to.pc.add_ice_candidate(candidate).await.unwrap();
                }
            }
        }
        tokio::time::sleep(Duration::from_millis(5)).await;
    }
    let audio = sender.locals.lock().await.get(&audio).cloned().unwrap();
    let video = sender.locals.lock().await.get(&video).cloned().unwrap();
    let pcm: Vec<f32> = (0..1920)
        .map(|i| (i as f32 * 440. * std::f32::consts::TAU / 96000.).sin() * 0.2)
        .collect();
    let rgba: Vec<u8> = (0..64 * 48).flat_map(|_| [30, 150, 210, 255]).collect();
    for _ in 0..15 {
        let samples = lock(&audio.codec).as_mut().unwrap().pcm(&pcm, 2).unwrap();
        for sample in samples {
            audio.track.write_sample(&sample).await.unwrap();
        }
        let sample = lock(&video.codec)
            .as_mut()
            .unwrap()
            .rgba(&rgba, 64, 48, 4 * 1024 * 1024)
            .unwrap();
        if let Some(sample) = sample {
            video.track.write_sample(&sample).await.unwrap();
        }
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
    loop {
        let ready = {
            let all = lock(&receiver.remote);
            let audio = all.values().any(|q| {
                q.decoder
                    .audio_ref()
                    .is_some_and(|b| b.samples.iter().any(|v| v.abs() > 0.05))
            });
            let video = all.values().any(|q| {
                q.decoder
                    .video_ref()
                    .is_some_and(|f| f.width == 64 && f.height == 48 && f.rgba[1] > 100)
            });
            audio && video
        };
        if ready {
            break;
        }
        assert!(
            tokio::time::Instant::now() < deadline,
            "Encrypted RTP must deliver decoded PCM and RGBA"
        );
        tokio::time::sleep(Duration::from_millis(10)).await;
    }
    drop(audio);
    drop(video);
    owner.close().await;
    assert_eq!(owner.budget.used.load(Ordering::Acquire), 0);
}
