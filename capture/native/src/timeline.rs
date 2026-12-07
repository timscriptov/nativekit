use crate::Result;
use std::collections::VecDeque;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct MappedTime {
    pub us: i64,
    pub segment: u64,
}

pub struct AudioSpan {
    pub offset: usize,
    pub frames: usize,
    pub time: Option<MappedTime>,
}

/// One monotonic clock for both tracks. Reclaimed pauses keep their duration and segment identity.
pub struct Timeline {
    origin: i64,
    floor: i64,
    removed: i64,
    segment: u64,
    pauses: VecDeque<(i64, i64)>,
    open: Option<i64>,
    last_change: i64,
}
impl Timeline {
    pub fn new(origin: i64) -> Self {
        Self {
            origin,
            floor: origin,
            removed: 0,
            segment: 0,
            pauses: VecDeque::new(),
            open: None,
            last_change: origin,
        }
    }
    pub fn paused(&self) -> bool {
        self.open.is_some()
    }
    pub fn set_paused(&mut self, now: i64, paused: bool) -> Result<()> {
        if self.paused() == paused {
            return Ok(());
        }
        if now < self.last_change {
            return Err("Recording clock moved backwards".into());
        }
        if paused {
            if self.pauses.len() >= 1024 {
                return Err("Recording timestamp queue stalled".into());
            }
            self.open = Some(now);
        } else {
            let start = self.open.take().ok_or("Recording is not paused")?;
            self.pauses.push_back((start, now));
        }
        self.last_change = now;
        Ok(())
    }
    pub fn map(&self, raw: i64) -> Result<Option<MappedTime>> {
        if raw < self.origin {
            return Ok(None);
        }
        if raw < self.floor {
            return Err("Encoder returned an expired timestamp".into());
        }
        let mut removed = self.removed;
        let mut segment = self.segment;
        for &(start, end) in &self.pauses {
            if raw < start {
                break;
            }
            if raw < end {
                return Ok(None);
            }
            removed = removed
                .checked_add(end - start)
                .ok_or("Recording clock overflow")?;
            segment = segment
                .checked_add(1)
                .ok_or("Recording segments exhausted")?;
        }
        if self.open.is_some_and(|start| raw >= start) {
            return Ok(None);
        }
        Ok(Some(MappedTime {
            us: raw - self.origin - removed,
            segment,
        }))
    }

    /// Locate a contiguous active PCM span before reserving an encoder input buffer.
    pub fn audio_span(
        &self,
        start: i64,
        offset: usize,
        length: usize,
        rate: u32,
        maximum: usize,
    ) -> Result<AudioSpan> {
        if offset > length || maximum == 0 || rate == 0 {
            return Err("Invalid PCM span".into());
        }
        let mut first = offset;
        while first < length {
            if let Some(time) = self.map(sample_time(start, first as u64, rate)?)? {
                let mut count = 1;
                while count < maximum.min(length - first) {
                    if self
                        .map(sample_time(start, (first + count) as u64, rate)?)?
                        .is_none_or(|next| next.segment != time.segment)
                    {
                        break;
                    }
                    count += 1;
                }
                return Ok(AudioSpan {
                    offset: first,
                    frames: count,
                    time: Some(time),
                });
            }
            first += 1;
        }
        Ok(AudioSpan {
            offset: length,
            frames: 0,
            time: None,
        })
    }
    /// Both consumers must have passed this raw timestamp; late packets are rejected after reclaim.
    pub fn reclaim(&mut self, before: i64) -> Result<()> {
        while self.pauses.front().is_some_and(|&(_, end)| end <= before) {
            let (start, end) = self.pauses.pop_front().unwrap();
            self.removed = self
                .removed
                .checked_add(end - start)
                .ok_or("Recording clock overflow")?;
            self.segment = self
                .segment
                .checked_add(1)
                .ok_or("Recording segments exhausted")?;
            self.floor = end;
        }
        Ok(())
    }
}

/// Dropping frames during pause breaks a GOP. Each resumed segment starts at an IDR/keyframe.
#[derive(Default)]
pub struct VideoGate {
    last_raw: Option<i64>,
    last_written: Option<MappedTime>,
}
impl VideoGate {
    pub fn last_raw(&self) -> Option<i64> {
        self.last_raw
    }
    pub fn map(&mut self, timeline: &Timeline, raw: i64, keyframe: bool) -> Result<Option<i64>> {
        if self.last_raw.is_some_and(|last| raw < last) {
            return Err("Video encoder reordered timestamps".into());
        }
        self.last_raw = Some(raw);
        let Some(time) = timeline.map(raw)? else {
            return Ok(None);
        };
        if self
            .last_written
            .is_none_or(|last| last.segment != time.segment)
            && !keyframe
        {
            return Ok(None);
        }
        if self.last_written.is_some_and(|last| time.us <= last.us) {
            return Ok(None);
        }
        self.last_written = Some(time);
        Ok(Some(time.us))
    }
}

pub fn sample_time(start: i64, frames: u64, rate: u32) -> Result<i64> {
    if rate == 0 {
        return Err("Invalid microphone clock rate".into());
    }
    i64::try_from(i128::from(start) + i128::from(frames) * 1_000_000 / i128::from(rate))
        .map_err(|_| "Microphone clock overflow".into())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pcm_crossing_a_pause_is_trimmed_at_sample_boundaries_and_keeps_av_offsets() {
        let mut t = Timeline::new(0);
        t.set_paused(30_000, true).unwrap();
        t.set_paused(100_000, false).unwrap();
        let a = t.audio_span(0, 0, 200, 1000, 4096).unwrap();
        assert_eq!((a.offset, a.frames, a.time.unwrap().us), (0, 30, 0));
        let b = t.audio_span(0, 30, 200, 1000, 4096).unwrap();
        assert_eq!((b.offset, b.frames, b.time.unwrap().us), (100, 100, 30_000));
        assert_eq!(b.time.unwrap().segment, 1);
        let limited = t.audio_span(0, 30, 200, 1000, 16).unwrap();
        assert_eq!((limited.offset, limited.frames), (100, 16));
        assert!(t.audio_span(0, 201, 200, 1000, 1).is_err());
    }

    #[test]
    fn pcm_preroll_and_an_open_pause_never_reach_the_encoder() {
        let mut t = Timeline::new(20_000);
        let pre = t.audio_span(0, 0, 50, 1000, 4096).unwrap();
        assert_eq!((pre.offset, pre.frames, pre.time.unwrap().us), (20, 30, 0));
        t.set_paused(40_000, true).unwrap();
        let paused = t.audio_span(0, 40, 50, 1000, 4096).unwrap();
        assert_eq!((paused.offset, paused.frames), (50, 0));
        assert!(paused.time.is_none());
    }
    #[test]
    fn tracks_keep_their_start_delay_and_remove_exactly_the_same_pauses() {
        let mut t = Timeline::new(1_000_000);
        assert_eq!(t.map(1_050_000).unwrap().unwrap().us, 50_000);
        assert_eq!(t.map(1_180_000).unwrap().unwrap().us, 180_000);
        t.set_paused(1_200_000, true).unwrap();
        assert_eq!(t.map(1_210_000).unwrap(), None);
        t.set_paused(2_000_000, false).unwrap();
        assert_eq!(t.map(1_199_999).unwrap().unwrap().segment, 0);
        assert_eq!(
            t.map(2_030_000).unwrap(),
            Some(MappedTime {
                us: 230_000,
                segment: 1
            })
        );
        let before = t.map(2_040_000).unwrap();
        t.reclaim(2_000_000).unwrap();
        assert_eq!(t.map(2_040_000).unwrap(), before);
        assert!(t.map(1_199_999).is_err());
        assert_eq!(t.map(999_999).unwrap(), None);
    }
    #[test]
    fn resumed_video_waits_for_its_own_segment_keyframe_and_rejects_reordering() {
        let mut t = Timeline::new(0);
        let mut g = VideoGate::default();
        assert_eq!(g.map(&t, 0, false).unwrap(), None);
        assert_eq!(g.map(&t, 10, true).unwrap(), Some(10));
        t.set_paused(30, true).unwrap();
        t.set_paused(100, false).unwrap();
        assert_eq!(g.map(&t, 20, true).unwrap(), Some(20)); // delayed keyframe from the old GOP
        assert_eq!(g.map(&t, 40, true).unwrap(), None);
        assert_eq!(g.map(&t, 110, false).unwrap(), None);
        assert_eq!(g.map(&t, 120, true).unwrap(), Some(50));
        assert_eq!(g.map(&t, 130, false).unwrap(), Some(60));
        assert!(g.map(&t, 125, false).is_err());
    }
    #[test]
    fn long_running_reclaimed_timeline_stays_bounded_without_losing_segment_ids() {
        let mut t = Timeline::new(0);
        for i in 0..100_000i64 {
            t.set_paused(i * 100 + 10, true).unwrap();
            t.set_paused(i * 100 + 50, false).unwrap();
            t.reclaim(i * 100 + 50).unwrap();
            assert!(t.pauses.is_empty());
            let stamp = t.map(i * 100 + 60).unwrap().unwrap();
            assert_eq!(stamp.segment, i as u64 + 1);
            assert_eq!(stamp.us, i * 60 + 20);
        }
        assert_eq!(sample_time(5_000_000, 48_000, 48_000).unwrap(), 6_000_000);
        assert!(sample_time(i64::MAX, u64::MAX, 1).is_err());
    }
}
