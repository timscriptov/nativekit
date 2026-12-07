use crate::Result;
use std::{
    fs::{File, OpenOptions},
    path::{Path, PathBuf},
};

/** Owns only the newly created file. Failure never truncates an existing file or removes a replacement. */
pub struct Output {
    pub file: File,
    path: PathBuf,
    committed: bool,
}
impl Output {
    pub fn create(path: &Path) -> Result<Self> {
        let file = OpenOptions::new()
            .read(true)
            .write(true)
            .create_new(true)
            .open(path)
            .map_err(|e| format!("Create recording output: {e}"))?;
        Ok(Self {
            file,
            path: path.into(),
            committed: false,
        })
    }
    pub fn commit(&mut self) -> Result<()> {
        self.file
            .sync_all()
            .map_err(|e| format!("Finalize recording output: {e}"))?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::MetadataExt;
            let own = self
                .file
                .metadata()
                .map_err(|e| format!("Read recording file identity: {e}"))?;
            let current = std::fs::symlink_metadata(&self.path)
                .map_err(|e| format!("Recording destination changed: {e}"))?;
            if own.dev() != current.dev() || own.ino() != current.ino() {
                return Err("Recording destination was replaced".into());
            }
        }
        self.committed = true;
        Ok(())
    }
}
impl Drop for Output {
    fn drop(&mut self) {
        if self.committed {
            return;
        }
        #[cfg(unix)]
        {
            use std::os::unix::fs::MetadataExt;
            if let (Ok(own), Ok(current)) =
                (self.file.metadata(), std::fs::symlink_metadata(&self.path))
            {
                if own.dev() == current.dev() && own.ino() == current.ino() {
                    let _ = std::fs::remove_file(&self.path);
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        io::Write,
        sync::atomic::{AtomicU64, Ordering},
    };
    static NEXT: AtomicU64 = AtomicU64::new(0);
    fn path() -> PathBuf {
        std::env::temp_dir().join(format!(
            "nativekit-capture-output-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ))
    }
    #[test]
    fn cancelled_output_is_removed_but_existing_or_replaced_files_are_preserved() {
        let p = path();
        std::fs::write(&p, b"original").unwrap();
        assert!(Output::create(&p).is_err());
        assert_eq!(std::fs::read(&p).unwrap(), b"original");
        std::fs::remove_file(&p).unwrap();
        {
            let mut output = Output::create(&p).unwrap();
            output.file.write_all(b"partial").unwrap();
        }
        assert!(!p.exists());
        {
            let _output = Output::create(&p).unwrap();
            std::fs::remove_file(&p).unwrap();
            std::fs::write(&p, b"replacement").unwrap();
        }
        assert_eq!(std::fs::read(&p).unwrap(), b"replacement");
        std::fs::remove_file(&p).unwrap();
        {
            let mut output = Output::create(&p).unwrap();
            output.file.write_all(b"final").unwrap();
            output.commit().unwrap();
        }
        assert_eq!(std::fs::read(&p).unwrap(), b"final");
        std::fs::remove_file(&p).unwrap();
    }

    #[test]
    fn a_replaced_destination_cannot_be_reported_as_a_successful_recording() {
        let p = path();
        let mut output = Output::create(&p).unwrap();
        output.file.write_all(b"recording").unwrap();
        std::fs::remove_file(&p).unwrap();
        std::fs::write(&p, b"replacement").unwrap();
        assert!(output.commit().is_err());
        drop(output);
        assert_eq!(std::fs::read(&p).unwrap(), b"replacement");
        std::fs::remove_file(&p).unwrap();
    }
}
