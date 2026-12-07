#![cfg(unix)]

use nativekit_net::ffi::*;
use std::{
    ffi::c_void,
    process::Command,
    ptr,
    sync::atomic::{AtomicI32, AtomicUsize, Ordering},
    time::{Duration, Instant},
};

static HOST_SIGNALS: AtomicUsize = AtomicUsize::new(0);

extern "C" fn host_signal(_: libc::c_int) {
    HOST_SIGNALS.fetch_add(1, Ordering::Relaxed);
}

struct Observer {
    callbacks: AtomicUsize,
    raise_result: AtomicI32,
}

unsafe extern "C" fn worker_wake(data: *mut c_void) {
    let observer = unsafe { &*data.cast::<Observer>() };
    // This callback runs on the SDK worker, like its socket writes. With SIG_DFL
    // a library that leaves SIGPIPE unblocked terminates this child process.
    observer
        .raise_result
        .store(unsafe { libc::raise(libc::SIGPIPE) }, Ordering::SeqCst);
    observer.callbacks.fetch_add(1, Ordering::SeqCst);
}

fn wait(mut ready: impl FnMut() -> bool) {
    let deadline = Instant::now() + Duration::from_secs(5);
    while !ready() {
        assert!(Instant::now() < deadline, "Network ABI stalled");
        std::thread::sleep(Duration::from_millis(1));
    }
}

fn mask() -> Vec<i32> {
    let mut value = unsafe { std::mem::zeroed::<libc::sigset_t>() };
    assert_eq!(
        unsafe { libc::pthread_sigmask(0, ptr::null(), &mut value) },
        0
    );
    (1..=64)
        .map(|signal| unsafe { libc::sigismember(&value, signal) })
        .collect()
}

fn disposition() -> (usize, i32, Vec<i32>) {
    let mut action = unsafe { std::mem::zeroed::<libc::sigaction>() };
    assert_eq!(
        unsafe { libc::sigaction(libc::SIGPIPE, ptr::null(), &mut action) },
        0
    );
    (
        action.sa_sigaction as usize,
        action.sa_flags,
        (1..=64)
            .map(|signal| unsafe { libc::sigismember(&action.sa_mask, signal) })
            .collect(),
    )
}

fn child(mode: &str) {
    // Rust executables normally ignore SIGPIPE at startup. A foreign host such
    // as Kotlin/Native need not do that. Change only this isolated test child.
    let handler = match mode {
        "default" => libc::SIG_DFL,
        "custom" => host_signal as *const () as libc::sighandler_t,
        _ => panic!("Invalid signal test mode"),
    };
    assert_ne!(
        unsafe { libc::signal(libc::SIGPIPE, handler) },
        libc::SIG_ERR
    );
    let mut signal = unsafe { std::mem::zeroed::<libc::sigset_t>() };
    assert_eq!(unsafe { libc::sigemptyset(&mut signal) }, 0);
    assert_eq!(unsafe { libc::sigaddset(&mut signal, libc::SIGPIPE) }, 0);
    assert_eq!(
        unsafe { libc::pthread_sigmask(libc::SIG_UNBLOCK, &signal, ptr::null_mut()) },
        0
    );
    let original_mask = mask();
    let original_disposition = disposition();

    let observer = Box::new(Observer {
        callbacks: AtomicUsize::new(0),
        raise_result: AtomicI32::new(-1),
    });
    let config = br#"{"systemProxy":false,"maximumCalls":1}"#;
    let client = unsafe { nk_net_client_create(config.as_ptr(), config.len() as u64) };
    assert!(client > 0);
    assert_eq!(
        unsafe {
            nk_net_client_set_waker(
                client as u64,
                Some(worker_wake),
                (&*observer as *const Observer).cast_mut().cast(),
            )
        },
        0
    );
    wait(|| nk_net_client_state(client as u64) != 0);
    assert_eq!(nk_net_client_state(client as u64), 1);
    let request = br#"{"kind":"udp","address":{"host":"127.0.0.1","port":0}}"#;
    let socket =
        unsafe { nk_net_socket_open(client as u64, request.as_ptr(), request.len() as u64) };
    assert!(socket > 0);
    wait(|| unsafe { nk_net_socket_head_copy_json(socket as u64, ptr::null_mut(), 0) } > 0);
    wait(|| observer.callbacks.load(Ordering::SeqCst) != 0);
    assert_eq!(observer.raise_result.load(Ordering::SeqCst), 0);
    assert_eq!(
        HOST_SIGNALS.load(Ordering::SeqCst),
        0,
        "Worker delivered SIGPIPE to the host handler"
    );

    assert_eq!(
        mask(),
        original_mask,
        "SDK changed the caller's signal mask"
    );
    assert_eq!(
        disposition(),
        original_disposition,
        "SDK changed the process signal handler"
    );
    if mode == "custom" {
        assert_eq!(unsafe { libc::raise(libc::SIGPIPE) }, 0);
        assert_eq!(HOST_SIGNALS.load(Ordering::SeqCst), 1);
    }
    assert_eq!(nk_net_socket_cancel(socket as u64), 0);
    wait(|| nk_net_socket_finished(socket as u64) == 1);
    assert_eq!(nk_net_socket_release(socket as u64), 0);
    wait(|| nk_net_client_close(client as u64) == 0);
    assert_eq!(nk_net_client_release(client as u64), 0);
    assert_eq!(mask(), original_mask);
    assert_eq!(disposition(), original_disposition);
    assert_eq!(
        HOST_SIGNALS.load(Ordering::SeqCst),
        usize::from(mode == "custom")
    );
    println!(
        "Verified {mode} host with {} worker wakeups",
        observer.callbacks.load(Ordering::SeqCst)
    );
}

#[test]
fn worker_sigpipe_does_not_change_foreign_host_signal_policy() {
    const KEY: &str = "NATIVEKIT_NET_TEST_SIGNAL_CHILD";
    if let Ok(mode) = std::env::var(KEY) {
        child(&mode);
        return;
    }
    for mode in ["default", "custom"] {
        let output = Command::new(std::env::current_exe().unwrap())
            .args([
                "--exact",
                "worker_sigpipe_does_not_change_foreign_host_signal_policy",
                "--nocapture",
            ])
            .env(KEY, mode)
            .output()
            .unwrap();
        assert!(
            output.status.success(),
            "{mode} foreign host exited {}\n{}\n{}",
            output.status,
            String::from_utf8_lossy(&output.stdout),
            String::from_utf8_lossy(&output.stderr)
        );
        assert!(String::from_utf8_lossy(&output.stdout).contains(&format!("Verified {mode} host")));
    }
}
