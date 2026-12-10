use cosmic_text::{
    Attrs, AttrsList, Buffer, CacheKey, FontSystem, Metrics, Shaping, Style, SwashCache, SwashContent, Weight,
    Wrap, fontdb,
};
use std::{
    collections::{BTreeSet, HashMap},
    sync::Arc,
};
use unicode_segmentation::UnicodeSegmentation;
use crate::{TextLayoutOptions,TextPlacedAttachment};

#[repr(C)]
#[derive(Clone, Copy, Debug)]
pub struct TextStyle {
    pub size: f32,
    pub line_height: f32,
    pub scale: f32,
    pub width: f32,
    pub weight: u32,
    pub italic: u32,
    pub wrap: u32,
    pub reserved: u32,
}
impl Default for TextStyle {
    fn default() -> Self {
        Self {
            size: 16.,
            line_height: 20.,
            scale: 1.,
            width: 0.,
            weight: 400,
            italic: 0,
            wrap: 0,
            reserved: 0,
        }
    }
}
#[repr(C)]
#[derive(Clone, Copy, Debug, Default)]
pub struct TextMetrics {
    pub width: f32,
    pub height: f32,
    pub lines: u32,
    pub glyphs: u32,
    pub utf16_len: u32,
    pub boundaries: u32,
}
#[repr(C)]
#[derive(Clone, Copy, Debug, Default)]
pub struct TextRect {
    pub x: f32,
    pub y: f32,
    pub width: f32,
    pub height: f32,
}
#[repr(C)]
#[derive(Clone, Copy, Debug, Default)]
pub struct TextCaret {
    pub offset: u32,
    pub affinity: u32,
    pub x: f32,
    pub y: f32,
    pub height: f32,
}
#[repr(C)]
#[derive(Clone, Copy, Debug, Default)]
pub struct TextGlyph {
    pub id: u64,
    pub x: f32,
    pub y: f32,
    pub start: u32,
    pub end: u32,
}
#[repr(C)]
#[derive(Clone, Copy, Debug, Default)]
pub struct GlyphInfo {
    pub width: u32,
    pub height: u32,
    pub left: i32,
    pub top: i32,
    pub color: u32,
    pub bytes: u32,
}
#[derive(Debug)]
pub struct GlyphBitmap {
    pub info: GlyphInfo,
    pub pixels: Vec<u8>,
}
#[repr(C)]
#[derive(Clone, Copy, Debug, Default)]
pub struct BitmapInfo {
    pub width: u32,
    pub height: u32,
    pub left: i32,
    pub top: i32,
    pub bytes: u32,
}
pub struct TextBitmap {
    pub info: BitmapInfo,
    pub pixels: Vec<u8>,
}
#[derive(Clone, Debug)]
struct Cluster {
    start: u32,
    end: u32,
    rect: TextRect,
    rtl: bool,
}
#[derive(Clone, Debug)]
struct Line {
    start: u32,
    end: u32,
    top: f32,
    height: f32,
    width: f32,
    rtl: bool,
}

pub struct TextLayout {
    pub text: String,
    pub metrics: TextMetrics,
    pub glyphs: Vec<TextGlyph>,
    pub boundaries: Vec<u32>,
    pub scale: f32,
    pub attachments: Vec<TextPlacedAttachment>,
    clusters: Vec<Cluster>,
    lines: Vec<Line>,
    carets: Vec<[TextCaret; 2]>,
}
struct CachedGlyph {
    bitmap: Arc<GlyphBitmap>,
    touched: u64,
}
/// Explicit font input makes shaping reproducible and avoids scanning private platform font directories.
pub struct TextEngine {
    fonts: FontSystem,
    swash: SwashCache,
    keys: HashMap<CacheKey, u64>,
    glyph_keys: HashMap<u64, CacheKey>,
    cached: HashMap<u64, CachedGlyph>,
    order: BTreeSet<(u64, u64)>,
    cache_bytes: usize,
    clock: u64,
    font_bytes: usize,
}
impl TextEngine {
    pub fn new(locale: &str) -> Result<Self, String> {
        if locale.len() > 64 {
            return Err("Locale is too long".into());
        }
        let mut db = fontdb::Database::new();
        db.set_sans_serif_family("Inter");
        db.set_monospace_family("JetBrains Mono");
        db.set_serif_family("Noto Serif");
        Ok(Self {
            fonts: FontSystem::new_with_locale_and_db(locale.to_owned(), db),
            swash: SwashCache::new(),
            keys: HashMap::new(),
            glyph_keys: HashMap::new(),
            cached: HashMap::new(),
            order: BTreeSet::new(),
            cache_bytes: 0,
            clock: 0,
            font_bytes: 0,
        })
    }
    pub fn add_font(&mut self, bytes: &[u8]) -> Result<u32, String> {
        if bytes.is_empty()
            || bytes.len() > 32 * 1024 * 1024
            || self.font_bytes + bytes.len() > 64 * 1024 * 1024
        {
            return Err("Font data exceeds its limits".into());
        }
        let before = self.fonts.db().faces().count();
        self.fonts.db_mut().load_font_data(bytes.to_vec());
        let added = self.fonts.db().faces().count() - before;
        if added == 0 {
            return Err("Font data contains no supported faces".into());
        }
        self.font_bytes += bytes.len();
        Ok(added as u32)
    }
    pub fn layout(
        &mut self,
        text: &str,
        family: &str,
        style: TextStyle,
    ) -> Result<TextLayout, String> {
        self.layout_with_options(text,family,style,&TextLayoutOptions::default())
    }
    pub fn layout_with_options(&mut self,source_text:&str,family:&str,style:TextStyle,options:&TextLayoutOptions)->Result<TextLayout,String>{
        let text=source_text;
        if text.len() > 262_144
            || text.encode_utf16().count() > 65_536
            || family.len() > 256
            || self.fonts.db().is_empty()
        {
            return Err("Text or font input is unavailable or exceeds its limits".into());
        }
        if ![style.size, style.line_height, style.scale, style.width]
            .iter()
            .all(|n| n.is_finite())
            || !(1. ..=512.).contains(&style.size)
            || style.line_height < style.size * 0.5
            || style.line_height > 2048.
            || !(0.25..=8.).contains(&style.scale)
            || style.size * style.scale > 768.
            || !(0. ..=16384.).contains(&style.width)
            || !(1..=1000).contains(&style.weight)
            || style.italic > 1
            || style.wrap > 2
            || style.reserved != 0
        {
            return Err("Invalid text style".into());
        }
        let prepared=options.prepare(source_text)?;
        let mut placeholder_widths=Vec::new();
        let mut placeholder_cache=HashMap::new();
        for attachment in &options.attachments {
            let run=options.font_runs.iter().find(|run|run.start<=attachment.start&&run.end>=attachment.end);
            let mut placeholder_style=style;
            if let Some(weight)=run.and_then(|run|run.weight){placeholder_style.weight=weight}
            if let Some(italic)=run.and_then(|run|run.italic){placeholder_style.italic=u32::from(italic)}
            placeholder_style.width=0.;placeholder_style.wrap=0;
            let family=run.and_then(|run|run.family.as_deref()).unwrap_or(family);
            let key=(family.to_owned(),placeholder_style.weight,placeholder_style.italic);
            let width=if let Some(width)=placeholder_cache.get(&key){*width}else{
                let width=self.layout("\u{fffc}",family,placeholder_style)?.metrics.width;
                placeholder_cache.insert(key,width);width
            };
            placeholder_widths.push(width);
        }
        let family = match family {
            "" | "sans" | "sans-serif" => fontdb::Family::SansSerif,
            "mono" | "monospace" => fontdb::Family::Monospace,
            "serif" => fontdb::Family::Serif,
            name => fontdb::Family::Name(name),
        };
        let attrs = Attrs::new()
            .family(family)
            .weight(Weight(style.weight as u16))
            .style(if style.italic == 1 {
                Style::Italic
            } else {
                Style::Normal
            });
        let mut buffer = Buffer::new(&mut self.fonts, Metrics::new(style.size, style.line_height));
        buffer.set_wrap(match style.wrap {
            1 => Wrap::WordOrGlyph,
            2 => Wrap::Glyph,
            _ => Wrap::None,
        });
        buffer.set_size((style.width > 0.).then_some(style.width), None);
        let text=prepared.display.as_str();
        let spans=prepared.pieces.iter().map(|piece|{
            let mut value=attrs.clone();
            if let Some(index)=piece.run {
                let run=&options.font_runs[index];
                if let Some(family)=run.family.as_deref(){value=value.family(match family{""|"sans"|"sans-serif"=>fontdb::Family::SansSerif,"mono"|"monospace"=>fontdb::Family::Monospace,"serif"=>fontdb::Family::Serif,other=>fontdb::Family::Name(other)})}
                if let Some(weight)=run.weight{value=value.weight(Weight(weight as u16))}
                if let Some(italic)=run.italic{value=value.style(if italic{Style::Italic}else{Style::Normal})}
            }
            if let Some(index)=piece.attachment{
                let attachment=&options.attachments[index];
                value=value.metadata(index+1).letter_spacing((attachment.width-placeholder_widths[index])/style.size)
                    .metrics(Metrics::new(style.size,style.line_height.max(attachment.height)));
            }
            (&text[piece.begin..piece.end],value)
        }).collect::<Vec<_>>();
        // Rich-text paragraph construction normalizes endings and drops the final
        // empty paragraph. Preserve source line structure, then apply attributes
        // to each line in one forward sweep so UTF-16 mapping stays exact.
        buffer.set_text(text,&attrs,Shaping::Advanced,None);
        let mut base=0;
        let mut first_piece=0;
        for line in &mut buffer.lines {
            let end=base+line.text().len();
            let mut attributes=AttrsList::new(&attrs);
            while first_piece<prepared.pieces.len()&&prepared.pieces[first_piece].end<=base {first_piece+=1;}
            let mut index=first_piece;
            while index<prepared.pieces.len()&&prepared.pieces[index].begin<end {
                let piece=&prepared.pieces[index];
                let begin=piece.begin.max(base);
                let finish=piece.end.min(end);
                if begin<finish {attributes.add_span(begin-base..finish-base,&spans[index].1);}
                index+=1;
            }
            first_piece=index;
            base=end+line.ending().as_str().len();
            line.set_attrs_list(attributes);
        }
        buffer.shape_until_scroll(&mut self.fonts,false);
        let bytes=prepared.bytes;
        let utf16=prepared.utf16;
        let count=*utf16.last().unwrap();
        let floor = |byte: usize| {
            let at = bytes.partition_point(|&b| b <= byte).saturating_sub(1);
            utf16[at]
        };
        let ceil = |byte: usize| {
            let at = bytes.partition_point(|&b| b < byte).min(bytes.len() - 1);
            utf16[at]
        };
        let mut paragraph_bytes = Vec::new();
        let mut start = 0;
        for line in &buffer.lines {
            paragraph_bytes.push(start);
            start += line.text().len() + line.ending().as_str().len();
        }
        let mut glyphs = Vec::new();
        let mut attachments=Vec::new();
        let mut clusters: Vec<Cluster> = Vec::new();
        let mut cluster_index = HashMap::new();
        let mut lines = Vec::new();
        let mut width = 0f32;
        let mut height = 0f32;
        for run in buffer.layout_runs() {
            if lines.len() >= 4096 || glyphs.len() + run.glyphs.len() > 100_000 {
                return Err("Text layout exceeds its limits".into());
            }
            let base = paragraph_bytes[run.line_i];
            width = width.max(run.line_w);
            height = height.max(run.line_top + run.line_height);
            let line_start = run
                .glyphs
                .iter()
                .map(|g| base + g.start)
                .min()
                .unwrap_or(base);
            let line_end = run
                .glyphs
                .iter()
                .map(|g| base + g.end)
                .max()
                .unwrap_or(base);
            lines.push(Line {
                start: floor(line_start),
                end: ceil(line_end),
                top: run.line_top,
                height: run.line_height,
                width: run.line_w,
                rtl: run.rtl,
            });
            for glyph in run.glyphs {
                if glyph.metadata>0 {
                    let index=glyph.metadata-1;
                    let attachment=&options.attachments[index];
                    if attachments.iter().any(|placed:&TextPlacedAttachment|placed.index==index as u32){return Err("Inline attachment did not shape as one object".into())}
                    attachments.push(TextPlacedAttachment{index:index as u32,start:floor(base+glyph.start),end:ceil(base+glyph.end),reserved:0,
                        x:glyph.x,y:attachment.baseline.map_or(run.line_top+(run.line_height-attachment.height)/2.,|baseline|run.line_y-baseline),width:glyph.w,height:attachment.height});
                }else {
                let physical = glyph.physical((0., run.line_y * style.scale), style.scale);
                let id = if let Some(&id) = self.keys.get(&physical.cache_key) {
                    id
                } else {
                    if self.keys.len() >= 100_000 {
                        return Err("Glyph key capacity exceeded".into());
                    }
                    let id = (self.keys.len() + 1) as u64;
                    self.keys.insert(physical.cache_key, id);
                    self.glyph_keys.insert(id, physical.cache_key);
                    id
                };
                glyphs.push(TextGlyph {
                    id,
                    x: physical.x as f32 / style.scale,
                    y: physical.y as f32 / style.scale,
                    start: floor(base + glyph.start),
                    end: ceil(base + glyph.end),
                });
                }
                let cluster = &run.text[glyph.start..glyph.end];
                let total = cluster.graphemes(true).count().max(1);
                let advance = glyph.w / total as f32;
                if advance <= 0. {
                    continue;
                }
                for (i, (byte, grapheme)) in cluster.grapheme_indices(true).enumerate() {
                    let x = if glyph.level.is_rtl() {
                        glyph.x + glyph.w - (i + 1) as f32 * advance
                    } else {
                        glyph.x + i as f32 * advance
                    };
                    let begin = floor(base + glyph.start + byte);
                    let end = ceil(base + glyph.start + byte + grapheme.len());
                    let key = (begin, end, lines.len() - 1, glyph.level.is_rtl());
                    if let Some(&index) = cluster_index.get(&key) {
                        let old: &mut Cluster = &mut clusters[index];
                        let right = (old.rect.x + old.rect.width).max(x + advance);
                        old.rect.x = old.rect.x.min(x);
                        old.rect.width = right - old.rect.x;
                    } else {
                        cluster_index.insert(key, clusters.len());
                        clusters.push(Cluster {
                            start: begin,
                            end,
                            rect: TextRect {
                                x,
                                y: run.line_top,
                                width: advance,
                                height: run.line_height,
                            },
                            rtl: glyph.level.is_rtl(),
                        });
                    }
                }
            }
        }
        let metrics = TextMetrics {
            width: if style.width > 0. { style.width } else { width },
            height,
            lines: lines.len() as u32,
            glyphs: glyphs.len() as u32,
            utf16_len: count,
            boundaries: utf16.len() as u32,
        };
        let carets = caret_graph(&clusters, &lines, &utf16);
        Ok(TextLayout {
            text: source_text.to_owned(),
            metrics,
            glyphs,
            boundaries: utf16,
            scale: style.scale,
            attachments,
            clusters,
            lines,
            carets,
        })
    }
    pub fn glyph(&mut self, id: u64) -> Result<Arc<GlyphBitmap>, String> {
        self.clock += 1;
        if let Some(entry) = self.cached.get_mut(&id) {
            self.order.remove(&(entry.touched, id));
            entry.touched = self.clock;
            self.order.insert((self.clock, id));
            return Ok(entry.bitmap.clone());
        }
        let key = *self
            .glyph_keys
            .get(&id)
            .ok_or("Glyph handle is unavailable")?;
        let image = self.swash.get_image_uncached(&mut self.fonts, key);
        let bitmap = if let Some(image) = image {
            let color = image.content == SwashContent::Color;
            let pixels = if image.content == SwashContent::SubpixelMask {
                image
                    .data
                    .chunks_exact(4)
                    .map(|p| p[0].max(p[1]).max(p[2]))
                    .collect()
            } else {
                image.data
            };
            GlyphBitmap {
                info: GlyphInfo {
                    width: image.placement.width,
                    height: image.placement.height,
                    left: image.placement.left,
                    top: image.placement.top,
                    color: color as u32,
                    bytes: pixels.len() as u32,
                },
                pixels,
            }
        } else {
            GlyphBitmap {
                info: GlyphInfo::default(),
                pixels: Vec::new(),
            }
        };
        let bitmap = Arc::new(bitmap);
        self.cache_bytes += bitmap.pixels.len();
        self.order.insert((self.clock, id));
        self.cached.insert(
            id,
            CachedGlyph {
                bitmap: bitmap.clone(),
                touched: self.clock,
            },
        );
        while self.cached.len() > 4096 || self.cache_bytes > 32 * 1024 * 1024 {
            let (_, victim) = self.order.pop_first().unwrap();
            let removed = self.cached.remove(&victim).unwrap();
            self.cache_bytes -= removed.bitmap.pixels.len();
        }
        Ok(bitmap)
    }
    pub fn raster(
        &mut self,
        layout: &TextLayout,
        color: u32,
        padding: u32,
    ) -> Result<TextBitmap, String> {
        if padding > 256 {
            return Err("Text padding exceeds its limit".into());
        }
        let mut images = Vec::with_capacity(layout.glyphs.len());
        let mut left = 0i32;
        let mut top = 0i32;
        let mut right = (layout.metrics.width * layout.scale).ceil() as i32;
        let mut bottom = (layout.metrics.height * layout.scale).ceil() as i32;
        for glyph in &layout.glyphs {
            let bitmap = self.glyph(glyph.id)?;
            let x = (glyph.x * layout.scale).round() as i32 + bitmap.info.left;
            let y = (glyph.y * layout.scale).round() as i32 - bitmap.info.top;
            left = left.min(x);
            top = top.min(y);
            right = right.max(x + bitmap.info.width as i32);
            bottom = bottom.max(y + bitmap.info.height as i32);
            images.push((x, y, bitmap));
        }
        left -= padding as i32;
        top -= padding as i32;
        right += padding as i32;
        bottom += padding as i32;
        let width = (right - left).max(1) as u32;
        let height = (bottom - top).max(1) as u32;
        if width > 8192 || height > 8192 || u64::from(width) * u64::from(height) > 16_777_216 {
            return Err("Text raster exceeds its limits".into());
        }
        let mut pixels = vec![0u8; width as usize * height as usize * 4];
        let tint = [
            (color >> 16) as u8,
            (color >> 8) as u8,
            color as u8,
            (color >> 24) as u8,
        ];
        for (x, y, bitmap) in images {
            for row in 0..bitmap.info.height as usize {
                for col in 0..bitmap.info.width as usize {
                    let pos = row * bitmap.info.width as usize + col;
                    let source = if bitmap.info.color == 1 {
                        let p = &bitmap.pixels[pos * 4..pos * 4 + 4];
                        [
                            p[0],
                            p[1],
                            p[2],
                            ((u32::from(p[3]) * u32::from(tint[3]) + 127) / 255) as u8,
                        ]
                    } else {
                        [
                            tint[0],
                            tint[1],
                            tint[2],
                            ((u32::from(bitmap.pixels[pos]) * u32::from(tint[3]) + 127) / 255)
                                as u8,
                        ]
                    };
                    let at =
                        (((y - top) as usize + row) * width as usize + (x - left) as usize + col)
                            * 4;
                    blend(&mut pixels[at..at + 4], source);
                }
            }
        }
        Ok(TextBitmap {
            info: BitmapInfo {
                width,
                height,
                left,
                top,
                bytes: pixels.len() as u32,
            },
            pixels,
        })
    }
}
impl TextLayout {
    pub fn normalize(&self, offset: u32, affinity: u32) -> u32 {
        let offset = offset.min(self.metrics.utf16_len);
        match self.boundaries.binary_search(&offset) {
            Ok(i) => self.boundaries[i],
            Err(i) => {
                self.boundaries[if affinity == 1 {
                    i.min(self.boundaries.len() - 1)
                } else {
                    i.saturating_sub(1)
                }]
            }
        }
    }
    pub fn caret(&self, offset: u32, affinity: u32) -> TextCaret {
        let offset = self.normalize(offset, affinity);
        let index = self.boundaries.binary_search(&offset).unwrap();
        self.carets[index][usize::from(affinity == 1)]
    }
    pub fn hit(&self, x: f32, y: f32) -> TextCaret {
        let Some(line) = self
            .lines
            .iter()
            .find(|l| y >= l.top && y < l.top + l.height)
            .or_else(|| {
                self.lines
                    .iter()
                    .min_by(|a, b| distance_y(a, y).total_cmp(&distance_y(b, y)))
            })
        else {
            return self.caret(0, 1);
        };
        let mut nearest = None;
        let mut distance = f32::INFINITY;
        for cluster in self.clusters.iter().filter(|c| c.rect.y == line.top) {
            for (position, offset, affinity) in [
                (
                    cluster.rect.x,
                    if cluster.rtl {
                        cluster.end
                    } else {
                        cluster.start
                    },
                    if cluster.rtl { 0 } else { 1 },
                ),
                (
                    cluster.rect.x + cluster.rect.width,
                    if cluster.rtl {
                        cluster.start
                    } else {
                        cluster.end
                    },
                    if cluster.rtl { 1 } else { 0 },
                ),
            ] {
                let d = (position - x).abs();
                if d < distance {
                    distance = d;
                    nearest = Some(TextCaret {
                        offset,
                        affinity,
                        x: position,
                        y: line.top,
                        height: line.height,
                    });
                }
            }
        }
        nearest.unwrap_or(TextCaret {
            offset: line.start,
            affinity: 1,
            x: 0.,
            y: line.top,
            height: line.height,
        })
    }
    pub fn selection(&self, start: u32, end: u32) -> Vec<TextRect> {
        if start == end {
            return Vec::new();
        }
        let (start, end) = (
            self.normalize(start.min(end), 0),
            self.normalize(start.max(end), 1),
        );
        if start == end {
            return Vec::new();
        }
        let mut spans: Vec<_> = self
            .clusters
            .iter()
            .filter(|c| c.start < end && c.end > start)
            .map(|c| c.rect)
            .collect();
        spans.sort_by(|a, b| a.y.total_cmp(&b.y).then(a.x.total_cmp(&b.x)));
        let mut out: Vec<TextRect> = Vec::new();
        for rect in spans {
            if let Some(last) = out
                .last_mut()
                .filter(|last| last.y == rect.y && rect.x <= last.x + last.width + 0.01)
            {
                last.width = (last.x + last.width).max(rect.x + rect.width) - last.x;
            } else {
                out.push(rect);
            }
        }
        out
    }
}
// Build both affinities once. Visual navigation must not rescan all clusters for every
// grapheme in a document (quadratic for a long editor), and soft-wrap/BiDi twins survive.
fn caret_graph(clusters: &[Cluster], lines: &[Line], boundaries: &[u32]) -> Vec<[TextCaret; 2]> {
    let mut preferred: HashMap<u32, [Option<TextCaret>; 2]> = HashMap::new();
    let mut fallback = HashMap::new();
    for cluster in clusters {
        let before = TextCaret {
            offset: cluster.end, affinity: 0,
            x: cluster.rect.x + if cluster.rtl { 0. } else { cluster.rect.width },
            y: cluster.rect.y, height: cluster.rect.height,
        };
        let after = TextCaret {
            offset: cluster.start, affinity: 1,
            x: cluster.rect.x + if cluster.rtl { cluster.rect.width } else { 0. },
            y: cluster.rect.y, height: cluster.rect.height,
        };
        preferred.entry(cluster.end).or_default()[0].get_or_insert(before);
        preferred.entry(cluster.start).or_default()[1] = Some(after);
        fallback.entry(cluster.start).or_insert(after);
        fallback.entry(cluster.end).or_insert(before);
    }
    boundaries.iter().map(|&offset| {
        let fallback = fallback.get(&offset).copied().unwrap_or_else(|| {
            let line = lines.iter().find(|line| line.start <= offset && line.end >= offset).or_else(|| lines.last());
            TextCaret { offset, affinity: 1,
                x: line.map_or(0., |line| if line.rtl { line.width } else { 0. }),
                y: line.map_or(0., |line| line.top), height: line.map_or(0., |line| line.height),
            }
        });
        let edges = preferred.get(&offset).copied().unwrap_or_default();
        [0, 1].map(|affinity| TextCaret { affinity: affinity as u32, ..edges[affinity].unwrap_or(fallback) })
    }).collect()
}

fn distance_y(line: &Line, y: f32) -> f32 {
    if y < line.top {
        line.top - y
    } else {
        (y - line.top - line.height).max(0.)
    }
}
fn blend(dest: &mut [u8], source: [u8; 4]) {
    let sa = u32::from(source[3]);
    let da = u32::from(dest[3]);
    let a = sa * 255 + da * (255 - sa);
    if a == 0 {
        return;
    }
    for c in 0..3 {
        dest[c] = ((u32::from(source[c]) * sa * 255 + u32::from(dest[c]) * da * (255 - sa) + a / 2)
            / a) as u8;
    }
    dest[3] = ((a + 127) / 255) as u8;
}
