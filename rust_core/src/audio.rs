//! Zero-Copy Multi-Channel PCM16 -> 2.0 Stereo Downmixer & Half-Band FIR Anti-Aliasing Decimator.
//!
//! Operates directly on Media3's `DirectByteBuffer` native addresses (zero JNI copies, zero heap allocations).
//! - Channels 1..16 -> dialogue-clear ITU-R BS.775 stereo downmix with branchless NEON-vectorizable soft-clipper.
//! - Sample rates > 48kHz (88.2 / 96 / 176.4 / 192 kHz) -> 7-tap linear-phase Half-Band FIR anti-aliasing
//!   decimation for both Stereo Downmix and Preserved Multichannel (up to 8ch) modes.

/// Stereo state layout inside `state_floats` (length >= 32):
/// - Stage 1 (2x half-band FIR): `[0..6]` L, `[6..12]` R, `[12]` phase
/// - Stage 2 (second 2x for decim == 4): `[16..22]` L, `[22..28]` R, `[28]` phase
/// - Generic box-car fallback (decim != 1, 2, 4): `[29]` acc_l, `[30]` acc_r, `[31]` count
///
/// Multichannel state layout inside `mc_state_floats` (length >= 128, up to 8 channels):
/// - Stage 1 delay lines: `[0..48]` (8ch * 6 taps), `[48]` phase1
/// - Stage 2 delay lines: `[56..104]` (8ch * 6 taps), `[104]` phase2
/// - Generic box-car fallback: `[112..120]` acc[0..8], `[120]` count

#[inline(always)]
fn soft_clip_16(v: f32) -> i16 {
    // Branchless smooth hyperbolic limiter: identity when |v| <= 28000, auto-vectorizes cleanly to NEON.
    let av = v.abs();
    let excess = (av - 28000.0).max(0.0);
    let limited = av.min(28000.0) + 4767.0 * (excess / (excess + 4767.0));
    let signed = limited.copysign(v);
    signed.clamp(-32768.0, 32767.0) as i16
}

/// 7-tap linear-phase Half-Band FIR (unity DC gain = 1.0):
/// h = [-1/32, 0, 9/32, 16/32, 9/32, 0, -1/32]
#[inline(always)]
fn halfband_2x_step_single(x: f32, dl: &mut [f32; 6], emit: bool) -> f32 {
    let y = if emit {
        -0.03125 * (dl[0] + x) + 0.28125 * (dl[2] + dl[4]) + 0.5 * dl[3]
    } else {
        0.0
    };
    dl[0] = dl[1];
    dl[1] = dl[2];
    dl[2] = dl[3];
    dl[3] = dl[4];
    dl[4] = dl[5];
    dl[5] = x;
    y
}

#[inline(always)]
fn halfband_2x_step(
    in_l: f32,
    in_r: f32,
    dl_l: &mut [f32; 6],
    dl_r: &mut [f32; 6],
    phase: &mut u32,
) -> Option<(f32, f32)> {
    let emit = *phase == 0;
    let yl = halfband_2x_step_single(in_l, dl_l, emit);
    let yr = halfband_2x_step_single(in_r, dl_r, emit);
    if emit {
        *phase = 1;
        Some((yl, yr))
    } else {
        *phase = 0;
        None
    }
}

#[inline(always)]
fn read_i16_le(bytes: &[u8], byte_offset: usize) -> f32 {
    i16::from_le_bytes([bytes[byte_offset], bytes[byte_offset + 1]]) as f32
}

#[inline(always)]
fn write_stereo_i16_le(out: &mut [u8], out_byte_pos: &mut usize, l: f32, r: f32) {
    let ls = soft_clip_16(l).to_le_bytes();
    let rs = soft_clip_16(r).to_le_bytes();
    let p = *out_byte_pos;
    out[p] = ls[0];
    out[p + 1] = ls[1];
    out[p + 2] = rs[0];
    out[p + 3] = rs[1];
    *out_byte_pos = p + 4;
}

#[inline(always)]
fn downmix_frame(in_bytes: &[u8], off: usize, ch: usize) -> (f32, f32) {
    match ch {
        1 => {
            let m = read_i16_le(in_bytes, off);
            (m, m)
        }
        2 => (
            read_i16_le(in_bytes, off),
            read_i16_le(in_bytes, off + 2),
        ),
        3 => {
            let fl = read_i16_le(in_bytes, off);
            let fr = read_i16_le(in_bytes, off + 2);
            let fc = read_i16_le(in_bytes, off + 4);
            (0.68 * fl + 0.48 * fc, 0.68 * fr + 0.48 * fc)
        }
        4 => {
            let fl = read_i16_le(in_bytes, off);
            let fr = read_i16_le(in_bytes, off + 2);
            let bl = read_i16_le(in_bytes, off + 4);
            let br = read_i16_le(in_bytes, off + 6);
            (0.68 * fl + 0.48 * bl, 0.68 * fr + 0.48 * br)
        }
        5 => {
            let fl = read_i16_le(in_bytes, off);
            let fr = read_i16_le(in_bytes, off + 2);
            let fc = read_i16_le(in_bytes, off + 4);
            let bl = read_i16_le(in_bytes, off + 6);
            let br = read_i16_le(in_bytes, off + 8);
            (
                0.58 * fl + 0.45 * fc + 0.40 * bl,
                0.58 * fr + 0.45 * fc + 0.40 * br,
            )
        }
        6 => {
            let fl = read_i16_le(in_bytes, off);
            let fr = read_i16_le(in_bytes, off + 2);
            let fc = read_i16_le(in_bytes, off + 4);
            let lfe = read_i16_le(in_bytes, off + 6);
            let bl = read_i16_le(in_bytes, off + 8);
            let br = read_i16_le(in_bytes, off + 10);
            (
                0.58 * fl + 0.45 * fc + 0.40 * bl + 0.14 * lfe,
                0.58 * fr + 0.45 * fc + 0.40 * br + 0.14 * lfe,
            )
        }
        7 => {
            let fl = read_i16_le(in_bytes, off);
            let fr = read_i16_le(in_bytes, off + 2);
            let fc = read_i16_le(in_bytes, off + 4);
            let lfe = read_i16_le(in_bytes, off + 6);
            let bc = read_i16_le(in_bytes, off + 8);
            let sl = read_i16_le(in_bytes, off + 10);
            let sr = read_i16_le(in_bytes, off + 12);
            (
                0.54 * fl + 0.44 * fc + 0.30 * bc + 0.34 * sl + 0.12 * lfe,
                0.54 * fr + 0.44 * fc + 0.30 * bc + 0.34 * sr + 0.12 * lfe,
            )
        }
        8 => {
            let fl = read_i16_le(in_bytes, off);
            let fr = read_i16_le(in_bytes, off + 2);
            let fc = read_i16_le(in_bytes, off + 4);
            let lfe = read_i16_le(in_bytes, off + 6);
            let bl = read_i16_le(in_bytes, off + 8);
            let br = read_i16_le(in_bytes, off + 10);
            let sl = read_i16_le(in_bytes, off + 12);
            let sr = read_i16_le(in_bytes, off + 14);
            (
                0.52 * fl + 0.43 * fc + 0.30 * bl + 0.30 * sl + 0.12 * lfe,
                0.52 * fr + 0.43 * fc + 0.30 * br + 0.30 * sr + 0.12 * lfe,
            )
        }
        _ => {
            let mut sum_l = 0.0f32;
            let mut sum_r = 0.0f32;
            for c in 0..ch {
                let s = read_i16_le(in_bytes, off + c * 2);
                if (c & 1) == 0 {
                    sum_l += s;
                } else {
                    sum_r += s;
                }
            }
            let norm = 1.0 / ((ch as f32) * 0.5).max(1.0).sqrt();
            (sum_l * norm, sum_r * norm)
        }
    }
}

/// Processes PCM16 input bytes into stereo PCM16 output bytes.
/// Returns `(consumed_input_bytes, written_output_bytes)`.
pub fn process_pcm16_stereo_downmix(
    in_bytes: &[u8],
    out_bytes: &mut [u8],
    input_channels: usize,
    decim_factor: usize,
    state: &mut [f32; 32],
) -> (usize, usize) {
    if input_channels == 0 || decim_factor == 0 {
        return (0, 0);
    }
    let frame_bytes = input_channels * 2;
    let total_frames = in_bytes.len() / frame_bytes;
    if total_frames == 0 {
        return (0, 0);
    }

    let max_out_bytes = out_bytes.len() & !3usize;
    let mut out_pos = 0usize;

    match decim_factor {
        1 => {
            // Bounds-check-free zipped slice loops + branchless soft_clip_16 for clean LLVM NEON vectorization!
            let frames_to_run = total_frames.min(max_out_bytes / 4);
            let in_active = &in_bytes[..frames_to_run * frame_bytes];
            let out_active = &mut out_bytes[..frames_to_run * 4];

            if input_channels == 6 {
                for (inp, outp) in in_active.chunks_exact(12).zip(out_active.chunks_exact_mut(4)) {
                    let fl = i16::from_le_bytes([inp[0], inp[1]]) as f32;
                    let fr = i16::from_le_bytes([inp[2], inp[3]]) as f32;
                    let fc = i16::from_le_bytes([inp[4], inp[5]]) as f32;
                    let lfe = i16::from_le_bytes([inp[6], inp[7]]) as f32;
                    let bl = i16::from_le_bytes([inp[8], inp[9]]) as f32;
                    let br = i16::from_le_bytes([inp[10], inp[11]]) as f32;
                    let l = 0.58 * fl + 0.45 * fc + 0.40 * bl + 0.14 * lfe;
                    let r = 0.58 * fr + 0.45 * fc + 0.40 * br + 0.14 * lfe;
                    let ls = soft_clip_16(l).to_le_bytes();
                    let rs = soft_clip_16(r).to_le_bytes();
                    outp[0] = ls[0];
                    outp[1] = ls[1];
                    outp[2] = rs[0];
                    outp[3] = rs[1];
                }
                return (frames_to_run * 12, frames_to_run * 4);
            } else if input_channels == 8 {
                for (inp, outp) in in_active.chunks_exact(16).zip(out_active.chunks_exact_mut(4)) {
                    let fl = i16::from_le_bytes([inp[0], inp[1]]) as f32;
                    let fr = i16::from_le_bytes([inp[2], inp[3]]) as f32;
                    let fc = i16::from_le_bytes([inp[4], inp[5]]) as f32;
                    let lfe = i16::from_le_bytes([inp[6], inp[7]]) as f32;
                    let bl = i16::from_le_bytes([inp[8], inp[9]]) as f32;
                    let br = i16::from_le_bytes([inp[10], inp[11]]) as f32;
                    let sl = i16::from_le_bytes([inp[12], inp[13]]) as f32;
                    let sr = i16::from_le_bytes([inp[14], inp[15]]) as f32;
                    let l = 0.52 * fl + 0.43 * fc + 0.30 * bl + 0.30 * sl + 0.12 * lfe;
                    let r = 0.52 * fr + 0.43 * fc + 0.30 * br + 0.30 * sr + 0.12 * lfe;
                    let ls = soft_clip_16(l).to_le_bytes();
                    let rs = soft_clip_16(r).to_le_bytes();
                    outp[0] = ls[0];
                    outp[1] = ls[1];
                    outp[2] = rs[0];
                    outp[3] = rs[1];
                }
                return (frames_to_run * 16, frames_to_run * 4);
            } else {
                let mut off = 0usize;
                for _ in 0..frames_to_run {
                    let (l, r) = downmix_frame(in_bytes, off, input_channels);
                    write_stereo_i16_le(out_bytes, &mut out_pos, l, r);
                    off += frame_bytes;
                }
                return (frames_to_run * frame_bytes, out_pos);
            }
        }
        2 => {
            let mut dl_l = [0.0f32; 6];
            let mut dl_r = [0.0f32; 6];
            dl_l.copy_from_slice(&state[0..6]);
            dl_r.copy_from_slice(&state[6..12]);
            let mut phase = state[12] as u32;

            let mut off = 0usize;
            let mut consumed_frames = 0usize;
            for _ in 0..total_frames {
                if out_pos + 4 > max_out_bytes {
                    break;
                }
                let (l, r) = downmix_frame(in_bytes, off, input_channels);
                if let Some((yl, yr)) = halfband_2x_step(l, r, &mut dl_l, &mut dl_r, &mut phase) {
                    write_stereo_i16_le(out_bytes, &mut out_pos, yl, yr);
                }
                off += frame_bytes;
                consumed_frames += 1;
            }

            state[0..6].copy_from_slice(&dl_l);
            state[6..12].copy_from_slice(&dl_r);
            state[12] = phase as f32;
            (consumed_frames * frame_bytes, out_pos)
        }
        4 => {
            let mut dl1_l = [0.0f32; 6];
            let mut dl1_r = [0.0f32; 6];
            dl1_l.copy_from_slice(&state[0..6]);
            dl1_r.copy_from_slice(&state[6..12]);
            let mut phase1 = state[12] as u32;

            let mut dl2_l = [0.0f32; 6];
            let mut dl2_r = [0.0f32; 6];
            dl2_l.copy_from_slice(&state[16..22]);
            dl2_r.copy_from_slice(&state[22..28]);
            let mut phase2 = state[28] as u32;

            let mut off = 0usize;
            let mut consumed_frames = 0usize;
            for _ in 0..total_frames {
                if out_pos + 4 > max_out_bytes {
                    break;
                }
                let (l, r) = downmix_frame(in_bytes, off, input_channels);
                if let Some((m_l, m_r)) =
                    halfband_2x_step(l, r, &mut dl1_l, &mut dl1_r, &mut phase1)
                {
                    if let Some((yl, yr)) =
                        halfband_2x_step(m_l, m_r, &mut dl2_l, &mut dl2_r, &mut phase2)
                    {
                        write_stereo_i16_le(out_bytes, &mut out_pos, yl, yr);
                    }
                }
                off += frame_bytes;
                consumed_frames += 1;
            }

            state[0..6].copy_from_slice(&dl1_l);
            state[6..12].copy_from_slice(&dl1_r);
            state[12] = phase1 as f32;
            state[16..22].copy_from_slice(&dl2_l);
            state[22..28].copy_from_slice(&dl2_r);
            state[28] = phase2 as f32;
            (consumed_frames * frame_bytes, out_pos)
        }
        _ => {
            let inv = 1.0 / (decim_factor as f32);
            let mut acc_l = state[29];
            let mut acc_r = state[30];
            let mut acc_cnt = state[31] as usize;
            let mut off = 0usize;
            let mut consumed_frames = 0usize;

            for _ in 0..total_frames {
                if out_pos + 4 > max_out_bytes {
                    break;
                }
                let (l, r) = downmix_frame(in_bytes, off, input_channels);
                acc_l += l;
                acc_r += r;
                acc_cnt += 1;
                if acc_cnt >= decim_factor {
                    write_stereo_i16_le(out_bytes, &mut out_pos, acc_l * inv, acc_r * inv);
                    acc_l = 0.0;
                    acc_r = 0.0;
                    acc_cnt = 0;
                }
                off += frame_bytes;
                consumed_frames += 1;
            }
            state[29] = acc_l;
            state[30] = acc_r;
            state[31] = acc_cnt as f32;
            (consumed_frames * frame_bytes, out_pos)
        }
    }
}

/// Anti-aliasing 7-tap Half-Band FIR multichannel decimation for `preserveMultichannel` mode (1..8 channels).
/// Eliminates boxcar aliasing on 88.2 / 96 / 176.4 / 192 kHz 5.1 / 7.1 PCM streams.
pub fn process_pcm16_multichannel_decimate(
    in_bytes: &[u8],
    out_bytes: &mut [u8],
    channels: usize,
    decim_factor: usize,
    state: &mut [f32; 128],
) -> (usize, usize) {
    if channels == 0 || channels > 8 || decim_factor <= 1 {
        return (0, 0);
    }
    let frame_bytes = channels * 2;
    let total_frames = in_bytes.len() / frame_bytes;
    if total_frames == 0 {
        return (0, 0);
    }
    let max_out_bytes = (out_bytes.len() / frame_bytes) * frame_bytes;
    let mut out_pos = 0usize;

    match decim_factor {
        2 => {
            let mut dl = [[0.0f32; 6]; 8];
            for c in 0..channels {
                dl[c].copy_from_slice(&state[c * 6..c * 6 + 6]);
            }
            let mut phase = state[48] as u32;
            let mut off = 0usize;
            let mut consumed_frames = 0usize;

            for _ in 0..total_frames {
                if out_pos + frame_bytes > max_out_bytes {
                    break;
                }
                let emit = phase == 0;
                for c in 0..channels {
                    let s = read_i16_le(in_bytes, off + c * 2);
                    let y = halfband_2x_step_single(s, &mut dl[c], emit);
                    if emit {
                        let b = soft_clip_16(y).to_le_bytes();
                        out_bytes[out_pos + c * 2] = b[0];
                        out_bytes[out_pos + c * 2 + 1] = b[1];
                    }
                }
                if emit {
                    out_pos += frame_bytes;
                    phase = 1;
                } else {
                    phase = 0;
                }
                off += frame_bytes;
                consumed_frames += 1;
            }
            for c in 0..channels {
                state[c * 6..c * 6 + 6].copy_from_slice(&dl[c]);
            }
            state[48] = phase as f32;
            (consumed_frames * frame_bytes, out_pos)
        }
        4 => {
            let mut dl1 = [[0.0f32; 6]; 8];
            let mut dl2 = [[0.0f32; 6]; 8];
            for c in 0..channels {
                dl1[c].copy_from_slice(&state[c * 6..c * 6 + 6]);
                dl2[c].copy_from_slice(&state[56 + c * 6..56 + c * 6 + 6]);
            }
            let mut phase1 = state[48] as u32;
            let mut phase2 = state[104] as u32;
            let mut off = 0usize;
            let mut consumed_frames = 0usize;

            for _ in 0..total_frames {
                if out_pos + frame_bytes > max_out_bytes {
                    break;
                }
                let emit1 = phase1 == 0;
                let emit2 = emit1 && phase2 == 0;
                for c in 0..channels {
                    let s = read_i16_le(in_bytes, off + c * 2);
                    let m = halfband_2x_step_single(s, &mut dl1[c], emit1);
                    if emit1 {
                        let y = halfband_2x_step_single(m, &mut dl2[c], emit2);
                        if emit2 {
                            let b = soft_clip_16(y).to_le_bytes();
                            out_bytes[out_pos + c * 2] = b[0];
                            out_bytes[out_pos + c * 2 + 1] = b[1];
                        }
                    }
                }
                if emit1 {
                    phase1 = 1;
                    if emit2 {
                        out_pos += frame_bytes;
                        phase2 = 1;
                    } else {
                        phase2 = 0;
                    }
                } else {
                    phase1 = 0;
                }
                off += frame_bytes;
                consumed_frames += 1;
            }
            for c in 0..channels {
                state[c * 6..c * 6 + 6].copy_from_slice(&dl1[c]);
                state[56 + c * 6..56 + c * 6 + 6].copy_from_slice(&dl2[c]);
            }
            state[48] = phase1 as f32;
            state[104] = phase2 as f32;
            (consumed_frames * frame_bytes, out_pos)
        }
        _ => {
            let inv = 1.0 / (decim_factor as f32);
            let mut acc = [0.0f32; 8];
            acc.copy_from_slice(&state[112..120]);
            let mut acc_cnt = state[120] as usize;
            let mut off = 0usize;
            let mut consumed_frames = 0usize;

            for _ in 0..total_frames {
                if out_pos + frame_bytes > max_out_bytes {
                    break;
                }
                for c in 0..channels {
                    acc[c] += read_i16_le(in_bytes, off + c * 2);
                }
                acc_cnt += 1;
                if acc_cnt >= decim_factor {
                    for c in 0..channels {
                        let b = soft_clip_16(acc[c] * inv).to_le_bytes();
                        out_bytes[out_pos + c * 2] = b[0];
                        out_bytes[out_pos + c * 2 + 1] = b[1];
                        acc[c] = 0.0;
                    }
                    out_pos += frame_bytes;
                    acc_cnt = 0;
                }
                off += frame_bytes;
                consumed_frames += 1;
            }
            state[112..120].copy_from_slice(&acc);
            state[120] = acc_cnt as f32;
            (consumed_frames * frame_bytes, out_pos)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_5_1_downmix_dialogue_clear() {
        let mut in_buf = Vec::new();
        for _ in 0..4 {
            for s in [0i16, 0, 10000, 0, 0, 0] {
                in_buf.extend_from_slice(&s.to_le_bytes());
            }
        }
        let mut out_buf = vec![0u8; 4 * 4];
        let mut state = [0.0f32; 32];
        let (consumed, written) =
            process_pcm16_stereo_downmix(&in_buf, &mut out_buf, 6, 1, &mut state);
        assert_eq!(consumed, in_buf.len());
        assert_eq!(written, 16);
        let l0 = i16::from_le_bytes([out_buf[0], out_buf[1]]);
        let r0 = i16::from_le_bytes([out_buf[2], out_buf[3]]);
        assert_eq!(l0, 4500);
        assert_eq!(r0, 4500);
    }

    #[test]
    fn test_96k_halfband_dc_unity_and_nyquist_rejection() {
        let mut dc_in = Vec::new();
        for _ in 0..32 {
            dc_in.extend_from_slice(&10000i16.to_le_bytes());
            dc_in.extend_from_slice(&(-10000i16).to_le_bytes());
        }
        let mut out_buf = vec![0u8; 32 * 4];
        let mut state = [0.0f32; 32];
        let (_, written) = process_pcm16_stereo_downmix(&dc_in, &mut out_buf, 2, 2, &mut state);
        assert_eq!(written, 16 * 4);
        let last_off = written - 4;
        let l_last = i16::from_le_bytes([out_buf[last_off], out_buf[last_off + 1]]);
        let r_last = i16::from_le_bytes([out_buf[last_off + 2], out_buf[last_off + 3]]);
        assert_eq!(l_last, 10000);
        assert_eq!(r_last, -10000);

        let mut nyq_in = Vec::new();
        for i in 0..32 {
            let v = if i % 2 == 0 { 10000i16 } else { -10000i16 };
            nyq_in.extend_from_slice(&v.to_le_bytes());
            nyq_in.extend_from_slice(&v.to_le_bytes());
        }
        let mut state2 = [0.0f32; 32];
        let (_, w2) = process_pcm16_stereo_downmix(&nyq_in, &mut out_buf, 2, 2, &mut state2);
        let nyq_last = i16::from_le_bytes([out_buf[w2 - 4], out_buf[w2 - 3]]).abs();
        assert!(nyq_last <= 10, "Expected Nyquist tone rejected, got {}", nyq_last);
    }

    #[test]
    fn test_192k_cascaded_decimation() {
        let mut in_buf = Vec::new();
        for _ in 0..64 {
            for s in [10000i16, 10000, 0, 0, 0, 0] {
                in_buf.extend_from_slice(&s.to_le_bytes());
            }
        }
        let mut out_buf = vec![0u8; 64 * 4];
        let mut state = [0.0f32; 32];
        let (consumed, written) =
            process_pcm16_stereo_downmix(&in_buf, &mut out_buf, 6, 4, &mut state);
        assert_eq!(consumed, in_buf.len());
        assert_eq!(written, 16 * 4);
        let l_last = i16::from_le_bytes([out_buf[written - 4], out_buf[written - 3]]);
        assert!((l_last - 5800).abs() <= 2, "Expected settled 5.1 DC ~5800, got {}", l_last);
    }

    #[test]
    fn test_multichannel_96k_halfband_preserves_channels_and_rejects_nyquist() {
        let mut in_buf = Vec::new();
        for i in 0..32 {
            let nyq = if i % 2 == 0 { 10000i16 } else { -10000i16 };
            for s in [10000i16, -8000, 6000, 4000, nyq, nyq] {
                in_buf.extend_from_slice(&s.to_le_bytes());
            }
        }
        let mut out_buf = vec![0u8; 32 * 12];
        let mut state = [0.0f32; 128];
        let (consumed, written) =
            process_pcm16_multichannel_decimate(&in_buf, &mut out_buf, 6, 2, &mut state);
        assert_eq!(consumed, in_buf.len());
        assert_eq!(written, 16 * 12);
        let base = written - 12;
        assert_eq!(i16::from_le_bytes([out_buf[base], out_buf[base + 1]]), 10000);
        assert_eq!(i16::from_le_bytes([out_buf[base + 2], out_buf[base + 3]]), -8000);
        assert_eq!(i16::from_le_bytes([out_buf[base + 4], out_buf[base + 5]]), 6000);
        assert!(i16::from_le_bytes([out_buf[base + 8], out_buf[base + 9]]).abs() <= 10);
    }
}
