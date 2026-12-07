use crate::{
    Result, Shared, lock,
    pixels::{self, Plane},
};
use ndk_sys::*;
use std::{
    ffi::{CStr, CString, c_void},
    ptr,
    sync::{
        Arc, Mutex,
        atomic::{AtomicI32, Ordering},
    },
};

struct Callbacks {
    error: AtomicI32,
    session: Mutex<usize>,
}
unsafe extern "C" fn disconnected(context: *mut c_void, _: *mut ACameraDevice) {
    if let Some(state) = unsafe { context.cast::<Callbacks>().as_ref() } {
        state.error.store(-2, Ordering::Release);
    }
}
unsafe extern "C" fn error(context: *mut c_void, _: *mut ACameraDevice, code: i32) {
    if let Some(state) = unsafe { context.cast::<Callbacks>().as_ref() } {
        state
            .error
            .store(if code == 0 { -1 } else { code }, Ordering::Release);
    }
}
unsafe extern "C" fn closed(context: *mut c_void, _: *mut ACameraCaptureSession) {
    if let Some(state) = unsafe { context.cast::<Callbacks>().as_ref() } {
        *lock(&state.session) = 0;
    }
}
unsafe extern "C" fn state(_: *mut c_void, _: *mut ACameraCaptureSession) {}
fn check(code: i32, stage: &str) -> Result<()> {
    if code == 0 {
        Ok(())
    } else {
        Err(format!("{stage} ({code})"))
    }
}

struct Metadata(*mut ACameraMetadata);
impl Drop for Metadata {
    fn drop(&mut self) {
        unsafe {
            ACameraMetadata_free(self.0);
        }
    }
}
impl Metadata {
    fn get(&self, tag: acamera_metadata_tag) -> Result<ACameraMetadata_const_entry> {
        unsafe {
            let mut entry = std::mem::zeroed();
            check(
                ACameraMetadata_getConstEntry(self.0, tag.0, &mut entry).0,
                "Read camera metadata",
            )?;
            Ok(entry)
        }
    }
}
struct CameraIds(*mut ACameraIdList);
impl Drop for CameraIds {
    fn drop(&mut self) {
        unsafe {
            ACameraManager_deleteCameraIdList(self.0);
        }
    }
}
struct Image(*mut AImage);
impl Drop for Image {
    fn drop(&mut self) {
        unsafe {
            AImage_delete(self.0);
        }
    }
}

/** All device objects stay on this worker. Device close joins Android's callback looper. */
pub struct Camera {
    manager: *mut ACameraManager,
    device: *mut ACameraDevice,
    reader: *mut AImageReader,
    request: *mut ACaptureRequest,
    target: *mut ACameraOutputTarget,
    output: *mut ACaptureSessionOutput,
    record_target: *mut ACameraOutputTarget,
    record_output: *mut ACaptureSessionOutput,
    container: *mut ACaptureSessionOutputContainer,
    callbacks: Box<Callbacks>,
    width: i32,
    height: i32,
    sensor: u32,
    front: bool,
}
impl Camera {
    pub fn open(rear: bool, recording: bool) -> Result<Self> {
        unsafe {
            let mut camera = Self {
                manager: ACameraManager_create(),
                device: ptr::null_mut(),
                reader: ptr::null_mut(),
                request: ptr::null_mut(),
                target: ptr::null_mut(),
                output: ptr::null_mut(),
                record_target: ptr::null_mut(),
                record_output: ptr::null_mut(),
                container: ptr::null_mut(),
                callbacks: Box::new(Callbacks {
                    error: AtomicI32::new(0),
                    session: Mutex::new(0),
                }),
                width: 0,
                height: 0,
                sensor: 0,
                front: false,
            };
            if camera.manager.is_null() {
                return Err("Create camera manager".into());
            }
            let mut ids = ptr::null_mut();
            check(
                ACameraManager_getCameraIdList(camera.manager, &mut ids).0,
                "Enumerate cameras",
            )?;
            if ids.is_null() {
                return Err("Camera list is unavailable".into());
            }
            let ids = CameraIds(ids);
            let count = (*ids.0).numCameras;
            if !(1..=128).contains(&count) || (*ids.0).cameraIds.is_null() {
                return Err("No camera is available".into());
            }
            let mut chosen: Option<(CString, Metadata, bool)> = None;
            for i in 0..count {
                let id = *(*ids.0).cameraIds.add(i as usize);
                if id.is_null() {
                    continue;
                }
                let mut metadata = ptr::null_mut();
                if ACameraManager_getCameraCharacteristics(camera.manager, id, &mut metadata).0 != 0
                    || metadata.is_null()
                {
                    continue;
                }
                let metadata = Metadata(metadata);
                let entry = metadata.get(acamera_metadata_tag::ACAMERA_LENS_FACING)?;
                let front = entry.count > 0 && !entry.data.u8_.is_null() && *entry.data.u8_ == 0;
                if chosen.is_none() || front != rear {
                    chosen = Some((CStr::from_ptr(id).to_owned(), metadata, front));
                    if front != rear {
                        break;
                    }
                }
            }
            let (id, metadata, front) = chosen.ok_or("No readable camera configuration")?;
            camera.front = front;
            let entry = metadata.get(acamera_metadata_tag::ACAMERA_SENSOR_ORIENTATION)?;
            if entry.count == 0 || entry.data.i32_.is_null() {
                return Err("Camera orientation is unavailable".into());
            }
            camera.sensor = (*entry.data.i32_).rem_euclid(360) as u32;
            if !matches!(camera.sensor, 0 | 90 | 180 | 270) {
                return Err("Camera orientation is invalid".into());
            }
            let entry = metadata
                .get(acamera_metadata_tag::ACAMERA_SCALER_AVAILABLE_STREAM_CONFIGURATIONS)?;
            if entry.data.i32_.is_null() || entry.count > 65536 {
                return Err("Camera stream configuration is invalid".into());
            }
            let configs = std::slice::from_raw_parts(entry.data.i32_, entry.count as usize);
            let private_sizes: Vec<(i32, i32)> = configs
                .chunks_exact(4)
                .filter(|c| c[0] == 34 && c[3] == 0)
                .map(|c| (c[1], c[2]))
                .collect();
            let mut sizes = Vec::new();
            for config in
                std::slice::from_raw_parts(entry.data.i32_, entry.count as usize).chunks_exact(4)
            {
                let (format, w, h, input) = (config[0], config[1], config[2], config[3]);
                if format == 35
                    && input == 0
                    && w >= 320
                    && h >= 240
                    && w <= 1280
                    && h <= 960
                    && w % 2 == 0
                    && h % 2 == 0
                    && (!recording || private_sizes.contains(&(w, h)))
                {
                    sizes.push((w, h));
                }
            }
            sizes.sort_by_key(|&(w, h)| if (w, h) == (640, 480) { 0 } else { w * h });
            (camera.width, camera.height) = sizes
                .first()
                .copied()
                .ok_or("No supported YUV camera stream")?;
            let context = (&mut *camera.callbacks as *mut Callbacks).cast();
            let mut callbacks = ACameraDevice_StateCallbacks {
                context,
                onDisconnected: Some(disconnected),
                onError: Some(error),
            };
            check(
                ACameraManager_openCamera(
                    camera.manager,
                    id.as_ptr(),
                    &mut callbacks,
                    &mut camera.device,
                )
                .0,
                "Open camera",
            )?;
            check(
                AImageReader_new(camera.width, camera.height, 35, 3, &mut camera.reader).0,
                "Create camera image reader",
            )?;
            Ok(camera)
        }
    }

    pub fn dimensions(&self) -> (i32, i32) {
        (self.width, self.height)
    }
    pub fn orientation(&self, display: u32) -> u32 {
        if self.front {
            (self.sensor + display) % 360
        } else {
            (self.sensor + 360 - display) % 360
        }
    }
    pub fn start(&mut self, encoder: Option<*mut ANativeWindow>) -> Result<()> {
        unsafe {
            let context = (&mut *self.callbacks as *mut Callbacks).cast();
            let mut window = ptr::null_mut();
            check(
                AImageReader_getWindow(self.reader, &mut window).0,
                "Get camera image surface",
            )?;
            check(
                ACaptureSessionOutputContainer_create(&mut self.container).0,
                "Create camera outputs",
            )?;
            check(
                ACaptureSessionOutput_create(window, &mut self.output).0,
                "Create camera output",
            )?;
            check(
                ACaptureSessionOutputContainer_add(self.container, self.output).0,
                "Add camera output",
            )?;
            check(
                ACameraDevice_createCaptureRequest(
                    self.device,
                    if encoder.is_some() {
                        ACameraDevice_request_template::TEMPLATE_RECORD
                    } else {
                        ACameraDevice_request_template::TEMPLATE_PREVIEW
                    },
                    &mut self.request,
                )
                .0,
                "Create camera request",
            )?;
            check(
                ACameraOutputTarget_create(window, &mut self.target).0,
                "Create camera target",
            )?;
            check(
                ACaptureRequest_addTarget(self.request, self.target).0,
                "Add camera target",
            )?;
            if let Some(window) = encoder {
                check(
                    ACaptureSessionOutput_create(window, &mut self.record_output).0,
                    "Create recording camera output",
                )?;
                check(
                    ACaptureSessionOutputContainer_add(self.container, self.record_output).0,
                    "Add recording camera output",
                )?;
                check(
                    ACameraOutputTarget_create(window, &mut self.record_target).0,
                    "Create recording camera target",
                )?;
                check(
                    ACaptureRequest_addTarget(self.request, self.record_target).0,
                    "Add recording camera target",
                )?;
            }
            let callbacks = ACameraCaptureSession_stateCallbacks {
                context,
                onClosed: Some(closed),
                onReady: Some(state),
                onActive: Some(state),
            };
            let mut session = lock(&self.callbacks.session);
            let mut pointer = ptr::null_mut();
            check(
                ACameraDevice_createCaptureSession(
                    self.device,
                    self.container,
                    &callbacks,
                    &mut pointer,
                )
                .0,
                "Create camera session",
            )?;
            *session = pointer as usize;
            check(
                ACameraCaptureSession_setRepeatingRequest(
                    pointer,
                    ptr::null_mut(),
                    1,
                    &mut self.request,
                    ptr::null_mut(),
                )
                .0,
                "Start camera preview",
            )?;
            drop(session);
            Ok(())
        }
    }

    pub fn publish(&mut self, shared: &Arc<Shared>) -> Result<()> {
        unsafe {
            let error = self.callbacks.error.load(Ordering::Acquire);
            if error != 0 {
                return Err(format!("Camera disconnected ({error})"));
            }
            if *lock(&self.callbacks.session) == 0 {
                return Err("Camera session closed".into());
            }
            let mut image = ptr::null_mut();
            let code = AImageReader_acquireLatestImage(self.reader, &mut image).0;
            if code == media_status_t::AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE.0 {
                return Ok(());
            }
            check(code, "Acquire camera frame")?;
            if image.is_null() {
                return Err("Camera returned an empty image".into());
            }
            let image = Image(image);
            let (mut width, mut height, mut count) = (0, 0, 0);
            check(AImage_getWidth(image.0, &mut width).0, "Read camera width")?;
            check(
                AImage_getHeight(image.0, &mut height).0,
                "Read camera height",
            )?;
            check(
                AImage_getNumberOfPlanes(image.0, &mut count).0,
                "Read camera planes",
            )?;
            if width != self.width || height != self.height || count != 3 {
                return Err("Camera frame format changed".into());
            }
            let mut planes = Vec::new();
            for i in 0..3 {
                let (mut data, mut length, mut row, mut pixel) = (ptr::null_mut(), 0, 0, 0);
                check(
                    AImage_getPlaneData(image.0, i, &mut data, &mut length).0,
                    "Read camera plane",
                )?;
                check(
                    AImage_getPlaneRowStride(image.0, i, &mut row).0,
                    "Read camera row stride",
                )?;
                check(
                    AImage_getPlanePixelStride(image.0, i, &mut pixel).0,
                    "Read camera pixel stride",
                )?;
                if data.is_null() || length <= 0 || row <= 0 || pixel <= 0 {
                    return Err("Invalid camera plane".into());
                }
                planes.push(Plane {
                    data: std::slice::from_raw_parts(data, length as usize),
                    row: row as usize,
                    pixel: pixel as usize,
                });
            }
            let display = shared.rotation.load(Ordering::Acquire) as u32;
            let rotation = self.orientation(display);
            let (w, h, rgba) = pixels::yuv_rgba(
                width as usize,
                height as usize,
                planes.try_into().map_err(|_| "Invalid camera planes")?,
                rotation,
                self.front,
            )?;
            shared.image(w, h, rgba)
        }
    }
}
impl Drop for Camera {
    fn drop(&mut self) {
        unsafe {
            {
                let session = lock(&self.callbacks.session);
                if *session != 0 {
                    let p = *session as *mut ACameraCaptureSession;
                    ACameraCaptureSession_stopRepeating(p);
                    ACameraCaptureSession_close(p);
                }
            }
            // Stops the NDK callback looper before its borrowed context is released.
            if !self.device.is_null() {
                ACameraDevice_close(self.device);
            }
            if !self.request.is_null() {
                ACaptureRequest_free(self.request);
            }
            if !self.target.is_null() {
                ACameraOutputTarget_free(self.target);
            }
            if !self.output.is_null() {
                ACaptureSessionOutput_free(self.output);
            }
            if !self.record_target.is_null() {
                ACameraOutputTarget_free(self.record_target);
            }
            if !self.record_output.is_null() {
                ACaptureSessionOutput_free(self.record_output);
            }
            if !self.container.is_null() {
                ACaptureSessionOutputContainer_free(self.container);
            }
            if !self.reader.is_null() {
                AImageReader_delete(self.reader);
            }
            if !self.manager.is_null() {
                ACameraManager_delete(self.manager);
            }
        }
    }
}
