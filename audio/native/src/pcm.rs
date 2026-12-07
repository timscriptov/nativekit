use cpal::Sample;
use std::sync::atomic::{AtomicBool, AtomicU8, AtomicU32, AtomicU64, AtomicUsize, Ordering};
use std::time::Instant;

pub const MAX_CHANNELS: usize = 8;

#[derive(Clone, Copy, Debug)]
pub struct OutputFrame(pub [f32; MAX_CHANNELS]);

#[derive(Clone, Copy, Debug)]
pub struct InputFrame {
    pub samples: [f32; MAX_CHANNELS],
    pub position: u64,
    pub timestamp_ns: u64,
}

/// Device callbacks may arrive in bursts, and latency estimates may step backward.
/// Keep timestamps ordered for complete buffers, not only their first sample.
#[derive(Default)]
pub struct CaptureTimeline {
    next_ns: u64,
    remainder: u64,
}
impl CaptureTimeline {
    pub fn start(&mut self, estimated_ns: u64, frames: usize, rate: u32) -> u64 {
        if estimated_ns > self.next_ns {
            self.next_ns = estimated_ns;
            self.remainder = 0;
        }
        let start = self.next_ns;
        let duration = (frames as u64)
            .saturating_mul(1_000_000_000)
            .saturating_add(self.remainder);
        self.next_ns = start.saturating_add(duration / u64::from(rate));
        self.remainder = duration % u64::from(rate);
        start
    }
}

pub struct Stats {
    pub origin: Instant,
    pub submitted: AtomicU64,
    pub processed: AtomicU64,
    pub device_frames: AtomicU64,
    pub lost: AtomicU64,
    pub xruns: AtomicU64,
    pub latency_ns: AtomicU64,
    pub failure: AtomicU32,
    pub failure_claimed: AtomicBool,
    pub failure_message: [AtomicU8; 512],
    pub failure_length: AtomicUsize,
    pub version: AtomicU64,
}

impl Stats {
    pub fn new(origin: Instant) -> Self {
        Self {
            origin,
            submitted: AtomicU64::new(0),
            processed: AtomicU64::new(0),
            device_frames: AtomicU64::new(0),
            lost: AtomicU64::new(0),
            xruns: AtomicU64::new(0),
            latency_ns: AtomicU64::new(0),
            failure: AtomicU32::new(0),
            failure_claimed: AtomicBool::new(false),
            failure_message: std::array::from_fn(|_| AtomicU8::new(0)),
            failure_length: AtomicUsize::new(0),
            version: AtomicU64::new(0),
        }
    }
    pub fn changed(&self) {
        self.version.fetch_add(1, Ordering::Release);
    }
    pub fn now_ns(&self) -> u64 {
        nanos(self.origin.elapsed())
    }
}

pub fn nanos(duration: std::time::Duration) -> u64 {
    duration.as_nanos().min(u64::MAX as u128) as u64
}

pub fn normalized(sample: f32) -> f32 {
    if sample.is_finite() {
        sample.clamp(-1.0, 1.0)
    } else {
        0.0
    }
}

/// No allocation, locks, managed-runtime calls or application callbacks on this path.
pub fn render<T: cpal::SizedSample + cpal::FromSample<f32>>(
    consumer: &mut rtrb::Consumer<OutputFrame>,
    output: &mut [T],
    channels: usize,
    stats: &Stats,
) {
    output.fill(T::EQUILIBRIUM);
    let mut consumed = 0u64;
    let mut silence = 0u64;
    for frame in output.chunks_exact_mut(channels) {
        if stats.failure.load(Ordering::Relaxed) != 0 {
            break;
        }
        if let Ok(source) = consumer.pop() {
            for (index, sample) in frame.iter_mut().enumerate() {
                *sample = T::from_sample(normalized(source.0[index]));
            }
            consumed += 1;
        } else {
            silence += 1;
        }
    }
    stats.processed.fetch_add(consumed, Ordering::Release);
    stats
        .device_frames
        .fetch_add((output.len() / channels) as u64, Ordering::Relaxed);
    stats.lost.fetch_add(silence, Ordering::Relaxed);
    stats.changed();
}

pub fn capture<T: cpal::SizedSample>(
    producer: &mut rtrb::Producer<InputFrame>,
    input: &[T],
    channels: usize,
    rate: u32,
    start_ns: u64,
    stats: &Stats,
) where
    f32: cpal::FromSample<T>,
{
    let first = stats.device_frames.load(Ordering::Relaxed);
    let mut accepted = 0u64;
    let mut dropped = 0u64;
    for (index, samples) in input.chunks_exact(channels).enumerate() {
        if stats.failure.load(Ordering::Relaxed) != 0 {
            break;
        }
        let mut frame = InputFrame {
            samples: [0.0; MAX_CHANNELS],
            position: first.saturating_add(index as u64),
            timestamp_ns: start_ns
                .saturating_add((index as u64).saturating_mul(1_000_000_000) / u64::from(rate)),
        };
        for (index, sample) in samples.iter().enumerate() {
            frame.samples[index] = normalized(f32::from_sample(*sample));
        }
        if producer.push(frame).is_ok() {
            accepted += 1;
        } else {
            dropped += 1;
        }
    }
    stats.submitted.fetch_add(accepted, Ordering::Release);
    stats
        .device_frames
        .fetch_add((input.len() / channels) as u64, Ordering::Relaxed);
    stats.lost.fetch_add(dropped, Ordering::Relaxed);
    stats.changed();
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn realtime_pcm_paths_do_not_allocate_or_free_memory() {
        let (mut output, mut output_callback) = rtrb::RingBuffer::new(128);
        let (mut input_callback, mut input) = rtrb::RingBuffer::new(128);
        let stats = Stats::new(Instant::now());
        let samples = [0.25f32; 256];
        let mut rendered = [0i16; 256];
        let mut timeline = CaptureTimeline::default();
        let allocations = crate::allocation_probe::calls(|| {
            for _ in 0..1024 {
                for _ in 0..128 {
                    let _ = output.push(OutputFrame([0.25; MAX_CHANNELS]));
                }
                render(&mut output_callback, &mut rendered, 2, &stats);
                let stamp = timeline.start(0, 128, 48000);
                capture(&mut input_callback, &samples, 2, 48000, stamp, &stats);
                while input.pop().is_ok() {}
            }
        });
        assert_eq!(
            allocations, 0,
            "PCM callbacks allocated, resized or freed storage"
        );
        assert_eq!(stats.processed.load(Ordering::Acquire), 128 * 1024);
    }

    #[test]
    fn capture_clock_orders_burst_buffers_without_accumulating_rounding_drift() {
        let mut clock = CaptureTimeline::default();
        assert_eq!(clock.start(100_000, 480, 48000), 100_000);
        assert_eq!(clock.start(90_000, 480, 48000), 10_100_000);
        assert_eq!(clock.start(100_000_000, 1, 48000), 100_000_000);
        for _ in 1..48000 {
            clock.start(0, 1, 48000);
        }
        assert_eq!(clock.start(0, 1, 48000), 1_100_000_000);
    }

    #[test]
    fn output_is_frame_aligned_sanitizes_and_fills_underruns() {
        let (mut producer, mut consumer) = rtrb::RingBuffer::new(2);
        producer
            .push(OutputFrame([2.0, f32::NAN, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]))
            .unwrap();
        producer
            .push(OutputFrame([-1.0, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]))
            .unwrap();
        let stats = Stats::new(Instant::now());
        let mut output = [99i16; 8];
        render(&mut consumer, &mut output, 2, &stats);
        assert_eq!(output, [32767, 0, -32768, 16384, 0, 0, 0, 0]);
        assert_eq!(stats.processed.load(Ordering::Acquire), 2);
        assert_eq!(stats.lost.load(Ordering::Relaxed), 2);
    }

    #[test]
    fn input_keeps_positions_and_timestamps_across_dropped_frames() {
        let (mut producer, mut consumer) = rtrb::RingBuffer::new(2);
        let stats = Stats::new(Instant::now());
        capture(
            &mut producer,
            &[100i16, -100, 200, -200, 300, -300],
            2,
            48000,
            1_000_000,
            &stats,
        );
        let a = consumer.pop().unwrap();
        let b = consumer.pop().unwrap();
        assert_eq!((a.position, b.position), (0, 1));
        assert_eq!(b.timestamp_ns, 1_020_833);
        capture(&mut producer, &[400i16, -400], 2, 48000, 2_000_000, &stats);
        assert_eq!(consumer.pop().unwrap().position, 3);
        assert_eq!(stats.lost.load(Ordering::Relaxed), 1);
        assert_eq!(stats.device_frames.load(Ordering::Relaxed), 4);
    }
}
