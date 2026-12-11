use nativekit_text::*;
fn fonts() -> TextEngine {
    let mut e = TextEngine::new("ru").unwrap();
    for font in [
        include_bytes!("../../src/resources/fonts/Inter.ttf").as_slice(),
        include_bytes!("../../src/resources/fonts/NotoSerif.ttf").as_slice(),
        include_bytes!("../../src/resources/fonts/JetBrainsMono-Regular.ttf").as_slice(),
        include_bytes!("../../src/resources/fonts/NotoSansArabic.ttf").as_slice(),
        include_bytes!("../../src/resources/fonts/NotoSansHebrew.ttf").as_slice(),
    ] {
        e.add_font(font).unwrap();
    }
    e
}
#[test]
fn shaping_measuring_and_rasterizing_use_the_same_font_and_scale() {
    let mut e = fonts();
    let style = TextStyle {
        size: 28.,
        line_height: 35.,
        scale: 2.,
        ..Default::default()
    };
    let layout = e.layout("AV office Привет", "sans", style).unwrap();
    let end = layout.caret(layout.metrics.utf16_len, 0);
    assert!(
        (end.x - layout.metrics.width).abs() < 0.01,
        "end={end:?} metrics={:?}",
        layout.metrics
    );
    let a = e.layout("A", "sans", style).unwrap().metrics.width;
    let v = e.layout("V", "sans", style).unwrap().metrics.width;
    assert!(
        e.layout("AV", "sans", style).unwrap().metrics.width < a + v - 0.1,
        "Kerning was not applied"
    );
    let bitmap = e.raster(&layout, 0x8064c832, 4).unwrap();
    assert!(bitmap.pixels.chunks_exact(4).any(|p| p[3] > 0));
    assert!(bitmap.pixels.chunks_exact(4).all(|p| p[3] <= 128));
    assert!(
        bitmap
            .pixels
            .chunks_exact(4)
            .filter(|p| p[3] > 0)
            .all(|p| p[0] == 100 && p[1] == 200 && p[2] == 50)
    );
    assert!(bitmap.info.width as f32 >= layout.metrics.width * 2.);
    for glyph in &layout.glyphs {
        let b = e.glyph(glyph.id).unwrap();
        assert_eq!(
            b.pixels.len(),
            b.info.width as usize * b.info.height as usize * if b.info.color == 1 { 4 } else { 1 }
        );
    }
    let ffi = e.layout("ffi", "serif", style).unwrap();
    assert!(ffi.glyphs.len() < 3, "Ligature shaping is missing");
    assert!(
        e.layout(
            "bad",
            "sans",
            TextStyle {
                scale: f32::NAN,
                ..style
            }
        )
        .is_err()
    );
}
#[test]
fn cursor_and_hit_testing_never_split_surrogates_marks_or_joined_emoji() {
    let mut e = fonts();
    let layout = e
        .layout("a😀e\u{301}👨‍👩‍👧‍👦b", "sans", TextStyle::default())
        .unwrap();
    assert_eq!(layout.boundaries, [0, 1, 3, 5, 16, 17]);
    for index in 0..=17 {
        for affinity in 0..=1 {
            let c = layout.caret(index, affinity);
            assert!(layout.boundaries.contains(&c.offset));
        }
    }
    assert_eq!(layout.caret(2, 0).offset, 1);
    assert_eq!(layout.caret(2, 1).offset, 3);
    for x in -2..=(layout.metrics.width.ceil() as i32 + 2) {
        assert!(
            layout
                .boundaries
                .contains(&layout.hit(x as f32, 10.).offset)
        );
    }
    assert!(layout.selection(2, 2).is_empty());
}
#[test]
fn rtl_ligatures_and_mixed_direction_selection_follow_visual_geometry() {
    let mut e = fonts();
    let style = TextStyle {
        size: 24.,
        line_height: 30.,
        ..Default::default()
    };
    let arabic = e.layout("لا", "Noto Sans Arabic", style).unwrap();
    assert!(arabic.caret(0, 1).x > arabic.caret(2, 0).x);
    let first = arabic.selection(0, 1);
    let second = arabic.selection(1, 2);
    assert_eq!(first.len(), 1);
    assert_eq!(second.len(), 1);
    assert!(first[0].x >= second[0].x + second[0].width - 0.01);
    let mixed = e.layout("abc שלום سلام xyz", "sans", style).unwrap();
    let mut disjoint = false;
    for &start in &mixed.boundaries {
        for &end in &mixed.boundaries {
            if start < end && mixed.selection(start, end).len() > 1 {
                disjoint = true;
            }
        }
    }
    assert!(
        disjoint,
        "Mixed BiDi selection should contain disjoint visual ranges"
    );
    for &offset in &mixed.boundaries {
        for affinity in 0..=1 {
            let c = mixed.caret(offset, affinity);
            let hit = mixed.hit(c.x, c.y + c.height * 0.5);
            assert!((hit.x - c.x).abs() < 0.1);
        }
    }
}
#[test]
fn wrapped_lines_and_crlf_keep_utf16_offsets_and_empty_last_line() {
    let mut e = fonts();
    let input = "one two three\r\nlast\n";
    let layout = e
        .layout(
            input,
            "sans",
            TextStyle {
                width: 50.,
                wrap: 1,
                ..Default::default()
            },
        )
        .unwrap();
    assert!(layout.metrics.lines >= 4);
    let end = layout.caret(input.encode_utf16().count() as u32, 1);
    assert!(end.y > 20.);
    assert_eq!(end.offset, layout.metrics.utf16_len);
    let below = layout.hit(10., layout.metrics.height + 20.);
    assert_eq!(below.offset, layout.metrics.utf16_len);
    let empty = e.layout("", "sans", TextStyle::default()).unwrap();
    assert_eq!(empty.metrics.width, 0.);
    assert_eq!(empty.metrics.lines, 1);
    assert_eq!(empty.caret(99, 1).offset, 0);
}

#[test]
fn attributed_line_endings_preserve_empty_rows_and_source_offsets() {
    let mut engine=fonts();
    for text in ["a\r\nb\n", "a\nb\r\n", "\r\n", "\n", "a\n\n"] {
        let length=text.encode_utf16().count() as u32;
        let options=TextLayoutOptions {font_runs:vec![TextFontRun {
            start:0,end:length,family:None,weight:Some(700),italic:None,
        }],attachments:vec![]};
        let layout=engine.layout_with_options(text,"sans",TextStyle::default(),&options).unwrap();
        let end=layout.caret(length,1);
        assert!((end.y+end.height-layout.metrics.height).abs()<0.1,"{text:?}: missing final empty row");
        assert_eq!(layout.hit(10.,layout.metrics.height+20.).offset,length,"{text:?}");
        if let Some(byte)=text.find('b') {
            let offset=text[..byte].encode_utf16().count() as u32;
            assert!(layout.glyphs.iter().any(|glyph|glyph.start==offset),"{text:?}: line-ending offset changed");
        }
    }
}

#[test]
fn attributed_fonts_match_whole_run_shaping_and_attachments_wrap_before_placement() {
    let mut engine=fonts();let style=TextStyle::default();
    let options=TextLayoutOptions{font_runs:vec![TextFontRun{start:0,end:6,family:Some("serif".into()),weight:Some(700),italic:Some(true)}],attachments:vec![]};
    let attributed=engine.layout_with_options("office","sans",style,&options).unwrap();
    let standalone=engine.layout("office","serif",TextStyle{weight:700,italic:1,..style}).unwrap();
    assert!((attributed.metrics.width-standalone.metrics.width).abs()<0.01);
    assert_eq!(attributed.glyphs.iter().map(|g|g.id).collect::<Vec<_>>(),standalone.glyphs.iter().map(|g|g.id).collect::<Vec<_>>());
    let a=engine.layout("a","sans",style).unwrap().metrics.width;
    let emoji=TextLayoutOptions{font_runs:vec![],attachments:vec![TextInlineAttachment{start:1,end:12,width:34.,height:27.,baseline:None}]};
    let wrapped=engine.layout_with_options("a👨‍👩‍👧‍👦b","sans",TextStyle{width:a+33.,wrap:1,..style},&emoji).unwrap();
    assert_eq!(wrapped.text,"a👨‍👩‍👧‍👦b");assert_eq!(wrapped.boundaries,[0,1,12,13]);assert_eq!(wrapped.attachments.len(),1);
    let image=wrapped.attachments[0];assert!((image.width-34.).abs()<0.01);assert_eq!((image.start,image.end),(1,12));
    assert!(image.y>wrapped.caret(0,1).y);assert!(wrapped.caret(1,1).height>=27.);
    assert!(wrapped.glyphs.iter().all(|glyph|glyph.end<=1||glyph.start>=12));
    assert!(wrapped.selection(1,12).iter().any(|rect|(rect.width-34.).abs()<0.01));
    let rtl=engine.layout_with_options("אב😀ג","sans",style,&TextLayoutOptions{font_runs:vec![],attachments:vec![TextInlineAttachment{start:2,end:4,width:23.,height:18.,baseline:Some(15.)}]}).unwrap();
    assert!(rtl.caret(2,1).x>rtl.caret(4,0).x);assert!((rtl.attachments[0].width-23.).abs()<0.01);
}
#[test]
fn options_reject_split_overlapping_and_nonfinite_ranges_before_shaping() {
    let mut engine=fonts();let style=TextStyle::default();
    for options in [
        TextLayoutOptions{font_runs:vec![TextFontRun{start:1,end:2,family:None,weight:None,italic:Some(true)}],attachments:vec![]},
        TextLayoutOptions{font_runs:vec![],attachments:vec![TextInlineAttachment{start:0,end:2,width:f32::NAN,height:20.,baseline:None}]},
        TextLayoutOptions{font_runs:vec![],attachments:vec![TextInlineAttachment{start:0,end:1,width:20.,height:20.,baseline:None}]},
    ]{assert!(engine.layout_with_options("a\u{301}","sans",style,&options).is_err())}
    assert!(engine.layout_with_options("ok","sans",style,&TextLayoutOptions::default()).is_ok());
}
