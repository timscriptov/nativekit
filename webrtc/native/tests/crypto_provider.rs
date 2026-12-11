//! Opt-in dual-provider regression. Every case gets a clean process because Rustls defaults
//! cannot be reset. These cases enter only through the public native WebRTC C ABI.
use nativekit_webrtc::{
    nk_webrtc_close, nk_webrtc_job_poll, nk_webrtc_job_release, nk_webrtc_open, nk_webrtc_request,
};
use rustls::{client::WebPkiServerVerifier, crypto::CryptoProvider, RootCertStore};
use serde_json::{json, Value};
use std::{
    panic::{catch_unwind, AssertUnwindSafe},
    process::{Command, Stdio},
    ptr,
    sync::Arc,
    thread,
    time::{Duration, Instant},
};
const CASE_ENV: &str = "NATIVEKIT_RTC_CRYPTO_CASE";
const OPTIONS: &[u8] = br#"{"maximumPeers":2,"maximumTracksPerPeer":4,"eventCapacity":32,"maximumEncodedFrameBytes":4194304,"maximumBufferBytes":268435456}"#;

fn isolated(name: &str, body: impl FnOnce()) {
    if std::env::var(CASE_ENV).as_deref() == Ok(name) {
        body();
        println!("completed provider case: {name}");
        return;
    }
    let mut child = Command::new(std::env::current_exe().expect("test executable"))
        .args(["--exact", name, "--nocapture", "--test-threads=1"])
        .env(CASE_ENV, name)
        .env("RUST_BACKTRACE", "0") // The intentional control panic has bounded diagnostics.
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .expect("start isolated provider case");
    let deadline = Instant::now() + Duration::from_secs(35);
    loop {
        if child.try_wait().expect("poll provider case").is_some() {
            break;
        }
        if Instant::now() >= deadline {
            let _ = child.kill();
            let _ = child.wait();
            panic!("Isolated provider case timed out: {name}");
        }
        thread::sleep(Duration::from_millis(5));
    }
    let output = child.wait_with_output().expect("join provider case");
    let stdout = String::from_utf8_lossy(&output.stdout);
    let stderr = String::from_utf8_lossy(&output.stderr);
    assert!(output.status.success(), "{name}: {stdout}\n{stderr}");
    assert!(
        stdout.contains(&format!("completed provider case: {name}")),
        "Child did not execute the selected case"
    );
    assert!(
        stdout.contains("1 passed; 0 failed"),
        "Empty/filtered child suite is not success"
    );
}

fn job(id: u64) -> Value {
    assert_ne!(id, 0, "Public ABI rejected operation");
    let deadline = Instant::now() + Duration::from_secs(10);
    let value = loop {
        assert!(
            Instant::now() < deadline,
            "Public ABI provider operation did not complete"
        );
        let size = unsafe { nk_webrtc_job_poll(id, ptr::null_mut(), 0) };
        if size == -1 {
            thread::sleep(Duration::from_millis(2));
            continue;
        }
        assert!(
            (1..=1048576).contains(&size),
            "Invalid public ABI response size"
        );
        let mut bytes = vec![0; size as usize];
        assert_eq!(
            unsafe { nk_webrtc_job_poll(id, bytes.as_mut_ptr(), bytes.len()) },
            size
        );
        let reply: Value = serde_json::from_slice(&bytes).expect("public ABI JSON reply");
        assert_eq!(reply["ok"], true, "Public ABI provider operation failed");
        break reply["value"].clone();
    };
    while nk_webrtc_job_release(id) == 0 {
        assert!(
            Instant::now() < deadline,
            "Public ABI provider job did not join"
        );
        thread::sleep(Duration::from_millis(2));
    }
    value
}

struct Runtime(u64);
impl Runtime {
    fn open() -> Self {
        let id = unsafe { nk_webrtc_open(OPTIONS.as_ptr(), OPTIONS.len()) };
        assert_ne!(id, 0, "Public ABI runtime open failed");
        Self(id)
    }
    fn peer(&self) {
        let request = serde_json::to_vec(
            &json!({"op":"peer","configuration":{"iceServers":[],"relayOnly":false}}),
        )
        .unwrap();
        let peer = job(unsafe { nk_webrtc_request(self.0, request.as_ptr(), request.len()) });
        assert!(peer["id"].as_u64().is_some_and(|id| id != 0));
    }
}
impl Drop for Runtime {
    fn drop(&mut self) {
        job(nk_webrtc_close(self.0));
    }
}

#[test]
fn dual_provider_default_is_initialized_before_public_peer() {
    isolated(
        "dual_provider_default_is_initialized_before_public_peer",
        || {
            assert!(CryptoProvider::get_default().is_none());
            // Control: this is exactly the process-default verifier entry used by dtls 0.17.3.
            // With ring + aws_lc_rs it must fail before WebRTC initializes its fallback.
            let ambiguous = catch_unwind(AssertUnwindSafe(|| {
                WebPkiServerVerifier::builder(Arc::new(RootCertStore::empty()))
            }));
            assert!(
                ambiguous.is_err(),
                "Regression fixture did not reproduce dual-provider ambiguity"
            );
            assert!(CryptoProvider::get_default().is_none());
            let runtime = Runtime::open();
            runtime.peer();
            let chosen = CryptoProvider::get_default()
                .expect("WebRTC must initialize missing process provider")
                .clone();
            let _verifier = WebPkiServerVerifier::builder(Arc::new(RootCertStore::empty()));
            runtime.peer();
            assert!(Arc::ptr_eq(&chosen, CryptoProvider::get_default().unwrap()));
            drop(runtime);
            assert!(Arc::ptr_eq(&chosen, CryptoProvider::get_default().unwrap()));
        },
    );
}

#[test]
fn preinstalled_provider_is_preserved_by_public_peer() {
    isolated("preinstalled_provider_is_preserved_by_public_peer", || {
        assert!(CryptoProvider::get_default().is_none());
        rustls::crypto::aws_lc_rs::default_provider()
            .install_default()
            .expect("Install application-selected provider");
        let chosen = CryptoProvider::get_default().unwrap().clone();
        let runtime = Runtime::open();
        runtime.peer();
        assert!(Arc::ptr_eq(&chosen, CryptoProvider::get_default().unwrap()));
        let _verifier = WebPkiServerVerifier::builder(Arc::new(RootCertStore::empty()));
        runtime.peer();
        drop(runtime);
        assert!(Arc::ptr_eq(&chosen, CryptoProvider::get_default().unwrap()));
    });
}
