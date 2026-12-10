use accesskit::{Action, Affine, Node, NodeId, Rect, Role, TextPosition, TextSelection, Toggled, Tree, TreeId, TreeUpdate, TextDirection};
use serde::Deserialize;
use std::collections::{HashMap, HashSet};
use unicode_segmentation::UnicodeSegmentation;
use crate::{Result, invalid};

const ROOT: NodeId = NodeId(1);
#[derive(Deserialize)]
#[serde(rename_all="camelCase")]
struct Snapshot {
    key:String,role:String,label:String,enabled:bool,focused:bool,
    #[serde(default)] read_only:bool,#[serde(default)] password:bool,
    value:Option<String>,selected:Option<bool>,checked:Option<bool>,
    x:f64,y:f64,width:f64,height:f64,anchor:Option<usize>,caret:Option<usize>,range:Option<Range>,
    actions:HashSet<String>,
    text_geometry:Option<TextGeometry>,
}
#[derive(Deserialize)]
#[serde(rename_all="camelCase")]
struct TextGeometry {
    available:bool,
    graphemes:Vec<(usize,usize,f64,f64,f64,f64,bool)>,
    caret:Option<[f64;4]>,
    #[serde(default)] caret_offset:usize,
    #[serde(default)] affinity:String,
    #[serde(default)] lines:Vec<(usize,usize)>,
}
#[derive(Clone,Copy)]
struct Geometry {end:usize,rect:Rect,rtl:bool}
struct TextRunSpec {line:usize,start_byte:usize,end_byte:usize,offsets:Vec<usize>,lengths:Vec<u8>,geometry:Option<Geometry>,positions:Vec<f32>,widths:Vec<f32>}
fn rect_valid(rect:Rect,container:Rect)->bool {
    [rect.x0,rect.y0,rect.x1,rect.y1].iter().all(|n|n.is_finite())&&rect.width()>=0.&&rect.height()>0.
        &&rect.x0>=container.x0-0.01&&rect.y0>=container.y0-0.01&&rect.x1<=container.x1+0.01&&rect.y1<=container.y1+0.01
}
fn text_runs(value:&str,geometry:Option<&TextGeometry>,container:Rect,coordinates:bool)->Result<Vec<TextRunSpec>> {
    let mut supplied=HashMap::new();
    let source_length=value.encode_utf16().count();
    if let Some(geometry)=geometry {
        if geometry.graphemes.len()>8192{return Err(invalid("Accessibility grapheme geometry limit exceeded"))}
        if geometry.lines.len()>4096{return Err(invalid("Accessibility line geometry limit exceeded"))}
        let mut line_start=0;
        for &(start,end) in &geometry.lines {
            if start<line_start||start>end||end>source_length{return Err(invalid("Invalid source accessibility line range"))}
            line_start=start;
        }
        let mut previous=0;
        for &(start,end,x,y,width,height,rtl) in &geometry.graphemes {
            let rect=Rect::new(x,y,x+width,y+height);
            if start<previous||start>end||!rect_valid(rect,container)||supplied.insert(start,Geometry{end,rect,rtl}).is_some(){return Err(invalid("Invalid clipped grapheme geometry"))}
            previous=end;
        }
        if let Some([x,y,width,height])=geometry.caret {
            if !rect_valid(Rect::new(x,y,x+width,y+height),container){return Err(invalid("Invalid clipped caret geometry"))}
        }
    }
    let available=coordinates&&geometry.is_some_and(|geometry|geometry.available);
    let mut result:Vec<TextRunSpec>=Vec::new();let mut offset=0usize;let mut previous_break=true;let mut hard_line=0usize;
    for (byte,grapheme)in value.grapheme_indices(true) {
        if grapheme.len()>255{return Err(invalid("A native accessible grapheme exceeds its UTF-8 length limit"))}
        let end=offset+grapheme.encode_utf16().count();
        let given=supplied.remove(&offset);
        if given.is_some_and(|given|given.end!=end){return Err(invalid("Accessibility geometry splits a source grapheme"))}
        let item=given.filter(|_|available);
        let line=geometry.and_then(|geometry|geometry.lines.iter().rposition(|&(start,finish)|start<=offset&&offset<=finish)).unwrap_or(hard_line);
        let joins=!previous_break&&result.last().is_some_and(|run|run.line==line&&match(run.geometry,item){
            (None,None)=>true,
            (Some(old),Some(next))=>old.rtl==next.rtl&&(old.rect.y0-next.rect.y0).abs()<0.01&&(old.rect.y1-next.rect.y1).abs()<0.01
                &&if old.rtl{(next.rect.x1-old.rect.x0).abs()<0.01}else{(old.rect.x1-next.rect.x0).abs()<0.01},
            _=>false,
        });
        if joins {
            let run=result.last_mut().unwrap();run.end_byte=byte+grapheme.len();run.offsets.push(end);run.lengths.push(grapheme.len()as u8);
            if let Some(next)=item {let old=run.geometry.as_mut().unwrap();old.rect=old.rect.union(next.rect);old.end=end;}
        }else{
            if result.len()>=8192{return Err(invalid("Accessibility text-run limit exceeded"))}
            result.push(TextRunSpec{line,start_byte:byte,end_byte:byte+grapheme.len(),offsets:vec![offset,end],lengths:vec![grapheme.len()as u8],geometry:item,positions:Vec::new(),widths:Vec::new()});
        }
        previous_break=grapheme.contains(['\r','\n']);if previous_break{hard_line+=1}offset=end;
    }
    if value.is_empty()||value.ends_with(['\r','\n']) {
        let item=supplied.remove(&offset);
        if item.is_some_and(|item|item.end!=offset){return Err(invalid("Invalid empty-line grapheme geometry"))}
        result.push(TextRunSpec{line:geometry.map(|geometry|geometry.lines.len().saturating_sub(1)).unwrap_or(hard_line),start_byte:value.len(),end_byte:value.len(),offsets:vec![offset],lengths:vec![],geometry:item.filter(|_|available),positions:vec![],widths:vec![]});
    }
    if !supplied.is_empty(){return Err(invalid("Accessibility geometry has invalid source offsets"))}
    if let Some(geometry)=geometry {
        let boundary=|offset:usize|result.iter().any(|run|run.offsets.binary_search(&offset).is_ok());
        if !boundary(geometry.caret_offset)||geometry.lines.iter().any(|&(start,end)|!boundary(start)||!boundary(end)){return Err(invalid("Accessibility caret or line splits a source grapheme"))}
        if geometry.affinity!=""&&geometry.affinity!="Before"&&geometry.affinity!="After"{return Err(invalid("Invalid accessibility caret affinity"))}
    }
    // Revisit the supplied records only for visible runs. Directional positions are measured
    // from the run's leading edge, as required by AccessKit's actual text range/hit APIs.
    let records=geometry.filter(|_|available).map(|geometry|geometry.graphemes.as_slice()).unwrap_or_default();
    let records:HashMap<_,_>=records.iter().map(|record|(record.0,record)).collect();
    for run in &mut result {
        if let Some(bounds)=run.geometry {
            for start in run.offsets.iter().take(run.lengths.len()) {
                let record=records.get(start).ok_or_else(||invalid("Missing accessible character geometry"))?;
                let position=if bounds.rtl{bounds.rect.x1-(record.2+record.4)}else{record.2-bounds.rect.x0};
                if !(position as f32).is_finite()||!(record.4 as f32).is_finite(){return Err(invalid("Accessibility character geometry exceeds native coordinate precision"))}
                run.positions.push(position as f32);run.widths.push(record.4 as f32);
            }
        }
    }
    Ok(result)
}

#[derive(Deserialize)]
struct Range {value:f64,minimum:f64,maximum:f64,step:f64}
#[derive(Clone)]
pub(crate) struct Target {pub key:String,pub actions:HashSet<String>,pub utf16:Vec<usize>}
#[derive(Clone)]
pub(crate) struct TreeBuilder {title:String,ids:HashMap<String,NodeId>,next:u64}
impl TreeBuilder {
    pub(crate) fn new(title:String)->Self{Self{title,ids:HashMap::new(),next:2}}
    fn id(&mut self,key:String)->Result<NodeId>{
        if let Some(id)=self.ids.get(&key){return Ok(*id)}
        let id=NodeId(self.next);self.next=self.next.checked_add(1).ok_or_else(||invalid("Accessibility node IDs exhausted"))?;
        self.ids.insert(key,id);Ok(id)
    }
    pub(crate) fn build(&mut self,json:&str,width:f64,height:f64,scale:f64)->Result<(TreeUpdate,HashMap<NodeId,Target>)>{
        let mut staged=self.clone();
        let result=staged.build_inner(json,width,height,scale,true)?;
        *self=staged;Ok(result)
    }
    pub(crate) fn build_for_coordinates(&mut self,json:&str,width:f64,height:f64,scale:f64,coordinates:bool)->Result<(TreeUpdate,HashMap<NodeId,Target>)>{
        let mut staged=self.clone();let result=staged.build_inner(json,width,height,scale,coordinates)?;*self=staged;Ok(result)
    }
    fn build_inner(&mut self,json:&str,width:f64,height:f64,scale:f64,coordinates:bool)->Result<(TreeUpdate,HashMap<NodeId,Target>)>{
        let snapshots:Vec<Snapshot>=serde_json::from_str(json).map_err(|error|invalid(&format!("Invalid accessibility snapshot: {error}")))?;
        if snapshots.len()>4096{return Err(invalid("Accessibility snapshot exceeds node limit"))}
        let mut keys=HashSet::new();let mut alive=HashSet::new();let mut nodes:Vec<(NodeId,Node)>=Vec::new();let mut children=Vec::new();let mut focus=ROOT;let mut targets=HashMap::new();
        for snapshot in snapshots {
            if snapshot.key.is_empty()||snapshot.key.len()>4096||!keys.insert(snapshot.key.clone())||snapshot.label.len()>262_144||snapshot.value.as_ref().is_some_and(|s|s.len()>262_144)
                ||![snapshot.x,snapshot.y,snapshot.width,snapshot.height].iter().all(|n|n.is_finite())||snapshot.width<0.||snapshot.height<0.{return Err(invalid("Invalid accessibility node"))}
            // Prefix namespaces keep a user's key distinct from generated text-run identities.
            let identity=format!("node:{}:{}",snapshot.key.len(),snapshot.key);alive.insert(identity.clone());let id=self.id(identity)?;children.push(id);
            let role=match snapshot.role.as_str(){"Text"=>Role::Label,"Dialog"=>Role::Dialog,"Button"=>Role::Button,"Tab"=>Role::Tab,"Switch"=>Role::Switch,"Slider"=>Role::Slider,
                "TextField"=>if snapshot.password{Role::PasswordInput}else{Role::TextInput},"Checkbox"=>Role::CheckBox,"RadioButton"=>Role::RadioButton,"Image"=>Role::Image,"ScrollView"=>Role::ScrollView,_=>return Err(invalid("Unknown accessibility role"))};
            let mut node=Node::new(role);node.set_label(snapshot.label);
            let container=Rect::new(snapshot.x,snapshot.y,snapshot.x+snapshot.width,snapshot.y+snapshot.height);
            if coordinates{node.set_bounds(container)}
            if !snapshot.enabled{node.set_disabled()};if snapshot.read_only{node.set_read_only()}
            if let Some(selected)=snapshot.selected{node.set_selected(selected)}
            if let Some(checked)=snapshot.checked{node.set_toggled(if checked{Toggled::True}else{Toggled::False})}
            if let Some(range)=snapshot.range{
                if ![range.value,range.minimum,range.maximum,range.step].iter().all(|n|n.is_finite())||range.minimum>range.maximum||range.value<range.minimum||range.value>range.maximum{return Err(invalid("Invalid accessibility range"))}
                node.set_numeric_value(range.value);node.set_min_numeric_value(range.minimum);node.set_max_numeric_value(range.maximum);if range.step>0.{node.set_numeric_value_step(range.step)}
            }
            for action in &snapshot.actions{node.add_action(match action.as_str(){"Focus"=>Action::Focus,"Activate"=>Action::Click,"SetText"|"SetValue"=>Action::SetValue,"SetSelection"=>Action::SetTextSelection,
                "Increment"=>Action::Increment,"Decrement"=>Action::Decrement,"ScrollForward"=>Action::ScrollDown,"ScrollBackward"=>Action::ScrollUp,_=>return Err(invalid("Unknown accessibility action"))})}
            if snapshot.focused{focus=id}
            let mut target=Target{key:snapshot.key.clone(),actions:snapshot.actions.clone(),utf16:Vec::new()};
            if let Some(value)=snapshot.value.filter(|_|!snapshot.password){
                node.set_value(value.clone());
                if snapshot.role=="TextField"{
                    let mut runs=Vec::new();let mut anchor=None;let mut caret=None;let mut previous_run:Option<(NodeId,usize,usize)>=None;
                    for (line_index,spec) in text_runs(&value,snapshot.text_geometry.as_ref(),container,coordinates)?.into_iter().enumerate(){
                        if nodes.len()>=8190{return Err(invalid("Accessibility text-run node limit exceeded"))}
                        let run_key=format!("text:{}:{}:{line_index}",snapshot.key.len(),snapshot.key);alive.insert(run_key.clone());let run_id=self.id(run_key)?;
                        let mut run=Node::new(Role::TextRun);run.set_value(&value[spec.start_byte..spec.end_byte]);run.set_character_lengths(spec.lengths);
                        if let Some(geometry)=spec.geometry {
                            run.set_bounds(geometry.rect);run.set_text_direction(if geometry.rtl{TextDirection::RightToLeft}else{TextDirection::LeftToRight});
                            run.set_character_positions(spec.positions);run.set_character_widths(spec.widths);
                        }
                        if let Some((previous_id,line,index))=previous_run {
                            if line==spec.line {nodes[index].1.set_next_on_line(run_id);run.set_previous_on_line(previous_id);}
                        }
                        previous_run=Some((run_id,spec.line,nodes.len()));
                        let offsets=spec.offsets;
                        let locate=|offset:usize|offsets.binary_search(&offset).ok().map(|character_index|TextPosition{node:run_id,character_index});
                        if let Some(offset)=snapshot.anchor{if let Some(found)=locate(offset){anchor=Some(found)}}
                        if let Some(offset)=snapshot.caret{if let Some(found)=locate(offset){
                            if caret.is_none()||snapshot.text_geometry.as_ref().is_none_or(|geometry|geometry.affinity!="Before"){caret=Some(found)}
                        }}
                        target.utf16.extend(offsets.iter().copied());
                        targets.insert(run_id,Target{key:snapshot.key.clone(),actions:snapshot.actions.clone(),utf16:offsets});
                        nodes.push((run_id,run));runs.push(run_id);
                    }
                    if snapshot.anchor==snapshot.caret{anchor=caret}
                    if let(Some(anchor),Some(focus))=(anchor,caret){node.set_text_selection(TextSelection{anchor,focus})}
                    node.set_children(runs);
                }
            }
            targets.insert(id,target);nodes.push((id,node));
        }
        let mut root=Node::new(Role::Window);root.set_label(self.title.clone());if coordinates{root.set_bounds(Rect::new(0.,0.,width,height))}root.set_transform(Affine::scale(scale));root.set_children(children);nodes.insert(0,(ROOT,root));
        self.ids.retain(|key,_|alive.contains(key));
        if nodes.len()>8192{return Err(invalid("Accessibility text-run node limit exceeded"))}
        Ok((TreeUpdate{nodes,tree:Some(Tree::new(ROOT)),tree_id:TreeId::ROOT,focus},targets))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn snapshot(key:&str,value:&str,focused:bool)->serde_json::Value {serde_json::json!({"key":key,"role":"TextField","label":"Editor","enabled":true,"focused":focused,"value":value,"x":10,"y":20,"width":200,"height":60,"anchor":2,"caret":6,"actions":["Focus","SetText","SetSelection"]})}
    #[test]
    fn logical_keys_keep_ids_on_reorder_and_grapheme_selections_use_utf16() {
        let mut tree=TreeBuilder::new("Window".into());
        let first=serde_json::json!([snapshot("a","a\u{301}🇺🇸b",true),snapshot("b","other",false)]).to_string();
        let (one,targets)=tree.build(&first,300.,200.,2.).unwrap();
        assert_eq!(targets.get(&one.focus).unwrap().key,"a");
        let run=targets.values().find(|target|target.key=="a"&&target.utf16==[0,2,6,7]).unwrap();
        assert_eq!(run.utf16,[0,2,6,7]);
        let reordered=serde_json::json!([snapshot("b","other",false),snapshot("a","a\u{301}🇺🇸b",true)]).to_string();
        let (two,_)=tree.build(&reordered,300.,200.,2.).unwrap();assert_eq!(one.focus,two.focus);
        let node=two.nodes.iter().find(|(id,_)|*id==two.focus).unwrap();
        let selection=node.1.text_selection().unwrap();assert_eq!(selection.anchor.character_index,1);assert_eq!(selection.focus.character_index,2);
    }
    #[test]
    fn failed_snapshots_do_not_accumulate_ids_and_removed_nodes_never_reuse_ids() {
        let mut tree=TreeBuilder::new("Window".into());
        let json=serde_json::json!([snapshot("a","text",true)]).to_string();let (first,_)=tree.build(&json,300.,200.,1.).unwrap();
        let next=tree.next;let count=tree.ids.len();
        let invalid=serde_json::json!([snapshot("new","text",false),snapshot("new","duplicate",false)]).to_string();
        assert!(tree.build(&invalid,300.,200.,1.).is_err());assert_eq!(tree.next,next);assert_eq!(tree.ids.len(),count);
        tree.build("[]",300.,200.,1.).unwrap();let (recreated,_)=tree.build(&json,300.,200.,1.).unwrap();assert_ne!(first.focus,recreated.focus);
    }
    #[test]
    fn consumer_queries_use_clipped_grapheme_rectangles_bidi_and_root_scale() {
        let mut builder=TreeBuilder::new("Window".into());
        let mut editor=snapshot("editor","a\u{301}אב😀",true);
        editor["anchor"]=serde_json::json!(0);editor["caret"]=serde_json::json!(6);
        editor["textGeometry"]=serde_json::json!({"available":true,"caretOffset":6,"affinity":"After","lines":[[0,6]],"graphemes":[
            [0,2,12,25,5,14,false],[2,3,37,25,8,14,true],[3,4,29,25,8,14,true],[4,6,45,25,12,14,false]
        ]});
        let (update,_)=builder.build(&serde_json::json!([editor]).to_string(),300.,200.,2.).unwrap();let focused=update.focus;
        let tree=accesskit_consumer::Tree::new(update,true);
        let node=tree.state().node_by_tree_local_id(focused,TreeId::ROOT).unwrap();
        assert_eq!(node.document_range().text(),"a\u{301}אב😀");
        let bounds=|start,end|{
            let start=node.text_position_from_global_utf16_index(start).unwrap();
            let end=node.text_position_from_global_utf16_index(end).unwrap();
            let mut range=start.to_degenerate_range();range.set_end(end);range.bounding_boxes()
        };
        assert_eq!(bounds(0,2),vec![Rect::new(24.,50.,34.,78.)]);
        assert_eq!(bounds(2,3),vec![Rect::new(74.,50.,90.,78.)]);
        assert_eq!(bounds(3,4),vec![Rect::new(58.,50.,74.,78.)]);
        assert_eq!(bounds(4,6),vec![Rect::new(90.,50.,114.,78.)]);
        assert_eq!(bounds(5,6),vec![Rect::new(90.,50.,114.,78.)]);
        assert_eq!(bounds(2,2),vec![Rect::new(90.,50.,90.,78.)]);
    }
    #[test]
    fn unknown_screen_origin_keeps_text_but_exposes_no_invented_coordinates() {
        let mut builder=TreeBuilder::new("Wayland".into());let mut editor=snapshot("editor","a",true);
        editor["anchor"]=serde_json::json!(0);editor["caret"]=serde_json::json!(1);
        editor["textGeometry"]=serde_json::json!({"available":true,"caretOffset":1,"lines":[[0,1]],"graphemes":[[0,1,12,25,8,14,false]]});
        let (update,_)=builder.build_for_coordinates(&serde_json::json!([editor]).to_string(),300.,200.,2.,false).unwrap();let focused=update.focus;
        assert!(update.nodes.iter().all(|(_,node)|node.bounds().is_none()&&node.character_positions().is_none()));
        let tree=accesskit_consumer::Tree::new(update,true);let node=tree.state().node_by_tree_local_id(focused,TreeId::ROOT).unwrap();
        assert_eq!(node.document_range().text(),"a");assert!(node.document_range().bounding_boxes().is_empty());
    }
    #[test]
    fn empty_line_caret_and_missing_offscreen_character_geometry_are_truthful() {
        let mut builder=TreeBuilder::new("Window".into());let mut editor=snapshot("editor","",true);
        editor["anchor"]=serde_json::json!(0);editor["caret"]=serde_json::json!(0);
        editor["textGeometry"]=serde_json::json!({"available":true,"caretOffset":0,"lines":[[0,0]],"graphemes":[[0,0,12,25,0,14,false]]});
        let (update,_)=builder.build(&serde_json::json!([editor]).to_string(),300.,200.,1.).unwrap();let focused=update.focus;
        let tree=accesskit_consumer::Tree::new(update,true);let node=tree.state().node_by_tree_local_id(focused,TreeId::ROOT).unwrap();
        assert_eq!(node.document_range().bounding_boxes(),vec![Rect::new(12.,25.,12.,39.)]);
        let mut editor=snapshot("editor","abc",true);editor["anchor"]=serde_json::json!(0);editor["caret"]=serde_json::json!(1);
        editor["textGeometry"]=serde_json::json!({"available":true,"caretOffset":1,"lines":[[0,3]],"graphemes":[[0,1,12,25,8,14,false]]});
        let (update,_)=builder.build(&serde_json::json!([editor]).to_string(),300.,200.,1.).unwrap();let focused=update.focus;
        let tree=accesskit_consumer::Tree::new(update,true);let node=tree.state().node_by_tree_local_id(focused,TreeId::ROOT).unwrap();
        assert_eq!(node.document_range().text(),"abc");
        let start=node.text_position_from_global_utf16_index(2).unwrap();let end=node.text_position_from_global_utf16_index(3).unwrap();
        let mut range=start.to_degenerate_range();range.set_end(end);assert!(range.bounding_boxes().is_empty());
    }

    #[test]
    fn soft_wrap_caret_affinity_selects_the_correct_visual_line() {
        let mut builder=TreeBuilder::new("Window".into());
        for (affinity,expected)in[("Before",Rect::new(20.,25.,20.,39.)),("After",Rect::new(12.,39.,12.,53.))] {
            let mut editor=snapshot("editor","ab",true);editor["anchor"]=serde_json::json!(1);editor["caret"]=serde_json::json!(1);
            editor["textGeometry"]=serde_json::json!({"available":true,"caretOffset":1,"affinity":affinity,"lines":[[0,1],[1,2]],"graphemes":[[0,1,12,25,8,14,false],[1,2,12,39,8,14,false]]});
            let (update,_)=builder.build(&serde_json::json!([editor]).to_string(),300.,200.,1.).unwrap();let focused=update.focus;
            let tree=accesskit_consumer::Tree::new(update,true);let node=tree.state().node_by_tree_local_id(focused,TreeId::ROOT).unwrap();
            let selection=node.text_selection().unwrap();assert!(selection.is_degenerate());assert_eq!(selection.bounding_boxes(),vec![expected]);
        }
    }
    #[test]
    fn clipped_geometry_rejects_source_splits_and_rectangles_outside_the_visible_field() {
        let mut builder=TreeBuilder::new("Window".into());
        for graphemes in [serde_json::json!([[1,2,12,25,8,14,false]]),serde_json::json!([[0,2,0,25,8,14,false]])] {
            let mut editor=snapshot("editor","a\u{301}",true);editor["anchor"]=serde_json::json!(0);editor["caret"]=serde_json::json!(2);
            editor["textGeometry"]=serde_json::json!({"available":true,"caretOffset":2,"lines":[[0,2]],"graphemes":graphemes});
            assert!(builder.build(&serde_json::json!([editor]).to_string(),300.,200.,1.).is_err());
        }
    }

}
