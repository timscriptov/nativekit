use crate::Result;
use std::{
    fs::{File, OpenOptions},
    path::{Path, PathBuf},
    sync::atomic::{AtomicU64, Ordering},
    time::{SystemTime, UNIX_EPOCH},
};
static NEXT: AtomicU64 = AtomicU64::new(0);
#[cfg(unix)]
fn same(a: &File, b: &File) -> bool {
    use std::os::unix::fs::MetadataExt;
    match (a.metadata(), b.metadata()) {
        (Ok(a), Ok(b)) => a.dev() == b.dev() && a.ino() == b.ino(),
        _ => false,
    }
}
#[cfg(windows)]
fn same(a: &File, b: &File) -> bool {
    use std::{ffi::c_void, os::windows::io::AsRawHandle};
    #[repr(C)]
    #[derive(Default)]
    struct Info {
        attributes: u32,
        creation: [u32; 2],
        access: [u32; 2],
        write: [u32; 2],
        volume: u32,
        size_high: u32,
        size_low: u32,
        links: u32,
        index_high: u32,
        index_low: u32,
    }
    #[link(name = "kernel32")]
    unsafe extern "system" {
        fn GetFileInformationByHandle(handle: *mut c_void, info: *mut Info) -> i32;
    }
    let (mut aa, mut bb) = (Info::default(), Info::default());
    unsafe {
        GetFileInformationByHandle(a.as_raw_handle(), &mut aa) != 0
            && GetFileInformationByHandle(b.as_raw_handle(), &mut bb) != 0
            && aa.volume == bb.volume
            && aa.index_high == bb.index_high
            && aa.index_low == bb.index_low
    }
}
/// The final path is created only by an atomic no-replace hard-link publication after encoder EOS.
/// Staging lives in a private sibling directory; cleanup never targets the caller's final path.
pub(super) struct Staging {
    pub file: File,
    target: PathBuf,
    directory: PathBuf,
    path: PathBuf,
}
impl Staging {
    pub fn new(target: &Path) -> Result<Self> {
        if target.file_name().is_none() {
            return Err("Recording destination has no file name".into());
        }
        match std::fs::symlink_metadata(target) {
            Ok(_) => return Err("Recording destination already exists".into()),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
            Err(e) => return Err(format!("Inspect recording destination: {e}")),
        }
        let parent = target
            .parent()
            .filter(|p| !p.as_os_str().is_empty())
            .unwrap_or(Path::new("."));
        let stamp = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_err(|_| "System clock predates the epoch")?
            .as_nanos();
        let mut last = None;
        for _ in 0..16 {
            let directory = parent.join(format!(
                ".nativekit-capture-{}-{stamp}-{}",
                std::process::id(),
                NEXT.fetch_add(1, Ordering::Relaxed)
            ));
            let mut builder = std::fs::DirBuilder::new();
            #[cfg(unix)]
            {
                use std::os::unix::fs::DirBuilderExt;
                builder.mode(0o700);
            }
            match builder.create(&directory) {
                Ok(()) => {}
                Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => {
                    last = Some(e);
                    continue;
                }
                Err(e) => return Err(format!("Create private recording staging directory: {e}")),
            }
            let path = directory.join("recording.mp4");
            match OpenOptions::new()
                .read(true)
                .write(true)
                .create_new(true)
                .open(&path)
            {
                Ok(file) => {
                    return Ok(Self {
                        file,
                        target: target.into(),
                        directory,
                        path,
                    });
                }
                Err(e) => {
                    let _ = std::fs::remove_dir(&directory);
                    return Err(format!("Create recording staging file: {e}"));
                }
            }
        }
        Err(format!("Cannot reserve private recording output: {last:?}"))
    }
    fn owns_path(&self, path: &Path) -> bool {
        if std::fs::symlink_metadata(path).is_ok_and(|m| m.file_type().is_symlink()) {
            return false;
        }
        File::open(path).is_ok_and(|file| same(&self.file, &file))
    }
    pub fn prepare(&self) -> Result<()> {
        self.file
            .sync_all()
            .map_err(|e| format!("Sync recording output: {e}"))
    }
    pub fn publish(&mut self) -> Result<()> {
        if !self.owns_path(&self.path) {
            return Err("Recording staging file was replaced".into());
        }
        // hard_link atomically fails if target already exists, including symlinks. No rename-replace.
        std::fs::hard_link(&self.path, &self.target)
            .map_err(|e| format!("Publish new recording without overwrite: {e}"))?;
        if !self.owns_path(&self.target) {
            return Err("Published recording destination was replaced".into());
        }
        Ok(())
    }
}
impl Drop for Staging {
    fn drop(&mut self) {
        if self.owns_path(&self.path) {
            let _ = std::fs::remove_file(&self.path);
        }
        let _ = std::fs::remove_dir(&self.directory);
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;
    fn target() -> PathBuf {
        std::env::temp_dir().join(format!(
            "capture-stage-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ))
    }
    #[test]
    fn publish_is_new_only_and_cancel_never_removes_replacements() {
        let target = target();
        let mut staging = Staging::new(&target).unwrap();
        staging.file.write_all(b"encoded").unwrap();
        assert!(!target.exists());
        std::fs::write(&target, b"replacement").unwrap();
        assert!(staging.publish().is_err());
        drop(staging);
        assert_eq!(std::fs::read(&target).unwrap(), b"replacement");
        std::fs::remove_file(&target).unwrap();
        let mut staging = Staging::new(&target).unwrap();
        staging.file.write_all(b"complete").unwrap();
        staging.publish().unwrap();
        drop(staging);
        assert_eq!(std::fs::read(&target).unwrap(), b"complete");
        assert!(Staging::new(&target).is_err());
        std::fs::remove_file(&target).unwrap();
    }
    #[test]
    fn a_replaced_private_staging_file_is_preserved() {
        let target = target();
        let staging = Staging::new(&target).unwrap();
        let path = staging.path.clone();
        let directory = staging.directory.clone();
        let moved = directory.join("original");
        std::fs::rename(&path, &moved).unwrap();
        std::fs::write(&path, b"replacement").unwrap();
        drop(staging);
        assert_eq!(std::fs::read(&path).unwrap(), b"replacement");
        assert!(!target.exists());
        std::fs::remove_file(path).unwrap();
        std::fs::remove_file(moved).unwrap();
        std::fs::remove_dir(directory).unwrap();
    }
}
