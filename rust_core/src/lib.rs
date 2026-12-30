mod db;
mod models;
mod shuffle;

use crate::models::{FeedQuery, ScanVideoInput};
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};

fn jstr_to_string(env: &mut JNIEnv, input: JString) -> Option<String> {
    env.get_string(&input).ok().map(Into::into)
}

fn string_to_jstring(env: &mut JNIEnv, s: String) -> jstring {
    env.new_string(s)
        .map(|js| js.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_shorts_rustplayer_RustBridge_nativeInitDb(
    mut env: JNIEnv,
    _class: JClass,
    db_path: JString,
) -> jboolean {
    let ok = catch_unwind(AssertUnwindSafe(|| {
        let path = match jstr_to_string(&mut env, db_path) {
            Some(p) => p,
            None => return false,
        };
        db::init_global_db(&path).is_ok()
    }))
    .unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_shorts_rustplayer_RustBridge_nativeSyncVideos(
    mut env: JNIEnv,
    _class: JClass,
    videos_json: JString,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let json = match jstr_to_string(&mut env, videos_json) {
            Some(s) => s,
            None => return -1,
        };
        let items: Vec<ScanVideoInput> = match serde_json::from_str(&json) {
            Ok(v) => v,
            Err(_) => return -1,
        };
        match db::with_db(|conn| db::sync_videos(conn, &items)) {
            Ok(n) => n as jint,
            Err(_) => -1,
        }
    }))
    .unwrap_or(-1)
}

#[no_mangle]
pub extern "system" fn Java_com_shorts_rustplayer_RustBridge_nativeQueryFeed(
    mut env: JNIEnv,
    _class: JClass,
    query_json: JString,
) -> jstring {
    let result_json = catch_unwind(AssertUnwindSafe(|| {
        let json = match jstr_to_string(&mut env, query_json) {
            Some(s) => s,
            None => return "[]".to_string(),
        };
        let query: FeedQuery = match serde_json::from_str(&json) {
            Ok(q) => q,
            Err(_) => return "[]".to_string(),
        };
        match db::with_db(|conn| db::query_feed(conn, &query)) {
            Ok(rows) => serde_json::to_string(&rows).unwrap_or_else(|_| "[]".to_string()),
            Err(_) => "[]".to_string(),
        }
    }))
    .unwrap_or_else(|_| "[]".to_string());

    string_to_jstring(&mut env, result_json)
}

#[no_mangle]
pub extern "system" fn Java_com_shorts_rustplayer_RustBridge_nativeSetLiked(
    mut env: JNIEnv,
    _class: JClass,
    file_path: JString,
    liked: jboolean,
) -> jboolean {
    let ok = catch_unwind(AssertUnwindSafe(|| {
        let path = match jstr_to_string(&mut env, file_path) {
            Some(p) => p,
            None => return false,
        };
        db::with_db(|conn| db::set_liked(conn, &path, liked != 0)).is_ok()
    }))
    .unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_shorts_rustplayer_RustBridge_nativeSetFavorited(
    mut env: JNIEnv,
    _class: JClass,
    file_path: JString,
    favorited: jboolean,
) -> jboolean {
    let ok = catch_unwind(AssertUnwindSafe(|| {
        let path = match jstr_to_string(&mut env, file_path) {
            Some(p) => p,
            None => return false,
        };
        db::with_db(|conn| db::set_favorited(conn, &path, favorited != 0)).is_ok()
    }))
    .unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_shorts_rustplayer_RustBridge_nativeSetHidden(
    mut env: JNIEnv,
    _class: JClass,
    file_path: JString,
    hidden: jboolean,
) -> jboolean {
    let ok = catch_unwind(AssertUnwindSafe(|| {
        let path = match jstr_to_string(&mut env, file_path) {
            Some(p) => p,
            None => return false,
        };
        db::with_db(|conn| db::set_hidden(conn, &path, hidden != 0)).is_ok()
    }))
    .unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_shorts_rustplayer_RustBridge_nativeMarkWatched(
    mut env: JNIEnv,
    _class: JClass,
    file_path: JString,
    timestamp_ms: jlong,
) -> jboolean {
    let ok = catch_unwind(AssertUnwindSafe(|| {
        let path = match jstr_to_string(&mut env, file_path) {
            Some(p) => p,
            None => return false,
        };
        db::with_db(|conn| db::mark_watched(conn, &path, timestamp_ms)).is_ok()
    }))
    .unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_shorts_rustplayer_RustBridge_nativeSavePosition(
    mut env: JNIEnv,
    _class: JClass,
    file_path: JString,
    position_ms: jlong,
) -> jboolean {
    let ok = catch_unwind(AssertUnwindSafe(|| {
        let path = match jstr_to_string(&mut env, file_path) {
            Some(p) => p,
            None => return false,
        };
        db::with_db(|conn| db::save_position(conn, &path, position_ms)).is_ok()
    }))
    .unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_shorts_rustplayer_RustBridge_nativeGetFolders(
    mut env: JNIEnv,
    _class: JClass,
    portrait_only: jboolean,
    max_duration_ms: jlong,
) -> jstring {
    let result_json = catch_unwind(AssertUnwindSafe(|| {
        match db::with_db(|conn| db::get_folders(conn, portrait_only != 0, max_duration_ms)) {
            Ok(folders) => serde_json::to_string(&folders).unwrap_or_else(|_| "[]".to_string()),
            Err(_) => "[]".to_string(),
        }
    }))
    .unwrap_or_else(|_| "[]".to_string());

    string_to_jstring(&mut env, result_json)
}

#[no_mangle]
pub extern "system" fn Java_com_shorts_rustplayer_RustBridge_nativeGetStats(
    mut env: JNIEnv,
    _class: JClass,
    max_duration_ms: jlong,
) -> jstring {
    let result_json = catch_unwind(AssertUnwindSafe(|| {
        match db::with_db(|conn| db::get_stats(conn, max_duration_ms)) {
            Ok(stats) => serde_json::to_string(&stats).unwrap_or_else(|_| "{}".to_string()),
            Err(_) => "{}".to_string(),
        }
    }))
    .unwrap_or_else(|_| "{}".to_string());

    string_to_jstring(&mut env, result_json)
}

#[no_mangle]
pub extern "system" fn Java_com_shorts_rustplayer_RustBridge_nativeExportBackup(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let result_json = catch_unwind(AssertUnwindSafe(|| {
        match db::with_db(|conn| db::export_backup(conn)) {
            Ok(j) => j,
            Err(_) => "[]".to_string(),
        }
    }))
    .unwrap_or_else(|_| "[]".to_string());

    string_to_jstring(&mut env, result_json)
}

#[no_mangle]
pub extern "system" fn Java_com_shorts_rustplayer_RustBridge_nativeImportBackup(
    mut env: JNIEnv,
    _class: JClass,
    backup_json: JString,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let json = match jstr_to_string(&mut env, backup_json) {
            Some(s) => s,
            None => return -1,
        };
        match db::with_db(|conn| db::import_backup(conn, &json)) {
            Ok(n) => n as jint,
            Err(_) => -1,
        }
    }))
    .unwrap_or(-1)
}

#[no_mangle]
pub extern "system" fn Java_com_shorts_rustplayer_RustBridge_nativeDeleteVideo(mut env: JNIEnv, _class: JClass, file_path: JString) -> jboolean {
    let ok = catch_unwind(AssertUnwindSafe(|| {
        let path = match jstr_to_string(&mut env, file_path) { Some(p) => p, None => return false };
        db::with_db(|conn| db::delete_video(conn, &path)).is_ok()
    })).unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}
