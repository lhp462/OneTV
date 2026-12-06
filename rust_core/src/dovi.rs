//! Zero-Copy HEVC Bitstream Filter (Annex-B SIMD + HVCC Length-Prefixed),
//! Stateful Per-Session `dolby_vision` 3.4 RPU Parser (CM v2.9 + CM v4.0),
//! Profile 7 FEL/MEL -> Profile 8.1 Mode-2 Converter,
//! and Real 1D Polynomial + 8-Piece 3D MMR GPU LUT Evaluator.

use dolby_vision::rpu::dovi_rpu::DoviRpu;
use dolby_vision::rpu::extension_metadata::blocks::ExtMetadataBlock;
use dolby_vision::rpu::rpu_data_mapping::DoviMappingMethod;
use dolby_vision::rpu::ConversionMode;
use memchr::memchr;
use std::collections::HashMap;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, LazyLock, Mutex};

pub const HEVC_NAL_RPU: u8 = 62;
pub const HEVC_NAL_EL: u8 = 63;
pub const LUT_SIZE: usize = 1024;
/// Dedicated 256x1 RGBA32F MMR texture (64 texels/channel * 3 channels = 192 <= 256, supports all 8 MMR pieces).
pub const MMR_TEXELS: usize = 256;
pub const MMR_FLOATS: usize = MMR_TEXELS * 4; // 1024 floats (4 KB)
const MAX_MMR_PIECES: usize = 8;
const MAX_PIVOTS: usize = 18;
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
        let nal_size =
            u32::from_be_bytes([buf[pos], buf[pos + 1], buf[pos + 2], buf[pos + 3]]) as usize;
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

/// Checks if `buf[0..len]` begins with an Annex-B start code (`00 00 00 01`, `00 00 01`,
/// or H.265 legal `leading_zero_8bits` such as `00 00 00 00 01`).
#[inline]
pub fn looks_like_annex_b(buf: &[u8], len: usize) -> bool {
    if len < 4 || buf[0] != 0 || buf[1] != 0 {
        return false;
    }
    if buf[2] == 1 {
        // Distinguish 3-byte Annex-B [00 00 01] from 4-byte HVCC length [00 00 01 XX] (256..511 bytes)
        if is_valid_hvcc_chain_4(buf, len) {
            return false;
        }
        return (buf[3] & 0x80) == 0;
    }
    if buf[2] == 0 {
        if buf[3] == 1 {
            return true;
        }
        if buf[3] == 0 {
            // nal_size == 0 is never valid HVCC; allow legal leading_zero_8bits before start code
            let mut z = 4usize;
            while z < len && buf[z] == 0 {
                z += 1;
            }
            if z < len && buf[z] == 1 && z + 1 < len {
                return (buf[z + 1] & 0x80) == 0;
            }
        }
    }
    false
}

/// SIMD-accelerated Annex-B start code scanner using `memchr(0x01, ...)`.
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

/// Converts a Profile 7 UNSPEC62 NALU (`[b0, b1, 0x19, ...]`) to Profile 8.1 Mode-2 while
/// supporting arbitrary `nuh_temporal_id_plus1` (e.g. `[0x7C, 0x02]`) and preserving original header bytes.
fn try_convert_p7_nalu_to_p81(nalu_slice: &[u8]) -> Option<Vec<u8>> {
    if nalu_slice.len() < 4 {
        return None;
    }
    let b0 = nalu_slice[0];
    let b1 = nalu_slice[1];
    // Strip the 2-byte HEVC NAL header so `parse_unspec62_nalu` doesn't reject non-1 temporal_id
    let payload = &nalu_slice[2..];
    let mut dovi_rpu = DoviRpu::parse_unspec62_nalu(payload)
        .or_else(|_| DoviRpu::parse_rpu(payload))
        .ok()?;
    dovi_rpu.convert_with_mode(ConversionMode::To81).ok()?;
    let mut rewritten = dovi_rpu.write_hevc_unspec62_nalu().ok()?;
    if rewritten.len() >= 2 {
        rewritten[0] = b0;
        rewritten[1] = b1;
    }
    Some(rewritten)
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
    let mut parsed_any_nal = false;

    while pos <= active_end.saturating_sub(nal_len_sz) {
        let mut nal_size = 0usize;
        for k in 0..nal_len_sz {
            nal_size = (nal_size << 8) | (buf[pos + k] as usize);
        }
        let nal_start = pos + nal_len_sz;
        if nal_size == 0 || nal_size > active_end.saturating_sub(nal_start) {
            if !parsed_any_nal {
                return (active_end, rpu_len);
            }
            break;
        }
        parsed_any_nal = true;

        let nal_end = nal_start + nal_size;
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
                    let new_nal_len = rewritten.len();
                    let fits_prefix = nal_len_sz >= 4 || new_nal_len < (1usize << (nal_len_sz * 8));
                    if fits_prefix {
                        if let Some(needed_end) = out_pos
                            .checked_add(nal_len_sz)
                            .and_then(|v| v.checked_add(new_nal_len))
                        {
                            if needed_end <= nal_end {
                                write_nal_length(&mut buf[out_pos..out_pos + nal_len_sz], new_nal_len);
                                buf[out_pos + nal_len_sz..needed_end].copy_from_slice(&rewritten);
                                out_pos = needed_end;
                                pos = nal_end;
                                continue;
                            } else {
                                let grow = needed_end - nal_end;
                                if let Some(new_active_end) = active_end.checked_add(grow) {
                                    if new_active_end <= buf.len() {
                                        buf.copy_within(nal_end..active_end, nal_end + grow);
                                        active_end = new_active_end;
                                        write_nal_length(
                                            &mut buf[out_pos..out_pos + nal_len_sz],
                                            new_nal_len,
                                        );
                                        buf[out_pos + nal_len_sz..needed_end]
                                            .copy_from_slice(&rewritten);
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

    let final_len = if parsed_any_nal { out_pos } else { active_end };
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
    let mut parsed_any_nal = false;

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
            parsed_any_nal = true;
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
                        if let Some(needed_end) = out_pos
                            .checked_add(sc_len)
                            .and_then(|v| v.checked_add(new_len))
                        {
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
                                if let Some(new_active_end) = active_end.checked_add(grow) {
                                    if new_active_end <= buf.len() {
                                        buf.copy_within(nal_end..active_end, nal_end + grow);
                                        active_end = new_active_end;
                                        if out_pos != sc_start {
                                            buf.copy_within(sc_start..sc_start + sc_len, out_pos);
                                        }
                                        buf[out_pos + sc_len..needed_end]
                                            .copy_from_slice(&rewritten);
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

    let final_len = if parsed_any_nal { out_pos } else { active_end };
    (final_len, rpu_len)
}

// ============================================================================
// Per-Session Stateful Dolby Vision RPU Parser -> Real 1D Poly + 8-Piece 3D MMR
// ============================================================================

struct CachedCurve {
    sig: u64,
    lut_rgb: Vec<f32>,            // 1024 * 3
    is_identity: bool,
    mmr_flags: [i32; 3],
    mmr_packed: Option<Vec<f32>>, // 256 * 4 when any mmr_flags[c] == 1
}

struct RpuSessionState {
    last_emitted_sig: u64,
    vdr_id_cache: HashMap<u64, Arc<CachedCurve>>,
    sig_cache: HashMap<u64, Arc<CachedCurve>>,
    last_curve: Option<Arc<CachedCurve>>,
    last_bl_bit_depth: u32,
    last_coef_type: u8,
    last_coef_denom: u32,
    last_compressed_dm: bool,
    last_vdr_rpu_id: u64,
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
    last_l6_max_mdcv: f32,
    last_l6_max_cll: f32,
    last_l6_max_fall: f32,
}

impl RpuSessionState {
    fn new() -> Self {
        Self {
            last_emitted_sig: 0,
            vdr_id_cache: HashMap::with_capacity(16),
            sig_cache: HashMap::with_capacity(32),
            last_curve: None,
            last_bl_bit_depth: 10,
            last_coef_type: 0,
            last_coef_denom: 23,
            last_compressed_dm: false,
            last_vdr_rpu_id: 0,
            last_dm_valid: false,
            last_offset: [0.0, 0.5, 0.5],
            // Official Profile 5 IPTPQc2 -> LMS & Inverse Crosstalk C2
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
            last_l6_max_mdcv: 0.0,
            last_l6_max_cll: 0.0,
            last_l6_max_fall: 0.0,
        }
    }

    fn reset(&mut self) {
        *self = Self::new();
    }
}

static DEFAULT_DOVI_SESSION: LazyLock<Arc<Mutex<RpuSessionState>>> =
    LazyLock::new(|| Arc::new(Mutex::new(RpuSessionState::new())));

static NEXT_SESSION_ID: AtomicI64 = AtomicI64::new(1);
static SESSION_REGISTRY: LazyLock<Mutex<HashMap<i64, Arc<Mutex<RpuSessionState>>>>> =
    LazyLock::new(|| Mutex::new(HashMap::with_capacity(8)));

pub fn create_rpu_session() -> i64 {
    let id = NEXT_SESSION_ID.fetch_add(1, Ordering::Relaxed).max(1);
    if let Ok(mut reg) = SESSION_REGISTRY.lock() {
        // Evict only the oldest session handle if leaked sessions ever hit the cap
        while reg.len() >= 64 {
            if let Some(&oldest_id) = reg.keys().min() {
                reg.remove(&oldest_id);
            } else {
                break;
            }
        }
        reg.insert(id, Arc::new(Mutex::new(RpuSessionState::new())));
        id
    } else {
        0
    }
}

pub fn destroy_rpu_session(handle: i64) {
    if handle <= 0 {
        return;
    }
    if let Ok(mut reg) = SESSION_REGISTRY.lock() {
        reg.remove(&handle);
    }
}

fn lookup_session(handle: i64) -> Arc<Mutex<RpuSessionState>> {
    if handle > 0 {
        if let Ok(reg) = SESSION_REGISTRY.lock() {
            if let Some(sess) = reg.get(&handle) {
                return Arc::clone(sess);
            }
        }
    }
    Arc::clone(&DEFAULT_DOVI_SESSION)
}

pub fn reset_rpu_session() {
    reset_rpu_session_handle(0);
}

pub fn reset_rpu_session_handle(handle: i64) {
    let sess = lookup_session(handle);
    if let Ok(mut guard) = sess.lock() {
        guard.reset();
    };
}

/// Parses a raw Dolby Vision RPU payload into caller slices (default session handle = 0).
pub fn parse_rpu_direct(
    raw_rpu: &[u8],
    lut_rgb_out: &mut [f32], // len >= 1024 * 3
    mmr_row_out: &mut [f32], // len >= 256 * 4
    meta_out: &mut [f32],    // len >= 28 (optional 31 for Level 6 MDCV/MaxCLL/MaxFALL)
    flags_out: &mut [i32],   // len >= 8 (optional 12 for seq header sync)
) -> i32 {
    if lut_rgb_out.len() < LUT_SIZE * 3
        || mmr_row_out.len() < MMR_FLOATS
        || meta_out.len() < 28
        || flags_out.len() < 8
    {
        return -1;
    }
    parse_rpu_with_callback_for_session(0, raw_rpu, meta_out, flags_out, |lut_rgb, mmr_opt| {
        lut_rgb_out[..LUT_SIZE * 3].copy_from_slice(&lut_rgb[..LUT_SIZE * 3]);
        if let Some(mmr) = mmr_opt {
            mmr_row_out[..MMR_FLOATS].copy_from_slice(&mmr[..MMR_FLOATS]);
        }
        true
    })
}

/// Backward-compatible wrapper using default session handle = 0.
pub fn parse_rpu_with_callback<F>(
    raw_rpu: &[u8],
    meta_out: &mut [f32],
    flags_out: &mut [i32],
    on_lut_changed: F,
) -> i32
where
    F: FnOnce(&[f32], Option<&[f32]>) -> bool,
{
    parse_rpu_with_callback_for_session(0, raw_rpu, meta_out, flags_out, on_lut_changed)
}

/// Zero-allocation RPU parser for hot JNI frame paths: uses `Arc<CachedCurve>` (0 deep clones)
/// and invokes `on_lut_changed` ONLY when the curve signature actually changes.
/// Only advances `last_emitted_sig` when `on_lut_changed` returns `true`.
pub fn parse_rpu_with_callback_for_session<F>(
    session_handle: i64,
    raw_rpu: &[u8],
    meta_out: &mut [f32],
    flags_out: &mut [i32],
    on_lut_changed: F,
) -> i32
where
    F: FnOnce(&[f32], Option<&[f32]>) -> bool,
{
    if raw_rpu.len() < 4 || meta_out.len() < 28 || flags_out.len() < 8 {
        return -1;
    }

    let rpu = match DoviRpu::parse_unspec62_nalu(raw_rpu).or_else(|_| DoviRpu::parse_rpu(raw_rpu)) {
        Ok(r) => r,
        Err(_) => return -2,
    };

    let sess = lookup_session(session_handle);
    let mut state = match sess.lock() {
        Ok(g) => g,
        Err(_) => return -3,
    };

    let bl_depth = if rpu.header.vdr_seq_info_present_flag {
        let d = (rpu.header.bl_bit_depth_minus8 as u32 + 8).clamp(8, 16);
        state.last_bl_bit_depth = d;
        state.last_coef_type = rpu.header.coefficient_data_type;
        state.last_coef_denom = rpu.header.coefficient_log2_denom_length.max(1);
        d
    } else {
        state.last_bl_bit_depth
    };

    // 1. Resolve or evaluate 1D Polynomial + 3D MMR mapping curve (zero deep-clone via Arc)
    let resolved_curve: Option<Arc<CachedCurve>> = if rpu.header.use_prev_vdr_rpu_flag {
        state.last_vdr_rpu_id = rpu.header.prev_vdr_rpu_id;
        state
            .vdr_id_cache
            .get(&rpu.header.prev_vdr_rpu_id)
            .cloned()
            .or_else(|| state.last_curve.clone())
    } else if let Some(ref mapping) = rpu.rpu_data_mapping {
        let coef_type = state.last_coef_type;
        let coef_denom = state.last_coef_denom;
        let built = build_mapping_curve(
            mapping,
            bl_depth,
            coef_type,
            coef_denom,
            &mut state.sig_cache,
        );
        if state.vdr_id_cache.len() >= 32 {
            state.vdr_id_cache.clear();
        }
        state.last_vdr_rpu_id = mapping.vdr_rpu_id;
        state
            .vdr_id_cache
            .insert(mapping.vdr_rpu_id, Arc::clone(&built));
        state.last_curve = Some(Arc::clone(&built));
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
            if !on_lut_changed(&curve.lut_rgb, curve.mmr_packed.as_deref()) {
                return -4;
            }
            state.last_emitted_sig = curve.sig;
            lut_changed = 1;
        }
    }

    // 2. Extract DM metadata (matrices, offsets, CM v2.9 / CM v4.0 Level 1 peak/avg luminance)
    let mut scene_refresh = 0i32;
    if let Some(ref dm) = rpu.vdr_dm_data {
        scene_refresh = if dm.scene_refresh_flag > 0 { 1 } else { 0 };
        state.last_compressed_dm = dm.compressed;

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

        if let Some(ExtMetadataBlock::Level1(l1)) = dm.get_block(1) {
            state.last_scene_min_pq = l1.min_pq as f32;
            state.last_scene_max_pq = l1.max_pq as f32;
            state.last_scene_avg_pq = l1.avg_pq as f32;
        }
        if let Some(ExtMetadataBlock::Level6(l6)) = dm.get_block(6) {
            if (100..=10000).contains(&l6.max_display_mastering_luminance) {
                state.last_l6_max_mdcv = l6.max_display_mastering_luminance as f32;
            }
            if (100..=10000).contains(&l6.max_content_light_level) {
                state.last_l6_max_cll = l6.max_content_light_level as f32;
            }
            if (10..=10000).contains(&l6.max_frame_average_light_level) {
                state.last_l6_max_fall = l6.max_frame_average_light_level as f32;
            }
            if !state.last_dm_valid && l6.max_display_mastering_luminance > 0 {
                let (s_min, s_max) = l6.source_meta_from_l6();
                state.last_source_min_pq = s_min as f32;
                state.last_source_max_pq = s_max as f32;
            }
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
    if meta_out.len() >= 31 {
        meta_out[28] = state.last_l6_max_mdcv;
        meta_out[29] = state.last_l6_max_cll;
        meta_out[30] = state.last_l6_max_fall;
    }

    flags_out[0] = rpu.dovi_profile as i32;
    flags_out[1] = scene_refresh;
    flags_out[2] = is_identity;
    flags_out[3] = lut_changed;
    flags_out[4] = mmr_flags[0];
    flags_out[5] = mmr_flags[1];
    flags_out[6] = mmr_flags[2];
    flags_out[7] = has_mmr;
    if flags_out.len() >= 12 {
        flags_out[8] = state.last_coef_type as i32;
        flags_out[9] = state.last_coef_denom as i32;
        flags_out[10] = if state.last_compressed_dm { 1 } else { 0 };
        flags_out[11] = state.last_vdr_rpu_id.min(i32::MAX as u64) as i32;
    }

    1
}

/// Zero-allocation signature check before computing any LUT/MMR arrays.
fn compute_mapping_signature(
    mapping: &dolby_vision::rpu::rpu_data_mapping::RpuDataMapping,
    bl_depth: u32,
    coef_type: u8,
    coef_denom: u32,
) -> u64 {
    let mut sig = FNV_OFFSET;
    fnv_mix(&mut sig, bl_depth as u64);
    fnv_mix(&mut sig, coef_type as u64);
    fnv_mix(&mut sig, coef_denom as u64);

    for cmp in 0..3 {
        let curve = &mapping.curves[cmp];
        let mut acc: u32 = 0;
        for &delta in &curve.pivots {
            acc = acc.saturating_add(delta as u32);
            fnv_mix(&mut sig, acc as u64);
        }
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
    sig
}

fn build_mapping_curve(
    mapping: &dolby_vision::rpu::rpu_data_mapping::RpuDataMapping,
    bl_depth: u32,
    coef_type: u8,
    coef_denom: u32,
    sig_cache: &mut HashMap<u64, Arc<CachedCurve>>,
) -> Arc<CachedCurve> {
    // Fast zero-allocation cache check BEFORE building pivots or LUTs!
    let sig = compute_mapping_signature(mapping, bl_depth, coef_type, coef_denom);
    if let Some(cached) = sig_cache.get(&sig) {
        return Arc::clone(cached);
    }

    let max_bl = ((1u32 << bl_depth.clamp(8, 16)) - 1) as f32;
    let mut norm_pivots = [[0.0f32; MAX_PIVOTS]; 3];
    let mut pivot_lens = [0usize; 3];

    for cmp in 0..3 {
        let curve = &mapping.curves[cmp];
        let mut acc: u32 = 0;
        let mut cnt = 0usize;
        for &delta in curve.pivots.iter().take(MAX_PIVOTS) {
            acc = acc.saturating_add(delta as u32);
            norm_pivots[cmp][cnt] = (acc as f32 / max_bl).clamp(0.0, 1.0);
            cnt += 1;
        }
        if cnt < 2 {
            norm_pivots[cmp][0] = 0.0;
            norm_pivots[cmp][1] = 1.0;
            cnt = 2;
        }
        pivot_lens[cmp] = cnt;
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

        let pivots = &norm_pivots[cmp][..pivot_lens[cmp]];
        let num_pieces = pivots.len().saturating_sub(1).max(1);
        let mut piece_coeffs = [[0.0f32, 1.0f32, 0.0f32]; MAX_PIVOTS];

        if let Some(ref poly) = curve.polynomial {
            for p in 0..num_pieces.min(poly.poly_order_minus1.len()).min(MAX_PIVOTS) {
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
            // Strict < 0.5 of a 10-bit code step (0.0004) so subtle RPU reshaping curves are never skipped
            if (lut_rgb[base] - x).abs() > 0.0004
                || (lut_rgb[base + 1] - x).abs() > 0.0004
                || (lut_rgb[base + 2] - x).abs() > 0.0004
            {
                is_identity = false;
                break;
            }
        }
    }

    // Pack full 8-piece 3D MMR coefficients into dedicated 256x1 RGBA32F layout (1024 floats = 4 KB):
    // Per channel stride = 64 RGBA texels:
    //   Texel +0: (numPieces, piv0, piv1, piv2)
    //   Texel +1: (piv3, piv4, piv5, piv6)
    //   Texel +2: (piv7, piv8, 0, 0)
    //   Piece p (0..8) at texel (3 + p * 7) .. (3 + p * 7 + 6) -> max texel 58 < 64!
    let mmr_packed = if any_mmr {
        let mut row = vec![0.0f32; MMR_FLOATS];
        for cmp in 0..3 {
            if mmr_flags[cmp] == 0 {
                continue;
            }
            let Some(ref mmr) = mapping.curves[cmp].mmr else {
                continue;
            };
            let pivots = &norm_pivots[cmp][..pivot_lens[cmp]];
            let capped_pieces = pivots
                .len()
                .saturating_sub(1)
                .clamp(1, MAX_MMR_PIECES)
                .min(mmr.mmr_order_minus1.len());
            let ch_base = cmp * 64 * 4;

            // Texel +0
            row[ch_base] = capped_pieces as f32;
            row[ch_base + 1] = *pivots.first().unwrap_or(&0.0);
            row[ch_base + 2] = *pivots.get(1).unwrap_or(&1.0);
            row[ch_base + 3] = *pivots.get(2).unwrap_or(&1.0);
            // Texel +1
            row[ch_base + 4] = *pivots.get(3).unwrap_or(&1.0);
            row[ch_base + 5] = *pivots.get(4).unwrap_or(&1.0);
            row[ch_base + 6] = *pivots.get(5).unwrap_or(&1.0);
            row[ch_base + 7] = *pivots.get(6).unwrap_or(&1.0);
            // Texel +2
            row[ch_base + 8] = *pivots.get(7).unwrap_or(&1.0);
            row[ch_base + 9] = *pivots.get(8).unwrap_or(&1.0);

            for p in 0..capped_pieces {
                let order = (mmr.mmr_order_minus1[p] as usize + 1).clamp(1, 3);
                let c0 = decode_coef(
                    coef_type,
                    coef_denom,
                    *mmr.mmr_constant_int.get(p).unwrap_or(&0),
                    *mmr.mmr_constant.get(p).unwrap_or(&0),
                );
                let p_float = ch_base + (3 + p * 7) * 4;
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

    let built = Arc::new(CachedCurve {
        sig,
        lut_rgb,
        is_identity,
        mmr_flags,
        mmr_packed,
    });

    if sig_cache.len() >= 32 {
        sig_cache.clear();
    }
    sig_cache.insert(sig, Arc::clone(&built));
    built
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_annex_b_simd_strip_rpu_and_el() {
        let mut sample = vec![
            0x00, 0x00, 0x00, 0x01, (19 << 1), 0x01, 0xAA, 0xBB,
            0x00, 0x00, 0x01, (63 << 1), 0x01, 0xCC, 0xDD,
            0x00, 0x00, 0x00, 0x01, (62 << 1), 0x01, 0x19, 0x08, 0x09, 0xFE,
        ];
        let mut rpu_out = [0u8; 64];
        let orig_len = sample.len();
        let (filtered_len, rpu_len) =
            filter_hevc_sample_in_place(&mut sample, orig_len, 4, true, true, false, &mut rpu_out);

        assert_eq!(filtered_len, 8);
        assert_eq!(
            &sample[..8],
            &[0x00, 0x00, 0x00, 0x01, (19 << 1), 0x01, 0xAA, 0xBB]
        );
        assert_eq!(rpu_len, 4);
        assert_eq!(&rpu_out[..4], &[0x19, 0x08, 0x09, 0xFE]);
    }

    #[test]
    fn test_annex_b_with_leading_zero_8bits() {
        // H.265 legal leading_zero_8bits before 4-byte start code: 00 00 00 00 01
        let mut sample = vec![
            0x00, 0x00, 0x00, 0x00, 0x01, (19 << 1), 0x01, 0xAA, 0xBB,
            0x00, 0x00, 0x00, 0x01, (62 << 1), 0x01, 0x19, 0x08, 0x09, 0xFE,
        ];
        assert!(looks_like_annex_b(&sample, sample.len()));
        let mut rpu_out = [0u8; 64];
        let orig_len = sample.len();
        let (filtered_len, rpu_len) =
            filter_hevc_sample_in_place(&mut sample, orig_len, 4, true, true, false, &mut rpu_out);
        assert_eq!(filtered_len, 8);
        assert_eq!(rpu_len, 4);
    }

    #[test]
    fn test_all_stripped_nals_returns_zero_length() {
        let mut sample = vec![
            0x00, 0x00, 0x00, 0x05, (62 << 1), 0x01, 0x19, 0x08, 0x99,
            0x00, 0x00, 0x00, 0x04, (63 << 1), 0x01, 0xAA, 0xBB,
        ];
        let mut rpu_out = [0u8; 64];
        let orig_len = sample.len();
        let (filtered_len, rpu_len) =
            filter_hevc_sample_in_place(&mut sample, orig_len, 4, true, true, false, &mut rpu_out);
        assert_eq!(filtered_len, 0);
        assert_eq!(rpu_len, 3);
    }

    #[test]
    fn test_hvcc_length_prefixed_strip_and_extract() {
        let mut sample = vec![
            0x00, 0x00, 0x00, 0x04, (19 << 1), 0x01, 0x11, 0x22,
            0x00, 0x00, 0x00, 0x05, (62 << 1), 0x01, 0x19, 0x22, 0x33,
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
        let mut sample = Vec::new();
        sample.extend_from_slice(&300u32.to_be_bytes());
        sample.push(19 << 1);
        sample.push(0x01);
        sample.resize(4 + 300, 0xAA);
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
        let mut sample = vec![0xFF, 0xFF, 0xFF, 0xFC, (19 << 1), 0x01, 0xAA, 0xBB];
        let mut rpu_out = [0u8; 64];
        let orig_len = sample.len();
        let (filtered_len, rpu_len) =
            filter_hevc_sample_in_place(&mut sample, orig_len, 4, true, true, false, &mut rpu_out);
        assert_eq!(filtered_len, orig_len);
        assert_eq!(rpu_len, 0);
    }

    #[test]
    fn test_per_session_isolation() {
        let s1 = create_rpu_session();
        let s2 = create_rpu_session();
        assert_ne!(s1, s2);
        {
            let lock1 = lookup_session(s1);
            lock1.lock().unwrap().last_bl_bit_depth = 12;
        }
        reset_rpu_session_handle(s2);
        {
            let lock1 = lookup_session(s1);
            assert_eq!(lock1.lock().unwrap().last_bl_bit_depth, 12);
        }
        destroy_rpu_session(s1);
        destroy_rpu_session(s2);
    }
}
