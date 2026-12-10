//! Media Foundation/D3D11. COM and all transform calls stay on one MTA owner thread.
#![allow(non_snake_case)]
use crate::video_avc::AvcConfig;
use crate::video_decoder::{HardwarePreference, VideoBackend, VideoFrame, VideoFrameOptions};
use crate::video_pixels::{Converter, Plane, Profile};
use crate::{ErrorKind, MediaError, Result, VideoInfo, VideoPacket};
use std::{
    collections::VecDeque,
    mem::ManuallyDrop,
    ptr,
    sync::{Arc, Condvar, Mutex, mpsc},
    thread::{self, JoinHandle},
    time::Duration,
};
use windows::{
    Win32::{
        Foundation::{FreeLibrary, HMODULE},
        Graphics::{
            Direct3D::D3D_DRIVER_TYPE_HARDWARE, Direct3D11::*, Dxgi::Common::DXGI_FORMAT_NV12,
        },
        Media::MediaFoundation::*,
        System::{
            Com::*,
            LibraryLoader::{GetProcAddress, LOAD_LIBRARY_SEARCH_SYSTEM32, LoadLibraryExW},
        },
    },
    core::{GUID, HRESULT, Interface, PCSTR, w},
};

// Media Foundation is optional on Windows N/server installations. Keeping these
// entry points behind LoadLibrary avoids preventing Root/audio/IO from loading.
struct MfLibrary(HMODULE);
unsafe impl Send for MfLibrary {}
unsafe impl Sync for MfLibrary {}
impl Drop for MfLibrary {
    fn drop(&mut self) {
        unsafe {
            let _ = FreeLibrary(self.0);
        }
    }
}
struct MfApi {
    startup: unsafe extern "system" fn(u32, u32) -> HRESULT,
    shutdown: unsafe extern "system" fn() -> HRESULT,
    media_type: unsafe extern "system" fn(*mut *mut std::ffi::c_void) -> HRESULT,
    sample: unsafe extern "system" fn(*mut *mut std::ffi::c_void) -> HRESULT,
    memory: unsafe extern "system" fn(u32, *mut *mut std::ffi::c_void) -> HRESULT,
    aligned: unsafe extern "system" fn(u32, u32, *mut *mut std::ffi::c_void) -> HRESULT,
    manager: unsafe extern "system" fn(*mut u32, *mut *mut std::ffi::c_void) -> HRESULT,
    enumerate: unsafe extern "system" fn(
        GUID,
        u32,
        *const MFT_REGISTER_TYPE_INFO,
        *const MFT_REGISTER_TYPE_INFO,
        *mut *mut Option<IMFActivate>,
        *mut u32,
    ) -> HRESULT,
    _library: MfLibrary,
}
static MF_API: std::sync::OnceLock<Result<MfApi>> = std::sync::OnceLock::new();
impl MfApi {
    fn load() -> Result<Self> {
        unsafe {
            let library = MfLibrary(
                LoadLibraryExW(w!("mfplat.dll"), None, LOAD_LIBRARY_SEARCH_SYSTEM32).map_err(
                    |_| MediaError::new(ErrorKind::Unsupported, "Media Foundation is unavailable"),
                )?,
            );
            unsafe fn symbol<T: Copy>(library: &MfLibrary, name: &[u8]) -> Result<T> {
                let proc = unsafe { GetProcAddress(library.0, PCSTR(name.as_ptr())) }.ok_or_else(
                    || {
                        MediaError::new(
                            ErrorKind::Unsupported,
                            "Media Foundation entry point is unavailable",
                        )
                    },
                )?;
                if std::mem::size_of::<T>() != std::mem::size_of_val(&proc) {
                    return Err(MediaError::new(
                        ErrorKind::Internal,
                        "Invalid Media Foundation entry point type",
                    ));
                }
                Ok(unsafe { std::mem::transmute_copy(&proc) })
            }
            Ok(Self {
                startup: symbol(&library, b"MFStartup\0")?,
                shutdown: symbol(&library, b"MFShutdown\0")?,
                media_type: symbol(&library, b"MFCreateMediaType\0")?,
                sample: symbol(&library, b"MFCreateSample\0")?,
                memory: symbol(&library, b"MFCreateMemoryBuffer\0")?,
                aligned: symbol(&library, b"MFCreateAlignedMemoryBuffer\0")?,
                manager: symbol(&library, b"MFCreateDXGIDeviceManager\0")?,
                enumerate: symbol(&library, b"MFTEnumEx\0")?,
                _library: library,
            })
        }
    }
}
fn mf() -> &'static MfApi {
    MF_API
        .get()
        .and_then(|v| v.as_ref().ok())
        .expect("MF API initialized")
}
unsafe fn object<T: Interface>(
    status: HRESULT,
    value: *mut std::ffi::c_void,
) -> windows::core::Result<T> {
    status.ok()?;
    if value.is_null() {
        Err(windows::core::Error::from_hresult(HRESULT(
            0x80004003u32 as i32,
        )))
    } else {
        Ok(unsafe { T::from_raw(value) })
    }
}
unsafe fn MFStartup(version: u32, flags: u32) -> windows::core::Result<()> {
    unsafe { (mf().startup)(version, flags) }.ok()
}
unsafe fn MFShutdown() -> windows::core::Result<()> {
    unsafe { (mf().shutdown)() }.ok()
}
unsafe fn MFCreateMediaType() -> windows::core::Result<IMFMediaType> {
    let mut p = ptr::null_mut();
    let code = unsafe { (mf().media_type)(&mut p) };
    unsafe { object(code, p) }
}
unsafe fn MFCreateSample() -> windows::core::Result<IMFSample> {
    let mut p = ptr::null_mut();
    let code = unsafe { (mf().sample)(&mut p) };
    unsafe { object(code, p) }
}
unsafe fn MFCreateMemoryBuffer(size: u32) -> windows::core::Result<IMFMediaBuffer> {
    let mut p = ptr::null_mut();
    let code = unsafe { (mf().memory)(size, &mut p) };
    unsafe { object(code, p) }
}
unsafe fn MFCreateAlignedMemoryBuffer(
    size: u32,
    alignment: u32,
) -> windows::core::Result<IMFMediaBuffer> {
    let mut p = ptr::null_mut();
    let code = unsafe { (mf().aligned)(size, alignment, &mut p) };
    unsafe { object(code, p) }
}
unsafe fn MFCreateDXGIDeviceManager(
    token: *mut u32,
    out: *mut Option<IMFDXGIDeviceManager>,
) -> windows::core::Result<()> {
    let mut p = ptr::null_mut();
    let code = unsafe { (mf().manager)(token, &mut p) };
    let manager = unsafe { object(code, p) }?;
    unsafe { *out = Some(manager) };
    Ok(())
}
unsafe fn MFTEnumEx(
    category: GUID,
    flags: MFT_ENUM_FLAG,
    input: Option<*const MFT_REGISTER_TYPE_INFO>,
    output: Option<*const MFT_REGISTER_TYPE_INFO>,
    entries: *mut *mut Option<IMFActivate>,
    count: *mut u32,
) -> windows::core::Result<()> {
    unsafe {
        (mf().enumerate)(
            category,
            flags.0 as u32,
            input.unwrap_or(ptr::null()),
            output.unwrap_or(ptr::null()),
            entries,
            count,
        )
    }
    .ok()
}

fn error(e: windows::core::Error) -> MediaError {
    MediaError::new(ErrorKind::Decode, format!("Media Foundation: {e}"))
}
fn win<T>(r: windows::core::Result<T>) -> Result<T> {
    r.map_err(error)
}
struct Runtime {
    mf: bool,
}
impl Runtime {
    fn new() -> Result<Self> {
        MF_API
            .get_or_init(MfApi::load)
            .as_ref()
            .map_err(Clone::clone)?;
        unsafe {
            win(CoInitializeEx(None, COINIT_MULTITHREADED).ok())?;
            let mut value = Self { mf: false };
            win(MFStartup(MF_VERSION, MFSTARTUP_LITE))?;
            value.mf = true;
            Ok(value)
        }
    }
}
impl Drop for Runtime {
    fn drop(&mut self) {
        unsafe {
            if self.mf {
                let _ = MFShutdown();
            }
            CoUninitialize();
        }
    }
}
struct Gpu {
    device: ID3D11Device,
    context: ID3D11DeviceContext,
    manager: IMFDXGIDeviceManager,
    staging: Option<ID3D11Texture2D>,
}
impl Gpu {
    fn new() -> Result<Self> {
        unsafe {
            let (mut device, mut context) = (None, None);
            win(D3D11CreateDevice(
                None,
                D3D_DRIVER_TYPE_HARDWARE,
                HMODULE::default(),
                D3D11_CREATE_DEVICE_VIDEO_SUPPORT | D3D11_CREATE_DEVICE_BGRA_SUPPORT,
                None,
                D3D11_SDK_VERSION,
                Some(&mut device),
                None,
                Some(&mut context),
            ))?;
            let device =
                device.ok_or_else(|| MediaError::new(ErrorKind::Internal, "D3D device is null"))?;
            let context = context
                .ok_or_else(|| MediaError::new(ErrorKind::Internal, "D3D context is null"))?;
            let mut token = 0;
            let mut manager = None;
            win(MFCreateDXGIDeviceManager(&mut token, &mut manager))?;
            let manager = manager.ok_or_else(|| {
                MediaError::new(ErrorKind::Internal, "DXGI device manager is null")
            })?;
            win(manager.ResetDevice(&device, token))?;
            Ok(Self {
                device,
                context,
                manager,
                staging: None,
            })
        }
    }
    fn frame(
        &mut self,
        buffer: &IMFDXGIBuffer,
        width: u32,
        height: u32,
        crop: [usize; 4],
        converter: &Converter,
    ) -> Result<Vec<u8>> {
        unsafe {
            let mut raw = ptr::null_mut();
            win(buffer.GetResource(&ID3D11Texture2D::IID, &mut raw))?;
            if raw.is_null() {
                return Err(MediaError::new(
                    ErrorKind::Decode,
                    "Decoded D3D texture is null",
                ));
            }
            let texture = ID3D11Texture2D::from_raw(raw);
            let mut desc = D3D11_TEXTURE2D_DESC::default();
            texture.GetDesc(&mut desc);
            if desc.Format != DXGI_FORMAT_NV12
                || desc.Width < width
                || desc.Height < height
                || desc.Width > width + 64
                || desc.Height > height + 64
            {
                return Err(MediaError::new(
                    ErrorKind::FormatChanged,
                    "Decoded D3D texture format changed",
                ));
            }
            let mut recreate = true;
            if let Some(staging) = &self.staging {
                let mut old = D3D11_TEXTURE2D_DESC::default();
                staging.GetDesc(&mut old);
                recreate = old.Width != desc.Width
                    || old.Height != desc.Height
                    || old.Format != desc.Format;
            }
            if recreate {
                desc.Usage = D3D11_USAGE_STAGING;
                desc.BindFlags = 0;
                desc.CPUAccessFlags = D3D11_CPU_ACCESS_READ.0 as u32;
                desc.MiscFlags = 0;
                desc.MipLevels = 1;
                desc.ArraySize = 1;
                desc.SampleDesc.Count = 1;
                desc.SampleDesc.Quality = 0;
                let mut staging = None;
                win(self.device.CreateTexture2D(&desc, None, Some(&mut staging)))?;
                self.staging = staging;
            }
            let staging = self.staging.as_ref().ok_or_else(|| {
                MediaError::new(ErrorKind::Internal, "D3D staging texture is null")
            })?;
            let destination: ID3D11Resource = win(staging.cast())?;
            let source: ID3D11Resource = win(texture.cast())?;
            self.context.CopySubresourceRegion(
                &destination,
                0,
                0,
                0,
                0,
                &source,
                win(buffer.GetSubresourceIndex())?,
                None,
            );
            let mut mapped = D3D11_MAPPED_SUBRESOURCE::default();
            win(self
                .context
                .Map(&destination, 0, D3D11_MAP_READ, 0, Some(&mut mapped)))?;
            struct Map<'a>(&'a ID3D11DeviceContext, &'a ID3D11Resource);
            impl Drop for Map<'_> {
                fn drop(&mut self) {
                    unsafe {
                        self.0.Unmap(self.1, 0);
                    }
                }
            }
            let _map = Map(&self.context, &destination);
            let stride = mapped.RowPitch as usize;
            let bytes = stride
                .checked_mul(desc.Height as usize + (desc.Height as usize).div_ceil(2))
                .filter(|n| *n <= isize::MAX as usize)
                .ok_or_else(|| MediaError::new(ErrorKind::Limit, "D3D plane size overflow"))?;
            if mapped.pData.is_null() {
                return Err(MediaError::new(
                    ErrorKind::Decode,
                    "Mapped D3D plane is null",
                ));
            }
            let raw = std::slice::from_raw_parts(mapped.pData.cast::<u8>(), bytes);
            nv12(raw, stride, desc.Height as usize, crop, converter)
        }
    }
}
fn nv12(
    bytes: &[u8],
    stride: usize,
    plane_height: usize,
    crop: [usize; 4],
    converter: &Converter,
) -> Result<Vec<u8>> {
    let uv_at = stride
        .checked_mul(plane_height)
        .filter(|n| *n < bytes.len())
        .ok_or_else(|| MediaError::new(ErrorKind::Decode, "Truncated decoded NV12 planes"))?;
    let uv = &bytes[uv_at..];
    if uv.len() < 2 {
        return Err(MediaError::new(
            ErrorKind::Decode,
            "Truncated decoded chroma",
        ));
    }
    converter.yuv420(
        [
            Plane {
                data: &bytes[..uv_at],
                row: stride,
                pixel: 1,
            },
            Plane {
                data: uv,
                row: stride,
                pixel: 2,
            },
            Plane {
                data: &uv[1..],
                row: stride,
                pixel: 2,
            },
        ],
        crop,
    )
}
struct Codec {
    transform: IMFTransform,
    gpu: Option<Gpu>,
    avc: Option<AvcConfig>,
    input: u32,
    output: u32,
    width: u32,
    height: u32,
    coded_width: u32,
    coded_height: u32,
    crop: [usize; 4],
    stride: usize,
    profile: Profile,
    converter: Converter,
    maximum_packet: usize,
    submitted: usize,
    input_ended: bool,
    ended: bool,
    _runtime: Arc<Runtime>,
}
impl Codec {
    fn open(info: &VideoInfo, options: &VideoFrameOptions) -> Result<Self> {
        unsafe {
            let runtime = Arc::new(Runtime::new()?);
            let subtype = match info.codec.as_str() {
                "h264" => MFVideoFormat_H264,
                "vp8" => MFVideoFormat_VP80,
                "vp9" => MFVideoFormat_VP90,
                _ => {
                    return Err(MediaError::new(
                        ErrorKind::Unsupported,
                        "Windows video codec is unsupported",
                    ));
                }
            };
            let avc = if info.codec == "h264" {
                Some(AvcConfig::from_hex(&info.description_hex)?)
            } else {
                None
            };
            let input_type = MFT_REGISTER_TYPE_INFO {
                guidMajorType: MFMediaType_Video,
                guidSubtype: subtype,
            };
            let output_type = MFT_REGISTER_TYPE_INFO {
                guidMajorType: MFMediaType_Video,
                guidSubtype: MFVideoFormat_NV12,
            };
            let mut entries = ptr::null_mut();
            let mut count = 0;
            win(MFTEnumEx(
                MFT_CATEGORY_VIDEO_DECODER,
                MFT_ENUM_FLAG_SYNCMFT | MFT_ENUM_FLAG_LOCALMFT | MFT_ENUM_FLAG_SORTANDFILTER,
                Some(&input_type),
                Some(&output_type),
                &mut entries,
                &mut count,
            ))?;
            let mut activations = Vec::new();
            if !entries.is_null() {
                for i in 0..count {
                    if let Some(value) = ptr::read(entries.add(i as usize)) {
                        activations.push(value);
                    }
                }
                CoTaskMemFree(Some(entries.cast()));
            }
            let mut selected = None;
            for activation in activations {
                if let Ok(transform) = activation.ActivateObject::<IMFTransform>() {
                    let mut inputs = 0;
                    let mut outputs = 0;
                    if transform.GetStreamCount(&mut inputs, &mut outputs).is_err()
                        || inputs != 1
                        || outputs != 1
                    {
                        continue;
                    }
                    let mut ids_in = [0];
                    let mut ids_out = [0];
                    let _ = transform.GetStreamIDs(&mut ids_in, &mut ids_out);
                    let mt = win(MFCreateMediaType())?;
                    win(mt.SetGUID(&MF_MT_MAJOR_TYPE, &MFMediaType_Video))?;
                    win(mt.SetGUID(&MF_MT_SUBTYPE, &subtype))?;
                    win(mt.SetUINT64(
                        &MF_MT_FRAME_SIZE,
                        (u64::from(info.width) << 32) | u64::from(info.height),
                    ))?;
                    win(mt.SetUINT32(&MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive.0 as u32))?;
                    if let Some(avc) = &avc {
                        let mut sequence = avc.sps.clone();
                        sequence.extend_from_slice(&avc.pps);
                        win(mt.SetBlob(&MF_MT_MPEG_SEQUENCE_HEADER, &sequence))?;
                    }
                    let mut gpu = None;
                    if !matches!(
                        options.hardware_preference,
                        HardwarePreference::PreferSoftware
                    ) && transform
                        .GetAttributes()
                        .ok()
                        .and_then(|a| a.GetUINT32(&MF_SA_D3D11_AWARE).ok())
                        == Some(1)
                    {
                        if let Ok(value) = Gpu::new() {
                            if transform
                                .ProcessMessage(
                                    MFT_MESSAGE_SET_D3D_MANAGER,
                                    value.manager.as_raw() as usize,
                                )
                                .is_ok()
                            {
                                gpu = Some(value);
                            }
                        }
                    }
                    if transform.SetInputType(ids_in[0], &mt, 0).is_err() {
                        continue;
                    }
                    let profile = Profile::from_info(info);
                    let converter = Converter::new(profile)?;
                    let mut codec = Self {
                        transform,
                        gpu,
                        avc: None,
                        input: ids_in[0],
                        output: ids_out[0],
                        width: info.width,
                        height: info.height,
                        coded_width: info.width,
                        coded_height: info.height,
                        crop: [0, 0, info.width as usize, info.height as usize],
                        stride: info.width as usize,
                        profile,
                        converter,
                        maximum_packet: options.demux.maximum_packet_bytes,
                        submitted: 0,
                        input_ended: false,
                        ended: false,
                        _runtime: runtime.clone(),
                    };
                    if codec.output_type().is_ok() {
                        selected = Some(codec);
                        break;
                    }
                    // Drop this candidate's COM objects while the owner's MF runtime lives.
                }
            }
            let mut value = selected.ok_or_else(|| {
                MediaError::new(
                    ErrorKind::Unsupported,
                    "Windows video decoder is unavailable",
                )
            })?;
            value.avc = avc;
            win(value
                .transform
                .ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0))?;
            win(value
                .transform
                .ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0))?;
            Ok(value)
        }
    }
    fn output_type(&mut self) -> Result<()> {
        unsafe {
            for index in 0..128 {
                let mt = match self.transform.GetOutputAvailableType(self.output, index) {
                    Ok(mt) => mt,
                    Err(_) => break,
                };
                if mt.GetGUID(&MF_MT_SUBTYPE).ok() != Some(MFVideoFormat_NV12) {
                    continue;
                }
                let size = win(mt.GetUINT64(&MF_MT_FRAME_SIZE))?;
                let (coded_width, coded_height) = ((size >> 32) as u32, size as u32);
                let mut crop = [0, 0, self.width as usize, self.height as usize];
                let mut aperture = false;
                for key in [&MF_MT_MINIMUM_DISPLAY_APERTURE, &MF_MT_GEOMETRIC_APERTURE] {
                    let mut area = MFVideoArea::default();
                    let mut size = 0;
                    let bytes = std::slice::from_raw_parts_mut(
                        ptr::addr_of_mut!(area).cast(),
                        std::mem::size_of::<MFVideoArea>(),
                    );
                    if mt.GetBlob(key, bytes, Some(&mut size)).is_ok()
                        && size as usize == bytes.len()
                    {
                        if area.OffsetX.fract != 0
                            || area.OffsetY.fract != 0
                            || area.OffsetX.value < 0
                            || area.OffsetY.value < 0
                            || area.Area.cx != self.width as i32
                            || area.Area.cy != self.height as i32
                        {
                            return Err(MediaError::new(
                                ErrorKind::FormatChanged,
                                "Decoded Windows aperture changed",
                            ));
                        }
                        crop[0] = area.OffsetX.value as usize;
                        crop[1] = area.OffsetY.value as usize;
                        aperture = true;
                        break;
                    }
                }
                if coded_width < self.width
                    || coded_height < self.height
                    || coded_width > self.width + 64
                    || coded_height > self.height + 64
                    || crop[0] + crop[2] > coded_width as usize
                    || crop[1] + crop[3] > coded_height as usize
                    || (!aperture && (coded_width != self.width || coded_height != self.height))
                {
                    return Err(MediaError::new(
                        ErrorKind::FormatChanged,
                        "Decoded Windows video dimensions changed",
                    ));
                }
                if self.transform.SetOutputType(self.output, &mt, 0).is_err() {
                    continue;
                }
                let mut profile = self.profile;
                match mt.GetUINT32(&MF_MT_VIDEO_NOMINAL_RANGE).ok() {
                    Some(1) => profile.full_range = true,
                    Some(2) => profile.full_range = false,
                    _ => {}
                }
                match mt.GetUINT32(&MF_MT_YUV_MATRIX).ok() {
                    Some(1) => profile.matrix = 1,
                    Some(2) => profile.matrix = 6,
                    Some(3) => profile.matrix = 7,
                    Some(4 | 5) => profile.matrix = 9,
                    _ => {}
                }
                match mt.GetUINT32(&MF_MT_VIDEO_PRIMARIES).ok() {
                    Some(2) => profile.primaries = 1,
                    Some(4) => profile.primaries = 5,
                    Some(5) => profile.primaries = 6,
                    Some(9) => profile.primaries = 9,
                    _ => {}
                }
                match mt.GetUINT32(&MF_MT_TRANSFER_FUNCTION).ok() {
                    Some(1) => profile.transfer = 8,
                    Some(4) => profile.transfer = 4,
                    Some(5) => profile.transfer = 1,
                    Some(6) => profile.transfer = 7,
                    Some(7) => profile.transfer = 13,
                    Some(8) => profile.transfer = 5,
                    Some(13) => profile.transfer = 14,
                    Some(15 | 16) => {
                        return Err(MediaError::new(
                            ErrorKind::Unsupported,
                            "HDR decoded output is unsupported",
                        ));
                    }
                    _ => {}
                }
                self.converter = Converter::new(profile)?;
                let stride = mt.GetUINT32(&MF_MT_DEFAULT_STRIDE).unwrap_or(coded_width) as i32;
                if stride <= 0 {
                    return Err(MediaError::new(
                        ErrorKind::Unsupported,
                        "Unsupported decoded NV12 stride",
                    ));
                }
                self.stride = stride as usize;
                self.coded_width = coded_width;
                self.coded_height = coded_height;
                self.crop = crop;
                return Ok(());
            }
            Err(MediaError::new(
                ErrorKind::Unsupported,
                "Windows decoder has no supported output type",
            ))
        }
    }
    fn can_push(&self) -> Result<bool> {
        unsafe {
            Ok(!self.input_ended
                && self.submitted < 64
                && win(self.transform.GetInputStatus(self.input))? & 1 != 0)
        }
    }
    fn push(&mut self, packet: VideoPacket) -> Result<()> {
        unsafe {
            let size = packet.data.len();
            if size > self.maximum_packet {
                return Err(MediaError::new(
                    ErrorKind::Limit,
                    "Video packet exceeds its limit",
                ));
            }
            let capacity = size
                .checked_mul(4)
                .and_then(|n| n.checked_add(4))
                .filter(|n| *n <= u32::MAX as usize)
                .ok_or_else(|| MediaError::new(ErrorKind::Limit, "Video input size overflow"))?;
            let buffer = win(MFCreateMemoryBuffer(capacity as u32))?;
            let mut bytes = ptr::null_mut();
            let mut maximum = 0;
            win(buffer.Lock(&mut bytes, Some(&mut maximum), None))?;
            let copied = (|| {
                if bytes.is_null() {
                    return Err(MediaError::new(
                        ErrorKind::Decode,
                        "MF input buffer is null",
                    ));
                }
                let out = std::slice::from_raw_parts_mut(bytes, maximum as usize);
                if let Some(avc) = &self.avc {
                    avc.write_packet(&packet.data, out)
                } else {
                    if out.len() < size {
                        return Err(MediaError::new(
                            ErrorKind::Limit,
                            "MF input buffer is too short",
                        ));
                    }
                    out[..size].copy_from_slice(&packet.data);
                    Ok(size)
                }
            })();
            let unlock = buffer.Unlock();
            let copied = copied?;
            win(unlock)?;
            win(buffer.SetCurrentLength(copied as u32))?;
            let sample = win(MFCreateSample())?;
            win(sample.AddBuffer(&buffer))?;
            win(sample.SetSampleTime(packet.pts_nanos / 100))?;
            let duration = i64::try_from(packet.duration_nanos / 100)
                .map_err(|_| MediaError::new(ErrorKind::Limit, "Video duration overflow"))?;
            win(sample.SetSampleDuration(duration))?;
            if packet.key {
                win(sample.SetUINT32(&MFSampleExtension_CleanPoint, 1))?;
            }
            win(self.transform.ProcessInput(self.input, &sample, 0))?;
            self.submitted += 1;
            Ok(())
        }
    }
    fn finish(&mut self) -> Result<()> {
        unsafe {
            win(self
                .transform
                .ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, self.input as usize))?;
            win(self.transform.ProcessMessage(MFT_MESSAGE_COMMAND_DRAIN, 0))?;
        }
        self.input_ended = true;
        Ok(())
    }
    fn pull(&mut self) -> Result<Option<VideoFrame>> {
        unsafe {
            let stream = win(self.transform.GetOutputStreamInfo(self.output))?;
            let provided = stream.dwFlags & MFT_OUTPUT_STREAM_PROVIDES_SAMPLES.0 as u32 != 0;
            let sample = if provided {
                None
            } else {
                let sample = win(MFCreateSample())?;
                let minimum = self.width as usize * self.height as usize * 2;
                let capacity = (stream.cbSize as usize).max(minimum);
                if capacity > self.width as usize * self.height as usize * 8 {
                    return Err(MediaError::new(
                        ErrorKind::Limit,
                        "Decoded Windows frame exceeds storage bounds",
                    ));
                }
                let alignment = stream.cbAlignment.max(1);
                if !alignment.is_power_of_two() {
                    return Err(MediaError::new(
                        ErrorKind::Unsupported,
                        "Invalid decoder output alignment",
                    ));
                }
                win(sample.AddBuffer(&win(MFCreateAlignedMemoryBuffer(
                    capacity as u32,
                    alignment - 1,
                ))?))?;
                Some(sample)
            };
            let mut output = [MFT_OUTPUT_DATA_BUFFER {
                dwStreamID: self.output,
                pSample: ManuallyDrop::new(sample),
                ..Default::default()
            }];
            let mut flags = 0;
            let result = self.transform.ProcessOutput(0, &mut output, &mut flags);
            let sample = ManuallyDrop::take(&mut output[0].pSample);
            let events = ManuallyDrop::take(&mut output[0].pEvents);
            drop(events);
            if let Err(e) = result {
                if e.code() == MF_E_TRANSFORM_NEED_MORE_INPUT {
                    if self.input_ended {
                        self.ended = true;
                    }
                    return Ok(None);
                }
                if e.code() == MF_E_TRANSFORM_STREAM_CHANGE {
                    self.output_type()?;
                    return Ok(None);
                }
                return Err(error(e));
            }
            let sample = sample.ok_or_else(|| {
                MediaError::new(ErrorKind::Decode, "Windows decoder returned no sample")
            })?;
            let timestamp_nanos = win(sample.GetSampleTime())?
                .checked_mul(100)
                .ok_or_else(|| MediaError::new(ErrorKind::Limit, "Decoded timestamp overflow"))?;
            let duration_nanos = sample
                .GetSampleDuration()
                .ok()
                .and_then(|v| u64::try_from(v).ok())
                .and_then(|v| v.checked_mul(100))
                .unwrap_or(0);
            let buffer = win(sample.GetBufferByIndex(0))?;
            let rgba =
                if let (Some(gpu), Ok(dxgi)) = (&mut self.gpu, buffer.cast::<IMFDXGIBuffer>()) {
                    gpu.frame(
                        &dxgi,
                        self.coded_width,
                        self.coded_height,
                        self.crop,
                        &self.converter,
                    )?
                } else if let Ok(plane) = buffer.cast::<IMF2DBuffer2>() {
                    let (mut scan, mut base, mut pitch, mut length) =
                        (ptr::null_mut(), ptr::null_mut(), 0, 0);
                    win(plane.Lock2DSize(
                        MF2DBuffer_LockFlags_Read,
                        &mut scan,
                        &mut pitch,
                        &mut base,
                        &mut length,
                    ))?;
                    let result = (|| {
                        if base.is_null() || scan.is_null() || pitch <= 0 {
                            return Err(MediaError::new(
                                ErrorKind::Decode,
                                "Invalid decoded Windows plane",
                            ));
                        }
                        let offset = (scan as usize)
                            .checked_sub(base as usize)
                            .filter(|n| *n < length as usize)
                            .ok_or_else(|| {
                                MediaError::new(ErrorKind::Decode, "Invalid decoded plane offset")
                            })?;
                        let raw = std::slice::from_raw_parts(base, length as usize);
                        nv12(
                            &raw[offset..],
                            pitch as usize,
                            self.coded_height as usize,
                            self.crop,
                            &self.converter,
                        )
                    })();
                    let unlock = plane.Unlock2D();
                    let rgba = result?;
                    win(unlock)?;
                    rgba
                } else {
                    let buffer = win(sample.ConvertToContiguousBuffer())?;
                    let (mut bytes, mut length) = (ptr::null_mut(), 0);
                    win(buffer.Lock(&mut bytes, None, Some(&mut length)))?;
                    let result = if bytes.is_null() {
                        Err(MediaError::new(
                            ErrorKind::Decode,
                            "Decoded Windows buffer is null",
                        ))
                    } else {
                        nv12(
                            std::slice::from_raw_parts(bytes, length as usize),
                            self.stride,
                            self.coded_height as usize,
                            self.crop,
                            &self.converter,
                        )
                    };
                    let unlock = buffer.Unlock();
                    let rgba = result?;
                    win(unlock)?;
                    rgba
                };
            self.submitted = self.submitted.saturating_sub(1);
            Ok(Some(VideoFrame {
                rgba,
                timestamp_nanos,
                duration_nanos,
            }))
        }
    }
}
impl Drop for Codec {
    fn drop(&mut self) {
        unsafe {
            let _ = self.transform.ProcessMessage(MFT_MESSAGE_COMMAND_FLUSH, 0);
        }
    }
}
enum Command {
    Packet(VideoPacket),
    End,
}
struct State {
    commands: VecDeque<Command>,
    frames: VecDeque<VideoFrame>,
    closed: bool,
    ended: bool,
    failure: Option<MediaError>,
}
struct Shared {
    state: Mutex<State>,
    changed: Condvar,
    maximum: usize,
}
impl Shared {
    fn state(&self) -> std::sync::MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(|e| e.into_inner())
    }
    fn check(&self, s: &State) -> Result<()> {
        if let Some(e) = &s.failure {
            Err(e.clone())
        } else if s.closed {
            Err(MediaError::new(
                ErrorKind::Closed,
                "Windows decoder is closed",
            ))
        } else {
            Ok(())
        }
    }
}
pub(crate) struct WindowsVideo {
    shared: Arc<Shared>,
    thread: Option<JoinHandle<()>>,
    input_ended: bool,
    maximum_packet: usize,
}
impl WindowsVideo {
    pub fn open(info: &VideoInfo, options: &VideoFrameOptions) -> Result<Self> {
        let shared = Arc::new(Shared {
            state: Mutex::new(State {
                commands: VecDeque::new(),
                frames: VecDeque::new(),
                closed: false,
                ended: false,
                failure: None,
            }),
            changed: Condvar::new(),
            maximum: options.maximum_buffered_frames,
        });
        let (ready, init) = mpsc::sync_channel(1);
        let state = shared.clone();
        let info = info.clone();
        let options = options.clone();
        let maximum_packet = options.demux.maximum_packet_bytes;
        let thread = thread::Builder::new()
            .name("NativeKit Media Foundation".into())
            .spawn(move || {
                let mut codec = match Codec::open(&info, &options) {
                    Ok(codec) => codec,
                    Err(e) => {
                        let _ = ready.send(Err(e));
                        return;
                    }
                };
                if ready.send(Ok(())).is_err() {
                    return;
                }
                let mut pending = None;
                loop {
                    {
                        let s = state.state();
                        if s.closed || s.ended || s.failure.is_some() {
                            break;
                        }
                    }
                    let result = (|| -> Result<bool> {
                        if state.state().frames.len() < state.maximum {
                            if let Some(frame) = codec.pull()? {
                                let mut s = state.state();
                                s.frames.push_back(frame);
                                state.changed.notify_all();
                                return Ok(true);
                            }
                        }
                        if codec.ended {
                            let mut s = state.state();
                            s.ended = true;
                            state.changed.notify_all();
                            return Ok(false);
                        }
                        if pending.is_none() {
                            pending = state.state().commands.pop_front();
                        }
                        if let Some(command) = pending.take() {
                            match command {
                                Command::Packet(packet) => {
                                    if codec.can_push()? {
                                        codec.push(packet)?;
                                    } else {
                                        pending = Some(Command::Packet(packet));
                                        return Ok(false);
                                    }
                                }
                                Command::End => codec.finish()?,
                            }
                            return Ok(true);
                        }
                        Ok(false)
                    })();
                    match result {
                        Ok(true) => {}
                        Ok(false) => {
                            let s = state.state();
                            if !s.closed {
                                drop(
                                    state
                                        .changed
                                        .wait_timeout(s, Duration::from_millis(2))
                                        .unwrap_or_else(|e| e.into_inner()),
                                );
                            }
                        }
                        Err(e) => {
                            let mut s = state.state();
                            s.failure.get_or_insert(e);
                            state.changed.notify_all();
                            break;
                        }
                    }
                }
                drop(codec);
            })
            .map_err(|e| MediaError::new(ErrorKind::Limit, e.to_string()))?;
        let value = Self {
            shared,
            thread: Some(thread),
            input_ended: false,
            maximum_packet,
        };
        init.recv().map_err(|_| {
            MediaError::new(
                ErrorKind::Internal,
                "Windows decoder worker stopped during initialization",
            )
        })??;
        Ok(value)
    }
}
impl VideoBackend for WindowsVideo {
    fn name(&self) -> &'static str {
        "MediaFoundation"
    }
    fn position_accuracy_nanos(&self) -> u64 {
        100
    }
    fn can_push(&mut self) -> Result<bool> {
        let s = self.shared.state();
        self.shared.check(&s)?;
        Ok(!self.input_ended && s.commands.len() < 2)
    }
    fn push(&mut self, packet: VideoPacket) -> Result<()> {
        if packet.data.len() > self.maximum_packet {
            return Err(MediaError::new(
                ErrorKind::Limit,
                "Video packet exceeds its limit",
            ));
        }
        let mut s = self.shared.state();
        self.shared.check(&s)?;
        if s.commands.len() >= 2 {
            return Err(MediaError::new(
                ErrorKind::Busy,
                "Windows decoder input queue is full",
            ));
        }
        s.commands.push_back(Command::Packet(packet));
        self.shared.changed.notify_all();
        Ok(())
    }
    fn finish(&mut self) -> Result<()> {
        let mut s = self.shared.state();
        self.shared.check(&s)?;
        s.commands.push_back(Command::End);
        self.input_ended = true;
        self.shared.changed.notify_all();
        Ok(())
    }
    fn pull(&mut self, wait: u64) -> Result<Option<VideoFrame>> {
        let mut s = self.shared.state();
        self.shared.check(&s)?;
        if s.frames.is_empty() && !s.ended && wait > 0 {
            s = self
                .shared
                .changed
                .wait_timeout(s, Duration::from_nanos(wait.min(5_000_000)))
                .unwrap_or_else(|e| e.into_inner())
                .0;
            self.shared.check(&s)?;
        }
        let frame = s.frames.pop_front();
        self.shared.changed.notify_all();
        Ok(frame)
    }
    fn ended(&self) -> bool {
        let s = self.shared.state();
        s.ended && s.frames.is_empty()
    }
}
impl Drop for WindowsVideo {
    fn drop(&mut self) {
        {
            let mut s = self.shared.state();
            s.closed = true;
            s.commands.clear();
            s.frames.clear();
            self.shared.changed.notify_all();
        }
        if let Some(thread) = self.thread.take() {
            let _ = thread.join();
        }
    }
}
