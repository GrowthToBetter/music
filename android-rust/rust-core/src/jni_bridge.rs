//! Standard JNI v1.6 C ABI bridge (zero external crate dependencies).
//! Works 100% standalone (Audius + SQLite + MediaStore + LRCLIB) AND optionally with PC server.

use crate::global_core;
use std::ffi::{c_char, c_void, CStr, CString};

pub type JNIEnvPtr = *mut *const *const c_void;
pub type JClass = *mut c_void;
pub type JString = *mut c_void;
pub type JBoolean = u8;
pub type JInt = i32;
pub type JLong = i64;

const JNI_TRUE: JBoolean = 1;

unsafe fn read_jstring(env: JNIEnvPtr, s: JString) -> String {
    if env.is_null() || s.is_null() {
        return String::new();
    }
    let vtable = *env;
    let get_chars: extern "C" fn(JNIEnvPtr, JString, *mut JBoolean) -> *const c_char =
        std::mem::transmute(*vtable.add(169));
    let rel_chars: extern "C" fn(JNIEnvPtr, JString, *const c_char) =
        std::mem::transmute(*vtable.add(170));

    let ptr = get_chars(env, s, std::ptr::null_mut());
    if ptr.is_null() {
        return String::new();
    }
    let out = CStr::from_ptr(ptr).to_string_lossy().into_owned();
    rel_chars(env, s, ptr);
    out
}

unsafe fn make_jstring(env: JNIEnvPtr, s: &str) -> JString {
    if env.is_null() {
        return std::ptr::null_mut();
    }
    let vtable = *env;
    let new_utf: extern "C" fn(JNIEnvPtr, *const c_char) -> JString =
        std::mem::transmute(*vtable.add(167));
    let sanitized: String = s.chars().map(|c| if c == '\0' { ' ' } else { c }).collect();
    match CString::new(sanitized) {
        Ok(cstr) => new_utf(env, cstr.as_ptr()),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_initServer(
    env: JNIEnvPtr,
    _cls: JClass,
    url: JString,
) {
    let base = read_jstring(env, url);
    if let Ok(mut core) = global_core().lock() {
        core.api.set_base_url(base);
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_ingestUserHistoryJson(
    env: JNIEnvPtr,
    _cls: JClass,
    raw_json: JString,
    now_ms: JLong,
) -> JInt {
    let raw = read_jstring(env, raw_json);
    global_core()
        .lock()
        .map(|mut c| c.ingest_user_history_json(&raw, now_ms.max(0) as u64) as JInt)
        .unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_ingestSearchHistoryJson(
    env: JNIEnvPtr,
    _cls: JClass,
    raw_json: JString,
) -> JInt {
    let raw = read_jstring(env, raw_json);
    global_core()
        .lock()
        .map(|mut c| c.ingest_search_history_json(&raw) as JInt)
        .unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_feedSmartPoolJson(
    env: JNIEnvPtr,
    _cls: JClass,
    raw_json: JString,
) -> JInt {
    let raw = read_jstring(env, raw_json);
    global_core()
        .lock()
        .map(|mut c| c.feed_smart_pool_json(&raw) as JInt)
        .unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_ingestTracksJson(
    env: JNIEnvPtr,
    _cls: JClass,
    raw_json: JString,
    sort: JString,
    year: JString,
) -> JString {
    let raw = read_jstring(env, raw_json);
    let s = read_jstring(env, sort);
    let y = read_jstring(env, year);
    let out = global_core()
        .lock()
        .map(|mut c| c.ingest_tracks_json(&raw, &s, &y))
        .unwrap_or_else(|_| r#"{"error":"lock"}"#.to_string());
    make_jstring(env, &out)
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_ingestAudiusJson(
    env: JNIEnvPtr,
    _cls: JClass,
    raw_json: JString,
    host: JString,
    sort: JString,
    year: JString,
) -> JString {
    let raw = read_jstring(env, raw_json);
    let h = read_jstring(env, host);
    let s = read_jstring(env, sort);
    let y = read_jstring(env, year);
    let out = global_core()
        .lock()
        .map(|mut c| c.ingest_audius_json(&raw, &h, &s, &y))
        .unwrap_or_else(|_| r#"{"error":"lock"}"#.to_string());
    make_jstring(env, &out)
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_appendAutoplayJson(
    env: JNIEnvPtr,
    _cls: JClass,
    raw_json: JString,
    is_audius: JBoolean,
    host: JString,
) -> JInt {
    let raw = read_jstring(env, raw_json);
    let h = read_jstring(env, host);
    global_core()
        .lock()
        .map(|mut c| c.append_autoplay_json(&raw, is_audius == JNI_TRUE, &h) as JInt)
        .unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_playFromLastList(
    env: JNIEnvPtr,
    _cls: JClass,
    index: JInt,
) -> JString {
    let out = global_core()
        .lock()
        .ok()
        .and_then(|mut c| c.play_from_last_list_json(index.max(0) as usize))
        .unwrap_or_else(|| "{}".to_string());
    make_jstring(env, &out)
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_nextTrack(
    env: JNIEnvPtr,
    _cls: JClass,
    from_auto_end: JBoolean,
) -> JString {
    let out = global_core()
        .lock()
        .ok()
        .and_then(|mut c| c.next_track_json(from_auto_end == JNI_TRUE))
        .unwrap_or_else(|| "{}".to_string());
    make_jstring(env, &out)
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_peekNextTrack(
    env: JNIEnvPtr,
    _cls: JClass,
) -> JString {
    let out = global_core()
        .lock()
        .ok()
        .and_then(|mut c| c.peek_next_track_json())
        .unwrap_or_else(|| "{}".to_string());
    make_jstring(env, &out)
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_prevTrack(
    env: JNIEnvPtr,
    _cls: JClass,
) -> JString {
    let out = global_core()
        .lock()
        .ok()
        .and_then(|mut c| c.prev_track_json())
        .unwrap_or_else(|| "{}".to_string());
    make_jstring(env, &out)
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_addLastTrackToQueue(
    _env: JNIEnvPtr,
    _cls: JClass,
    index: JInt,
    play_next: JBoolean,
) -> JBoolean {
    let ok = global_core()
        .lock()
        .ok()
        .map(|mut c| {
            if let Some(t) = c.last_tracks.get(index.max(0) as usize).cloned() {
                c.queue.add_to_queue(t, play_next == JNI_TRUE);
                true
            } else {
                false
            }
        })
        .unwrap_or(false);
    if ok { JNI_TRUE } else { 0 }
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_getQueueJson(
    env: JNIEnvPtr,
    _cls: JClass,
) -> JString {
    let out = global_core()
        .lock()
        .map(|c| c.queue.snapshot().to_json_string())
        .unwrap_or_else(|_| "{}".to_string());
    make_jstring(env, &out)
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_jumpQueue(
    env: JNIEnvPtr,
    _cls: JClass,
    index: JInt,
) -> JString {
    let out = global_core()
        .lock()
        .ok()
        .and_then(|mut c| c.jump_queue_json(index.max(0) as usize))
        .unwrap_or_else(|| "{}".to_string());
    make_jstring(env, &out)
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_setSleepTimer(
    _env: JNIEnvPtr,
    _cls: JClass,
    minutes: JInt,
    end_of_track: JBoolean,
    now_ms: JLong,
) {
    if let Ok(mut c) = global_core().lock() {
        if end_of_track == JNI_TRUE {
            c.sleep.set_end_of_track();
        } else if minutes <= 0 {
            c.sleep.cancel();
        } else {
            c.sleep.set_minutes(minutes as u32, now_ms.max(0) as u64);
        }
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_tickSleepJson(
    env: JNIEnvPtr,
    _cls: JClass,
    now_ms: JLong,
) -> JString {
    let out = global_core()
        .lock()
        .map(|mut c| c.sleep.tick(now_ms.max(0) as u64).to_json_string())
        .unwrap_or_else(|_| "{}".to_string());
    make_jstring(env, &out)
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_ingestLyrics(
    env: JNIEnvPtr,
    _cls: JClass,
    synced_lrc: JString,
    plain: JString,
) -> JString {
    let s = read_jstring(env, synced_lrc);
    let p = read_jstring(env, plain);
    let out = global_core()
        .lock()
        .map(|mut c| c.ingest_lyrics(&s, &p))
        .unwrap_or_else(|_| "{}".to_string());
    make_jstring(env, &out)
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_activeLyricIndex(
    _env: JNIEnvPtr,
    _cls: JClass,
    position_ms: JLong,
) -> JInt {
    global_core()
        .lock()
        .map(|c| c.active_lyric_index(position_ms.max(0) as u64) as JInt)
        .unwrap_or(-1)
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_setAutoplay(
    _env: JNIEnvPtr,
    _cls: JClass,
    enabled: JBoolean,
) {
    if let Ok(mut c) = global_core().lock() {
        c.queue.autoplay = enabled == JNI_TRUE;
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_isAutoplayEnabled(
    _env: JNIEnvPtr,
    _cls: JClass,
) -> JBoolean {
    let on = global_core()
        .lock()
        .map(|c| c.is_autoplay_enabled())
        .unwrap_or(true);
    if on { JNI_TRUE } else { 0 }
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_moveQueueItem(
    _env: JNIEnvPtr,
    _cls: JClass,
    from: JInt,
    to: JInt,
) -> JBoolean {
    let ok = global_core()
        .lock()
        .map(|mut c| c.queue.move_item(from.max(0) as usize, to.max(0) as usize))
        .unwrap_or(false);
    if ok { JNI_TRUE } else { 0 }
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_promoteQueueItem(
    _env: JNIEnvPtr,
    _cls: JClass,
    index: JInt,
) -> JBoolean {
    let ok = global_core()
        .lock()
        .map(|mut c| c.queue.promote_item(index.max(0) as usize))
        .unwrap_or(false);
    if ok { JNI_TRUE } else { 0 }
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_removeQueueItem(
    _env: JNIEnvPtr,
    _cls: JClass,
    index: JInt,
) -> JBoolean {
    let ok = global_core()
        .lock()
        .map(|mut c| c.remove_queue_item(index.max(0) as usize))
        .unwrap_or(false);
    if ok { JNI_TRUE } else { 0 }
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_clearUpcomingQueue(
    _env: JNIEnvPtr,
    _cls: JClass,
) -> JInt {
    global_core()
        .lock()
        .map(|mut c| c.queue.clear_upcoming() as JInt)
        .unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_getQueueTracksJson(
    env: JNIEnvPtr,
    _cls: JClass,
) -> JString {
    let out = global_core()
        .lock()
        .map(|c| c.queue.all_tracks_json())
        .unwrap_or_else(|_| "[]".to_string());
    make_jstring(env, &out)
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_toggleShuffle(
    _env: JNIEnvPtr,
    _cls: JClass,
) -> JBoolean {
    let on = global_core()
        .lock()
        .map(|mut c| c.toggle_shuffle())
        .unwrap_or(false);
    if on { JNI_TRUE } else { 0 }
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_cycleShuffleMode(
    env: JNIEnvPtr,
    _cls: JClass,
) -> JString {
    let mode = global_core()
        .lock()
        .map(|mut c| c.cycle_shuffle_mode().as_str().to_string())
        .unwrap_or_else(|_| "off".to_string());
    make_jstring(env, &mode)
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_setShuffleMode(
    env: JNIEnvPtr,
    _cls: JClass,
    mode: JString,
) -> JString {
    let m = read_jstring(env, mode);
    let out = global_core()
        .lock()
        .map(|mut c| c.set_shuffle_mode(&m).as_str().to_string())
        .unwrap_or_else(|_| "off".to_string());
    make_jstring(env, &out)
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_reshuffleSmartQueue(
    _env: JNIEnvPtr,
    _cls: JClass,
    seed_ms: JLong,
) -> JInt {
    global_core()
        .lock()
        .map(|mut c| c.reshuffle_smart_queue(seed_ms.max(0) as u64) as JInt)
        .unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "C" fn Java_id_lokalfm_app_RustBridge_cycleRepeat(
    env: JNIEnvPtr,
    _cls: JClass,
) -> JString {
    let mode = global_core()
        .lock()
        .map(|mut c| c.cycle_repeat().as_str().to_string())
        .unwrap_or_else(|_| "off".to_string());
    make_jstring(env, &mode)
}
