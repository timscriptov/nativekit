/** Bounded waveform storage; older buckets merge while preserving peaks. */
#[derive(Default)]
pub struct Levels {
    pub values: Vec<i32>,
    bucket: usize,
    count: usize,
    peak: i32,
}
impl Levels {
    pub fn peak(&self) -> i32 {
        self.peak
    }
    pub fn push(&mut self, pcm: &[i16], rate: usize) -> i32 {
        if self.bucket == 0 {
            self.bucket = (rate / 10).max(1);
        }
        let mut current = 0;
        for sample in pcm {
            let peak = (i32::from(*sample).unsigned_abs() * 255 / 32768).min(255) as i32;
            self.peak = self.peak.max(peak);
            current = current.max(peak);
            self.count += 1;
            if self.count >= self.bucket {
                self.values.push(self.peak);
                self.count = 0;
                self.peak = 0;
                if self.values.len() >= 2048 {
                    self.values = self
                        .values
                        .chunks(2)
                        .map(|p| *p.iter().max().unwrap())
                        .collect();
                    self.bucket = self.bucket.saturating_mul(2);
                }
            }
        }
        current
    }
    pub fn snapshot(&self) -> Vec<i32> {
        let mut out = self.values.clone();
        if self.count > 0 {
            out.push(self.peak);
        }
        out
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn waveform_is_bounded_and_keeps_extreme_samples() {
        let mut levels = Levels::default();
        assert_eq!(levels.push(&[i16::MIN], 48000), 255);
        for _ in 0..5000 {
            levels.push(&[i16::MAX; 4800], 48000);
        }
        assert!(levels.values.len() <= 2048);
        assert_eq!(levels.snapshot().into_iter().max(), Some(255));
    }
}
