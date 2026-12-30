use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Deserialize)]
pub struct ScanVideoInput {
    pub file_path: String,
    pub media_id: i64,
    pub uri: String,
    pub display_name: String,
    pub folder: String,
    pub duration_ms: i64,
    pub size_bytes: i64,
    pub width: i32,
    pub height: i32,
    pub date_added: i64,
    pub date_modified: i64,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
pub struct VideoRecord {
    pub file_path: String,
    pub media_id: i64,
    pub uri: String,
    pub display_name: String,
    pub folder: String,
    pub duration_ms: i64,
    pub size_bytes: i64,
    pub width: i32,
    pub height: i32,
    pub date_added: i64,
    pub date_modified: i64,
    pub liked: bool,
    pub favorited: bool,
    pub watched: bool,
    pub watch_count: i64,
    pub last_watched_at: i64,
    pub last_position_ms: i64,
    pub is_hidden: bool,
}

#[derive(Debug, Clone, Deserialize)]
pub struct FeedQuery {
    pub feed_type: String,
    #[serde(default)]
    pub folder: Option<String>,
    #[serde(default)]
    pub folders: Vec<String>,
    #[serde(default = "default_sort")]
    pub sort_mode: String,
    #[serde(default)]
    pub unwatched_only: bool,
    #[serde(default = "default_true")]
    pub portrait_only: bool,
    #[serde(default)]
    pub max_duration_ms: i64,
}

fn default_sort() -> String {
    "random".to_string()
}

fn default_true() -> bool {
    true
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
pub struct FolderInfo {
    pub name: String,
    pub count: i64,
}

#[derive(Debug, Clone, Serialize, Default)]
pub struct LibraryStats {
    pub total_videos: i64,
    pub portrait_shorts: i64,
    pub liked_count: i64,
    pub favorited_count: i64,
    pub watched_count: i64,
    pub hidden_count: i64,
}
