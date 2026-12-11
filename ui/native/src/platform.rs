use crate::{Handlers, Result};
use accesskit::{Rect, TreeUpdate};

pub(crate) struct Platform {
    #[cfg(target_os="linux")] adapter: accesskit_unix::Adapter,
    #[cfg(target_os="windows")] adapter: accesskit_windows::SubclassingAdapter,
    #[cfg(target_os="macos")] adapter: accesskit_macos::SubclassingAdapter,
    #[cfg(target_os="ios")] adapter: accesskit_ios::SubclassingAdapter,
}
impl Platform {
    pub(crate) fn new(view: usize, handlers: Handlers)->Result<Self>{
        #[cfg(target_os="linux")]
        {let _=view;Ok(Self{adapter:accesskit_unix::Adapter::new(handlers.clone(),handlers.clone(),handlers)})}
        #[cfg(target_os="windows")]
        {
            if view==0{return Err(crate::invalid("A hidden HWND is required"))}
            Ok(Self{adapter:accesskit_windows::SubclassingAdapter::new(accesskit_windows::HWND(view as *mut std::ffi::c_void),handlers.clone(),handlers)})
        }
        #[cfg(target_os="macos")]
        {
            if view==0{return Err(crate::invalid("An NSView is required"))}
            Ok(Self{adapter:unsafe{accesskit_macos::SubclassingAdapter::new(view as *mut std::ffi::c_void,handlers.clone(),handlers)}})
        }
        #[cfg(target_os="ios")]
        {
            if view==0{return Err(crate::invalid("A UIView is required"))}
            Ok(Self{adapter:unsafe{accesskit_ios::SubclassingAdapter::new(view as *mut std::ffi::c_void,handlers.clone(),handlers.clone(),handlers)}})
        }
        #[cfg(not(any(target_os="linux",target_os="windows",target_os="macos",target_os="ios")))]
        {let _=(view,handlers);Err((-7,"This host uses its browser or Android accessibility adapter".into()))}
    }
    pub(crate) fn update(&mut self, update:TreeUpdate,x:f64,y:f64,width:f64,height:f64,focused:bool,screen_origin_known:bool){
        #[cfg(target_os="linux")]
        {
            let bounds=if screen_origin_known{Rect::new(x,y,x+width,y+height)}else{Rect::default()};
            self.adapter.set_root_window_bounds(bounds,bounds);
            self.adapter.update_window_focus_state(focused);
            self.adapter.update_if_active(||update);
        }
        #[cfg(target_os="windows")]
        {let _=(x,y,width,height,focused,screen_origin_known);if let Some(events)=self.adapter.update_if_active(||update){events.raise()}}
        #[cfg(target_os="macos")]
        {
            let _=(x,y,width,height,screen_origin_known);
            if let Some(events)=self.adapter.update_if_active(||update){events.raise()}
            if let Some(events)=self.adapter.update_view_focus_state(focused){events.raise()}
        }
        #[cfg(target_os="ios")]
        {let _=(x,y,width,height,focused,screen_origin_known);if let Some(events)=self.adapter.update_if_active(||update){events.raise()}}
        #[cfg(not(any(target_os="linux",target_os="windows",target_os="macos",target_os="ios")))]
        {let _=(update,x,y,width,height,focused,screen_origin_known);}
    }
}
