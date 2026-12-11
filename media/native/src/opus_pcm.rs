// Adapted from opus_pcm_soft_clip in Xiph.Org libopus 1.5.2, src/opus.c.
// Copyright 2001-2023 Xiph.Org and contributors. See ../OPUS-PCM-LICENSE.
pub(crate) fn soft_clip(pcm: &mut [f32], memory: &mut [f32]) {
    let channels = memory.len();
    let frames = pcm.len() / channels;
    if frames == 0 || (!memory.iter().any(|&a| a != 0.0) && pcm.iter().all(|x| x.abs() <= 1.0)) {
        return;
    }
    pcm.iter_mut().for_each(|x| *x = x.clamp(-2.0, 2.0));
    for (channel, state) in memory.iter_mut().enumerate() {
        let samples = |i: usize| i * channels + channel;
        let mut a = *state;
        for i in 0..frames {
            let value = &mut pcm[samples(i)];
            if *value * a >= 0.0 { break; }
            *value += a * *value * *value;
        }
        let first = pcm[channel];
        let mut current = 0;
        loop {
            let Some(i) = (current..frames).find(|&i| pcm[samples(i)].abs() > 1.0) else {
                a = 0.0;
                break;
            };
            let sign = pcm[samples(i)];
            let mut start = i;
            while start > 0 && sign * pcm[samples(start - 1)] >= 0.0 { start -= 1; }
            let mut end = i;
            let mut peak_at = i;
            let mut peak = sign.abs();
            while end < frames && sign * pcm[samples(end)] >= 0.0 {
                let value = pcm[samples(end)].abs();
                if value > peak { peak = value; peak_at = end; }
                end += 1;
            }
            let touches_start = start == 0 && sign * pcm[channel] >= 0.0;
            a = (peak - 1.0) / (peak * peak);
            a += a * 2.4e-7;
            if sign > 0.0 { a = -a; }
            for j in start..end {
                let value = &mut pcm[samples(j)];
                *value += a * *value * *value;
            }
            if touches_start && peak_at >= 2 {
                let mut offset = first - pcm[channel];
                let delta = offset / peak_at as f32;
                for j in current..peak_at {
                    offset -= delta;
                    let value = &mut pcm[samples(j)];
                    *value = (*value + offset).clamp(-1.0, 1.0);
                }
            }
            current = end;
            if current == frames { break; }
        }
        *state = a;
    }
}
