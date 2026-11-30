//! Zero-Copy HEVC Bitstream Filter (Annex-B SIMD + HVCC Length-Prefixed),
//! Stateful `dolby_vision` 3.4 RPU Parser (CM v2.9 + CM v4.0),
//! Profile 7 FEL/MEL -> Profile 8.1 Mode-2 Converter,
//! and Real 1D Polynomial + 3D MMR GPU LUT Evaluator.

use dolby_vision::rpu::dovi_rpu::DoviRpu;
use dolby_vision::rpu::extension_metadata::blocks::ExtMetadataBlock;
use dolby_vision::rpu::rpu_data_mapping::DoviMappingMethod;
use dolby_vision::rpu::ConversionMode;
use memchr::memchr;
use std::collections::HashMap;
use std::sync::Mutex;

pub const HEVC_NAL_RPU: u8 = 62;
pub const HEVC_NAL_EL: u8 = 63;
pub const LUT_SIZE: usize = 1024;
const FNV_OFFSET: u64 = 0xcbf29ce484222325;
const FNV_PRIME: u64 = 0x100000001b3;

#[inline(always)]
fn fnv_mix(hash: &mut u64, val: u64) {
    *hash ^= val;
    *hash = hash.wrapping_mul(FNV_PRIME);
}

#[inline(always)]
fn decode_coef(coef_data_type: u8, denom: u32, int_part: i64, frac_bits: u64) -> f32 {
    if coef_data_type == 0 {
        let scale = (1u64 << denom.clamp(1, 31)) as f64;
        (int_part as f64 + (frac_bits as f64) / scale) as f32
    } else {
        f32::from_bits(frac_bits as u32)
    }
}

/// Validates whether `buf[0..len]` is a clean chain of 4-byte HVCC length-prefixed HEVC NALUs.
#[inline]
fn is_valid_hvcc_chain_4(buf: &[u8], len: usize) -> bool {
    let mut pos = 0usize;
    let mut count = 0usize;
    while pos <= len.saturating_sub(4) {
        let nal_size = u32::from_be_bytes([buf[pos], buf[pos + 1], buf[pos + 2], buf[pos + 3]]) as usize;
        let nal_start = pos + 4;
        if nal_size == 0 || nal_size > len.saturating_sub(nal_start) {
            return false;
        }
        // HEVC NAL header has forbidden_zero_bit (MSB) == 0
        if (buf[nal_start] & 0x80) != 0 {
            return false;
        }
        pos = nal_start + nal_size;
        count += 1;
    }
    count > 0 && pos == len
}

/// Checks if `buf[0..len]` begins with an Annex-B start code (`00 00 00 01` or `00 00 01`).
#[inline]
pub fn looks_like_annex_b(buf: &[u8], len: usize) -> bool {
    if len >= 4 && buf[0] == 0 && buf[1] == 0 {
        if buf[2] == 0 && buf[3] == 1 {
            return true;
        }
        if buf[2] == 1 {
            // Distinguish true 3-byte Annex-B start code [00 00 01] from a 4-byte HVCC length [00 00 01 XX]
            // (which occurs whenever the first NAL in a single- or multi-NAL HVCC frame is 256..511 bytes).
            if is_valid_hvcc_chain_4(buf, len) {
                return false;
            }
            return (buf[3] & 0x80) == 0;
        }
    }
    false
}

/// SIMD-accelerated Annex-B start code scanner using `memchr(0x01, ...)`.
/// Jumps straight to `0x01` bytes at NEON/SSE2 speed instead of checking every byte!
#[inline]
fn find_next_start_code_simd(buf: &[u8], from: usize, len: usize) -> Option<(usize, usize)> {
    let mut search_from = from + 2;
    while search_from < len {
        let rel = memchr(0x01, &buf[search_from..len])?;
        let one_idx = search_from + rel;
        if buf[one_idx - 1] == 0 && buf[one_idx - 2] == 0 {
            if one_idx >= from + 3 && buf[one_idx - 3] == 0 {
                return Some((one_idx - 3, 4));
            }
            return Some((one_idx - 2, 3));
        }
        search_from = one_idx + 1;
    }
    None
}

/// Zero-allocation in-place HEVC sample filter operating directly on `buf[0..sample_len]`.
/// Supports BOTH Length-Prefixed (MKV/MP4 HVCC) and Annex-B (TS/M2TS) streams.
///
/// Returns `(filtered_sample_len, extracted_rpu_len)`.
pub fn filter_hevc_sample_in_place(
    buf: &mut [u8],
    sample_len: usize,
    nal_len_sz: usize,
    strip_rpu: bool,
    strip_el: bool,
    convert_p7_to_p81: bool,
    rpu_out: &mut [u8],
) -> (usize, usize) {
    let len = sample_len.min(buf.len());
    if len < 4 {
        return (len, 0);
    }

    if looks_like_annex_b(buf, len) {
        filter_annex_b_in_place(buf, len, strip_rpu, strip_el, convert_p7_to_p81, rpu_out)
    } else {
        filter_length_prefixed_in_place(
            buf,
            len,
            nal_len_sz.clamp(1, 4),
            strip_rpu,
            strip_el,
            convert_p7_to_p81,
            rpu_out,
        )
    }
}

fn try_convert_p7_nalu_to_p81(nalu_slice: &[u8]) -> Option<Vec<u8>> {
    let mut dovi_rpu = DoviRpu::parse_unspec62_nalu(nalu_slice).ok()?;
    dovi_rpu.convert_with_mode(ConversionMode::To81).ok()?;
    dovi_rpu.write_hevc_unspec62_nalu().ok()
}

fn filter_length_prefixed_in_place(
    buf: &mut [u8],
    len: usize,
    nal_len_sz: usize,
    strip_rpu: bool,
    strip_el: bool,
    convert_p7_to_p81: bool,
    rpu_out: &mut [u8],
) -> (usize, usize) {
    let mut pos = 0usize;
    let mut out_pos = 0usize;
    let mut rpu_len = 0usize;
    let mut active_end = len;

    while pos <= active_end.saturating_sub(nal_len_sz) {
        let mut nal_size = 0usize;
        for k in 0..nal_len_sz {
            nal_size = (nal_size << 8) | (buf[pos + k] as usize);
        }
        let nal_start = pos + nal_len_sz;
        if nal_size == 0 || nal_size > active_end.saturating_sub(nal_start) {
            if out_pos == 0 {
                return (active_end, rpu_len);
            }
            break;
        }

        let nal_end = nal_start + nal_size;
        let b0 = buf[nal_start];
        let b1 = if nal_size > 1 { buf[nal_start + 1] } else { 0 };
        let nal_type = (b0 >> 1) & 0x3F;
        let layer_id = ((b0 & 0x01) << 5) | ((b1 >> 3) & 0x1F);

        if nal_type == HEVC_NAL_RPU && nal_size > 2 {
            let payload_len = (nal_size - 2).min(rpu_out.len());
            rpu_out[..payload_len].copy_from_slice(&buf[nal_start + 2..nal_start + 2 + payload_len]);
            rpu_len = payload_len;

            if convert_p7_to_p81 && !strip_rpu {
                if let Some(rewritten) = try_convert_p7_nalu_to_p81(&buf[nal_start..nal_end]) {
                    let new_nal_len = rewritten.len();
                    if let Some(needed_end) = out_pos.checked_add(nal_len_sz).and_then(|v| v.checked_add(new_nal_len)) {
                        if needed_end <= nal_end {
                            // Safe in-place write (shrinks or fits in freed EL space)
                            write_nal_length(&mut buf[out_pos..out_pos + nal_len_sz], new_nal_len);
                            buf[out_pos + nal_len_sz..needed_end].copy_from_slice(&rewritten);
                            out_pos = needed_end;
                            pos = nal_end;
                            continue;
                        } else {
                            // Shift trailing unread bytes right if backing buffer has capacity
                            let grow = needed_end - nal_end;
                            if let Some(new_active_end) = active_end.checked_add(grow) {
                                if new_active_end <= buf.len() {
                                    buf.copy_within(nal_end..active_end, nal_end + grow);
                                    active_end = new_active_end;
                                    write_nal_length(&mut buf[out_pos..out_pos + nal_len_sz], new_nal_len);
                                    buf[out_pos + nal_len_sz..needed_end].copy_from_slice(&rewritten);
                                    out_pos = needed_end;
                                    pos = nal_end + grow;
                                    continue;
                                }
                            }
                        }
                    }
                }
            }
        }

        let drop = (nal_type == HEVC_NAL_RPU && strip_rpu)
            || ((nal_type == HEVC_NAL_EL || layer_id > 0) && strip_el);

        if !drop {
            let chunk_len = nal_len_sz + nal_size;
            if out_pos != pos {
                buf.copy_within(pos..nal_end, out_pos);
            }
            out_pos += chunk_len;
        }
        pos = nal_end;
    }

    let final_len = if out_pos > 0 { out_pos } else { active_end };
    (final_len, rpu_len)
}

#[inline(always)]
fn write_nal_length(dst: &mut [u8], value: usize) {
    let n = dst.len();
    for k in 0..n {
        let shift = (n - 1 - k) * 8;
        dst[k] = ((value >> shift) & 0xFF) as u8;
    }
}

fn filter_annex_b_in_place(
    buf: &mut [u8],
    len: usize,
    strip_rpu: bool,
    strip_el: bool,
    convert_p7_to_p81: bool,
    rpu_out: &mut [u8],
) -> (usize, usize) {
    let mut out_pos = 0usize;
    let mut rpu_len = 0usize;
    let mut active_end = len;

    let mut cur = match find_next_start_code_simd(buf, 0, active_end) {
        Some(v) => v,
        None => return (active_end, 0),
    };

    loop {
        let (sc_start, sc_len) = cur;
        let nal_start = sc_start + sc_len;
        let next = find_next_start_code_simd(buf, nal_start, active_end);
        let nal_end = next.map(|(s, _)| s).unwrap_or(active_end);
        let nal_size = nal_end.saturating_sub(nal_start);

        if nal_size > 0 {
            let b0 = buf[nal_start];
            let b1 = if nal_size > 1 { buf[nal_start + 1] } else { 0 };
            let nal_type = (b0 >> 1) & 0x3F;
            let layer_id = ((b0 & 0x01) << 5) | ((b1 >> 3) & 0x1F);

            if nal_type == HEVC_NAL_RPU && nal_size > 2 {
                let payload_len = (nal_size - 2).min(rpu_out.len());
                rpu_out[..payload_len]
                    .copy_from_slice(&buf[nal_start + 2..nal_start + 2 + payload_len]);
                rpu_len = payload_len;

                if convert_p7_to_p81 && !strip_rpu {
                    if let Some(rewritten) = try_convert_p7_nalu_to_p81(&buf[nal_start..nal_end]) {
                        let new_len = rewritten.len();
                        let needed_end = out_pos + sc_len + new_len;
                        if needed_end <= nal_end {
                            if out_pos != sc_start {
                                buf.copy_within(sc_start..sc_start + sc_len, out_pos);
                            }
                            buf[out_pos + sc_len..needed_end].copy_from_slice(&rewritten);
                            out_pos = needed_end;
                            match next {
                                Some(n) => {
                                    cur = n;
                                    continue;
                                }
                                None => break,
                            }
                        } else {
                            let grow = needed_end - nal_end;
                            if active_end + grow <= buf.len() {
                                buf.copy_within(nal_end..active_end, nal_end + grow);
                                active_end += grow;
                                if out_pos != sc_start {
                                    buf.copy_within(sc_start..sc_start + sc_len, out_pos);
                                }
                                buf[out_pos + sc_len..needed_end].copy_from_slice(&rewritten);
                                out_pos = needed_end;
                                match next {
                                    Some((ns, nlen)) => {
                                        cur = (ns + grow, nlen);
                                        continue;
                                    }
                                    None => break,
                                }
                            }
                        }
                    }
                }
            }

            let drop = (nal_type == HEVC_NAL_RPU && strip_rpu)
                || ((nal_type == HEVC_NAL_EL || layer_id > 0) && strip_el);

            if !drop {
                let chunk_len = nal_end - sc_start;
                if out_pos != sc_start {
                    buf.copy_within(sc_start..nal_end, out_pos);
                }
                out_pos += chunk_len;
            }
        }

        match next {
            Some(n) => cur = n,
            None => break,
        }
    }

    let final_len = if out_pos > 0 { out_pos } else { active_end };
    (final_len, rpu_len)
}

// ============================================================================
// Stateful Dolby Vision RPU Session Parser -> Real 1D Poly + 3D MMR GPU LUT
// ============================================================================

#[derive(Clone)]
struct CachedCurve {
    sig: u64,
    lut_rgb: Vec<f32>,       // 1024 * 3
    is_identity: bool,
    mmr_flags: [i32; 3],
    mmr_packed: Option<Vec<f32>>, // 1024 * 4 when any mmr_flags[c] == 1
}

struct RpuSessionState {
    last_emitted_sig: u64,
    vdr_id_cache: HashMap<u64, CachedCurve>,
    sig_cache: HashMap<u64, CachedCurve>,
    last_curve: Option<CachedCurve>,
    last_bl_bit_depth: u32,
    last_dm_valid: bool,
    last_offset: [f32; 3],
    last_nl_mat: [f32; 9],
    last_lin_mat: [f32; 9],
    last_color_space: i32,
    last_source_min_pq: f32,
    last_source_max_pq: f32,
    last_scene_min_pq: f32,
    last_scene_max_pq: f32,
    last_scene_avg_pq: f32,
}

impl RpuSessionState {
    fn new() -> Self {
        Self {
            last_emitted_sig: 0,
            vdr_id_cache: HashMap::with_capacity(16),
            sig_cache: HashMap::with_capacity(32),
            last_curve: None,
            last_bl_bit_depth: 10,
            last_dm_valid: false,
            last_offset: [0.0, 0.5, 0.5],
            // Default IPTPQc2 -> LMS & Inverse Crosstalk C2
            last_nl_mat: [
                1.0, 0.097569, 0.205226,
                1.0, -0.113876, 0.133217,
                1.0, 0.032615, -0.676887,
            ],
            last_lin_mat: [
                1.042553, -0.021277, -0.021277,
                -0.021277, 1.042553, -0.021277,
                -0.021277, -0.021277, 1.042553,
            ],
            last_color_space: 2,
            last_source_min_pq: 62.0,
            last_source_max_pq: 3079.0,
            last_scene_min_pq: 62.0,
            last_scene_max_pq: 3079.0,
            last_scene_avg_pq: 2048.0,
        }
    }

    fn reset(&mut self) {
        *self = Self::new();
    }
}

static DOVI_SESSION: std::sync::LazyLock<Mutex<RpuSessionState>> =
    std::sync::LazyLock::new(|| Mutex::new(RpuSessionState::new()));

pub fn reset_rpu_session() {
    if let Ok(mut guard) = DOVI_SESSION.lock() {
        guard.reset();
    }
}

/// Parses a raw Dolby Vision RPU payload and writes outputs directly into caller slices.
///
/// Returns `1` on success, `< 0` on parse error.
pub fn parse_rpu_direct(
    raw_rpu: &[u8],
    lut_rgb_out: &mut [f32],     // len >= 1024 * 3
    mmr_row_out: &mut [f32],     // len >= 1024 * 4
    meta_out: &mut [f32; 28],
    flags_out: &mut [i32; 8],
) -> i32 {
    if lut_rgb_out.len() < LUT_SIZE * 3 || mmr_row_out.len() < LUT_SIZE * 4 {
        return -1;
    }
    parse_rpu_with_callback(raw_rpu, meta_out, flags_out, |lut_rgb, mmr_opt| {
        lut_rgb_out[..LUT_SIZE * 3].copy_from_slice(&lut_rgb[..LUT_SIZE * 3]);
        if let Some(mmr) = mmr_opt {
            mmr_row_out[..LUT_SIZE * 4].copy_from_slice(&mmr[..LUT_SIZE * 4]);
        }
    })
}

/// Zero-allocation RPU parser for hot JNI frame paths: invokes `on_lut_changed` ONLY when the
/// 1D Polynomial / 3D MMR LUT signature actually changes (eliminating per-frame 28 KB heap churn).
pub fn parse_rpu_with_callback<F>(
    raw_rpu: &[u8],
    meta_out: &mut [f32; 28],
    flags_out: &mut [i32; 8],
    on_lut_changed: F,
) -> i32
where
    F: FnOnce(&[f32], Option<&[f32]>),
{
    if raw_rpu.len() < 4 {
        return -1;
    }

    // parse_unspec62_nalu accepts both [0x7C, 0x01, 0x19, ...] and [0x19, ...] and unescapes 00 00 03!
    let rpu = match DoviRpu::parse_unspec62_nalu(raw_rpu).or_else(|_| DoviRpu::parse_rpu(raw_rpu)) {
        Ok(r) => r,
        Err(_) => return -2,
    };

    let mut state = match DOVI_SESSION.lock() {
        Ok(g) => g,
        Err(_) => return -3,
    };

    let bl_depth = if rpu.header.vdr_seq_info_present_flag {
        let d = (rpu.header.bl_bit_depth_minus8 as u32 + 8).clamp(8, 16);
        state.last_bl_bit_depth = d;
        d
    } else {
        state.last_bl_bit_depth
    };

    // 1. Resolve or evaluate 1D Polynomial + 3D MMR mapping curve
    let resolved_curve: Option<CachedCurve> = if rpu.header.use_prev_vdr_rpu_flag {
        state
            .vdr_id_cache
            .get(&rpu.header.prev_vdr_rpu_id)
            .cloned()
            .or_else(|| state.last_curve.clone())
    } else if let Some(ref mapping) = rpu.rpu_data_mapping {
        let coef_type = rpu.header.coefficient_data_type;
        let coef_denom = rpu.header.coefficient_log2_denom_length.max(1);
        let built = build_mapping_curve(mapping, bl_depth, coef_type, coef_denom, &mut state.sig_cache);
        if state.vdr_id_cache.len() >= 32 {
            state.vdr_id_cache.clear();
        }
        state.vdr_id_cache.insert(mapping.vdr_rpu_id, built.clone());
        state.last_curve = Some(built.clone());
        Some(built)
    } else {
        state.last_curve.clone()
    };

    let mut lut_changed = 0i32;
    let mut is_identity = 1i32;
    let mut mmr_flags = [0i32; 3];
    let mut has_mmr = 0i32;

    if let Some(ref curve) = resolved_curve {
        is_identity = if curve.is_identity { 1 } else { 0 };
        mmr_flags = curve.mmr_flags;
        has_mmr = if curve.mmr_packed.is_some() { 1 } else { 0 };
        if curve.sig != state.last_emitted_sig {
            on_lut_changed(&curve.lut_rgb, curve.mmr_packed.as_deref());
            state.last_emitted_sig = curve.sig;
            lut_changed = 1;
        }
    }

    // 2. Extract DM metadata (matrices, offsets, CM v2.9 / CM v4.0 Level 1 peak/avg luminance)
    let mut scene_refresh = 0i32;
    if let Some(ref dm) = rpu.vdr_dm_data {
        scene_refresh = if dm.scene_refresh_flag > 0 { 1 } else { 0 };

        if !dm.compressed {
            let ycc = [
                dm.ycc_to_rgb_coef0 as f32 / 8192.0,
                dm.ycc_to_rgb_coef1 as f32 / 8192.0,
                dm.ycc_to_rgb_coef2 as f32 / 8192.0,
                dm.ycc_to_rgb_coef3 as f32 / 8192.0,
                dm.ycc_to_rgb_coef4 as f32 / 8192.0,
                dm.ycc_to_rgb_coef5 as f32 / 8192.0,
                dm.ycc_to_rgb_coef6 as f32 / 8192.0,
                dm.ycc_to_rgb_coef7 as f32 / 8192.0,
                dm.ycc_to_rgb_coef8 as f32 / 8192.0,
            ];
            let off_denom = (1u64 << 28) as f64;
            let off = [
                (dm.ycc_to_rgb_offset0 as f64 / off_denom) as f32,
                (dm.ycc_to_rgb_offset1 as f64 / off_denom) as f32,
                (dm.ycc_to_rgb_offset2 as f64 / off_denom) as f32,
            ];
            let lms = [
                dm.rgb_to_lms_coef0 as f32 / 16384.0,
                dm.rgb_to_lms_coef1 as f32 / 16384.0,
                dm.rgb_to_lms_coef2 as f32 / 16384.0,
                dm.rgb_to_lms_coef3 as f32 / 16384.0,
                dm.rgb_to_lms_coef4 as f32 / 16384.0,
                dm.rgb_to_lms_coef5 as f32 / 16384.0,
                dm.rgb_to_lms_coef6 as f32 / 16384.0,
                dm.rgb_to_lms_coef7 as f32 / 16384.0,
                dm.rgb_to_lms_coef8 as f32 / 16384.0,
            ];

            let nl_valid = ycc.iter().all(|&v| (-4.0..=4.0).contains(&v))
                && (0.4..=1.6).contains(&ycc[0])
                && (0.4..=1.6).contains(&ycc[3])
                && (0.4..=1.6).contains(&ycc[6]);
            let off_valid = (0.0..=0.15).contains(&off[0])
                && (0.40..=0.60).contains(&off[1])
                && (0.40..=0.60).contains(&off[2]);
            let lin_trace = lms[0] + lms[4] + lms[8];
            let lin_valid =
                lms.iter().all(|&v| (-2.5..=2.5).contains(&v)) && (1.2..=4.2).contains(&lin_trace);

            if nl_valid {
                state.last_nl_mat = ycc;
            }
            if off_valid {
                state.last_offset = off;
            }
            if lin_valid {
                state.last_lin_mat = lms;
            }
            state.last_color_space = dm.signal_color_space as i32;
            state.last_source_min_pq = dm.source_min_pq as f32;
            state.last_source_max_pq = dm.source_max_pq as f32;
            state.last_scene_min_pq = dm.source_min_pq as f32;
            state.last_scene_max_pq = dm.source_max_pq as f32;
            state.last_dm_valid = true;
        }

        // Level 1 dynamic luminance (works across CM v2.9 AND CM v4.0 via dm.get_block(1)!)
        if let Some(ExtMetadataBlock::Level1(l1)) = dm.get_block(1) {
            state.last_scene_min_pq = l1.min_pq as f32;
            state.last_scene_max_pq = l1.max_pq as f32;
            state.last_scene_avg_pq = l1.avg_pq as f32;
        }
    }

    meta_out[0..3].copy_from_slice(&state.last_offset);
    meta_out[3..12].copy_from_slice(&state.last_nl_mat);
    meta_out[12..21].copy_from_slice(&state.last_lin_mat);
    meta_out[21] = state.last_source_min_pq;
    meta_out[22] = state.last_source_max_pq;
    meta_out[23] = state.last_scene_min_pq;
    meta_out[24] = state.last_scene_max_pq;
    meta_out[25] = state.last_scene_avg_pq;
    meta_out[26] = bl_depth as f32;
    meta_out[27] = state.last_color_space as f32;

    flags_out[0] = rpu.dovi_profile as i32;
    flags_out[1] = scene_refresh;
    flags_out[2] = is_identity;
    flags_out[3] = lut_changed;
    flags_out[4] = mmr_flags[0];
    flags_out[5] = mmr_flags[1];
    flags_out[6] = mmr_flags[2];
    flags_out[7] = has_mmr;

    1
}

fn build_mapping_curve(
    mapping: &dolby_vision::rpu::rpu_data_mapping::RpuDataMapping,
    bl_depth: u32,
    coef_type: u8,
    coef_denom: u32,
    sig_cache: &mut HashMap<u64, CachedCurve>,
) -> CachedCurve {
    let max_bl = ((1u32 << bl_depth.clamp(8, 16)) - 1) as f32;
    let mut sig = FNV_OFFSET;
    let mut norm_pivots: [Vec<f32>; 3] = [Vec::new(), Vec::new(), Vec::new()];

    for cmp in 0..3 {
        let curve = &mapping.curves[cmp];
        let mut acc: u32 = 0;
        let mut pv = Vec::with_capacity(curve.pivots.len());
        for &delta in &curve.pivots {
            acc = acc.saturating_add(delta as u32);
            fnv_mix(&mut sig, acc as u64);
            pv.push((acc as f32 / max_bl).clamp(0.0, 1.0));
        }
        if pv.len() < 2 {
            pv = vec![0.0, 1.0];
        }
        norm_pivots[cmp] = pv;
        fnv_mix(&mut sig, curve.mapping_idc as u64);

        if let Some(ref poly) = curve.polynomial {
            for (p_idx, &ord) in poly.poly_order_minus1.iter().enumerate() {
                fnv_mix(&mut sig, ord);
                if let Some(ints) = poly.poly_coef_int.get(p_idx) {
                    for &v in ints.iter() {
                        fnv_mix(&mut sig, v as u64);
                    }
                }
                if let Some(fracs) = poly.poly_coef.get(p_idx) {
                    for &v in fracs.iter() {
                        fnv_mix(&mut sig, v);
                    }
                }
            }
        }
        if let Some(ref mmr) = curve.mmr {
            for p_idx in 0..mmr.mmr_order_minus1.len() {
                fnv_mix(&mut sig, mmr.mmr_order_minus1[p_idx] as u64);
                fnv_mix(&mut sig, *mmr.mmr_constant_int.get(p_idx).unwrap_or(&0) as u64);
                fnv_mix(&mut sig, *mmr.mmr_constant.get(p_idx).unwrap_or(&0));
                if let Some(ord_ints) = mmr.mmr_coef_int.get(p_idx) {
                    for row in ord_ints.iter() {
                        for &v in row.iter() {
                            fnv_mix(&mut sig, v as u64);
                        }
                    }
                }
                if let Some(ord_fracs) = mmr.mmr_coef.get(p_idx) {
                    for row in ord_fracs.iter() {
                        for &v in row.iter() {
                            fnv_mix(&mut sig, v);
                        }
                    }
                }
            }
        }
    }

    if let Some(cached) = sig_cache.get(&sig) {
        return cached.clone();
    }

    let mut lut_rgb = vec![0.0f32; LUT_SIZE * 3];
    let mut mmr_flags = [0i32; 3];
    let mut any_mmr = false;

    for cmp in 0..3 {
        let curve = &mapping.curves[cmp];
        if curve.mapping_idc == DoviMappingMethod::MMR && curve.mmr.is_some() {
            mmr_flags[cmp] = 1;
            any_mmr = true;
            for i in 0..LUT_SIZE {
                lut_rgb[i * 3 + cmp] = i as f32 / (LUT_SIZE - 1) as f32;
            }
            continue;
        }

        let pivots = &norm_pivots[cmp];
        let num_pieces = pivots.len().saturating_sub(1).max(1);
        let mut piece_coeffs: Vec<[f32; 3]> = vec![[0.0, 1.0, 0.0]; num_pieces];

        if let Some(ref poly) = curve.polynomial {
            for p in 0..num_pieces.min(poly.poly_order_minus1.len()) {
                let ord = (poly.poly_order_minus1[p] as usize + 1).min(2);
                let mut c = [0.0f32; 3];
                let ints = poly.poly_coef_int.get(p);
                let fracs = poly.poly_coef.get(p);
                for k in 0..=ord {
                    let ip = ints.and_then(|a| a.get(k).copied()).unwrap_or(0);
                    let fp = fracs.and_then(|a| a.get(k).copied()).unwrap_or(0);
                    c[k] = decode_coef(coef_type, coef_denom, ip, fp);
                }
                piece_coeffs[p] = c;
            }
        }

        for i in 0..LUT_SIZE {
            let x = i as f32 / (LUT_SIZE - 1) as f32;
            let mut p_idx = 0usize;
            while p_idx + 1 < num_pieces && x > pivots[p_idx + 1] {
                p_idx += 1;
            }
            let c = piece_coeffs[p_idx];
            let y = (c[0] + x * (c[1] + x * c[2])).clamp(0.0, 1.0);
            lut_rgb[i * 3 + cmp] = y;
        }
    }

    let mut is_identity = !any_mmr;
    if is_identity {
        for i in 0..LUT_SIZE {
            let x = i as f32 / (LUT_SIZE - 1) as f32;
            let base = i * 3;
            if (lut_rgb[base] - x).abs() > 0.004
                || (lut_rgb[base + 1] - x).abs() > 0.004
                || (lut_rgb[base + 2] - x).abs() > 0.004
            {
                is_identity = false;
                break;
            }
        }
    }

    // Pack 3D MMR coefficients into Row 2 (1024 RGBA texels = 4096 floats) matching GLSL layout!
    let mmr_packed = if any_mmr {
        let mut row = vec![0.0f32; LUT_SIZE * 4];
        for cmp in 0..3 {
            if mmr_flags[cmp] == 0 {
                continue;
            }
            let Some(ref mmr) = mapping.curves[cmp].mmr else {
                continue;
            };
            let pivots = &norm_pivots[cmp];
            let capped_pieces = pivots.len().saturating_sub(1).clamp(1, 4).min(mmr.mmr_order_minus1.len());
            let ch_base = cmp * 64 * 4;

            // Texel +0: (numPieces, piv0, piv1, piv2)
            row[ch_base] = capped_pieces as f32;
            row[ch_base + 1] = *pivots.first().unwrap_or(&0.0);
            row[ch_base + 2] = *pivots.get(1).unwrap_or(&1.0);
            row[ch_base + 3] = *pivots.get(2).unwrap_or(&1.0);
            // Texel +1: (piv3, piv4, 0, 0)
            row[ch_base + 4] = *pivots.get(3).unwrap_or(&1.0);
            row[ch_base + 5] = *pivots.get(4).unwrap_or(&1.0);

            for p in 0..capped_pieces {
                let order = (mmr.mmr_order_minus1[p] as usize + 1).clamp(1, 3);
                let c0 = decode_coef(
                    coef_type,
                    coef_denom,
                    *mmr.mmr_constant_int.get(p).unwrap_or(&0),
                    *mmr.mmr_constant.get(p).unwrap_or(&0),
                );
                let p_float = ch_base + (2 + p * 7) * 4;
                row[p_float] = 1.0;
                row[p_float + 1] = order as f32;
                row[p_float + 2] = c0;

                for ord in 0..order {
                    let dst_ord = p_float + (1 + ord * 2) * 4;
                    let ints = mmr.mmr_coef_int.get(p).and_then(|v| v.get(ord));
                    let fracs = mmr.mmr_coef.get(p).and_then(|v| v.get(ord));
                    for t in 0..7 {
                        let ip = ints.and_then(|a| a.get(t).copied()).unwrap_or(0);
                        let fp = fracs.and_then(|a| a.get(t).copied()).unwrap_or(0);
                        row[dst_ord + t] = decode_coef(coef_type, coef_denom, ip, fp);
                    }
                }
            }
        }
        Some(row)
    } else {
        None
    };

    let built = CachedCurve {
        sig,
        lut_rgb,
        is_identity,
        mmr_flags,
        mmr_packed,
    };

    if sig_cache.len() >= 32 {
        sig_cache.clear();
    }
    sig_cache.insert(sig, built.clone());
    built
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_annex_b_simd_strip_rpu_and_el() {
        // Construct Annex-B sample: [00 00 00 01 BL_NAL(type=19)] [00 00 01 EL_NAL(type=63)] [00 00 00 01 RPU_NAL(type=62)]
        let mut sample = vec![
            0x00, 0x00, 0x00, 0x01, (19 << 1), 0x01, 0xAA, 0xBB, // BL (8 bytes)
            0x00, 0x00, 0x01, (63 << 1), 0x01, 0xCC, 0xDD,       // EL (7 bytes)
            0x00, 0x00, 0x00, 0x01, (62 << 1), 0x01, 0x19, 0x08, 0x09, 0xFE, // RPU (10 bytes, payload=4 bytes)
        ];
        let mut rpu_out = [0u8; 64];
        let orig_len = sample.len();
        let (filtered_len, rpu_len) =
            filter_hevc_sample_in_place(&mut sample, orig_len, 4, true, true, false, &mut rpu_out);

        assert_eq!(filtered_len, 8);
        assert_eq!(&sample[..8], &[0x00, 0x00, 0x00, 0x01, (19 << 1), 0x01, 0xAA, 0xBB]);
        assert_eq!(rpu_len, 4);
        assert_eq!(&rpu_out[..4], &[0x19, 0x08, 0x09, 0xFE]);
    }

    #[test]
    fn test_hvcc_length_prefixed_strip_and_extract() {
        let mut sample = vec![
            0x00, 0x00, 0x00, 0x04, (19 << 1), 0x01, 0x11, 0x22, // BL (8 bytes)
            0x00, 0x00, 0x00, 0x05, (62 << 1), 0x01, 0x19, 0x22, 0x33, // RPU (9 bytes, payload=3 bytes)
        ];
        let mut rpu_out = [0u8; 64];
        let orig_len = sample.len();
        let (filtered_len, rpu_len) =
            filter_hevc_sample_in_place(&mut sample, orig_len, 4, true, true, false, &mut rpu_out);

        assert_eq!(filtered_len, 8);
        assert_eq!(rpu_len, 3);
        assert_eq!(&rpu_out[..3], &[0x19, 0x22, 0x33]);
    }

    #[test]
    fn test_multi_nal_hvcc_with_256_to_511_first_nal_not_misclassified_as_annex_b() {
        // First NAL has length = 300 (0x0000012C -> starts with 00 00 01!), followed by an RPU NAL.
        let mut sample = Vec::new();
        sample.extend_from_slice(&300u32.to_be_bytes());
        sample.push(19 << 1); // HEVC IDR_W_RADL (forbidden_zero_bit = 0)
        sample.push(0x01);
        sample.resize(4 + 300, 0xAA);
        // Second NAL: RPU (length 6)
        sample.extend_from_slice(&6u32.to_be_bytes());
        sample.extend_from_slice(&[(62 << 1), 0x01, 0x19, 0x01, 0x02, 0x03]);

        assert!(
            !looks_like_annex_b(&sample, sample.len()),
            "Multi-NAL HVCC frame starting with 00 00 01 2C must NOT be classified as Annex-B"
        );

        let mut rpu_out = [0u8; 64];
        let orig_len = sample.len();
        let (filtered_len, rpu_len) =
            filter_hevc_sample_in_place(&mut sample, orig_len, 4, true, false, false, &mut rpu_out);
        assert_eq!(filtered_len, 4 + 300);
        assert_eq!(rpu_len, 4);
        assert_eq!(&rpu_out[..4], &[0x19, 0x01, 0x02, 0x03]);
    }

    #[test]
    fn test_corrupted_huge_nal_size_does_not_overflow_or_panic() {
        // Corrupt length = 0xFFFFFFFC (would wrap around 32-bit usize addition pos + 4 + nal_size)
        let mut sample = vec![0xFF, 0xFF, 0xFF, 0xFC, (19 << 1), 0x01, 0xAA, 0xBB];
        let mut rpu_out = [0u8; 64];
        let orig_len = sample.len();
        let (filtered_len, rpu_len) =
            filter_hevc_sample_in_place(&mut sample, orig_len, 4, true, true, false, &mut rpu_out);
        assert_eq!(filtered_len, orig_len);
        assert_eq!(rpu_len, 0);
    }
}
