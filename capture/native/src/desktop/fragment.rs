//! Express QTMux track-local fragments on the observed common clock using movie edits.
//! Only moov/moof metadata is retained; mdat payload is copied directly into owned staging.
use crate::Result;
use std::io::{Seek, SeekFrom, Write};
const MAX_METADATA: usize = 1024 * 1024;
const MAX_MEDIA: u64 = 64 * 1024 * 1024;
const MAX_BOXES: usize = 512;
const MAX_SAMPLES: usize = 65536;
#[derive(Clone, Copy)]
struct Atom<'a> {
    kind: [u8; 4],
    bytes: &'a [u8],
    header: usize,
}
impl<'a> Atom<'a> {
    fn payload(self) -> &'a [u8] {
        &self.bytes[self.header..]
    }
}
fn u32_at(data: &[u8], at: usize) -> Result<u32> {
    Ok(u32::from_be_bytes(
        data.get(at..at.checked_add(4).ok_or("MP4 offset overflow")?)
            .ok_or("Truncated MP4 integer")?
            .try_into()
            .map_err(|_| "MP4 integer length")?,
    ))
}
fn u64_at(data: &[u8], at: usize) -> Result<u64> {
    Ok(u64::from_be_bytes(
        data.get(at..at.checked_add(8).ok_or("MP4 offset overflow")?)
            .ok_or("Truncated MP4 integer")?
            .try_into()
            .map_err(|_| "MP4 integer length")?,
    ))
}
fn atoms(data: &[u8]) -> Result<Vec<Atom<'_>>> {
    let mut out = Vec::new();
    let mut at = 0usize;
    while at < data.len() {
        if out.len() >= MAX_BOXES {
            return Err("MP4 metadata box count exceeded budget".into());
        }
        let size = u32_at(data, at)?;
        let kind: [u8; 4] = data
            .get(at + 4..at + 8)
            .ok_or("Truncated MP4 box")?
            .try_into()
            .map_err(|_| "MP4 type length")?;
        let (size, header) = if size == 1 {
            (
                usize::try_from(u64_at(data, at + 8)?).map_err(|_| "MP4 box size overflow")?,
                16,
            )
        } else {
            (size as usize, 8)
        };
        if size < header {
            return Err("Unsupported zero-sized or invalid MP4 metadata box".into());
        }
        let end = at.checked_add(size).ok_or("MP4 box range overflow")?;
        let bytes = data.get(at..end).ok_or("Truncated MP4 metadata box")?;
        out.push(Atom {
            kind,
            bytes,
            header,
        });
        at = end;
    }
    Ok(out)
}
fn unique<'a>(boxes: &[Atom<'a>], kind: &[u8; 4]) -> Result<Atom<'a>> {
    let mut found = boxes.iter().filter(|atom| &atom.kind == kind);
    let value = found
        .next()
        .copied()
        .ok_or("Required MP4 metadata box missing")?;
    if found.next().is_some() {
        return Err("Duplicate MP4 metadata box".into());
    }
    Ok(value)
}
fn rebox(atom: Atom<'_>, payload: &[u8]) -> Result<Vec<u8>> {
    let size = payload
        .len()
        .checked_add(atom.header)
        .ok_or("MP4 rebuilt box overflow")?;
    if size > MAX_METADATA + 64 {
        return Err("Rebuilt MP4 metadata exceeds budget".into());
    }
    let mut out = Vec::with_capacity(size);
    if atom.header == 16 {
        out.extend_from_slice(&1u32.to_be_bytes());
        out.extend_from_slice(&atom.kind);
        out.extend_from_slice(&(size as u64).to_be_bytes());
    } else {
        out.extend_from_slice(
            &u32::try_from(size)
                .map_err(|_| "MP4 size overflow")?
                .to_be_bytes(),
        );
        out.extend_from_slice(&atom.kind);
    }
    out.extend_from_slice(payload);
    Ok(out)
}
// Keep only bounded initialization metadata. Version-one fields reserve enough space for
// final durations without relocating any already-streamed mdat or fragment-relative address.
fn timed_header(atom: Atom<'_>, track: bool, scale: Option<u32>) -> Result<Vec<u8>> {
    let source = atom.payload();
    let (duration_at, width) = match (source.first(), track) {
        (Some(0), false) => (16, 4),
        (Some(1), false) => (24, 8),
        (Some(0), true) => (20, 4),
        (Some(1), true) => (28, 8),
        _ => return Err("Unsupported MP4 timed header version".into()),
    };
    let duration = if width == 4 {
        u64::from(u32_at(source, duration_at)?)
    } else {
        u64_at(source, duration_at)?
    };
    if duration != 0
        && duration
            != if width == 4 {
                u64::from(u32::MAX)
            } else {
                u64::MAX
            }
    {
        return Err("Unexpected pre-finalized MP4 duration".into());
    }
    let mut payload = source.to_vec();
    if width == 4 {
        payload = vec![1, source[1], source[2], source[3]];
        payload.extend_from_slice(&u64::from(u32_at(source, 4)?).to_be_bytes());
        payload.extend_from_slice(&u64::from(u32_at(source, 8)?).to_be_bytes());
        payload.extend_from_slice(&source[12..duration_at]);
        payload.extend_from_slice(&0u64.to_be_bytes());
        payload.extend_from_slice(&source[duration_at + 4..]);
    }
    let at = if track { 28 } else { 24 };
    payload[at..at + 8].fill(0);
    if let Some(scale) = scale {
        payload[20..24].copy_from_slice(&scale.to_be_bytes());
    }
    rebox(atom, &payload)
}
fn new_box(kind: &[u8; 4], payload: &[u8]) -> Result<Vec<u8>> {
    rebox(
        Atom {
            kind: *kind,
            bytes: &[],
            header: 8,
        },
        payload,
    )
}
fn gcd(mut a: u32, mut b: u32) -> u32 {
    while b != 0 {
        (a, b) = (b, a % b);
    }
    a
}
struct Initialization {
    bytes: Vec<u8>,
    offset: u64,
    scale: u32,
}
#[derive(Clone)]
struct Track {
    id: u32,
    scale: u32,
    kind: usize,           // 0 audio, 1 video
    offset: Option<u64>,   // Common-clock delay represented by the movie empty edit.
    previous: Option<u64>, // Track-local decode end.
}
struct Pending {
    kind: [u8; 4],
    size: usize,
    bytes: Vec<u8>,
}
pub(super) struct Output {
    video: bool,
    header: Vec<u8>,
    pending: Option<Pending>,
    remaining: u64,
    tracks: Vec<Track>,
    initialized: bool,
    ftyp: bool,
    media: bool,
    expected_media: Option<u64>,
    written: u64,
    initialization: Option<Initialization>,
    finalized: bool,
}
impl Output {
    pub fn new(video: bool) -> Self {
        Self {
            video,
            header: Vec::with_capacity(16),
            pending: None,
            remaining: 0,
            tracks: Vec::new(),
            initialized: false,
            ftyp: false,
            media: false,
            expected_media: None,
            written: 0,
            initialization: None,
            finalized: false,
        }
    }
    fn emit(&mut self, writer: &mut impl Write, bytes: &[u8]) -> Result<()> {
        writer
            .write_all(bytes)
            .map_err(|error| format!("Write capture output: {error}"))?;
        self.written = self
            .written
            .checked_add(bytes.len() as u64)
            .ok_or("Recording output length overflow")?;
        Ok(())
    }
    pub fn write(
        &mut self,
        mut bytes: &[u8],
        writer: &mut impl Write,
        starts: [Option<i128>; 2],
    ) -> Result<()> {
        if self.finalized {
            return Err("MP4 output was already finalized".into());
        }
        while !bytes.is_empty() {
            if self.remaining > 0 {
                let size = self.remaining.min(bytes.len() as u64) as usize;
                self.emit(writer, &bytes[..size])?;
                self.remaining -= size as u64;
                bytes = &bytes[size..];
                continue;
            }
            if let Some(pending) = self.pending.as_mut() {
                let size = (pending.size - pending.bytes.len()).min(bytes.len());
                pending.bytes.extend_from_slice(&bytes[..size]);
                bytes = &bytes[size..];
                if pending.bytes.len() == pending.size {
                    let pending = self.pending.take().ok_or("Lost MP4 metadata state")?;
                    let transformed = if &pending.kind == b"moov" {
                        self.moov(&pending.bytes)?
                    } else {
                        self.moof(&pending.bytes, starts)?
                    };
                    self.emit(writer, &transformed)?;
                }
                continue;
            }
            let needed = if self.header.len() >= 8 && u32_at(&self.header, 0)? == 1 {
                16
            } else {
                8
            };
            let take = (needed - self.header.len()).min(bytes.len());
            self.header.extend_from_slice(&bytes[..take]);
            bytes = &bytes[take..];
            if self.header.len() < needed {
                continue;
            }
            if needed == 8 && u32_at(&self.header, 0)? == 1 {
                continue;
            }
            let size = if needed == 16 {
                u64_at(&self.header, 8)?
            } else {
                u64::from(u32_at(&self.header, 0)?)
            };
            if size < needed as u64 {
                return Err("Unsupported zero-sized or invalid MP4 stream box".into());
            }
            let kind: [u8; 4] = self.header[4..8]
                .try_into()
                .map_err(|_| "MP4 type length")?;
            if self.expected_media.is_some() && &kind != b"mdat" {
                return Err("MP4 fragment is not followed directly by its media box".into());
            }
            match &kind {
                b"moov" | b"moof" => {
                    if size > MAX_METADATA as u64 {
                        return Err("MP4 metadata exceeds its 1 MiB budget".into());
                    }
                    self.pending = Some(Pending {
                        kind,
                        size: size as usize,
                        bytes: std::mem::take(&mut self.header),
                    });
                    if size == needed as u64 {
                        return Err("Empty MP4 metadata box".into());
                    }
                }
                b"mdat" => {
                    if !self.initialized
                        || size > MAX_MEDIA
                        || needed != 8
                        || self.expected_media.take() != Some(size - 8)
                    {
                        return Err(
                            "Unexpected/oversized MP4 media fragment or sample-size mismatch"
                                .into(),
                        );
                    }
                    self.media = true;
                    let header = std::mem::take(&mut self.header);
                    self.emit(writer, &header)?;
                    self.remaining = size - needed as u64;
                }
                b"ftyp" | b"free" | b"skip" | b"wide" => {
                    if size > MAX_METADATA as u64 {
                        return Err("MP4 auxiliary box exceeds budget".into());
                    }
                    if &kind == b"ftyp" {
                        if self.ftyp || self.initialized {
                            return Err("Duplicate or misplaced MP4 file type".into());
                        }
                        self.ftyp = true;
                    }
                    let header = std::mem::take(&mut self.header);
                    self.emit(writer, &header)?;
                    self.remaining = size - needed as u64;
                }
                // Index offsets would need rewriting when v0 tfdt grows. Streamable QTMux emits none.
                _ => return Err("Unsupported indexed/unknown fragmented MP4 layout".into()),
            }
        }
        Ok(())
    }
    fn moov(&mut self, bytes: &[u8]) -> Result<Vec<u8>> {
        if self.initialized || !self.ftyp {
            return Err("Unexpected MP4 initialization metadata".into());
        }
        let outer = atoms(bytes)?;
        let moov = unique(&outer, b"moov")?;
        let children = atoms(moov.payload())?;
        unique(&children, b"mvex")?;
        let mut tracks = Vec::new();
        for trak in children.iter().filter(|atom| &atom.kind == b"trak") {
            if tracks.len() >= 2 {
                return Err("Capture MP4 track count exceeds two".into());
            }
            let boxes = atoms(trak.payload())?;
            if boxes.iter().any(|atom| &atom.kind == b"edts") {
                return Err("Unexpected edit-list rebasing in fragmented MP4".into());
            }
            let tkhd = unique(&boxes, b"tkhd")?.payload();
            let id = u32_at(
                tkhd,
                match tkhd.first() {
                    Some(0) => 12,
                    Some(1) => 20,
                    _ => return Err("Unsupported MP4 track header version".into()),
                },
            )?;
            let mdia = atoms(unique(&boxes, b"mdia")?.payload())?;
            let mdhd = unique(&mdia, b"mdhd")?.payload();
            let scale = u32_at(
                mdhd,
                match mdhd.first() {
                    Some(0) => 12,
                    Some(1) => 20,
                    _ => return Err("Unsupported MP4 media header version".into()),
                },
            )?;
            let hdlr = unique(&mdia, b"hdlr")?.payload();
            let kind = match hdlr.get(8..12) {
                Some(b"soun") => 0,
                Some(b"vide") if self.video => 1,
                _ => return Err("Unexpected capture MP4 track kind".into()),
            };
            if id == 0
                || scale == 0
                || tracks
                    .iter()
                    .any(|track: &Track| track.id == id || track.kind == kind)
            {
                return Err("Invalid or duplicate MP4 track identity/timescale".into());
            }
            tracks.push(Track {
                id,
                scale,
                kind,
                offset: None,
                previous: None,
            });
        }
        let expected_tracks = if self.video { 2 } else { 1 };
        if tracks.len() != expected_tracks || !tracks.iter().any(|track| track.kind == 0) {
            return Err("Capture MP4 initialization omitted an expected track".into());
        }
        // Exact common movie timescale: edit delays are integral in every track's clock.
        let mvhd = unique(&children, b"mvhd")?;
        let source = mvhd.payload();
        let mut scale = u32_at(
            source,
            match source.first() {
                Some(0) => 12,
                Some(1) => 20,
                _ => return Err("Unsupported MP4 movie header version".into()),
            },
        )?;
        if scale == 0 {
            return Err("Zero MP4 movie timescale".into());
        }
        for track in &tracks {
            scale = (scale / gcd(scale, track.scale))
                .checked_mul(track.scale)
                .ok_or("MP4 common movie timescale exceeds 32 bits")?;
        }
        let mut payload = Vec::new();
        for child in children {
            match &child.kind {
                b"mvhd" => payload.extend(timed_header(child, false, Some(scale))?),
                b"trak" => {
                    let mut trak = Vec::new();
                    for entry in atoms(child.payload())? {
                        match &entry.kind {
                            b"tkhd" => trak.extend(timed_header(entry, true, None)?),
                            b"mdia" => {
                                let mut mdia = Vec::new();
                                for field in atoms(entry.payload())? {
                                    if &field.kind == b"mdhd" {
                                        mdia.extend(timed_header(field, false, None)?);
                                    } else {
                                        mdia.extend_from_slice(field.bytes);
                                    }
                                }
                                trak.extend(rebox(entry, &mdia)?);
                            }
                            _ => trak.extend_from_slice(entry.bytes),
                        }
                    }
                    let mut edits = vec![1, 0, 0, 0];
                    edits.extend_from_slice(&2u32.to_be_bytes());
                    for time in [-1i64, 0] {
                        edits.extend_from_slice(&0u64.to_be_bytes());
                        edits.extend_from_slice(&time.to_be_bytes());
                        edits.extend_from_slice(&0x0001_0000u32.to_be_bytes());
                    }
                    trak.extend(new_box(b"edts", &new_box(b"elst", &edits)?)?);
                    payload.extend(rebox(child, &trak)?);
                }
                b"mvex" => {
                    let entries = atoms(child.payload())?;
                    let mut extends = Vec::new();
                    let mut has_mehd = false;
                    for entry in entries {
                        match &entry.kind {
                            b"trex" => extends.extend_from_slice(entry.bytes),
                            b"mehd" if !has_mehd => {
                                has_mehd = true;
                                let field = entry.payload();
                                let value = match field.first() {
                                    Some(0) if field.len() == 8 => u64::from(u32_at(field, 4)?),
                                    Some(1) if field.len() == 12 => u64_at(field, 4)?,
                                    _ => {
                                        return Err("Malformed MP4 fragment duration header".into());
                                    }
                                };
                                if u32_at(field, 0)? & 0x00ff_ffff != 0
                                    || (value != 0
                                        && value
                                            != if field[0] == 0 {
                                                u64::from(u32::MAX)
                                            } else {
                                                u64::MAX
                                            })
                                {
                                    return Err(
                                        "Unexpected pre-finalized MP4 fragment duration".into()
                                    );
                                }
                                extends.extend(new_box(
                                    b"mehd",
                                    &[1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0],
                                )?);
                            }
                            _ => {
                                return Err(
                                    "Unsupported/duplicate MP4 movie extends metadata".into()
                                );
                            }
                        }
                    }
                    payload.extend(rebox(child, &extends)?);
                }
                _ => payload.extend_from_slice(child.bytes),
            }
        }
        let bytes = rebox(moov, &payload)?;
        if bytes.len() > MAX_METADATA {
            return Err("Finalizable MP4 initialization exceeds metadata budget".into());
        }
        self.initialization = Some(Initialization {
            bytes: bytes.clone(),
            offset: self.written,
            scale,
        });
        self.tracks = tracks;
        self.initialized = true;
        Ok(bytes)
    }
    fn offsets(&mut self, starts: [Option<i128>; 2]) -> Result<()> {
        if self.tracks.iter().all(|track| track.offset.is_some()) {
            return Ok(());
        }
        let mut first = Vec::with_capacity(2);
        for track in &self.tracks {
            first.push(
                starts[track.kind]
                    .ok_or("MP4 fragment arrived before encoded running DTS was observed")?,
            );
        }
        // Negative codec pre-roll cannot be represented by unsigned tfdt. One shared shift,
        // never independent per-track rebasing, keeps every audio/video relative offset intact.
        let minimum = first
            .iter()
            .copied()
            .min()
            .ok_or("MP4 has no timing tracks")?;
        let bias = if minimum < 0 {
            minimum.checked_neg().ok_or("MP4 priming shift overflow")?
        } else {
            0
        };
        for (track, start) in self.tracks.iter_mut().zip(first) {
            let nanoseconds = start.checked_add(bias).ok_or("MP4 common clock overflow")?;
            let ticks = u128::try_from(nanoseconds)
                .map_err(|_| "Negative MP4 common clock")?
                .checked_mul(u128::from(track.scale))
                .ok_or("MP4 timescale multiplication overflow")?
                / 1_000_000_000;
            track.offset =
                Some(u64::try_from(ticks).map_err(|_| "MP4 decode time exceeds 64-bit range")?);
        }
        Ok(())
    }
    fn moof(&mut self, bytes: &[u8], starts: [Option<i128>; 2]) -> Result<Vec<u8>> {
        if !self.initialized {
            return Err("MP4 fragment precedes track metadata".into());
        }
        self.offsets(starts)?;
        let outer = atoms(bytes)?;
        let moof = unique(&outer, b"moof")?;
        let children = atoms(moof.payload())?;
        unique(&children, b"mfhd")?;
        // QTMux streamable mode writes one traf/mdat per fragment. Supporting implicit
        // previous-traf bases would require a different relocation contract; fail explicitly.
        let traf = unique(&children, b"traf")?;
        if children
            .iter()
            .any(|atom| !matches!(&atom.kind, b"mfhd" | b"traf"))
        {
            return Err("Unsupported MP4 movie fragment child".into());
        }
        let boxes = atoms(traf.payload())?;
        let tfhd = unique(&boxes, b"tfhd")?.payload();
        let flags = u32_at(tfhd, 0)? & 0x00ff_ffff;
        if tfhd.first() != Some(&0) || flags & !0x02003a != 0 {
            return Err("Unsupported absolute/unknown MP4 track fragment base".into());
        }
        let expected = 8 + [2u32, 8, 16, 32]
            .iter()
            .filter(|flag| flags & **flag != 0)
            .count()
            * 4;
        if tfhd.len() != expected {
            return Err("Malformed MP4 track fragment header".into());
        }
        let mut default_at = 8;
        if flags & 2 != 0 {
            default_at += 4;
        }
        let default_duration = if flags & 8 != 0 {
            let value = u32_at(tfhd, default_at)?;
            default_at += 4;
            value
        } else {
            0
        };
        let default_size = if flags & 16 != 0 {
            u32_at(tfhd, default_at)?
        } else {
            0
        };
        let id = u32_at(tfhd, 4)?;
        let track = self
            .tracks
            .iter_mut()
            .find(|track| track.id == id)
            .ok_or("Unknown MP4 fragment track")?;
        let tfdt = unique(&boxes, b"tfdt")?;
        let time = tfdt.payload();
        if u32_at(time, 0)? & 0x00ff_ffff != 0 {
            return Err("Unsupported MP4 decode-time flags".into());
        }
        let original = match time.first() {
            Some(0) if time.len() == 8 => u64::from(u32_at(time, 4)?),
            Some(1) if time.len() == 12 => u64_at(time, 4)?,
            _ => return Err("Malformed MP4 decode-time version/length".into()),
        };
        if track.previous.is_none() && original > 1 {
            return Err(
                "Unsupported muxer fragment origin; refusing to apply a second clock rebase".into(),
            );
        }
        // tfdt remains in the track's local media clock. Its common-clock delay lives in
        // the leading empty edit, so demuxers do not count that delay as media duration.
        let local = original;
        if track
            .previous
            .is_some_and(|last| local < last.saturating_sub(1))
        {
            return Err("MP4 fragment decode time moved backwards".into());
        }
        let mut time_payload = vec![1, 0, 0, 0];
        time_payload.extend_from_slice(&local.to_be_bytes());
        let time_box = rebox(tfdt, &time_payload)?;
        let growth = time_box
            .len()
            .checked_sub(tfdt.bytes.len())
            .ok_or("Unexpected MP4 time box shrink")?;
        let mut payload = Vec::new();
        let mut runs = 0usize;
        let mut spans = Vec::new();
        let mut duration = 0u64;
        for atom in boxes {
            match &atom.kind {
                b"tfdt" => payload.extend_from_slice(&time_box),
                b"tfhd" => payload.extend_from_slice(atom.bytes),
                b"trun" => {
                    runs += 1;
                    if runs > 8 {
                        return Err("MP4 sample-run count exceeds budget".into());
                    }
                    let mut run = atom.payload().to_vec();
                    let full = u32_at(&run, 0)?;
                    let flags = full & 0x00ff_ffff;
                    if full >> 24 > 1 || flags & !0x000f05 != 0 || flags & 1 == 0 {
                        return Err("Unsupported MP4 sample-run layout".into());
                    }
                    let count = u32_at(&run, 4)? as usize;
                    let fields = [0x100u32, 0x200, 0x400, 0x800]
                        .iter()
                        .filter(|flag| flags & **flag != 0)
                        .count();
                    let size = count
                        .checked_mul(fields * 4)
                        .and_then(|value| {
                            value.checked_add(12 + if flags & 4 != 0 { 4 } else { 0 })
                        })
                        .ok_or("MP4 sample table overflow")?;
                    if count == 0 || count > MAX_SAMPLES || run.len() != size {
                        return Err("Malformed/oversized MP4 sample table".into());
                    }
                    let offset =
                        i32::from_be_bytes(run[8..12].try_into().map_err(|_| "MP4 offset length")?);
                    if offset < 0 || (offset as usize) < bytes.len() + 8 {
                        return Err(
                            "MP4 sample run does not point beyond its fragment header".into()
                        );
                    }
                    let mut sample_at = 12 + if flags & 4 != 0 { 4 } else { 0 };
                    let mut media_size = 0u64;
                    for _ in 0..count {
                        let sample_duration = if flags & 0x100 != 0 {
                            let value = u32_at(&run, sample_at)?;
                            sample_at += 4;
                            value
                        } else {
                            default_duration
                        };
                        if sample_duration == 0 {
                            return Err("MP4 sample has no known positive duration".into());
                        }
                        duration = duration
                            .checked_add(u64::from(sample_duration))
                            .ok_or("MP4 track duration overflow")?;
                        let sample_size = if flags & 0x200 != 0 {
                            let value = u32_at(&run, sample_at)?;
                            sample_at += 4;
                            value
                        } else {
                            default_size
                        };
                        if sample_size == 0 {
                            return Err("MP4 sample has no known nonzero size".into());
                        }
                        media_size = media_size
                            .checked_add(u64::from(sample_size))
                            .ok_or("MP4 media size overflow")?;
                        if flags & 0x400 != 0 {
                            sample_at += 4;
                        }
                        if flags & 0x800 != 0 {
                            if u32_at(&run, sample_at)? != 0 {
                                return Err(
                                    "Unsupported reordered capture MP4 presentation time".into()
                                );
                            }
                            sample_at += 4;
                        }
                    }
                    spans.push((
                        offset as u64,
                        (offset as u64)
                            .checked_add(media_size)
                            .ok_or("MP4 sample range overflow")?,
                    ));
                    let relocated = offset
                        .checked_add(i32::try_from(growth).map_err(|_| "MP4 relocation overflow")?)
                        .ok_or("MP4 sample offset overflow")?;
                    run[8..12].copy_from_slice(&relocated.to_be_bytes());
                    payload.extend_from_slice(&rebox(atom, &run)?);
                }
                _ => return Err("Unsupported auxiliary/indexed MP4 track fragment layout".into()),
            }
        }
        if runs == 0 {
            return Err("MP4 fragment has no sample run".into());
        }
        spans.sort_unstable();
        let media_start = bytes.len() as u64 + 8;
        let mut media_end = media_start;
        for (start, end) in spans {
            if start != media_end {
                return Err("MP4 sample runs overlap or omit media bytes".into());
            }
            media_end = end;
        }
        let media_size = media_end
            .checked_sub(media_start)
            .ok_or("MP4 media range overflow")?;
        if media_size == 0 || media_size > MAX_MEDIA - 8 {
            return Err("MP4 media payload exceeds fragment budget".into());
        }
        track.previous = Some(
            local
                .checked_add(duration)
                .ok_or("MP4 track end time overflow")?,
        );
        self.expected_media = Some(media_size);
        let rebuilt_traf = rebox(traf, &payload)?;
        let mut payload = Vec::new();
        for child in children {
            payload.extend_from_slice(if &child.kind == b"traf" {
                &rebuilt_traf
            } else {
                child.bytes
            });
        }
        rebox(moof, &payload)
    }
    pub fn finalize(&mut self, writer: &mut (impl Write + Seek)) -> Result<()> {
        self.finished()?;
        if self.finalized {
            return Err("MP4 output was already finalized".into());
        }
        let init = self
            .initialization
            .as_mut()
            .ok_or("Missing MP4 initialization")?;
        let outer = atoms(&init.bytes)?;
        let moov = unique(&outer, b"moov")?;
        let children = atoms(moov.payload())?;
        // Build a bounded set of fixed-width patches before mutating bytes or touching File.
        let mut patches = Vec::with_capacity(2 + self.tracks.len() * 4);
        let base = init.bytes.as_ptr() as usize;
        let mut movie_end = 0u64;
        for trak in children.iter().filter(|atom| &atom.kind == b"trak") {
            let boxes = atoms(trak.payload())?;
            let tkhd = unique(&boxes, b"tkhd")?.payload();
            let id = u32_at(tkhd, 20)?;
            let track = self
                .tracks
                .iter()
                .find(|track| track.id == id)
                .ok_or("Unknown final MP4 track")?;
            let factor = u64::from(init.scale / track.scale);
            let delay = track
                .offset
                .ok_or("Missing MP4 edit delay")?
                .checked_mul(factor)
                .ok_or("MP4 edit delay overflow")?;
            let span = track.previous.ok_or("Missing MP4 track duration")?;
            let duration = span
                .checked_mul(factor)
                .ok_or("MP4 edit duration overflow")?;
            let end = delay
                .checked_add(duration)
                .ok_or("MP4 presentation end overflow")?;
            if end > i64::MAX as u64 {
                return Err("MP4 presentation exceeds signed timeline".into());
            }
            movie_end = movie_end.max(end);
            patches.push((tkhd.as_ptr() as usize - base + 28, end));
            let mdia = atoms(unique(&boxes, b"mdia")?.payload())?;
            let mdhd = unique(&mdia, b"mdhd")?.payload();
            patches.push((mdhd.as_ptr() as usize - base + 24, span));
            let edts = atoms(unique(&boxes, b"edts")?.payload())?;
            let edits = unique(&edts, b"elst")?.payload();
            patches.push((edits.as_ptr() as usize - base + 8, delay));
            patches.push((edits.as_ptr() as usize - base + 28, duration));
        }
        let mvhd = unique(&children, b"mvhd")?.payload();
        patches.push((mvhd.as_ptr() as usize - base + 24, movie_end));
        let extends = atoms(unique(&children, b"mvex")?.payload())?;
        if extends.iter().any(|entry| &entry.kind == b"mehd") {
            let mehd = unique(&extends, b"mehd")?.payload();
            patches.push((mehd.as_ptr() as usize - base + 4, movie_end));
        }
        for (at, value) in patches {
            init.bytes
                .get_mut(at..at.checked_add(8).ok_or("MP4 patch overflow")?)
                .ok_or("MP4 patch outside metadata")?
                .copy_from_slice(&value.to_be_bytes());
        }
        if writer
            .stream_position()
            .map_err(|error| format!("Locate capture staging: {error}"))?
            != self.written
        {
            return Err("Capture staging position differs from streamed output length".into());
        }
        writer
            .seek(SeekFrom::Start(init.offset))
            .map_err(|error| format!("Seek capture metadata: {error}"))?;
        writer
            .write_all(&init.bytes)
            .map_err(|error| format!("Finalize capture metadata: {error}"))?;
        writer
            .seek(SeekFrom::Start(self.written))
            .map_err(|error| format!("Restore capture staging: {error}"))?;
        self.finalized = true;
        Ok(())
    }
    pub fn finished(&self) -> Result<()> {
        if !self.header.is_empty()
            || self.pending.is_some()
            || self.remaining != 0
            || self.expected_media.is_some()
        {
            return Err("Recording ended inside a fragmented MP4 box".into());
        }
        if !self.ftyp
            || !self.initialized
            || !self.media
            || self.written < 32
            || self.tracks.iter().any(|track| track.previous.is_none())
        {
            return Err("Recording muxer produced no complete timestamped MP4 tracks".into());
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn atom(kind: &[u8; 4], payload: &[u8]) -> Vec<u8> {
        let mut bytes = ((payload.len() + 8) as u32).to_be_bytes().to_vec();
        bytes.extend_from_slice(kind);
        bytes.extend_from_slice(payload);
        bytes
    }
    fn init(video: bool) -> Vec<u8> {
        let mut mvhd = vec![0; 20];
        mvhd[12..16].copy_from_slice(&3000u32.to_be_bytes());
        let mut moov = atom(b"mvhd", &mvhd);
        moov.extend(atom(b"mvex", &atom(b"mehd", &[0; 8])));
        for (id, scale, kind) in if video {
            vec![(1u32, 48000u32, b"soun"), (2, 3000, b"vide")]
        } else {
            vec![(1, 48000, b"soun")]
        } {
            let mut tkhd = vec![0; 24];
            tkhd[12..16].copy_from_slice(&id.to_be_bytes());
            let mut mdhd = vec![0; 20];
            mdhd[12..16].copy_from_slice(&scale.to_be_bytes());
            let mut hdlr = vec![0; 8];
            hdlr.extend_from_slice(kind);
            let mut mdia = atom(b"mdhd", &mdhd);
            mdia.extend(atom(b"hdlr", &hdlr));
            let mut trak = atom(b"tkhd", &tkhd);
            trak.extend(atom(b"mdia", &mdia));
            moov.extend(atom(b"trak", &trak));
        }
        let mut out = atom(b"ftyp", b"isom\0\0\0\0isom");
        out.extend(atom(b"moov", &moov));
        out
    }
    fn fragment(id: u32, version: u8, base: u64, size: u32) -> Vec<u8> {
        fn make(id: u32, version: u8, base: u64, size: u32, offset: u32) -> Vec<u8> {
            let mut tfhd = vec![0; 4];
            tfhd.extend_from_slice(&id.to_be_bytes());
            let mut tfdt = vec![version, 0, 0, 0];
            if version == 0 {
                tfdt.extend_from_slice(&(base as u32).to_be_bytes());
            } else {
                tfdt.extend_from_slice(&base.to_be_bytes());
            }
            let mut run = 0x301u32.to_be_bytes().to_vec();
            run.extend_from_slice(&1u32.to_be_bytes());
            run.extend_from_slice(&offset.to_be_bytes());
            run.extend_from_slice(&1024u32.to_be_bytes());
            run.extend_from_slice(&size.to_be_bytes());
            let mut traf = atom(b"tfhd", &tfhd);
            traf.extend(atom(b"tfdt", &tfdt));
            traf.extend(atom(b"trun", &run));
            let mut moof = atom(b"mfhd", &[0, 0, 0, 0, 0, 0, 0, 1]);
            moof.extend(atom(b"traf", &traf));
            atom(b"moof", &moof)
        }
        let length = make(id, version, base, size, 0).len();
        make(id, version, base, size, (length + 8) as u32)
    }
    fn stream(video: bool, v1: bool) -> Vec<u8> {
        let mut bytes = init(video);
        if video {
            bytes.extend(fragment(2, u8::from(v1), 1, 3));
            bytes.extend(atom(b"mdat", &[1, 2, 3]));
        }
        bytes.extend(fragment(1, u8::from(v1), 0, 4));
        bytes.extend(atom(b"mdat", &[4, 5, 6, 7]));
        bytes
    }
    fn decode_times(bytes: &[u8]) -> Vec<(u32, u64, i32, usize)> {
        atoms(bytes)
            .unwrap()
            .into_iter()
            .filter(|atom| &atom.kind == b"moof")
            .map(|moof| {
                let boxes = atoms(moof.payload()).unwrap();
                let traf = unique(&boxes, b"traf").unwrap();
                let boxes = atoms(traf.payload()).unwrap();
                let id = u32_at(unique(&boxes, b"tfhd").unwrap().payload(), 4).unwrap();
                let time = unique(&boxes, b"tfdt").unwrap().payload();
                assert_eq!(time[0], 1);
                let base = u64_at(time, 4).unwrap();
                let run = unique(&boxes, b"trun").unwrap().payload();
                let offset = i32::from_be_bytes(run[8..12].try_into().unwrap());
                (id, base, offset, moof.bytes.len())
            })
            .collect()
    }
    #[test]
    fn keeps_local_media_clocks_and_promotes_v0_without_moving_media_addresses() {
        let input = stream(true, false);
        let mut output = Output::new(true);
        let mut bytes = Vec::new();
        output
            .write(&input, &mut bytes, [Some(200_000_000), Some(0)])
            .unwrap();
        output.finished().unwrap();
        let times = decode_times(&bytes);
        assert_eq!(
            times
                .iter()
                .map(|value| (value.0, value.1))
                .collect::<Vec<_>>(),
            [(2, 1), (1, 0)]
        );
        for (_, _, offset, size) in times {
            assert_eq!(offset as usize, size + 8);
        }
        let media: Vec<_> = atoms(&bytes)
            .unwrap()
            .into_iter()
            .filter(|atom| &atom.kind == b"mdat")
            .map(|atom| atom.payload())
            .collect();
        assert_eq!(media, [&[1, 2, 3][..], &[4, 5, 6, 7][..]]);
        assert_eq!(bytes.len(), input.len() + 200); // v1 headers, two reserved edits and tfdt growth.
    }
    #[test]
    fn v1_keeps_fragment_sizes_and_negative_preroll_uses_one_shared_nonnegative_shift() {
        let input = stream(true, true);
        let mut output = Output::new(true);
        let mut bytes = Vec::new();
        output
            .write(&input, &mut bytes, [Some(-20_000_000), Some(0)])
            .unwrap();
        output.finished().unwrap();
        assert_eq!(bytes.len(), input.len() + 192);
        assert_eq!(
            decode_times(&bytes)
                .iter()
                .map(|value| (value.0, value.1))
                .collect::<Vec<_>>(),
            [(2, 1), (1, 0)]
        );
        let (_, _, tracks) = duration_fields(&patched(&mut output, bytes));
        assert_eq!(tracks[0].3, 0); // AAC negative pre-roll receives the shared shift.
        assert_eq!(tracks[1].3, 960); // Video retains the resulting 20ms relative delay.
    }
    fn patched(output: &mut Output, bytes: Vec<u8>) -> Vec<u8> {
        let mut file = std::io::Cursor::new(bytes);
        file.set_position(file.get_ref().len() as u64);
        output.finalize(&mut file).unwrap();
        assert_eq!(file.position(), file.get_ref().len() as u64);
        file.into_inner()
    }
    fn duration_fields(bytes: &[u8]) -> (u32, u64, Vec<(u32, u64, u64, u64, u64)>) {
        let outer = atoms(bytes).unwrap();
        let moov = unique(&outer, b"moov").unwrap();
        let children = atoms(moov.payload()).unwrap();
        let movie = unique(&children, b"mvhd").unwrap().payload();
        assert_eq!(movie[0], 1);
        let extends = atoms(unique(&children, b"mvex").unwrap().payload()).unwrap();
        let mehd = unique(&extends, b"mehd").unwrap().payload();
        assert_eq!(mehd[0], 1);
        assert_eq!(u64_at(mehd, 4).unwrap(), u64_at(movie, 24).unwrap());
        let tracks = children
            .iter()
            .filter(|atom| &atom.kind == b"trak")
            .map(|trak| {
                let boxes = atoms(trak.payload()).unwrap();
                let tkhd = unique(&boxes, b"tkhd").unwrap().payload();
                let mdia = atoms(unique(&boxes, b"mdia").unwrap().payload()).unwrap();
                let mdhd = unique(&mdia, b"mdhd").unwrap().payload();
                let edts = atoms(unique(&boxes, b"edts").unwrap().payload()).unwrap();
                let edit = unique(&edts, b"elst").unwrap().payload();
                assert_eq!(edit.len(), 48);
                assert_eq!(u32_at(edit, 0).unwrap(), 0x01000000);
                assert_eq!(u32_at(edit, 4).unwrap(), 2);
                assert_eq!(u64_at(edit, 16).unwrap(), u64::MAX); // Empty edit.
                assert_eq!(u64_at(edit, 36).unwrap(), 0); // Media starts at local zero.
                assert_eq!(u32_at(edit, 24).unwrap(), 65536);
                assert_eq!(u32_at(edit, 44).unwrap(), 65536);
                (
                    u32_at(tkhd, 20).unwrap(),
                    u64_at(tkhd, 28).unwrap(),
                    u64_at(mdhd, 24).unwrap(),
                    u64_at(edit, 8).unwrap(),
                    u64_at(edit, 28).unwrap(),
                )
            })
            .collect();
        (
            u32_at(movie, 20).unwrap(),
            u64_at(movie, 24).unwrap(),
            tracks,
        )
    }
    fn duration_fragment(id: u32, base: u64, duration: u32, size: u32) -> Vec<u8> {
        let mut bytes = fragment(id, 1, base, size);
        let outer = atoms(&bytes).unwrap();
        let children = atoms(outer[0].payload()).unwrap();
        let boxes = atoms(unique(&children, b"traf").unwrap().payload()).unwrap();
        let run = unique(&boxes, b"trun").unwrap().payload();
        let at = run.as_ptr() as usize - bytes.as_ptr() as usize + 12;
        bytes[at..at + 4].copy_from_slice(&duration.to_be_bytes());
        bytes
    }
    #[test]
    fn skew_r5_endpoints_finalize_as_media_spans_plus_separate_presentation_delays() {
        // Exact r5 observed endpoints: audio 9638..39462/48000, video 17..1817/3000.
        // QTMux may retain one local tick in video tfdt; preserve it deliberately.
        let mut input = init(true);
        input.extend(duration_fragment(2, 1, 1800, 3));
        input.extend(atom(b"mdat", &[1, 2, 3]));
        input.extend(duration_fragment(1, 0, 29824, 4));
        input.extend(atom(b"mdat", &[4, 5, 6, 7]));
        let mut output = Output::new(true);
        let mut bytes = Vec::new();
        output
            .write(&input, &mut bytes, [Some(200_791_667), Some(5_333_334)])
            .unwrap();
        let before = bytes.clone();
        let bytes = patched(&mut output, bytes);
        let (scale, movie, tracks) = duration_fields(&bytes);
        assert_eq!(scale, 48000);
        assert_eq!(movie, 39462); // .822125 s endpoint, never 49100 ticks (delay twice).
        assert_eq!(
            tracks,
            [(1, 39462, 29824, 9638, 29824), (2, 29072, 1801, 256, 28816)]
        );
        // Presentation addresses and payload are unchanged by seek finalization.
        for (old, new) in atoms(&before).unwrap().iter().zip(atoms(&bytes).unwrap()) {
            if &old.kind != b"moov" {
                assert_eq!(old.bytes, new.bytes);
            }
        }
        assert_eq!(
            decode_times(&bytes)
                .iter()
                .map(|value| (value.0, value.1))
                .collect::<Vec<_>>(),
            [(2, 1), (1, 0)]
        );
        // Empty edit + local DTS retains the exact observed start/last packet endpoints.
        assert_eq!(tracks[0].3 + 0, 9638);
        assert_eq!(tracks[0].3 + tracks[0].2, 39462);
        assert_eq!(tracks[1].3 / 16 + 1, 17);
        assert_eq!(tracks[1].3 / 16 + tracks[1].2, 1817);
        assert!(output.write(&[1], &mut Vec::new(), [None, None]).is_err());
    }
    #[test]
    fn finalization_preserves_large_delays_with_split_metadata() {
        let input = stream(false, false);
        let mut output = Output::new(false);
        let mut bytes = Vec::new();
        for chunk in input.chunks(3) {
            output
                .write(chunk, &mut bytes, [Some(100_000_000_000_000), None])
                .unwrap();
        }
        let bytes = patched(&mut output, bytes);
        let (_, movie, tracks) = duration_fields(&bytes);
        assert_eq!(tracks, [(1, 4_800_001_024, 1024, 4_800_000_000, 1024)]);
        assert_eq!(movie, 4_800_001_024);
        let mut wrong_position = std::io::Cursor::new(Vec::new());
        assert!(output.finalize(&mut wrong_position).is_err());
    }
    #[test]
    fn invalid_timed_headers_and_failed_finalization_never_appear_complete() {
        let input = stream(false, false);
        let mut output = Output::new(false);
        let mut bytes = Vec::new();
        output.write(&input, &mut bytes, [Some(0), None]).unwrap();
        let mut wrong_position = std::io::Cursor::new(bytes.clone());
        assert!(output.finalize(&mut wrong_position).is_err());
        assert!(!output.finalized);
        let mut file = std::io::Cursor::new(bytes);
        file.set_position(file.get_ref().len() as u64);
        output.finalize(&mut file).unwrap();
        assert!(output.finalize(&mut file).is_err());
        for payload in [vec![0; 16], vec![2; 32], {
            let mut value = vec![0; 20];
            value[16..20].copy_from_slice(&1u32.to_be_bytes());
            value
        }] {
            let bytes = atom(b"mvhd", &payload);
            assert!(timed_header(atoms(&bytes).unwrap()[0], false, Some(48000)).is_err());
        }
        let mut output = Output::new(false);
        let mut bytes = Vec::new();
        output
            .write(&input[..input.len() - 1], &mut bytes, [Some(0), None])
            .unwrap();
        let mut file = std::io::Cursor::new(bytes);
        file.set_position(file.get_ref().len() as u64);
        assert!(output.finalize(&mut file).is_err());
    }
    #[test]
    fn metadata_seek_write_failures_and_common_timescale_overflow_are_errors() {
        struct Broken {
            position: u64,
            fail_seek: bool,
        }
        impl Write for Broken {
            fn write(&mut self, _: &[u8]) -> std::io::Result<usize> {
                Err(std::io::Error::other(
                    "injected staging metadata write failure",
                ))
            }
            fn flush(&mut self) -> std::io::Result<()> {
                Ok(())
            }
        }
        impl Seek for Broken {
            fn seek(&mut self, position: SeekFrom) -> std::io::Result<u64> {
                match position {
                    SeekFrom::Current(0) => Ok(self.position),
                    SeekFrom::Start(value) if !self.fail_seek => {
                        self.position = value;
                        Ok(value)
                    }
                    _ => Err(std::io::Error::other("injected staging seek failure")),
                }
            }
        }
        for fail_seek in [false, true] {
            let mut output = Output::new(false);
            let mut bytes = Vec::new();
            output
                .write(&stream(false, false), &mut bytes, [Some(0), None])
                .unwrap();
            let mut file = Broken {
                position: bytes.len() as u64,
                fail_seek,
            };
            assert!(output.finalize(&mut file).is_err());
            assert!(!output.finalized);
        }
        let mut bytes = init(false);
        let outer = atoms(&bytes).unwrap();
        let children = atoms(unique(&outer, b"moov").unwrap().payload()).unwrap();
        let movie = unique(&children, b"mvhd").unwrap().payload();
        let at = movie.as_ptr() as usize - bytes.as_ptr() as usize + 12;
        bytes[at..at + 4].copy_from_slice(&u32::MAX.to_be_bytes());
        assert!(
            Output::new(false)
                .write(&bytes, &mut Vec::new(), [Some(0), None])
                .is_err()
        );
        let mut output = Output::new(false);
        let mut bytes = Vec::new();
        output
            .write(
                &stream(false, false),
                &mut bytes,
                [Some(i64::MAX as i128 * 1_000_000_000 / 48000), None],
            )
            .unwrap();
        let mut file = std::io::Cursor::new(bytes);
        file.set_position(file.get_ref().len() as u64);
        assert!(output.finalize(&mut file).is_err());
        assert!(!output.finalized);
    }
    #[test]
    fn arbitrary_split_chunks_produce_identical_bytes() {
        let input = stream(true, false);
        let starts = [Some(200_000_000), Some(500_000)];
        let mut whole = Vec::new();
        let mut output = Output::new(true);
        output.write(&input, &mut whole, starts).unwrap();
        output.finished().unwrap();
        for size in [1, 2, 3, 7, 8, 13, 16, 31, 64, 127] {
            let mut output = Output::new(true);
            let mut split = Vec::new();
            for chunk in input.chunks(size) {
                output.write(chunk, &mut split, starts).unwrap();
            }
            output.finished().unwrap();
            assert_eq!(split, whole, "chunk size {size}");
        }
    }
    #[test]
    fn media_payload_is_streamed_without_retention() {
        let mut output = Output::new(false);
        let mut bytes = Vec::new();
        let starts = [Some(0), None];
        output.write(&init(false), &mut bytes, starts).unwrap();
        output
            .write(&fragment(1, 0, 0, 1024 * 1024), &mut bytes, starts)
            .unwrap();
        let mut header = ((1024 * 1024 + 8) as u32).to_be_bytes().to_vec();
        header.extend_from_slice(b"mdat");
        output.write(&header, &mut bytes, starts).unwrap();
        for _ in 0..128 {
            output.write(&[7; 8192], &mut bytes, starts).unwrap();
            assert!(output.pending.is_none());
            assert!(output.header.is_empty());
        }
        output.finished().unwrap();
    }
    #[test]
    fn malformed_truncated_indexed_unknown_and_overflowing_inputs_fail() {
        for input in [
            vec![0; 8],
            ((MAX_METADATA + 1) as u32)
                .to_be_bytes()
                .into_iter()
                .chain(*b"moov")
                .collect(),
            atom(b"sidx", &[0; 16]),
            atom(b"mdat", &[1]),
        ] {
            assert!(
                Output::new(false)
                    .write(&input, &mut Vec::new(), [Some(0), None])
                    .is_err()
            );
        }
        let input = stream(false, false);
        for end in [1, 7, 9, input.len() - 1] {
            let mut output = Output::new(false);
            output
                .write(&input[..end], &mut Vec::new(), [Some(0), None])
                .unwrap();
            assert!(output.finished().is_err());
        }
        for starts in [
            [Some(i128::MAX), None],
            [Some(i128::MIN), None],
            [None, None],
        ] {
            assert!(
                Output::new(false)
                    .write(&input, &mut Vec::new(), starts)
                    .is_err()
            );
        }
        let mut output = Output::new(false);
        let mut sink = Vec::new();
        output
            .write(&init(false), &mut sink, [Some(0), None])
            .unwrap();
        assert!(
            output
                .write(&fragment(2, 0, 0, 4), &mut sink, [Some(0), None])
                .is_err()
        );
    }
    #[test]
    fn invalid_sample_offsets_sizes_versions_and_absolute_bases_fail() {
        for kind in 0..6 {
            let mut bad = fragment(1, 0, 0, 4);
            let moof = atoms(&bad).unwrap();
            let children = atoms(moof[0].payload()).unwrap();
            let traf = unique(&children, b"traf").unwrap();
            let boxes = atoms(traf.payload()).unwrap();
            let (atom, offset, replacement): (Atom<'_>, usize, &[u8]) = match kind {
                0 => (unique(&boxes, b"tfhd").unwrap(), 3, &[1]),
                1 => (unique(&boxes, b"tfdt").unwrap(), 0, &[2]),
                2 => (unique(&boxes, b"trun").unwrap(), 8, &[255, 255, 255, 255]),
                3 => (unique(&boxes, b"trun").unwrap(), 4, &[255, 255, 255, 255]),
                4 => (unique(&boxes, b"trun").unwrap(), 16, &[0, 0, 0, 0]),
                _ => (unique(&boxes, b"trun").unwrap(), 12, &[0, 0, 0, 0]),
            };
            let position = atom.payload().as_ptr() as usize - bad.as_ptr() as usize + offset;
            bad[position..position + replacement.len()].copy_from_slice(replacement);
            let mut output = Output::new(false);
            let mut bytes = Vec::new();
            output
                .write(&init(false), &mut bytes, [Some(0), None])
                .unwrap();
            assert!(
                output.write(&bad, &mut bytes, [Some(0), None]).is_err(),
                "malformed case {kind}"
            );
        }
        let mut output = Output::new(false);
        let mut bytes = Vec::new();
        output
            .write(&init(false), &mut bytes, [Some(0), None])
            .unwrap();
        output
            .write(&fragment(1, 0, 0, 4), &mut bytes, [Some(0), None])
            .unwrap();
        assert!(
            output
                .write(&atom(b"mdat", &[1, 2, 3]), &mut bytes, [Some(0), None])
                .is_err()
        );
    }
    #[test]
    fn large_offsets_stay_64_bit_and_fragment_origins_cannot_be_applied_twice() {
        let mut output = Output::new(false);
        let mut bytes = Vec::new();
        let starts = [Some(100_000_000_000_000i128), None];
        output
            .write(&stream(false, false), &mut bytes, starts)
            .unwrap();
        output.finished().unwrap();
        assert_eq!(decode_times(&bytes)[0].1, 0);
        assert_eq!(output.tracks[0].offset, Some(4_800_000_000));
        let mut output = Output::new(false);
        output
            .write(&init(false), &mut Vec::new(), [Some(0), None])
            .unwrap();
        assert!(
            output
                .write(
                    &fragment(1, 1, 9600, 4),
                    &mut Vec::new(),
                    [Some(200_000_000), None]
                )
                .is_err()
        );
    }
    #[test]
    fn duplicate_boxes_count_budget_and_extended_split_headers_are_checked() {
        let mut too_many = Vec::new();
        for _ in 0..=MAX_BOXES {
            too_many.extend(atom(b"free", &[]));
        }
        assert!(atoms(&too_many).is_err());
        assert!(
            unique(
                &atoms(&[atom(b"tfdt", &[0; 8]), atom(b"tfdt", &[0; 8])].concat()).unwrap(),
                b"tfdt"
            )
            .is_err()
        );
        let original = init(false);
        let init_boxes = atoms(&original).unwrap();
        let moov = unique(&init_boxes, b"moov").unwrap();
        let mut extended = 1u32.to_be_bytes().to_vec();
        extended.extend_from_slice(b"moov");
        extended.extend_from_slice(&((moov.payload().len() + 16) as u64).to_be_bytes());
        extended.extend_from_slice(moov.payload());
        let mut input = unique(&init_boxes, b"ftyp").unwrap().bytes.to_vec();
        input.extend(extended);
        input.extend(fragment(1, 0, 0, 4));
        input.extend(atom(b"mdat", &[1, 2, 3, 4]));
        let mut output = Output::new(false);
        let mut bytes = Vec::new();
        for chunk in input.chunks(3) {
            output.write(chunk, &mut bytes, [Some(0), None]).unwrap();
        }
        output.finished().unwrap();
    }
}
