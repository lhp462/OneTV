//! OneTV Unified Native Rust Core (`libonetv_dovi.so`)
//!
//! Exports three zero-GC, high-throughput native subsystems for Android TV (ARM64 / ARMv7):
//! 1. `dovi`   — Zero-copy DirectByteBuffer HEVC NAL filter (`memchr` SIMD Annex-B + HVCC),
//!               official `dolby_vision` 3.4 CM v2.9/v4.0 RPU parser, P7->P8.1 Mode-2 converter,
//!               and real 1D Polynomial + 3D MMR LUT builder.
//! 2. `audio`  — Zero-copy DirectByteBuffer multi-channel PCM16 -> 2.0 Stereo downmixer with
//!               7-tap Half-Band FIR anti-aliasing decimation for 88.2/96/176.4/192 kHz streams.
//! 3. `pinyin` — Off-heap 20,992-Hanzi Chinese Pinyin + Polyphone + English Acronym search engine
//!               with sub-millisecond query latency and zero JVM heap bloat.

pub mod audio;
pub mod dovi;
pub mod pinyin;

use jni::objects::{JByteArray, JClass, JFloatArray, JIntArray, JObject, JObjectArray, JString};
use jni::sys::{jboolean, jint, jlong, jobjectArray, JNI_TRUE};
use jni::JNIEnv;
use std::collections::HashSet;

// ============================================================================
// 1. Dolby Vision HEVC Filter & RPU Parser JNI Exports
// ============================================================================

#[no_mangle]
pub extern "system" fn Java_com_onetv_core_player_dv_NativeDoviBridge_nativeFilterHevcDirectBufferInPlace(
    env: JNIEnv,
    _class: JClass,
    sample_direct_buf: JObject,
    sample_length: jint,
    nal_length_size: jint,
    strip_rpu: jboolean,
    strip_el: jboolean,
    convert_p7_to_p81: jboolean,
    rpu_out_direct_buf: JObject,
) -> jlong {
    let len = sample_length.max(0) as usize;
    if len < 4 {
        return len as jlong;
    }

    let sample_ptr = match env.get_direct_buffer_address((&sample_direct_buf).into()) {
        Ok(p) if !p.is_null() => p,
        _ => return len as jlong,
    };
    let sample_cap = env
        .get_direct_buffer_capacity((&sample_direct_buf).into())
        .unwrap_or(0);
    if sample_cap < len {
        return len as jlong;
    }

    let rpu_ptr = env
        .get_direct_buffer_address((&rpu_out_direct_buf).into())
        .ok()
        .filter(|p| !p.is_null());
    let rpu_cap = env
        .get_direct_buffer_capacity((&rpu_out_direct_buf).into())
        .unwrap_or(0);

    let sample_slice = unsafe { std::slice::from_raw_parts_mut(sample_ptr, sample_cap) };
    let mut fallback_rpu = [0u8; 0];
    let rpu_slice = match rpu_ptr {
        Some(p) if rpu_cap > 0 => unsafe { std::slice::from_raw_parts_mut(p, rpu_cap) },
        _ => &mut fallback_rpu[..],
    };

    let (filtered_len, rpu_len) = dovi::filter_hevc_sample_in_place(
        sample_slice,
        len,
        nal_length_size.clamp(1, 4) as usize,
        strip_rpu == JNI_TRUE,
        strip_el == JNI_TRUE,
        convert_p7_to_p81 == JNI_TRUE,
        rpu_slice,
    );

    ((rpu_len as i64) << 32) | (filtered_len as i64 & 0xFFFF_FFFF)
}

#[no_mangle]
pub extern "system" fn Java_com_onetv_core_player_dv_NativeDoviBridge_nativeFilterHevcSampleInPlace(
    env: JNIEnv,
    _class: JClass,
    sample_buffer: JByteArray,
    sample_length: jint,
    nal_length_size: jint,
    strip_rpu: jboolean,
    strip_el: jboolean,
    convert_p7_to_p81: jboolean,
    rpu_out_buffer: JByteArray,
) -> jlong {
    let len = sample_length.max(0) as usize;
    if len < 4 {
        return len as jlong;
    }

    let mut local_buf = vec![0u8; len + 512];
    if env
        .get_byte_array_region(&sample_buffer, 0, unsafe {
            std::slice::from_raw_parts_mut(local_buf.as_mut_ptr() as *mut i8, len)
        })
        .is_err()
    {
        return len as jlong;
    }

    let rpu_cap = env.get_array_length(&rpu_out_buffer).unwrap_or(0).max(0) as usize;
    let mut rpu_scratch = vec![0u8; rpu_cap.min(65536)];

    let (filtered_len, rpu_len) = dovi::filter_hevc_sample_in_place(
        &mut local_buf,
        len,
        nal_length_size.clamp(1, 4) as usize,
        strip_rpu == JNI_TRUE,
        strip_el == JNI_TRUE,
        convert_p7_to_p81 == JNI_TRUE,
        &mut rpu_scratch,
    );

    let arr_cap = env.get_array_length(&sample_buffer).unwrap_or(0).max(0) as usize;
    let write_len = filtered_len.min(arr_cap);
    if write_len > 0 && (write_len != len || convert_p7_to_p81 == JNI_TRUE) {
        let _ = env.set_byte_array_region(&sample_buffer, 0, unsafe {
            std::slice::from_raw_parts(local_buf.as_ptr() as *const i8, write_len)
        });
    }

    if rpu_len > 0 && rpu_len <= rpu_scratch.len() {
        let _ = env.set_byte_array_region(&rpu_out_buffer, 0, unsafe {
            std::slice::from_raw_parts(rpu_scratch.as_ptr() as *const i8, rpu_len)
        });
    }

    ((rpu_len as i64) << 32) | (write_len as i64 & 0xFFFF_FFFF)
}

#[no_mangle]
pub extern "system" fn Java_com_onetv_core_player_dv_NativeDoviBridge_nativeResetRpuSession(
    _env: JNIEnv,
    _class: JClass,
) {
    dovi::reset_rpu_session();
}

#[no_mangle]
pub extern "system" fn Java_com_onetv_core_player_dv_NativeDoviBridge_nativeParseRpuDirect(
    env: JNIEnv,
    _class: JClass,
    rpu_direct_buf: JObject,
    rpu_length: jint,
    lut_rgb_out: JFloatArray,
    mmr_row_out: JFloatArray,
    meta_out_floats: JFloatArray,
    flags_out_ints: JIntArray,
) -> jint {
    let len = rpu_length.max(0) as usize;
    if len < 4 {
        return -1;
    }
    let ptr = match env.get_direct_buffer_address((&rpu_direct_buf).into()) {
        Ok(p) if !p.is_null() => p,
        _ => return -1,
    };
    let cap = env
        .get_direct_buffer_capacity((&rpu_direct_buf).into())
        .unwrap_or(0);
    if cap < len {
        return -1;
    }

    let meta_cap = env.get_array_length(&meta_out_floats).unwrap_or(0).max(0) as usize;
    let flags_cap = env.get_array_length(&flags_out_ints).unwrap_or(0).max(0) as usize;
    let lut_cap = env.get_array_length(&lut_rgb_out).unwrap_or(0).max(0) as usize;
    let mmr_cap = env.get_array_length(&mmr_row_out).unwrap_or(0).max(0) as usize;
    if meta_cap < 28 || flags_cap < 8 || lut_cap < dovi::LUT_SIZE * 3 || mmr_cap < dovi::LUT_SIZE * 4 {
        return -1;
    }

    let raw_rpu = unsafe { std::slice::from_raw_parts(ptr, len) };
    let mut meta = [0.0f32; 28];
    let mut flags = [0i32; 8];
    let mut jni_write_ok = true;

    let status = dovi::parse_rpu_with_callback(raw_rpu, &mut meta, &mut flags, |lut_rgb, mmr_opt| {
        if env
            .set_float_array_region(&lut_rgb_out, 0, &lut_rgb[..dovi::LUT_SIZE * 3])
            .is_err()
        {
            jni_write_ok = false;
            return;
        }
        if let Some(mmr) = mmr_opt {
            if env
                .set_float_array_region(&mmr_row_out, 0, &mmr[..dovi::LUT_SIZE * 4])
                .is_err()
            {
                jni_write_ok = false;
            }
        }
    });
    if status < 0 || !jni_write_ok {
        return if status < 0 { status } else { -4 };
    }

    if env.set_float_array_region(&meta_out_floats, 0, &meta).is_err() {
        return -4;
    }
    if env.set_int_array_region(&flags_out_ints, 0, &flags).is_err() {
        return -4;
    }
    1
}

// ============================================================================
// 2. Zero-Copy Stereo Downmix + Half-Band FIR Anti-Aliasing JNI Export
// ============================================================================

#[no_mangle]
pub extern "system" fn Java_com_onetv_core_player_dv_NativeDoviBridge_nativeDownmixPcm16Direct(
    env: JNIEnv,
    _class: JClass,
    in_direct_buf: JObject,
    in_pos: jint,
    in_limit: jint,
    out_direct_buf: JObject,
    out_capacity: jint,
    input_channels: jint,
    decim_factor: jint,
    state_floats: JFloatArray,
) -> jlong {
    let pos = in_pos.max(0) as usize;
    let limit = in_limit.max(0) as usize;
    let out_cap = out_capacity.max(0) as usize;
    if limit <= pos || out_cap < 4 || input_channels <= 0 || decim_factor <= 0 {
        return 0;
    }

    let in_ptr = match env.get_direct_buffer_address((&in_direct_buf).into()) {
        Ok(p) if !p.is_null() => p,
        _ => return -1,
    };
    let in_cap = env
        .get_direct_buffer_capacity((&in_direct_buf).into())
        .unwrap_or(0);
    let out_ptr = match env.get_direct_buffer_address((&out_direct_buf).into()) {
        Ok(p) if !p.is_null() => p,
        _ => return -1,
    };
    let real_out_cap = env
        .get_direct_buffer_capacity((&out_direct_buf).into())
        .unwrap_or(0);

    if limit > in_cap || out_cap > real_out_cap {
        return -1;
    }

    let state_cap = env.get_array_length(&state_floats).unwrap_or(0).max(0) as usize;
    if state_cap < 32 {
        return -1;
    }

    let mut state = [0.0f32; 32];
    if env.get_float_array_region(&state_floats, 0, &mut state).is_err() {
        return -1;
    }

    let in_slice = unsafe { std::slice::from_raw_parts(in_ptr.add(pos), limit - pos) };
    let out_slice = unsafe { std::slice::from_raw_parts_mut(out_ptr, out_cap) };

    let (consumed, written) = audio::process_pcm16_stereo_downmix(
        in_slice,
        out_slice,
        input_channels as usize,
        decim_factor as usize,
        &mut state,
    );

    let _ = env.set_float_array_region(&state_floats, 0, &state);
    ((consumed as i64) << 32) | (written as i64 & 0xFFFF_FFFF)
}

// ============================================================================
// 3. Off-Heap 20k-Hanzi Pinyin & English Acronym Search Engine JNI Exports
// ============================================================================

#[no_mangle]
pub extern "system" fn Java_com_onetv_core_player_dv_NativeDoviBridge_nativeSearchIngestBatch(
    env: JNIEnv,
    _class: JClass,
    tsv_utf8_bytes: JByteArray,
) -> jint {
    let raw = match env.convert_byte_array(&tsv_utf8_bytes) {
        Ok(b) => b,
        Err(_) => return -1,
    };
    let tsv = String::from_utf8_lossy(&raw);
    match pinyin::GLOBAL_SEARCH_INDEX.write() {
        Ok(mut guard) => guard.ingest_tsv_batch(&tsv) as jint,
        Err(_) => -1,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_onetv_core_player_dv_NativeDoviBridge_nativeSearchQuery(
    mut env: JNIEnv,
    _class: JClass,
    query: JString,
    filter_server_id: JString,
    allowed_servers_tsv: JString,
    limit: jint,
) -> jobjectArray {
    let q_str: String = match env.get_string(&query) {
        Ok(s) => s.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let filter_str: Option<String> = if filter_server_id.is_null() {
        None
    } else {
        env.get_string(&filter_server_id)
            .ok()
            .map(String::from)
            .filter(|s| !s.is_empty())
    };
    let allowed_raw: Option<String> = if allowed_servers_tsv.is_null() {
        None
    } else {
        env.get_string(&allowed_servers_tsv)
            .ok()
            .map(String::from)
            .filter(|s| !s.is_empty())
    };

    let allowed_set: Option<HashSet<&str>> = allowed_raw
        .as_deref()
        .map(|s| s.split('\t').filter(|t| !t.is_empty()).collect());

    let hits = match pinyin::GLOBAL_SEARCH_INDEX.read() {
        Ok(guard) => guard.query(
            &q_str,
            filter_str.as_deref(),
            allowed_set.as_ref(),
            limit.max(0) as usize,
        ),
        Err(_) => Vec::new(),
    };

    let string_class = match env.find_class("java/lang/String") {
        Ok(c) => c,
        Err(_) => return std::ptr::null_mut(),
    };
    let empty_str = match env.new_string("") {
        Ok(s) => s,
        Err(_) => return std::ptr::null_mut(),
    };
    let out_arr: JObjectArray = match env.new_object_array(hits.len() as i32, string_class, empty_str) {
        Ok(a) => a,
        Err(_) => return std::ptr::null_mut(),
    };

    for (idx, item) in hits.iter().enumerate() {
        if let Ok(js) = env.new_string(item) {
            let _ = env.set_object_array_element(&out_arr, idx as i32, js);
        }
    }
    out_arr.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_com_onetv_core_player_dv_NativeDoviBridge_nativeSearchScoreCachedOrCompute(
    mut env: JNIEnv,
    _class: JClass,
    server_id: JString,
    item_id: JString,
    title: JString,
    orig_title: JString,
    query: JString,
) -> jint {
    let srv: String = env.get_string(&server_id).map(String::from).unwrap_or_default();
    let iid: String = env.get_string(&item_id).map(String::from).unwrap_or_default();
    let t: String = env.get_string(&title).map(String::from).unwrap_or_default();
    let ot: String = env.get_string(&orig_title).map(String::from).unwrap_or_default();
    let q: String = env.get_string(&query).map(String::from).unwrap_or_default();

    match pinyin::GLOBAL_SEARCH_INDEX.read() {
        Ok(guard) => guard.score_cached_or_compute(&srv, &iid, &t, &ot, &q),
        Err(_) => pinyin::score_single(&t, &ot, &q),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_onetv_core_player_dv_NativeDoviBridge_nativeSearchRemoveServer(
    mut env: JNIEnv,
    _class: JClass,
    server_id: JString,
) -> jint {
    let srv: String = match env.get_string(&server_id) {
        Ok(s) => s.into(),
        Err(_) => return -1,
    };
    match pinyin::GLOBAL_SEARCH_INDEX.write() {
        Ok(mut guard) => guard.remove_server(&srv) as jint,
        Err(_) => -1,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_onetv_core_player_dv_NativeDoviBridge_nativeSearchClear(
    _env: JNIEnv,
    _class: JClass,
) {
    if let Ok(mut guard) = pinyin::GLOBAL_SEARCH_INDEX.write() {
        guard.clear();
    }
}
