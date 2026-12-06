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
