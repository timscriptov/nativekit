use serde::Deserialize;
use unicode_segmentation::UnicodeSegmentation;

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all="camelCase",deny_unknown_fields)]
pub struct TextLayoutOptions {
    #[serde(default)] pub font_runs: Vec<TextFontRun>,
    #[serde(default)] pub attachments: Vec<TextInlineAttachment>,
}
#[derive(Clone, Debug, Deserialize)]
#[serde(rename_all="camelCase",deny_unknown_fields)]
pub struct TextFontRun { pub start:u32,pub end:u32,pub family:Option<String>,pub weight:Option<u32>,pub italic:Option<bool> }
#[derive(Clone, Debug, Deserialize)]
#[serde(rename_all="camelCase",deny_unknown_fields)]
pub struct TextInlineAttachment { pub start:u32,pub end:u32,pub width:f32,pub height:f32,pub baseline:Option<f32> }
#[repr(C)]
#[derive(Clone, Copy, Debug, Default)]
pub struct TextPlacedAttachment { pub index:u32,pub start:u32,pub end:u32,pub reserved:u32,pub x:f32,pub y:f32,pub width:f32,pub height:f32 }
pub(crate) struct Piece {pub begin:usize,pub end:usize,pub run:Option<usize>,pub attachment:Option<usize>}
pub(crate) struct Prepared {pub display:String,pub bytes:Vec<usize>,pub utf16:Vec<u32>,pub pieces:Vec<Piece>}
impl TextLayoutOptions {
    pub(crate) fn prepare(&self,text:&str)->Result<Prepared,String>{
        if self.font_runs.len()>1024||self.attachments.len()>2048{return Err("Text options exceed their record limits".into())}
        let mut offsets=vec![0u32];let mut count=0;
        let graphemes=text.graphemes(true).collect::<Vec<_>>();
        for grapheme in &graphemes{count+=grapheme.encode_utf16().count() as u32;offsets.push(count)}
        let mut end=0;
        for run in &self.font_runs {
            if run.start<end||run.start>=run.end||offsets.binary_search(&run.start).is_err()||offsets.binary_search(&run.end).is_err()
                ||run.family.as_ref().is_some_and(|s|s.len()>256)||run.weight.is_some_and(|w|!(1..=1000).contains(&w)){return Err("Invalid or overlapping grapheme-aligned font run".into())}
            end=run.end;
        }
        end=0;
        for attachment in &self.attachments {
            let start=offsets.binary_search(&attachment.start).map_err(|_|"Attachment start splits a grapheme")?;
            if attachment.start<end||attachment.start>=attachment.end||offsets.get(start+1)!=Some(&attachment.end)
                ||![attachment.width,attachment.height].iter().all(|n|n.is_finite()&&*n>0.&&*n<=4096.)
                ||attachment.baseline.is_some_and(|n|!n.is_finite()||!(0. ..=4096.).contains(&n)){return Err("Invalid, overlapping or non-grapheme inline attachment".into())}
            if graphemes[start].contains(['\r','\n']){return Err("A line ending cannot be an inline attachment".into())}
            end=attachment.end;
        }
        let mut display=String::new();let mut bytes=Vec::new();let mut pieces=Vec::new();let mut run=0;let mut image=0;
        for(index,grapheme)in graphemes.iter().enumerate(){
            let source=offsets[index];while run<self.font_runs.len()&&self.font_runs[run].end<=source{run+=1}
            let font=(run<self.font_runs.len()&&self.font_runs[run].start<=source).then_some(run);
            let attachment=(image<self.attachments.len()&&self.attachments[image].start==source).then_some(image);
            let begin=display.len();bytes.push(begin);
            if attachment.is_some(){display.push('\u{fffc}');image+=1}else{display.push_str(grapheme)}
            pieces.push(Piece{begin,end:display.len(),run:font,attachment});
        }
        bytes.push(display.len());Ok(Prepared{display,bytes,utf16:offsets,pieces})
    }
}
