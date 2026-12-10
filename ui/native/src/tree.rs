use accesskit::{Action, Affine, Node, NodeId, Rect, Role, TextPosition, TextSelection, Toggled, Tree, TreeId, TreeUpdate};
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
        let result=staged.build_inner(json,width,height,scale)?;
        *self=staged;Ok(result)
    }
    fn build_inner(&mut self,json:&str,width:f64,height:f64,scale:f64)->Result<(TreeUpdate,HashMap<NodeId,Target>)>{
        let snapshots:Vec<Snapshot>=serde_json::from_str(json).map_err(|error|invalid(&format!("Invalid accessibility snapshot: {error}")))?;
        if snapshots.len()>4096{return Err(invalid("Accessibility snapshot exceeds node limit"))}
        let mut keys=HashSet::new();let mut alive=HashSet::new();let mut nodes=Vec::new();let mut children=Vec::new();let mut focus=ROOT;let mut targets=HashMap::new();
        for snapshot in snapshots {
            if snapshot.key.is_empty()||snapshot.key.len()>4096||!keys.insert(snapshot.key.clone())||snapshot.label.len()>262_144||snapshot.value.as_ref().is_some_and(|s|s.len()>262_144)
                ||![snapshot.x,snapshot.y,snapshot.width,snapshot.height].iter().all(|n|n.is_finite())||snapshot.width<0.||snapshot.height<0.{return Err(invalid("Invalid accessibility node"))}
            // Prefix namespaces keep a user's key distinct from generated text-run identities.
            let identity=format!("node:{}:{}",snapshot.key.len(),snapshot.key);alive.insert(identity.clone());let id=self.id(identity)?;children.push(id);
            let role=match snapshot.role.as_str(){"Text"=>Role::Label,"Dialog"=>Role::Dialog,"Button"=>Role::Button,"Tab"=>Role::Tab,"Switch"=>Role::Switch,"Slider"=>Role::Slider,
                "TextField"=>if snapshot.password{Role::PasswordInput}else{Role::TextInput},"Checkbox"=>Role::CheckBox,"RadioButton"=>Role::RadioButton,"Image"=>Role::Image,"ScrollView"=>Role::ScrollView,_=>return Err(invalid("Unknown accessibility role"))};
            let mut node=Node::new(role);node.set_label(snapshot.label);
            node.set_bounds(Rect::new(snapshot.x,snapshot.y,snapshot.x+snapshot.width,snapshot.y+snapshot.height));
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
                    let mut runs=Vec::new();let mut position=0usize;let mut anchor=None;let mut caret=None;
                    for (line_index,line) in value.split_inclusive('\n').chain(if value.is_empty()||value.ends_with('\n'){Some("")}else{None}).enumerate(){
                        let graphemes=line.graphemes(true).collect::<Vec<_>>();
                        if graphemes.iter().any(|g|g.len()>255){position+=line.encode_utf16().count();continue}
                        let run_key=format!("text:{}:{}:{line_index}",snapshot.key.len(),snapshot.key);alive.insert(run_key.clone());let run_id=self.id(run_key)?;
                        let mut run=Node::new(Role::TextRun);run.set_value(line);run.set_character_lengths(graphemes.iter().map(|g|g.len() as u8).collect::<Vec<_>>());
                        let mut offsets=vec![position];for grapheme in &graphemes{position+=grapheme.encode_utf16().count();offsets.push(position)}
                        let locate=|offset:usize|offsets.binary_search(&offset).ok().map(|character_index|TextPosition{node:run_id,character_index});
                        if let Some(offset)=snapshot.anchor{if let Some(found)=locate(offset){anchor=Some(found)}}
                        if let Some(offset)=snapshot.caret{if let Some(found)=locate(offset){caret=Some(found)}}
                        target.utf16.extend(offsets.iter().copied());
                        targets.insert(run_id,Target{key:snapshot.key.clone(),actions:snapshot.actions.clone(),utf16:offsets});
                        nodes.push((run_id,run));runs.push(run_id);
                    }
                    if let(Some(anchor),Some(focus))=(anchor,caret){node.set_text_selection(TextSelection{anchor,focus})}
                    node.set_children(runs);
                }
            }
            targets.insert(id,target);nodes.push((id,node));
        }
        let mut root=Node::new(Role::Window);root.set_label(self.title.clone());root.set_bounds(Rect::new(0.,0.,width,height));root.set_transform(Affine::scale(scale));root.set_children(children);nodes.insert(0,(ROOT,root));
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
}
