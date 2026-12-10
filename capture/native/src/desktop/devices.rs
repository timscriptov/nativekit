use super::gst::{self, Api, Object, P};
use crate::Result;
use std::{ffi::CString, ptr};
pub(super) struct Device {
    pub api: &'static Api,
    pub pointer: P,
    pub name: String,
    pub class: String,
    pub caps: String,
}
impl Drop for Device {
    fn drop(&mut self) {
        unsafe { (self.api.object_unref)(self.pointer) }
    }
}
pub(super) fn enumerate() -> Result<Vec<Device>> {
    let api = gst::api()?;
    let monitor = Object::new(api, unsafe { (api.monitor_new)() })?;
    for class in [c"Video/Source", c"Audio/Source"] {
        unsafe {
            (api.monitor_filter)(monitor.pointer, class.as_ptr(), ptr::null_mut());
        }
    }
    if unsafe { (api.monitor_start)(monitor.pointer) } == 0 {
        return Err("No GStreamer camera/microphone device provider is available".into());
    }
    let list = unsafe { (api.monitor_devices)(monitor.pointer) };
    let mut current = list;
    let mut devices = Vec::new();
    while !current.is_null() {
        let value = unsafe { (*current).data };
        if devices.len() < 64 {
            let class = api.string(unsafe { (api.device_class)(value) });
            let name = api.string(unsafe { (api.device_name)(value) });
            let caps = unsafe { (api.device_caps)(value) };
            let description = if caps.is_null() {
                String::new()
            } else {
                let text = api.string(unsafe { (api.caps_string)(caps) });
                unsafe { (api.unref)(caps) }
                text
            };
            devices.push(Device {
                api,
                pointer: value,
                name,
                class,
                caps: description,
            });
        } else {
            unsafe { (api.object_unref)(value) }
        }
        current = unsafe { (*current).next };
    }
    unsafe {
        (api.list_free)(list);
        (api.monitor_stop)(monitor.pointer);
    }
    Ok(devices)
}
pub(super) struct Input {
    pub pipeline: Object,
    pub video: Option<Object>,
    pub audio: Option<Object>,
}
impl Input {
    pub fn open(video: bool, audio: bool) -> Result<Self> {
        let devices = enumerate()?;
        Self::build(video, audio, |camera| {
            let class = if camera {
                "Video/Source"
            } else {
                "Audio/Source"
            };
            let device = devices
                .iter()
                .find(|d| d.class.starts_with(class))
                .ok_or_else(|| format!("No {class} capture device is advertised"))?;
            let value = unsafe {
                (device.api.device_create)(
                    device.pointer,
                    if camera {
                        c"camera".as_ptr()
                    } else {
                        c"microphone".as_ptr()
                    },
                )
            };
            if value.is_null() {
                Err(format!("Create capture device: {}", device.name))
            } else {
                Ok(value)
            }
        })
    }
    fn build(video: bool, audio: bool, mut source: impl FnMut(bool) -> Result<P>) -> Result<Self> {
        let api = gst::api()?;
        let pipeline = Object::new(api, unsafe {
            (api.pipeline)(c"nativekit-capture-input".as_ptr())
        })?;
        for camera in [true, false] {
            if (camera && !video) || (!camera && !audio) {
                continue;
            }
            let raw = source(camera)?;
            if api.property(raw, c"do-timestamp") {
                unsafe {
                    (api.set)(raw, c"do-timestamp".as_ptr(), 1i32, ptr::null::<i8>());
                }
            }
            if unsafe { (api.add)(pipeline.pointer, raw) } == 0 {
                unsafe { (api.object_unref)(raw) }
                return Err("Attach capture source to the shared pipeline".into());
            }
            let description = if camera {
                "decodebin name=raw_decode ! videoconvert ! videoscale ! videorate skip-to-first=true drop-only=true ! video/x-raw,format=RGBA,width=640,height=480,framerate=30/1 ! appsink name=raw_video sync=false max-buffers=2 drop=true enable-last-sample=false"
            } else {
                "audioconvert name=raw_convert ! audioresample ! audio/x-raw,format=S16LE,channels=1,rate=48000,layout=interleaved ! appsink name=raw_audio sync=false max-buffers=8 drop=false enable-last-sample=false"
            };
            let chain = api.input_bin(
                description,
                if camera {
                    c"raw_decode"
                } else {
                    c"raw_convert"
                },
            )?;
            let target = chain.pointer;
            if unsafe { (api.add)(pipeline.pointer, target) } == 0 {
                return Err("Attach raw capture conversion graph".into());
            }
            std::mem::forget(chain);
            if unsafe { (api.link)(raw, target) } == 0 {
                return Err("Capture device caps cannot link to the raw conversion graph".into());
            }
        }
        let video = if video {
            Some(pipeline.named(c"raw_video")?)
        } else {
            None
        };
        let audio = if audio {
            Some(pipeline.named(c"raw_audio")?)
        } else {
            None
        };
        let mut input = Self {
            pipeline,
            video,
            audio,
        };
        input.pipeline.start()?;
        Ok(input)
    }
    #[cfg(test)]
    pub fn synthetic(video: bool, audio: bool, video_delay: u64, audio_delay: u64) -> Result<Self> {
        let api = gst::api()?;
        Self::build(video, audio, |camera| {
            let description = if camera {
                format!(
                    "videotestsrc is-live=true pattern=solid-color foreground-color=0xff112233 timestamp-offset={video_delay} ! capsfilter caps=video/x-raw,format=RGBA,width=640,height=480,framerate=30/1"
                )
            } else {
                format!(
                    "audiotestsrc is-live=true wave=sine freq=440 samplesperbuffer=480 timestamp-offset={audio_delay}"
                )
            };
            let object = api.graph(&description, true)?;
            let pointer = object.pointer;
            std::mem::forget(object);
            Ok(pointer)
        })
    }
}
