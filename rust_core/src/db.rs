use crate::models::{FeedQuery, FolderInfo, LibraryStats, ScanVideoInput, VideoRecord};
use crate::shuffle::fisher_yates_osrng;
use once_cell::sync::OnceCell;
use rusqlite::{params, Connection, Result};
use std::collections::HashSet;
use std::sync::Mutex;

const SCHEMA_VERSION: i32 = 3;

static DB: OnceCell<Mutex<Connection>> = OnceCell::new();

pub fn init_global_db(db_path: &str) -> Result<()> {
    if DB.get().is_some() {
        return Ok(());
    }
    let conn = open_and_migrate(db_path)?;
    let _ = DB.set(Mutex::new(conn));
    Ok(())
}

pub fn with_db<F, T>(f: F) -> std::result::Result<T, String>
where
    F: FnOnce(&mut Connection) -> Result<T>,
{
    let lock = DB
        .get()
        .ok_or_else(|| "Database not initialized".to_string())?;
    let mut guard = lock
        .lock()
        .map_err(|_| "Database mutex poisoned".to_string())?;
    f(&mut guard).map_err(|e| e.to_string())
}

pub fn open_and_migrate(db_path: &str) -> Result<Connection> {
    let conn = Connection::open(db_path)?;
    configure_connection(&conn)?;
    migrate_schema(&conn)?;
    Ok(conn)
}

fn configure_connection(conn: &Connection) -> Result<()> {
    conn.execute_batch(
        "
        PRAGMA journal_mode = WAL;
        PRAGMA synchronous = NORMAL;
        PRAGMA busy_timeout = 5000;
        PRAGMA temp_store = MEMORY;
        ",
    )
}

fn create_v3_table(conn: &Connection) -> Result<()> {
    conn.execute_batch(
        "
        CREATE TABLE IF NOT EXISTS videos (
            file_path TEXT PRIMARY KEY,
            media_id INTEGER NOT NULL DEFAULT 0,
            uri TEXT NOT NULL,
            display_name TEXT NOT NULL,
            folder TEXT NOT NULL DEFAULT 'Videos',
            duration_ms INTEGER NOT NULL DEFAULT 0,
            size_bytes INTEGER NOT NULL DEFAULT 0,
            width INTEGER NOT NULL DEFAULT 0,
            height INTEGER NOT NULL DEFAULT 0,
            date_added INTEGER NOT NULL DEFAULT 0,
            date_modified INTEGER NOT NULL DEFAULT 0,
            liked INTEGER NOT NULL DEFAULT 0,
            favorited INTEGER NOT NULL DEFAULT 0,
            watched INTEGER NOT NULL DEFAULT 0,
            watch_count INTEGER NOT NULL DEFAULT 0,
            last_watched_at INTEGER NOT NULL DEFAULT 0,
            last_position_ms INTEGER NOT NULL DEFAULT 0,
            is_hidden INTEGER NOT NULL DEFAULT 0,
            is_missing INTEGER NOT NULL DEFAULT 0
        );
        ",
    )
}

pub fn migrate_schema(conn: &Connection) -> Result<()> {
    // Check if an older table exists without file_path as primary key
    let mut existing_cols = HashSet::new();
    let mut file_path_is_pk = false;
    {
        let mut stmt = conn.prepare("PRAGMA table_info(videos)")?;
        let rows = stmt.query_map([], |row| {
            Ok((row.get::<_, String>(1)?, row.get::<_, i32>(5)?))
        })?;
        for r in rows.flatten() {
            if r.0 == "file_path" && r.1 > 0 {
                file_path_is_pk = true;
            }
            existing_cols.insert(r.0);
        }
    }

    if !existing_cols.is_empty() && !file_path_is_pk {
        // Recreate cleanly with file_path PRIMARY KEY
        conn.execute_batch("DROP TABLE IF EXISTS videos;")?;
        existing_cols.clear();
    }

    create_v3_table(conn)?;

    conn.execute_batch(
        "
        CREATE INDEX IF NOT EXISTS idx_videos_folder ON videos(folder);
        CREATE INDEX IF NOT EXISTS idx_videos_watched ON videos(watched);
        CREATE INDEX IF NOT EXISTS idx_videos_liked ON videos(liked);
        CREATE INDEX IF NOT EXISTS idx_videos_favorited ON videos(favorited);
        CREATE INDEX IF NOT EXISTS idx_videos_hidden ON videos(is_hidden);
        CREATE INDEX IF NOT EXISTS idx_videos_missing ON videos(is_missing);
        CREATE INDEX IF NOT EXISTS idx_videos_last_watched ON videos(last_watched_at DESC);
        ",
    )?;

    conn.pragma_update(None, "user_version", SCHEMA_VERSION)?;
    Ok(())
}

/// Path-keyed non-destructive sync.
/// Moving or hiding a folder marks rows `is_missing = 1` without deleting user data.
/// Returning the files to the same path automatically restores likes, favorites, history,
/// hidden status, and resume position even when Android assigns brand-new MediaStore IDs.
pub fn sync_videos(conn: &mut Connection, items: &[ScanVideoInput]) -> Result<usize> {
    if items.is_empty() {
        return Ok(0);
    }

    let tx = conn.transaction()?;
    tx.execute_batch(
        "
        CREATE TEMP TABLE IF NOT EXISTS _scanned_paths (file_path TEXT PRIMARY KEY);
        DELETE FROM _scanned_paths;
        ",
    )?;

    {
        let mut insert_seen =
            tx.prepare("INSERT OR IGNORE INTO _scanned_paths (file_path) VALUES (?1)")?;
        let mut upsert = tx.prepare(
            "
            INSERT INTO videos (
                file_path, media_id, uri, display_name, folder, duration_ms, size_bytes,
                width, height, date_added, date_modified, is_missing
            )
            VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, 0)
            ON CONFLICT(file_path) DO UPDATE SET
                media_id = excluded.media_id,
                uri = excluded.uri,
                display_name = excluded.display_name,
                folder = excluded.folder,
                duration_ms = excluded.duration_ms,
                size_bytes = excluded.size_bytes,
                width = excluded.width,
                height = excluded.height,
                date_added = excluded.date_added,
                date_modified = excluded.date_modified,
                is_missing = 0
            ",
        )?;

        for item in items {
            if item.file_path.is_empty() {
                continue;
            }
            insert_seen.execute(params![item.file_path])?;
            upsert.execute(params![
                item.file_path,
                item.media_id,
                item.uri,
                item.display_name,
                item.folder,
                item.duration_ms,
                item.size_bytes,
                item.width,
                item.height,
                item.date_added,
                item.date_modified,
            ])?;
        }
    }

    tx.execute(
        "UPDATE videos SET is_missing = 1 WHERE file_path NOT IN (SELECT file_path FROM _scanned_paths)",
        [],
    )?;

    tx.commit()?;
    Ok(items.len())
}

pub fn query_feed(conn: &Connection, query: &FeedQuery) -> Result<Vec<VideoRecord>> {
    let mut sql = String::from(
        "
        SELECT
            file_path, media_id, uri, display_name, folder, duration_ms, size_bytes,
            width, height, date_added, date_modified,
            liked, favorited, watched, watch_count,
            last_watched_at, last_position_ms, is_hidden
        FROM videos
        WHERE is_missing = 0
        ",
    );

    let mut bind_values: Vec<rusqlite::types::Value> = Vec::new();

    match query.feed_type.as_str() {
        "hidden" => {
            sql.push_str(" AND is_hidden = 1");
        }
        "history" => {
            sql.push_str(" AND is_hidden = 0 AND last_watched_at > 0");
        }
        "likes" => {
            sql.push_str(" AND is_hidden = 0 AND liked = 1");
        }
        "favorites" => {
            sql.push_str(" AND is_hidden = 0 AND favorited = 1");
        }
        _ => {
            // "for_you"
            sql.push_str(" AND is_hidden = 0");
            if query.portrait_only {
                sql.push_str(" AND width > 0 AND height >= width");
            }
            if query.max_duration_ms > 0 {
                sql.push_str(" AND duration_ms > 0 AND duration_ms <= ?");
                bind_values.push(rusqlite::types::Value::Integer(query.max_duration_ms));
            }
            if query.unwatched_only {
                sql.push_str(" AND watched = 0");
            }
            let mut active_folders: Vec<String> = query
                .folders
                .iter()
                .filter(|f| !f.is_empty())
                .cloned()
                .collect();
            if active_folders.is_empty() {
                if let Some(ref f) = query.folder {
                    if !f.is_empty() {
                        active_folders.push(f.clone());
                    }
                }
            }
            if !active_folders.is_empty() {
                let placeholders = vec!["?"; active_folders.len()].join(", ");
                sql.push_str(&format!(" AND folder IN ({})", placeholders));
                for f in active_folders {
                    bind_values.push(rusqlite::types::Value::Text(f));
                }
            }
        }
    }

    let use_random = query.feed_type != "history"
        && query.feed_type != "hidden"
        && query.sort_mode == "random";

    if query.feed_type == "history" {
        sql.push_str(" ORDER BY last_watched_at DESC, file_path ASC");
    } else if query.feed_type == "hidden" {
        sql.push_str(" ORDER BY date_modified DESC, file_path ASC");
    } else {
        match query.sort_mode.as_str() {
            "newest" => sql.push_str(" ORDER BY date_added DESC, file_path ASC"),
            "oldest" => sql.push_str(" ORDER BY date_added ASC, file_path ASC"),
            "shortest" => sql.push_str(" ORDER BY duration_ms ASC, file_path ASC"),
            "longest" => sql.push_str(" ORDER BY duration_ms DESC, file_path ASC"),
            _ => sql.push_str(" ORDER BY file_path ASC"),
        }
    }

    let mut stmt = conn.prepare(&sql)?;
    let map_row = |row: &rusqlite::Row<'_>| -> Result<VideoRecord> {
        Ok(VideoRecord {
            file_path: row.get(0)?,
            media_id: row.get(1)?,
            uri: row.get(2)?,
            display_name: row.get(3)?,
            folder: row.get(4)?,
            duration_ms: row.get(5)?,
            size_bytes: row.get(6)?,
            width: row.get(7)?,
            height: row.get(8)?,
            date_added: row.get(9)?,
            date_modified: row.get(10)?,
            liked: row.get::<_, i64>(11)? != 0,
            favorited: row.get::<_, i64>(12)? != 0,
            watched: row.get::<_, i64>(13)? != 0,
            watch_count: row.get(14)?,
            last_watched_at: row.get(15)?,
            last_position_ms: row.get(16)?,
            is_hidden: row.get::<_, i64>(17)? != 0,
        })
    };

    let mut results: Vec<VideoRecord> = stmt
        .query_map(rusqlite::params_from_iter(bind_values.iter()), map_row)?
        .collect::<Result<Vec<_>>>()?;

    if use_random {
        fisher_yates_osrng(&mut results);
    }

    Ok(results)
}

pub fn set_liked(conn: &Connection, file_path: &str, liked: bool) -> Result<()> {
    conn.execute(
        "UPDATE videos SET liked = ?1 WHERE file_path = ?2",
        params![if liked { 1 } else { 0 }, file_path],
    )?;
    Ok(())
}

pub fn set_favorited(conn: &Connection, file_path: &str, favorited: bool) -> Result<()> {
    conn.execute(
        "UPDATE videos SET favorited = ?1 WHERE file_path = ?2",
        params![if favorited { 1 } else { 0 }, file_path],
    )?;
    Ok(())
}

pub fn set_hidden(conn: &Connection, file_path: &str, hidden: bool) -> Result<()> {
    conn.execute(
        "UPDATE videos SET is_hidden = ?1 WHERE file_path = ?2",
        params![if hidden { 1 } else { 0 }, file_path],
    )?;
    Ok(())
}

pub fn delete_video(conn: &Connection, file_path: &str) -> Result<()> {
    conn.execute("DELETE FROM videos WHERE file_path = ?1", params![file_path])?;
    Ok(())
}

pub fn mark_watched(conn: &Connection, file_path: &str, timestamp_ms: i64) -> Result<()> {
    conn.execute(
        "UPDATE videos SET watched = 1, watch_count = watch_count + 1, last_watched_at = ?1 WHERE file_path = ?2",
        params![timestamp_ms, file_path],
    )?;
    Ok(())
}

pub fn save_position(conn: &Connection, file_path: &str, position_ms: i64) -> Result<()> {
    conn.execute(
        "UPDATE videos SET last_position_ms = ?1 WHERE file_path = ?2",
        params![position_ms.max(0), file_path],
    )?;
    Ok(())
}

pub fn get_folders(
    conn: &Connection,
    portrait_only: bool,
    max_duration_ms: i64,
) -> Result<Vec<FolderInfo>> {
    let mut sql = String::from(
        "SELECT folder, COUNT(*) as cnt FROM videos WHERE is_missing = 0 AND is_hidden = 0",
    );
    if portrait_only {
        sql.push_str(" AND width > 0 AND height >= width");
    }
    if max_duration_ms > 0 {
        sql.push_str(" AND duration_ms > 0 AND duration_ms <= ?1");
    }
    sql.push_str(" GROUP BY folder ORDER BY cnt DESC, folder ASC");

    let mut stmt = conn.prepare(&sql)?;
    let map_row = |row: &rusqlite::Row<'_>| -> Result<FolderInfo> {
        Ok(FolderInfo {
            name: row.get(0)?,
            count: row.get(1)?,
        })
    };

    if max_duration_ms > 0 {
        stmt.query_map(params![max_duration_ms], map_row)?
            .collect()
    } else {
        stmt.query_map([], map_row)?.collect()
    }
}

pub fn get_stats(conn: &Connection, max_duration_ms: i64) -> Result<LibraryStats> {
    let total_videos: i64 = conn.query_row(
        "SELECT COUNT(*) FROM videos WHERE is_missing = 0 AND is_hidden = 0",
        [],
        |r| r.get(0),
    )?;
    let portrait_shorts: i64 = if max_duration_ms > 0 {
        conn.query_row(
            "SELECT COUNT(*) FROM videos WHERE is_missing = 0 AND is_hidden = 0 AND width > 0 AND height >= width AND duration_ms > 0 AND duration_ms <= ?1",
            params![max_duration_ms],
            |r| r.get(0),
        )?
    } else {
        conn.query_row(
            "SELECT COUNT(*) FROM videos WHERE is_missing = 0 AND is_hidden = 0 AND width > 0 AND height >= width",
            [],
            |r| r.get(0),
        )?
    };
    let liked_count: i64 = conn.query_row(
        "SELECT COUNT(*) FROM videos WHERE is_missing = 0 AND is_hidden = 0 AND liked = 1",
        [],
        |r| r.get(0),
    )?;
    let favorited_count: i64 = conn.query_row(
        "SELECT COUNT(*) FROM videos WHERE is_missing = 0 AND is_hidden = 0 AND favorited = 1",
        [],
        |r| r.get(0),
    )?;
    let watched_count: i64 = conn.query_row(
        "SELECT COUNT(*) FROM videos WHERE is_missing = 0 AND is_hidden = 0 AND watched = 1",
        [],
        |r| r.get(0),
    )?;
    let hidden_count: i64 = conn.query_row(
        "SELECT COUNT(*) FROM videos WHERE is_missing = 0 AND is_hidden = 1",
        [],
        |r| r.get(0),
    )?;

    Ok(LibraryStats {
        total_videos,
        portrait_shorts,
        liked_count,
        favorited_count,
        watched_count,
        hidden_count,
    })
}


pub fn export_backup(conn: &Connection) -> Result<String> {
    let mut stmt = conn.prepare(
        "
        SELECT file_path, liked, favorited, watched, watch_count, last_watched_at, last_position_ms, is_hidden
        FROM videos
        WHERE liked = 1 OR favorited = 1 OR watched = 1 OR last_watched_at > 0 OR is_hidden = 1 OR last_position_ms > 0
        "
    )?;
    let rows = stmt.query_map([], |row| {
        Ok(serde_json::json!({
            "file_path": row.get::<_, String>(0)?,
            "liked": row.get::<_, i64>(1)? != 0,
            "favorited": row.get::<_, i64>(2)? != 0,
            "watched": row.get::<_, i64>(3)? != 0,
            "watch_count": row.get::<_, i64>(4)?,
            "last_watched_at": row.get::<_, i64>(5)?,
            "last_position_ms": row.get::<_, i64>(6)?,
            "is_hidden": row.get::<_, i64>(7)? != 0,
        }))
    })?;
    let mut out = Vec::new();
    for r in rows {
        out.push(r?);
    }
    Ok(serde_json::Value::Array(out).to_string())
}

pub fn import_backup(conn: &mut Connection, json_str: &str) -> Result<usize> {
    let parsed: serde_json::Value = match serde_json::from_str(json_str) {
        Ok(v) => v,
        Err(_) => return Ok(0),
    };
    let arr = match parsed.as_array() {
        Some(a) => a,
        None => return Ok(0),
    };
    let tx = conn.transaction()?;
    let mut count = 0usize;
    {
        let mut stmt = tx.prepare(
            "
            INSERT INTO videos (
                file_path, media_id, uri, display_name, folder,
                liked, favorited, watched, watch_count, last_watched_at, last_position_ms, is_hidden, is_missing
            )
            VALUES (?1, 0, '', ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, 1)
            ON CONFLICT(file_path) DO UPDATE SET
                liked = CASE WHEN excluded.liked = 1 THEN 1 ELSE videos.liked END,
                favorited = CASE WHEN excluded.favorited = 1 THEN 1 ELSE videos.favorited END,
                watched = CASE WHEN excluded.watched = 1 THEN 1 ELSE videos.watched END,
                watch_count = MAX(videos.watch_count, excluded.watch_count),
                last_watched_at = MAX(videos.last_watched_at, excluded.last_watched_at),
                last_position_ms = CASE WHEN excluded.last_position_ms > 0 THEN excluded.last_position_ms ELSE videos.last_position_ms END,
                is_hidden = CASE WHEN excluded.is_hidden = 1 THEN 1 ELSE videos.is_hidden END
            "
        )?;
        for item in arr {
            let file_path = match item.get("file_path").and_then(|v| v.as_str()) {
                Some(p) if !p.is_empty() => p,
                _ => continue,
            };
            let parts: Vec<&str> = file_path.rsplit('/').collect();
            let display_name = parts.first().copied().unwrap_or("video.mp4");
            let folder = parts.get(1).copied().unwrap_or("Videos");
            let liked = if item.get("liked").and_then(|v| v.as_bool()).unwrap_or(false) { 1 } else { 0 };
            let favorited = if item.get("favorited").and_then(|v| v.as_bool()).unwrap_or(false) { 1 } else { 0 };
            let watched = if item.get("watched").and_then(|v| v.as_bool()).unwrap_or(false) { 1 } else { 0 };
            let watch_count = item.get("watch_count").and_then(|v| v.as_i64()).unwrap_or(0);
            let last_watched_at = item.get("last_watched_at").and_then(|v| v.as_i64()).unwrap_or(0);
            let last_position_ms = item.get("last_position_ms").and_then(|v| v.as_i64()).unwrap_or(0);
            let is_hidden = if item.get("is_hidden").and_then(|v| v.as_bool()).unwrap_or(false) { 1 } else { 0 };
            stmt.execute(params![
                file_path, display_name, folder,
                liked, favorited, watched, watch_count, last_watched_at, last_position_ms, is_hidden
            ])?;
            count += 1;
        }
    }
    tx.commit()?;
    Ok(count)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mem_db() -> Connection {
        let conn = Connection::open_in_memory().unwrap();
        migrate_schema(&conn).unwrap();
        conn
    }

    fn sample(id: i64, folder: &str, name: &str, w: i32, h: i32, dur: i64) -> ScanVideoInput {
        ScanVideoInput {
            file_path: format!("/storage/emulated/0/{}/{}", folder, name),
            media_id: id,
            uri: format!("content://media/external/video/media/{}", id),
            display_name: name.to_string(),
            folder: folder.to_string(),
            duration_ms: dur,
            size_bytes: 5_000_000,
            width: w,
            height: h,
            date_added: 1_700_000_000 + id,
            date_modified: 1_700_000_000 + id,
        }
    }

    #[test]
    fn portrait_and_duration_filters_exclude_landscape_and_long_videos() {
        let mut conn = mem_db();
        let items = vec![
            sample(1, "TikTok", "a.mp4", 1080, 1920, 25_000),
            sample(2, "Movies", "b.mp4", 1920, 1080, 30_000),
            sample(3, "Camera", "c.mp4", 1080, 1920, 300_000),
        ];
        sync_videos(&mut conn, &items).unwrap();

        let feed = query_feed(
            &conn,
            &FeedQuery {
                feed_type: "for_you".into(),
                folder: None,
                folders: vec![],
                sort_mode: "newest".into(),
                unwatched_only: false,
                portrait_only: true,
                max_duration_ms: 180_000,
            },
        )
        .unwrap();

        assert_eq!(feed.len(), 1);
        assert_eq!(feed[0].display_name, "a.mp4");
    }

    #[test]
    fn moving_video_away_and_returning_to_same_path_restores_favorites_and_likes() {
        let mut conn = mem_db();
        let meow = sample(100, "meow", "clip.mp4", 1080, 1920, 18_000);
        let other = sample(101, "other", "stay.mp4", 1080, 1920, 20_000);
        let path = meow.file_path.clone();

        sync_videos(&mut conn, &[meow, other.clone()]).unwrap();
        set_favorited(&conn, &path, true).unwrap();
        set_liked(&conn, &path, true).unwrap();
        mark_watched(&conn, &path, 555_555).unwrap();
        save_position(&conn, &path, 4_200).unwrap();

        // Empty scan does nothing
        sync_videos(&mut conn, &[]).unwrap();

        // Move/hide meow folder -> scan only sees "other"
        sync_videos(&mut conn, &[other.clone()]).unwrap();

        // Return meow folder to exact same path -> Android assigns brand-new media_id 9999
        let returned = sample(9999, "meow", "clip.mp4", 1080, 1920, 18_000);
        sync_videos(&mut conn, &[returned, other]).unwrap();

        let favs = query_feed(
            &conn,
            &FeedQuery {
                feed_type: "favorites".into(),
                folder: None,
                folders: vec![],
                sort_mode: "newest".into(),
                unwatched_only: false,
                portrait_only: false,
                max_duration_ms: 0,
            },
        )
        .unwrap();

        assert_eq!(favs.len(), 1);
        assert_eq!(favs[0].file_path, path);
        assert_eq!(favs[0].media_id, 9999);
        assert_eq!(favs[0].uri, "content://media/external/video/media/9999");
        assert!(favs[0].favorited);
        assert!(favs[0].liked);
        assert!(favs[0].watched);
        assert_eq!(favs[0].last_watched_at, 555_555);
        assert_eq!(favs[0].last_position_ms, 4_200);
    }
}
