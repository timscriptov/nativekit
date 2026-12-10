#![deny(unsafe_op_in_unsafe_fn)]

mod tree;
mod platform;

use accesskit::{Action, ActionData, ActionHandler, ActionRequest, ActivationHandler, DeactivationHandler, NodeId, TreeUpdate};
use serde::Serialize;
use std::{cell::RefCell, collections::{HashMap, VecDeque}, ffi::{CString, c_char}, panic::{AssertUnwindSafe, catch_unwind}, sync::{Arc, Mutex, OnceLock, atomic::{AtomicU64, Ordering}}, thread::ThreadId};

const MAX_SNAPSHOT: usize = 2 * 1024 * 1024;
const MAX_ACTIONS: usize = 256;
const MAX_ACTION_BYTES: usize = 2 * 1024 * 1024;
const MAX_ACTION_TEXT: usize = 262_144;
const INVALID: i32 = -6;
type Result<T> = std::result::Result<T, (i32, String)>;
fn invalid(message: &str) -> (i32, String) { (INVALID, message.into()) }

#[derive(Clone, Serialize)]
#[serde(rename_all="camelCase")]
struct QueuedAction { window_id: u64, generation: u64, key: String, action: String,
    #[serde(skip_serializing_if="Option::is_none")] text: Option<String>,
    #[serde(skip_serializing_if="Option::is_none")] anchor: Option<usize>,
    #[serde(skip_serializing_if="Option::is_none")] caret: Option<usize>,
    #[serde(skip_serializing_if="Option::is_none")] value: Option<f64>,
    #[serde(skip_serializing_if="Option::is_none")] affinity: Option<String>,
}
struct Shared {
    closed: bool, window_id: u64, generation: u64,
    latest: Option<TreeUpdate>, targets: HashMap<NodeId, tree::Target>,
    actions: VecDeque<QueuedAction>, queued_bytes: usize,
}
#[derive(Clone)]
struct Handlers(Arc<Mutex<Shared>>);
impl ActivationHandler for Handlers {
    fn request_initial_tree(&mut self) -> Option<TreeUpdate> {
        let state=self.0.lock().unwrap_or_else(|e|e.into_inner());
        if state.closed { None } else { state.latest.clone() }
    }
}
impl DeactivationHandler for Handlers { fn deactivate_accessibility(&mut self) {} }
impl ActionHandler for Handlers {
    fn do_action(&mut self, request: ActionRequest) {
        let mut state=self.0.lock().unwrap_or_else(|e|e.into_inner());
        if state.closed || state.actions.len() >= MAX_ACTIONS { return; }
        let Some(target)=state.targets.get(&request.target_node) else { return; };
        let mut next=QueuedAction {window_id:state.window_id,generation:state.generation,key:target.key.clone(),
            action:String::new(),text:None,anchor:None,caret:None,value:None,affinity:None};
        next.action=match request.action {
            Action::Focus=>"Focus",Action::Click=>"Activate",Action::Increment=>"Increment",Action::Decrement=>"Decrement",
            Action::ScrollDown=>"ScrollForward",Action::ScrollUp=>"ScrollBackward",
            Action::SetValue=>match request.data {
                Some(ActionData::Value(text)) if text.len()<=MAX_ACTION_TEXT=>{next.text=Some(text.into());"SetText"},
                Some(ActionData::NumericValue(value)) if value.is_finite()=>{next.value=Some(value);"SetValue"},
                _=>return,
            },
            Action::SetTextSelection=>match request.data {
                Some(ActionData::SetTextSelection(selection))=>{
                    let Some(anchor)=state.targets.get(&selection.anchor.node) else{return};
                    let Some(focus)=state.targets.get(&selection.focus.node) else{return};
                    if anchor.key!=target.key || focus.key!=target.key{return}
                    next.anchor=anchor.utf16.get(selection.anchor.character_index).copied();
                    next.caret=focus.utf16.get(selection.focus.character_index).copied();
                    if next.anchor.is_none()||next.caret.is_none(){return}
                    next.affinity=Some(if focus.utf16.len()>1&&selection.focus.character_index==focus.utf16.len()-1{"Before"}else{"After"}.into());
                    "SetSelection"
                },_=>return,
            },_=>return,
        }.into();
        if !target.actions.contains(&next.action) {return}
        let bytes=serde_json::to_vec(&next).map(|value|value.len()).unwrap_or(MAX_ACTION_BYTES+1);
        if state.queued_bytes+bytes>MAX_ACTION_BYTES{return}
        state.queued_bytes+=bytes;state.actions.push_back(next);
    }
}
struct Bridge { platform: platform::Platform, shared: Handlers, tree: tree::TreeBuilder }
thread_local! {
    static BRIDGES: RefCell<HashMap<u64,Bridge>> = RefCell::new(HashMap::new());
    static ERROR: RefCell<CString> = RefCell::new(CString::new("").unwrap());
}
static NEXT: AtomicU64 = AtomicU64::new(1);
static OWNERS: OnceLock<Mutex<HashMap<u64,ThreadId>>> = OnceLock::new();
fn owners()->&'static Mutex<HashMap<u64,ThreadId>>{OWNERS.get_or_init(||Mutex::new(HashMap::new()))}
fn owner(handle:u64)->Result<()> {
    match owners().lock().unwrap_or_else(|e|e.into_inner()).get(&handle) {
        Some(id) if *id==std::thread::current().id()=>Ok(()),
        Some(_)=>Err((-3,"Accessibility owner thread required".into())),
        None=>Err((-2,"Accessibility handle is closed".into())),
    }
}
fn boundary(operation:impl FnOnce()->Result<()>)->i32 {
    let result=catch_unwind(AssertUnwindSafe(operation)).unwrap_or_else(|_|Err((-1,"Accessibility operation panicked".into())));
    match result {Ok(())=>0,Err((code,message))=>{ERROR.with(|error|*error.borrow_mut()=CString::new(message.replace('\0'," ")).unwrap());code}}
}
unsafe fn text<'a>(pointer:*const u8,length:usize,maximum:usize)->Result<&'a str>{
    if length>maximum || (length>0&&pointer.is_null()){return Err(invalid("Invalid accessibility bytes"))}
    let bytes=if length==0{&[]}else{unsafe{std::slice::from_raw_parts(pointer,length)}};
    std::str::from_utf8(bytes).map_err(|_|invalid("Accessibility bytes are not UTF-8"))
}
#[unsafe(no_mangle)] pub extern "C" fn nk_ui_a11y_abi_version()->u32{1}
#[unsafe(no_mangle)] pub extern "C" fn nk_ui_a11y_last_error()->*const c_char{ERROR.with(|error|error.borrow().as_ptr())}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_ui_a11y_create(window_id:u64,generation:u64,native_view:usize,title:*const u8,title_length:usize,out:*mut u64)->i32{
    boundary(||{
        if out.is_null() || window_id==0 || generation==0{return Err(invalid("Invalid accessibility window identity"))}
        unsafe{*out=0};let title=unsafe{text(title,title_length,4096)}?.to_owned();
        let shared=Handlers(Arc::new(Mutex::new(Shared {closed:false,window_id,generation,latest:None,targets:HashMap::new(),actions:VecDeque::new(),queued_bytes:0})));
        let platform=platform::Platform::new(native_view,shared.clone())?;
        let handle=NEXT.fetch_update(Ordering::Relaxed,Ordering::Relaxed,|next|next.checked_add(1)).map_err(|_|(-1,"Accessibility handle capacity exceeded".into()))?;
        BRIDGES.with(|bridges|bridges.borrow_mut().insert(handle,Bridge{platform,shared,tree:tree::TreeBuilder::new(title)}));
        owners().lock().unwrap_or_else(|e|e.into_inner()).insert(handle,std::thread::current().id());
        unsafe{*out=handle};Ok(())
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_ui_a11y_update(handle:u64,snapshot:*const u8,length:usize,x:f32,y:f32,width:f32,height:f32,scale:f32,focused:u32)->i32{
    boundary(||{
        owner(handle)?;
        if ![x,y,width,height,scale].iter().all(|n|n.is_finite())||width<0.||height<0.||!(0.25..=8.).contains(&scale)||focused>3{return Err(invalid("Invalid accessibility window metrics"))}
        let snapshot=unsafe{text(snapshot,length,MAX_SNAPSHOT)}?;
        BRIDGES.with(|bridges|{
            let mut bridges=bridges.borrow_mut();let bridge=bridges.get_mut(&handle).ok_or((-2,"Accessibility handle is closed".into()))?;
            let (update,targets)=bridge.tree.build_for_coordinates(snapshot,width as f64,height as f64,scale as f64,focused&2==0)?;
            {let mut state=bridge.shared.0.lock().unwrap_or_else(|e|e.into_inner());state.latest=Some(update.clone());state.targets=targets;
                let valid=state.targets.values().map(|target|target.key.clone()).collect::<std::collections::HashSet<_>>();state.actions.retain(|action|valid.contains(&action.key));state.queued_bytes=state.actions.iter().map(|action|serde_json::to_vec(action).map(|bytes|bytes.len()).unwrap_or(MAX_ACTION_BYTES)).sum();}
            bridge.platform.update(update,x as f64,y as f64,width as f64*scale as f64,height as f64*scale as f64,focused&1==1,focused&2==0);
            Ok(())
        })
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn nk_ui_a11y_poll(handle:u64,out:*mut u8,capacity:usize,written:*mut usize)->i32{
    boundary(||{
        owner(handle)?;if written.is_null(){return Err(invalid("Missing accessibility output length"))}
        BRIDGES.with(|bridges|{
            let bridges=bridges.borrow();let bridge=bridges.get(&handle).ok_or((-2,"Accessibility handle is closed".into()))?;
            let mut state=bridge.shared.0.lock().unwrap_or_else(|e|e.into_inner());
            let bytes=serde_json::to_vec(&state.actions).map_err(|error|(-1,error.to_string()))?;
            unsafe{*written=bytes.len()};if out.is_null()&&capacity==0{return Ok(())}
            if out.is_null()||capacity<bytes.len(){return Err((-5,"Accessibility output buffer is too small".into()))}
            unsafe{std::ptr::copy_nonoverlapping(bytes.as_ptr(),out,bytes.len())};state.actions.clear();state.queued_bytes=0;Ok(())
        })
    })
}
#[unsafe(no_mangle)]
pub extern "C" fn nk_ui_a11y_dispose(handle:u64)->i32{
    boundary(||{
        owner(handle)?;
        let bridge=BRIDGES.with(|bridges|bridges.borrow_mut().remove(&handle)).ok_or((-2,"Accessibility handle is closed".into()))?;
        {let mut state=bridge.shared.0.lock().unwrap_or_else(|e|e.into_inner());state.closed=true;state.actions.clear();state.queued_bytes=0;state.latest=None;state.targets.clear();}
        drop(bridge);owners().lock().unwrap_or_else(|e|e.into_inner()).remove(&handle);Ok(())
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use accesskit::{TreeId,NodeId};
    use std::collections::HashSet;
    fn handlers()->Handlers {
        let target=tree::Target{key:"button".into(),actions:HashSet::from(["Activate".into()]),utf16:vec![]};
        Handlers(Arc::new(Mutex::new(Shared{closed:false,window_id:42,generation:7,latest:None,targets:HashMap::from([(NodeId(2),target)]),actions:VecDeque::new(),queued_bytes:0})))
    }
    fn click()->ActionRequest{ActionRequest{action:Action::Click,target_tree:TreeId::ROOT,target_node:NodeId(2),data:None}}
    #[test]
    fn foreign_actions_are_bounded_tagged_and_closed_refs_are_inert() {
        let mut handlers=handlers();for _ in 0..MAX_ACTIONS+20{handlers.do_action(click())}
        {let state=handlers.0.lock().unwrap();assert_eq!(state.actions.len(),MAX_ACTIONS);assert!(state.actions.iter().all(|action|action.window_id==42&&action.generation==7));}
        let mut late=handlers.clone();{let mut state=handlers.0.lock().unwrap();state.closed=true;state.actions.clear();state.latest=None;state.targets.clear();}
        late.do_action(click());assert!(late.request_initial_tree().is_none());assert!(late.0.lock().unwrap().actions.is_empty());
    }
    #[test]
    fn removed_targets_and_unsupported_actions_never_enter_the_ui_queue() {
        let mut handlers=handlers();let mut unsupported=click();unsupported.action=Action::Increment;handlers.do_action(unsupported);
        handlers.0.lock().unwrap().targets.clear();handlers.do_action(click());assert!(handlers.0.lock().unwrap().actions.is_empty());
    }
}
