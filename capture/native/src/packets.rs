use crate::Result;
use std::collections::VecDeque;

#[derive(Clone, Copy, Debug)]
pub enum Track {
    Audio = 0,
    Video = 1,
}
pub struct Packet {
    pub track: Track,
    pub pts: i64,
    pub flags: u32,
    pub data: Vec<u8>,
}

/// Release codec buffers immediately while waiting for the second output format.
#[derive(Default)]
pub struct PendingPackets {
    queue: VecDeque<Packet>,
    bytes: usize,
}
impl PendingPackets {
    pub fn push(&mut self, track: Track, pts: i64, flags: u32, data: &[u8]) -> Result<()> {
        if self.queue.len() >= 240 || data.len() > 8 * 1024 * 1024 - self.bytes {
            return Err("MP4 track initialization stalled".into());
        }
        self.bytes += data.len();
        self.queue.push_back(Packet {
            track,
            pts,
            flags,
            data: data.to_vec(),
        });
        Ok(())
    }
    pub fn pop(&mut self) -> Option<Packet> {
        let packet = self.queue.pop_front()?;
        self.bytes -= packet.data.len();
        Some(packet)
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn pending_tracks_own_their_bytes_and_enforce_both_memory_and_packet_budgets() {
        let mut pending = PendingPackets::default();
        let mut source = vec![7u8; 32];
        pending.push(Track::Video, 42, 1, &source).unwrap();
        source.fill(0);
        let p = pending.pop().unwrap();
        assert_eq!(p.data, vec![7u8; 32]);
        assert_eq!(p.pts, 42);
        assert_eq!(p.flags, 1);
        assert!(matches!(p.track, Track::Video));
        for _ in 0..240 {
            pending.push(Track::Audio, 0, 0, &[1]).unwrap();
        }
        assert!(pending.push(Track::Video, 1, 1, &[2]).is_err());
        while pending.pop().is_some() {}
        assert_eq!(pending.bytes, 0);
        pending
            .push(Track::Video, 0, 1, &vec![0; 8 * 1024 * 1024])
            .unwrap();
        assert!(pending.push(Track::Audio, 0, 0, &[1]).is_err());
        pending.pop();
        pending.push(Track::Audio, 1, 0, &[3]).unwrap();
        assert_eq!(pending.bytes, 1);
    }
}
