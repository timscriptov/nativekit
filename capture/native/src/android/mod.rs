use crate::{Result, Shared};
use std::{path::Path, sync::Arc};
mod audio;
mod camera;

#[link(name = "camera2ndk")]
unsafe extern "C" {}

pub fn preview(shared: Arc<Shared>, rear: bool) -> Result<()> {
    if shared.finishing() {
        return Ok(());
    }
    let mut camera = camera::Camera::open(rear)?;
    shared.active();
    while !shared.finishing() {
        camera.publish(&shared)?;
        std::thread::park_timeout(std::time::Duration::from_millis(40));
    }
    Ok(())
}
pub fn record_audio(shared: Arc<Shared>, path: &Path) -> Result<()> {
    audio::record(shared, path)
}
