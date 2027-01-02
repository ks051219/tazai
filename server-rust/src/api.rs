//! HTTP API（JSON）。错误统一为 {"error":{"code","message"}}，message 为中文。

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

use axum::extract::{DefaultBodyLimit, Path as AxumPath, Query, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post, put};
use axum::{Json, Router};
use rusqlite::{params, Connection, OptionalExtension};
use serde_json::{json, Value};

use crate::db::{
    app_log, clear_logs, get_setting, read_logs, normalize_base_url, normalize_model, now_iso, open_conn, set_setting,
    sync_settings_from_primary,
};
use crate::domain::*;

#[derive(Clone)]
pub struct AppState {
    pub db_path: PathBuf,
    pub http: reqwest::Client,
    /// 本地服务鉴权 token（0.1.17）：非空时所有路由要求请求头
    /// X-Tazai-Token 与之相等，否则 401；为空放行（测试/独立调试）。
    pub auth_token: String,
    /// 最近一次前台聊天/演出活动（毫秒）：后台任务据此让路（0.1.9）。
    pub last_foreground_ms: Arc<std::sync::atomic::AtomicI64>,
    /// 后台模型失败退避截止（毫秒）与连续失败次数。
    pub bg_backoff_until_ms: Arc<std::sync::atomic::AtomicI64>,
    pub bg_fail_streak: Arc<std::sync::atomic::AtomicI64>,
}

impl AppState {
    pub fn new(db_path: PathBuf) -> Self {
        Self::with_token(db_path, String::new())
    }
    pub fn with_token(db_path: PathBuf, auth_token: String) -> Self {
        // 单次模型调用 90 秒；自动重试/备用/补生成叠加后前端读超时
        // 放宽到 420 秒对齐覆盖（见 Api.kt MODEL_TIMEOUT_MS）。
        let http = reqwest::Client::builder()
            .timeout(Duration::from_secs(90))
            .build()
            .unwrap_or_else(|_| reqwest::Client::new());
        AppState {
            db_path,
            http,
            auth_token,
            last_foreground_ms: Arc::new(std::sync::atomic::AtomicI64::new(0)),
            bg_backoff_until_ms: Arc::new(std::sync::atomic::AtomicI64::new(0)),
            bg_fail_streak: Arc::new(std::sync::atomic::AtomicI64::new(0)),
        }
    }
    fn mark_foreground(&self) {
        self.last_foreground_ms.store(
            now_ms(), std::sync::atomic::Ordering::Relaxed);
    }
    fn conn(&self) -> Result<Connection, Response> {
        open_conn(&self.db_path).map_err(|e| {
            app_log(&self.db_path, "ERROR", "db.open", &format!("打开数据库失败：{e}"));
            err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e)
        })
    }
}

fn now_ms() -> i64 {
    chrono::Utc::now().timestamp_millis()
}

/// 后台任务让路（0.1.9）：聊天/演出进行中（20 秒内有前台活动）或
/// 处于失败退避期时，先等一等再跑，不和前台抢模型与带宽。
/// 最多等 90 秒，超时照常跑（后台活不能无限期饿死）。
async fn background_gate(state: &AppState, label: &str) {
    let start = now_ms();
    loop {
        let now = now_ms();
        let fg_wait = state.last_foreground_ms.load(std::sync::atomic::Ordering::Relaxed)
            + 20_000 - now;
        let bg_wait = state.bg_backoff_until_ms.load(std::sync::atomic::Ordering::Relaxed) - now;
        let wait = fg_wait.max(bg_wait);
        if wait <= 0 || now - start >= 90_000 {
            break;
        }
        app_log(&state.db_path, "INFO", "background.gate",
            &format!("{label} 让路等待 {} 秒（聊天进行中或失败退避）", (wait + 999) / 1000));
        tokio::time::sleep(Duration::from_millis(wait.min(10_000) as u64)).await;
    }
}

/// 后台模型调用（0.1.9）：先让路，失败按连续次数退避
/// （30→60→120→240→300 秒），成功清零。回退顺序仍由
/// background_attempt_profiles + call_model_with_fallback 决定。
async fn call_model_background(
    state: &AppState,
    label: &str,
    attempts: &[ModelProfile],
    messages: Vec<Value>,
) -> Result<String, ModelFailure> {
    background_gate(state, label).await;
    match call_model_with_fallback(state, attempts, messages).await {
        Ok(reply) => {
            state.bg_fail_streak.store(0, std::sync::atomic::Ordering::Relaxed);
            Ok(reply)
        }
        Err(e) => {
            let streak = state.bg_fail_streak
                .fetch_add(1, std::sync::atomic::Ordering::Relaxed) + 1;
            let backoff = background_backoff_secs(streak as u64);
            state.bg_backoff_until_ms.store(
                now_ms() + (backoff as i64) * 1000,
                std::sync::atomic::Ordering::Relaxed);
            app_log(&state.db_path, "WARN", "background.backoff",
                &format!("{label} 失败（{}），连续 {streak} 次，退避 {backoff} 秒", e.0));
            Err(e)
        }
    }
}

/// 导入类路由请求体上限（M1）：axum Json 默认只有 2MB，长期使用的
/// 备份/角色卡/世界书轻松超过，前端却允许选 50MB 文件——导得出恢复
/// 不回。导入路由单独放宽到 64MB，其余路由保持默认；条数上限在
/// 校验层另行把关（见 validate_backup_value 的 MAX_* 常量）。
const IMPORT_BODY_LIMIT: usize = 64 * 1024 * 1024;

/// 导入条数上限（防超大事务拖到前端超时/滥用）：超限整份拒绝并
/// 返回中文错误，绝不静默截断。数值远高于单人长期使用的量级。
const MAX_BACKUP_CHARACTERS: usize = 200;
const MAX_MESSAGES_PER_CHARACTER: usize = 100_000;
const MAX_TOTAL_MESSAGES: usize = 500_000;
const MAX_MEMORIES_PER_CHARACTER: usize = 50_000;
const MAX_WORLD_ENTRIES_PER_CHARACTER: usize = 20_000;
const MAX_DIARIES_PER_CHARACTER: usize = 20_000;
const MAX_THEATER_SESSIONS_PER_CHARACTER: usize = 20_000;
const MAX_REGEX_RULES_PER_CHARACTER: usize = 5_000;
const MAX_STATUS_FIELDS_PER_CHARACTER: usize = 1_000;
const MAX_ANNIVERSARIES_PER_CHARACTER: usize = 1_000;
const MAX_RELATIONSHIP_EVENTS_PER_CHARACTER: usize = 20_000;
const MAX_LIFE_EVENTS_PER_CHARACTER: usize = 20_000;
const MAX_ALTERNATE_GREETINGS: usize = 100;
const MAX_THEATER_PERSONAS: usize = 500;
const MAX_MODEL_PROFILES: usize = 100;

pub fn router(state: AppState) -> Router {
    let auth_token = state.auth_token.clone();
    // 导入类路由单独成组挂 64MB 上限，避免 layer 波及其余路由。
    let import_routes = Router::new()
        .route("/characters/import", post(import_character))
        .route("/characters/import/preview", post(import_preview))
        .route("/characters/import-package", post(import_character_package))
        .route(
            "/characters/:id/world-entries/import",
            post(import_world_book),
        )
        .route(
            "/characters/:id/regex-rules/import",
            post(import_regex_rules),
        )
        .route("/backup/import", post(backup_import))
        .route("/plugins/preview", post(plugin_preview))
        .route("/extensions/character/preview", post(character_extension_preview))
        .route("/extensions/character/install", post(character_extension_install))
        .route("/plugins/install", post(plugin_install))
        .layer(DefaultBodyLimit::max(IMPORT_BODY_LIMIT));
    Router::new()
        .route("/health", get(health))
        .route("/characters", get(list_characters).post(create_character))
        .route("/characters/:id/export", get(export_character))
        .route(
            "/characters/:id",
            get(get_character).put(update_character).delete(delete_character),
        )
        .route("/characters/:id/messages", get(list_messages))
        .route(
            "/characters/:id/messages/:mid",
            axum::routing::delete(delete_message),
        )
        .route(
            "/characters/:id/messages/:mid/remember",
            post(remember_message),
        )
        .route(
            "/characters/:id/messages/:mid/regenerate",
            post(regenerate_message),
        )
        .route("/characters/:id/journal/seen", post(journal_seen))
        .route("/characters/:id/chat/seen", post(chat_seen))
        .route("/characters/:id/messages/clear", post(clear_messages))
        .route("/characters/:id/reset", post(reset_character))
        .route("/data/usage", get(data_usage))
        .route("/characters/:id/hearts", get(list_hearts))
        .route("/hearts/:id/resolve", post(resolve_heart))
        .route("/characters/:id/life-line", get(life_line))
        .route("/shared-moments/:id/respond", post(respond_shared_moment))
        .route("/characters/:id/chat", post(chat))
        .route("/characters/:id/chat/stream", post(chat_stream))
        .route("/characters/:id/prefs", get(get_prefs).put(put_prefs))
        .route("/characters/:id/layers", get(get_character_layers))
        .route("/characters/:id/layers/:key", axum::routing::put(put_character_layer))
        .route(
            "/characters/:id/world-entries",
            get(list_world_entries).post(create_world_entry),
        )
        .route(
            "/characters/:id/world-entries/reclassify",
            post(reclassify_world_entries),
        )
        .route(
            "/world-entries/:id",
            put(update_world_entry).delete(delete_world_entry),
        )
        .route("/characters/:id/memories", get(list_memories))
        .route("/memories/:id", put(update_memory).delete(delete_memory))
        .route(
            "/characters/:id/status-fields",
            get(list_status_fields).post(create_status_field),
        )
        .route(
            "/status-fields/:id",
            put(update_status_field).delete(delete_status_field),
        )
        .route(
            "/characters/:id/regex-rules",
            get(list_regex_rules).post(create_regex_rule),
        )
        .route(
            "/regex-rules/:id",
            put(update_regex_rule).delete(delete_regex_rule),
        )
        .route("/characters/:id/proactive", post(proactive_message))
        .route(
            "/characters/:id/anniversaries",
            get(list_anniversaries).post(create_anniversary),
        )
        .route("/anniversaries/:id", axum::routing::delete(delete_anniversary))
        .route(
            "/characters/:id/relationship-events",
            get(list_relationship_events),
        )
        .route("/characters/:id/diaries", get(list_diaries))
        .route("/characters/:id/diaries/generate", post(generate_diary))
        .route("/diaries/auto-check", post(diaries_auto_check))
        .route("/characters/:id/extract", post(extract_memories))
        .route("/characters/:id/theater/scenes", get(theater_scenes_list))
        .route(
            "/characters/:id/theater/presets/delete",
            post(theater_preset_delete),
        )
        .route(
            "/characters/:id/theater/scenes/save",
            post(theater_user_scene_save),
        )
        .route(
            "/theater/personas",
            get(theater_personas_list).post(theater_persona_create),
        )
        .route(
            "/theater/personas/:id",
            axum::routing::put(theater_persona_update).delete(theater_persona_delete),
        )
        .route("/characters/:id/theater/start", post(theater_start))
        .route("/characters/:id/theater/chat", post(theater_chat))
        .route("/characters/:id/theater/chat/stream", post(theater_chat_stream))
        .route("/characters/:id/theater/resume", post(theater_resume))
        .route("/characters/:id/theater/end", post(theater_end))
        .route("/backup/export", get(backup_export))
        .route("/plugins", get(list_plugins_handler))
        .route(
            "/plugins/:id",
            axum::routing::delete(plugin_uninstall),
        )
        .route("/plugins/:id/export", get(plugin_export))
        .route("/plugins/:id/attachment", get(plugin_attachment))
        .route("/plugins/:id/instructions", put(plugin_set_instructions))
        .route(
            "/plugins/:id/characters/:cid",
            put(plugin_set_character_enabled),
        )
        .route(
            "/plugins/:id/status-template/apply",
            post(plugin_apply_status_template),
        )
        .route("/logs", get(get_logs).post(post_log).delete(delete_logs))
        .route("/settings", get(get_settings).put(put_settings))
        .route("/weather/refresh", post(weather_refresh))
        .route("/tts/synthesize", post(tts_synthesize))
        .route(
            "/model-profiles",
            get(list_model_profiles).post(create_model_profile),
        )
        .route(
            "/model-profiles/:id",
            get(get_model_profile)
                .put(update_model_profile)
                .delete(delete_model_profile),
        )
        .route("/model-profiles/:id/test", post(test_model_profile))
        .route("/model-profiles/:id/models", get(list_profile_models))
        .merge(import_routes)
        .layer(axum::middleware::from_fn(
            move |req: axum::extract::Request, next: axum::middleware::Next| {
                let token = auth_token.clone();
                async move {
                    if token.is_empty() {
                        return next.run(req).await;
                    }
                    let provided = req
                        .headers()
                        .get("x-tazai-token")
                        .and_then(|v| v.to_str().ok())
                        .unwrap_or("");
                    if token_matches(provided, &token) {
                        next.run(req).await
                    } else {
                        err(
                            StatusCode::UNAUTHORIZED,
                            "unauthorized",
                            "本地服务鉴权失败，请重启应用后再试。",
                        )
                    }
                }
            },
        ))
        .with_state(Arc::new(state))
}

/// token 比较：长度与内容都参与，不提前短路（本地服务也别给时序留口）。
fn token_matches(provided: &str, expected: &str) -> bool {
    if expected.is_empty() {
        return true;
    }
    let (a, b) = (provided.as_bytes(), expected.as_bytes());
    let mut diff = (a.len() ^ b.len()) as u32;
    for i in 0..a.len().max(b.len()) {
        let x = a.get(i).copied().unwrap_or(0);
        let y = b.get(i).copied().unwrap_or(0);
        diff |= (x ^ y) as u32;
    }
    diff == 0
}

type ApiResult = Result<Response, Response>;

fn err(status: StatusCode, code: &str, message: &str) -> Response {
    // 模型类错误（model_timeout/model_error/model_empty）带 retryable，
    // 前端可直接展示「重试」；其余错误 retryable=false。
    let retryable = code.starts_with("model_");
    (
        status,
        Json(json!({"error": {"code": code, "message": message, "retryable": retryable}})),
    )
        .into_response()
}

/// 模型失败 -> HTTP 响应：超时 504，其余 502，信封同 err()。
fn model_err(failure: ModelFailure) -> Response {
    let (code, message) = failure;
    let status = if code == "model_timeout" {
        StatusCode::GATEWAY_TIMEOUT
    } else {
        StatusCode::BAD_GATEWAY
    };
    err(status, code, &message)
}
fn bad_request(message: &str) -> Response {
    err(StatusCode::BAD_REQUEST, "bad_request", message)
}
fn not_found(message: &str) -> Response {
    err(StatusCode::NOT_FOUND, "not_found", message)
}
fn ok_json(v: Value) -> Response {
    (StatusCode::OK, Json(v)).into_response()
}

/// ?summary=1 瘦身开关（0.1.17，「我」页只看计数/必要字段时用；
/// 不带或 summary=0 返回原全量响应，向后兼容）。
fn summary_requested(query: &HashMap<String, String>) -> bool {
    matches!(query.get("summary").map(|v| v.trim()), Some("1") | Some("true"))
}

// ---------- 输入小工具 ----------

fn opt_str(body: &Value, key: &str) -> Option<String> {
    body.get(key).and_then(|v| v.as_str()).map(|s| s.to_string())
}
fn opt_age(body: &Value) -> Option<Option<i64>> {
    // None=未提供；Some(None)=显式 null/无法解析；Some(Some(n))=数值。
    // 容错：数字字符串 "24"、浮点 24.0 也认（入口防护，不 panic 不报错）。
    match body.get("age") {
        None => None,
        Some(Value::Null) => Some(None),
        Some(Value::String(s)) => Some(s.trim().parse::<i64>().ok()),
        Some(v) => Some(
            v.as_i64()
                .or_else(|| v.as_f64().filter(|f| f.is_finite()).map(|f| f as i64)),
        ),
    }
}

/// 容错文本字段：字符串/数字/布尔/数组/对象都转文本（见 domain::value_to_text）。
fn opt_text(body: &Value, key: &str) -> Option<String> {
    body.get(key).map(value_to_text)
}

/// 导入/入住性别确认口径（0.1.18）：顶层 gender 带了（含空串=
/// 用户确认未知）以确认值为准，覆盖卡/包内值；没带或 null 才用
/// 卡/包内判出的 fallback。归一后空串=未知，绝不默认「女」。
fn confirmed_gender(body: &Value, fallback: &str) -> String {
    match body.get("gender") {
        Some(v) if !v.is_null() => normalize_gender(&value_to_text(v)).to_string(),
        _ => normalize_gender(fallback).to_string(),
    }
}

fn opt_i64(body: &Value, key: &str) -> Option<i64> {
    match body.get(key) {
        Some(Value::String(s)) => s.trim().parse::<i64>().ok(),
        Some(v) => v
            .as_i64()
            .or_else(|| v.as_f64().filter(|f| f.is_finite()).map(|f| f as i64)),
        None => None,
    }
}
fn check_age(age: Option<i64>) -> Result<(), Response> {
    match age {
        Some(a) if !(0..=150).contains(&a) => Err(bad_request("年龄不合理，请检查后再保存。")),
        _ => Ok(()),
    }
}
fn opt_bool(body: &Value, key: &str) -> Option<bool> {
    match body.get(key) {
        Some(Value::Bool(b)) => Some(*b),
        Some(Value::Number(n)) => n.as_i64().map(|i| i != 0),
        Some(Value::String(s)) => match s.trim() {
            "1" | "true" | "yes" | "on" => Some(true),
            "0" | "false" | "no" | "off" => Some(false),
            _ => None,
        },
        _ => None,
    }
}

// ---------- 角色 ----------


// ---------- 角色模式预设（0.1.15） ----------
// mode: long（长期养成，全开）/ light（轻量陪伴：主动/记忆/成长开，
// 日记/心事/生活线关）/ oneshot（一次性：全关，纯聊天/剧场）。
// 单项开关 mode_switches 可覆盖预设；存空串=跟预设走，存 JSON=
// 显式生效值。关掉只停生成/注入，不删已有数据，重新打开照常续上。

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct ModeSwitches {
    proactive: bool,
    diary: bool,
    memory_extract: bool,
    relationship_growth: bool,
    hearts: bool,
    life_events: bool,
    weekly_line: bool,
    shared_moments: bool,
    /// 0.1.17 从 hearts/life_events 拆出的随机事件独立开关。
    random_events: bool,
}

const MODE_SWITCH_KEYS: [&str; 9] = [
    "proactive", "diary", "memory_extract",
    "relationship_growth", "hearts", "life_events",
    "weekly_line", "shared_moments", "random_events",
];

impl ModeSwitches {
    fn to_json(self) -> Value {
        json!({
            "proactive": self.proactive,
            "diary": self.diary,
            "memory_extract": self.memory_extract,
            "relationship_growth": self.relationship_growth,
            "hearts": self.hearts,
            "life_events": self.life_events,
            "weekly_line": self.weekly_line,
            "shared_moments": self.shared_moments,
            "random_events": self.random_events,
        })
    }
    fn set(&mut self, key: &str, value: bool) {
        match key {
            "proactive" => self.proactive = value,
            "diary" => self.diary = value,
            "memory_extract" => self.memory_extract = value,
            "relationship_growth" => self.relationship_growth = value,
            "hearts" => self.hearts = value,
            "life_events" => self.life_events = value,
            "weekly_line" => self.weekly_line = value,
            "shared_moments" => self.shared_moments = value,
            "random_events" => self.random_events = value,
            _ => {}
        }
    }
}

/// 模式名归一：不认识/为空一律 long（存量与旧备份默认长期养成）。
fn normalize_mode(raw: &str) -> &'static str {
    match raw.trim() {
        "light" => "light",
        "oneshot" => "oneshot",
        _ => "long",
    }
}

fn mode_preset_switches(mode: &str) -> ModeSwitches {
    match normalize_mode(mode) {
        "light" => ModeSwitches {
            proactive: false, diary: false, memory_extract: true,
            relationship_growth: true, hearts: false, life_events: false,
            weekly_line: false, shared_moments: false, random_events: false,
        },
        "oneshot" => ModeSwitches {
            proactive: false, diary: false, memory_extract: false,
            relationship_growth: false, hearts: false, life_events: false,
            weekly_line: false, shared_moments: false, random_events: false,
        },
        _ => ModeSwitches {
            proactive: true, diary: true, memory_extract: true,
            relationship_growth: true, hearts: true, life_events: true,
            weekly_line: true, shared_moments: true, random_events: true,
        },
    }
}

/// 生效开关：预设打底，存量 JSON 里的显式值覆盖（坏 JSON/坏值忽略，
/// 不拖死角色读取）。
fn switches_from_stored(mode: &str, stored_json: &str) -> ModeSwitches {
    let mut switches = mode_preset_switches(mode);
    if let Ok(v) = serde_json::from_str::<Value>(stored_json) {
        for key in MODE_SWITCH_KEYS {
            if let Some(b) = opt_bool(&v, key) {
                switches.set(key, b);
            }
        }
        // 旧存量没有 random_events：旧前端把随机事件绑在
        // hearts+life_events 上（两者同值），据此推导，不擅自打开。
        if opt_bool(&v, "random_events").is_none()
            && (opt_bool(&v, "hearts").is_some() || opt_bool(&v, "life_events").is_some())
        {
            switches.random_events = switches.hearts && switches.life_events;
        }
    }
    switches
}

/// 接口 mode 字段：缺省/null=不改；写了必须是 long/light/oneshot，
/// 写错 400 整单拒绝（不悄悄回 long 让用户以为改了）。
fn parse_mode_field(body: &Value) -> Result<Option<String>, Response> {
    match body.get("mode") {
        None | Some(Value::Null) => Ok(None),
        Some(Value::String(v)) if matches!(v.trim(), "long" | "light" | "oneshot") => {
            Ok(Some(v.trim().to_string()))
        }
        Some(_) => Err(bad_request(
            "mode 只能是 long（长期养成）、light（轻量陪伴）或 oneshot（一次性），这次没有保存。",
        )),
    }
}

/// 把 body 里的开关合并到 base 上：只认 mode_switches 对象
/// （顶层同名字段与备份的 life_events/hearts 数组撞名，不做简写）。
/// 没带任何开关返回 None；已知键类型写错 400，未知键忽略。
fn parse_mode_switches_onto(
    body: &Value,
    base: ModeSwitches,
) -> Result<Option<ModeSwitches>, Response> {
    let mut switches = base;
    let mut seen = false;
    match body.get("mode_switches") {
        None | Some(Value::Null) => {}
        Some(obj @ Value::Object(_)) => {
            for key in MODE_SWITCH_KEYS {
                if obj.get(key).is_some() && !obj[key].is_null() {
                    let value = opt_bool(obj, key).ok_or_else(|| bad_request(
                        "mode_switches 里的开关要写 true 或 false，这次没有保存。",
                    ))?;
                    switches.set(key, value);
                    seen = true;
                }
            }
            // 旧前端没带 random_events、只带 hearts/life_events 时，
            // 随机事件跟随两者（旧绑定口径）；新前端带了就以它为准。
            if opt_bool(obj, "random_events").is_none()
                && (opt_bool(obj, "hearts").is_some()
                    || opt_bool(obj, "life_events").is_some())
            {
                switches.random_events = switches.hearts && switches.life_events;
            }
        }
        Some(_) => {
            return Err(bad_request(
                "mode_switches 要写成对象（如 {\"diary\":false}），这次没有保存。",
            ))
        }
    }
    Ok(if seen { Some(switches) } else { None })
}

/// 开关合并到某模式预设上（创建/导入/备份恢复用）。
fn parse_mode_switches(
    body: &Value,
    mode: &str,
) -> Result<Option<ModeSwitches>, Response> {
    parse_mode_switches_onto(body, mode_preset_switches(mode))
}

/// 解析一次创建/导入/更新请求里的模式输入，返回要落库的
/// (mode, mode_switches_json)；两者都没带返回 None。
/// 口径：只改 mode 时开关按新预设重置（存空串）；mode+开关一起带
/// 时开关合并到新预设；只带开关时合并到当前生效值（更新）或
/// long 预设（创建/导入）。
fn mode_input_of(
    body: &Value,
    current: Option<&CharacterRow>,
) -> Result<Option<(String, String)>, Response> {
    let mode = parse_mode_field(body)?;
    match (mode, current) {
        (Some(new_mode), _) => {
            let switches = parse_mode_switches(body, &new_mode)?;
            Ok(Some((
                new_mode,
                switches.map(|s| s.to_json().to_string()).unwrap_or_default(),
            )))
        }
        (None, Some(c)) => {
            let switches = parse_mode_switches_onto(body, c.switches)?;
            Ok(switches.map(|s| (c.mode.clone(), s.to_json().to_string())))
        }
        (None, None) => {
            let switches = parse_mode_switches(body, "long")?;
            Ok(switches.map(|s| ("long".to_string(), s.to_json().to_string())))
        }
    }
}

fn write_mode(
    conn: &Connection,
    id: i64,
    mode_input: &Option<(String, String)>,
) -> Result<(), Response> {
    if let Some((mode, switches_json)) = mode_input {
        conn.execute(
            "UPDATE characters SET mode=?1, mode_switches=?2 WHERE id=?3",
            params![mode, switches_json, id],
        )
        .map_err(db_err)?;
    }
    Ok(())
}

/// 接口 memory_tier 字段：缺省/null/空串=不带（默认均衡）；
/// 写了必须是五档 key（中文档名也认），写错 400 整单拒绝，
/// 不悄悄回均衡让用户以为选上了。
fn parse_memory_tier_field(body: &Value) -> Result<Option<String>, Response> {
    match body.get("memory_tier") {
        None | Some(Value::Null) => Ok(None),
        Some(Value::String(v)) if v.trim().is_empty() => Ok(None),
        Some(Value::String(v)) if memory_tier_known(v) => {
            Ok(Some(normalize_memory_tier(v).to_string()))
        }
        Some(_) => Err(bad_request(
            "memory_tier 只能是 strong（记得牢）、forgetful（容易忘）、sweet（只记甜蜜）、grudging（记仇）或 balanced（均衡），这次没有保存。",
        )),
    }
}

fn write_memory_tier(
    conn: &Connection,
    id: i64,
    tier: &Option<String>,
) -> Result<(), Response> {
    if let Some(tier) = tier {
        conn.execute(
            "UPDATE characters SET memory_tier=?1 WHERE id=?2",
            params![tier, id],
        )
        .map_err(db_err)?;
    }
    Ok(())
}

/// 从任意 JSON 对象里读记性档位（角色包 manifest / 酒馆卡兼容）：
/// memory_tier 与 memory_personality 两个字段名都认，值可以是
/// key/中文档名，或 {tier|id|value: ...} 对象；读不出回均衡。
fn memory_tier_of(obj: &Value) -> &'static str {
    for key in ["memory_tier", "memory_personality"] {
        match obj.get(key) {
            Some(Value::String(v)) if memory_tier_known(v) && !v.trim().is_empty() => {
                return normalize_memory_tier(v);
            }
            Some(Value::Object(inner)) => {
                for inner_key in ["tier", "id", "value", "name"] {
                    if let Some(Value::String(v)) = inner.get(inner_key) {
                        if memory_tier_known(v) && !v.trim().is_empty() {
                            return normalize_memory_tier(v);
                        }
                    }
                }
            }
            _ => {}
        }
    }
    "balanced"
}

/// 角色包 manifest 的记性档位：顶层与 character 子对象都认。
fn manifest_memory_tier(m: &Value) -> &'static str {
    let top = memory_tier_of(m);
    if top != "balanced" {
        return top;
    }
    // 顶层写了 balanced 与没写同义；再看 character 子对象，
    // 子对象写了具体档位以它为准。
    match m.get("character") {
        Some(character) => memory_tier_of(character),
        None => "balanced",
    }
}

/// 酒馆卡的记性档位：data.extensions / extensions / 顶层都认，
/// 卡里没写回均衡（预览明示均衡默认）。
fn card_memory_tier(card: &Value) -> &'static str {
    let data = card.get("data").unwrap_or(card);
    for obj in [
        data.get("extensions"),
        card.get("extensions"),
        Some(data),
        Some(card),
    ]
    .into_iter()
    .flatten()
    {
        let tier = memory_tier_of(obj);
        if tier != "balanced" {
            return tier;
        }
    }
    "balanced"
}

/// 某角色当前记性档位（衰减/记忆写入公式用）：读不出按均衡，
/// 绝不因为档位坏了拖死聊天。
fn character_memory_tier(conn: &Connection, character_id: i64) -> String {
    conn.query_row(
        "SELECT COALESCE(CAST(memory_tier AS TEXT),'balanced') FROM characters WHERE id=?1",
        [character_id],
        |r| r.get::<_, String>(0),
    )
    .map(|v| normalize_memory_tier(&v).to_string())
    .unwrap_or_else(|_| "balanced".to_string())
}

struct CharacterRow {
    id: i64,
    name: String,
    age: Option<i64>,
    summary: String,
    description: String,
    avatar_path: String,
    relationship: String,
    gender: String,
    source: String,
    theater_opening: String,
    alternate_greetings: Vec<String>,
    created_at: String,
    closeness: f64,
    trust: f64,
    initiative: f64,
    address_term: String,
    address_term_manual: bool,
    address_terms_by_stage: Vec<String>,
    unlocked_stage: i64,
    card_system_prompt: String,
    card_post_history: String,
    card_system_prompt_original: String,
    card_post_history_original: String,
    theater_prompt: String,
    met_date_text: String,
    use_card_system_prompt: bool,
    use_card_post_history: bool,
    city: String,
    emotion_value: f64,
    emotion_reason: String,
    emotion_updated_at: String,
    /// 0.1.11 分层：(key, text, source_kind, enabled)；空=旧角色走合并设定。
    layers: Vec<(String, String, String, bool)>,
    /// 0.1.15 角色模式：long/light/oneshot（已归一）。
    mode: String,
    /// 0.1.15 生效开关（预设+显式覆盖合并后）。
    switches: ModeSwitches,
    /// 记性性格档位 key（已归一，存量默认 balanced）。
    memory_tier: String,
    /// 喜好锚点（0.3.2）：逗号分隔，空=没设置。
    likes: String,
    /// TA 的音色 ID（0.4.0）：空=用 TTS 全局默认音色。
    voice_id: String,
}

fn load_character(conn: &Connection, id: i64) -> Result<Option<CharacterRow>, Response> {
    conn.query_row(
        "SELECT c.id,COALESCE(CAST(c.name AS TEXT),''),CAST(c.age AS INTEGER),COALESCE(CAST(c.summary AS TEXT),''),COALESCE(CAST(c.description AS TEXT),''),COALESCE(CAST(c.avatar_path AS TEXT),''),COALESCE(CAST(c.relationship AS TEXT),'陌生人'),COALESCE(CAST(c.gender AS TEXT),''),COALESCE(CAST(c.source AS TEXT),'manual'),COALESCE(CAST(c.theater_opening AS TEXT),''),COALESCE(CAST(c.alternate_greetings AS TEXT),'[]'),COALESCE(CAST(c.created_at AS TEXT),''),\
                COALESCE(CAST(r.closeness AS REAL),0.05),COALESCE(CAST(r.trust AS REAL),0.05),COALESCE(CAST(r.initiative AS REAL),0.10),COALESCE(CAST(r.address_term AS TEXT),'你'),COALESCE(CAST(r.unlocked_stage AS INTEGER),-1),COALESCE(CAST(c.card_system_prompt AS TEXT),''),COALESCE(CAST(c.card_post_history AS TEXT),''),COALESCE(CAST(c.use_card_system_prompt AS INTEGER),0),COALESCE(CAST(c.use_card_post_history AS INTEGER),0),COALESCE(CAST(c.city AS TEXT),''),COALESCE(CAST(r.emotion_value AS REAL),0),COALESCE(CAST(r.emotion_reason AS TEXT),''),COALESCE(CAST(r.emotion_updated_at AS TEXT),''),COALESCE(CAST(c.card_system_prompt_original AS TEXT),''),COALESCE(CAST(c.card_post_history_original AS TEXT),''),COALESCE(CAST(c.met_date AS TEXT),''),COALESCE(CAST(r.address_term_manual AS INTEGER),0),COALESCE(CAST(c.theater_prompt AS TEXT),''),COALESCE(CAST(r.address_terms_by_stage AS TEXT),'[]'),COALESCE(CAST(c.mode AS TEXT),'long'),COALESCE(CAST(c.mode_switches AS TEXT),''),COALESCE(CAST(c.memory_tier AS TEXT),'balanced'),COALESCE(CAST(c.likes AS TEXT),''),COALESCE(CAST(c.voice_id AS TEXT),'') \
         FROM characters c LEFT JOIN relationships r ON r.character_id=c.id WHERE c.id=?1",
        [id],
        |row| {
            // alternate_greetings 坏 JSON 不能静默变空（导出恢复会永久
            // 丢失多开场白）：记 ERROR 日志，本次按空处理不拖死整行。
            let alternate_raw: String = row.get(10)?;
            let alternate_greetings: Vec<String> =
                if alternate_raw.trim().is_empty() {
                    Vec::new()
                } else {
                    match serde_json::from_str::<Vec<String>>(&alternate_raw) {
                        Ok(v) => v
                            .into_iter()
                            .filter(|s| !s.trim().is_empty())
                            .take(MAX_ALTERNATE_GREETINGS)
                            .collect(),
                        Err(e) => {
                            log_conn_error(
                                conn,
                                "characters.load",
                                &format!(
                                    "角色 id={id} 的 alternate_greetings 不是合法 JSON 数组，已按空处理：{e}"
                                ),
                            );
                            Vec::new()
                        }
                    }
                };
            Ok(CharacterRow {
                id: row.get(0)?,
                name: row.get(1)?,
                age: row.get(2)?,
                summary: row.get(3)?,
                description: row.get(4)?,
                avatar_path: row.get(5)?,
                relationship: row.get(6)?,
                gender: normalize_gender(&row.get::<_, String>(7)?).to_string(),
                source: row.get(8)?,
                theater_opening: row.get(9)?,
                alternate_greetings,
                created_at: row.get(11)?,
                closeness: row.get(12)?,
                trust: row.get(13)?,
                initiative: row.get(14)?,
                address_term: row.get(15)?,
                unlocked_stage: row.get(16)?,
                card_system_prompt: row.get(17)?,
                card_post_history: row.get(18)?,
                use_card_system_prompt: row.get::<_, i64>(19)? != 0,
                use_card_post_history: row.get::<_, i64>(20)? != 0,
                city: row.get(21)?,
                emotion_value: row.get(22)?,
                emotion_reason: row.get(23)?,
                emotion_updated_at: row.get(24)?,
                card_system_prompt_original: row.get(25)?,
                card_post_history_original: row.get(26)?,
                met_date_text: row.get(27)?,
                address_term_manual: row.get::<_, i64>(28)? != 0,
                theater_prompt: row.get(29)?,
                address_terms_by_stage: serde_json::from_str::<Vec<String>>(&row.get::<_, String>(30)?)
                    .unwrap_or_default(),
                layers: Vec::new(),
                mode: normalize_mode(&row.get::<_, String>(31)?).to_string(),
                switches: switches_from_stored(
                    &row.get::<_, String>(31)?, &row.get::<_, String>(32)?),
                memory_tier: normalize_memory_tier(&row.get::<_, String>(33)?).to_string(),
                likes: row.get(34)?,
                voice_id: row.get(35)?,
            })
        },
    )
    .optional()
    .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))
    .map(|row| row.map(|mut c| {
        c.layers = load_character_layers(conn, c.id);
        c
    }))
}

/// 0.1.11 分层读取：表不存在（极旧库）或坏行都按无分层处理，不拖死角色。
fn load_character_layers(conn: &Connection, character_id: i64) -> Vec<(String, String, String, bool)> {
    conn.prepare(
        "SELECT layer_key,text,source_kind,enabled FROM character_layers WHERE character_id=?1",
    ).and_then(|mut stmt| {
        let rows = stmt.query_map([character_id], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?,
                r.get::<_, String>(2)?, r.get::<_, i64>(3)? != 0))
        })?;
        Ok(rows.filter_map(|r| r.ok()).collect())
    }).unwrap_or_default()
}

fn layer_text<'a>(c: &'a CharacterRow, key: &str) -> Option<&'a str> {
    c.layers.iter().find(|(k, _, _, _)| k == key).map(|(_, t, _, _)| t.as_str())
}
fn layer_enabled(c: &CharacterRow, key: &str) -> bool {
    c.layers.iter().find(|(k, _, _, _)| k == key).map(|(_, _, _, e)| *e).unwrap_or(false)
}
/// 分层注入上限：日常人设/TA日常/剧场规则各自封顶，不再合并截前 4000。
const LAYER_PERSONA_CAP: usize = 8000;
const LAYER_LIFE_CAP: usize = 4000;
const LAYER_RULES_CAP: usize = 4000;


/// 当前三维算出的阶段（未考虑已解锁不回落）。
fn computed_stage(c: &CharacterRow) -> i64 {
    relationship_stage(&c.relationship, c.closeness, c.trust, c.initiative)
}

/// 有效阶段：已解锁不因温和回落被收回；未初始化（-1）按当前三维算。
fn effective_stage(c: &CharacterRow) -> i64 {
    computed_stage(c).max(c.unlocked_stage).clamp(0, 4)
}

/// 五阶段称呼栏（归一 5 栏，空=该阶段自动）。
/// 旧手动称呼迁移：五栏全空且旧手动标记在时，旧称呼视为填在
/// 当前阶段栏（不填全部阶段，避免亲近后还喊初识的称呼、丢语义）。
fn address_stage_slots(c: &CharacterRow) -> Vec<String> {
    let mut slots: Vec<String> = (0..5)
        .map(|i| c.address_terms_by_stage.get(i).cloned().unwrap_or_default()
            .trim().chars().take(20).collect())
        .collect();
    if slots.iter().all(|s| s.is_empty()) && c.address_term_manual
        && !c.address_term.trim().is_empty() {
        slots[effective_stage(c) as usize] = c.address_term.trim().to_string();
    }
    slots
}

/// 当前阶段生效称呼：该阶段填了用填的；没填用存量（自动演化/提取值），
/// 但存量若是别的阶段栏的值（刚升阶段）则按当前阶段自动值。
fn resolved_address_term(c: &CharacterRow, user_name: &str) -> String {
    let slots = address_stage_slots(c);
    let stage = effective_stage(c) as usize;
    if !slots[stage].is_empty() { return slots[stage].clone(); }
    if slots.iter().enumerate().any(|(i, s)| i != stage && !s.is_empty() && s == &c.address_term) {
        return auto_address_term(&c.relationship, stage as i64, c.closeness, user_name);
    }
    c.address_term.clone()
}

/// 阶段变化后把存量称呼刷成新阶段生效值（填了用填的，没填自动）。
fn refresh_address_for_stage(conn: &Connection, c: &CharacterRow, stage: i64) {
    let slots = address_stage_slots(c);
    let slot = &slots[stage.clamp(0, 4) as usize];
    let term = if !slot.is_empty() {
        slot.clone()
    } else if c.address_term_manual && slots.iter().all(|s| s.is_empty()) {
        c.address_term.clone()
    } else {
        auto_address_term(&c.relationship, stage, c.closeness, &user_name_of(conn))
    };
    let _ = conn.execute(
        "UPDATE relationships SET address_term=?1 WHERE character_id=?2",
        params![term, c.id],
    );
}

/// 同步已解锁阶段：首次（-1）静默落基线不记事件；之后阶段上升才
/// 更新并往手账写一条关系变化。失败只记日志不挡主流程，返回有效阶段。
fn sync_stage(conn: &Connection, c: &CharacterRow) -> i64 {
    // 0.1.15 关系成长关：不解锁新阶段、不写关系变化记录，
    // 已解锁阶段与三维原样保留，重新打开后继续同步。
    if !c.switches.relationship_growth {
        return effective_stage(c);
    }
    let computed = computed_stage(c);
    if c.unlocked_stage < 0 {
        let _ = conn.execute(
            "INSERT OR IGNORE INTO relationships(character_id) VALUES(?1)",
            [c.id],
        );
        let _ = conn.execute(
            "UPDATE relationships SET unlocked_stage=?1 WHERE character_id=?2",
            params![computed, c.id],
        );
        refresh_address_for_stage(conn, c, computed);
        return computed;
    }
    if computed > c.unlocked_stage {
        let note = stage_change_note(&c.name, c.unlocked_stage, computed);
        let _ = conn.execute(
            "UPDATE relationships SET unlocked_stage=?1 WHERE character_id=?2",
            params![computed, c.id],
        );
        refresh_address_for_stage(conn, c, computed);
        let _ = conn.execute(
            "INSERT INTO relationship_events(character_id,from_stage,to_stage,note,created_at) \
             VALUES(?1,?2,?3,?4,?5)",
            params![c.id, c.unlocked_stage, computed, note, now_iso()],
        );
        return computed;
    }
    effective_stage(c)
}


/// 有效开场白列表（C 批 S4 孤儿处理）：主开场非空时 [主]+备选；
/// 存量孤儿（主空备选有）直接用备选，选场景/开演索引都按这个列表走，
/// 不出现「能选开场但没卡可开演」。
fn effective_greetings(c: &CharacterRow) -> Vec<&str> {
    let mut out: Vec<&str> = Vec::new();
    if !c.theater_opening.trim().is_empty() {
        out.push(c.theater_opening.as_str());
    }
    out.extend(c.alternate_greetings.iter().map(|g| g.as_str()));
    out
}

/// 卡片开场白按内容定的分寸 level（剧场级 L2/暧昧 L1/其余 L0）。
/// 主开场为空时按第一条有效开场（孤儿备选）定级。
fn theater_opening_level(c: &CharacterRow) -> Level {
    classify_content_level(effective_greetings(c).first().copied().unwrap_or(""))
}

/// 对话未读数：游标之后 TA 的日常消息条数（自己的消息、剧场消息不算）。
/// 无 prefs 行时游标按 0（新角色从第一条算起；存量基线在迁移时已设）。
fn chat_unread_count(conn: &Connection, character_id: i64) -> i64 {
    conn.query_row(
        "SELECT COUNT(*) FROM messages WHERE character_id=?1 AND kind='daily' \
         AND role='assistant' AND id>COALESCE((SELECT chat_seen_message_id \
         FROM character_prefs WHERE character_id=?1),0)",
        [character_id],
        |r| r.get(0),
    )
    .unwrap_or(0)
}

/// 把对话已读游标推到当前最大 daily 消息 id，返回新游标。
/// 打开聊天时调用；无消息时游标为 0。
fn mark_chat_seen(conn: &Connection, character_id: i64) -> Result<i64, String> {
    conn.execute(
        "INSERT OR IGNORE INTO character_prefs(character_id) VALUES(?1)",
        [character_id],
    )
    .map_err(|e| e.to_string())?;
    conn.execute(
        "UPDATE character_prefs SET chat_seen_message_id=COALESCE(\
         (SELECT MAX(id) FROM messages WHERE character_id=?1 AND kind='daily'),0) \
         WHERE character_id=?1",
        [character_id],
    )
    .map_err(|e| e.to_string())?;
    Ok(conn
        .query_row(
            "SELECT COALESCE(chat_seen_message_id,0) FROM character_prefs \
             WHERE character_id=?1",
            [character_id],
            |r| r.get(0),
        )
        .unwrap_or(0))
}

fn character_list_item(conn: &Connection, c: &CharacterRow) -> Value { character_list_item_tz(conn, c, 480) }
fn character_list_item_tz(conn: &Connection, c: &CharacterRow, offset_minutes: i32) -> Value {
    let (today_local, hour_local) = local_date_hour_with_offset(offset_minutes);
    // 0.0.19 对话/手账两页区分：都用已有数据换呈现——
    // 对话页要最近一条消息与时间；手账页要最近日记一句与最近纪念日。
    let (last_message, last_message_at, last_message_role) = conn
        .query_row(
            "SELECT content,created_at,role FROM messages \
             WHERE character_id=?1 AND kind='daily' AND msg_type!='opening' \
             ORDER BY id DESC LIMIT 1",
            [c.id],
            |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?,
                ))
            },
        )
        .optional()
        .ok()
        .flatten()
        .map(|(content, at, role)| {
            (
                truncate_chars(strip_status_bar(&content).0.trim(), 60),
                at,
                role,
            )
        })
        .unwrap_or_default();
    let (latest_diary_id, diary_snippet): (i64, String) = conn
        .query_row(
            "SELECT id,content FROM diaries WHERE character_id=?1 ORDER BY id DESC LIMIT 1",
            [c.id],
            |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?)),
        )
        .optional()
        .ok()
        .flatten()
        .map(|(id, content)| {
            (
                id,
                truncate_chars(content.trim().lines().next().unwrap_or("").trim(), 60),
            )
        })
        .unwrap_or_default();
    // 0.0.20 手账更新提示：新日记/新记忆超过已读游标才提示+红点，看过消失。
    let latest_memory_id: i64 = conn
        .query_row(
            "SELECT COALESCE(MAX(id),0) FROM memories WHERE character_id=?1",
            [c.id],
            |r| r.get(0),
        )
        .unwrap_or(0);
    let (seen_diary_id, seen_memory_id): (i64, i64) = conn
        .query_row(
            "SELECT COALESCE(journal_seen_diary_id,0),COALESCE(journal_seen_memory_id,0) \
             FROM character_prefs WHERE character_id=?1",
            [c.id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .unwrap_or((0, 0));
    let journal_update = if latest_diary_id > seen_diary_id && !diary_snippet.is_empty() {
        format!("📖 写了新日记 · {diary_snippet}")
    } else if latest_memory_id > seen_memory_id {
        "💭 记下了一件新事".to_string()
    } else {
        String::new()
    };
    let next_anniversary: String = {
        let today = today_local;
        let mut best: Option<(i64, String)> = None;
        if let Ok(mut stmt) = conn.prepare(
            "SELECT title,month,day FROM anniversaries WHERE character_id=?1",
        ) {
            if let Ok(rows) = stmt.query_map([c.id], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, i64>(1)?,
                    r.get::<_, i64>(2)?,
                ))
            }) {
                for row in rows.flatten() {
                    let (title, month, day) = row;
                    if !(1..=12).contains(&month) || !(1..=31).contains(&day) {
                        continue;
                    }
                    // 距下一次还有几天（今年过了算明年）。
                    let today_days = days_from_civil(today.0, today.1, today.2);
                    let mut diff = days_from_civil(today.0, month as u32, day as u32)
                        - today_days;
                    if diff < 0 {
                        diff = days_from_civil(today.0 + 1, month as u32, day as u32)
                            - today_days;
                    }
                    let label = if diff == 0 {
                        format!("今天是「{title}」")
                    } else {
                        format!("「{title}」还有 {diff} 天")
                    };
                    if best.as_ref().map(|(d, _)| diff < *d).unwrap_or(true) {
                        best = Some((diff, label));
                    }
                }
            }
        }
        best.map(|(_, label)| label).unwrap_or_default()
    };
    json!({
        "id": c.id,
        "name": c.name,
        "age": c.age,
        "summary": c.summary,
        "avatar_path": c.avatar_path,
        "relationship": c.relationship,
        "gender": c.gender,
        "pronoun": pronoun_for_gender(&c.gender),
        "address_term": c.address_term,
        "status_line": status_line(&c.relationship, c.closeness),
        "routine_status": routine_status(hour_local, c.id),
        "days_together": met_date_with_offset(c, offset_minutes).map(|met| days_together(met, today_local)),
        "has_theater_opening": !effective_greetings(c).is_empty(),
        "theater_opening_level": theater_opening_level(c).as_str(),
        "stage": effective_stage(c),
        "stage_name": stage_name(effective_stage(c)),
        "last_message": last_message,
        "last_message_at": last_message_at,
        "last_message_role": last_message_role,
        "unread_count": chat_unread_count(conn, c.id),
        "diary_snippet": diary_snippet,
        "journal_update": journal_update,
        "next_anniversary": next_anniversary,
        "mode": c.mode,
        "mode_switches": c.switches.to_json(),
        "memory_tier": c.memory_tier,
        "likes": c.likes,
        "voice_id": c.voice_id,
    })
}

/// 相识日期（本地）：created_at 是 UTC ISO，换算到 UTC+8 日期；
/// 读不出返回 None，绝不因为日期坏了拖死角色列表。
fn met_date(c: &CharacterRow) -> Option<(i64, u32, u32)> { met_date_with_offset(c, 480) }
fn met_date_with_offset(c: &CharacterRow, offset_minutes: i32) -> Option<(i64, u32, u32)> {
    parse_met_date(&c.met_date_text).or_else(|| local_date_of_iso_with_offset(&c.created_at, offset_minutes))
}

/// 纪念日上下文（日常/主动/日记注入）：今天正好是某个纪念日、
/// 或相识天数到整百/周年时，提醒她自然地提一句；平时不注入，
/// 不天天念叨。查库失败静默跳过，不挡聊天。
fn anniversary_context(conn: &Connection, c: &CharacterRow, local_time: Option<&str>) -> String {
    let today = resolve_local_date(local_time);
    let mut lines: Vec<String> = Vec::new();
    if let Some(met) = met_date(c) {
        let days = days_together(met, today);
        if days > 1 && (days % 100 == 0 || anniversary_is_today(met.1, met.2, today)) {
            lines.push(format!(
                "今天是你们相识的第 {days} 天，也是相识纪念日。可以自然地提一句、带一点仪式感，不要像报数一样念出来。"
            ));
        } else if days > 1 {
            lines.push(format!("你们已经相识 {days} 天了（心里有数即可，不用主动报数）。"));
        }
    }
    if let Ok(mut stmt) = conn.prepare(
        "SELECT COALESCE(CAST(title AS TEXT),''),COALESCE(CAST(month AS INTEGER),1),\
         COALESCE(CAST(day AS INTEGER),1) FROM anniversaries WHERE character_id=?1",
    ) {
        if let Ok(rows) = stmt.query_map([c.id], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?, r.get::<_, i64>(2)?))
        }) {
            for row in rows.flatten() {
                let (title, month, day) = row;
                if !title.trim().is_empty()
                    && anniversary_is_today(month as u32, day as u32, today)
                {
                    lines.push(format!(
                        "今天是「{}」这个日子，对你们有特别的意义。聊天时自然地提一句、带一点仪式感，不要像提醒事项一样念出来。",
                        title.trim()
                    ));
                }
            }
        }
    }
    if lines.is_empty() {
        String::new()
    } else {
        format!("【日子】\n{}\n", lines.join("\n"))
    }
}

fn character_detail(c: &CharacterRow) -> Value { character_detail_tz(c, 480) }
fn character_detail_tz(c: &CharacterRow, offset_minutes: i32) -> Value {
    let (today_local, hour_local) = local_date_hour_with_offset(offset_minutes);
    let mut detail = json!({
        "id": c.id,
        "name": c.name,
        "age": c.age,
        "summary": c.summary,
        "description": c.description,
        "avatar_path": c.avatar_path,
        "relationship": c.relationship,
        "gender": c.gender,
        "pronoun": pronoun_for_gender(&c.gender),
        "source": c.source,
        "theater_opening": c.theater_opening,
        "has_theater_opening": !effective_greetings(c).is_empty(),
        "theater_opening_level": theater_opening_level(c).as_str(),
        "closeness": c.closeness,
        "trust": c.trust,
        "initiative": c.initiative,
        "address_term": c.address_term,
        "status_line": status_line(&c.relationship, c.closeness),
        "closeness_text": closeness_text(c.closeness),
        "trust_text": trust_text(c.trust),
        "initiative_text": initiative_text(c.initiative),
        "created_at": c.created_at,
        "routine_status": routine_status(hour_local, c.id),
        "days_together": met_date_with_offset(c, offset_minutes).map(|met| days_together(met, today_local)),
        "stage": effective_stage(c),
        "stage_name": stage_name(effective_stage(c)),
        "stage_unlock_text": stage_unlock_text_for(effective_stage(c), &c.gender),
        "stage_next_hint": stage_next_hint_for(effective_stage(c), &c.gender),
        "city": c.city,
        "card_system_prompt_len": c.card_system_prompt.chars().count(),
        "card_post_history_len": c.card_post_history.chars().count(),
        "use_card_system_prompt": c.use_card_system_prompt,
        "use_card_post_history": c.use_card_post_history,
        "emotion_value": current_emotion(c),
        "emotion_text": emotion_label(current_emotion(c)),
        "emotion_reason": if current_emotion(c).abs() >= 0.05 { c.emotion_reason.clone() } else { String::new() },
    });
    // 0.1.1：卡指令全文/原版/相识日期（分开插入，避 json! 递归上限）。
    if let Some(obj) = detail.as_object_mut() {
        obj.insert("card_system_prompt".into(), json!(c.card_system_prompt));
        obj.insert("card_post_history".into(), json!(c.card_post_history));
        obj.insert("theater_prompt".into(), json!(c.theater_prompt));
        obj.insert("card_system_prompt_original".into(),
            json!(c.card_system_prompt_original));
        obj.insert("card_post_history_original".into(),
            json!(c.card_post_history_original));
        obj.insert("met_date".into(),
            json!(met_date(c).map(|(y, m, d)| format!("{y:04}-{m:02}-{d:02}"))));
        obj.insert("met_date_set".into(),
            json!(parse_met_date(&c.met_date_text).is_some()));
        // C 批：称呼手动优先标记 + 备选开场白全文（资料页编辑/删除用）。
        obj.insert("address_term_manual".into(), json!(c.address_term_manual));
        obj.insert("address_terms_by_stage".into(), json!(address_stage_slots(c)));
        obj.insert("alternate_greetings".into(), json!(c.alternate_greetings));
        // 0.1.15：模式与生效开关（前端模式选择/单项开关直接读）。
        obj.insert("mode".into(), json!(c.mode));
        obj.insert("mode_switches".into(), c.switches.to_json());
        obj.insert("memory_tier".into(), json!(c.memory_tier));
        obj.insert("likes".into(), json!(c.likes));
        obj.insert("voice_id".into(), json!(c.voice_id));
    }
    detail
}

/// 当前情绪（按半衰期 36 小时衰减后）。存量默认 0 中性。
fn current_emotion(c: &CharacterRow) -> f64 {
    let hours = days_since(&c.emotion_updated_at) * 24.0;
    if c.emotion_updated_at.trim().is_empty() { 0.0 } else { decayed_emotion(c.emotion_value, hours) }
}

/// 情绪注入（日常/主动/日记）：只在明显偏离中性时注入，避免天天念心情。
fn emotion_context(c: &CharacterRow) -> String {
    let v = current_emotion(c);
    if v.abs() < 0.1 { return String::new(); }
    let reason = if c.emotion_reason.trim().is_empty() { String::new() }
        else { format!("（因为{}）", c.emotion_reason.trim()) };
    format!("【你现在的心情】{}{}。让它自然影响你的语气和话量，不要直接报数值，也不要每句都提。\n",
        emotion_label(v), reason)
}

/// 建角色 + 按关系类型写 relationships 初始值 + 默认 prefs。返回新 id。
#[allow(clippy::too_many_arguments)]
fn insert_character(
    conn: &Connection,
    name: &str,
    age: Option<i64>,
    summary: &str,
    description: &str,
    relationship: &str,
    gender: &str,
    source: &str,
    theater_opening: &str,
) -> Result<i64, Response> {
    let rel = if relationship.trim().is_empty() {
        "陌生人"
    } else {
        relationship.trim()
    };
    conn.execute(
        "INSERT INTO characters(name,age,summary,description,avatar_path,relationship,gender,source,theater_opening,created_at) \
         VALUES(?1,?2,?3,?4,'',?5,?6,?7,?8,?9)",
        params![
            name, age, summary, description, rel, normalize_gender(gender), source,
            theater_opening, now_iso()
        ],
    )
    .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    let id = conn.last_insert_rowid();
    let (closeness, trust, initiative, address_term) = relationship_init(rel);
    conn.execute(
        "INSERT INTO relationships(character_id,closeness,trust,initiative,address_term,level,unlocked_stage) \
         VALUES(?1,?2,?3,?4,?5,'L0',?6)",
        params![
            id,
            closeness,
            trust,
            initiative,
            address_term,
            relationship_stage(rel, closeness, trust, initiative)
        ],
    )
    .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    conn.execute(
        "INSERT OR IGNORE INTO character_prefs(character_id,theater_level_enabled,proactive_freq,level) \
         VALUES(?1,0,'normal','L0')",
        [id],
    )
    .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    Ok(id)
}

async fn health() -> Response { ok_json(json!({"ok": true})) }

/// 运行日志：GET 查看/导出、POST 前端上报、DELETE 清空。
/// 落盘统一走 app_log（512KB 轮转 + 密钥/聊天内容脱敏 + 防注入清洗）。
async fn get_logs(State(state): State<Arc<AppState>>) -> ApiResult {
    Ok(ok_json(json!({"text": read_logs(&state.db_path)})))
}
async fn post_log(State(state): State<Arc<AppState>>, Json(body): Json<Value>) -> ApiResult {
    app_log(
        &state.db_path,
        opt_str(&body, "level").as_deref().unwrap_or("INFO"),
        opt_str(&body, "event").as_deref().unwrap_or("app"),
        &opt_str(&body, "message").unwrap_or_default(),
    );
    Ok(ok_json(json!({"ok": true})))
}
async fn delete_logs(State(state): State<Arc<AppState>>) -> ApiResult {
    clear_logs(&state.db_path);
    Ok(ok_json(json!({"ok": true})))
}

fn tz_offset_of(q: &HashMap<String,String>) -> i32 { q.get("tz_offset_minutes").and_then(|v| v.parse().ok()).filter(|v| (-720..=840).contains(v)).unwrap_or(480) }
async fn list_characters(State(state): State<Arc<AppState>>, Query(q): Query<HashMap<String,String>>) -> ApiResult {
    let offset_minutes = tz_offset_of(&q);
    let conn = state.conn()?;
    let mut stmt = conn
        .prepare("SELECT CAST(id AS INTEGER) FROM characters ORDER BY CAST(id AS INTEGER) ASC")
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    let mut ids: Vec<i64> = Vec::new();
    let mut unreadable = 0usize;
    for row in stmt
        .query_map([], |r| r.get::<_, i64>(0))
        .map_err(|e| {
            app_log(&state.db_path, "ERROR", "characters.load", &format!("角色列表查询失败：{e}"));
            err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string())
        })?
    {
        match row {
            Ok(id) => ids.push(id),
            Err(_) => unreadable += 1,
        }
    }
    drop(stmt);
    if unreadable > 0 {
        app_log(
            &state.db_path,
            "ERROR",
            "characters.load",
            &format!("有 {unreadable} 行角色 id 读不出，已跳过"),
        );
    }
    let mut out = Vec::new();
    for id in ids {
        // 单行坏数据跳过并记日志，绝不拖死整表（0.0.14）。
        match load_character(&conn, id) {
            Ok(Some(c)) => out.push(character_list_item_tz(&conn, &c, offset_minutes)),
            Ok(None) => {}
            Err(_) => app_log(
                &state.db_path,
                "ERROR",
                "characters.load",
                &format!("跳过读不出的角色 id={id}"),
            ),
        }
    }
    // 日志降噪：角色列表成功返回是高频日常事件，不再记 INFO，只留上面的 ERROR。
    Ok(ok_json(Value::Array(out)))
}

async fn create_character(
    State(state): State<Arc<AppState>>,
    Json(body): Json<Value>,
) -> ApiResult {
    let name = opt_str(&body, "name").unwrap_or_default();
    if name.trim().is_empty() {
        return Err(bad_request("名字不能为空。"));
    }
    let age = opt_age(&body).flatten();
    check_age(age)?;
    // 0.1.15 模式预设：先校验，写错整单拒绝不建半个角色。
    let mode_input = mode_input_of(&body, None)?;
    // 记性性格档位：可选五档，缺省均衡；写错整单拒绝。
    let memory_tier = parse_memory_tier_field(&body)?;
    let conn = state.conn()?;
    let description = opt_str(&body, "description").unwrap_or_default();
    let summary = opt_str(&body, "summary").unwrap_or_default();
    let summary = if summary.trim().is_empty() {
        first_sentence_summary(&description)
    } else {
        summary.trim().to_string()
    };
    let id = insert_character(
        &conn,
        name.trim(),
        age,
        &summary,
        description.trim(),
        &opt_text(&body, "relationship").unwrap_or_else(|| "陌生人".into()),
        &opt_text(&body, "gender").unwrap_or_default(),
        "manual",
        opt_str(&body, "theater_opening").unwrap_or_default().trim(),
    )?;
    if let Some(md) = opt_str(&body, "met_date") {
        if let Some((y, m, d)) = parse_met_date(&md) {
            let _ = conn.execute("UPDATE characters SET met_date=?1 WHERE id=?2",
                params![format!("{y:04}-{m:02}-{d:02}"), id]);
        }
    }
    write_mode(&conn, id, &mode_input)?;
    write_memory_tier(&conn, id, &memory_tier)?;
    let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
    Ok((StatusCode::CREATED, Json(character_detail(&c))).into_response())
}


/// 导入确认页预览（0.1.0）：只解析不落库。取消导入不写任何数据。
async fn import_preview(
    State(state): State<Arc<AppState>>,
    Json(body): Json<Value>,
) -> ApiResult {
    let card = match body.get("card") {
        Some(c) if !c.is_null() => c.clone(),
        _ if body.get("name").is_some() || body.get("data").is_some() || body.get("spec").is_some() => body.clone(),
        _ => return Err(bad_request("缺少角色卡内容（card），请重新选择角色卡文件。")),
    };
    let parsed = parse_tavern_card(&card).map_err(|m| bad_request(&m))?;
    let (regex_rules, _) = parse_regex_rules_input(&card);
    // 状态字段：开场白（含多开场白）状态栏里出现的字段名。
    let mut status_labels: Vec<String> = Vec::new();
    for text in std::iter::once(&parsed.first_mes).chain(parsed.alternate_greetings.iter()) {
        for (label, _) in strip_status_bar(text).1 {
            if !status_labels.contains(&label) { status_labels.push(label); }
        }
        // 卡自带状态字段名不在内置白名单里：状态栏标题后的「字段: 值」行也认。
        let mut in_block = false;
        for line in text.lines() {
            let line = line.trim().trim_matches('*');
            if line.contains("状态栏") || line.eq_ignore_ascii_case("status") {
                in_block = true; continue;
            }
            if in_block {
                if line.is_empty() { continue; }
                let parts: Vec<&str> = line.splitn(2, [':', '：']).collect();
                if parts.len() == 2 {
                    let label = parts[0].trim().trim_matches(['*', '[', ']', '【', '】']).trim().to_string();
                    if !label.is_empty() && label.chars().count() <= 12
                        && !status_labels.contains(&label) {
                        status_labels.push(label);
                    }
                }
            }
        }
    }
    // 状态栏识别结果（0.1.1 定版）：识别成功用卡的；卡没有/识别不出走默认，
    // 卡内状态段剥离不污染正文。确认页明说原因。
    let has_status_marker = std::iter::once(&parsed.first_mes)
        .chain(parsed.alternate_greetings.iter())
        .any(|t| t.contains("【状态】") || t.contains("【状态栏】")
            || t.contains("状态栏") || t.to_ascii_lowercase().contains("status"));
    let (status_source, status_note) = if !status_labels.is_empty() {
        ("card", format!("识别到卡自带状态栏（{}），演出时用卡的，默认状态栏不生效。",
            status_labels.join("、")))
    } else if has_status_marker {
        ("unrecognized", "卡里有状态段但没识别出字段，演出时走默认状态栏，卡内状态段会剥离不进正文。".to_string())
    } else {
        ("none", "这张卡没有自带状态栏，演出时显示默认状态。".to_string())
    };
    // 去开关定版：用户自己的卡不遮蔽，确认页明示分级标注与依据即可，
    // 卡内指令可勾选启用（由用户负责）。
    let conn = state.conn()?;
    let _ = &conn;
    let theater_level_installed_flag = true;
    let opening_level = classify_content_level(&parsed.first_mes);
    let system_level = classify_content_level(&parsed.system_prompt);
    let post_level = classify_content_level(&parsed.post_history_instructions);
    let summary_level = classify_content_level(&parsed.summary);
    // 整卡判定（标注诚实批）：人设/场景（description 合并段）+简介+开场+
    // 备选开场+示例对话+卡内指令+世界书综合判；含蓄设定靠弱语境聚合。
    let mut card_sections: Vec<&str> = vec![
        &parsed.description, &parsed.summary, &parsed.first_mes,
        &parsed.example_dialogue, &parsed.system_prompt,
        &parsed.post_history_instructions,
    ];
    card_sections.extend(parsed.alternate_greetings.iter().map(|g| g.as_str()));
    let card_entries: Vec<(String, String, Level)> = parsed.world_entries.iter()
        .map(|e| (e.keywords.clone(), e.content.clone(), e.level)).collect();
    let assessment = crate::domain::assess_card_level(&card_sections, &card_entries);
    let status_l2_count = status_labels.iter()
        .filter(|l| status_field_level(l, "") == Level::L2).count();
    let has_theater_level_content = assessment.level == Level::L2 || status_l2_count > 0;
    let theater_level_evidence = assessment.evidence + status_l2_count;
    let mask = |text: &str, level: Level| -> String {
        if !theater_level_installed_flag && level == Level::L2 && !text.trim().is_empty() {
            "含剧场级内容".to_string()
        } else {
            text.to_string()
        }
    };
    let visible_status_labels: Vec<String> = if theater_level_installed_flag {
        status_labels.clone()
    } else {
        status_labels.iter()
            .filter(|l| status_field_level(l, "") != Level::L2)
            .cloned()
            .collect()
    };
    let status_note = if !theater_level_installed_flag
        && visible_status_labels.len() != status_labels.len()
    {
        if visible_status_labels.is_empty() {
            "卡里含剧场级内容，演出时显示默认状态。".to_string()
        } else {
            format!(
                "识别到卡自带状态栏（{}），另含剧场级内容。",
                visible_status_labels.join("、")
            )
        }
    } else {
        status_note
    };
    Ok(ok_json(json!({
        "name": parsed.name,
        // 卡内性别归一（女/男/其他）；空串=判不出，前端请用户确认，
        // 后端不默认「女」（0.1.18）。
        "gender": parsed.gender,
        "summary": mask(&parsed.summary, summary_level),
        "description_len": parsed.description.chars().count(),
        "has_opening": !parsed.first_mes.trim().is_empty(),
        "opening_preview": if !theater_level_installed_flag && opening_level == Level::L2 {
            "含剧场级内容".to_string()
        } else {
            truncate_chars(strip_status_bar(&parsed.first_mes).0.trim(), 120)
        },
        "alternate_greetings": parsed.alternate_greetings.len(),
        "world_entries": parsed.world_entries.len(),
        "world_entry_levels": level_counts_json(assessment.entry_levels.iter().copied()),
        "regex_rules": regex_rules.len(),
        "status_fields": visible_status_labels,
        "status_source": status_source,
        "status_note": status_note,
        "theater_level_installed": theater_level_installed_flag,
        "has_theater_level_content": has_theater_level_content,
        "theater_level_evidence": theater_level_evidence,
        "system_prompt": mask(&parsed.system_prompt, system_level),
        "system_prompt_len": parsed.system_prompt.chars().count(),
        "system_prompt_warnings": if !theater_level_installed_flag && system_level == Level::L2 {
            Vec::<String>::new()
        } else {
            card_instruction_warnings(&parsed.system_prompt)
        },
        "post_history_instructions": mask(&parsed.post_history_instructions, post_level),
        "post_history_len": parsed.post_history_instructions.chars().count(),
        "post_history_fills_theater_prompt": !parsed.post_history_instructions.trim().is_empty(),
        "post_history_warnings": if !theater_level_installed_flag && post_level == Level::L2 {
            Vec::<String>::new()
        } else {
            card_instruction_warnings(&parsed.post_history_instructions)
        },
        // 记性性格档位：卡里写了按卡的，没写均衡默认（预览明示）。
        "memory_tier": card_memory_tier(&card),
    })))
}

async fn import_character(
    State(state): State<Arc<AppState>>,
    Json(body): Json<Value>,
) -> ApiResult {
    // 入口防护：card 缺失时若 body 本身像一张卡（name/data/spec 任一）直接用 body；
    // card 为 JSON 字符串、字段类型怪异等由 parse_tavern_card 容错。
    let card = match body.get("card") {
        Some(c) if !c.is_null() => c.clone(),
        _ if body.get("name").is_some() || body.get("data").is_some() || body.get("spec").is_some() => {
            body.clone()
        }
        _ => {
            app_log(&state.db_path, "WARN", "character.import", "角色卡导入缺少卡内容，已拒绝");
            return Err(bad_request("缺少角色卡内容（card），请重新选择角色卡文件。"));
        }
    };
    let parsed = parse_tavern_card(&card).map_err(|m| {
        app_log(&state.db_path, "WARN", "character.import", &format!("角色卡导入校验失败：{m}"));
        bad_request(&m)
    })?;
    let age = opt_age(&body).flatten();
    check_age(age)?;
    // 0.1.15 导入时可选模式（确认页选），先校验再开事务。
    let mode_input = mode_input_of(&body, None)?;
    // 记性档位：确认页带了以确认页为准，没带读卡内声明，再没写均衡。
    let memory_tier = match parse_memory_tier_field(&body)? {
        Some(tier) => Some(tier),
        None => Some(card_memory_tier(&card).to_string()),
    };
    let relationship = opt_text(&body, "relationship")
        .filter(|r| !r.trim().is_empty())
        .unwrap_or_else(|| "陌生人".into());
    let mut conn = state.conn()?;
    // 导入即展开宏：description/summary/first_mes/世界书（user_name 空用「你」）。
    let user_name = user_name_of(&conn);
    let summary = expand_macros(&parsed.summary, &user_name, &parsed.name);
    let description = expand_macros(&parsed.description, &user_name, &parsed.name);
    // 0.0.6：开场白只进小剧场。first_mes 宏展开后原样存 theater_opening
    // （保留状态栏，剧场开场时再剥离入 status），不写 daily opening 消息，
    // 日常线不显示、不注入。
    let first_mes = if parsed.first_mes.trim().is_empty() {
        parsed.alternate_greetings.first().cloned().unwrap_or_default()
    } else { parsed.first_mes.clone() };
    // 多开场白存原文宏，选场景时按本场身份展开；主开场已展开存 theater_opening。
    let alternate_json = serde_json::to_string(&parsed.alternate_greetings).unwrap_or_else(|_| "[]".into());
    let theater_opening = expand_macros(&first_mes, &user_name, &parsed.name)
        .trim()
        .to_string();
    let (regex_rules, _) = parse_regex_rules_input(&card);
    if parsed.world_entries.len() > MAX_WORLD_ENTRIES_PER_CHARACTER
        || regex_rules.len() > MAX_REGEX_RULES_PER_CHARACTER
        || parsed.alternate_greetings.len() > MAX_ALTERNATE_GREETINGS
    {
        return Err(bad_request(
            "这张角色卡附带的世界书/正则/多开场白太多，已取消导入（原有数据未改动）。",
        ));
    }
    let gender_input = confirmed_gender(&body, &parsed.gender);
    let imported_regex_rules = regex_rules.len();
    let imported_world_entries = parsed.world_entries.len();
    // 整卡导入一个事务：中途失败不留半个角色。
    let id = {
        let tx = conn
            .transaction()
            .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
        let id = insert_character(
            &tx,
            &parsed.name,
            age,
            &summary,
            &description,
            &relationship,
            &gender_input,
            "tavern",
            &theater_opening,
        )?;
        write_mode(&tx, id, &mode_input)?;
        write_memory_tier(&tx, id, &memory_tier)?;
        tx.execute("UPDATE characters SET alternate_greetings=?1 WHERE id=?2", params![alternate_json, id]).map_err(db_err)?;
        // 卡内指令原文存档；系统提示词勾选才注入（原口径）。
        // PHI 默认填入该角色剧场提示词（只在剧场注入），确认页可取消；
        // 已有剧场提示词时不覆盖用户已编辑内容。
        let existing_prompt: String = tx.query_row(
            "SELECT COALESCE(CAST(theater_prompt AS TEXT),'') FROM characters WHERE id=?1",
            [id], |r| r.get(0)).unwrap_or_default();
        // PHI 三选一：theater_prompt（默认，只剧场）/ card_instruction
        // （每轮生效，日常+剧场）/ none（不启用）。旧字段兼容映射。
        let phi_placement = opt_str(&body, "phi_placement").unwrap_or_else(|| {
            if opt_bool(&body, "use_card_post_history").unwrap_or(false) {
                "card_instruction".to_string()
            } else if opt_bool(&body, "fill_theater_prompt").unwrap_or(true) {
                "theater_prompt".to_string()
            } else {
                "none".to_string()
            }
        });
        let fill_theater = phi_placement == "theater_prompt"
            && existing_prompt.trim().is_empty()
            && !parsed.post_history_instructions.trim().is_empty();
        tx.execute(
            "UPDATE characters SET card_system_prompt=?1, card_post_history=?2, \
             use_card_system_prompt=?3, use_card_post_history=?4, \
             card_system_prompt_original=?1, card_post_history_original=?2, \
             theater_prompt=?5 WHERE id=?6",
            params![
                parsed.system_prompt, parsed.post_history_instructions,
                opt_bool(&body, "use_card_system_prompt").unwrap_or(false) as i64,
                (phi_placement == "card_instruction") as i64,
                if fill_theater {
                    truncate_chars(parsed.post_history_instructions.trim(), 12_000)
                } else { existing_prompt },
                id
            ],
        ).map_err(db_err)?;
        if let Some(md) = opt_str(&body, "met_date") {
            if let Some((y, m, d)) = parse_met_date(&md) {
                tx.execute("UPDATE characters SET met_date=?1 WHERE id=?2",
                    params![format!("{y:04}-{m:02}-{d:02}"), id])
                    .map_err(db_err)?;
            }
        }
        // 整卡判定与预览同口径：条目默认随整卡抬升，明显日常保留。
        let mut import_sections: Vec<String> = vec![
            description.clone(), summary.clone(), theater_opening.clone(),
            parsed.example_dialogue.clone(), parsed.system_prompt.clone(),
            parsed.post_history_instructions.clone(),
        ];
        import_sections.extend(parsed.alternate_greetings.iter().cloned());
        let import_section_refs: Vec<&str> =
            import_sections.iter().map(|t| t.as_str()).collect();
        let import_entries: Vec<(String, String, Level)> = parsed.world_entries.iter()
            .map(|e| (e.keywords.clone(),
                      expand_macros(&e.content, &user_name, &parsed.name), e.level))
            .collect();
        let import_assessment =
            crate::domain::assess_card_level(&import_section_refs, &import_entries);
        for (idx, e) in parsed.world_entries.iter().enumerate() {
            let content = expand_macros(&e.content, &user_name, &parsed.name);
            // 自动分级：整卡抬升与逐条判定取高（宏展开后再判一次）。
            let level = import_assessment.entry_levels[idx]
                .max(classify_world_entry_level(&e.keywords, &content));
            tx.execute(
                "INSERT INTO world_entries(character_id,keywords,content,level,enabled,secondary_keywords,is_constant,probability,depth) VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9)",
                params![id, e.keywords, content, level.as_str(), e.enabled as i64, e.secondary_keywords, e.is_constant as i64, e.probability, e.depth],
            )
            .map_err(db_err)?;
        }
        // 酒馆卡正则脚本：data.extensions.regex_scripts + 顶层 regex_scripts。
        for rule in &regex_rules {
            insert_regex_rule(&tx, id, rule)?;
        }
        tx.commit().map_err(db_err)?;
        id
    };
    let c = load_character(&conn, id)?.ok_or_else(|| {
        app_log(
            &state.db_path,
            "ERROR",
            "character.import",
            &format!("角色卡导入后角色 id={id} 不可见"),
        );
        not_found("角色不存在。")
    })?;
    app_log(
        &state.db_path,
        "INFO",
        "character.import",
        &format!(
            "角色卡导入成功 id={id} 世界书 {imported_world_entries} 条 正则 {imported_regex_rules} 条"
        ),
    );
    let mut detail = character_detail(&c);
    detail["imported_world_entries"] = json!(imported_world_entries);
    detail["world_entry_levels"] = level_counts_json(
        crate::domain::assess_card_level(
            &[&description, &summary, &theater_opening, &parsed.example_dialogue,
              &parsed.system_prompt, &parsed.post_history_instructions],
            &parsed.world_entries.iter()
                .map(|e| (e.keywords.clone(), e.content.clone(), e.level))
                .collect::<Vec<_>>(),
        ).entry_levels.into_iter(),
    );
    detail["imported_regex_rules"] = json!(imported_regex_rules);
    Ok((StatusCode::CREATED, Json(detail)).into_response())
}

async fn get_character(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Query(q): Query<HashMap<String,String>>,
) -> ApiResult {
    let conn = state.conn()?;
    let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
    let mut detail = character_detail_tz(&c, tz_offset_of(&q));
    if let Some(obj) = detail.as_object_mut() {
        let user_name = user_name_of(&conn);
        obj.insert("address_terms_auto".into(), json!((0..5)
            .map(|s| auto_address_term(&c.relationship, s, c.closeness, &user_name))
            .collect::<Vec<_>>()));
        obj.insert("address_term".into(),
            json!(resolved_address_term(&c, &user_name)));
    }
    Ok(ok_json(detail))
}

async fn update_character(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    let conn = state.conn()?;
    let current = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
    // 0.1.15 模式预校验：mode/开关写错先 400，绝不半改其它字段。
    let mode_input = mode_input_of(&body, Some(&current))?;
    // C 批预校验：称呼/备选开场白类型不对先 400，绝不半改其它字段。
    // null 视为未提供（不改）；清空称呼请传空字符串，删光备选请传 []。
    let address_term_input: Option<String> = match body.get("address_term") {
        None | Some(Value::Null) => None,
        Some(Value::String(v)) => Some(v.clone()),
        Some(_) => {
            return Err(bad_request(
                "称呼要写成文字，这次没有保存（原有数据未改动）。",
            ))
        }
    };
    let address_slots_input: Option<Vec<String>> = match body.get("address_terms_by_stage") {
        None | Some(Value::Null) => None,
        Some(Value::Array(arr)) if arr.len() <= 5
            && arr.iter().all(|v| v.is_string()) => Some(
            (0..5).map(|i| arr.get(i).and_then(|v| v.as_str())
                .map(|s| truncate_chars(s.trim(), 20)).unwrap_or_default()).collect()),
        Some(_) => return Err(bad_request(
            "五阶段称呼要一条条写成文字，这次没有保存（原有数据未改动）。")),
    };
    let alternate_input: Option<Vec<String>> = match body.get("alternate_greetings") {
        None | Some(Value::Null) => None,
        Some(Value::Array(arr)) => {
            if arr.len() > MAX_ALTERNATE_GREETINGS {
                return Err(bad_request(&format!(
                    "备选开场白太多了（最多 {MAX_ALTERNATE_GREETINGS} 条），这次没有保存（原有数据未改动）。"
                )));
            }
            let mut out: Vec<String> = Vec::new();
            for v in arr {
                let Some(text) = v.as_str() else {
                    return Err(bad_request(
                        "备选开场白要一条条写成文字，这次没有保存（原有数据未改动）。",
                    ));
                };
                // 与备份口径一致：trim 后截 12000 字，空条过滤。
                let text = truncate_chars(text.trim(), 12_000);
                if !text.is_empty() {
                    out.push(text);
                }
            }
            Some(out)
        }
        Some(_) => {
            return Err(bad_request(
                "备选开场白要一条条写成文字，这次没有保存（原有数据未改动）。",
            ))
        }
    };
    // 只更新提供的字段；关系类型变更不重置三维（成长数据保留），
    // 但手动把关系改深时三维抬到该关系初始下限（只升不降），
    // 让阶段判定跟上用户亲手定的关系（如改成恋人直接进交心）。
    for (field, column) in [
        ("name", "name"),
        ("summary", "summary"),
        ("description", "description"),
        ("relationship", "relationship"),
        ("gender", "gender"),
        ("avatar_path", "avatar_path"),
        ("theater_opening", "theater_opening"),
        ("city", "city"),
        ("likes", "likes"),
        ("voice_id", "voice_id"),
    ] {
        if let Some(v) = opt_str(&body, field) {
            if field == "name" && v.trim().is_empty() {
                return Err(bad_request("名字不能为空。"));
            }
            let value = if field == "gender" {
                // 空/判不出存空串=未知保留，不默认「女」（0.1.18）。
                normalize_gender(&v).to_string()
            } else if field == "likes" {
                truncate_chars(v.trim(), 200)
            } else if field == "voice_id" {
                truncate_chars(v.trim(), 200)
            } else if field == "theater_opening" {
                truncate_chars(v.trim(), 12_000)
            } else {
                v.trim().to_string()
            };
            conn.execute(
                &format!("UPDATE characters SET {column}=?1 WHERE id=?2"),
                params![value, id],
            )
            .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
        }
    }
    // 0.1.1：卡内指令可编辑（注入用编辑版，原版副本不动，可恢复）。
    for (field, column) in [
        ("card_system_prompt", "card_system_prompt"),
        ("card_post_history", "card_post_history"),
        ("theater_prompt", "theater_prompt"),
    ] {
        if let Some(v) = opt_str(&body, field) {
            conn.execute(
                &format!("UPDATE characters SET {column}=?1 WHERE id=?2"),
                params![truncate_chars(&v, 12_000), id],
            ).map_err(db_err)?;
        }
    }
    if let Some(md) = opt_str(&body, "met_date") {
        let value = match parse_met_date(&md) {
            Some((y, m, d)) => format!("{y:04}-{m:02}-{d:02}"),
            None if md.trim().is_empty() => String::new(),
            None => return Err(bad_request("相识日期要写成 2025-06-01 这样的格式。")),
        };
        conn.execute("UPDATE characters SET met_date=?1 WHERE id=?2", params![value, id])
            .map_err(db_err)?;
    }
    for (field, column) in [
        ("use_card_system_prompt", "use_card_system_prompt"),
        ("use_card_post_history", "use_card_post_history"),
    ] {
        if let Some(b) = opt_bool(&body, field) {
            conn.execute(
                &format!("UPDATE characters SET {column}=?1 WHERE id=?2"),
                params![b as i64, id],
            ).map_err(db_err)?;
        }
    }
    if let Some(age) = opt_age(&body) {
        check_age(age)?;
        conn.execute("UPDATE characters SET age=?1 WHERE id=?2", params![age, id])
            .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    }
    if let Some(rel) = opt_str(&body, "relationship") {
        if !rel.trim().is_empty() {
            let (fc, ft, fi, _) = relationship_init(rel.trim());
            let _ = conn.execute(
                "INSERT OR IGNORE INTO relationships(character_id) VALUES(?1)",
                [id],
            );
            let _ = conn.execute(
                "UPDATE relationships SET closeness=MAX(closeness,?1), \
                 trust=MAX(trust,?2), initiative=MAX(initiative,?3) \
                 WHERE character_id=?4",
                params![fc, ft, fi, id],
            );
        }
    }
    // C 批 S3 称呼手动优先：非空写入并标记手动（提取/自动演化不再改）；
    // 空字符串取消手动，按当前关系/有效阶段/名字自动重算写入。
    if let Some(raw) = address_term_input {
        conn.execute(
            "INSERT OR IGNORE INTO relationships(character_id) VALUES(?1)",
            [id],
        )
        .map_err(db_err)?;
        let term = truncate_chars(raw.trim(), 20);
        if term.is_empty() {
            let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
            let auto = auto_address_term(
                &c.relationship,
                effective_stage(&c),
                c.closeness,
                &user_name_of(&conn),
            );
            conn.execute(
                "UPDATE relationships SET address_term=?1, address_term_manual=0 \
                 WHERE character_id=?2",
                params![auto, id],
            )
            .map_err(db_err)?;
        } else {
            conn.execute(
                "UPDATE relationships SET address_term=?1, address_term_manual=1 \
                 WHERE character_id=?2",
                params![term, id],
            )
            .map_err(db_err)?;
        }
    }
    // 0.1.7 五阶段称呼：全量写五栏；当前阶段填了即生效并标记手动，
    // 没填按自动值。旧 address_term 单栏输入仍兼容（见上）。
    if let Some(slots) = address_slots_input {
        conn.execute("INSERT OR IGNORE INTO relationships(character_id) VALUES(?1)", [id])
            .map_err(db_err)?;
        let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
        let stage = effective_stage(&c) as usize;
        let manual = !slots[stage].is_empty();
        let term = if manual { slots[stage].clone() } else {
            auto_address_term(&c.relationship, stage as i64, c.closeness, &user_name_of(&conn))
        };
        conn.execute(
            "UPDATE relationships SET address_terms_by_stage=?1, address_term=?2, \
             address_term_manual=?3 WHERE character_id=?4",
            params![serde_json::to_string(&slots).unwrap_or_else(|_| "[]".into()),
                    term, manual as i64, id],
        ).map_err(db_err)?;
    }
    // C 批 S4 备选开场白全文写（已预校验/过滤/截断）。
    if let Some(alternates) = alternate_input {
        conn.execute(
            "UPDATE characters SET alternate_greetings=?1 WHERE id=?2",
            params![
                serde_json::to_string(&alternates).unwrap_or_else(|_| "[]".into()),
                id
            ],
        )
        .map_err(db_err)?;
    }
    // 0.1.15 模式落库（已预校验）：只改 mode 按新预设重置开关，
    // 只改开关合并到当前生效值；关掉只停生成，不删数据。
    write_mode(&conn, id, &mode_input)?;
    let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
    sync_stage(&conn, &c);
    let mut c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
    // 孤儿规范化：主开场为空且备选非空时，第一条备选提升为主开场
    // 并从备选移除（只改备选/只改主开场/存量孤儿保存时都统一收口；
    // 删光主+备选则保持全空，选场景页无卡片开场场景）。
    if c.theater_opening.trim().is_empty() && !c.alternate_greetings.is_empty() {
        let promoted = c.alternate_greetings[0].clone();
        let rest: Vec<String> = c.alternate_greetings[1..].to_vec();
        conn.execute(
            "UPDATE characters SET theater_opening=?1, alternate_greetings=?2 WHERE id=?3",
            params![
                promoted,
                serde_json::to_string(&rest).unwrap_or_else(|_| "[]".into()),
                id
            ],
        )
        .map_err(db_err)?;
        c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
    }
    Ok(ok_json(character_detail(&c)))
}

async fn delete_character(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let conn = state.conn()?;
    let _ = conn.execute("DELETE FROM serial_progress WHERE character_id=?1", [id]);
    let _ = conn.execute("DELETE FROM random_event_triggers WHERE character_id=?1", [id]);
    let n = conn
        .execute("DELETE FROM characters WHERE id=?1", [id])
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    if n == 0 {
        return Err(not_found("角色不存在。"));
    }
    // 用户自己删光全部角色：置标记，启动时的空库自动恢复不要把角色带回来。
    let remaining: i64 = conn
        .query_row("SELECT COUNT(*) FROM characters", [], |r| r.get(0))
        .unwrap_or(-1);
    if remaining == 0 {
        if let Err(e) = set_setting(&conn, crate::db::INTENTIONALLY_EMPTIED_KEY, "1") {
            app_log(
                &state.db_path,
                "ERROR",
                "characters.delete",
                &format!("角色已删光但删光标记写入失败，重启可能自动恢复：{e}"),
            );
        }
    }
    Ok(ok_json(json!({"ok": true})))
}

// ---------- 清理与重置（0.1.13 界面批，独立可回滚） ----------

/// 清理聊天记录：只清日常聊天，记忆/日记/关系/剧场不受影响。
/// older_than_days>0 只清 N 天以前。
async fn clear_messages(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    let conn = state.conn()?;
    if load_character(&conn, id)?.is_none() {
        return Err(not_found("角色不存在。"));
    }
    let days = body.get("older_than_days").and_then(|v| v.as_i64()).unwrap_or(0).max(0);
    let deleted = if days > 0 {
        conn.execute(
            "DELETE FROM messages WHERE character_id=?1 AND kind='daily' \
             AND created_at < datetime('now', ?2)",
            params![id, format!("-{days} days")],
        ).map_err(db_err)?
    } else {
        conn.execute(
            "DELETE FROM messages WHERE character_id=?1 AND kind='daily'", [id],
        ).map_err(db_err)?
    };
    Ok(ok_json(json!({"ok": true, "deleted": deleted})))
}

/// 重置单个角色：清聊天/记忆/日记/关系进度/纪念日/生活事件/剧场场次，
/// 保留设定/头像/世界书/状态字段/正则/分层/扩展包启用。单事务。
async fn reset_character(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let mut conn = state.conn()?;
    let character = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
    let (closeness, trust, initiative, address_term) =
        relationship_init(&character.relationship);
    let stage = relationship_stage(&character.relationship, closeness, trust, initiative);
    let tx = conn.transaction().map_err(db_err)?;
    for table in [
        "messages", "memories", "diaries", "relationship_events",
        "anniversaries", "life_events", "theater_sessions", "serial_progress", "character_hearts",
        "weekly_lines", "keepsakes", "shared_moments", "daily_facts",
    ] {
        tx.execute(&format!("DELETE FROM {table} WHERE character_id=?1"), [id])
            .map_err(db_err)?;
    }
    tx.execute(
        "INSERT INTO relationships(character_id,closeness,trust,initiative,address_term,level,unlocked_stage,\
         last_extract_msg_id,turns_since_extract,emotion_value,emotion_reason,emotion_updated_at,\
         address_term_manual,address_terms_by_stage) \
         VALUES(?1,?2,?3,?4,?5,'L0',?6,0,0,0,'','',0,'[]') \
         ON CONFLICT(character_id) DO UPDATE SET closeness=?2,trust=?3,initiative=?4,\
         address_term=?5,level='L0',unlocked_stage=?6,last_extract_msg_id=0,\
         turns_since_extract=0,emotion_value=0,emotion_reason='',emotion_updated_at='',\
         address_term_manual=0,address_terms_by_stage='[]'",
        params![id, closeness, trust, initiative, address_term, stage],
    ).map_err(db_err)?;
    tx.execute(
        "UPDATE character_prefs SET journal_seen_diary_id=0,journal_seen_memory_id=0,chat_seen_message_id=0,\
         diary_auto_attempt_date='',life_event_attempt_date='',daily_fact_attempt_date='' WHERE character_id=?1",
        [id],
    ).map_err(db_err)?;
    // 状态字段值回初始（字段本身保留）。
    tx.execute("UPDATE status_fields SET value='' WHERE character_id=?1", [id])
        .map_err(db_err)?;
    tx.commit().map_err(db_err)?;
    Ok(ok_json(json!({"ok": true})))
}

/// 数据占用总览：每位 TA 聊天条数与文本占用（字节估算）。
async fn data_usage(State(state): State<Arc<AppState>>) -> ApiResult {
    let conn = state.conn()?;
    let mut stmt = conn.prepare(
        "SELECT c.id,c.name,COUNT(m.id),COALESCE(SUM(LENGTH(CAST(m.content AS BLOB))),0) \
         FROM characters c LEFT JOIN messages m \
           ON m.character_id=c.id AND m.kind='daily' \
         GROUP BY c.id,c.name ORDER BY c.id",
    ).map_err(db_err)?;
    let rows = stmt.query_map([], |r| {
        Ok(json!({
            "character_id": r.get::<_, i64>(0)?,
            "name": r.get::<_, String>(1)?,
            "message_count": r.get::<_, i64>(2)?,
            "bytes": r.get::<_, i64>(3)?,
        }))
    }).map_err(db_err)?;
    let mut items = Vec::new();
    for row in rows { items.push(row.map_err(db_err)?); }
    Ok(ok_json(json!({"items": items})))
}

// ---------- TA 的心事（0.1.13 界面批，独立可回滚） ----------

const WISH_WORDS: &[&str] = &["想要", "想去", "好想", "希望有一天", "愿望", "想吃", "想看", "想买"];
const COMPLAINT_WORDS: &[&str] = &[
    "你都不", "你好久", "为什么不理", "有点委屈", "好委屈", "有点难过",
    "有点失望", "你是不是忘了", "等了你好久",
];

/// 从 TA 的话里挑心愿/抱怨句（本地规则，不调模型、不花钱）。
fn heart_candidates(text: &str) -> Vec<(&'static str, String)> {
    let mut out = Vec::new();
    for sentence in text.split(|c| "。！？!?\n".contains(c)) {
        let sentence = sentence.trim();
        if sentence.chars().count() < 4 || sentence.chars().count() > 80 {
            continue;
        }
        if WISH_WORDS.iter().any(|w| sentence.contains(w)) {
            out.push(("wish", sentence.to_string()));
        } else if COMPLAINT_WORDS.iter().any(|w| sentence.contains(w)) {
            out.push(("complaint", sentence.to_string()));
        }
    }
    out
}

/// 打开心事页时懒提取：扫最近 TA 的日常消息与日记，去重落库，每次最多新加 5 条。
fn extract_hearts(conn: &Connection, character_id: i64) {
    let mut texts: Vec<(String, String, String)> = Vec::new();
    if let Ok(mut stmt) = conn.prepare(
        "SELECT content,created_at FROM messages WHERE character_id=?1 \
         AND kind='daily' AND role='assistant' ORDER BY id DESC LIMIT 200",
    ) {
        if let Ok(rows) = stmt.query_map([character_id], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
        }) {
            for row in rows.flatten() {
                texts.push((row.0, "聊天里说的".to_string(), row.1));
            }
        }
    }
    if let Ok(mut stmt) = conn.prepare(
        "SELECT content,created_at FROM diaries WHERE character_id=?1 ORDER BY id DESC LIMIT 30",
    ) {
        if let Ok(rows) = stmt.query_map([character_id], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
        }) {
            for row in rows.flatten() {
                texts.push((row.0, "日记里写的".to_string(), row.1));
            }
        }
    }
    let mut added = 0;
    for (text, source, at) in texts {
        if added >= 5 { break; }
        for (kind, content) in heart_candidates(&text) {
            if added >= 5 { break; }
            let exists: bool = conn.query_row(
                "SELECT 1 FROM character_hearts WHERE character_id=?1 AND content=?2",
                params![character_id, content], |_| Ok(true),
            ).unwrap_or(false);
            if !exists {
                let _ = conn.execute(
                    "INSERT INTO character_hearts(character_id,kind,content,source,status,created_at) \
                     VALUES(?1,?2,?3,?4,'open',?5)",
                    params![character_id, kind, content, source, at],
                );
                added += 1;
            }
        }
    }
}

async fn list_hearts(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let conn = state.conn()?;
    let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
    // 0.1.15 心事关：不再提取新心事，已有心事照常列出/处理。
    if c.switches.hearts {
        extract_hearts(&conn, id);
    }
    let mut stmt = conn.prepare(
        "SELECT id,kind,content,source,status,created_at FROM character_hearts \
         WHERE character_id=?1 ORDER BY status='open' DESC, id DESC LIMIT 100",
    ).map_err(db_err)?;
    let rows = stmt.query_map([id], |r| {
        Ok(json!({
            "id": r.get::<_, i64>(0)?, "kind": r.get::<_, String>(1)?,
            "content": r.get::<_, String>(2)?, "source": r.get::<_, String>(3)?,
            "status": r.get::<_, String>(4)?, "created_at": r.get::<_, String>(5)?,
        }))
    }).map_err(db_err)?;
    let mut items = Vec::new();
    for row in rows { items.push(row.map_err(db_err)?); }
    let open_count = items.iter().filter(|i| i["status"] == "open").count();
    Ok(ok_json(json!({"items": items, "open_count": open_count})))
}

async fn resolve_heart(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    let action = opt_str(&body, "action").unwrap_or_default();
    let status = match action.as_str() {
        "done" => "done",
        "seen" => "seen",
        _ => return Err(bad_request("action 只能是 done 或 seen。")),
    };
    let conn = state.conn()?;
    let changed = conn.execute(
        "UPDATE character_hearts SET status=?1,resolved_at=?2 WHERE id=?3",
        params![status, now_iso(), id],
    ).map_err(db_err)?;
    if changed == 0 {
        return Err(not_found("这条心事不存在。"));
    }
    // 0.1.16 心愿实现留纪念物进手账（抱怨不留）。
    if status == "done" {
        create_keepsake_for_heart(&conn, id);
    }
    Ok(ok_json(json!({"ok": true})))
}

// ---------- 一周生活线 / 心愿纪念物 / 共同小事（0.1.16） ----------
// 本地确定性生成，不调模型、不花钱：主题从身份/爱好/心愿长出，
// 相似主题两周冷却，约五分之一是安静周；每天推进一格，
// 主动/日记注入后标记已提，防重复念叨。关开关只停生成/注入不删数据。

fn civil_from_days(z: i64) -> (i64, u32, u32) {
    let z = z + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    (if m <= 2 { y + 1 } else { y }, m, d)
}

/// (本周一日期键, 今天是周内第几天 0=周一)
fn week_key_and_day(local_time: Option<&str>) -> (String, usize) {
    let (y, m, d) = resolve_local_date(local_time);
    let days = days_from_civil(y, m, d);
    let dow = ((days + 3).rem_euclid(7)) as usize;
    let (wy, wm, wd) = civil_from_days(days - dow as i64);
    (format!("{wy:04}-{wm:02}-{wd:02}"), dow)
}

fn life_hash(seed: &str) -> u64 {
    let mut h: u64 = 0xcbf2_9ce4_8422_2325;
    for b in seed.bytes() {
        h ^= b as u64;
        h = h.wrapping_mul(0x0000_0100_0000_01b3);
    }
    h
}

struct WeeklyTheme {
    key: &'static str,
    keywords: &'static [&'static str],
    title: &'static str,
    beats: [&'static str; 7],
}

const WEEKLY_THEMES: &[WeeklyTheme] = &[
    WeeklyTheme { key: "cooking", keywords: &["做饭", "厨", "美食", "吃", "烘焙", "菜"],
        title: "这周想把一道菜练熟",
        beats: ["翻了翻收藏的菜谱，挑了一道一直想试的", "去买了缺的调料，顺手带了点新鲜的菜",
            "第一次试做，火候差了一点，味道倒还行", "调整了配比，这次顺手多了",
            "做成了自己满意的版本，心里有点小得意", "想着哪天做给重要的人尝尝",
            "把这道菜记进了自己的小本子，算这周的小成就"] },
    WeeklyTheme { key: "music", keywords: &["音乐", "歌", "琴", "唱", "吉他", "钢琴"],
        title: "这周在练一首喜欢的歌",
        beats: ["把那首歌循环了几遍，决定这周练下来", "跟着谱子慢慢顺，手指还有点生",
            "卡在副歌那一段，练得有点烦躁", "突然顺过去了，自己都愣了一下",
            "录了一小段听，居然还不错", "边做别的事边哼，心情很好",
            "整首能完整弹/唱下来了，留作这周的纪念"] },
    WeeklyTheme { key: "reading", keywords: &["书", "读", "写", "诗", "小说", "文学"],
        title: "这周在慢慢读一本书",
        beats: ["翻开了搁置很久的那本书", "读到一段很喜欢的话，折了页角",
            "进度慢下来，但不急，慢慢看", "书里有句话一直在脑子里转",
            "读过半了，开始舍不得读完", "想把喜欢的段落分享给重要的人",
            "合上书，这周的阅读时光很安静很满足"] },
    WeeklyTheme { key: "garden", keywords: &["花", "植物", "园", "猫", "狗", "宠物"],
        title: "这周在照顾家里的小生命",
        beats: ["给阳台的花换了位置，晒晒太阳", "发现冒了新芽，盯着看了好一会儿",
            "浇水施肥，顺便擦了擦叶子", "有一株蔫蔫的，有点担心",
            "缓过来了，新叶舒展开", "拍了张照片留着，绿意很治愈",
            "一周下来都好好的，心里踏实"] },
    WeeklyTheme { key: "craft", keywords: &["手工", "画", "摄影", "拍", "手账", "编织"],
        title: "这周在做一件小手工",
        beats: ["把材料摊开，决定这周做完它", "起了个头，形状慢慢出来了",
            "做错了一处，拆了重来有点心疼", "越做越顺，手感回来了",
            "主体完成了，剩收尾的细节", "摆在桌上看了又看，挺满意",
            "收尾完成，这件小东西有了自己的位置"] },
    WeeklyTheme { key: "exercise", keywords: &["跑", "运动", "瑜伽", "散步", "健身", "游泳"],
        title: "这周想把作息动起来",
        beats: ["决定这周每天活动一会儿，先从散步开始", "出门走了一圈，风很舒服",
            "有点想偷懒，还是换了鞋出门", "身体轻快了些，睡得也沉",
            "走了一条没走过的路，发现一家小店", "状态不错，想把这个习惯留下来",
            "一周坚持下来了，给自己记一功"] },
    WeeklyTheme { key: "work", keywords: &["工作", "项目", "考试", "学习", "考研", "论文", "代码"],
        title: "这周有一件正事要推进",
        beats: ["把这周要做的事列了个清单", "开了头，比想象中顺利一点",
            "卡在一个难点上，查了不少资料", "换了个思路，慢慢通了",
            "进度过半，心里有底了", "收尾阶段，逐项核对",
            "这周的正事告一段落，松了口气"] },
    WeeklyTheme { key: "home", keywords: &["家", "房间", "整理", "收纳", "装修"],
        title: "这周在慢慢收拾自己的小窝",
        beats: ["看着有点乱的角落，决定这周整理它", "先清掉积攒的杂物，腾出空间",
            "翻到一件旧东西，想起些往事", "重新布置了小角落，顺眼多了",
            "添了一件小物件，房间有了新气息", "坐在收拾好的角落发了会儿呆",
            "小窝变舒服了，这周没白忙"] },
];

/// 选本周主题：爱好关键词加权 + 心愿优先，近两周主题冷却排除，
/// 同分用确定性散列轮换（同角色同周稳定，不同周换）。
fn pick_weekly_theme(
    profile_text: &str,
    open_wish: Option<&str>,
    recent_themes: &[String],
    seed: &str,
) -> Option<&'static WeeklyTheme> {
    let mut scored: Vec<(i64, u64, &'static WeeklyTheme)> = WEEKLY_THEMES.iter()
        .filter(|t| !recent_themes.iter().any(|r| r == t.key))
        .map(|t| {
            let mut score = t.keywords.iter().filter(|k| profile_text.contains(*k)).count() as i64 * 10;
            if let Some(wish) = open_wish {
                if t.keywords.iter().any(|k| wish.contains(k)) { score += 25; }
            }
            (score, life_hash(&format!("{seed}:{}", t.key)), t)
        }).collect();
    if scored.is_empty() {
        // 冷却把候选排空时退回全集（宁可重复也不空转）。
        scored = WEEKLY_THEMES.iter()
            .map(|t| (0, life_hash(&format!("{seed}:{}", t.key)), t)).collect();
    }
    scored.sort_by(|a, b| b.0.cmp(&a.0).then(b.1.cmp(&a.1)));
    scored.first().map(|(_, _, t)| *t)
}

#[derive(Clone)]
struct WeeklyLine {
    id: i64,
    week_key: String,
    theme: String,
    title: String,
    detail: String,
    beats: Vec<String>,
    status: String,
    last_mentioned_date: String,
    mention_count: i64,
}

fn load_weekly_line(conn: &Connection, character_id: i64, week_key: &str) -> Option<WeeklyLine> {
    conn.query_row(
        "SELECT id,week_key,theme,title,detail,beats_json,status,last_mentioned_date,mention_count \
         FROM weekly_lines WHERE character_id=?1 AND week_key=?2",
        params![character_id, week_key],
        |r| {
            let beats_json: String = r.get(5)?;
            Ok(WeeklyLine {
                id: r.get(0)?, week_key: r.get(1)?, theme: r.get(2)?,
                title: r.get(3)?, detail: r.get(4)?,
                beats: serde_json::from_str(&beats_json).unwrap_or_default(),
                status: r.get(6)?, last_mentioned_date: r.get(7)?, mention_count: r.get(8)?,
            })
        },
    ).ok()
}

/// 确保本周生活线存在（开关关时不生成）。安静周约五分之一，
/// 有未实现心愿时不安排安静周，先把心愿往前推。
fn ensure_weekly_line(conn: &Connection, c: &CharacterRow, local_time: Option<&str>)
    -> Option<WeeklyLine>
{
    if !c.switches.weekly_line { return None; }
    let (week_key, _) = week_key_and_day(local_time);
    if let Some(line) = load_weekly_line(conn, c.id, &week_key) {
        return Some(line);
    }
    let open_wish: Option<String> = conn.query_row(
        "SELECT content FROM character_hearts WHERE character_id=?1 AND kind='wish' \
         AND status='open' ORDER BY id DESC LIMIT 1",
        [c.id], |r| r.get(0)).ok();
    let recent: Vec<String> = conn.prepare(
        "SELECT theme FROM weekly_lines WHERE character_id=?1 AND week_key<?2 \
         ORDER BY week_key DESC LIMIT 2")
        .and_then(|mut stmt| {
            let rows = stmt.query_map(params![c.id, week_key], |r| r.get::<_, String>(0))?;
            Ok(rows.flatten().collect())
        }).unwrap_or_default();
    let seed = format!("{}:{}", c.id, week_key);
    let quiet = open_wish.is_none() && life_hash(&seed) % 5 == 4;
    let (theme, title, detail, beats, status) = if quiet {
        ("quiet".to_string(), "安静的一周".to_string(),
         "这周没有什么要赶的事，慢慢过日子。".to_string(),
         vec!["日子过得平平静静的".to_string(); 7], "quiet".to_string())
    } else {
        let profile = format!("{} {} {}", c.summary, c.description, c.relationship);
        let t = pick_weekly_theme(&profile, open_wish.as_deref(), &recent, &seed)?;
        let detail = match &open_wish {
            Some(wish) if t.keywords.iter().any(|k| wish.contains(k)) =>
                format!("和心里那个愿望有关：「{}」，这周往前推一小步。", truncate_chars(wish, 40)),
            _ => "是 TA 这周给自己找的一件具体小事，每天推进一点。".to_string(),
        };
        (t.key.to_string(), t.title.to_string(), detail,
         t.beats.iter().map(|b| b.to_string()).collect(), "active".to_string())
    };
    let _ = conn.execute(
        "INSERT OR IGNORE INTO weekly_lines(character_id,week_key,theme,title,detail,beats_json,\
         status,created_at,updated_at) VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?8)",
        params![c.id, week_key, theme, title, detail,
            serde_json::to_string(&beats).unwrap_or_else(|_| "[]".into()),
            status, now_iso()],
    );
    load_weekly_line(conn, c.id, &week_key)
}

fn mark_weekly_mentioned(conn: &Connection, line_id: i64, date: &str) {
    let _ = conn.execute(
        "UPDATE weekly_lines SET last_mentioned_date=?1, mention_count=mention_count+1, \
         updated_at=?2 WHERE id=?3",
        params![date, now_iso(), line_id]);
}

/// 生活线注入文本 + 待标记 id（主动/日记成功后标记，聊天不标记靠措辞防重复）。
fn weekly_context(conn: &Connection, c: &CharacterRow, local_time: Option<&str>, purpose: &str)
    -> (String, Option<i64>)
{
    let Some(line) = ensure_weekly_line(conn, c, local_time) else {
        return (String::new(), None);
    };
    let (_, dow) = week_key_and_day(local_time);
    let today = today_key(local_time);
    if line.status == "quiet" {
        return (format!(
            "【这周的生活】这周你过得安静，没有什么要赶的事。聊起来可以淡淡带一句这种松弛感，不要硬找话题、不要汇报行程。\n"),
            None);
    }
    let beat = line.beats.get(dow).cloned().unwrap_or_default();
    let mentioned_today = line.last_mentioned_date == today;
    match purpose {
        "proactive" => {
            if mentioned_today { return (String::new(), None); }
            (format!("【你这周在忙的事】{}。今天的进展：{}。这次主动找对方，可以自然分享这件正在推进的小事（一句带过，别像汇报进度）。\n",
                line.title, beat), Some(line.id))
        }
        "diary" => (format!("【你这周在忙的事】{}。今天的进展：{}。写日记时可以自然带上这条生活线的推进，和聊天里提过的保持一致。\n",
            line.title, beat), Some(line.id)),
        _ => {
            let guard = if mentioned_today {
                "今天已经提过这件事了，对方不主动聊起就不要再重复讲。"
            } else {
                "聊到相关话题时自然带出一句就够，不要每句都提、不要像汇报进度。"
            };
            (format!("【你这周在忙的事】{}（第 {}/7 天）。今天的进展：{}。{}\n",
                line.title, dow + 1, beat, guard), None)
        }
    }
}

/// 心愿实现 → 纪念物（幂等：同一心愿只留一件）。
fn create_keepsake_for_heart(conn: &Connection, heart_id: i64) {
    let row: Option<(i64, String, String)> = conn.query_row(
        "SELECT character_id,kind,content FROM character_hearts WHERE id=?1",
        [heart_id], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?))).ok();
    let Some((character_id, kind, content)) = row else { return };
    if kind != "wish" || content.trim().is_empty() { return; }
    let _ = conn.execute(
        "INSERT OR IGNORE INTO keepsakes(character_id,heart_id,title,quote,kept_date,created_at) \
         VALUES(?1,?2,?3,?4,?5,?6)",
        params![character_id, heart_id, truncate_chars(content.trim(), 30),
            truncate_chars(content.trim(), 120), today_key(None), now_iso()]);
}

/// 存量已实现心愿补纪念物（打开生活线时懒补，幂等）。
fn backfill_keepsakes(conn: &Connection, character_id: i64) {
    let ids: Vec<i64> = conn.prepare(
        "SELECT h.id FROM character_hearts h WHERE h.character_id=?1 AND h.kind='wish' \
         AND h.status='done' AND NOT EXISTS (SELECT 1 FROM keepsakes k \
         WHERE k.character_id=h.character_id AND k.heart_id=h.id) LIMIT 50")
        .and_then(|mut stmt| {
            let rows = stmt.query_map([character_id], |r| r.get::<_, i64>(0))?;
            Ok(rows.flatten().collect())
        }).unwrap_or_default();
    for id in ids { create_keepsake_for_heart(conn, id); }
}

/// 纪念物回调注入：约三天一次自然想起一件，不天天念。
fn keepsake_context(conn: &Connection, c: &CharacterRow, local_time: Option<&str>) -> String {
    let today = today_key(local_time);
    if life_hash(&format!("keepsake:{}:{}", c.id, today)) % 3 != 0 {
        return String::new();
    }
    let rows: Vec<(String, String)> = conn.prepare(
        "SELECT title,kept_date FROM keepsakes WHERE character_id=?1 ORDER BY id DESC LIMIT 20")
        .and_then(|mut stmt| {
            let mapped = stmt.query_map([c.id], |r| {
                Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)) })?;
            Ok(mapped.flatten().collect())
        }).unwrap_or_default();
    if rows.is_empty() { return String::new(); }
    let idx = (life_hash(&format!("pick:{}:{}", c.id, today)) as usize) % rows.len();
    let (title, kept_date) = &rows[idx];
    format!("【一件留着的纪念】「{title}」的心愿在 {kept_date} 实现了，纪念卡留在手账里。聊到相关话题时可以自然想起这件事，带着一点珍惜，不要刻意煽情。\n")
}

const SHARED_KINDS: &[(&str, &str)] = &[
    ("walk", "一起散步"),
    ("music", "一起听一首歌"),
    ("cook", "一起做一顿饭"),
    ("movie", "一起看一部电影"),
    ("tea", "一起喝杯茶慢慢聊"),
    ("stars", "一起看一会儿夜空"),
    ("read", "一起读几页书"),
    ("photo", "一起翻翻旧照片"),
];

/// 共同小事邀请：无未处理邀请、距上次邀请满 4 天、关系到熟悉阶段才发。
fn ensure_shared_invite(conn: &Connection, c: &CharacterRow, local_time: Option<&str>) {
    if !c.switches.shared_moments || effective_stage(c) < 1 { return; }
    let open: i64 = conn.query_row(
        "SELECT COUNT(*) FROM shared_moments WHERE character_id=?1 AND status='invited'",
        [c.id], |r| r.get(0)).unwrap_or(0);
    if open > 0 { return; }
    let (last_date, last_kind): (String, String) = conn.query_row(
        "SELECT invited_date,kind FROM shared_moments WHERE character_id=?1 \
         ORDER BY id DESC LIMIT 1", [c.id], |r| Ok((r.get(0)?, r.get(1)?)))
        .unwrap_or_default();
    let today = today_key(local_time);
    if !last_date.is_empty() {
        let parse = |s: &str| {
            let mut it = s.split('-');
            match (it.next(), it.next(), it.next()) {
                (Some(y), Some(m), Some(d)) => Some(days_from_civil(
                    y.parse().unwrap_or(0), m.parse().unwrap_or(1), d.parse().unwrap_or(1))),
                _ => None,
            }
        };
        if let (Some(a), Some(b)) = (parse(&today), parse(&last_date)) {
            if a - b < 4 { return; }
        }
    }
    let candidates: Vec<(&str, &str)> = SHARED_KINDS.iter()
        .filter(|(k, _)| *k != last_kind).cloned().collect();
    let idx = (life_hash(&format!("shared:{}:{}", c.id, today)) as usize) % candidates.len();
    let (kind, title) = candidates[idx];
    let _ = conn.execute(
        "INSERT INTO shared_moments(character_id,kind,title,status,invited_date,created_at) \
         VALUES(?1,?2,?3,'invited',?4,?5)",
        params![c.id, kind, title, today, now_iso()]);
}

/// 共同小事注入：未处理邀请可自然提一句；今天刚一起做过可回味。
fn shared_context(conn: &Connection, c: &CharacterRow, local_time: Option<&str>) -> String {
    if !c.switches.shared_moments { return String::new(); }
    ensure_shared_invite(conn, c, local_time);
    let today = today_key(local_time);
    let done_today: Option<String> = conn.query_row(
        "SELECT title FROM shared_moments WHERE character_id=?1 AND status='done' \
         AND substr(done_at,1,10)=?2 ORDER BY id DESC LIMIT 1",
        params![c.id, today], |r| r.get(0)).ok();
    if let Some(title) = done_today {
        return format!("【今天一起做的小事】你们今天{title}了，这是共同经历。聊起来可以自然回味一句，不要反复念叨。\n");
    }
    let invite: Option<String> = conn.query_row(
        "SELECT title FROM shared_moments WHERE character_id=?1 AND status='invited' \
         ORDER BY id DESC LIMIT 1", [c.id], |r| r.get(0)).ok();
    match invite {
        Some(title) => format!("【一个小邀请】你心里想{title}，还没正式说出口。气氛合适时可以自然发出这个邀请，不要催促、不要每句都提。\n"),
        None => String::new(),
    }
}

// ---------- 今日事实单 + TA 日常话题（0.5.0 功能批①②） ----------
// 事实单是内部每日一致性单：在哪/忙什么/心情/未完小事/约定五项
// 封顶，聊天/主动/日记共用同一份（心事无模型提示词，靠源文本
// 一致间接受益），不露界面、不做设置页。硬事实（作息/生活线/
// 生活事件/情绪/心愿/共同小事/纪念日/约定记忆）本地组装打底，
// 模型只做压缩措辞，压缩结果逐项截断封顶、空项回退硬事实，
// 绝不让模型编新事实。放提示词动态尾部（天气后、记忆前），
// 文案明示冲突时以事实单为准，硬事实盖软推测。

#[derive(Clone, Default)]
struct DailyFacts {
    where_text: String,
    busy_text: String,
    mood_text: String,
    open_items: Vec<String>,
    agreements: Vec<String>,
    yesterday_summary: String,
}

fn yesterday_key(local_time: Option<&str>) -> String {
    let (y, m, d) = resolve_local_date(local_time);
    let (y, m, d) = civil_from_days(days_from_civil(y, m, d) - 1);
    format!("{y:04}-{m:02}-{d:02}")
}

/// 未完小事来源：open 心愿/抱怨（心事表，此前从未注入提示词）。
fn open_heart_items(conn: &Connection, character_id: i64, limit: usize) -> Vec<String> {
    conn.prepare(
        "SELECT COALESCE(CAST(content AS TEXT),'') FROM character_hearts \
         WHERE character_id=?1 AND status='open' ORDER BY id DESC LIMIT ?2",
    ).and_then(|mut stmt| {
        let rows = stmt.query_map(params![character_id, limit as i64], |r| r.get::<_, String>(0))?;
        Ok(rows.flatten().map(|s| truncate_chars(s.trim(), 60))
            .filter(|s| !s.is_empty()).collect())
    }).unwrap_or_default()
}

/// 约定来源：记忆里带约定关键词的最近两条（硬事实，不靠模型猜）。
fn agreement_items(conn: &Connection, character_id: i64) -> Vec<String> {
    conn.prepare(
        "SELECT COALESCE(CAST(content AS TEXT),'') FROM memories \
         WHERE character_id=?1 AND (content LIKE '%约定%' OR content LIKE '%答应%' \
         OR content LIKE '%说好%' OR content LIKE '%承诺%') ORDER BY id DESC LIMIT 2",
    ).and_then(|mut stmt| {
        let rows = stmt.query_map([character_id], |r| r.get::<_, String>(0))?;
        Ok(rows.flatten().map(|s| truncate_chars(s.trim(), 60))
            .filter(|s| !s.is_empty()).collect())
    }).unwrap_or_default()
}

/// 昨日小结：昨日事实单优先，其次昨日生活事件，再次昨日日记首句。
/// 跨天只带一句，不把昨天的单冒充今天。
fn yesterday_summary_text(conn: &Connection, character_id: i64, local_time: Option<&str>) -> String {
    let yday = yesterday_key(local_time);
    if let Ok((busy, open_json)) = conn.query_row(
        "SELECT busy_text,open_items_json FROM daily_facts \
         WHERE character_id=?1 AND fact_date=?2",
        params![character_id, yday],
        |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)),
    ) {
        let open: Vec<String> = serde_json::from_str(&open_json).unwrap_or_default();
        let mut parts: Vec<String> = Vec::new();
        if !busy.trim().is_empty() { parts.push(truncate_chars(busy.trim(), 50)); }
        if let Some(first) = open.first() {
            parts.push(format!("还有件没做完的小事：{}", truncate_chars(first, 40)));
        }
        if !parts.is_empty() {
            return truncate_chars(&parts.join("；"), 100);
        }
    }
    let events = life_events_today(conn, character_id, &yday);
    if !events.is_empty() {
        let joined = events.iter().take(2)
            .map(|(_, c, _)| c.trim()).collect::<Vec<_>>().join("；");
        return truncate_chars(&joined, 100);
    }
    String::new()
}

/// 硬事实本地组装：全部来自已有数据，不调模型、不编造。
fn assemble_daily_facts(conn: &Connection, c: &CharacterRow, local_time: Option<&str>) -> DailyFacts {
    let routine = routine_status_for(conn, c, local_time);
    let where_text = if c.city.trim().is_empty() {
        routine.clone()
    } else {
        format!("在{}，{}", c.city.trim(), routine)
    };
    // 忙什么：本周生活线当日进展优先，其次今日第一件生活小事。
    let mut busy_text = String::new();
    if let Some(line) = ensure_weekly_line(conn, c, local_time) {
        if line.status != "quiet" {
            let (_, dow) = week_key_and_day(local_time);
            let beat = line.beats.get(dow).cloned().unwrap_or_default();
            busy_text = if beat.trim().is_empty() {
                line.title.clone()
            } else {
                format!("{}，今天{}", line.title, beat)
            };
        }
    }
    if busy_text.trim().is_empty() {
        let hour = resolve_local_hour(local_time);
        if let Some((_, content, _)) = life_events_today(conn, c.id, &today_key(local_time))
            .into_iter()
            .find(|(_, content, _)| life_event_period_rank(content)
                .map(|r| r <= period_rank_of_hour(hour)).unwrap_or(true))
        {
            busy_text = content;
        }
    }
    if busy_text.trim().is_empty() {
        busy_text = "过自己的日子，没什么要赶的事".to_string();
    }
    let emotion = current_emotion(c);
    let mood_text = if emotion.abs() >= 0.1 {
        let reason = c.emotion_reason.trim();
        if reason.is_empty() {
            emotion_label(emotion).to_string()
        } else {
            format!("{}（因为{}）", emotion_label(emotion), truncate_chars(reason, 40))
        }
    } else {
        "心情平稳".to_string()
    };
    // 未完小事：open 心愿 + 未处理共同小事邀请，封顶两件。
    let mut open_items = open_heart_items(conn, c.id, 2);
    if open_items.len() < 2 && c.switches.shared_moments {
        if let Ok(title) = conn.query_row(
            "SELECT title FROM shared_moments WHERE character_id=?1 AND status='invited' \
             ORDER BY id DESC LIMIT 1",
            [c.id], |r| r.get::<_, String>(0),
        ) {
            if !title.trim().is_empty() {
                open_items.push(format!("想{}，还没说出口", title.trim()));
            }
        }
    }
    open_items.truncate(2);
    // 约定：约定记忆 + 今日纪念日，封顶两件。
    let mut agreements = agreement_items(conn, c.id);
    let today = resolve_local_date(local_time);
    if agreements.len() < 2 {
        if let Ok(mut stmt) = conn.prepare(
            "SELECT COALESCE(CAST(title AS TEXT),''),COALESCE(CAST(month AS INTEGER),1),\
             COALESCE(CAST(day AS INTEGER),1) FROM anniversaries WHERE character_id=?1",
        ) {
            if let Ok(rows) = stmt.query_map([c.id], |r| {
                Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?, r.get::<_, i64>(2)?))
            }) {
                for (title, month, day) in rows.flatten() {
                    if !title.trim().is_empty()
                        && anniversary_is_today(month as u32, day as u32, today)
                    {
                        agreements.push(format!("今天是「{}」这个日子", title.trim()));
                        break;
                    }
                }
            }
        }
    }
    agreements.truncate(2);
    DailyFacts {
        where_text: truncate_chars(&where_text, 80),
        busy_text: truncate_chars(&busy_text, 100),
        mood_text: truncate_chars(&mood_text, 80),
        open_items,
        agreements,
        yesterday_summary: yesterday_summary_text(conn, c.id, local_time),
    }
}

fn load_daily_facts(conn: &Connection, character_id: i64, date: &str) -> Option<DailyFacts> {
    conn.query_row(
        "SELECT where_text,busy_text,mood_text,open_items_json,agreements_json,yesterday_summary \
         FROM daily_facts WHERE character_id=?1 AND fact_date=?2",
        params![character_id, date],
        |r| {
            let open_json: String = r.get(3)?;
            let agree_json: String = r.get(4)?;
            Ok(DailyFacts {
                where_text: r.get(0)?,
                busy_text: r.get(1)?,
                mood_text: r.get(2)?,
                open_items: serde_json::from_str(&open_json).unwrap_or_default(),
                agreements: serde_json::from_str(&agree_json).unwrap_or_default(),
                yesterday_summary: r.get(5)?,
            })
        },
    ).ok()
}

fn store_daily_facts(conn: &Connection, character_id: i64, date: &str, facts: &DailyFacts) {
    let _ = conn.execute(
        "INSERT INTO daily_facts(character_id,fact_date,where_text,busy_text,mood_text,\
         open_items_json,agreements_json,yesterday_summary,updated_at) \
         VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9) \
         ON CONFLICT(character_id,fact_date) DO UPDATE SET where_text=?3,busy_text=?4,\
         mood_text=?5,open_items_json=?6,agreements_json=?7,yesterday_summary=?8,updated_at=?9",
        params![
            character_id, date, facts.where_text, facts.busy_text, facts.mood_text,
            serde_json::to_string(&facts.open_items).unwrap_or_else(|_| "[]".into()),
            serde_json::to_string(&facts.agreements).unwrap_or_else(|_| "[]".into()),
            facts.yesterday_summary, now_iso(),
        ],
    );
}

/// 解析模型压缩的事实单 JSON 并逐项封顶：空项/坏格式回退硬事实，
/// 列表封顶两件，模型只能改措辞不能加新事实（提示词已约束，
/// 这里再截断兜底）。
fn parse_daily_facts_json(raw: &str, hard: &DailyFacts) -> DailyFacts {
    let start = raw.find('{');
    let end = raw.rfind('}');
    let (Some(start), Some(end)) = (start, end) else { return hard.clone() };
    if end < start { return hard.clone(); }
    let Ok(v) = serde_json::from_str::<Value>(&raw[start..=end]) else {
        return hard.clone();
    };
    let pick = |key: &str, fallback: &str, cap: usize| -> String {
        let text = v.get(key).and_then(|x| x.as_str()).unwrap_or("").trim();
        if text.is_empty() { fallback.to_string() } else { truncate_chars(text, cap) }
    };
    let pick_list = |key: &str, fallback: &[String]| -> Vec<String> {
        let items: Vec<String> = v.get(key).and_then(|x| x.as_array())
            .map(|arr| arr.iter().filter_map(|x| x.as_str())
                .map(|s| truncate_chars(s.trim(), 60))
                .filter(|s| !s.is_empty()).take(2).collect())
            .unwrap_or_default();
        if items.is_empty() { fallback.to_vec() } else { items }
    };
    DailyFacts {
        where_text: pick("where", &hard.where_text, 80),
        busy_text: pick("busy", &hard.busy_text, 100),
        mood_text: pick("mood", &hard.mood_text, 80),
        open_items: pick_list("open_items", &hard.open_items),
        agreements: pick_list("agreements", &hard.agreements),
        yesterday_summary: pick("yesterday", &hard.yesterday_summary, 100),
    }
}

/// 事实单注入文本（纯函数可单测）：五项封顶，冲突以此为准，
/// 不要逐项汇报。purpose: chat/proactive/diary 措辞微调。
fn daily_fact_text(facts: &DailyFacts, purpose: &str) -> String {
    let mut lines: Vec<String> = Vec::new();
    if !facts.where_text.trim().is_empty() {
        lines.push(format!("- 在哪：{}", facts.where_text.trim()));
    }
    if !facts.busy_text.trim().is_empty() {
        lines.push(format!("- 忙什么：{}", facts.busy_text.trim()));
    }
    if !facts.mood_text.trim().is_empty() {
        lines.push(format!("- 心情：{}", facts.mood_text.trim()));
    }
    if !facts.open_items.is_empty() {
        lines.push(format!("- 未完小事：{}", facts.open_items.join("；")));
    }
    if !facts.agreements.is_empty() {
        lines.push(format!("- 约定：{}", facts.agreements.join("；")));
    }
    if lines.is_empty() { return String::new(); }
    let yesterday = if facts.yesterday_summary.trim().is_empty() {
        String::new()
    } else {
        format!("昨天：{}。", facts.yesterday_summary.trim())
    };
    let usage = match purpose {
        "diary" => "写日记时与这份事实保持一致，不要写出与之冲突的版本，也不要把五项逐条抄进日记。",
        "proactive" => "这次主动找对方，内容要和这份事实对得上，不要编造与之冲突的版本，也不要逐项汇报。",
        _ => "聊天时心里有数、自然带过就好，不要逐项汇报，也不要编造与之冲突的版本。",
    };
    format!(
        "【今日事实】这是你今天的真实情况，聊天、主动消息和日记都以此为准；\
         与前面作息、生活事件、记忆的说法冲突时，以这份事实为准。\n{}\n{yesterday}{usage}\n",
        lines.join("\n")
    )
}

/// 事实单注入：生活线开关门控（light/oneshot 自动关）。
/// 今日已有落库版用落库版；没有就本地硬事实即时组装（不写库，
/// ensure_daily_facts 后台补落库与模型压缩），绝不拿昨日冒充今日。
fn daily_fact_context(conn: &Connection, c: &CharacterRow, local_time: Option<&str>, purpose: &str) -> String {
    if !c.switches.life_events { return String::new(); }
    let facts = load_daily_facts(conn, c.id, &today_key(local_time))
        .unwrap_or_else(|| assemble_daily_facts(conn, c, local_time));
    daily_fact_text(&facts, purpose)
}

/// 后台确保今日事实单落库：按时段 rank 防刷（仿生活事件），
/// 硬事实先落库保证一致，有模型再压缩措辞覆盖；失败保留硬事实版。
async fn ensure_daily_facts(state: &AppState, local_time: Option<&str>) {
    let date = today_key(local_time);
    let rank = period_rank_of_hour(resolve_local_hour(local_time));
    let attempt_key = format!("{date}#{rank}");
    let ids: Vec<i64> = {
        let Ok(conn) = state.conn() else { return };
        conn.prepare("SELECT CAST(id AS INTEGER) FROM characters ORDER BY CAST(id AS INTEGER) ASC")
            .and_then(|mut stmt| {
                let rows = stmt.query_map([], |r| r.get::<_, i64>(0))?;
                Ok(rows.filter_map(|r| r.ok()).collect())
            }).unwrap_or_default()
    };
    for id in ids {
        let job = {
            let Ok(conn) = state.conn() else { continue };
            let Ok(Some(c)) = load_character(&conn, id) else { continue };
            if !c.switches.life_events { continue; }
            let attempted: String = conn.query_row(
                "SELECT COALESCE(daily_fact_attempt_date,'') FROM character_prefs WHERE character_id=?1",
                [id], |r| r.get(0)).unwrap_or_default();
            let attempted_rank = if let Some((d, r)) = attempted.split_once('#') {
                if d == date { r.parse::<i32>().unwrap_or(99) } else { -1 }
            } else { -1 };
            if attempted_rank >= rank { continue; }
            let _ = conn.execute("INSERT OR IGNORE INTO character_prefs(character_id) VALUES(?1)", [id]);
            let _ = conn.execute(
                "UPDATE character_prefs SET daily_fact_attempt_date=?1 WHERE character_id=?2",
                params![attempt_key, id]);
            let hard = assemble_daily_facts(&conn, &c, local_time);
            store_daily_facts(&conn, id, &date, &hard);
            // 模型压缩措辞每天每角色最多一次（首个时段），其余时段
            // 只更新硬事实版，省后台模型费用；一致性靠硬事实本身。
            let profiles = if attempted_rank < 0 {
                background_attempt_profiles(&conn)
            } else { Vec::new() };
            (c, hard, profiles)
        };
        let (c, hard, profiles) = job;
        if profiles.is_empty() { continue; }
        let system = format!(
            "你是{}。下面是你今天的真实情况（硬事实），请把它压缩成简短自然的五项，\
             只能改措辞、不能添加或改变事实，没有的项留空。只输出 JSON：\
             {{\"where\":\"在哪\",\"busy\":\"忙什么\",\"mood\":\"心情\",\
             \"open_items\":[\"未完小事\"],\"agreements\":[\"约定\"],\"yesterday\":\"昨日小结一句\"}}。\n\
             在哪：{}\n忙什么：{}\n心情：{}\n未完小事：{}\n约定：{}\n昨日：{}",
            c.name, hard.where_text, hard.busy_text, hard.mood_text,
            hard.open_items.join("；"), hard.agreements.join("；"), hard.yesterday_summary,
        );
        let messages = assemble_prompt(&system, &[("user".to_string(), "压缩今日事实单。".to_string())]);
        if let Ok(raw) = call_model_background(state, "daily.facts", &profiles, messages).await {
            let facts = parse_daily_facts_json(&raw, &hard);
            if let Ok(conn) = state.conn() {
                store_daily_facts(&conn, id, &date, &facts);
            }
        }
    }
}

/// 话题冷却词（与 topic_guidance 同口径抽共用）：最近 TA 消息里
/// 常见话题词出现 ≥3 条、喜好词出现 ≥2 条算聊透。
fn cooled_topic_words(c: &CharacterRow, recent_assistant: &[String]) -> Vec<String> {
    const TOPICS: &[&str] = &["猫", "茶", "咖啡", "奶茶", "书", "剧", "歌", "音乐",
        "电影", "散步", "做饭", "被子", "阳台", "雨", "雪", "花", "狗", "游戏",
        "旅行", "吃", "睡", "工作", "学习", "照片", "天气"];
    let count_in_recent = |word: &str| recent_assistant.iter()
        .filter(|m| m.contains(word)).count();
    let mut cooled: Vec<String> = TOPICS.iter()
        .filter(|w| count_in_recent(w) >= 3)
        .map(|w| w.to_string()).collect();
    for like in c.likes.split(|ch| matches!(ch, '、' | '，' | ',' | '；' | ';' | '/' | '\n'))
        .map(|s| s.trim()).filter(|s| !s.is_empty()).take(12)
    {
        if count_in_recent(like) >= 2 && !cooled.iter().any(|x| x == like) {
            cooled.push(like.to_string());
        }
    }
    cooled
}

/// TA 日常话题候选（来源, 候选句, 判定关键词）。
/// 来源：生活线/生活事件/未完小事/共同小事邀请/纪念物回调/
/// 未聊透喜好/回调对方计划/天气观察/征求意见。
fn daily_topic_candidates(
    conn: &Connection,
    c: &CharacterRow,
    local_time: Option<&str>,
    recent_user: &[String],
) -> Vec<(String, String)> {
    let mut out: Vec<(String, String)> = Vec::new();
    if let Some(line) = ensure_weekly_line(conn, c, local_time) {
        if line.status != "quiet" {
            let (_, dow) = week_key_and_day(local_time);
            let beat = line.beats.get(dow).cloned().unwrap_or_default();
            if !beat.trim().is_empty() {
                out.push((beat.clone(), format!(
                    "你这周在忙「{}」，今天{}，可以自然分享一句进展或小感受", line.title, beat)));
            }
        }
    }
    let hour = resolve_local_hour(local_time);
    if let Some((_, content, _)) = life_events_today(conn, c.id, &today_key(local_time))
        .into_iter()
        .find(|(_, content, used)| !used.contains("proactive")
            && life_event_period_rank(content)
                .map(|r| r <= period_rank_of_hour(hour)).unwrap_or(true))
    {
        out.push((content.clone(), format!("你今天经历了：{content}，可以自然分享这件小事")));
    }
    for item in open_heart_items(conn, c.id, 1) {
        out.push((item.clone(), format!(
            "你心里有件没做完的小事：{item}，气氛合适时可以提一句、也可以征求对方的意见")));
    }
    if c.switches.shared_moments {
        if let Ok(title) = conn.query_row(
            "SELECT title FROM shared_moments WHERE character_id=?1 AND status='invited' \
             ORDER BY id DESC LIMIT 1",
            [c.id], |r| r.get::<_, String>(0),
        ) {
            if !title.trim().is_empty() {
                out.push((title.clone(), format!(
                    "你想邀请对方{}，气氛合适时自然发出邀请，不催促", title.trim())));
            }
        }
    }
    if let Ok(title) = conn.query_row(
        "SELECT title FROM keepsakes WHERE character_id=?1 ORDER BY id DESC LIMIT 1",
        [c.id], |r| r.get::<_, String>(0),
    ) {
        if !title.trim().is_empty() {
            out.push((title.clone(), format!(
                "「{}」的心愿之前实现了，聊到相关时可以自然想起、回味一句", title.trim())));
        }
    }
    // 回调对方：最近对方提到计划类的话，顺着问一句后续。
    if let Some(plan) = recent_user.iter().rev().find(|m| {
        ["明天", "下次", "打算", "想去", "想吃", "想买", "周末", "以后"]
            .iter().any(|k| m.contains(k)) && m.chars().count() >= 6
    }) {
        out.push((truncate_chars(plan, 30), format!(
            "对方之前提过「{}」，可以自然回调一句、问问后来怎么样", truncate_chars(plan, 40))));
    }
    // 天气观察：只作感受带过，不播报数字（与天气口径一致）。
    if weather_enabled(conn) && cached_weather(conn, &c.city).is_some() {
        out.push(("天气".to_string(),
            "顺着今天的天气聊一句具体感受（冷暖、光线、要不要出门），不报温度数字".to_string()));
    }
    // 征求意见：就正在忙的小事问对方怎么看。
    out.push(("意见".to_string(),
        "就你今天正在忙的一件小事，征求对方的意见或看法，像真人拿不定主意时那样".to_string()));
    out
}

/// 挑选今日话题（纯函数可单测）：日期+角色确定性轮换，一次一个；
/// 命中冷却词或最近已提过（提过没接住就放下）跳过，全跳过则无话题。
fn pick_daily_topic(
    candidates: &[(String, String)],
    cooled: &[String],
    recent_assistant: &[String],
    seed: &str,
) -> Option<String> {
    if candidates.is_empty() { return None; }
    let start = (life_hash(seed) as usize) % candidates.len();
    for i in 0..candidates.len() {
        let (keyword, text) = &candidates[(start + i) % candidates.len()];
        if cooled.iter().any(|w| text.contains(w.as_str())) { continue; }
        let probe: String = keyword.chars().take(8).collect();
        if probe.chars().count() >= 4
            && recent_assistant.iter().any(|m| m.contains(&probe))
        {
            continue;
        }
        return Some(text.clone());
    }
    None
}

/// 日常话题注入：聊天约三轮带一次（不每轮硬带），主动每次给一个
/// 候选；与事实单同在动态尾部，不动静态缓存前缀。
fn daily_topic_context(
    conn: &Connection,
    c: &CharacterRow,
    local_time: Option<&str>,
    recent_assistant: &[String],
    recent_user: &[String],
    purpose: &str,
) -> String {
    if !c.switches.life_events { return String::new(); }
    let today = today_key(local_time);
    if purpose == "chat"
        && life_hash(&format!("topic:{}:{}:{}", c.id, today, recent_assistant.len())) % 3 != 0
    {
        return String::new();
    }
    let candidates = daily_topic_candidates(conn, c, local_time, recent_user);
    let cooled = cooled_topic_words(c, recent_assistant);
    let seed = format!("topic-pick:{}:{}:{}", c.id, today, purpose);
    let Some(topic) = pick_daily_topic(&candidates, &cooled, recent_assistant, &seed) else {
        return String::new();
    };
    format!(
        "【今天可以带的话题】{topic}。一次只带这一个话题，自然带出就好；\
         对方没接住就放下、顺着对方说，不要追问、不要马上换下一个硬聊。\n"
    )
}

async fn life_line(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let conn = state.conn()?;
    let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
    backfill_keepsakes(&conn, id);
    ensure_shared_invite(&conn, &c, None);
    let weekly = ensure_weekly_line(&conn, &c, None).map(|line| {
        let (_, dow) = week_key_and_day(None);
        json!({
            "id": line.id, "week_key": line.week_key, "theme": line.theme,
            "title": line.title, "detail": line.detail, "status": line.status,
            "day_index": dow, "today_beat": line.beats.get(dow).cloned().unwrap_or_default(),
            "beats": line.beats, "mention_count": line.mention_count,
        })
    });
    let keepsakes: Vec<Value> = conn.prepare(
        "SELECT id,title,quote,kept_date FROM keepsakes WHERE character_id=?1 \
         ORDER BY id DESC LIMIT 50")
        .and_then(|mut stmt| {
            let rows = stmt.query_map([id], |r| Ok(json!({
                "id": r.get::<_, i64>(0)?, "title": r.get::<_, String>(1)?,
                "quote": r.get::<_, String>(2)?, "kept_date": r.get::<_, String>(3)?,
            })))?;
            Ok(rows.flatten().collect())
        }).unwrap_or_default();
    let moments: Vec<Value> = conn.prepare(
        "SELECT id,kind,title,status,invited_date,done_at FROM shared_moments \
         WHERE character_id=?1 ORDER BY id DESC LIMIT 30")
        .and_then(|mut stmt| {
            let rows = stmt.query_map([id], |r| Ok(json!({
                "id": r.get::<_, i64>(0)?, "kind": r.get::<_, String>(1)?,
                "title": r.get::<_, String>(2)?, "status": r.get::<_, String>(3)?,
                "invited_date": r.get::<_, String>(4)?, "done_at": r.get::<_, String>(5)?,
            })))?;
            Ok(rows.flatten().collect())
        }).unwrap_or_default();
    Ok(ok_json(json!({
        "weekly": weekly,
        "keepsakes": keepsakes,
        "shared_moments": moments,
        "weekly_enabled": c.switches.weekly_line,
        "shared_enabled": c.switches.shared_moments,
    })))
}

async fn respond_shared_moment(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    let action = opt_str(&body, "action").unwrap_or_default();
    if action != "done" && action != "decline" {
        return Err(bad_request("action 只能是 done 或 decline。"));
    }
    let conn = state.conn()?;
    let row: Option<(i64, String, String)> = conn.query_row(
        "SELECT character_id,title,status FROM shared_moments WHERE id=?1",
        [id], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?))).ok();
    let Some((character_id, title, status)) = row else {
        return Err(not_found("这件小事不存在。"));
    };
    if status != "invited" {
        return Err(bad_request("这件小事已经处理过了。"));
    }
    if action == "decline" {
        conn.execute(
            "UPDATE shared_moments SET status='declined' WHERE id=?1", [id])
            .map_err(db_err)?;
        return Ok(ok_json(json!({"ok": true, "status": "declined"})));
    }
    let now = now_iso();
    conn.execute(
        "UPDATE shared_moments SET status='done',done_at=?1 WHERE id=?2",
        params![now, id]).map_err(db_err)?;
    // 共同经历进长期记忆 + 今日生活事件（日记生成时自然带上）。
    let _ = conn.execute(
        "INSERT INTO memories(character_id,content,importance,strength,level,last_touched,created_at) \
         VALUES(?1,?2,0.75,0.9,'L0',?3,?3)",
        params![character_id, format!("和对方一起做了小事：{title}，是两个人一起的共同经历。"), now]);
    if let Ok(Some(c)) = load_character(&conn, character_id) {
        if c.switches.life_events {
            let _ = conn.execute(
                "INSERT INTO life_events(character_id,event_date,content,used_in,created_at) \
                 VALUES(?1,?2,?3,'',?4)",
                params![character_id, today_key(None),
                    format!("和对方{title}，心里暖暖的"), now]);
        }
    }
    Ok(ok_json(json!({"ok": true, "status": "done"})))
}

// ---------- 消息与聊天 ----------

async fn list_messages(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Query(q): Query<HashMap<String, String>>,
) -> ApiResult {
    let session_id: Option<i64> = q.get("session_id").and_then(|s| s.parse().ok());
    // 带 session_id 且没显式给 kind 时，只按场次过滤（剧场消息）。
    let kind: Option<&str> = match q.get("kind") {
        Some(k) => {
            if k != "daily" && k != "theater" {
                return Err(bad_request("kind 只能是 daily 或 theater。"));
            }
            Some(k.as_str())
        }
        None if session_id.is_some() => None,
        None => Some("daily"),
    };
    let limit: i64 = q
        .get("limit")
        .and_then(|s| s.parse().ok())
        .unwrap_or(200)
        .clamp(1, 1000);
    // 分页游标（0.0.19 流畅度）：before_id 只取比它更早的消息，
    // 聊天屏先取最近一窗、上滑再一页页往前取，不再一次全量下发。
    let before_id: Option<i64> = q
        .get("before_id")
        .and_then(|s| s.parse().ok())
        .filter(|v| *v > 0);
    let conn = state.conn()?;
    if load_character(&conn, id)?.is_none() {
        return Err(not_found("角色不存在。"));
    }
    let rows = fetch_messages(&conn, id, kind, session_id, limit, before_id)?;
    Ok(ok_json(Value::Array(rows)))
}

/// 取一窗消息（最新在后）。before_id 为游标：只取 id 更小的更早消息。
fn fetch_messages(
    conn: &Connection,
    id: i64,
    kind: Option<&str>,
    session_id: Option<i64>,
    limit: i64,
    before_id: Option<i64>,
) -> Result<Vec<Value>, Response> {
    let mut stmt = conn
        .prepare(
            "SELECT id,kind,msg_type,role,content,level,session_id,created_at,status_json,\
             COALESCE(quote_content,''),COALESCE(quote_role,'') FROM messages \
             WHERE character_id=?1 \
               AND NOT (kind='daily' AND msg_type='opening') \
               AND (?2 IS NULL OR kind=?2) \
               AND (?3 IS NULL OR session_id=?3) \
               AND (?5 IS NULL OR id<?5) \
             ORDER BY id DESC LIMIT ?4",
        )
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    #[allow(clippy::type_complexity)]
    let mut raw_rows: Vec<(
        i64, String, String, String, String, String, Option<i64>, String,
        Option<String>, String, String,
    )> = Vec::new();
    // 坏行跳过必须计数+日志，不能静默消失。
    let mut skipped = 0usize;
    for row in stmt
        .query_map(params![id, kind, session_id, limit, before_id], |r| {
            Ok((
                r.get(0)?,
                r.get(1)?,
                r.get(2)?,
                r.get(3)?,
                r.get(4)?,
                r.get(5)?,
                r.get(6)?,
                r.get(7)?,
                r.get(8)?,
                r.get(9)?,
                r.get(10)?,
            ))
        })
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?
    {
        match row {
            Ok(v) => raw_rows.push(v),
            Err(_) => skipped += 1,
        }
    }
    drop(stmt);
    if skipped > 0 {
        log_conn_error(
            conn,
            "messages.load",
            &format!("角色 id={id} 有 {skipped} 条消息读不出，列表已跳过"),
        );
    }
    let mut rows: Vec<Value> = raw_rows
        .into_iter()
        .map(
            |(
                mid, mkind, msg_type, role, content, level, session_id, created_at,
                status_json, quote_content, quote_role,
            )| {
                // 日常旧消息展示剥状态栏；剧场消息带 status 数组
                // （旧剧场消息无 status_json 时现场解析正文里的状态块）。
                let (content, status) = if mkind == "theater" && role == "assistant" {
                    let stored = parse_status_json(status_json.as_deref());
                    if stored.as_array().map(|a| !a.is_empty()).unwrap_or(false) {
                        (content, stored)
                    } else {
                        let (clean, fields) = strip_status_bar(&content);
                        if fields.is_empty() {
                            (content, json!([]))
                        } else {
                            (clean, status_value(&fields))
                        }
                    }
                } else if mkind == "daily" && role == "assistant" {
                    (strip_status_bar(&content).0, json!([]))
                } else {
                    (content, json!([]))
                };
                json!({
                    "id": mid,
                    "kind": mkind,
                    "msg_type": msg_type,
                    "role": role,
                    "content": content,
                    "level": level,
                    "session_id": session_id,
                    "created_at": created_at,
                    "status": status,
                    "quote_content": quote_content,
                    "quote_role": quote_role,
                })
            },
        )
        .collect();
    rows.reverse();
    Ok(rows)
}

/// 去开关定版：分级即门控，不再读全局/按角色开关（旧字段保留兼容
/// 备份，界面与注入逻辑不再读）。恒返回可用，日常仍由
/// daily_level_allowed 挡住剧场级内容。
fn theater_level_flags(_conn: &Connection, _character_id: i64) -> (bool, bool) {
    (true, true)
}

fn db_err(e: rusqlite::Error) -> Response {
    err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string())
}

/// 坏行/整表读失败的 ERROR 日志：很多内部函数只有 Connection 没有
/// db_path，从连接本身取库路径落盘；取不到（内存库等）退到 stderr。
/// 绝不静默返回空表冒充「没有数据」。
fn log_conn_error(conn: &Connection, event: &str, message: &str) {
    match conn.path() {
        Some(p) if !p.is_empty() => {
            app_log(std::path::Path::new(p), "ERROR", event, message)
        }
        _ => eprintln!("tazai-server [{event}] {message}"),
    }
}

/// settings.user_name（可为空，宏展开时空用「你」）。
fn user_name_of(conn: &Connection) -> String {
    get_setting(conn, "user_name")
}

/// 对方身份（0.1.18 性别全套）：主身份来自 settings
/// user_name/user_gender/user_pronoun/user_intro；剧场所选身份来自
/// theater_personas（name/description/gender/pronoun）。
/// gender 已归一（女/男/其他/空=未填），pronoun 为生效代词
/// （显式优先、性别派生、都未填为空）。
#[derive(Debug, Clone, Default, PartialEq)]
struct UserIdentity {
    name: String,
    intro: String,
    gender: String,
    pronoun: String,
}

impl UserIdentity {
    fn new(name: &str, intro: &str, gender: &str, pronoun: &str) -> Self {
        UserIdentity {
            name: name.trim().to_string(),
            intro: truncate_chars(intro.trim(), 300),
            gender: normalize_gender(gender).to_string(),
            pronoun: effective_pronoun(pronoun, gender),
        }
    }
    /// 性别代词注入一句话（含一句话设定）。
    fn context(&self) -> String {
        user_identity_context(&self.gender, &self.pronoun, &self.intro)
    }
}

/// 主身份：settings 三字段 + user_name（旧数据无三字段=未填口径）。
fn main_identity_of(conn: &Connection) -> UserIdentity {
    UserIdentity::new(
        &get_setting(conn, "user_name"),
        &get_setting(conn, "user_intro"),
        &get_setting(conn, "user_gender"),
        &get_setting(conn, "user_pronoun"),
    )
}

/// 状态字段 -> JSON 数组 [{label, value}]。
fn status_value(fields: &[(String, String)]) -> Value {
    Value::Array(
        fields
            .iter()
            .map(|(label, value)| json!({"label": label, "value": value}))
            .collect(),
    )
}

/// 状态字段 -> messages.status_json 存储串；无状态存 NULL。
fn status_json_string(fields: &[(String, String)]) -> Option<String> {
    if fields.is_empty() {
        None
    } else {
        Some(status_value(fields).to_string())
    }
}

/// messages.status_json -> JSON 数组；缺失/损坏一律 []。
fn parse_status_json(raw: Option<&str>) -> Value {
    raw.and_then(|s| serde_json::from_str::<Value>(s).ok())
        .filter(|v| v.is_array())
        .unwrap_or_else(|| json!([]))
}

/// 某角色全部正则规则（id 升序，应用时按此顺序）。
/// 计数版：返回 (规则, 读不出的行数)；整表查询失败记 ERROR 日志并
/// 计 1，绝不静默返回空表冒充「没有规则」（导出会把空表写进备份）。
fn load_regex_rules_counted(
    conn: &Connection,
    character_id: i64,
) -> (Vec<ParsedRegexRule>, usize) {
    let mut stmt = match conn.prepare(
        "SELECT COALESCE(CAST(name AS TEXT),''),COALESCE(CAST(find_regex AS TEXT),''),\
         COALESCE(CAST(replace_string AS TEXT),''),COALESCE(CAST(placement AS TEXT),'2'),\
         COALESCE(CAST(enabled AS INTEGER),1),COALESCE(CAST(level AS TEXT),'L0') \
         FROM regex_rules WHERE CAST(character_id AS INTEGER)=?1 ORDER BY CAST(id AS INTEGER) ASC",
    ) {
        Ok(s) => s,
        Err(e) => {
            log_conn_error(
                conn,
                "regex_rules.load",
                &format!("角色 id={character_id} 正则规则整表查询失败：{e}"),
            );
            return (Vec::new(), 1);
        }
    };
    let mapped = match stmt.query_map([character_id], |r| {
        Ok(ParsedRegexRule {
            name: r.get(0)?,
            find_regex: r.get(1)?,
            replace_string: r.get(2)?,
            placement: r.get(3)?,
            enabled: r.get::<_, i64>(4)? != 0,
            level: Level::parse(&r.get::<_, String>(5)?).unwrap_or(Level::L0),
        })
    }) {
        Ok(m) => m,
        Err(e) => {
            log_conn_error(
                conn,
                "regex_rules.load",
                &format!("角色 id={character_id} 正则规则整表查询失败：{e}"),
            );
            return (Vec::new(), 1);
        }
    };
    let mut rules = Vec::new();
    let mut skipped = 0usize;
    for row in mapped {
        match row {
            Ok(v) => rules.push(v),
            Err(_) => skipped += 1,
        }
    }
    if skipped > 0 {
        log_conn_error(
            conn,
            "regex_rules.load",
            &format!("角色 id={character_id} 有 {skipped} 条正则规则读不出，已跳过"),
        );
    }
    (rules, skipped)
}

fn load_regex_rules(conn: &Connection, character_id: i64) -> Vec<ParsedRegexRule> {
    let mut rules = load_regex_rules_counted(conn, character_id).0;
    // 0.2.0 规则包 regex 规则接入同一条正则替换链：排在角色自有
    // 规则之后、按 priority 降序（冲突已在 rules_for_character
    // 按同 id 取最高/后装解决），placement=2（作用于 TA 输出），
    // level=L0。包对该角色关闭/卸载后自动不再生效，不落库复制。
    for rule in crate::plugins::rules_for_character(conn, character_id, "regex") {
        rules.push(ParsedRegexRule {
            name: if rule.title.is_empty() { rule.rule_id.clone() } else { rule.title.clone() },
            find_regex: rule.content.clone(),
            replace_string: rule.replacement.clone(),
            placement: "2".to_string(),
            enabled: true,
            level: Level::L0,
        });
    }
    rules
}

/// 规则包文本规则注入（0.2.0）：theater 进剧场提示、status 进
/// 日常状态提示，均按 priority 降序，标题+正文逐条列明。
fn rule_pack_context(
    conn: &Connection,
    character_id: i64,
    kind: &str,
    user_name: &str,
    char_name: &str,
) -> String {
    let mut out = String::new();
    for rule in crate::plugins::rules_for_character(conn, character_id, kind) {
        out.push_str(&format!(
            "【规则·{}】{}\n",
            if rule.title.is_empty() { &rule.rule_id } else { &rule.title },
            truncate_chars(
                &expand_macros(rule.content.trim(), user_name, char_name),
                4000,
            )
        ));
    }
    out
}

fn insert_regex_rule(
    conn: &Connection,
    character_id: i64,
    rule: &ParsedRegexRule,
) -> Result<i64, Response> {
    conn.execute(
        "INSERT INTO regex_rules(character_id,name,find_regex,replace_string,placement,enabled,level)          VALUES(?1,?2,?3,?4,?5,?6,?7)",
        params![
            character_id,
            rule.name,
            rule.find_regex,
            rule.replace_string,
            rule.placement,
            rule.enabled as i64,
            rule.level.as_str()
        ],
    )
    .map_err(db_err)?;
    Ok(conn.last_insert_rowid())
}

fn regex_rule_json(id: i64, character_id: i64, rule: &ParsedRegexRule) -> Value {
    json!({
        "id": id,
        "character_id": character_id,
        "name": rule.name,
        "find_regex": rule.find_regex,
        "replace_string": rule.replace_string,
        "placement": rule.placement,
        "enabled": rule.enabled,
        "level": rule.level.as_str(),
    })
}

// ---------- 自定义状态字段（0.0.6） ----------

#[derive(Clone)]
struct StatusFieldRow {
    id: i64,
    character_id: i64,
    label: String,
    value: String,
    enabled: bool,
    level: Level,
    sort_order: i64,
    created_at: String,
    updated_at: String,
}

fn status_field_json(f: &StatusFieldRow) -> Value {
    json!({
        "id": f.id,
        "character_id": f.character_id,
        "label": f.label,
        "value": f.value,
        "enabled": f.enabled,
        "level": f.level.as_str(),
        "sort_order": f.sort_order,
        "created_at": f.created_at,
        "updated_at": f.updated_at,
    })
}

/// 某角色全部自定义状态字段（sort_order、id 升序）。
/// 状态字段列（严格类型容错：NULL/数字/BLOB 先 CAST，不整行读不出）。
const STATUS_FIELD_COLS: &str = "CAST(id AS INTEGER),CAST(character_id AS INTEGER),\
    COALESCE(CAST(label AS TEXT),''),COALESCE(CAST(value AS TEXT),''),\
    COALESCE(CAST(enabled AS INTEGER),1),COALESCE(CAST(level AS TEXT),'L0'),\
    COALESCE(CAST(sort_order AS INTEGER),0),COALESCE(CAST(created_at AS TEXT),''),\
    COALESCE(CAST(updated_at AS TEXT),'')";

/// 计数版：整表失败记 ERROR 日志并计 1，坏行计数+日志，不静默空表。
fn load_status_fields_counted(
    conn: &Connection,
    character_id: i64,
) -> (Vec<StatusFieldRow>, usize) {
    let mut stmt = match conn.prepare(&format!(
        "SELECT {STATUS_FIELD_COLS} FROM status_fields \
         WHERE CAST(character_id AS INTEGER)=?1 \
         ORDER BY COALESCE(CAST(sort_order AS INTEGER),0) ASC, CAST(id AS INTEGER) ASC"
    )) {
        Ok(s) => s,
        Err(e) => {
            log_conn_error(
                conn,
                "status_fields.load",
                &format!("角色 id={character_id} 状态字段整表查询失败：{e}"),
            );
            return (Vec::new(), 1);
        }
    };
    let mapped = match stmt.query_map([character_id], |r| {
        Ok(StatusFieldRow {
            id: r.get(0)?,
            character_id: r.get(1)?,
            label: r.get(2)?,
            value: r.get(3)?,
            enabled: r.get::<_, i64>(4)? != 0,
            level: Level::parse(&r.get::<_, String>(5)?).unwrap_or(Level::L0),
            sort_order: r.get(6)?,
            created_at: r.get(7)?,
            updated_at: r.get(8)?,
        })
    }) {
        Ok(m) => m,
        Err(e) => {
            log_conn_error(
                conn,
                "status_fields.load",
                &format!("角色 id={character_id} 状态字段整表查询失败：{e}"),
            );
            return (Vec::new(), 1);
        }
    };
    let mut fields = Vec::new();
    let mut skipped = 0usize;
    for row in mapped {
        match row {
            Ok(v) => fields.push(v),
            Err(_) => skipped += 1,
        }
    }
    if skipped > 0 {
        log_conn_error(
            conn,
            "status_fields.load",
            &format!("角色 id={character_id} 有 {skipped} 条状态字段读不出，已跳过"),
        );
    }
    drop(stmt);
    // S2 存量重标只升不降：旧版种入时整批按种入幕定级，剧场级字段可能
    // 错标 L0 串进日常。每次加载按 label+value 重新定级，高于存量才
    // UPDATE 落库（确有升级才写，不每轮写库）；用户手动标高不降级。
    // ensure/merge/日常注入都走这里加载，重标必然发生在过滤之前。
    for f in fields.iter_mut() {
        let classified = status_field_level(&f.label, &f.value);
        if classified > f.level {
            let _ = conn.execute(
                "UPDATE status_fields SET level=?1 WHERE id=?2",
                params![classified.as_str(), f.id],
            );
            f.level = classified;
        }
    }
    (fields, skipped)
}

fn load_status_fields(conn: &Connection, character_id: i64) -> Vec<StatusFieldRow> {
    load_status_fields_counted(conn, character_id).0
}

/// enabled 且分级允许的自定义字段 (label, value)，保持排序。
fn enabled_status_pairs(
    conn: &Connection,
    character_id: i64,
    allowed: &dyn Fn(Level) -> bool,
) -> Vec<(String, String)> {
    load_status_fields(conn, character_id)
        .into_iter()
        .filter(|f| f.enabled && allowed(f.level))
        .map(|f| (f.label, f.value))
        .collect()
}

/// 剧场状态合并落库：模型解析出的同 label 字段更新自定义字段 DB 值，
/// 返回合并后的 status（自定义打底保序 + 模型独有字段追加）。
/// 与已禁用/超分级自定义字段同名的解析项直接丢弃，防 L2 字段借模型输出
/// 串到低分级场景；空值不覆盖。
fn merge_and_apply_status(
    conn: &Connection,
    character_id: i64,
    parsed: &[(String, String)],
    allowed: &dyn Fn(Level) -> bool,
) -> Vec<(String, String)> {
    // load 时已完成存量重标（只升不降），超分级同名字段不会进 custom_pairs。
    let all = load_status_fields(conn, character_id);
    let mut custom_pairs: Vec<(String, String)> = Vec::new();
    for f in all.iter().filter(|f| f.enabled && allowed(f.level)) {
        let mut value = f.value.clone();
        if let Some((_, new_value)) = parsed.iter().rev().find(|(label, v)| {
            label.trim().eq_ignore_ascii_case(f.label.trim()) && !v.trim().is_empty()
        }) {
            // 新值本身超本场景分级（如日常幕心情字段被写成剧场级内容）不应用、
            // 不落库，保留旧值，防借普通字段名把剧场级内容带上屏。
            if allowed(status_field_level(&f.label, new_value)) {
                value = truncate_chars(new_value.trim(), STATUS_FIELD_VALUE_MAX);
                let _ = conn.execute(
                    "UPDATE status_fields SET value=?1, updated_at=?2 WHERE id=?3",
                    params![value, now_iso(), f.id],
                );
            }
        }
        custom_pairs.push((f.label.clone(), value));
    }
    let parsed_filtered: Vec<(String, String)> = parsed
        .iter()
        .filter(|(label, value)| {
            // S2：模型自创字段（不在已存字段里）按 label+value 定级过滤，
            // 超本场景分级不返回；同名已存字段已在 custom_pairs 里（允许的）
            // 或应丢弃（禁用/重标后超分级）。
            allowed(status_field_level(label, value))
                && (!all.iter()
                    .any(|f| f.label.trim().eq_ignore_ascii_case(label.trim()))
                    || custom_pairs
                        .iter()
                        .any(|(l, _)| l.trim().eq_ignore_ascii_case(label.trim())))
        })
        .cloned()
        .collect();
    merge_status_fields(&custom_pairs, &parsed_filtered)
}

/// 日常 prompt 注入自定义状态：L0/L1 可进日常、L2 永不进日常；
/// 措辞要求模糊带过，不要像报数据一样念出来。
fn append_daily_status_fields(system: &mut String, conn: &Connection, c: &CharacterRow) {
    // 0.2.0：status 规则进日常状态提示（无状态字段时也注入）。
    system.push_str(&rule_pack_context(
        conn, c.id, "status", &user_name_of(conn), &c.name,
    ));
    let allowed = |l: Level| daily_level_allowed(l);
    let pairs = enabled_status_pairs(conn, c.id, &allowed);
    if pairs.is_empty() {
        return;
    }
    system.push_str(&format!("【{}现在的状态（心里有数即可，日常聊天里自然带过，不要像报数据一样逐项念出来）】\n", pronoun_for_gender(&c.gender)));
    for (label, value) in &pairs {
        if value.trim().is_empty() {
            system.push_str(&format!("- {label}\n"));
        } else {
            system.push_str(&format!("- {label}：{value}\n"));
        }
    }
}

fn status_label_taken(
    conn: &Connection,
    character_id: i64,
    label: &str,
    exclude_id: Option<i64>,
) -> bool {
    load_status_fields(conn, character_id).iter().any(|f| {
        Some(f.id) != exclude_id && f.label.trim().eq_ignore_ascii_case(label.trim())
    })
}

/// 从请求体解析状态字段（POST 全量 / PUT 在 existing 上局部更新）。
/// label 非空 <=32 字、value <=200 字、level 只能 L0/L1/L2。
fn status_field_from_body(
    body: &Value,
    existing: Option<&StatusFieldRow>,
) -> Result<(String, String, bool, Level, Option<i64>), Response> {
    let label_raw = match (body.get("label"), existing) {
        (Some(_), _) => opt_text(body, "label").unwrap_or_default(),
        (None, Some(f)) => f.label.clone(),
        (None, None) => String::new(),
    };
    let value_raw = match (body.get("value"), existing) {
        (Some(_), _) => opt_text(body, "value").unwrap_or_default(),
        (None, Some(f)) => f.value.clone(),
        (None, None) => String::new(),
    };
    let (label, value) =
        validate_status_field(&label_raw, &value_raw).map_err(|m| bad_request(&m))?;
    let enabled = opt_bool(body, "enabled")
        .unwrap_or_else(|| existing.map(|f| f.enabled).unwrap_or(true));
    let level = match opt_str(body, "level") {
        Some(l) if !l.trim().is_empty() => {
            Level::parse(&l).ok_or_else(|| bad_request("level 只能是 L0、L1 或 L2。"))?
        }
        _ => existing.map(|f| f.level).unwrap_or(Level::L0),
    };
    let sort_order = opt_i64(body, "sort_order").map(|n| n.clamp(-10_000, 10_000));
    Ok((label, value, enabled, level, sort_order))
}

async fn list_status_fields(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let conn = state.conn()?;
    if load_character(&conn, id)?.is_none() {
        return Err(not_found("角色不存在。"));
    }
    // 没装剧场级插件时剧场级状态字段不显示（已应用的保留在库里）。
    let theater_level_available = crate::plugins::theater_level_available_for(&conn, id);
    let rows: Vec<Value> = load_status_fields(&conn, id)
        .iter()
        .filter(|f| theater_level_available || f.level != Level::L2)
        .map(status_field_json)
        .collect();
    Ok(ok_json(Value::Array(rows)))
}

async fn create_status_field(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    let (label, value, enabled, level, sort_order) = status_field_from_body(&body, None)?;
    let conn = state.conn()?;
    if load_character(&conn, id)?.is_none() {
        return Err(not_found("角色不存在。"));
    }
    if level == Level::L2 && !crate::plugins::theater_level_available_for(&conn, id) {
        return Err(bad_request("含剧场级内容当前不可用。"));
    }
    if status_label_taken(&conn, id, &label, None) {
        return Err(bad_request("已经有同名的状态字段了，换个名字或直接改那一条。"));
    }
    let sort_order = sort_order.unwrap_or_else(|| {
        load_status_fields(&conn, id)
            .iter()
            .map(|f| f.sort_order)
            .max()
            .map(|m| m + 1)
            .unwrap_or(0)
    });
    let now = now_iso();
    conn.execute(
        "INSERT INTO status_fields(character_id,label,value,enabled,level,sort_order,created_at,updated_at) \
         VALUES(?1,?2,?3,?4,?5,?6,?7,?7)",
        params![id, label, value, enabled as i64, level.as_str(), sort_order, now],
    )
    .map_err(db_err)?;
    let fid = conn.last_insert_rowid();
    let field = load_status_fields(&conn, id)
        .into_iter()
        .find(|f| f.id == fid)
        .ok_or_else(|| not_found("状态字段不存在。"))?;
    Ok((StatusCode::CREATED, Json(status_field_json(&field))).into_response())
}

fn load_status_field_by_id(conn: &Connection, id: i64) -> Option<StatusFieldRow> {
    conn.query_row(
        &format!(
            "SELECT {STATUS_FIELD_COLS} FROM status_fields WHERE CAST(id AS INTEGER)=?1"
        ),
        [id],
        |r| {
            Ok(StatusFieldRow {
                id: r.get(0)?,
                character_id: r.get(1)?,
                label: r.get(2)?,
                value: r.get(3)?,
                enabled: r.get::<_, i64>(4)? != 0,
                level: Level::parse(&r.get::<_, String>(5)?).unwrap_or(Level::L0),
                sort_order: r.get(6)?,
                created_at: r.get(7)?,
                updated_at: r.get(8)?,
            })
        },
    )
    .optional()
    .ok()
    .flatten()
}

async fn update_status_field(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    let conn = state.conn()?;
    let existing = load_status_field_by_id(&conn, id)
        .ok_or_else(|| not_found("状态字段不存在。"))?;
    let (label, value, enabled, level, sort_order) =
        status_field_from_body(&body, Some(&existing))?;
    if level == Level::L2
        && !crate::plugins::theater_level_available_for(&conn, existing.character_id)
    {
        return Err(bad_request("含剧场级内容当前不可用。"));
    }
    if status_label_taken(&conn, existing.character_id, &label, Some(id)) {
        return Err(bad_request("已经有同名的状态字段了，换个名字或直接改那一条。"));
    }
    let sort_order = sort_order.unwrap_or(existing.sort_order);
    conn.execute(
        "UPDATE status_fields SET label=?1,value=?2,enabled=?3,level=?4,sort_order=?5,updated_at=?6 \
         WHERE id=?7",
        params![
            label,
            value,
            enabled as i64,
            level.as_str(),
            sort_order,
            now_iso(),
            id
        ],
    )
    .map_err(db_err)?;
    let field = load_status_field_by_id(&conn, id)
        .ok_or_else(|| not_found("状态字段不存在。"))?;
    Ok(ok_json(status_field_json(&field)))
}

async fn delete_status_field(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let conn = state.conn()?;
    let n = conn
        .execute("DELETE FROM status_fields WHERE id=?1", [id])
        .map_err(db_err)?;
    if n == 0 {
        return Err(not_found("状态字段不存在。"));
    }
    Ok(ok_json(json!({"ok": true})))
}

// ---------- 模型多配置 ----------

#[derive(Clone)]
struct ModelProfile {
    id: i64,
    name: String,
    base_url: String,
    api_key: String,
    model: String,
    is_primary: bool,
    is_fallback: bool,
    is_background: bool,
    thinking_mode: String,
    temperature: Option<f64>,
    created_at: String,
    updated_at: String,
}

fn profile_from_row(r: &rusqlite::Row) -> rusqlite::Result<ModelProfile> {
    Ok(ModelProfile {
        id: r.get(0)?,
        name: r.get(1)?,
        base_url: normalize_base_url(&r.get::<_, String>(2)?),
        api_key: r.get(3)?,
        model: normalize_model(&r.get::<_, String>(4)?),
        is_primary: r.get::<_, i64>(5)? != 0,
        is_fallback: r.get::<_, i64>(6)? != 0,
        is_background: r.get::<_, i64>(7)? != 0,
        thinking_mode: normalize_thinking_mode(&r.get::<_, String>(8)?),
        temperature: normalize_temperature(r.get::<_, Option<f64>>(9)?),
        created_at: r.get(10)?,
        updated_at: r.get(11)?,
    })
}

/// 模型配置列（严格类型容错：NULL/数字/BLOB 先 CAST，不整行读不出）。
const PROFILE_COLS: &str = "CAST(id AS INTEGER),COALESCE(CAST(name AS TEXT),''),\
    COALESCE(CAST(base_url AS TEXT),''),COALESCE(CAST(api_key AS TEXT),''),\
    COALESCE(CAST(model AS TEXT),''),COALESCE(CAST(is_primary AS INTEGER),0),\
    COALESCE(CAST(is_fallback AS INTEGER),0),COALESCE(CAST(is_background AS INTEGER),0),\
    COALESCE(CAST(thinking_mode AS TEXT),'off'),\
    CAST(temperature AS REAL),\
    COALESCE(CAST(created_at AS TEXT),''),\
    COALESCE(CAST(updated_at AS TEXT),'')";

/// 全部模型配置：主配置在前、备用其次、其余按 id。
/// 计数版：整表失败记 ERROR 日志并计 1，坏行计数+日志，不静默空表
/// （导出把空表写进备份、导入整表替换会把配置全清掉）。
fn load_model_profiles_counted(conn: &Connection) -> (Vec<ModelProfile>, usize) {
    let mut stmt = match conn.prepare(&format!(
        "SELECT {PROFILE_COLS} FROM model_profiles \
         ORDER BY COALESCE(CAST(is_primary AS INTEGER),0) DESC, \
         COALESCE(CAST(is_fallback AS INTEGER),0) DESC, CAST(id AS INTEGER) ASC"
    )) {
        Ok(s) => s,
        Err(e) => {
            log_conn_error(
                conn,
                "model_profiles.load",
                &format!("模型配置整表查询失败：{e}"),
            );
            return (Vec::new(), 1);
        }
    };
    let mapped = match stmt.query_map([], profile_from_row) {
        Ok(m) => m,
        Err(e) => {
            log_conn_error(
                conn,
                "model_profiles.load",
                &format!("模型配置整表查询失败：{e}"),
            );
            return (Vec::new(), 1);
        }
    };
    let mut profiles = Vec::new();
    let mut skipped = 0usize;
    for row in mapped {
        match row {
            Ok(v) => profiles.push(v),
            Err(_) => skipped += 1,
        }
    }
    if skipped > 0 {
        log_conn_error(
            conn,
            "model_profiles.load",
            &format!("有 {skipped} 条模型配置读不出，已跳过"),
        );
    }
    (profiles, skipped)
}

fn load_model_profiles(conn: &Connection) -> Vec<ModelProfile> {
    load_model_profiles_counted(conn).0
}

fn load_model_profile(conn: &Connection, id: i64) -> Option<ModelProfile> {
    conn.query_row(
        &format!("SELECT {PROFILE_COLS} FROM model_profiles WHERE CAST(id AS INTEGER)=?1"),
        [id],
        profile_from_row,
    )
    .ok()
}

/// 主配置（无标记时取第一条，迁移已保证恰好一条主配置）。
fn primary_model_profile(conn: &Connection) -> Option<ModelProfile> {
    let profiles = load_model_profiles(conn);
    profiles
        .iter()
        .find(|p| p.is_primary)
        .cloned()
        .or_else(|| profiles.into_iter().next())
}

/// 本次调用的尝试顺序：主配置（有密钥时）-> 备用配置（有密钥且与主不同时）。
/// 主配置没填密钥、备用有密钥时直接用备用。为空表示无可用密钥。
fn model_attempt_profiles(conn: &Connection) -> Vec<ModelProfile> {
    let profiles = load_model_profiles(conn);
    let primary = profiles
        .iter()
        .find(|p| p.is_primary)
        .cloned()
        .or_else(|| profiles.first().cloned());
    let fallback = profiles.iter().find(|p| p.is_fallback).cloned();
    let mut attempts = Vec::new();
    if let Some(p) = &primary {
        if !p.api_key.trim().is_empty() {
            attempts.push(p.clone());
        }
    }
    if let Some(f) = fallback {
        if !f.api_key.trim().is_empty()
            && primary.as_ref().map(|p| p.id) != Some(f.id)
        {
            attempts.push(f);
        }
    }
    attempts
}

/// 后台任务（记忆/日记/三维/摘要/主动素材）尝试顺序（0.1.8 双模型）：
/// 设了后台模型则后台优先、聊天主配置兜底；没设/后台没密钥则直接用
/// 聊天尝试顺序。后台调用失败由 call_model_with_fallback 切到聊天模型。
fn background_attempt_profiles(conn: &Connection) -> Vec<ModelProfile> {
    let profiles = load_model_profiles(conn);
    let background = profiles.iter().find(|p| p.is_background).cloned();
    let mut attempts = Vec::new();
    if let Some(b) = &background {
        if !b.api_key.trim().is_empty() {
            attempts.push(b.clone());
        }
    }
    for p in model_attempt_profiles(conn) {
        if background.as_ref().map(|b| b.id) != Some(p.id) {
            attempts.push(p);
        }
    }
    attempts
}

/// 对外 JSON：api_key 只回掩码 + 是否已设置，绝不回明文。
fn profile_json(p: &ModelProfile) -> Value {
    json!({
        "id": p.id,
        "name": p.name,
        "base_url": p.base_url,
        "api_key": mask_api_key(&p.api_key),
        "api_key_set": !p.api_key.trim().is_empty(),
        "model": p.model,
        "is_primary": p.is_primary,
        "is_fallback": p.is_fallback,
        "is_background": p.is_background,
        "thinking_mode": p.thinking_mode,
        "temperature": p.temperature,
        "created_at": p.created_at,
        "updated_at": p.updated_at,
    })
}

fn validate_base_url(raw: &str) -> Result<String, Response> {
    let v = raw.trim();
    if v.is_empty() {
        return Ok(crate::db::DEFAULT_BASE_URL.to_string());
    }
    if !(v.starts_with("http://") || v.starts_with("https://")) {
        return Err(bad_request(
            "接口地址要以 http:// 或 https:// 开头，请检查后再保存。",
        ));
    }
    Ok(normalize_base_url(v))
}

/// 确保有主配置（极端情况下从 settings 镜像重建），返回主配置。
fn ensure_primary_profile(conn: &Connection) -> Result<ModelProfile, Response> {
    if let Some(p) = primary_model_profile(conn) {
        return Ok(p);
    }
    let now = now_iso();
    conn.execute(
        "INSERT INTO model_profiles(name,base_url,api_key,model,is_primary,is_fallback,created_at,updated_at) \
         VALUES('默认配置',?1,?2,?3,1,0,?4,?4)",
        params![
            normalize_base_url(&get_setting(conn, "base_url")),
            get_setting(conn, "api_key"),
            normalize_model(&get_setting(conn, "model")),
            now
        ],
    )
    .map_err(db_err)?;
    primary_model_profile(conn)
        .ok_or_else(|| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", "模型配置读取失败。"))
}

/// 更新主配置的 base/model/key（settings 兼容接口与备份导入共用），并同步镜像。
fn update_primary_fields(
    conn: &Connection,
    base_url: Option<&str>,
    model: Option<&str>,
    api_key: Option<&str>,
) -> Result<(), Response> {
    let primary = ensure_primary_profile(conn)?;
    conn.execute(
        "UPDATE model_profiles SET base_url=?1, model=?2, api_key=?3, updated_at=?4 WHERE id=?5",
        params![
            base_url.map(normalize_base_url).unwrap_or(primary.base_url),
            model.map(normalize_model).unwrap_or(primary.model),
            api_key.unwrap_or(&primary.api_key),
            now_iso(),
            primary.id
        ],
    )
    .map_err(db_err)?;
    sync_settings_from_primary(conn)
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))
}

fn no_api_key_err() -> Response {
    err(
        StatusCode::BAD_REQUEST,
        "no_api_key",
        "尚未配置模型密钥，请先到「我」里的设置填写 API Key，再回来聊天。",
    )
}

/// 调上游模型。失败按原因分类（0.1.9，中文可重试信息）：限流/服务
/// 故障/连不上/密钥/请求/超时/空回复。调用方据此不落空助手消息。
async fn call_model(
    state: &AppState,
    profile: &ModelProfile,
    messages: Vec<Value>,
) -> Result<String, ModelFailure> {
    let started = std::time::Instant::now();
    let result = call_model_inner(state, profile, messages).await;
    if let Err((code, _)) = &result {
        // 模型失败进运行日志（0.1.9）：只记分类/状态/耗时/配置名，
        // 不记内容与密钥。状态码从分类信息里带出（见 call_model_inner）。
        app_log(&state.db_path, "WARN", "model.call",
            &format!("配置「{}」失败 code={} elapsed_ms={}",
                profile.name, code, started.elapsed().as_millis()));
    }
    result
}

/// 深度思考档位（0.1.10）：off 默认关 / low / high。
fn normalize_thinking_mode(raw: &str) -> String {
    match raw.trim().to_lowercase().as_str() {
        "low" => "low".into(),
        "high" => "high".into(),
        _ => "off".into(),
    }
}

/// 回复温度（0.1.14）：None=不发送、用服务商默认；有值钳在 0–2。
fn normalize_temperature(raw: Option<f64>) -> Option<f64> {
    raw.filter(|v| v.is_finite()).map(|v| (v.clamp(0.0, 2.0) * 10.0).round() / 10.0)
}

fn temperature_of(body: &Value) -> Option<Option<f64>> {
    match body.get("temperature") {
        None => None,
        Some(Value::Null) => Some(None),
        Some(v) => v.as_f64().map(|f| normalize_temperature(Some(f))),
    }
}

/// 组装模型请求体。thinking 字段只发给 DeepSeek（域名或模型名含
/// deepseek）：其他服务商可能拒收未知字段，不冒这个险。
/// DeepSeek flash 默认深度思考开且强度 high、入戏慢，默认关。
fn model_request_body(profile: &ModelProfile, messages: Vec<Value>) -> Value {
    model_request_body_stream(profile, messages, false)
}

fn model_request_body_stream(profile: &ModelProfile, messages: Vec<Value>, stream: bool) -> Value {
    let mut body = json!({"model": profile.model, "messages": messages, "stream": stream});
    if let Some(t) = profile.temperature {
        body["temperature"] = json!(t);
    }
    let is_deepseek = profile.base_url.to_lowercase().contains("deepseek")
        || profile.model.to_lowercase().contains("deepseek");
    if is_deepseek {
        if profile.thinking_mode == "off" {
            body["thinking"] = json!({"type": "disabled"});
        } else {
            body["thinking"] = json!({"type": "enabled"});
            body["reasoning_effort"] = json!(profile.thinking_mode);
        }
    }
    body
}

async fn call_model_inner(
    state: &AppState,
    profile: &ModelProfile,
    messages: Vec<Value>,
) -> Result<String, ModelFailure> {
    let url = format!("{}/chat/completions", profile.base_url);
    let resp = state
        .http
        .post(&url)
        .bearer_auth(profile.api_key.trim())
        .json(&model_request_body(profile, messages))
        .send()
        .await
        .map_err(|e| {
            if e.is_timeout() {
                model_timeout_failure()
            } else if e.is_builder() {
                model_bad_address_failure()
            } else {
                model_network_failure("连不上模型服务，请检查网络和接口地址")
            }
        })?;
    let status = resp.status();
    // 先读文本再解析：非 JSON 响应体也按分类走，不 panic 不透传长报文。
    let body_text = resp.text().await.map_err(|e| {
        if e.is_timeout() {
            model_timeout_failure()
        } else {
            model_network_failure("读取模型响应失败")
        }
    })?;
    let payload: Option<Value> = serde_json::from_str(&body_text).ok();
    if !status.is_success() {
        let failure = classify_model_http_failure(status.as_u16(), payload.as_ref());
        app_log(&state.db_path, "WARN", "model.http",
            &format!("配置「{}」上游状态 {} code={}", profile.name, status.as_u16(), failure.0));
        return Err(failure);
    }
    let payload = payload.ok_or_else(|| model_error_failure("模型返回格式不对"))?;
    classify_model_payload(&payload)
}

/// 单配置调用 + 自动重试（0.1.9）：限流/5xx/连不上/空回复隔 1.2 秒
/// 重试一次；超时与 401/403/400 不重试（等满了/改配置才有用）。
async fn call_model_retry_once(
    state: &AppState,
    profile: &ModelProfile,
    messages: Vec<Value>,
) -> Result<String, ModelFailure> {
    match call_model(state, profile, messages.clone()).await {
        Ok(reply) => Ok(reply),
        Err(e) if model_failure_retryable(e.0) => {
            app_log(&state.db_path, "INFO", "model.retry",
                &format!("配置「{}」{}，{}ms 后自动重试一次",
                    profile.name, e.0, model_retry_delay_ms()));
            tokio::time::sleep(Duration::from_millis(model_retry_delay_ms())).await;
            call_model(state, profile, messages).await
        }
        Err(e) => Err(e),
    }
}

/// 主配置调用（带自动重试），失败自动切备用配置（同样带重试）；
/// 仍失败返回友好中文错误（不含任何密钥）。
async fn call_model_with_fallback(
    state: &AppState,
    attempts: &[ModelProfile],
    messages: Vec<Value>,
) -> Result<String, ModelFailure> {
    let Some(primary) = attempts.first() else {
        return Err(model_error_failure("尚未配置模型密钥"));
    };
    let primary_err = match call_model_retry_once(state, primary, messages.clone()).await {
        Ok(reply) => return Ok(reply),
        Err(e) => e,
    };
    let Some(fallback) = attempts.get(1) else {
        return Err(primary_err);
    };
    match call_model_retry_once(state, fallback, messages).await {
        Ok(reply) => Ok(reply),
        Err((code, message)) => {
            let clean = |m: &str, key: &str| {
                let m = if key.trim().is_empty() {
                    m.to_string()
                } else {
                    m.replace(key.trim(), "****")
                };
                m.trim().trim_end_matches('。').to_string()
            };
            Err((
                code,
                format!(
                    "主配置和备用配置都调用失败。主配置「{}」：{}；备用配置「{}」：{}。请到模型设置里检查接口地址、API Key 和模型名后重试。",
                    primary.name,
                    clean(&primary_err.1, &primary.api_key),
                    fallback.name,
                    clean(&message, &fallback.api_key),
                ),
            ))
        }
    }
}


/// 流式增量通道：累计展示文本（前端整段替换，不拼接不闪烁）。
type StreamTx = tokio::sync::mpsc::UnboundedSender<String>;

struct StreamFailure {
    failure: ModelFailure,
    partial: String,
}

/// 单配置流式调用（0.1.12）：stream=true 逐片读 SSE，增量经 tx
/// 上屏；中途断流带回已出原文，调用方保留部分回复不重复落消息。
async fn call_model_stream_inner(
    state: &AppState,
    profile: &ModelProfile,
    messages: Vec<Value>,
    theater: bool,
    tx: &StreamTx,
) -> Result<String, StreamFailure> {
    let fail = |failure: ModelFailure, partial: String| StreamFailure { failure, partial };
    let url = format!("{}/chat/completions", profile.base_url);
    let mut resp = state
        .http
        .post(&url)
        .bearer_auth(profile.api_key.trim())
        .json(&model_request_body_stream(profile, messages, true))
        .send()
        .await
        .map_err(|e| {
            let f = if e.is_timeout() {
                model_timeout_failure()
            } else if e.is_builder() {
                model_bad_address_failure()
            } else {
                model_network_failure("连不上模型服务，请检查网络和接口地址")
            };
            fail(f, String::new())
        })?;
    let status = resp.status();
    if !status.is_success() {
        let body_text = resp.text().await.unwrap_or_default();
        let payload: Option<Value> = serde_json::from_str(&body_text).ok();
        let failure = classify_model_http_failure(status.as_u16(), payload.as_ref());
        app_log(&state.db_path, "WARN", "model.http",
            &format!("配置「{}」上游状态 {} code={} stream=1",
                profile.name, status.as_u16(), failure.0));
        return Err(fail(failure, String::new()));
    }
    // 服务商不支持流式时可能直接回整段 JSON：识别后按整段处理。
    let content_type = resp.headers()
        .get(reqwest::header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok()).unwrap_or("").to_string();
    if content_type.contains("application/json") {
        let body_text = resp.text().await.unwrap_or_default();
        let payload: Option<Value> = serde_json::from_str(&body_text).ok();
        return match payload.as_ref().map(classify_model_payload) {
            Some(Ok(reply)) => {
                let _ = tx.send(stream_display_text(&reply, theater));
                Ok(reply)
            }
            Some(Err(f)) => Err(fail(f, String::new())),
            None => Err(fail(model_error_failure("模型返回格式不对"), String::new())),
        };
    }
    let mut parser = SseDeltaParser::default();
    let mut raw = String::new();
    let mut last_display = String::new();
    loop {
        match resp.chunk().await {
            Ok(Some(bytes)) => {
                let text = String::from_utf8_lossy(&bytes);
                for delta in parser.feed(&text) {
                    raw.push_str(&delta);
                }
                let display = stream_display_text(&raw, theater);
                if display != last_display {
                    last_display = display.clone();
                    let _ = tx.send(display);
                }
            }
            Ok(None) => break,
            Err(e) => {
                let f = if e.is_timeout() {
                    model_timeout_failure()
                } else {
                    model_network_failure("回复中途断开了")
                };
                app_log(&state.db_path, "WARN", "model.stream",
                    &format!("配置「{}」中途断流 code={} partial_chars={}",
                        profile.name, f.0, raw.chars().count()));
                return Err(fail(f, raw));
            }
        }
    }
    if raw.trim().is_empty() {
        return Err(fail(model_empty_failure(), String::new()));
    }
    Ok(raw)
}

/// 流式调用 + 重试/备用（0.1.12）：还没出字时口径与整段一致
/// （可重试错误重试一次、再切备用）；已经出字后断流不再重试
/// 避免重复生成，返回已出部分并标 truncated，调用方落库保留。
async fn call_model_stream_with_fallback(
    state: &AppState,
    attempts: &[ModelProfile],
    messages: Vec<Value>,
    theater: bool,
    tx: Option<&StreamTx>,
) -> Result<(String, bool), ModelFailure> {
    let Some(tx) = tx else {
        return call_model_with_fallback(state, attempts, messages)
            .await.map(|r| (r, false));
    };
    let Some(primary) = attempts.first() else {
        return Err(model_error_failure("尚未配置模型密钥"));
    };
    let mut last_err: Option<ModelFailure> = None;
    for (idx, profile) in attempts.iter().take(2).enumerate() {
        let mut attempt = 0;
        loop {
            attempt += 1;
            match call_model_stream_inner(state, profile, messages.clone(), theater, tx).await {
                Ok(reply) => return Ok((reply, false)),
                Err(StreamFailure { failure, partial }) => {
                    if !partial.trim().is_empty() {
                        return Ok((partial, true));
                    }
                    if attempt == 1 && model_failure_retryable(failure.0) {
                        app_log(&state.db_path, "INFO", "model.retry",
                            &format!("配置「{}」{}，流式自动重试一次",
                                profile.name, failure.0));
                        tokio::time::sleep(
                            Duration::from_millis(model_retry_delay_ms())).await;
                        continue;
                    }
                    last_err = Some(failure);
                    break;
                }
            }
        }
        if idx == 0 && attempts.len() > 1 {
            continue;
        }
        break;
    }
    Err(last_err.unwrap_or_else(|| model_error_failure("模型调用失败")))
}

/// NDJSON 事件流响应（0.1.12）：delta 行逐字上屏，final/error 收尾。
/// 前端逐行读；final 的 data 与整段接口响应同形。
fn ndjson_stream_response(
    rx: tokio::sync::mpsc::UnboundedReceiver<String>,
) -> Response {
    struct RxStream(tokio::sync::mpsc::UnboundedReceiver<String>);
    impl futures_core::Stream for RxStream {
        type Item = Result<axum::body::Bytes, std::io::Error>;
        fn poll_next(
            mut self: std::pin::Pin<&mut Self>,
            cx: &mut std::task::Context<'_>,
        ) -> std::task::Poll<Option<Self::Item>> {
            match self.0.poll_recv(cx) {
                std::task::Poll::Ready(Some(line)) => std::task::Poll::Ready(
                    Some(Ok(axum::body::Bytes::from(line)))),
                std::task::Poll::Ready(None) => std::task::Poll::Ready(None),
                std::task::Poll::Pending => std::task::Poll::Pending,
            }
        }
    }
    let body = axum::body::Body::from_stream(RxStream(rx));
    Response::builder()
        .header("content-type", "application/x-ndjson; charset=utf-8")
        .header("cache-control", "no-cache")
        .body(body)
        .unwrap_or_else(|_| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", "流式响应组装失败。"))
}

/// 跑一轮流式核心并把 delta/final/error 写成 NDJSON 行。
fn spawn_ndjson<F, Fut>(core: F) -> Response
where
    F: FnOnce(StreamTx) -> Fut + Send + 'static,
    Fut: std::future::Future<Output = ApiResult> + Send + 'static,
{
    let (line_tx, line_rx) = tokio::sync::mpsc::unbounded_channel::<String>();
    let (delta_tx, mut delta_rx) = tokio::sync::mpsc::unbounded_channel::<String>();
    let fwd_tx = line_tx.clone();
    tokio::spawn(async move {
        while let Some(text) = delta_rx.recv().await {
            let line = json!({"type": "delta", "text": text}).to_string() + "\n";
            if fwd_tx.send(line).is_err() { break; }
        }
    });
    tokio::spawn(async move {
        let line = match core(delta_tx).await {
            Ok(resp) => {
                let bytes = axum::body::to_bytes(resp.into_body(), 4 * 1024 * 1024)
                    .await.unwrap_or_default();
                let v: Value = serde_json::from_slice(&bytes).unwrap_or(Value::Null);
                json!({"type": "final", "data": v}).to_string()
            }
            Err(resp) => {
                let status = resp.status().as_u16();
                let bytes = axum::body::to_bytes(resp.into_body(), 64 * 1024)
                    .await.unwrap_or_default();
                let parsed: Value = serde_json::from_slice(&bytes)
                    .unwrap_or_else(|_| json!({"error": {"code": "model_error",
                        "message": "回复失败，再试一次。"}}));
                json!({"type": "error", "status": status,
                    "error": parsed.get("error").cloned().unwrap_or(parsed)}).to_string()
            }
        };
        let _ = line_tx.send(line + "\n");
    });
    ndjson_stream_response(line_rx)
}

/// 上游错误详情：取 error.message/message，截断并抹掉密钥原文。
fn upstream_error_detail(payload: Option<&Value>, api_key: &str) -> String {
    let raw = payload
        .and_then(|v| {
            v.get("error")
                .and_then(|e| e.get("message"))
                .and_then(|m| m.as_str())
                .or_else(|| v.get("message").and_then(|m| m.as_str()))
        })
        .unwrap_or("")
        .trim()
        .to_string();
    let raw = if api_key.trim().is_empty() {
        raw
    } else {
        raw.replace(api_key.trim(), "****")
    };
    truncate_chars(&raw, 120)
}

/// 上游调用失败（0.2.2）：kind 分原因、tech 只进运行日志，
/// 给用户看的人话由 model_test_failure_message(kind) 给，
/// 不报错误码、不透传英文原文。
struct UpstreamFailure {
    kind: &'static str,
    tech: String,
}

/// GET {base}/models 拉模型列表，解析 data[].id（去重保序）。
async fn fetch_upstream_models(
    state: &AppState,
    profile: &ModelProfile,
) -> Result<Vec<String>, UpstreamFailure> {
    let url = format!("{}/models", profile.base_url);
    let resp = state
        .http
        .get(&url)
        .bearer_auth(profile.api_key.trim())
        .timeout(Duration::from_secs(15))
        .send()
        .await
        .map_err(|e| UpstreamFailure {
            // 地址本身不合法=接口连不上；超时/连不上/DNS=网络问题。
            kind: if e.is_builder() { "unreachable" } else { "network" },
            tech: format!("GET {url} 失败：{e}"),
        })?;
    let status = resp.status();
    let body_text = resp.text().await.map_err(|e| UpstreamFailure {
        kind: "network",
        tech: format!("GET {url} 读响应失败：{e}"),
    })?;
    let payload: Option<Value> = serde_json::from_str(&body_text).ok();
    if !status.is_success() {
        let detail = upstream_error_detail(payload.as_ref(), &profile.api_key);
        let code_text = payload
            .as_ref()
            .and_then(|v| {
                v.pointer("/error/code")
                    .or_else(|| v.get("code"))
                    .map(value_to_text)
            })
            .unwrap_or_default();
        return Err(UpstreamFailure {
            kind: model_test_failure_kind(
                status.as_u16(),
                &format!("{code_text} {detail}"),
            ),
            tech: format!("GET {url} 上游状态 {}：{detail}", status.as_u16()),
        });
    }
    let data = payload
        .as_ref()
        .and_then(|v| v.get("data"))
        .and_then(|d| d.as_array())
        .ok_or_else(|| UpstreamFailure {
            kind: "unknown",
            tech: format!("GET {url} 返回的模型列表格式不对（没有 data 数组）"),
        })?;
    let mut models: Vec<String> = Vec::new();
    for item in data {
        if let Some(id) = item.get("id").and_then(|x| x.as_str()) {
            let id = id.trim();
            if !id.is_empty() && !models.iter().any(|m| m == id) {
                models.push(id.to_string());
            }
        }
    }
    Ok(models)
}

/// 距某个 ISO 时间过了多少天（解析失败按 0）。
fn days_since(iso: &str) -> f64 {
    chrono::DateTime::parse_from_rfc3339(iso)
        .map(|t| {
            let secs = chrono::Utc::now()
                .signed_duration_since(t.with_timezone(&chrono::Utc))
                .num_seconds();
            (secs as f64 / 86_400.0).max(0.0)
        })
        .unwrap_or(0.0)
}

/// 对该角色全部记忆施加遗忘衰减并落库（不刷新 last_touched，否则衰减永远重置）。
fn apply_memory_decay(conn: &Connection, character_id: i64) {
    // 衰减倍率 = 记性档位 × 记忆性格包（0.1.12）decay_rate，
    // 相乘钳制 0..3；没装包时只剩档位倍率，均衡档即现状。
    let tier = memory_tier_weights(&character_memory_tier(conn, character_id));
    let decay_rate = combined_memory_weight(
        tier.decay_rate,
        crate::plugins::memory_traits_for_character(conn, character_id)
            .map(|t| t.decay_rate).unwrap_or(1.0),
    );
    let rows: Vec<(i64, f64, f64, String)> = conn
        .prepare("SELECT id,importance,strength,last_touched FROM memories WHERE character_id=?1")
        .and_then(|mut stmt| {
            let mapped = stmt.query_map([character_id], |r| {
                Ok((
                    r.get::<_, i64>(0)?,
                    r.get::<_, f64>(1)?,
                    r.get::<_, f64>(2)?,
                    r.get::<_, String>(3)?,
                ))
            })?;
            Ok(mapped.filter_map(|r| r.ok()).collect())
        })
        .unwrap_or_default();
    for (mid, importance, strength, last_touched) in rows {
        let decayed = decayed_strength(strength, importance, days_since(&last_touched) * decay_rate);
        if (decayed - strength).abs() > 0.001 {
            let _ = conn.execute(
                "UPDATE memories SET strength=?1 WHERE id=?2",
                params![decayed, mid],
            );
        }
    }
}

struct PromptContext {
    world_hits: Vec<String>,
    memories: Vec<String>,
}

/// 收集注入 prompt 的世界书命中 + 相关记忆 top5。
/// allowed 决定某 level 能否注入（日常/剧场各传自己的过滤，防串账核心）；
/// 记忆先衰减再排序，被注入的触碰强化 +0.05 并刷新 last_touched。
fn collect_context(
    conn: &Connection,
    character_id: i64,
    query: &str,
    hit_text: &str,
    allowed: &dyn Fn(Level) -> bool,
    user_name: &str,
    char_name: &str,
) -> Result<PromptContext, Response> {
    let mut stmt = conn
        .prepare(
            "SELECT id,keywords,content,level,COALESCE(secondary_keywords,''),COALESCE(is_constant,0),COALESCE(probability,100),COALESCE(depth,4) FROM world_entries \
             WHERE character_id=?1 AND enabled=1 ORDER BY id ASC",
        )
        .map_err(db_err)?;
    // 深触发（0.0.23）：常驻恒注入；主关键词命中且次级关键词（若有）也命中；
    // depth 只看最近 depth 行文本；probability 按条目+文本确定性抽样（0 永不、100 必中）。
    let world_hits: Vec<String> = stmt
        .query_map([character_id], |r| {
            Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?, r.get::<_, String>(2)?,
                r.get::<_, String>(3)?, r.get::<_, String>(4)?, r.get::<_, i64>(5)?,
                r.get::<_, f64>(6)?, r.get::<_, i64>(7)?))
        })
        .map_err(db_err)?
        .filter_map(|r| r.ok())
        .filter(|(wid, kw, _, level, secondary, is_const, probability, depth)| {
            if !Level::parse(level).map(|l| allowed(l)).unwrap_or(false) { return false; }
            let lines: Vec<&str> = hit_text.lines().collect();
            let depth = (*depth).clamp(0, 50) as usize;
            let scoped = if depth == 0 || lines.len() <= depth { hit_text.to_string() }
                else { lines[lines.len()-depth..].join("\n") };
            let triggered = *is_const != 0
                || (keyword_hit(kw, &scoped)
                    && (secondary.trim().is_empty() || keyword_hit(secondary, &scoped)));
            if !triggered { return false; }
            let probability = probability.clamp(0.0, 100.0);
            if probability >= 100.0 { return true; }
            if probability <= 0.0 { return false; }
            let mut hash: u64 = 1469598103934665603;
            for b in format!("{wid}:{scoped}").bytes() {
                hash ^= b as u64; hash = hash.wrapping_mul(1099511628211);
            }
            (hash % 100) as f64 <= probability
        })
        .take(5)
        .map(|(_, _, content, _, _, _, _, _)| truncate_chars(&expand_macros(&content, user_name, char_name), 800))
        .collect();
    drop(stmt);
    // 插件世界书（地基批）：该角色启用的插件条目与自有世界书同口径
    // 触发/分级/概率，自有优先、总量仍封顶 5 条，防提示词膨胀。
    let mut world_hits = world_hits;
    if world_hits.len() < 5 {
        for plugin in crate::plugins::plugins_for_character(conn, character_id) {
            for entry in crate::plugins::world_entries_of(&plugin) {
                if world_hits.len() >= 5 { break; }
                if !allowed(entry.level) { continue; }
                let lines: Vec<&str> = hit_text.lines().collect();
                let depth = entry.depth.clamp(0, 50) as usize;
                let scoped = if depth == 0 || lines.len() <= depth {
                    hit_text.to_string()
                } else {
                    lines[lines.len() - depth..].join("\n")
                };
                let triggered = entry.is_constant
                    || (keyword_hit(&entry.keywords, &scoped)
                        && (entry.secondary_keywords.trim().is_empty()
                            || keyword_hit(&entry.secondary_keywords, &scoped)));
                if !triggered { continue; }
                let probability = entry.probability.clamp(0.0, 100.0);
                if probability <= 0.0 { continue; }
                if probability < 100.0 {
                    let mut hash: u64 = 1469598103934665603;
                    for b in format!("plugin:{}:{}:{}", entry.plugin_id, entry.entry_id, scoped).bytes() {
                        hash ^= b as u64;
                        hash = hash.wrapping_mul(1099511628211);
                    }
                    if (hash % 100) as f64 > probability { continue; }
                }
                world_hits.push(truncate_chars(
                    &expand_macros(&entry.content, user_name, char_name), 800));
            }
            if world_hits.len() >= 5 { break; }
        }
    }

    apply_memory_decay(conn, character_id);
    let mut stmt = conn
        .prepare(
            "SELECT id,content,importance,strength,level,created_at,last_touched \
             FROM memories WHERE character_id=?1",
        )
        .map_err(db_err)?;
    let mut memories: Vec<(i64, String, f64, usize)> = stmt
        .query_map([character_id], |r| {
            Ok((
                r.get::<_, i64>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, f64>(2)?,
                r.get::<_, f64>(3)?,
                r.get::<_, String>(4)?,
                r.get::<_, String>(5)?,
                r.get::<_, String>(6)?,
            ))
        })
        .map_err(db_err)?
        .filter_map(|r| r.ok())
        .filter(|(_, _, _, _, level, _, _)| {
            Level::parse(level).map(|l| allowed(l)).unwrap_or(false)
        })
        // 0.0.6 四层：prompt 只注入长期 + 淡忘，快忘/归档不注入。
        .filter(|(_, _, importance, strength, _, created_at, last_touched)| {
            let (layer, _) = memory_layer(
                *importance,
                *strength,
                days_since(created_at),
                days_since(last_touched),
            );
            memory_layer_injectable(layer)
        })
        .map(|(mid, content, importance, strength, _, _, _)| {
            let rel = relevance_score(&content, query);
            (mid, content, strength * importance, rel)
        })
        .collect();
    drop(stmt);
    memories.sort_by(|a, b| {
        b.3.cmp(&a.3)
            .then_with(|| b.2.partial_cmp(&a.2).unwrap_or(std::cmp::Ordering::Equal))
    });
    memories.truncate(5);
    // 被想起的记忆强化：strength +0.05（封顶 1）+ 刷新触碰时间
    for (mid, _, _, _) in &memories {
        let _ = conn.execute(
            "UPDATE memories SET strength=MIN(1.0, strength+0.05), last_touched=?1 WHERE id=?2",
            params![now_iso(), mid],
        );
    }
    Ok(PromptContext {
        world_hits,
        memories: memories
            .into_iter()
            .map(|(_, content, _, _)| {
                truncate_chars(&expand_macros(&content, user_name, char_name), 300)
            })
            .collect(),
    })
}

/// system 固定前缀（0.1.8 提示词缓存）：人设/关系/阶段/卡指令等
/// 不随每轮变化的内容靠前，服务商前缀缓存才能命中。
/// identity 是本轮对方身份（日常/主动/日记=主身份，剧场=所选身份
/// 或主身份），性别代词一句话在此注入（0.1.18）。
fn base_system_stable(
    c: &CharacterRow,
    user_name: &str,
    identity: &UserIdentity,
    daily: bool,
) -> String {
    let mut system = String::new();
    system.push_str(&format!("你是{}，一个真实生活着的人。\n", c.name));
    if normalize_gender(&c.gender).is_empty() {
        system.push_str(
            "你的性别没有填写：不要自行推断自己的性别与身体特征，别人称呼你时用你的名字或「TA」，跟随设定与对方的说法。\n",
        );
    } else {
        system.push_str(&format!(
            "你的性别是{}，别人称呼你时用代词「{}」。\n",
            c.gender,
            pronoun_for_gender(&c.gender)
        ));
    }
    if let Some(age) = c.age {
        system.push_str(&format!("你今年{age}岁。\n"));
    }
    if !c.summary.is_empty() {
        system.push_str(&format!(
            "一句话的你：{}\n",
            expand_macros(&c.summary, user_name, &c.name)
        ));
    }
    if !c.layers.is_empty() {
        // 0.1.11 分层取用：日常只带日常人设+TA日常；剧场只带剧场规则
        // （基础资料/一句话已在上面），人设长文与日常不进剧场。
        if daily {
            if let Some(persona) = layer_text(c, "daily_persona").filter(|t| !t.trim().is_empty()) {
                system.push_str(&format!(
                    "关于你：\n{}\n",
                    truncate_chars(&expand_macros(persona.trim(), user_name, &c.name), LAYER_PERSONA_CAP)
                ));
            }
            if let Some(life) = layer_text(c, "daily_life").filter(|t| !t.trim().is_empty()) {
                system.push_str(&format!(
                    "【TA的日常】\n{}\n",
                    truncate_chars(&expand_macros(life.trim(), user_name, &c.name), LAYER_LIFE_CAP)
                ));
            }
        } else if layer_enabled(c, "theater_rules") {
            if let Some(rules) = layer_text(c, "theater_rules").filter(|t| !t.trim().is_empty()) {
                system.push_str(&format!(
                    "【剧场规则】{}\n",
                    truncate_chars(&expand_macros(rules.trim(), user_name, &c.name), LAYER_RULES_CAP)
                ));
            }
        }
    } else if !c.description.is_empty() {
        system.push_str(&format!(
            "关于你：\n{}\n",
            truncate_chars(&expand_macros(&c.description, user_name, &c.name), 4000)
        ));
    }
    if !user_name.trim().is_empty() {
        system.push_str(&format!("对方的名字是「{}」。\n", user_name.trim()));
    }
    system.push_str(&identity.context());
    system.push_str(&format!(
        "你们的关系是「{}」，{}，{}，{}。你称呼对方为「{}」。\n",
        c.relationship,
        closeness_text(c.closeness),
        trust_text(c.trust),
        initiative_text(c.initiative),
        c.address_term
    ));
    system.push_str(&stage_context_for(effective_stage(c), &c.gender));
    system.push('\n');
    if daily {
        if is_stranger_like(&c.relationship) && c.closeness < 0.30 {
            system.push_str("你们还不熟：称呼和语气保持克制礼貌，不要过分亲昵。\n");
        } else {
            system.push_str("称呼对方时自然地用上面的称呼，不用每句都喊，偶尔带出来才像真人。\n");
        }
    }
    // 0.1.0：卡内 system_prompt 仅用户在导入确认页勾选后注入，只对该角色。
    if c.use_card_system_prompt && !c.card_system_prompt.trim().is_empty() {
        system.push_str(&format!(
            "【角色卡指令（用户已确认启用）】{}\n",
            truncate_chars(&expand_macros(c.card_system_prompt.trim(), user_name, &c.name), 4000)
        ));
    }
    system
}

/// system 动态后缀（0.1.8）：真实时间/作息每轮都变，放固定前缀之后。
fn base_system_dynamic(c: &CharacterRow, local_time: Option<&str>, daily: bool) -> String {
    base_system_dynamic_routine(c, local_time, daily, None)
}

/// 作息包状态覆盖（0.1.11）：装了作息扩展且命中时段时用包里的状态。
fn base_system_dynamic_routine(
    c: &CharacterRow,
    local_time: Option<&str>,
    daily: bool,
    routine_override: Option<&str>,
) -> String {
    let mut system = String::new();
    system.push_str(&resolve_time_context(local_time));
    system.push('\n');
    if daily {
        let hour = resolve_local_hour(local_time);
        let status = routine_override
            .map(|s| s.to_string())
            .unwrap_or_else(|| routine_status(hour, c.id).to_string());
        system.push_str(&format!(
            "你现在{status}，过着自己的日子。聊天时自然带过就好，不要像报备行程一样逐项汇报，也不要每句都提。\n"
        ));
    }
    system
}

/// 当前作息状态文案：作息扩展优先，默认作息兜底。
fn routine_status_for(conn: &Connection, c: &CharacterRow, local_time: Option<&str>) -> String {
    let hour = resolve_local_hour(local_time);
    crate::plugins::routine_for_character(conn, c.id, hour)
        .map(|(status, _)| status)
        .unwrap_or_else(|| routine_status(hour, c.id).to_string())
}

/// system 公共部分：固定前缀 + 动态后缀（语义与旧版一致，只调顺序）。
fn base_system(
    c: &CharacterRow,
    local_time: Option<&str>,
    user_name: &str,
    identity: &UserIdentity,
    daily: bool,
) -> String {
    let mut system = base_system_stable(c, user_name, identity, daily);
    system.push_str(&base_system_dynamic(c, local_time, daily));
    system
}

/// 0.1.0：卡内 post_history_instructions 勾选后作为历史之后的系统指令追加。
fn push_post_history(messages: &mut Vec<Value>, c: &CharacterRow, user_name: &str, theater: bool) {
    if c.use_card_post_history && !c.card_post_history.trim().is_empty() {
        messages.push(json!({
            "role": "system",
            "content": truncate_chars(
                &expand_macros(c.card_post_history.trim(), user_name, &c.name), 4000),
        }));
    }
    // 每角色剧场提示词（像酒馆 PHI）：默认空、无预置；写了只在该角色
    // 剧场演出时于历史后注入，日常永不读，清空即关。
    if theater && c.layers.is_empty() && !c.theater_prompt.trim().is_empty() {
        messages.push(json!({
            "role": "system",
            "content": format!("【剧场提示词】{}", truncate_chars(
                &expand_macros(c.theater_prompt.trim(), user_name, &c.name), 4000)),
        }));
    }
}

fn append_context(system: &mut String, ctx: &PromptContext) {
    if !ctx.world_hits.is_empty() {
        system.push_str("【你知道的事】\n");
        for w in &ctx.world_hits {
            system.push_str(&format!("- {w}\n"));
        }
    }
    if !ctx.memories.is_empty() {
        system.push_str("【你记得的事】\n");
        for m in &ctx.memories {
            system.push_str(&format!("- {m}\n"));
        }
    }
}

/// emoji 频率指引（0.1.14）：只进日常/主动，不进剧场正文。
/// 按性格关键词与关系阶段给频率，避免所有 TA 都不发或都刷屏。
fn emoji_guidance(c: &CharacterRow) -> String {
    let persona = format!("{} {} {}", c.summary, c.description,
        layer_text(c, "daily_persona").unwrap_or(""));
    let lively = ["活泼", "开朗", "俏皮", "可爱", "撒娇", "元气", "话痨", "爱笑", "调皮",
        "外向", "热情", "大大咧咧", "爽朗", "爱闹", "嘴甜", "黏人", "娇憨", "明媚",
        "阳光", "健谈", "爱玩", "鬼马", "灵动", "甜妹", "少女感"]
        .iter().any(|k| persona.contains(k));
    let reserved = ["沉稳", "冷淡", "克制", "严肃", "内敛", "寡言", "清冷", "高冷",
        "安静", "淡然", "疏离", "理性", "慢热"]
        .iter().any(|k| persona.contains(k));
    let stage = effective_stage(c);
    // 0.3.2 频率拉开：开朗的明显多发、沉稳的明显少发，
    // 给具体占比，免得所有 TA 都一个样（蒋娜开朗却从不发）。
    let freq = if reserved && !lively {
        "你性子偏沉稳，emoji 很少用：十条里最多一两条带一个，情绪明显时才带，不要每条都带。"
    } else if lively && stage >= 2 {
        "你性子活泼开朗、和对方也熟了：发消息要自然带 emoji，像真人聊天那样，大约三四成消息带一个，开心撒娇时更可以带，"
    } else if lively {
        "你性子活泼开朗：发消息大约两三成带一个 emoji 很自然，不要条条都不带，"
    } else if stage >= 3 {
        "你们已经很亲近了：发消息大约两成可以自然带 emoji，"
    } else if stage >= 2 {
        "你们熟起来了：发消息偶尔带一个 emoji 很自然，大约一两成，"
    } else {
        "你们还不算熟：emoji 偶尔带一个就好，不要显得过分热络，"
    };
    let tail = if reserved && !lively { "" } else {
        "开心、撒娇、调侃、委屈时尤其可以带；但不要每条都带、不要一串刷屏，         一条最多一两个，放在句尾最自然。严肃或难过的话题就别带。"
    };
    format!("【emoji】{freq}{tail}\n")
}

/// 喜好锚点 + 话题冷却（0.3.2）：喜好是锚点不是剧本——
/// 从喜好里自然带话题、轮换侧面；最近反复聊的话题先放一放，
/// 免得一直猫和茶。recent 是最近 TA 的日常消息原文。
fn topic_guidance(c: &CharacterRow, recent_assistant: &[String]) -> String {
    let likes: Vec<String> = c.likes
        .split(|ch| matches!(ch, '、' | '，' | ',' | '；' | ';' | '/' | '\n'))
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .take(12)
        .collect();
    // 冷却判定与日常话题共用（0.5.0 cooled_topic_words）。
    let cooled = cooled_topic_words(c, recent_assistant);
    let fresh_likes: Vec<&String> = likes.iter()
        .filter(|l| !cooled.contains(l)).collect();
    if likes.is_empty() && cooled.is_empty() {
        return String::new();
    }
    let mut out = String::from("【喜好与话题】");
    if !likes.is_empty() {
        out.push_str(&format!(
            "你喜欢{}。这是你的喜好锚点，不是剧本：聊到相关时自然带出、每次换个侧面，也可以聊喜好之外的事，不要被喜好框死、不要逐条汇报。",
            likes.join("、")));
    }
    if !fresh_likes.is_empty() {
        out.push_str(&format!(
            "想带新话题时可以从还没聊透的喜好里挑一件小事：{}。",
            fresh_likes.iter().map(|s| s.as_str()).collect::<Vec<_>>().join("、")));
    }
    if !cooled.is_empty() {
        out.push_str(&format!(
            "最近{}已经聊过好几次了，先放一放，这次不要再主动提，除非对方先提起。",
            cooled.join("、")));
    }
    out.push('\n');
    out
}


/// 随机事件注入（0.1.15 剧情扩展）：按 scope/level/概率/冷却掷一件，
/// 命中才注入一句「刚刚发生的小插曲」；没装包/没命中/冷却内为空串。
/// seed 由调用方给（同轮重组 prompt 结果稳定），冷却记录在掷中时落库。
fn random_event_context(
    conn: &Connection,
    c: &CharacterRow,
    scope: &str,
    local_time: Option<&str>,
    allowed: &dyn Fn(Level) -> bool,
    seed: &str,
    user_name: &str,
) -> String {
    // 0.1.17：角色模式随机事件开关关时不注入、也不掷/不记冷却。
    if !c.switches.random_events {
        return String::new();
    }
    let Some(event) = crate::plugins::roll_random_event_level(
        conn, c.id, scope, &today_key(local_time), seed, allowed,
    ) else {
        return String::new();
    };
    let where_text = if scope == "theater" { "这一个场景里" } else { "接下来的聊天里" };
    format!(
        "【随机事件】{}。这是刚刚真实发生的小插曲，在{where_text}自然带出来、让它影响接下来一小段就好，不要生硬播报、不要每句都提，也不要编造与之冲突的版本。\n",
        expand_macros(event.text.trim(), user_name, &c.name)
    )
}

/// 组装日常聊天 prompt（chat 与重新生成共用，保证分寸/记忆/引用注入一致）。
/// before_id 给定时只取它之前的历史（重新生成任意一条 TA 消息时用）。
fn build_daily_messages(
    conn: &Connection,
    c: &CharacterRow,
    local_time: Option<&str>,
    before_id: Option<i64>,
    query_text: &str,
) -> Result<(Vec<Value>, bool, String), Response> {
    let id = c.id;
    let user_name = user_name_of(conn);
    let (tl_global, tl_char) = theater_level_flags(conn, id);
    let age = c.age;
    let l1_allowed = daily_level_allowed(Level::L1)
        && (effective_stage(c) >= 2 || is_intimate_relationship(&c.relationship));
    let allowed = |l: Level| daily_level_allowed(l);
    let mut stmt = conn
        .prepare(
            "SELECT role,content,level,COALESCE(quote_content,''),COALESCE(quote_role,'') \
             FROM messages \
             WHERE character_id=?1 AND kind='daily' AND msg_type<>'opening' \
               AND (?2 IS NULL OR id<?2) \
             ORDER BY id DESC LIMIT 20",
        )
        .map_err(db_err)?;
    let mut history: Vec<(String, String)> = stmt
        .query_map(params![id, before_id], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, String>(2)?,
                r.get::<_, String>(3)?,
                r.get::<_, String>(4)?,
            ))
        })
        .map_err(db_err)?
        .filter_map(|r| r.ok())
        .filter(|(_, _, level, _, _)| {
            Level::parse(level).map(|l| allowed(l)).unwrap_or(false)
        })
        .map(|(role, content, _, quote_content, quote_role)| {
            let injected = if role == "assistant" {
                expand_macros(&strip_status_bar(&content).0, &user_name, &c.name)
            } else {
                expand_macros(&content, &user_name, &c.name)
            };
            // 引用回复：模型明确知道这句在回哪一句（原文标注，不改存储原文）。
            let injected = if quote_content.trim().is_empty() {
                injected
            } else {
                let who = if quote_role == "assistant" { "你" } else { "对方" };
                format!(
                    "（引用{who}刚才说的：「{}」）\n{}",
                    expand_macros(quote_content.trim(), &user_name, &c.name),
                    injected
                )
            };
            (role, injected)
        })
        .collect();
    drop(stmt);
    history.reverse();
    let expanded_text = expand_macros(query_text, &user_name, &c.name);
    let hit_text = {
        let mut t = expanded_text.clone();
        for (_, content) in history.iter().rev().take(4) {
            t.push('\n');
            t.push_str(content);
        }
        t
    };
    let ctx = collect_context(conn, id, &expanded_text, &hit_text, &allowed, &user_name, &c.name)?;
    let mut system = base_system_stable(c, &user_name, &main_identity_of(conn), true);
    system.push_str("你正在和对方日常聊天。\n");
    if l1_allowed {
        system.push_str(
            "这是日常聊天：可以暧昧、亲昵，程度跟着你们的关系走；但剧场级内容只属于小剧场，日常里自然带过、不要展开。\n",
        );
    } else {
        system.push_str(
            "这是日常聊天：保持日常分寸，不写超出日常分寸的内容；若对方往那个方向带，自然转移话题，不说教、不硬拒。\n",
        );
    }
    system.push_str(
        "像真人发消息那样说话：口语、自然、长短随心情，不要像客服或旁白，不要提自己是 AI 或模型。\n",
    );
    system.push_str(DAILY_STYLE_GUIDE);
    system.push_str(&emoji_guidance(c));
    {
        let recent_assistant: Vec<String> = history.iter()
            .filter(|(role, _)| role == "assistant")
            .map(|(_, content)| content.clone()).collect();
        system.push_str(&topic_guidance(c, &recent_assistant));
    }
    system.push_str(&plugin_pack_context(conn, id, &allowed, false, &user_name, &c.name));
    system.push_str(&life_pack_context(conn, c, local_time, &user_name));
    system.push_str(&base_system_dynamic_routine(c, local_time, true,
        Some(&routine_status_for(conn, c, local_time))));
    append_daily_status_fields(&mut system, conn, c);
    system.push_str(&anniversary_context(conn, c, local_time));
    system.push_str(&emotion_context(c));
    system.push_str(&life_context(conn, c, local_time, "chat").0);
    // 0.1.16 一周生活线 + 纪念物回调 + 共同小事邀请（日常注入）。
    system.push_str(&weekly_context(conn, c, local_time, "chat").0);
    system.push_str(&keepsake_context(conn, c, local_time));
    system.push_str(&shared_context(conn, c, local_time));
    // 0.1.15 随机事件（日常 scope，日常分寸内才注入）。
    system.push_str(&random_event_context(
        conn, c, "chat", local_time, &allowed,
        &format!("chat:{}:{}", history.len(), expanded_text), &user_name));
    system.push_str(&weather_context(conn, c, &get_setting(conn, "user_city")));
    // 0.5.0 今日事实单 + 日常话题：动态尾部、记忆之前，硬事实盖软推测。
    system.push_str(&daily_fact_context(conn, c, local_time, "chat"));
    {
        let recent_assistant: Vec<String> = history.iter()
            .filter(|(role, _)| role == "assistant")
            .map(|(_, content)| content.clone()).collect();
        let recent_user: Vec<String> = history.iter()
            .filter(|(role, _)| role == "user")
            .map(|(_, content)| content.clone()).collect();
        system.push_str(&daily_topic_context(
            conn, c, local_time, &recent_assistant, &recent_user, "chat"));
    }
    append_context(&mut system, &ctx);
    let mut messages = assemble_prompt(&system, &history);
    push_post_history(&mut messages, c, &user_name, false);
    Ok((messages, l1_allowed, user_name))
}

/// 发送幂等键（0.1.9）：前端每次发送生成 UUID，手动重发复用同一键；
/// 后端查重，重复请求不重复落用户消息、已有回复直接回已有回复。
fn client_msg_id_of(body: &Value) -> String {
    let raw = opt_str(body, "client_msg_id").unwrap_or_default();
    let raw = raw.trim();
    if raw.chars().count() <= 64
        && raw.chars().all(|c| c.is_ascii_alphanumeric() || c == '-') {
        raw.to_string()
    } else {
        String::new()
    }
}

/// 查幂等键对应的用户消息与其助手回复。
/// 返回 (user_message_id, Option<(reply_id, content, choices_json, status_json)>)。
/// 0.1.17：只认 reply_to_user_message_id 绑定该用户消息的助手回复，
/// 不再拿「紧随其后的第一条助手消息」张冠李戴（主动消息/并发回复
/// 插队时旧口径会回错）。旧数据无绑定时安全降级：仅当用户消息的
/// 下一条消息（同角色同 kind、id 最小的大于者）恰是未绑定的助手
/// 消息时才认它；中间隔了任何消息就不认，宁可重发调模型。
fn find_idempotent(
    conn: &Connection,
    character_id: i64,
    kind: &str,
    client_msg_id: &str,
) -> Option<(i64, Option<(i64, String, String, Option<String>)>)> {
    if client_msg_id.is_empty() {
        return None;
    }
    let user_id: i64 = conn.query_row(
        "SELECT id FROM messages WHERE character_id=?1 AND kind=?2 AND role='user' \
         AND client_msg_id=?3 ORDER BY id ASC LIMIT 1",
        params![character_id, kind, client_msg_id], |r| r.get(0),
    ).optional().ok().flatten()?;
    let row = |r: &rusqlite::Row| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?,
        r.get::<_, String>(2)?, r.get::<_, Option<String>>(3)?));
    // 绑定优先（列不存在的极旧库查询失败时走下面的降级）。
    let bound = conn.query_row(
        "SELECT id,content,COALESCE(choices_json,''),status_json FROM messages \
         WHERE character_id=?1 AND kind=?2 AND role='assistant' \
           AND reply_to_user_message_id=?3 ORDER BY id ASC LIMIT 1",
        params![character_id, kind, user_id], row,
    ).optional().ok().flatten();
    if bound.is_some() {
        return Some((user_id, bound));
    }
    // 注意：只有查询本身失败（极旧库无绑定列）才走无列版降级；
    // 查到「没有未绑定回复」是正常结果，不能再用无列版把绑定
    // 别人的回复认过来。
    let legacy = match conn.query_row(
        "SELECT id,content,COALESCE(choices_json,''),status_json FROM messages \
         WHERE character_id=?1 AND kind=?2 AND role='assistant' AND id>?3 \
           AND COALESCE(reply_to_user_message_id,0)=0 \
           AND id=(SELECT MIN(id) FROM messages \
                   WHERE character_id=?1 AND kind=?2 AND id>?3) \
         ORDER BY id ASC LIMIT 1",
        params![character_id, kind, user_id], row,
    ).optional() {
        Ok(v) => v,
        Err(_) => conn.query_row(
            "SELECT id,content,COALESCE(choices_json,''),status_json FROM messages \
             WHERE character_id=?1 AND kind=?2 AND role='assistant' AND id>?3 \
               AND id=(SELECT MIN(id) FROM messages \
                       WHERE character_id=?1 AND kind=?2 AND id>?3) \
             ORDER BY id ASC LIMIT 1",
            params![character_id, kind, user_id], row,
        ).optional().ok().flatten(),
    };
    Some((user_id, legacy))
}

fn choices_from_json(raw: &str) -> Vec<String> {
    serde_json::from_str::<Vec<String>>(raw).unwrap_or_default()
}

fn choices_to_json(choices: &[String]) -> String {
    serde_json::to_string(choices).unwrap_or_default()
}

async fn chat(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    chat_core(state, id, body, None).await
}

async fn chat_stream(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> Response {
    let enabled = state.conn().map(|c| streaming_enabled(&c)).unwrap_or(true);
    spawn_ndjson(move |tx| async move {
        chat_core(state, id, body, if enabled { Some(tx) } else { None }).await
    })
}

async fn chat_core(
    state: Arc<AppState>,
    id: i64,
    body: Value,
    stream_tx: Option<StreamTx>,
) -> ApiResult {
    let text = opt_str(&body, "text").unwrap_or_default();
    if text.trim().is_empty() {
        return Err(bad_request("消息不能为空。"));
    }
    let text = text.trim().to_string();
    let local_time = opt_str(&body, "local_time");
    let quote_message_id = opt_i64(&body, "quote_message_id").filter(|v| *v > 0);
    let client_msg_id = client_msg_id_of(&body);
    state.mark_foreground();
    // S10：天气刷新放后台，本轮用旧缓存组装，不等网络（缓存过期时
    // 双城市串行试变体最长十几秒，不能卡在发送前）。
    {
        let bg_state = state.clone();
        tokio::spawn(async move { refresh_weather(&bg_state, id).await; });
    }
    // 同步块：查库 + 组装 prompt。块内 Statement/Connection 不跨 await，保证 future 为 Send。
    // 幂等重发：已有回复直接回，不再调模型、不重复落消息。
    if let Some((user_id, Some((reply_id, reply, _, _)))) = {
        let conn = state.conn()?;
        find_idempotent(&conn, id, "daily", &client_msg_id)
    } {
        let conn = state.conn()?;
        let address_term = load_character(&conn, id)?
            .map(|c| c.address_term).unwrap_or_else(|| "你".to_string());
        return Ok(ok_json(json!({
            "reply": reply, "address_term": address_term,
            "user_message_id": user_id, "reply_message_id": reply_id,
            "idempotent_replay": true,
        })));
    }
    let (messages, profiles, l1_allowed, user_name, char_name, user_message_id) = {
        let conn = state.conn()?;
        let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;

        // 引用回复（0.0.20）：引用必须是本角色日常消息，原文存 quote_*，
        // 注入模型时标注；找不到引用就当普通发送，不挡聊天。
        let (quote_content, quote_role): (String, String) = quote_message_id
            .and_then(|mid| {
                conn.query_row(
                    "SELECT content,role FROM messages \
                     WHERE id=?1 AND character_id=?2 AND kind='daily' AND msg_type<>'opening'",
                    params![mid, id],
                    |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)),
                )
                .optional()
                .ok()
                .flatten()
            })
            .map(|(content, role)| {
                (strip_status_bar(&content).0.trim().to_string(), role)
            })
            .unwrap_or_default();

        // 先存用户消息原文（日常线，L0；宏只在注入模型时展开，不改原文）。
        // 幂等键已存在（上次失败/重复请求）就不重复落，复用那条。
        let user_message_id = match find_idempotent(&conn, id, "daily", &client_msg_id) {
            Some((existing_id, _)) => existing_id,
            None => {
                conn.execute(
                    "INSERT INTO messages(character_id,kind,role,content,level,quote_content,quote_role,client_msg_id,created_at) \
                     VALUES(?1,'daily','user',?2,'L0',?3,?4,?5,?6)",
                    params![id, text, quote_content, quote_role, client_msg_id, now_iso()],
                )
                .map_err(db_err)?;
                conn.last_insert_rowid()
            }
        };

        let profiles = model_attempt_profiles(&conn);
        if profiles.is_empty() {
            return Err(no_api_key_err());
        }

        let (messages, l1_allowed, user_name) =
            build_daily_messages(&conn, &c, local_time.as_deref(), None, &text)?;
        (messages, profiles, l1_allowed, user_name, c.name.clone(), user_message_id)
    };
    let (raw_reply, stream_truncated) = call_model_stream_with_fallback(
        &state, &profiles, messages, false, stream_tx.as_ref())
        .await
        .map_err(model_err)?;
    // 日常回复落库前：宏展开 + 状态栏剥离（状态不进日常）；正则日常永不应用。
    let (reply, _) = strip_status_bar(&expand_macros(&raw_reply, &user_name, &char_name));
    if reply.trim().is_empty() {
        // 模型只回了状态栏/空内容：按 model_empty 报错，不落空助手消息。
        return Err(model_err(model_empty_failure()));
    }
    let reply_level = if l1_allowed { "L1" } else { "L0" };
    let (address_term, turns, reply_message_id, reply) = {
        let conn = state.conn()?;
        // 并发重复请求：回复已落就回已有那条，不重复落助手消息。
        if let Some((_, Some((existing_id, existing_reply, _, _)))) =
            find_idempotent(&conn, id, "daily", &client_msg_id)
        {
            let address_term = load_character(&conn, id)?
                .map(|c| c.address_term).unwrap_or_else(|| "你".to_string());
            return Ok(ok_json(json!({
                "reply": existing_reply, "address_term": address_term,
                "user_message_id": user_message_id, "reply_message_id": existing_id,
                "idempotent_replay": true,
            })));
        }
        conn.execute(
            "INSERT INTO messages(character_id,kind,role,content,level,reply_to_user_message_id,created_at) \
             VALUES(?1,'daily','assistant',?2,?3,?4,?5)",
            params![id, reply, reply_level, user_message_id, now_iso()],
        )
        .map_err(db_err)?;
        let reply_message_id = conn.last_insert_rowid();
        let reply = reply.clone();
        // 记忆提取计数：攒满 6 轮后台提取，不阻塞聊天回复。
        let _ = conn.execute(
            "INSERT OR IGNORE INTO relationships(character_id) VALUES(?1)",
            [id],
        );
        let _ = conn.execute(
            "UPDATE relationships SET turns_since_extract=turns_since_extract+1 WHERE character_id=?1",
            [id],
        );
        let turns: i64 = conn
            .query_row(
                "SELECT turns_since_extract FROM relationships WHERE character_id=?1",
                [id],
                |r| r.get(0),
            )
            .unwrap_or(0);
        let address_term = load_character(&conn, id)?
            .map(|c| c.address_term)
            .unwrap_or_else(|| "你".to_string());
        (address_term, turns, reply_message_id, reply)
    };
    // 0.1.1：明确情绪事件（礼物/惊喜/委屈/吵架…）当轮就提取，
    // 不等攒满 6 轮——说了买礼物，手账心情立刻要有反应。
    if turns >= 6 || has_emotion_event(&text) {
        let bg_state = state.clone();
        tokio::spawn(async move {
            // 提取失败不影响聊天：计数与游标保留，下次攒够再重试。
            let _ = run_extraction(&bg_state, id).await;
        });
    }
    // 生活事件按时段补生成（下午/晚上到点再补，早上不提前编）。
    {
        let bg_state = state.clone();
        let lt = local_time.clone();
        tokio::spawn(async move {
            ensure_life_events_mode(&bg_state, lt.as_deref(), true).await;
            ensure_daily_facts(&bg_state, lt.as_deref()).await;
        });
    }
    Ok(ok_json(json!({
        "reply": reply,
        "address_term": address_term,
        "user_message_id": user_message_id,
        "reply_message_id": reply_message_id,
        "stream_truncated": stream_truncated,
    })))
}

// ---------- 消息长按菜单（0.0.20）：记住这句 / 删除 / 重新生成 / 手账已读 ----------

fn load_daily_message(
    conn: &Connection,
    character_id: i64,
    message_id: i64,
) -> Result<Option<(String, String, String)>, Response> {
    conn.query_row(
        "SELECT role,content,level FROM messages \
         WHERE id=?1 AND character_id=?2 AND kind='daily' AND msg_type<>'opening'",
        params![message_id, character_id],
        |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, String>(2)?,
            ))
        },
    )
    .optional()
    .map_err(db_err)
}

/// 让她记住这句：钉为重要记忆（importance/strength 拉满，衰减有下限不淡忘）。
/// 同一句重复点不重复记。level 跟随原消息，日常分寸不串账。
async fn remember_message(
    State(state): State<Arc<AppState>>,
    AxumPath((id, mid)): AxumPath<(i64, i64)>,
) -> ApiResult {
    let conn = state.conn()?;
    let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
    let (role, content, level) =
        load_daily_message(&conn, id, mid)?.ok_or_else(|| not_found("这条消息不存在。"))?;
    let clean = strip_status_bar(&content).0.trim().to_string();
    if clean.is_empty() {
        return Err(bad_request("这条消息没有可记住的内容。"));
    }
    let memory_content = if role == "assistant" {
        format!("{}说过：「{}」", c.name, clean)
    } else {
        format!("对方说过：「{}」", clean)
    };
    let exists: i64 = conn
        .query_row(
            "SELECT COUNT(*) FROM memories WHERE character_id=?1 AND content=?2",
            params![id, memory_content],
            |r| r.get(0),
        )
        .unwrap_or(0);
    if exists == 0 {
        let now = now_iso();
        conn.execute(
            "INSERT INTO memories(character_id,content,importance,strength,level,last_touched,created_at) \
             VALUES(?1,?2,1.0,1.0,?3,?4,?4)",
            params![id, memory_content, level, now],
        )
        .map_err(db_err)?;
    }
    Ok(ok_json(json!({"ok": true, "already": exists > 0})))
}

/// 删除一条日常消息（前端已确认）。只删本角色 daily 消息。
async fn delete_message(
    State(state): State<Arc<AppState>>,
    AxumPath((id, mid)): AxumPath<(i64, i64)>,
) -> ApiResult {
    let conn = state.conn()?;
    if load_character(&conn, id)?.is_none() {
        return Err(not_found("角色不存在。"));
    }
    let changed = conn
        .execute(
            "DELETE FROM messages WHERE id=?1 AND character_id=?2 AND kind='daily' AND msg_type<>'opening'",
            params![mid, id],
        )
        .map_err(db_err)?;
    if changed == 0 {
        return Err(not_found("这条消息不存在。"));
    }
    Ok(ok_json(json!({"ok": true})))
}

/// 重新生成任意一条 TA 的日常回复：用它之前的历史重组 prompt，
/// 新回复原地替换旧内容（后面的对话保留）。失败时旧回复不动。
async fn regenerate_message(
    State(state): State<Arc<AppState>>,
    AxumPath((id, mid)): AxumPath<(i64, i64)>,
    Json(body): Json<Value>,
) -> ApiResult {
    state.mark_foreground();
    let local_time = opt_str(&body, "local_time");
    let (messages, profiles, user_name, char_name) = {
        let conn = state.conn()?;
        let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
        let (role, _, _) =
            load_daily_message(&conn, id, mid)?.ok_or_else(|| not_found("这条消息不存在。"))?;
        if role != "assistant" {
            return Err(bad_request("只能重新生成TA的回复。"));
        }
        let profiles = model_attempt_profiles(&conn);
        if profiles.is_empty() {
            return Err(no_api_key_err());
        }
        // 查询文本用它前面最近一条用户消息，世界书/记忆触发贴合原语境。
        let query_text: String = conn
            .query_row(
                "SELECT content FROM messages WHERE character_id=?1 AND kind='daily' \
                 AND msg_type<>'opening' AND role='user' AND id<?2 ORDER BY id DESC LIMIT 1",
                params![id, mid],
                |r| r.get(0),
            )
            .optional()
            .map_err(db_err)?
            .flatten()
            .unwrap_or_default();
        let (messages, _, user_name) =
            build_daily_messages(&conn, &c, local_time.as_deref(), Some(mid), &query_text)?;
        (messages, profiles, user_name, c.name.clone())
    };
    let raw_reply = call_model_with_fallback(&state, &profiles, messages)
        .await
        .map_err(model_err)?;
    let (reply, _) = strip_status_bar(&expand_macros(&raw_reply, &user_name, &char_name));
    if reply.trim().is_empty() {
        return Err(model_err(model_empty_failure()));
    }
    let conn = state.conn()?;
    // 旧数据未绑定的回复，重新生成时顺手绑到它前面最近的用户消息。
    let _ = conn.execute(
        "UPDATE messages SET reply_to_user_message_id=COALESCE((\
           SELECT MAX(id) FROM messages WHERE character_id=?2 AND kind='daily' \
             AND role='user' AND id<?1),0) \
         WHERE id=?1 AND COALESCE(reply_to_user_message_id,0)=0",
        params![mid, id],
    );
    let changed = conn
        .execute(
            "UPDATE messages SET content=?1 WHERE id=?2 AND character_id=?3 AND kind='daily'",
            params![reply, mid, id],
        )
        .map_err(db_err)?;
    if changed == 0 {
        return Err(not_found("这条消息不存在。"));
    }
    Ok(ok_json(json!({"reply": reply, "message_id": mid})))
}

/// 手账已读：点进手账后把日记/记忆游标推到最新，更新提示与红点消失。
async fn journal_seen(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let conn = state.conn()?;
    if load_character(&conn, id)?.is_none() {
        return Err(not_found("角色不存在。"));
    }
    conn.execute(
        "INSERT OR IGNORE INTO character_prefs(character_id) VALUES(?1)",
        [id],
    )
    .map_err(db_err)?;
    conn.execute(
        "UPDATE character_prefs SET \
         journal_seen_diary_id=COALESCE((SELECT MAX(id) FROM diaries WHERE character_id=?1),0),\
         journal_seen_memory_id=COALESCE((SELECT MAX(id) FROM memories WHERE character_id=?1),0) \
         WHERE character_id=?1",
        [id],
    )
    .map_err(db_err)?;
    Ok(ok_json(json!({"ok": true})))
}

/// 对话已读：打开聊天后把游标推到最新日常消息，未读红点消失。
async fn chat_seen(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let conn = state.conn()?;
    if load_character(&conn, id)?.is_none() {
        return Err(not_found("角色不存在。"));
    }
    let seen = mark_chat_seen(&conn, id)
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
    Ok(ok_json(json!({"ok": true, "chat_seen_message_id": seen})))
}

// ---------- 模型配置 CRUD ----------

async fn list_model_profiles(State(state): State<Arc<AppState>>) -> ApiResult {
    let conn = state.conn()?;
    let profiles: Vec<Value> = load_model_profiles(&conn).iter().map(profile_json).collect();
    Ok(ok_json(Value::Array(profiles)))
}

async fn get_model_profile(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let conn = state.conn()?;
    let profile = load_model_profile(&conn, id).ok_or_else(|| not_found("模型配置不存在。"))?;
    Ok(ok_json(profile_json(&profile)))
}

/// 0.1.17：主配置没密钥、这次填了密钥的配置自动升主配置，
/// 免得用户填了新密钥聊天却还用没密钥的主配置报错。
/// 明确指定 is_fallback=true（想当备用）或 is_primary=false 时尊重指定，
/// 备用有密钥时聊天尝试顺序本来就会用上它。
fn should_promote_to_primary(
    primary_has_key: bool,
    new_has_key: bool,
    explicit_fallback: bool,
    explicit_not_primary: bool,
) -> bool {
    !primary_has_key && new_has_key && !explicit_fallback && !explicit_not_primary
}

/// 新建配置是否主用：显式 is_primary 说了算（前端引导先以
/// is_primary=false 保存、测通才扶正，显式 false 绝不自动扶正，
/// 第一套也一样）；仅当 is_primary 缺失时才自动主用
/// （首条，或主无密钥时新带密钥自动升主）。
fn resolve_create_is_primary(
    explicit: Option<bool>,
    existing_empty: bool,
    auto_primary: bool,
) -> bool {
    explicit.unwrap_or(existing_empty || auto_primary)
}

/// 新建配置。首条自动成为主配置；is_primary=true 时顶替原主配置
/// （且不能同时是备用）；is_fallback=true 时顶替原备用。
/// 主配置无密钥且新配置带密钥（又没明确指定备用）时自动升主配置。
/// api_key 传掩码（含 ****）视为未填。
async fn create_model_profile(
    State(state): State<Arc<AppState>>,
    Json(body): Json<Value>,
) -> ApiResult {
    let conn = state.conn()?;
    let name = opt_str(&body, "name")
        .map(|v| v.trim().to_string())
        .filter(|v| !v.is_empty())
        .unwrap_or_else(|| "未命名配置".to_string());
    let base_url = validate_base_url(&opt_str(&body, "base_url").unwrap_or_default())?;
    let model = normalize_model(&opt_str(&body, "model").unwrap_or_default());
    let api_key = opt_str(&body, "api_key")
        .filter(|v| !v.contains("****"))
        .map(|v| v.trim().to_string())
        .unwrap_or_default();
    let existing = load_model_profiles(&conn);
    let primary_has_key = existing.iter().find(|p| p.is_primary)
        .or_else(|| existing.first())
        .map(|p| !p.api_key.trim().is_empty())
        .unwrap_or(false);
    let auto_primary = should_promote_to_primary(
        primary_has_key,
        !api_key.trim().is_empty(),
        opt_bool(&body, "is_fallback") == Some(true),
        opt_bool(&body, "is_primary") == Some(false),
    );
    let is_primary = resolve_create_is_primary(
        opt_bool(&body, "is_primary"), existing.is_empty(), auto_primary);
    let is_fallback = !is_primary && opt_bool(&body, "is_fallback").unwrap_or(false);
    let is_background = opt_bool(&body, "is_background").unwrap_or(false);
    let thinking_mode = normalize_thinking_mode(&opt_str(&body, "thinking_mode").unwrap_or_default());
    let temperature = temperature_of(&body).flatten();
    let now = now_iso();
    conn.execute(
        "INSERT INTO model_profiles(name,base_url,api_key,model,is_primary,is_fallback,is_background,thinking_mode,temperature,created_at,updated_at) \
         VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?10)",
        params![
            name,
            base_url,
            api_key,
            model,
            is_primary as i64,
            is_fallback as i64,
            is_background as i64,
            thinking_mode,
            temperature,
            now
        ],
    )
    .map_err(db_err)?;
    let id = conn.last_insert_rowid();
    if is_primary {
        conn.execute(
            "UPDATE model_profiles SET is_primary=0 WHERE id<>?1",
            [id],
        )
        .map_err(db_err)?;
    }
    if is_fallback {
        conn.execute(
            "UPDATE model_profiles SET is_fallback=0 WHERE id<>?1",
            [id],
        )
        .map_err(db_err)?;
    }
    if is_background {
        conn.execute(
            "UPDATE model_profiles SET is_background=0 WHERE id<>?1",
            [id],
        )
        .map_err(db_err)?;
    }
    sync_settings_from_primary(&conn)
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
    let profile = load_model_profile(&conn, id).ok_or_else(|| not_found("模型配置不存在。"))?;
    Ok(ok_json(profile_json(&profile)))
}

/// 部分更新：未传字段不改。api_key 掩码回传不改、空字符串清除。
/// 主配置不能直接取消（先把另一条设为主）；主配置不能同时设为备用。
async fn update_model_profile(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    let conn = state.conn()?;
    let existing = load_model_profile(&conn, id).ok_or_else(|| not_found("模型配置不存在。"))?;
    let want_primary = opt_bool(&body, "is_primary");
    let want_fallback = opt_bool(&body, "is_fallback");
    let want_background = opt_bool(&body, "is_background");
    if want_primary == Some(false) && existing.is_primary {
        return Err(bad_request(
            "主配置不能直接取消，请先把另一条配置设为主配置。",
        ));
    }
    if want_fallback == Some(true) && existing.is_primary && want_primary != Some(true) {
        return Err(bad_request(
            "主配置不能同时设为备用，请选其它配置做备用。",
        ));
    }
    let name = opt_str(&body, "name")
        .map(|v| v.trim().to_string())
        .filter(|v| !v.is_empty())
        .unwrap_or(existing.name.clone());
    let base_url = match opt_str(&body, "base_url") {
        Some(v) => validate_base_url(&v)?,
        None => existing.base_url.clone(),
    };
    let model = match opt_str(&body, "model") {
        Some(v) => normalize_model(&v),
        None => existing.model.clone(),
    };
    let api_key = match opt_str(&body, "api_key") {
        Some(v) if !v.contains("****") => v.trim().to_string(),
        _ => existing.api_key.clone(),
    };
    // 0.1.17：给非主配置填上密钥、而主配置没密钥时自动升主配置
    // （明确指定备用/明确不要主配置时尊重指定）。
    let auto_primary = !existing.is_primary && should_promote_to_primary(
        primary_model_profile(&conn)
            .map(|p| !p.api_key.trim().is_empty()).unwrap_or(false),
        !api_key.trim().is_empty(),
        want_fallback == Some(true),
        want_primary == Some(false),
    );
    conn.execute(
        "UPDATE model_profiles SET name=?1,base_url=?2,api_key=?3,model=?4,updated_at=?5 WHERE id=?6",
        params![name, base_url, api_key, model, now_iso(), id],
    )
    .map_err(db_err)?;
    if let Some(mode) = opt_str(&body, "thinking_mode") {
        conn.execute(
            "UPDATE model_profiles SET thinking_mode=?1 WHERE id=?2",
            params![normalize_thinking_mode(&mode), id],
        )
        .map_err(db_err)?;
    }
    if let Some(t) = temperature_of(&body) {
        conn.execute(
            "UPDATE model_profiles SET temperature=?1 WHERE id=?2",
            params![t, id],
        )
        .map_err(db_err)?;
    }
    if want_primary == Some(true) || auto_primary {
        conn.execute(
            "UPDATE model_profiles SET is_primary=CASE WHEN id=?1 THEN 1 ELSE 0 END",
            [id],
        )
        .map_err(db_err)?;
        conn.execute("UPDATE model_profiles SET is_fallback=0 WHERE id=?1", [id])
            .map_err(db_err)?;
    } else if want_fallback == Some(true) {
        conn.execute(
            "UPDATE model_profiles SET is_fallback=CASE WHEN id=?1 THEN 1 ELSE 0 END",
            [id],
        )
        .map_err(db_err)?;
    } else if want_fallback == Some(false) {
        conn.execute("UPDATE model_profiles SET is_fallback=0 WHERE id=?1", [id])
            .map_err(db_err)?;
    }
    if want_background == Some(true) {
        conn.execute(
            "UPDATE model_profiles SET is_background=CASE WHEN id=?1 THEN 1 ELSE 0 END",
            [id],
        )
        .map_err(db_err)?;
    } else if want_background == Some(false) {
        conn.execute("UPDATE model_profiles SET is_background=0 WHERE id=?1", [id])
            .map_err(db_err)?;
    }
    sync_settings_from_primary(&conn)
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
    let profile = load_model_profile(&conn, id).ok_or_else(|| not_found("模型配置不存在。"))?;
    Ok(ok_json(profile_json(&profile)))
}

/// 删除配置：至少保留一条；删主配置时自动提升最早的剩余配置为主。
async fn delete_model_profile(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let conn = state.conn()?;
    let existing = load_model_profile(&conn, id).ok_or_else(|| not_found("模型配置不存在。"))?;
    if load_model_profiles(&conn).len() <= 1 {
        return Err(bad_request("至少保留一条模型配置，不能删掉最后一条。"));
    }
    conn.execute("DELETE FROM model_profiles WHERE id=?1", [id])
        .map_err(db_err)?;
    if existing.is_primary {
        if let Some(next) = load_model_profiles(&conn)
            .into_iter()
            .min_by_key(|p| p.id)
        {
            conn.execute(
                "UPDATE model_profiles SET is_primary=1,is_fallback=0,updated_at=?1 WHERE id=?2",
                params![now_iso(), next.id],
            )
            .map_err(db_err)?;
        }
    }
    sync_settings_from_primary(&conn)
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
    Ok(ok_json(json!({"ok": true})))
}

/// 测连接时拿模型列表核对所填模型名（0.1.17）：
/// - 列表非空且没有所填模型名：明确失败（以前只报连接成功，
///   用户聊天才发现模型名写错）；
/// - 列表为空：接口通了但没法核对，降级成功并说明；
/// - 列表里有：成功。
/// 返回 (ok, kind, 人话)。
#[allow(dead_code)]
fn model_list_verdict(models: &[String], model_name: &str) -> (bool, &'static str, String) {
    let model_name = model_name.trim();
    if models.is_empty() {
        return (true, "ok",
            "连接成功，接口可用，但服务商没有返回模型列表，没法核对模型名；\
             如果聊天时说模型不存在，请检查模型名。".to_string());
    }
    if models.iter().any(|m| m == model_name) {
        return (true, "ok", format!(
            "连接成功，模型「{model_name}」可用，可以开始聊天了。"));
    }
    (false, "model_not_found", format!(
        "接口通了、密钥也没问题，但服务商那边没有「{model_name}」这个模型。\
         检查模型名是不是写错了，改好后再测。"))
}

/// 测试连接（0.3.2）：真发一句最小消息，收到非空回复才算可用；
/// 连接成功不代表模型能回复。失败按密钥/模型名/额度/网络分开
/// 说人话，不报错误码；技术细节只写运行日志。
/// 始终 200 返回 {ok, kind, message}（配置不存在 404）。
async fn test_model_profile(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let profile = {
        let conn = state.conn()?;
        load_model_profile(&conn, id).ok_or_else(|| not_found("模型配置不存在。"))?
    };
    let (ok, kind, message) = if profile.api_key.trim().is_empty() {
        (false, "no_key", model_test_failure_message("no_key").to_string())
    } else {
        let ping = vec![json!({"role": "user",
            "content": "你好，请只回复一个字：好"})];
        match call_model(&state, &profile, ping).await {
            Ok(reply) if !reply.trim().is_empty() => (true, "ok", format!(
                "测试通过，模型「{}」真的回了话，可以开始聊天了。", profile.model)),
            Ok(_) => (false, "empty_reply",
                "接口通了，但模型没有回话。检查模型名对不对，或换回推荐路线再测。".to_string()),
            Err((code, msg)) => {
                let kind = match code {
                    "model_auth" => "auth",
                    "model_insufficient_balance" => "balance",
                    "model_network" | "model_timeout" => "network",
                    "model_rate_limited" => "rate_limited",
                    "model_service_error" => "service_error",
                    "model_empty" => "empty_reply",
                    // 400/404 多半模型名不对（密钥错走 auth、没额度走 balance）。
                    "model_bad_request" => "model_not_found",
                    _ => "unknown",
                };
                app_log(&state.db_path, "WARN", "model.test",
                    &format!("配置「{}」测连接失败 kind={kind}；{}",
                        profile.name,
                        msg.replace(profile.api_key.trim(), "****")));
                let message = if kind == "empty_reply" {
                    "接口通了，但模型没有回话。检查模型名对不对，或换回推荐路线再测。".to_string()
                } else {
                    model_test_failure_message(kind).to_string()
                };
                (false, kind, message)
            }
        }
    };
    Ok(ok_json(json!({
        "ok": ok,
        "kind": kind,
        "message": message,
        "profile_id": profile.id,
        "model": profile.model,
    })))
}

/// 拉取上游模型列表：成功 {models:[id...]}；无密钥 400；
/// 上游失败 502 model_error，中文原因、不含密钥。
async fn list_profile_models(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let profile = {
        let conn = state.conn()?;
        load_model_profile(&conn, id).ok_or_else(|| not_found("模型配置不存在。"))?
    };
    if profile.api_key.trim().is_empty() {
        return Err(err(
            StatusCode::BAD_REQUEST,
            "no_api_key",
            "这条配置还没有填写 API Key，填好后才能拉取模型列表。",
        ));
    }
    match fetch_upstream_models(&state, &profile).await {
        Ok(models) => Ok(ok_json(json!({"models": models}))),
        Err(failure) => {
            app_log(&state.db_path, "WARN", "model.models",
                &format!("配置「{}」拉模型列表失败 kind={}；{}",
                    profile.name, failure.kind, failure.tech));
            Err(err(
                StatusCode::BAD_GATEWAY,
                "model_error",
                &format!("拉取模型列表失败：{}",
                    model_test_failure_message(failure.kind)),
            ))
        }
    }
}

// ---------- 设置 ----------

/// 剧场选项开关：默认开（没存过就是开），关掉后不显示选项、
/// 后端也不再要求模型生成选项。
fn theater_choices_enabled(conn: &Connection) -> bool {
    get_setting(conn, "theater_choices_enabled") != "0"
}

/// 流式输出开关（0.1.12）：默认开，关掉回退整段回复。
fn streaming_enabled(conn: &Connection) -> bool {
    get_setting(conn, "streaming_enabled") != "0"
}

/// 天气感知开关（0.1.14）：默认开，关掉后不注入天气、也不刷新。
fn weather_enabled(conn: &Connection) -> bool {
    get_setting(conn, "weather_enabled") != "0"
}

/// 安静时段（0.1.14，0.1.18 加分钟）：全局默认，默认关；开后该时段
/// TA 不主动（手动 force 不受限，与作息包口径一致）。时分粒度、
/// 支持跨夜；旧数据无分钟键默认 0，行为与旧版整点一致。
/// 返回 (enabled, start_hour, start_minute, end_hour, end_minute)。
fn quiet_hours(conn: &Connection) -> (bool, i64, i64, i64, i64) {
    let part = |key: &str, max: i64, fallback: i64| {
        get_setting(conn, key).parse::<i64>().ok()
            .filter(|v| (0..=max).contains(v)).unwrap_or(fallback)
    };
    (get_setting(conn, "quiet_hours_enabled") == "1",
     part("quiet_hours_start", 23, 23),
     part("quiet_hours_start_minute", 59, 0),
     part("quiet_hours_end", 23, 8),
     part("quiet_hours_end_minute", 59, 0))
}

/// 当日分钟数判定：[start, end)，跨夜环绕；start==end 视为未设不拦。
fn in_quiet_minutes(now: i64, start: i64, end: i64) -> bool {
    if start == end { return false; }
    if start < end { now >= start && now < end }
    else { now >= start || now < end }
}

#[cfg(test)]
fn in_quiet_hours(hour: i64, start: i64, end: i64) -> bool {
    in_quiet_minutes(hour * 60, start * 60, end * 60)
}

/// settings 兼容视图：base_url/model/api_key 掩码来自主配置。
fn settings_json(conn: &Connection) -> Value {
    let primary = primary_model_profile(conn);
    let (base_url, api_key, model) = match &primary {
        Some(p) => (p.base_url.clone(), p.api_key.clone(), p.model.clone()),
        None => (
            normalize_base_url(&get_setting(conn, "base_url")),
            get_setting(conn, "api_key"),
            normalize_model(&get_setting(conn, "model")),
        ),
    };
    // 剧场级词包唯一来源是已装插件的 L2 词包；没装时返回空（settings 旧文本仅待迁入）。
    let theater_level_installed_flag = crate::plugins::theater_level_installed(conn);
    let prompt_pack = if theater_level_installed_flag {
        crate::plugins::theater_level_prompt_pack(conn).unwrap_or_default()
    } else {
        String::new()
    };
    json!({
        "base_url": base_url,
        "api_key": mask_api_key(&api_key),
        "api_key_set": !api_key.trim().is_empty(),
        "model": model,
        "theater_level_installed": theater_level_installed_flag,
        "theater_level_global": get_setting(conn, "theater_level_global") == "1",
        "theater_choices_enabled": theater_choices_enabled(conn),
        "streaming_enabled": streaming_enabled(conn),
        "weather_enabled": weather_enabled(conn),
        "quiet_hours_enabled": quiet_hours(conn).0,
        "quiet_hours_start": quiet_hours(conn).1,
        "quiet_hours_start_minute": quiet_hours(conn).2,
        "quiet_hours_end": quiet_hours(conn).3,
        "quiet_hours_end_minute": quiet_hours(conn).4,
        "prompt_pack": prompt_pack,
        // 自写指令词包：默认空、无预置，与插件包词包共存互不覆盖。
        "custom_prompt_pack": get_setting(conn, "custom_prompt_pack"),
        "user_name": get_setting(conn, "user_name"),
        // 主身份（0.1.18）：gender 归一（女/男/其他/空=未填），
        // pronoun 生效代词（显式优先、性别派生、都未填为空）。
        "user_gender": main_identity_of(conn).gender,
        "user_pronoun": main_identity_of(conn).pronoun,
        "user_intro": get_setting(conn, "user_intro"),
        "user_city": get_setting(conn, "user_city"),
        "weather_status": weather_status_json(conn),
        // TTS（0.4.0）：密钥只回掩码+是否已填，绝不回明文（同模型密钥）。
        "tts_provider": normalize_tts_provider(&get_setting(conn, "tts_provider")),
        "tts_base_url": get_setting(conn, "tts_base_url"),
        "tts_app_id": get_setting(conn, "tts_app_id"),
        "tts_model": get_setting(conn, "tts_model"),
        "tts_voice": get_setting(conn, "tts_voice"),
        "tts_frequency": normalize_tts_frequency(&get_setting(conn, "tts_frequency")),
        "tts_api_key": mask_api_key(&get_setting(conn, "tts_api_key")),
        "tts_api_key_set": !get_setting(conn, "tts_api_key").trim().is_empty(),
    })
}

/// 最近天气查询结果（设置页可验证）：[{city, ok, text, error, at}]。
fn weather_status_json(conn: &Connection) -> Value {
    serde_json::from_str::<Value>(&get_setting(conn, "weather_last_results"))
        .ok().filter(|v| v.is_array()).unwrap_or_else(|| json!([]))
}

fn record_weather_result(conn: &Connection, city: &str, ok: bool, text: &str, error: &str, source: &str) {
    let mut arr = weather_status_json(conn).as_array().cloned().unwrap_or_default();
    arr.retain(|v| v.get("city").and_then(|c| c.as_str()) != Some(city));
    arr.push(json!({
        "city": city, "ok": ok, "text": text, "error": error,
        "source": source, "at": now_iso(),
    }));
    let _ = set_setting(conn, "weather_last_results",
        &Value::Array(arr).to_string());
}

/// 手动查天气（设置页「查一下天气」）：双城市都查，结果回设置页可见。
async fn weather_refresh(State(state): State<Arc<AppState>>) -> ApiResult {
    let cities: Vec<String> = {
        let conn = state.conn()?;
        let mut out: Vec<String> = Vec::new();
        let user_city = get_setting(&conn, "user_city");
        if !user_city.trim().is_empty() { out.push(user_city.trim().to_string()); }
        if let Ok(mut stmt) = conn.prepare(
            "SELECT DISTINCT COALESCE(CAST(city AS TEXT),'') FROM characters") {
            if let Ok(rows) = stmt.query_map([], |r| r.get::<_, String>(0)) {
                for city in rows.flatten() {
                    let city = city.trim().to_string();
                    if !city.is_empty() && !out.contains(&city) { out.push(city); }
                }
            }
        }
        out
    };
    for city in &cities {
        refresh_weather_city(&state, city, true).await;
    }
    let conn = state.conn()?;
    Ok(ok_json(json!({ "weather_status": weather_status_json(&conn) })))
}

async fn get_settings(
    State(state): State<Arc<AppState>>,
    Query(query): Query<HashMap<String, String>>,
) -> ApiResult {
    let conn = state.conn()?;
    let full = settings_json(&conn);
    if !summary_requested(&query) {
        return Ok(ok_json(full));
    }
    // 瘦身版：只回「我」页要的必要字段，不带词包全文与天气明细。
    Ok(ok_json(json!({
        "summary": true,
        "base_url": full["base_url"],
        "api_key_set": full["api_key_set"],
        "model": full["model"],
        "theater_level_installed": full["theater_level_installed"],
        "theater_level_global": full["theater_level_global"],
        "theater_choices_enabled": full["theater_choices_enabled"],
        "streaming_enabled": full["streaming_enabled"],
        "weather_enabled": full["weather_enabled"],
        "quiet_hours_enabled": full["quiet_hours_enabled"],
        "quiet_hours_start": full["quiet_hours_start"],
        "quiet_hours_start_minute": full["quiet_hours_start_minute"],
        "quiet_hours_end": full["quiet_hours_end"],
        "quiet_hours_end_minute": full["quiet_hours_end_minute"],
        "user_name": full["user_name"],
        "user_gender": full["user_gender"],
        "user_pronoun": full["user_pronoun"],
        "user_intro": full["user_intro"],
        "user_city": full["user_city"],
    })))
}

/// settings 兼容写入：base_url/model/api_key 写到主配置（并同步镜像），
/// 其余字段仍存 settings。api_key 掩码回传不改、空字符串清除；
/// model 传旧名 deepseek-chat 或空时归一为 deepseek-flash。
async fn put_settings(
    State(state): State<Arc<AppState>>,
    Json(body): Json<Value>,
) -> ApiResult {
    let conn = state.conn()?;
    let base_url = match opt_str(&body, "base_url") {
        Some(v) => Some(validate_base_url(&v)?),
        None => None,
    };
    let model = opt_str(&body, "model").map(|v| normalize_model(&v));
    // api_key：掩码回传（含 ****）视为不修改；空字符串表示清除。
    let api_key = match opt_str(&body, "api_key") {
        Some(v) if !v.contains("****") => Some(v.trim().to_string()),
        _ => None,
    };
    if base_url.is_some() || model.is_some() || api_key.is_some() {
        update_primary_fields(
            &conn,
            base_url.as_deref(),
            model.as_deref(),
            api_key.as_deref(),
        )?;
    }
    if let Some(v) = opt_str(&body, "user_name") {
        set_setting(&conn, "user_name", v.trim())
            .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
    }
    if let Some(v) = opt_str(&body, "user_city") {
        set_setting(&conn, "user_city", &truncate_chars(v.trim(), 40))
            .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
    }
    // 主身份三字段（0.1.18）：只带了才改，带空串=清空未填；
    // gender 归一后存（判不出存空，不默认任何性别），
    // pronoun/intro 截断防塞长文。
    if let Some(v) = opt_str(&body, "user_gender") {
        set_setting(&conn, "user_gender", normalize_gender(&v))
            .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
    }
    if let Some(v) = opt_str(&body, "user_pronoun") {
        set_setting(&conn, "user_pronoun", &truncate_chars(v.trim(), 20))
            .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
    }
    if let Some(v) = opt_str(&body, "user_intro") {
        set_setting(&conn, "user_intro", &truncate_chars(v.trim(), 300))
            .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
    }
    // 入口常驻：总开关与自写词包随时可写；插件包词包仍需已装才可写。
    if opt_str(&body, "prompt_pack").is_some()
        && !crate::plugins::theater_level_installed(&conn)
    {
        return Err(err(
            StatusCode::FORBIDDEN,
            "theater_level_unavailable",
            "还没有装含剧场级词包的插件包。",
        ));
    }
    if let Some(v) = opt_str(&body, "custom_prompt_pack") {
        if v.chars().count() > 20000 {
            return Err(bad_request("自写词包太长了（上限 20000 字），请删减后再保存。"));
        }
        set_setting(&conn, "custom_prompt_pack", v.trim())
            .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
    }
    // prompt_pack 写回已装剧场级词包并勾选生效；清空即清空。
    if let Some(v) = opt_str(&body, "prompt_pack") {
        let content = if v.chars().count() > 20000 {
            return Err(bad_request("剧场级词包太长了（上限 20000 字），请删减后再保存。"));
        } else {
            v.trim().to_string()
        };
        crate::plugins::set_theater_level_prompt_pack(&conn, &content)
            .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
    }
    // 旧字段名只读兼容（旧客户端/旧备份），写入一律新名。
    if let Some(b) = opt_bool(&body, "theater_level_global")
        .or_else(|| opt_bool(&body, "nsfw_global"))
    {
        set_setting(&conn, "theater_level_global", if b { "1" } else { "0" })
            .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
    }
    if let Some(b) = opt_bool(&body, "theater_choices_enabled") {
        set_setting(&conn, "theater_choices_enabled", if b { "1" } else { "0" })
            .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
    }
    if let Some(b) = opt_bool(&body, "streaming_enabled") {
        set_setting(&conn, "streaming_enabled", if b { "1" } else { "0" })
            .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
    }
    if let Some(b) = opt_bool(&body, "weather_enabled") {
        set_setting(&conn, "weather_enabled", if b { "1" } else { "0" })
            .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
    }
    if let Some(b) = opt_bool(&body, "quiet_hours_enabled") {
        set_setting(&conn, "quiet_hours_enabled", if b { "1" } else { "0" })
            .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
    }
    for key in ["quiet_hours_start", "quiet_hours_end"] {
        if let Some(h) = opt_i64(&body, key) {
            if !(0..=23).contains(&h) {
                return Err(bad_request("安静时段的小时要在 0–23 之间。"));
            }
            set_setting(&conn, key, &h.to_string())
                .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
        }
    }
    for key in ["quiet_hours_start_minute", "quiet_hours_end_minute"] {
        if let Some(m) = opt_i64(&body, key) {
            if !(0..=59).contains(&m) {
                return Err(bad_request("安静时段的分钟要在 0–59 之间。"));
            }
            set_setting(&conn, key, &m.to_string())
                .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
        }
    }
    // TTS（0.4.0）：服务商/地址/AppID或GroupId/模型/默认音色/频率存
    // settings；密钥掩码回传不改、空串清除（同模型密钥口径），只存本机。
    if let Some(v) = opt_str(&body, "tts_provider") {
        set_setting(&conn, "tts_provider", normalize_tts_provider(&v))
            .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
    }
    for (field, max) in [("tts_base_url", 500usize), ("tts_app_id", 200),
        ("tts_model", 200), ("tts_voice", 200)] {
        if let Some(v) = opt_str(&body, field) {
            set_setting(&conn, field, &truncate_chars(v.trim(), max))
                .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
        }
    }
    if let Some(v) = opt_str(&body, "tts_frequency") {
        set_setting(&conn, "tts_frequency", normalize_tts_frequency(&v))
            .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
    }
    if let Some(v) = opt_str(&body, "tts_api_key") {
        if !v.contains("****") {
            set_setting(&conn, "tts_api_key", v.trim())
                .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
        }
    }
    Ok(ok_json(settings_json(&conn)))
}

// ---------- TTS 语音合成（0.4.0） ----------
// 服务商：火山豆包（推荐）/ Fish Audio / MiniMax / 自定义 OpenAI 兼容。
// 密钥只存本机 settings.tts_api_key，不进备份、不回明文给前端；
// 合成在后端发请求，前端只拿到音频 base64 落本地缓存播放。
// 各家格式按官方文档（2027-01 核实）：
// - 火山 V3 HTTP 单向流式 POST openspeech.bytedance.com/api/v3/tts/unidirectional
//   新版控制台 X-Api-Key + X-Api-Resource-Id（模型栏，默认 seed-tts-2.0）；
//   填了 AppID 则走旧版 X-Api-App-Id + X-Api-Access-Key。响应为逐行 JSON，
//   data 是 base64 音频分片，code=0/20000000 为成功，拼起来即 mp3。
// - Fish POST api.fish.audio/v1/tts，Authorization Bearer，model 走请求头
//   （默认 s3-pro），body {text, reference_id, format:"mp3"}，响应为音频字节。
// - MiniMax POST api.minimaxi.com/v1/t2a_v2（国内域），Bearer，
//   body {model, text, stream:false, voice_setting:{voice_id}, audio_setting:{format:"mp3"}}，
//   响应 data.audio 为 hex 字符串；填了 GroupId 附 ?GroupId=（旧账号需要）。
// - OpenAI 兼容 POST {地址}/audio/speech，Bearer，
//   body {model, input, voice, response_format:"mp3"}，响应为音频字节。
// 地址栏可填完整接口地址，也可填基址（自动补路径）；不确定处以可配置兜底。

fn normalize_tts_provider(raw: &str) -> &'static str {
    match raw.trim().to_ascii_lowercase().as_str() {
        "fish" => "fish",
        "minimax" => "minimax",
        "openai" => "openai",
        _ => "volcano",
    }
}

fn normalize_tts_frequency(raw: &str) -> &'static str {
    match raw.trim().to_ascii_lowercase().as_str() {
        "text" => "text",
        "many" => "many",
        _ => "occasional",
    }
}

fn tts_default_base(provider: &str) -> &'static str {
    match provider {
        "fish" => "https://api.fish.audio",
        "minimax" => "https://api.minimaxi.com",
        "openai" => "https://api.openai.com/v1",
        _ => "https://openspeech.bytedance.com/api/v3/tts/unidirectional",
    }
}

fn tts_default_model(provider: &str) -> &'static str {
    match provider {
        "fish" => "s3-pro",
        "minimax" => "speech-02-turbo",
        "openai" => "tts-1",
        _ => "seed-tts-2.0",
    }
}

fn tts_default_voice(provider: &str) -> &'static str {
    match provider {
        "minimax" => "female-shaonv",
        "openai" => "alloy",
        "fish" => "",
        _ => "zh_female_vv_uranus_bigtts",
    }
}

/// 地址归一：填完整接口原样用，填基址自动补各家路径。
fn tts_endpoint(provider: &str, base_url: &str) -> String {
    let base = base_url.trim().trim_end_matches('/');
    if base.is_empty() {
        return tts_default_base(provider).to_string();
    }
    match provider {
        "fish" => {
            if base.ends_with("/v1/tts") || base.ends_with("/tts") {
                base.to_string()
            } else {
                format!("{base}/v1/tts")
            }
        }
        "minimax" => {
            if base.contains("/t2a_v2") {
                base.to_string()
            } else if base.ends_with("/v1") {
                format!("{base}/t2a_v2")
            } else {
                format!("{base}/v1/t2a_v2")
            }
        }
        "openai" => {
            if base.contains("/audio/speech") {
                base.to_string()
            } else {
                format!("{base}/audio/speech")
            }
        }
        _ => base.to_string(),
    }
}

/// 合成前清洗：去掉 markdown/星号动作标记与多余空白，截到 1000 字
/// （语音是短消息口径，超长截断防一次烧太多费用；文字原文不受影响）。
fn clean_tts_text(raw: &str) -> String {
    let mut out = String::new();
    for ch in raw.chars() {
        match ch {
            '*' | '#' | '`' | '>' | '_' => {}
            '\n' | '\r' | '\t' => out.push(' '),
            _ => out.push(ch),
        }
    }
    let collapsed = out.split_whitespace().collect::<Vec<_>>().join(" ");
    truncate_chars(collapsed.trim(), 1000)
}

/// 服务商失败翻成人话：分清密钥/余额/限流/地址模型音色，详情截断且抹密钥。
fn tts_error_message(status: u16, detail: &str, api_key: &str) -> String {
    let clean = if api_key.trim().is_empty() {
        detail.trim().to_string()
    } else {
        detail.replace(api_key.trim(), "****")
    };
    let clean = truncate_chars(clean.trim(), 160);
    let suffix = if clean.is_empty() {
        String::new()
    } else {
        format!("（服务商说：{clean}）")
    };
    match status {
        401 | 403 => format!("语音密钥不对或没开通这个服务，检查「我 → TA 的声音」里的密钥{suffix}"),
        402 => format!("语音服务商余额不足，充值后再试{suffix}"),
        404 => format!("语音接口地址、模型或音色 ID 不对，检查设置{suffix}"),
        429 => format!("语音合成太频繁或额度用完了，稍后再试{suffix}"),
        400 | 422 => format!("语音服务商没接受这次请求，多半是模型或音色 ID 不对{suffix}"),
        _ => format!("语音合成失败（{status}），文字还在，稍后再点一次{suffix}"),
    }
}

fn hex_decode(input: &str) -> Option<Vec<u8>> {
    let s = input.trim();
    if s.is_empty() || s.len() % 2 != 0 {
        return None;
    }
    let mut out = Vec::with_capacity(s.len() / 2);
    let bytes = s.as_bytes();
    let val = |b: u8| -> Option<u8> {
        match b {
            b'0'..=b'9' => Some(b - b'0'),
            b'a'..=b'f' => Some(b - b'a' + 10),
            b'A'..=b'F' => Some(b - b'A' + 10),
            _ => None,
        }
    };
    let mut i = 0;
    while i < bytes.len() {
        out.push((val(bytes[i])? << 4) | val(bytes[i + 1])?);
        i += 2;
    }
    Some(out)
}

/// 火山 V3 逐行 JSON 响应解析：拼接各行 data 的 base64 分片；
/// 某行 code 非 0/20000000 时把 message 带出来报错。
fn parse_volcano_tts(body: &str) -> Result<Vec<u8>, String> {
    let mut audio: Vec<u8> = Vec::new();
    let mut saw_json = false;
    for line in body.lines() {
        let line = line.trim().trim_start_matches("data:").trim();
        if line.is_empty() {
            continue;
        }
        let Ok(v) = serde_json::from_str::<Value>(line) else {
            continue;
        };
        saw_json = true;
        let code = v.get("code").and_then(|c| c.as_i64()).unwrap_or(0);
        if code != 0 && code != 20000000 {
            let msg = v.get("message").and_then(|m| m.as_str()).unwrap_or("");
            return Err(format!("火山语音返回错误 {code}：{msg}"));
        }
        if let Some(data) = v.get("data").and_then(|d| d.as_str()) {
            if !data.trim().is_empty() {
                let chunk = base64_decode(data)
                    .ok_or_else(|| "火山语音返回的音频读不出来".to_string())?;
                audio.extend_from_slice(&chunk);
            }
        }
    }
    if !saw_json {
        // 兜底：整段就是一个 JSON 对象（非流式返回时）。
        if let Ok(v) = serde_json::from_str::<Value>(body) {
            if let Some(data) = v.get("data").and_then(|d| d.as_str()) {
                if let Some(chunk) = base64_decode(data) {
                    audio.extend_from_slice(&chunk);
                }
            }
        }
    }
    if audio.is_empty() {
        return Err("语音服务商没返回音频".to_string());
    }
    Ok(audio)
}

fn parse_minimax_tts(body: &str) -> Result<Vec<u8>, String> {
    let v: Value = serde_json::from_str(body)
        .map_err(|_| "MiniMax 返回读不出来".to_string())?;
    let status = v
        .get("base_resp")
        .and_then(|b| b.get("status_code"))
        .and_then(|c| c.as_i64())
        .unwrap_or(0);
    if status != 0 {
        let msg = v
            .get("base_resp")
            .and_then(|b| b.get("status_msg"))
            .and_then(|m| m.as_str())
            .unwrap_or("");
        return Err(format!("MiniMax 返回错误 {status}：{msg}"));
    }
    let hex = v
        .get("data")
        .and_then(|d| d.get("audio"))
        .and_then(|a| a.as_str())
        .unwrap_or("");
    hex_decode(hex).ok_or_else(|| "MiniMax 没返回音频".to_string())
}

struct TtsConfig {
    provider: String,
    base_url: String,
    app_id: String,
    api_key: String,
    model: String,
    voice: String,
}

fn tts_config(conn: &Connection) -> TtsConfig {
    let provider = normalize_tts_provider(&get_setting(conn, "tts_provider")).to_string();
    let model = get_setting(conn, "tts_model");
    let voice = get_setting(conn, "tts_voice");
    TtsConfig {
        base_url: get_setting(conn, "tts_base_url"),
        app_id: get_setting(conn, "tts_app_id"),
        api_key: get_setting(conn, "tts_api_key"),
        model: if model.trim().is_empty() {
            tts_default_model(&provider).to_string()
        } else {
            model.trim().to_string()
        },
        voice: if voice.trim().is_empty() {
            tts_default_voice(&provider).to_string()
        } else {
            voice.trim().to_string()
        },
        provider,
    }
}

/// POST /tts/synthesize {text, character_id?} -> {audio_base64, format, provider, voice}
/// 角色绑了音色用角色的，空用全局默认。失败明示原因，前端降级纯文字。
async fn tts_synthesize(
    State(state): State<Arc<AppState>>,
    Json(body): Json<Value>,
) -> ApiResult {
    let text = clean_tts_text(opt_str(&body, "text").as_deref().unwrap_or(""));
    if text.is_empty() {
        return Err(bad_request("这条消息没有可读的文字。"));
    }
    let (cfg, voice) = {
        let conn = state.conn()?;
        let cfg = tts_config(&conn);
        let mut voice = cfg.voice.clone();
        if let Some(cid) = body.get("character_id").and_then(|v| v.as_i64()) {
            if let Ok(Some(c)) = load_character(&conn, cid) {
                if !c.voice_id.trim().is_empty() {
                    voice = c.voice_id.trim().to_string();
                }
            }
        }
        (cfg, voice)
    };
    if cfg.api_key.trim().is_empty() {
        return Err(err(
            StatusCode::BAD_REQUEST,
            "tts_no_key",
            "还没填语音密钥。去「我 → 聊天偏好 → TA 的声音」填好服务商和密钥，文字消息不受影响。",
        ));
    }
    if voice.trim().is_empty() {
        return Err(err(
            StatusCode::BAD_REQUEST,
            "tts_no_voice",
            "还没填音色 ID。去「我 → 聊天偏好 → TA 的声音」填默认音色，或在角色资料里给 TA 绑一个。",
        ));
    }
    let endpoint = tts_endpoint(&cfg.provider, &cfg.base_url);
    let client = reqwest::Client::builder()
        .timeout(Duration::from_secs(60))
        .build()
        .unwrap_or_else(|_| state.http.clone());
    let mut req = client.post(&endpoint);
    req = match cfg.provider.as_str() {
        "volcano" => {
            req = req.header("X-Api-Resource-Id", cfg.model.trim())
                .header("X-Api-Request-Id", format!("tazai-{}", now_ms()));
            if cfg.app_id.trim().is_empty() {
                req.header("X-Api-Key", cfg.api_key.trim())
            } else {
                req.header("X-Api-App-Id", cfg.app_id.trim())
                    .header("X-Api-Access-Key", cfg.api_key.trim())
            }
            .json(&json!({
                "user": {"uid": "tazai"},
                "req_params": {
                    "text": text,
                    "speaker": voice,
                    "audio_params": {"format": "mp3", "sample_rate": 24000}
                }
            }))
        }
        "fish" => req
            .bearer_auth(cfg.api_key.trim())
            .header("model", cfg.model.trim())
            .json(&json!({
                "text": text,
                "reference_id": voice,
                "format": "mp3"
            })),
        "minimax" => {
            if !cfg.app_id.trim().is_empty() && !endpoint.contains("GroupId=") {
                let sep = if endpoint.contains('?') { "&" } else { "?" };
                req = client.post(format!(
                    "{endpoint}{sep}GroupId={}",
                    cfg.app_id.trim()
                ));
            }
            req.bearer_auth(cfg.api_key.trim()).json(&json!({
                "model": cfg.model.trim(),
                "text": text,
                "stream": false,
                "voice_setting": {"voice_id": voice, "speed": 1.0, "vol": 1.0, "pitch": 0},
                "audio_setting": {"sample_rate": 32000, "bitrate": 128000, "format": "mp3", "channel": 1}
            }))
        }
        _ => req.bearer_auth(cfg.api_key.trim()).json(&json!({
            "model": cfg.model.trim(),
            "input": text,
            "voice": voice,
            "response_format": "mp3"
        })),
    };
    let resp = req.send().await.map_err(|e| {
        let msg = if e.is_timeout() {
            "语音合成等太久了，文字还在，稍后再点一次。".to_string()
        } else {
            "连不上语音服务商，检查网络和接口地址，文字还在。".to_string()
        };
        err(StatusCode::BAD_GATEWAY, "tts_network", &msg)
    })?;
    let status = resp.status().as_u16();
    let bytes = resp.bytes().await.map_err(|_| {
        err(StatusCode::BAD_GATEWAY, "tts_network", "语音音频没下载完整，文字还在，再点一次。")
    })?;
    if !(200..300).contains(&status) {
        let detail = String::from_utf8_lossy(&bytes).to_string();
        // 详情里若是 JSON，优先取 message/error 字段，别把整坨 JSON 甩给用户。
        let detail = serde_json::from_str::<Value>(&detail)
            .ok()
            .and_then(|v| {
                v.get("message")
                    .or_else(|| v.get("error").and_then(|e| e.get("message")))
                    .or_else(|| v.get("base_resp").and_then(|b| b.get("status_msg")))
                    .and_then(|m| m.as_str())
                    .map(|s| s.to_string())
            })
            .unwrap_or(detail);
        return Err(err(
            StatusCode::BAD_GATEWAY,
            "tts_provider_error",
            &tts_error_message(status, &detail, &cfg.api_key),
        ));
    }
    let audio: Vec<u8> = match cfg.provider.as_str() {
        "volcano" => parse_volcano_tts(&String::from_utf8_lossy(&bytes))
            .map_err(|m| err(StatusCode::BAD_GATEWAY, "tts_provider_error", &m))?,
        "minimax" => parse_minimax_tts(&String::from_utf8_lossy(&bytes))
            .map_err(|m| err(StatusCode::BAD_GATEWAY, "tts_provider_error", &m))?,
        _ => {
            // Fish / OpenAI 兼容直接回音频字节；若回的是 JSON 多半是错误。
            let head = String::from_utf8_lossy(&bytes[..bytes.len().min(64)]).to_string();
            if head.trim_start().starts_with('{') {
                return Err(err(
                    StatusCode::BAD_GATEWAY,
                    "tts_provider_error",
                    &tts_error_message(400, &String::from_utf8_lossy(&bytes), &cfg.api_key),
                ));
            }
            bytes.to_vec()
        }
    };
    if audio.is_empty() || audio.len() > 20 * 1024 * 1024 {
        return Err(err(
            StatusCode::BAD_GATEWAY,
            "tts_provider_error",
            "语音服务商返回的音频不正常，文字还在，稍后再试。",
        ));
    }
    Ok(ok_json(json!({
        "audio_base64": base64_encode(&audio),
        "format": "mp3",
        "provider": cfg.provider,
        "voice": voice,
    })))
}

// ---------- 角色偏好 ----------

fn prefs_json(conn: &Connection, character_id: i64) -> Value {
    let (tl_on, freq, last_proactive_at, seen_diary, seen_memory, seen_chat): (
        i64, String, Option<String>, i64, i64, i64,
    ) = conn
        .query_row(
            "SELECT COALESCE(CAST(theater_level_enabled AS INTEGER),0),\
             COALESCE(CAST(proactive_freq AS TEXT),'normal'),CAST(last_proactive_at AS TEXT),\
             COALESCE(CAST(journal_seen_diary_id AS INTEGER),0),\
             COALESCE(CAST(journal_seen_memory_id AS INTEGER),0),\
             COALESCE(CAST(chat_seen_message_id AS INTEGER),0) \
             FROM character_prefs WHERE CAST(character_id AS INTEGER)=?1",
            [character_id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?)),
        )
        .unwrap_or((0, "normal".to_string(), None, 0, 0, 0));
    let theater_level_available = crate::plugins::theater_level_available_for(conn, character_id);
    // 0.1.15 模式与生效开关也随 prefs 下发（设置页可直接读）。
    let (mode, mode_switches) = load_character(conn, character_id)
        .ok().flatten()
        .map(|c| (c.mode.clone(), c.switches.to_json()))
        .unwrap_or_else(|| ("long".to_string(), mode_preset_switches("long").to_json()));
    json!({
        "mode": mode,
        "mode_switches": mode_switches,
        "character_id": character_id,
        "theater_level_available": theater_level_available,
        "theater_level_enabled": tl_on != 0,
        "proactive_freq": freq,
        "last_proactive_at": last_proactive_at,
        "journal_seen_diary_id": seen_diary,
        "journal_seen_memory_id": seen_memory,
        "chat_seen_message_id": seen_chat,
        "theater_level_global": get_setting(conn, "theater_level_global") == "1",
    })
}

async fn get_prefs(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let conn = state.conn()?;
    if load_character(&conn, id)?.is_none() {
        return Err(not_found("角色不存在。"));
    }
    Ok(ok_json(prefs_json(&conn, id)))
}

async fn put_prefs(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    let conn = state.conn()?;
    if load_character(&conn, id)?.is_none() {
        return Err(not_found("角色不存在。"));
    }
    conn.execute(
        "INSERT OR IGNORE INTO character_prefs(character_id,theater_level_enabled,proactive_freq,level) \
         VALUES(?1,0,'normal','L0')",
        [id],
    )
    .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    if let Some(b) = opt_bool(&body, "theater_level_enabled")
        .or_else(|| opt_bool(&body, "nsfw_enabled"))
    {
        conn.execute(
            "UPDATE character_prefs SET theater_level_enabled=?1, level=?2 WHERE character_id=?3",
            params![b as i64, if b { "L1" } else { "L0" }, id],
        )
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
        // 单角色开剧场级自动开总开关，省得用户再去设置里开一次。
        if b {
            set_setting(&conn, "theater_level_global", "1")
                .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
        }
    }
    if let Some(freq) = opt_str(&body, "proactive_freq") {
        if freq.trim().is_empty() {
            return Err(bad_request("主动频率不能为空。"));
        }
        conn.execute(
            "UPDATE character_prefs SET proactive_freq=?1 WHERE character_id=?2",
            params![freq.trim(), id],
        )
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    }
    Ok(ok_json(prefs_json(&conn, id)))
}

// ---------- 世界书 ----------

fn level_counts_json(levels: impl Iterator<Item = Level>) -> Value {
    let (mut l0, mut l1, mut l2) = (0usize, 0usize, 0usize);
    for l in levels {
        match l {
            Level::L0 => l0 += 1,
            Level::L1 => l1 += 1,
            Level::L2 => l2 += 1,
        }
    }
    json!({"L0": l0, "L1": l1, "L2": l2})
}

/// 世界书列（严格类型容错：NULL/数字/BLOB 先 CAST，不整行/整表读不出）。
const WORLD_ENTRY_COLS: &str = "CAST(id AS INTEGER),CAST(character_id AS INTEGER),\
    COALESCE(CAST(keywords AS TEXT),''),COALESCE(CAST(content AS TEXT),''),\
    COALESCE(CAST(level AS TEXT),'L0'),COALESCE(CAST(enabled AS INTEGER),1),\
    COALESCE(CAST(secondary_keywords AS TEXT),''),COALESCE(CAST(is_constant AS INTEGER),0),\
    COALESCE(CAST(probability AS REAL),100),COALESCE(CAST(depth AS INTEGER),4)";

#[allow(clippy::too_many_arguments)]
fn world_entry_json(
    id: i64, character_id: i64, keywords: &str, content: &str, level: &str, enabled: i64,
    secondary_keywords: &str, is_constant: i64, probability: f64, depth: i64,
) -> Value {
    json!({
        "id": id, "character_id": character_id, "keywords": keywords, "content": content,
        "level": level, "enabled": enabled != 0,
        "secondary_keywords": secondary_keywords, "is_constant": is_constant != 0,
        "probability": probability.clamp(0.0, 100.0), "depth": depth.clamp(0, 50),
    })
}
fn world_deep_from_body(body: &Value) -> (String, i64, f64, i64) {
    let secondary = opt_str(body, "secondary_keywords").unwrap_or_default();
    let is_constant = opt_bool(body, "is_constant").unwrap_or(false) as i64;
    let probability = body.get("probability").and_then(|v| v.as_f64()).unwrap_or(100.0).clamp(0.0, 100.0);
    let depth = body.get("depth").and_then(|v| v.as_i64()).unwrap_or(4).clamp(0, 50);
    (secondary, is_constant, probability, depth)
}

fn keywords_from(body: &Value) -> Option<String> {
    match body.get("keywords") {
        Some(Value::String(s)) => Some(s.clone()),
        Some(Value::Array(arr)) => Some(
            arr.iter()
                .filter_map(|k| k.as_str())
                .map(|s| s.trim())
                .filter(|s| !s.is_empty())
                .collect::<Vec<_>>()
                .join(","),
        ),
        _ => None,
    }
}

async fn list_world_entries(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let conn = state.conn()?;
    if load_character(&conn, id)?.is_none() {
        return Err(not_found("角色不存在。"));
    }
    let mut stmt = conn
        .prepare(&format!(
            "SELECT {WORLD_ENTRY_COLS} FROM world_entries \
             WHERE CAST(character_id AS INTEGER)=?1 ORDER BY CAST(id AS INTEGER) ASC"
        ))
        .map_err(|e| {
            app_log(&state.db_path, "ERROR", "world_entries.load", &format!("世界书列表查询失败：{e}"));
            err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string())
        })?;
    let mut rows: Vec<Value> = Vec::new();
    let mut unreadable = 0usize;
    for row in stmt
        .query_map([id], |r| {
            Ok(world_entry_json(
                r.get(0)?, r.get(1)?, &r.get::<_, String>(2)?, &r.get::<_, String>(3)?,
                &r.get::<_, String>(4)?, r.get(5)?, &r.get::<_, String>(6)?,
                r.get(7)?, r.get(8)?, r.get(9)?,
            ))
        })
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?
    {
        match row {
            Ok(v) => rows.push(v),
            Err(_) => unreadable += 1,
        }
    }
    if unreadable > 0 {
        app_log(
            &state.db_path,
            "ERROR",
            "world_entries.load",
            &format!("角色 id={id} 有 {unreadable} 条世界书读不出，已跳过"),
        );
    }
    Ok(ok_json(Value::Array(rows)))
}

/// 独立导入酒馆世界书：body 为 {book: <世界书JSON>, level?: "L1"}，
/// 也可直接传世界书 JSON 本体。默认逐条自动分级（剧场级 L2 只剧场、
/// 暧昧 L1、其余 L0）；显式 level 只作下限，不能把剧场级条目压回日常。
/// 与已有条目完全重复（关键词+内容相同）的跳过。
async fn import_world_book(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    let floor = match opt_str(&body, "level") {
        Some(l) if !l.trim().is_empty() => {
            Some(Level::parse(&l).ok_or_else(|| bad_request("level 只能是 L0、L1 或 L2。"))?)
        }
        _ => None,
    };
    let book = body.get("book").cloned().unwrap_or_else(|| body.clone());
    let parsed = parse_world_book(&book).map_err(|m| {
        app_log(&state.db_path, "WARN", "world_entries.import", &format!("世界书导入校验失败：{m}"));
        bad_request(&m)
    })?;
    if parsed.len() > MAX_WORLD_ENTRIES_PER_CHARACTER {
        return Err(bad_request(&format!(
            "这本世界书条目太多（超过 {MAX_WORLD_ENTRIES_PER_CHARACTER} 条），已取消导入（原有数据未改动）。"
        )));
    }
    let mut conn = state.conn()?;
    let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
    let user_name = user_name_of(&conn);
    let mut imported = 0usize;
    let mut skipped = 0usize;
    let mut imported_levels: Vec<Level> = Vec::new();
    // 整包一个事务：中途失败回滚，不留半成品（M7）。
    let tx = conn
        .transaction()
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    // 整包判定：含蓄条目跨条聚合，默认随整包抬升（明显日常保留）。
    let book_entries: Vec<(String, String, Level)> = parsed.iter()
        .map(|e| (e.keywords.clone(),
                  expand_macros(&e.content, &user_name, &c.name), e.level))
        .collect();
    let book_assessment = crate::domain::assess_card_level(&[], &book_entries);
    for (idx, e) in parsed.iter().enumerate() {
        let content = expand_macros(&e.content, &user_name, &c.name);
        let level = book_assessment.entry_levels[idx]
            .max(classify_world_entry_level(&e.keywords, &content))
            .max(floor.unwrap_or(Level::L0));
        let dup: bool = tx
            .query_row(
                "SELECT 1 FROM world_entries WHERE character_id=?1 AND keywords=?2 AND content=?3",
                params![id, e.keywords, content],
                |_| Ok(true),
            )
            .unwrap_or(false);
        if dup {
            skipped += 1;
            continue;
        }
        tx.execute(
            "INSERT INTO world_entries(character_id,keywords,content,level,enabled,secondary_keywords,is_constant,probability,depth) VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9)",
            params![id, e.keywords, content, level.as_str(), e.enabled as i64, e.secondary_keywords, e.is_constant as i64, e.probability, e.depth],
        )
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
        imported += 1;
        imported_levels.push(level);
    }
    tx.commit()
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    app_log(
        &state.db_path,
        "INFO",
        "world_entries.import",
        &format!("角色 id={id} 世界书导入 {imported} 条，跳过重复 {skipped} 条"),
    );
    Ok(ok_json(json!({
        "imported": imported,
        "skipped": skipped,
        "total": parsed.len(),
        // 兼容旧前端：显式传了 level 回显它，没传为 "auto"（逐条自动分级）。
        "level": floor.map(|l| l.as_str()).unwrap_or("auto"),
        "level_counts": level_counts_json(imported_levels.into_iter()),
    })))
}

async fn create_world_entry(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    let content = opt_str(&body, "content").unwrap_or_default();
    if content.trim().is_empty() {
        return Err(bad_request("世界书内容不能为空。"));
    }
    let explicit_level = match opt_str(&body, "level") {
        Some(l) if !l.trim().is_empty() => {
            Some(Level::parse(&l).ok_or_else(|| bad_request("level 只能是 L0、L1 或 L2。"))?)
        }
        _ => None,
    };
    let conn = state.conn()?;
    if load_character(&conn, id)?.is_none() {
        return Err(not_found("角色不存在。"));
    }
    let keywords = keywords_from(&body).unwrap_or_default();
    let level = explicit_level
        .unwrap_or_else(|| classify_world_entry_level(&keywords, content.trim()));
    let enabled = opt_bool(&body, "enabled").unwrap_or(true);
    let (secondary, is_constant, probability, depth) = world_deep_from_body(&body);
    conn.execute(
        "INSERT INTO world_entries(character_id,keywords,content,level,enabled,secondary_keywords,is_constant,probability,depth) VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9)",
        params![id, keywords, content.trim(), level.as_str(), enabled as i64, secondary, is_constant, probability, depth],
    )
    .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    let wid = conn.last_insert_rowid();
    Ok((
        StatusCode::CREATED,
        Json(world_entry_json(wid, id, &keywords, content.trim(), level.as_str(), enabled as i64, &secondary, is_constant, probability, depth)),
    )
        .into_response())
}

async fn update_world_entry(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    let conn = state.conn()?;
    let existing: Option<(i64, String, String, String, i64, String, i64, f64, i64)> = conn
        .query_row(
            "SELECT CAST(character_id AS INTEGER),COALESCE(CAST(keywords AS TEXT),''),\
             COALESCE(CAST(content AS TEXT),''),COALESCE(CAST(level AS TEXT),'L0'),\
             COALESCE(CAST(enabled AS INTEGER),1),COALESCE(CAST(secondary_keywords AS TEXT),''),\
             COALESCE(CAST(is_constant AS INTEGER),0),COALESCE(CAST(probability AS REAL),100),\
             COALESCE(CAST(depth AS INTEGER),4) FROM world_entries \
             WHERE CAST(id AS INTEGER)=?1",
            [id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?, r.get(6)?, r.get(7)?, r.get(8)?)),
        )
        .optional()
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    let (character_id, mut keywords, mut content, mut level, mut enabled,
         mut secondary, mut is_constant, mut probability, mut depth) =
        existing.ok_or_else(|| not_found("世界书条目不存在。"))?;
    if let Some(kw) = keywords_from(&body) {
        keywords = kw;
    }
    if let Some(c) = opt_str(&body, "content") {
        if c.trim().is_empty() {
            return Err(bad_request("世界书内容不能为空。"));
        }
        content = c.trim().to_string();
    }
    let mut level_manual: Option<i64> = None;
    if let Some(l) = opt_str(&body, "level") {
        level = Level::parse(&l)
            .ok_or_else(|| bad_request("level 只能是 L0、L1 或 L2。"))?
            .as_str()
            .to_string();
        level_manual = Some(1);
    } else if keywords_from(&body).is_some() || opt_str(&body, "content").is_some() {
        let auto = classify_world_entry_level(&keywords, &content);
        let current = Level::parse(&level).unwrap_or(Level::L0);
        level = current.max(auto).as_str().to_string();
    }
    if let Some(b) = opt_bool(&body, "enabled") { enabled = b as i64; }
    if let Some(v) = opt_str(&body, "secondary_keywords") { secondary = v; }
    if let Some(b) = opt_bool(&body, "is_constant") { is_constant = b as i64; }
    if let Some(v) = body.get("probability").and_then(|v| v.as_f64()) { probability = v.clamp(0.0, 100.0); }
    if let Some(v) = body.get("depth").and_then(|v| v.as_i64()) { depth = v.clamp(0, 50); }
    conn.execute(
        "UPDATE world_entries SET keywords=?1,content=?2,level=?3,enabled=?4,secondary_keywords=?5,is_constant=?6,probability=?7,depth=?8,level_manual=COALESCE(?10,level_manual) WHERE id=?9",
        params![keywords, content, level, enabled, secondary, is_constant, probability, depth, id, level_manual],
    )
    .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    Ok(ok_json(world_entry_json(
        id, character_id, &keywords, &content, &level, enabled,
        &secondary, is_constant, probability, depth,
    )))
}

async fn delete_world_entry(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let conn = state.conn()?;
    let n = conn
        .execute("DELETE FROM world_entries WHERE id=?1", [id])
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    if n == 0 {
        return Err(not_found("世界书条目不存在。"));
    }
    Ok(ok_json(json!({"ok": true})))
}

/// 存量世界书迁移重标：逐条按内容自动分级，只升不降
/// （手动标高的不降回日常，标低的剧场级/暧昧档条目升到应有分级）。
/// 返回 {total, changed, level_counts}。
async fn reclassify_world_entries(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let conn = state.conn()?;
    let character = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
    let mut stmt = conn
        .prepare(
            "SELECT CAST(id AS INTEGER),COALESCE(CAST(keywords AS TEXT),''),\
             COALESCE(CAST(content AS TEXT),''),COALESCE(CAST(level AS TEXT),'L0'),\
             COALESCE(CAST(level_manual AS INTEGER),0) \
             FROM world_entries WHERE CAST(character_id AS INTEGER)=?1 \
             ORDER BY CAST(id AS INTEGER) ASC",
        )
        .map_err(|e| {
            app_log(&state.db_path, "ERROR", "world_entries.reclassify", &format!("世界书重标查询失败：{e}"));
            db_err(e)
        })?;
    let mut rows: Vec<(i64, String, String, String, i64)> = Vec::new();
    let mut skipped = 0usize;
    for row in stmt
        .query_map([id], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)))
        .map_err(db_err)?
    {
        match row {
            Ok(row) => rows.push(row),
            Err(_) => skipped += 1,
        }
    }
    drop(stmt);
    // 整角色判定（标注诚实批）：存量含蓄卡靠聚合抬升；手动改过的不覆盖。
    let assessment = crate::domain::assess_card_level(
        &[&character.description, &character.summary, &character.theater_opening,
          &character.card_system_prompt, &character.card_post_history],
        &rows.iter().map(|(_, k, c, l, _)| {
            (k.clone(), c.clone(), Level::parse(l).unwrap_or(Level::L0))
        }).collect::<Vec<_>>(),
    );
    let mut changed = 0usize;
    let mut levels: Vec<Level> = Vec::new();
    for (idx, (wid, keywords, content, level, manual)) in rows.iter().enumerate() {
        let current = Level::parse(level).unwrap_or(Level::L0);
        let next = if *manual != 0 {
            current
        } else {
            current
                .max(classify_world_entry_level(keywords, content))
                .max(assessment.entry_levels[idx])
        };
        if next != current {
            match conn.execute(
                "UPDATE world_entries SET level=?1 WHERE CAST(id AS INTEGER)=?2",
                params![next.as_str(), wid],
            ) {
                Ok(_) => changed += 1,
                Err(e) => {
                    // 单行写失败只跳过这一行，不让整表重标失败。
                    skipped += 1;
                    app_log(
                        &state.db_path,
                        "ERROR",
                        "world_entries.reclassify",
                        &format!("世界书 id={wid} 重标写入失败，保留原分级：{e}"),
                    );
                    levels.push(current);
                    continue;
                }
            }
        }
        levels.push(next);
    }
    if skipped > 0 {
        app_log(
            &state.db_path,
            "ERROR",
            "world_entries.reclassify",
            &format!("角色 id={id} 世界书重标跳过 {skipped} 条读不出/写失败的条目"),
        );
    }
    Ok(ok_json(json!({
        "total": rows.len() + skipped,
        "changed": changed,
        "skipped": skipped,
        "level_counts": level_counts_json(levels.into_iter()),
    })))
}

// ---------- 记忆 ----------


/// 记忆纠正（0.1.0）：改内容/重要程度。改完刷新触碰时间，后续对话按新记忆走；
/// 重要程度调高同时把强度抬到至少同等水平，避免改了还被当快忘不注入。
async fn update_memory(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    let conn = state.conn()?;
    let exists: bool = conn.query_row(
        "SELECT 1 FROM memories WHERE CAST(id AS INTEGER)=?1", [id], |_| Ok(true),
    ).unwrap_or(false);
    if !exists { return Err(not_found("这条记忆不存在了。")); }
    if let Some(content) = opt_str(&body, "content") {
        let content = truncate_chars(content.trim(), 500);
        if content.is_empty() { return Err(bad_request("记忆内容不能为空。")); }
        conn.execute(
            "UPDATE memories SET content=?1, last_touched=?2 WHERE CAST(id AS INTEGER)=?3",
            params![content, now_iso(), id],
        ).map_err(db_err)?;
    }
    if let Some(imp) = body.get("importance").and_then(|v| v.as_f64()).filter(|v| v.is_finite()) {
        let imp = clamp01(imp);
        conn.execute(
            "UPDATE memories SET importance=?1, strength=MAX(strength, ?1), last_touched=?2 \
             WHERE CAST(id AS INTEGER)=?3",
            params![imp, now_iso(), id],
        ).map_err(db_err)?;
    }
    Ok(ok_json(json!({"ok": true, "id": id})))
}

/// 记忆删除（0.1.0）：前端二次确认后调用，删掉就不再注入、也不再出现在手账。
async fn delete_memory(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let conn = state.conn()?;
    let n = conn.execute("DELETE FROM memories WHERE CAST(id AS INTEGER)=?1", [id])
        .map_err(db_err)?;
    if n == 0 { return Err(not_found("这条记忆不存在了。")); }
    Ok(ok_json(json!({"ok": true})))
}

async fn list_memories(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let conn = state.conn()?;
    if load_character(&conn, id)?.is_none() {
        return Err(not_found("角色不存在。"));
    }
    // 读记忆前先施加遗忘衰减，分层才反映真实强度。
    apply_memory_decay(&conn, id);
    let mut stmt = conn
        .prepare(
            "SELECT CAST(id AS INTEGER),COALESCE(CAST(content AS TEXT),''),COALESCE(CAST(importance AS REAL),0.5),COALESCE(CAST(strength AS REAL),0.8),COALESCE(CAST(level AS TEXT),'L0'),COALESCE(CAST(last_touched AS TEXT),''),COALESCE(CAST(created_at AS TEXT),''),COALESCE(CAST(source AS TEXT),'') FROM memories \
             WHERE character_id=?1 ORDER BY strength DESC, id DESC",
        )
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    let mut rows: Vec<(i64, String, f64, f64, String, String, String, String)> = Vec::new();
    let mut skipped = 0usize;
    for row in stmt
        .query_map([id], |r| {
            Ok((
                r.get(0)?,
                r.get(1)?,
                r.get(2)?,
                r.get(3)?,
                r.get(4)?,
                r.get(5)?,
                r.get(6)?,
                r.get(7)?,
            ))
        })
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?
    {
        match row {
            Ok(v) => rows.push(v),
            Err(_) => skipped += 1,
        }
    }
    drop(stmt);
    if skipped > 0 {
        app_log(
            &state.db_path,
            "ERROR",
            "memories.load",
            &format!("角色 id={id} 有 {skipped} 条记忆读不出，列表已跳过"),
        );
    }
    // 0.0.6 四层：quick 快忘 / long_term 长期 / fading 淡忘 / archived 归档；
    // strong=long_term、forgotten=archived 为兼容别名（同一批条目）。
    let mut quick = Vec::new();
    let mut long_term = Vec::new();
    let mut fading = Vec::new();
    let mut archived = Vec::new();
    for (mid, content, importance, strength, level, last_touched, created_at, source) in rows {
        let age_days = days_since(&created_at);
        let idle_days = days_since(&last_touched);
        let (layer, layer_label) = memory_layer(importance, strength, age_days, idle_days);
        let (legacy_group, legacy_group_label) = memory_group(strength);
        let item = json!({
            "id": mid,
            "character_id": id,
            "content": content,
            "importance": importance,
            "strength": strength,
            "level": level,
            // 0.2.0：initial_memory=角色包初始记忆，空=日常形成。
            "source": source,
            "layer": layer,
            "layer_label": layer_label,
            "group": layer,
            "group_label": layer_label,
            "legacy_group": legacy_group,
            "legacy_group_label": legacy_group_label,
            "age_days": (age_days * 10.0).round() / 10.0,
            "last_touched": last_touched,
            "created_at": created_at,
        });
        match layer {
            "quick" => quick.push(item),
            "long_term" => long_term.push(item),
            "archived" => archived.push(item),
            _ => fading.push(item),
        }
    }
    let counts = json!({
        "quick": quick.len(),
        "long_term": long_term.len(),
        "fading": fading.len(),
        "archived": archived.len(),
    });
    Ok(ok_json(json!({
        "quick": quick,
        "long_term": long_term.clone(),
        "fading": fading,
        "archived": archived.clone(),
        "strong": long_term,
        "forgotten": archived,
        "counts": counts,
    })))
}

// ---------- 小剧场 ----------

struct TheaterSession {
    character_id: i64,
    title: String,
    scene_prompt: String,
    level: Level,
    status: String,
    persona_name: String,
    persona_desc: String,
    persona_gender: String,
    persona_pronoun: String,
    summary: String,
    summary_upto_id: i64,
    scene_id: String,
    plugin_id: String,
    chapter: i64,
    goal: String,
    end_condition: String,
    flags_json: String,
    completed: bool,
    settlement_json: String,
    image_path: String,
}

fn load_session(conn: &Connection, session_id: i64) -> Result<Option<TheaterSession>, Response> {
    conn.query_row(
        "SELECT character_id,title,scene_prompt,level,status,COALESCE(persona_name,''),COALESCE(persona_desc,''),COALESCE(summary,''),COALESCE(summary_upto_id,0),COALESCE(scene_id,''),COALESCE(plugin_id,''),COALESCE(chapter,0),COALESCE(goal,''),COALESCE(end_condition,''),COALESCE(flags_json,'[]'),COALESCE(completed,0),COALESCE(settlement_json,''),COALESCE(image_path,''),COALESCE(persona_gender,''),COALESCE(persona_pronoun,'') FROM theater_sessions WHERE id=?1",
        [session_id],
        |r| {
            Ok(TheaterSession {
                character_id: r.get(0)?,
                title: r.get(1)?,
                scene_prompt: r.get(2)?,
                level: Level::parse(&r.get::<_, String>(3)?).unwrap_or(Level::L0),
                status: r.get(4)?,
                persona_name: r.get(5)?,
                persona_desc: r.get(6)?,
                summary: r.get(7)?,
                summary_upto_id: r.get(8)?,
                scene_id: r.get(9)?,
                plugin_id: r.get(10)?,
                chapter: r.get(11)?,
                goal: r.get(12)?,
                end_condition: r.get(13)?,
                flags_json: r.get(14)?,
                completed: r.get::<_, i64>(15)? != 0,
                settlement_json: r.get(16)?,
                image_path: r.get(17)?,
                persona_gender: r.get(18)?,
                persona_pronoun: r.get(19)?,
            })
        },
    )
    .optional()
    .map_err(db_err)
}

/// 分级校验：L2 需剧场级插件可用+双开关，不满足 403 theater_level_locked + 中文原因。
fn check_level_unlocked(
    conn: &Connection,
    c: &CharacterRow,
    level: Level,
) -> Result<(), Response> {
    let (tl_global, tl_char) = theater_level_flags(conn, c.id);
    let theater_level_available = crate::plugins::theater_level_available_for(conn, c.id);
    match level_lock_reason_for(level, tl_global, tl_char, theater_level_available) {
        Some(reason) => Err(err(StatusCode::FORBIDDEN, "theater_level_locked", &reason)),
        None => Ok(()),
    }
}

/// 已删除预设场景的 settings 键：存 scene id 的 JSON 数组（全局，不分角色）。
/// 删掉不可恢复，升级/重启/导入备份都不复活。
const HIDDEN_PRESETS_KEY: &str = "hidden_preset_scenes";

/// 读已删除预设场景 id 列表；缺失按空表，损坏记 ERROR 日志后按空表，
/// 绝不拖死选场景页，也不能静默当成「没删过」。
fn hidden_preset_ids(conn: &Connection) -> Vec<String> {
    let raw = get_setting(conn, HIDDEN_PRESETS_KEY);
    if raw.trim().is_empty() {
        return Vec::new();
    }
    match serde_json::from_str::<Vec<String>>(&raw) {
        Ok(v) => v,
        Err(e) => {
            log_conn_error(
                conn,
                "theater.presets",
                &format!("已删除预设场景清单不是合法 JSON 数组，已按空处理：{e}"),
            );
            Vec::new()
        }
    }
}

fn set_hidden_preset_ids(conn: &Connection, ids: &[String]) -> Result<(), Response> {
    let raw = serde_json::to_string(ids).unwrap_or_else(|_| "[]".to_string());
    set_setting(conn, HIDDEN_PRESETS_KEY, &raw)
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))
}

/// 自建/编辑场景（0.1.8）：override_key 非空表示编辑预设/扩展包场景的用户版本，
/// 原幕进 hidden 清单隐藏；删掉用户版本后原幕仍隐藏（不可恢复）。
#[derive(Clone)]
struct UserScene {
    id: i64,
    override_key: String,
    title: String,
    subtitle: String,
    scene_prompt: String,
    level: Level,
    min_stage: i64,
}

fn load_user_scenes(conn: &Connection) -> Vec<UserScene> {
    let mut stmt = match conn.prepare(
        "SELECT CAST(id AS INTEGER),COALESCE(CAST(override_key AS TEXT),''),\
         COALESCE(CAST(title AS TEXT),''),COALESCE(CAST(subtitle AS TEXT),''),\
         COALESCE(CAST(scene_prompt AS TEXT),''),COALESCE(CAST(level AS TEXT),'L0'),\
         COALESCE(CAST(min_stage AS INTEGER),0) FROM theater_user_scenes ORDER BY CAST(id AS INTEGER) ASC",
    ) {
        Ok(s) => s,
        Err(e) => {
            log_conn_error(conn, "theater_user_scenes.load", &format!("自建场景整表查询失败：{e}"));
            return Vec::new();
        }
    };
    let mapped = match stmt.query_map([], |r| {
        Ok(UserScene {
            id: r.get(0)?,
            override_key: r.get(1)?,
            title: r.get(2)?,
            subtitle: r.get(3)?,
            scene_prompt: r.get(4)?,
            level: Level::parse(&r.get::<_, String>(5)?).unwrap_or(Level::L0),
            min_stage: r.get(6)?,
        })
    }) {
        Ok(m) => m,
        Err(e) => {
            log_conn_error(conn, "theater_user_scenes.load", &format!("自建场景整表查询失败：{e}"));
            return Vec::new();
        }
    };
    let mut scenes = Vec::new();
    let mut skipped = 0usize;
    for row in mapped {
        match row {
            Ok(v) => scenes.push(v),
            Err(_) => skipped += 1,
        }
    }
    if skipped > 0 {
        log_conn_error(conn, "theater_user_scenes.load", &format!("有 {skipped} 条自建场景读不出，已跳过"));
    }
    scenes
}

fn save_user_scene(
    conn: &Connection,
    id: Option<i64>,
    override_key: &str,
    title: &str,
    subtitle: &str,
    scene_prompt: &str,
    level: Level,
) -> Result<i64, Response> {
    let now = now_iso();
    let saved_id = if let Some(existing_id) = id.filter(|v| *v > 0) {
        let changed = conn.execute(
            "UPDATE theater_user_scenes SET title=?1,subtitle=?2,scene_prompt=?3,level=?4,updated_at=?5 WHERE id=?6",
            params![title, subtitle, scene_prompt, level.as_str(), now, existing_id],
        ).map_err(db_err)?;
        if changed == 0 {
            return Err(not_found("这一场景不存在了。"));
        }
        existing_id
    } else if !override_key.trim().is_empty() {
        if let Some(existing) = load_user_scenes(conn).into_iter().find(|sc| sc.override_key == override_key) {
            conn.execute(
                "UPDATE theater_user_scenes SET title=?1,subtitle=?2,scene_prompt=?3,level=?4,updated_at=?5 WHERE id=?6",
                params![title, subtitle, scene_prompt, level.as_str(), now, existing.id],
            ).map_err(db_err)?;
            existing.id
        } else {
            // 编辑预设/扩展包场景：保留原幕阶段门槛，用户版本不绕过解锁。
            let min_stage = find_scene(override_key).map(|sc| sc.min_stage).unwrap_or(0);
            conn.execute(
                "INSERT INTO theater_user_scenes(override_key,title,subtitle,scene_prompt,level,min_stage,created_at,updated_at) VALUES(?1,?2,?3,?4,?5,?6,?7,?7)",
                params![override_key, title, subtitle, scene_prompt, level.as_str(), min_stage, now],
            ).map_err(db_err)?;
            conn.last_insert_rowid()
        }
    } else {
        conn.execute(
            "INSERT INTO theater_user_scenes(override_key,title,subtitle,scene_prompt,level,min_stage,created_at,updated_at) VALUES('',?1,?2,?3,?4,0,?5,?5)",
            params![title, subtitle, scene_prompt, level.as_str(), now],
        ).map_err(db_err)?;
        conn.last_insert_rowid()
    };
    if !override_key.trim().is_empty() {
        let mut hidden = hidden_preset_ids(conn);
        if !hidden.iter().any(|h| h == override_key) {
            hidden.push(override_key.to_string());
            set_hidden_preset_ids(conn, &hidden)?;
        }
    }
    Ok(saved_id)
}

fn delete_user_scene(conn: &Connection, id: i64) -> Result<bool, Response> {
    let changed = conn.execute("DELETE FROM theater_user_scenes WHERE id=?1", [id]).map_err(db_err)?;
    Ok(changed > 0)
}

fn export_user_scenes(conn: &Connection) -> Vec<Value> {
    load_user_scenes(conn).iter().map(|sc| json!({
        "override_key": sc.override_key,
        "title": sc.title,
        "subtitle": sc.subtitle,
        "scene_prompt": sc.scene_prompt,
        "level": sc.level.as_str(),
        "min_stage": sc.min_stage,
    })).collect()
}

/// 保存自建/编辑场景。编辑扩展包场景口径：存为用户版本并隐藏插件原场景，
/// 插件包本身不动；卸载插件不影响用户版本，删用户版本原幕不恢复。
async fn theater_user_scene_save(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    let conn = state.conn()?;
    if load_character(&conn, id)?.is_none() {
        return Err(not_found("角色不存在。"));
    }
    let title = opt_str(&body, "title").map(|v| v.trim().to_string()).unwrap_or_default();
    let subtitle = opt_str(&body, "subtitle").map(|v| v.trim().to_string()).unwrap_or_default();
    let prompt = opt_str(&body, "prompt").map(|v| v.trim().to_string()).unwrap_or_default();
    if title.is_empty() {
        return Err(bad_request("先给这一个场景起个名字。"));
    }
    if prompt.is_empty() {
        return Err(bad_request("写一句场景设定，场景才能开始。"));
    }
    let level = match opt_str(&body, "level") {
        Some(l) if !l.trim().is_empty() => {
            Level::parse(&l).ok_or_else(|| bad_request("level 只能是 L0、L1 或 L2。"))?
        }
        _ => Level::L0,
    };
    let scene_id = opt_str(&body, "scene_id").map(|v| v.trim().to_string()).unwrap_or_default();
    let (user_id, override_key) = if let Some(rest) = scene_id.strip_prefix("user:") {
        (rest.parse::<i64>().ok(), String::new())
    } else if scene_id.is_empty() || scene_id == "card_opening" {
        (None, String::new())
    } else {
        // 只许编辑预设场景与扩展包场景；约会/解锁幕保持原样。
        let editable = scene_id.starts_with("plugin:")
            || find_scene(&scene_id).map(|sc| sc.category == "preset").unwrap_or(false);
        if !editable {
            return Err(bad_request("这一个场景不能编辑，约会和关系解锁的场景保持原样。"));
        }
        (None, scene_id.clone())
    };
    let saved = save_user_scene(&conn, user_id, &override_key, &title, &subtitle, &prompt, level)?;
    Ok(ok_json(json!({"ok": true, "scene_id": format!("user:{saved}")})))
}

/// 删除已保存身份（0.1.8）：只删身份本身，不影响已演场次记录。
async fn theater_persona_delete(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let conn = state.conn()?;
    conn.execute("DELETE FROM theater_personas WHERE id=?1", [id]).map_err(db_err)?;
    Ok(ok_json(json!({"ok": true})))
}

/// 身份管理（0.1.13）：「我」页统一增删改与绑定角色。
async fn theater_personas_list(State(state): State<Arc<AppState>>) -> ApiResult {
    let conn = state.conn()?;
    Ok(ok_json(json!({"personas": export_personas(&conn).0})))
}

/// 身份字段：gender/pronoun 用 Option 区分「没带」（更新时保留原值，
/// 旧客户端不误清）与「带空串」（清空未填）。gender 归一后存，
/// pronoun 截 20 字；description 即一句话设定。
fn persona_fields(
    body: &Value,
) -> Result<(String, String, i64, Option<String>, Option<String>), Response> {
    let name = truncate_chars(opt_str(body, "name").unwrap_or_default().trim(), 40);
    if name.is_empty() {
        return Err(bad_request("身份名字不能为空。"));
    }
    let desc = truncate_chars(opt_str(body, "description").unwrap_or_default().trim(), 300);
    let bound = body.get("bound_character_id").and_then(|v| v.as_i64()).unwrap_or(0).max(0);
    let gender = opt_str(body, "gender").map(|v| normalize_gender(&v).to_string());
    let pronoun = opt_str(body, "pronoun").map(|v| truncate_chars(v.trim(), 20));
    Ok((name, desc, bound, gender, pronoun))
}

async fn theater_persona_create(
    State(state): State<Arc<AppState>>,
    Json(body): Json<Value>,
) -> ApiResult {
    let (name, desc, bound, gender, pronoun) = persona_fields(&body)?;
    let conn = state.conn()?;
    if bound > 0 && load_character(&conn, bound)?.is_none() {
        return Err(bad_request("绑定的角色不存在。"));
    }
    conn.execute(
        "INSERT INTO theater_personas(name,description,gender,pronoun,created_at,last_used_at,bound_character_id) VALUES(?1,?2,?3,?4,?5,?5,?6)",
        params![name, desc, gender.unwrap_or_default(), pronoun.unwrap_or_default(), now_iso(), bound],
    ).map_err(db_err)?;
    Ok(ok_json(json!({"ok": true, "id": conn.last_insert_rowid()})))
}

async fn theater_persona_update(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    let (name, desc, bound, gender, pronoun) = persona_fields(&body)?;
    let conn = state.conn()?;
    if bound > 0 && load_character(&conn, bound)?.is_none() {
        return Err(bad_request("绑定的角色不存在。"));
    }
    // gender/pronoun 没带保留原值（COALESCE 参数为空时取原列），
    // 带了（含空串清空）按带的值写。
    let changed = conn.execute(
        "UPDATE theater_personas SET name=?1,description=?2,bound_character_id=?3,\
         gender=COALESCE(?4,gender),pronoun=COALESCE(?5,pronoun) WHERE id=?6",
        params![name, desc, bound, gender, pronoun, id],
    ).map_err(db_err)?;
    if changed == 0 {
        return Err(not_found("这个身份不存在。"));
    }
    Ok(ok_json(json!({"ok": true})))
}

/// 选场景页可见的场景：只过滤 category=preset 的已删场景，
/// 约会（date）与解锁（unlocked）场景永远不受删除影响。
fn visible_theater_scenes(hidden: &[String]) -> Vec<crate::domain::TheaterScene> {
    theater_scenes()
        .into_iter()
        .filter(|s| s.category != "preset" || !hidden.iter().any(|h| h == s.id))
        .collect()
}

/// 删除一个场景预设（0.0.19）：只许删 category=preset，约会/解锁幕拒绝。
async fn theater_preset_delete(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    let scene_id = opt_str(&body, "scene_id")
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .ok_or_else(|| bad_request("缺少 scene_id。"))?;
    let conn = state.conn()?;
    if let Some(rest) = scene_id.strip_prefix("user:") {
        if load_character(&conn, id)?.is_none() {
            return Err(not_found("角色不存在。"));
        }
        let user_id: i64 = rest.parse().map_err(|_| bad_request("这一个场景的标识不对。"))?;
        delete_user_scene(&conn, user_id)?;
        return Ok(ok_json(json!({
            "ok": true,
            "hidden_preset_count": hidden_preset_ids(&conn).len(),
        })));
    }
    // 预设场景与扩展包场景都可删（hidden 清单，升级/重装不复活）；
    // 约会/解锁幕不可删。扩展包场景用完整 id，旧清单的场景内 id 兼容。
    let plugin_scene = scene_id.starts_with("plugin:")
        && crate::plugins::parse_scene_full_id(&scene_id)
            .map(|(pid, key)| {
                crate::plugins::get_plugin(&conn, &pid)
                    .map(|pl| {
                        crate::plugins::scenes_of(&pl)
                            .iter()
                            .any(|sc| sc.scene_id == key)
                    })
                    .unwrap_or(false)
            })
            .unwrap_or(false);
    if !plugin_scene {
        let scene = find_scene(&scene_id)
            .ok_or_else(|| bad_request("没有这一个场景，换一个场景试试。"))?;
        if scene.category != "preset" {
            return Err(bad_request(
                "只有预设场景和扩展包场景可以删除，约会和关系解锁的场景不受影响。",
            ));
        }
    }
    if load_character(&conn, id)?.is_none() {
        return Err(not_found("角色不存在。"));
    }
    let mut hidden = hidden_preset_ids(&conn);
    if !hidden.iter().any(|h| h == &scene_id) {
        hidden.push(scene_id);
        set_hidden_preset_ids(&conn, &hidden)?;
    }
    Ok(ok_json(json!({
        "ok": true,
        "hidden_preset_count": hidden.len(),
    })))
}



/// 已保存的剧场身份（全局复用）。UI 列表只取最近 20 个；
/// 备份导出走 export_personas 全量，绝不能复用这里的 LIMIT（M2：
/// 身份超 20 个时备份会静默少人）。
fn list_personas(conn: &Connection) -> Vec<Value> {
    personas_query(conn, Some(20)).0
}

/// 备份导出专用：全部剧场身份无 LIMIT，返回 (身份, 读不出的行数)；
/// 整表失败记 ERROR 日志并计 1，不静默返回空表写进备份。
fn export_personas(conn: &Connection) -> (Vec<Value>, usize) {
    personas_query(conn, None)
}

fn personas_query(conn: &Connection, limit: Option<i64>) -> (Vec<Value>, usize) {
    let sql = match limit {
        Some(n) => format!(
            "SELECT CAST(id AS INTEGER),COALESCE(CAST(name AS TEXT),''),\
             COALESCE(CAST(description AS TEXT),''),COALESCE(CAST(bound_character_id AS INTEGER),0),\
             COALESCE((SELECT name FROM characters WHERE id=theater_personas.bound_character_id),''),\
             COALESCE(CAST(gender AS TEXT),''),COALESCE(CAST(pronoun AS TEXT),'') \
             FROM theater_personas \
             ORDER BY last_used_at DESC, CAST(id AS INTEGER) DESC LIMIT {n}"
        ),
        None => "SELECT CAST(id AS INTEGER),COALESCE(CAST(name AS TEXT),''),\
             COALESCE(CAST(description AS TEXT),''),COALESCE(CAST(bound_character_id AS INTEGER),0),\
             COALESCE((SELECT name FROM characters WHERE id=theater_personas.bound_character_id),''),\
             COALESCE(CAST(gender AS TEXT),''),COALESCE(CAST(pronoun AS TEXT),'') \
             FROM theater_personas \
             ORDER BY last_used_at DESC, CAST(id AS INTEGER) DESC"
            .to_string(),
    };
    let mut stmt = match conn.prepare(&sql) {
        Ok(s) => s,
        Err(e) => {
            log_conn_error(
                conn,
                "theater_personas.load",
                &format!("剧场身份整表查询失败：{e}"),
            );
            return (Vec::new(), 1);
        }
    };
    let mapped = match stmt.query_map([], |r| {
        let gender = normalize_gender(&r.get::<_, String>(5)?).to_string();
        let pronoun = effective_pronoun(&r.get::<_, String>(6)?, &gender);
        Ok(json!({
            "id": r.get::<_, i64>(0)?, "name": r.get::<_, String>(1)?,
            "description": r.get::<_, String>(2)?,
            "gender": gender,
            "pronoun": pronoun,
            "bound_character_id": r.get::<_, i64>(3)?,
            "bound_character_name": r.get::<_, String>(4)?,
        }))
    }) {
        Ok(m) => m,
        Err(e) => {
            log_conn_error(
                conn,
                "theater_personas.load",
                &format!("剧场身份整表查询失败：{e}"),
            );
            return (Vec::new(), 1);
        }
    };
    let mut personas = Vec::new();
    let mut skipped = 0usize;
    for row in mapped {
        match row {
            Ok(v) => personas.push(v),
            Err(_) => skipped += 1,
        }
    }
    if skipped > 0 {
        log_conn_error(
            conn,
            "theater_personas.load",
            &format!("有 {skipped} 条剧场身份读不出，已跳过"),
        );
    }
    (personas, skipped)
}

/// 解析本场身份：persona_id 优先，其次 persona_name/desc 新建并保存；
/// 空（name 为空）=没选身份，剧场按主身份走。所选身份带
/// gender/pronoun（persona_gender/persona_pronoun，兼容 gender/pronoun）。
fn resolve_persona(conn: &Connection, body: &Value) -> UserIdentity {
    if let Some(pid) = body.get("persona_id").and_then(|v| v.as_i64()) {
        if let Ok((name, desc, gender, pronoun)) = conn.query_row(
            "SELECT name,description,COALESCE(gender,''),COALESCE(pronoun,'') \
             FROM theater_personas WHERE id=?1", [pid],
            |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?, r.get::<_, String>(3)?))) {
            let _ = conn.execute("UPDATE theater_personas SET last_used_at=?1 WHERE id=?2", params![now_iso(), pid]);
            return UserIdentity::new(&name, &desc, &gender, &pronoun);
        }
    }
    let name = opt_str(body, "persona_name").unwrap_or_default().trim().to_string();
    if name.is_empty() { return UserIdentity::default(); }
    let name = truncate_chars(&name, 40);
    let desc = truncate_chars(opt_str(body, "persona_desc").unwrap_or_default().trim(), 300);
    let gender = opt_str(body, "persona_gender")
        .or_else(|| opt_str(body, "gender"))
        .unwrap_or_default();
    let pronoun = opt_str(body, "persona_pronoun")
        .or_else(|| opt_str(body, "pronoun"))
        .unwrap_or_default();
    let identity = UserIdentity::new(&name, &desc, &gender, &pronoun);
    // 0.1.13 临时身份：只用这一场，不进身份列表。
    if body.get("persona_temporary").and_then(|v| v.as_bool()).unwrap_or(false) {
        return identity;
    }
    let existing: Option<i64> = conn.query_row(
        "SELECT id FROM theater_personas WHERE name=?1 AND description=?2",
        params![name, desc], |r| r.get(0)).optional().ok().flatten();
    match existing {
        Some(pid) => {
            let _ = conn.execute("UPDATE theater_personas SET last_used_at=?1 WHERE id=?2", params![now_iso(), pid]);
            // 本场带了性别/代词而存量为空时补上，不覆盖已有设定。
            if !identity.gender.is_empty() || !identity.pronoun.is_empty() {
                let _ = conn.execute(
                    "UPDATE theater_personas SET \
                     gender=CASE WHEN COALESCE(gender,'')='' THEN ?1 ELSE gender END,\
                     pronoun=CASE WHEN COALESCE(pronoun,'')='' THEN ?2 ELSE pronoun END \
                     WHERE id=?3",
                    params![identity.gender, identity.pronoun, pid]);
            }
        }
        None => { let _ = conn.execute(
            "INSERT INTO theater_personas(name,description,gender,pronoun,created_at,last_used_at) VALUES(?1,?2,?3,?4,?5,?5)",
            params![name, desc, identity.gender, identity.pronoun, now_iso()]); }
    }
    identity
}

/// 卡自带状态字段（开场白+备选开场识别出的字段，保序去重）。
fn card_status_fields(c: &CharacterRow) -> Vec<(String, String)> {
    let mut out: Vec<(String, String)> = Vec::new();
    for text in std::iter::once(&c.theater_opening).chain(c.alternate_greetings.iter()) {
        for (label, value) in strip_status_bar(text).1 {
            if !out.iter().any(|(l, _)| l == &label) {
                out.push((label, value));
            }
        }
    }
    out
}

const DEFAULT_STATUS_LABELS: &[&str] = &["心情", "亲近", "场景", "衣着", "情绪", "亲密程度"];

/// 状态栏定版（0.1.1）：卡自带且识别成功用卡的、默认不生效；
/// 卡没有/识别不出显示默认。存量已种默认集的角色，识别到卡字段后
/// 撤掉默认集换卡的（只撤纯默认集，用户自建字段不动）。
/// 卡自带字段逐字段按 label+value 定级种入（S2），不再整批按种入幕 level。
fn ensure_default_status_fields(conn: &Connection, c: &CharacterRow, level: Level, title: &str) {
    let key = format!("default_status_seeded_{}", c.id);
    let existing = load_status_fields(conn, c.id);
    let card_fields = card_status_fields(c);
    // 剧场级状态字段只在剧场级内容对该角色可用时生成；没装时卡内 L2 字段
    // 不种入（记录在卡里，装回后进 L2 幕再补），默认集也不带剧场级字段。
    let theater_level_available = crate::plugins::theater_level_available_for(conn, c.id);
    let seedable_card_fields: Vec<(String, String)> = card_fields
        .iter()
        .filter(|(label, value)| {
            theater_level_available || status_field_level(label, value) != Level::L2
        })
        .cloned()
        .collect();
    if theater_level_available && level == Level::L2 && card_fields.is_empty() && !existing.is_empty() {
        // 装后进 L2 场景：按已装插件的剧场级状态模板补种缺失字段（已有不重复）。
        for plugin in crate::plugins::plugins_for_character(conn, c.id) {
            for template in crate::plugins::status_templates_of(&plugin) {
                for (label, value, lv) in &template.fields {
                    if *lv == Level::L2
                        && !existing.iter().any(|f| f.label.trim() == label.trim())
                    {
                        let _ = conn.execute(
                            "INSERT INTO status_fields(character_id,label,value,enabled,level,sort_order,created_at,updated_at) VALUES(?1,?2,?3,1,?4,?5,?6,?6)",
                            params![c.id, label, truncate_chars(value, STATUS_FIELD_VALUE_MAX),
                                lv.as_str(), existing.len() as i64, now_iso()]);
                    }
                }
            }
        }
    }
    if !existing.is_empty() {
        let pure_default = existing.iter()
            .all(|f| DEFAULT_STATUS_LABELS.contains(&f.label.trim()));
        let has_card_label = card_fields.iter()
            .any(|(l, _)| !DEFAULT_STATUS_LABELS.contains(&l.trim()));
        if pure_default && has_card_label && !seedable_card_fields.is_empty() {
            // 撤默认集，换卡自带字段（没装剧场级插件时 L2 卡字段不种）。
            let _ = conn.execute("DELETE FROM status_fields WHERE character_id=?1", [c.id]);
            for (i, (label, value)) in seedable_card_fields.iter().enumerate() {
                let _ = conn.execute(
                    "INSERT INTO status_fields(character_id,label,value,enabled,level,sort_order,created_at,updated_at) VALUES(?1,?2,?3,1,?4,?5,?6,?6)",
                    params![c.id, label, truncate_chars(value, STATUS_FIELD_VALUE_MAX),
                        status_field_level(label, value).as_str(), i as i64, now_iso()]);
            }
        }
        let _ = set_setting(conn, &key, "1");
        return;
    }
    if !seedable_card_fields.is_empty() {
        for (i, (label, value)) in seedable_card_fields.iter().enumerate() {
            let _ = conn.execute(
                "INSERT INTO status_fields(character_id,label,value,enabled,level,sort_order,created_at,updated_at) VALUES(?1,?2,?3,1,?4,?5,?6,?6)",
                params![c.id, label, truncate_chars(value, STATUS_FIELD_VALUE_MAX),
                    status_field_level(label, value).as_str(), i as i64, now_iso()]);
        }
        let _ = set_setting(conn, &key, "1");
        return;
    }
    if get_setting(conn, &key) == "1" { return; }
    let stage = effective_stage(c);
    let mood = if c.description.contains("开朗") || c.summary.contains("开朗") { "明亮，笑意藏不住" }
        else if c.description.contains("清冷") { "平静，带一点疏离" }
        else if stage >= 3 { "放松，在你面前不设防" } else { "有点紧张，又忍不住期待" };
    let closeness = format!("{}/100", (c.closeness * 100.0).round() as i64);
    let scene = if title.trim().is_empty() { "这一个场景的场景里".to_string() } else { format!("《{}》里", title.trim()) };
    let emotion = match level { Level::L2 => "心跳很快，呼吸发烫", Level::L1 => "心跳漏了一拍", Level::L0 => "自在，话比平时多" };
    let mut fields: Vec<(String, String, Level)> = vec![
        ("心情".to_string(), mood.to_string(), Level::L0),
        ("亲近".to_string(), closeness, Level::L0),
        ("场景".to_string(), scene, Level::L0),
        ("衣着".to_string(), "合身得体，和这一个场景相衬".to_string(), Level::L0),
        ("情绪".to_string(), emotion.to_string(), Level::L0),
    ];
    if level == Level::L2 && theater_level_available {
        // 剧场级字段来自已装插件的状态模板；无模板就不加，不内置兜底字段。
        for plugin in crate::plugins::plugins_for_character(conn, c.id) {
            for template in crate::plugins::status_templates_of(&plugin) {
                for (label, value, lv) in &template.fields {
                    if *lv == Level::L2
                        && !fields.iter().any(|(l, _, _)| l.trim() == label.trim())
                    {
                        fields.push((label.clone(), value.clone(), Level::L2));
                    }
                }
            }
        }
    }
    for (i, (label, value, lv)) in fields.iter().enumerate() {
        let _ = conn.execute(
            "INSERT INTO status_fields(character_id,label,value,enabled,level,sort_order,created_at,updated_at) VALUES(?1,?2,?3,1,?4,?5,?6,?6)",
            params![c.id, label, value,
                (*lv).max(status_field_level(label, value)).as_str(), i as i64, now_iso()]);
    }
    let _ = set_setting(conn, &key, "1");
}

/// 本场全部台词（续演/摘要用），坏行跳过并计数记日志。
fn theater_lines(conn: &Connection, character_id: i64, session_id: i64) -> Vec<(i64, String, String, String)> {
    let mut stmt = match conn.prepare(
        "SELECT id,role,content,created_at FROM messages WHERE character_id=?1 AND kind='theater' AND session_id=?2 ORDER BY id ASC",
    ) {
        Ok(s) => s,
        Err(e) => {
            log_conn_error(
                conn,
                "messages.load",
                &format!("剧场场次 id={session_id} 台词整表查询失败：{e}"),
            );
            return Vec::new();
        }
    };
    let mapped = match stmt.query_map(params![character_id, session_id], |r| {
        Ok((
            r.get::<_, i64>(0)?,
            r.get::<_, String>(1)?,
            r.get::<_, String>(2)?,
            r.get::<_, String>(3)?,
        ))
    }) {
        Ok(m) => m,
        Err(e) => {
            log_conn_error(
                conn,
                "messages.load",
                &format!("剧场场次 id={session_id} 台词整表查询失败：{e}"),
            );
            return Vec::new();
        }
    };
    let mut lines = Vec::new();
    let mut skipped = 0usize;
    for row in mapped {
        match row {
            Ok(v) => lines.push(v),
            Err(_) => skipped += 1,
        }
    }
    if skipped > 0 {
        log_conn_error(
            conn,
            "messages.load",
            &format!("剧场场次 id={session_id} 有 {skipped} 条台词读不出，已跳过"),
        );
    }
    lines
}

/// 摘要里角色台词的署名：用角色名，不写死「她：」（0.1.18）；
/// 角色读不出时退「TA」。
fn character_name_of(conn: &Connection, character_id: i64) -> String {
    conn.query_row(
        "SELECT COALESCE(CAST(name AS TEXT),'') FROM characters WHERE id=?1",
        [character_id], |r| r.get::<_, String>(0))
        .ok()
        .filter(|n| !n.trim().is_empty())
        .unwrap_or_else(|| "TA".to_string())
}

/// 长场摘要：超过 24 条时把早期剧情压成摘要存档，后续只带摘要+最近台词。
fn refresh_theater_summary(conn: &Connection, character_id: i64, session_id: i64) -> (String, i64) {
    let char_name = character_name_of(conn, character_id);
    let lines = theater_lines(conn, character_id, session_id);
    let (mut summary, mut upto) = conn.query_row(
        "SELECT COALESCE(summary,''),COALESCE(summary_upto_id,0) FROM theater_sessions WHERE id=?1",
        [session_id], |r| Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?)))
        .unwrap_or_default();
    if lines.len() > 24 {
        let cut = lines.len() - 16;
        let target_upto = lines[cut - 1].0;
        if target_upto > upto {
            let early: Vec<String> = lines.iter().filter(|(id, _, _, _)| *id > upto && *id <= target_upto)
                .map(|(_, role, content, _)| {
                    let who = if role == "user" { "对方" } else { char_name.as_str() };
                    format!("{who}：{}", truncate_chars(&strip_status_bar(content).0.replace('\n', " "), 120))
                }).collect();
            if !early.is_empty() {
                if !summary.is_empty() { summary.push('\n'); }
                summary.push_str(&early.join("\n"));
                summary = truncate_chars(&summary, 2000);
                upto = target_upto;
                let _ = conn.execute("UPDATE theater_sessions SET summary=?1, summary_upto_id=?2 WHERE id=?3",
                    params![summary, upto, session_id]);
            }
        }
    }
    (summary, upto)
}

/// 长篇摘要模型版（0.1.8）：后台模型把早期剧情压成连贯摘要；
/// 无密钥/调用失败/空摘要一律回退本地抽取式 refresh_theater_summary。
async fn refresh_theater_summary_model(state: &AppState, character_id: i64, session_id: i64) {
    let job = {
        let Ok(conn) = state.conn() else { return };
        let char_name = character_name_of(&conn, character_id);
        let lines = theater_lines(&conn, character_id, session_id);
        if lines.len() <= 24 {
            return;
        }
        let (summary, upto) = conn.query_row(
            "SELECT COALESCE(summary,''),COALESCE(summary_upto_id,0) FROM theater_sessions WHERE id=?1",
            [session_id], |r| Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?)))
            .unwrap_or_default();
        let cut = lines.len() - 16;
        let target_upto = lines[cut - 1].0;
        if target_upto <= upto {
            return;
        }
        let early: Vec<String> = lines.iter()
            .filter(|(id, _, _, _)| *id > upto && *id <= target_upto)
            .map(|(_, role, content, _)| {
                let who = if role == "user" { "对方" } else { char_name.as_str() };
                format!("{who}：{}", truncate_chars(&strip_status_bar(content).0.replace('\n', " "), 300))
            }).collect();
        if early.is_empty() {
            return;
        }
        let profiles = background_attempt_profiles(&conn);
        (summary, target_upto, early.join("\n"), profiles)
    };
    let (old_summary, target_upto, early_text, profiles) = job;
    let mut written = false;
    if !profiles.is_empty() {
        // 固定指令在前、剧情材料在后（提示词缓存口径）。
        let system = "你是剧情摘要员。把下面小剧场早期剧情压成一段连贯摘要：保留人物、地点、关键选择、关系变化与未解的钩子，第三人称，不续写、不评论，300字以内。只输出摘要本身。";
        let user = if old_summary.trim().is_empty() {
            format!("剧情：\n{early_text}")
        } else {
            format!("已有摘要：{}\n新增剧情：\n{early_text}\n请合并成一段新摘要。", truncate_chars(old_summary.trim(), 1000))
        };
        let messages = assemble_prompt(system, &[("user".to_string(), user)]);
        if let Ok(raw) = call_model_background(state, "theater.summary", &profiles, messages).await {
            let clean = truncate_chars(raw.trim(), 2000);
            if !clean.is_empty() {
                if let Ok(conn) = state.conn() {
                    // 只在游标未被推进时写入，防并发覆盖更新的摘要。
                    written = conn.execute(
                        "UPDATE theater_sessions SET summary=?1, summary_upto_id=?2 WHERE id=?3 AND COALESCE(summary_upto_id,0)<?2",
                        params![clean, target_upto, session_id],
                    ).map(|n| n > 0).unwrap_or(false);
                }
            }
        }
    }
    if !written {
        if let Ok(conn) = state.conn() {
            let _ = refresh_theater_summary(&conn, character_id, session_id);
        }
    }
}

/// 单个开场白的选场景预览（S6）：按原文内容定级，level_lock_reason_for
/// 判定锁定时 preview 遮蔽为解锁提示并标 locked:true，否则明文预览
/// （剥状态段、展开宏、截 60 字）locked:false。主开场与备选同理。
#[allow(clippy::too_many_arguments)]
fn greeting_preview_value(
    index: usize,
    raw: &str,
    user_name: &str,
    char_name: &str,
    tl_global: bool,
    tl_char: bool,
    theater_level_available: bool,
) -> Value {
    let level = classify_content_level(raw);
    let locked = level_lock_reason_for(
        level, tl_global, tl_char, theater_level_available,
    )
    .is_some();
    let preview = if locked {
        if theater_level_available {
            "开场白含剧场级内容，解锁后可见".to_string()
        } else {
            "含剧场级内容".to_string()
        }
    } else {
        truncate_chars(
            strip_status_bar(&expand_macros(raw, user_name, char_name)).0.trim(),
            60,
        )
    };
    json!({"index": index, "preview": preview, "locked": locked})
}


/// 已勾选生效的插件词包注入文本：按词包声明的分级过滤，
/// 与世界书同口径（L2 词包只进剧场级场景，日常永不注入）。
fn plugin_pack_context(
    conn: &Connection,
    character_id: i64,
    allowed: &dyn Fn(Level) -> bool,
    theater: bool,
    user_name: &str,
    char_name: &str,
) -> String {
    let mut out = String::new();
    for plugin in crate::plugins::plugins_for_character(conn, character_id) {
        for pack in crate::plugins::enabled_packs_of(&plugin) {
            if !allowed(pack.level) { continue; }
            if pack.level == Level::L2 && !theater { continue; }
            if pack.kind != "instruction" && pack.kind != "style" { continue; }
            out.push_str(&format!(
                "【插件词包·{}】{}\n",
                pack.name,
                truncate_chars(&expand_macros(pack.content.trim(), user_name, char_name), 4000)
            ));
        }
    }
    out
}


/// 生活扩展第二批生效上下文（0.1.12）：节日仪式（临近/当天）、
/// 成长路线（当前阶段变化）、称呼语气（语气+阶段称呼，未手动
/// 设置称呼时才覆盖）、记忆性格（说明文本）。日常与剧场共用，
/// 都是日常向内容，不带分级。
fn life_pack_context(
    conn: &Connection,
    c: &CharacterRow,
    local_time: Option<&str>,
    user_name: &str,
) -> String {
    let mut out = String::new();
    let (_, month, day) = resolve_local_date(local_time);
    for f in crate::plugins::festivals_for_character(conn, c.id, month, day) {
        let when = if f.days_until == 0 {
            "今天".to_string()
        } else {
            format!("还有 {} 天", f.days_until)
        };
        out.push_str(&format!(
            "【节日·{}】{when}是{}。{}自然带过、带一点仪式感，不要像报日历一样念。\n",
            f.name, f.name,
            if f.text.trim().is_empty() { String::new() }
            else { format!("{}。", expand_macros(f.text.trim(), user_name, &c.name)) },
        ));
    }
    let stage = effective_stage(c);
    if let Some(route) =
        crate::plugins::growth_route_for_character(conn, c.id, stage, c.closeness)
    {
        if let Some(current) = &route.current {
            out.push_str(&format!(
                "【成长路线·{}】你们现在在「{}」这一段。{}\n",
                route.route_name, current.name,
                expand_macros(current.change.trim(), user_name, &c.name),
            ));
            if !current.address_term.trim().is_empty()
                && address_stage_slots(c).iter().all(|s| s.is_empty())
            {
                out.push_str(&format!(
                    "这一段里你称呼对方为「{}」。\n", current.address_term.trim()));
            }
        }
    }
    if let Some(tone) = crate::plugins::tone_pack_for_character(conn, c.id, stage) {
        if !tone.tone.trim().is_empty() {
            out.push_str(&format!(
                "【称呼语气·{}】{}\n", tone.name,
                truncate_chars(&expand_macros(tone.tone.trim(), user_name, &c.name), 1000),
            ));
        }
        if !tone.address_term.trim().is_empty()
            && address_stage_slots(c).iter().all(|s| s.is_empty())
        {
            out.push_str(&format!(
                "你称呼对方为「{}」，自然带出来，不用每句都喊。\n",
                tone.address_term.trim()));
        }
    }
    if let Some(traits) = crate::plugins::memory_traits_for_character(conn, c.id) {
        if !traits.description.trim().is_empty() {
            out.push_str(&format!(
                "【记忆性格·{}】{}\n", traits.name,
                truncate_chars(&expand_macros(
                    traits.description.trim(), user_name, &c.name), 500),
            ));
        }
    }
    out
}

fn plugin_summary_json(conn: &Connection, p: &crate::plugins::InstalledPlugin) -> Value {
    // 全部角色 + 该插件对每位角色的启用状态（管理页逐角色开关）。
    let mut characters = Vec::new();
    if let Ok(mut stmt) = conn.prepare(
        "SELECT CAST(id AS INTEGER),COALESCE(CAST(name AS TEXT),'') FROM characters ORDER BY CAST(id AS INTEGER) ASC",
    ) {
        if let Ok(rows) = stmt.query_map([], |r| {
            Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?))
        }) {
            for (cid, name) in rows.flatten() {
                characters.push(json!({
                    "character_id": cid,
                    "name": name,
                    "enabled": crate::plugins::plugin_enabled_for_plugin(conn, p, cid),
                    // 0.2.0：范围外 TA 界面不列开关（后端也会拒绝启用）。
                    "in_scope": crate::plugins::plugin_in_scope(conn, p, cid),
                }));
            }
        }
    }
    json!({
        "id": p.id,
        "name": p.name,
        "version": p.version,
        // 0.2.0：author 优先签名作者，其次包声明作者；两者分开给。
        "author": if p.signature_author.is_empty() { &p.author } else { &p.signature_author },
        "package_author": p.author,
        "signature_author": p.signature_author,
        "signature_status": p.signature_status,
        "applies_to": p.applies_to,
        "category": crate::plugins::package_category(&p.manifest),
        "categories": crate::plugins::package_categories(&p.manifest),
        "description": p.description,
        "counts": crate::plugins::content_counts(&p.manifest),
        "rules": p.manifest.get("contents")
            .and_then(|c| c.get("rule_pack"))
            .and_then(|rp| rp.get("rules")).cloned().unwrap_or_else(|| json!([])),
        "instructions": crate::plugins::instruction_items(&p.manifest),
        "enabled_instructions": p.enabled_instructions,
        // 0.1.15：主题/随机事件明细随插件列表下发，前端读 manifest
        // 口径即可渲染/预览，不新增路由；按角色启用看 characters。
        // 主题 background_image 相对路径原样下发（旧包只有
        // background.path 时补齐同值字段，前端统一读 background_image）。
        "themes": themes_json_for_plugin(p),
        "random_events": p.manifest.get("contents")
            .and_then(|c| c.get("random_events")).cloned().unwrap_or_else(|| json!([])),
        "personality_templates": p.manifest.get("contents")
            .and_then(|c| c.get("personality_templates")).cloned().unwrap_or_else(|| json!([])),
        "status_field_templates": p.manifest.get("contents")
            .and_then(|c| c.get("status_field_templates")).cloned().unwrap_or_else(|| json!([])),
        "characters": characters,
        "attachment_count": crate::plugins::attachment_count(conn, &p.id),
        // 附件相对路径清单（原样，不带字节）：前端按路径经
        // GET /plugins/:id/attachment?path=... 取主题背景图等。
        "attachments": crate::plugins::attachment_paths(conn, &p.id),
        "installed_at": p.installed_at,
        "updated_at": p.updated_at,
    })
}

/// 主题明细下发：每套补齐 background_image（相对路径原样）。
fn themes_json_for_plugin(p: &crate::plugins::InstalledPlugin) -> Value {
    let mut themes = p.manifest.get("contents")
        .and_then(|c| c.get("themes")).cloned().unwrap_or_else(|| json!([]));
    if let Some(arr) = themes.as_array_mut() {
        for theme in arr.iter_mut() {
            let has_image = theme.get("background_image")
                .and_then(|v| v.as_str()).map(|v| !v.trim().is_empty())
                .unwrap_or(false);
            if !has_image && theme["background"]["type"] == "image" {
                let path = theme["background"]["path"].clone();
                if let Some(obj) = theme.as_object_mut() {
                    obj.insert("background_image".to_string(), path);
                }
            }
        }
    }
    themes
}

async fn list_plugins_handler(
    State(state): State<Arc<AppState>>,
    Query(query): Query<HashMap<String, String>>,
) -> ApiResult {
    let conn = state.conn()?;
    let (plugins, skipped) = crate::plugins::list_plugins(&conn);
    if skipped > 0 {
        app_log(&state.db_path, "ERROR", "plugins.load",
            &format!("有 {skipped} 个已装插件读不出，已跳过"));
    }
    if summary_requested(&query) {
        // 瘦身版（0.1.17）：只回计数与必要字段，不带主题/词包/
        // 随机事件明细与逐角色开关表，「我」页看数量够用。
        let character_total: i64 = conn.query_row(
            "SELECT COUNT(*) FROM characters", [], |r| r.get(0)).unwrap_or(0);
        let character_ids: Vec<i64> = {
            let mut ids = Vec::new();
            if let Ok(mut stmt) = conn.prepare(
                "SELECT CAST(id AS INTEGER) FROM characters ORDER BY CAST(id AS INTEGER) ASC",
            ) {
                if let Ok(rows) = stmt.query_map([], |r| r.get::<_, i64>(0)) {
                    ids = rows.flatten().collect();
                }
            }
            ids
        };
        let items: Vec<Value> = plugins.iter().map(|p| {
            // 0.2.0：启用数按 applies_to 判定（selected 缺行=关，
            // character_packages 只数范围内的），不再一律缺行算开。
            let enabled_count = character_ids.iter()
                .filter(|cid| crate::plugins::plugin_enabled_for_plugin(&conn, p, **cid))
                .count() as i64;
            json!({
                "id": p.id,
                "name": p.name,
                "version": p.version,
                "author": if p.signature_author.is_empty() { &p.author } else { &p.signature_author },
                "package_author": p.author,
                "signature_author": p.signature_author,
                "signature_status": p.signature_status,
                "applies_to": p.applies_to,
                "category": crate::plugins::package_category(&p.manifest),
                "categories": crate::plugins::package_categories(&p.manifest),
                "counts": crate::plugins::content_counts(&p.manifest),
                "attachment_count": crate::plugins::attachment_count(&conn, &p.id),
                "enabled_character_count": enabled_count,
                "character_count": character_total,
                "installed_at": p.installed_at,
                "updated_at": p.updated_at,
            })
        }).collect();
        return Ok(ok_json(json!({
            "summary": true,
            "total": items.len(),
            "plugins": items,
            "skipped": skipped,
        })));
    }
    Ok(ok_json(json!({
        "plugins": plugins.iter().map(|p| plugin_summary_json(&conn, p)).collect::<Vec<_>>(),
        "skipped": skipped,
    })))
}

fn plugin_package_of(body: &Value) -> Value {
    body.get("package").cloned().unwrap_or_else(|| body.clone())
}

/// zip 附件（0.1.9）：请求带 attachments 字段才整包替换附件；
/// JSON 导入不带该字段，保留已有附件不动。校验失败整份拒绝。
fn plugin_attachments_of(
    body: &Value,
) -> Result<Option<Vec<crate::plugins::PluginAttachment>>, Response> {
    match body.get("attachments") {
        None => Ok(None),
        Some(v) => crate::plugins::validate_attachments(v)
            .map(Some)
            .map_err(|m| bad_request(&m)),
    }
}

// ---------- 角色扩展（0.1.10 扩展包线第一批） ----------
// 原生角色包 v1（转换工具输出）：zip 内 manifest.json + checksums.json
// + 可选 avatar。前端解包后把 manifest 原文与校验表送来，后端复算
// SHA-256 指纹、校验格式/版本/上限，预览不落库；确认后创建新 TA，
// 绝不覆盖已养成 TA，角色扩展不进普通已装扩展列表。

fn sha256_hex(data: &[u8]) -> String {
    crate::plugins::sha256_hex(data)
}
fn ext_str<'a>(v: &'a Value, key: &str) -> &'a str {
    v.get(key).and_then(|x| x.as_str()).unwrap_or("")
}
fn ext_arr<'a>(v: &'a Value, key: &str) -> &'a [Value] {
    v.get(key).and_then(|x| x.as_array()).map(|a| a.as_slice()).unwrap_or(&[])
}
fn ext_level(v: &Value) -> &'static str {
    match ext_str(v, "level") {
        "L1" => "L1",
        "L2" => "L2",
        _ => "L0",
    }
}

/// 角色扩展整包校验：任一不过整包拒绝（中文原因），不静默截断、不导一半。
/// 返回 (manifest, 头像字节)。
fn validate_character_extension(body: &Value) -> Result<(Value, Option<Vec<u8>>), String> {
    let raw = body.get("manifest_raw").and_then(|v| v.as_str())
        .ok_or("缺少角色包内容，请重新选择角色包文件。")?;
    if raw.len() > 20 * 1024 * 1024 {
        return Err("这个角色包太大了（超过 25MB 上限），已拒绝导入。".into());
    }
    let m: Value = serde_json::from_str(raw)
        .map_err(|_| "这个角色包已损坏（manifest 读不出来），已拒绝导入。".to_string())?;
    // 0.1.16 改名：新标识 chaoshou-extension 与旧 tazai-extension 都认，旧包照常导入。
    if !["chaoshou-extension", "tazai-extension"].contains(&ext_str(&m, "format")) {
        return Err("这不是《朝守暮候》扩展包，已拒绝导入。".into());
    }
    let version = m.get("format_version").and_then(|v| v.as_i64()).unwrap_or(-1);
    if version > 1 {
        return Err("这个角色包版本太新，请先升级《朝守暮候》再导入。".into());
    }
    if version != 1 {
        return Err("这个角色包格式版本不对，已拒绝导入。".into());
    }
    if ext_str(&m, "package_type") != "character" {
        return Err("这不是角色扩展包，已拒绝导入。".into());
    }
    if ext_str(&m, "package_id").trim().is_empty() {
        return Err("这个角色包缺少包编号，已拒绝导入。".into());
    }
    // 0.2.0 混合格式：manifest 顶层 markdown 引用 MD 内容文件
    // （人设/日常/剧场规则/世界书/开场/初始记忆），展开后走同一
    // 套校验；验章对象是原始 manifest + MD 指纹。旧包无引用不变。
    let markdown_files = crate::plugins::parse_markdown_files(body)?;
    let original_manifest = m.clone();
    let mut m = m;
    let (md_fingerprints, _md_warnings) =
        crate::plugins::expand_character_markdown(&mut m, &markdown_files)?;
    let signature_info =
        crate::plugins::verify_signature(&original_manifest, &md_fingerprints);
    // 初始记忆（0.2.0）：限条数/长度，超限整包拒绝；规范化后
    // 写回 manifest，预览明细与入住落库共用同一份。
    let initial_memories = crate::plugins::validate_initial_memories(&m)?;
    if !initial_memories.is_empty() {
        m["character"]["initial_memories"] = json!(initial_memories);
    }
    m["signature_status"] = json!(signature_info.status);
    if !signature_info.author.is_empty() {
        m["signature_author"] = json!(signature_info.author);
    }
    let character = m.get("character").cloned().unwrap_or(Value::Null);
    if ext_str(&character, "name").trim().is_empty() {
        return Err("这个角色包没有角色名，已拒绝导入。".into());
    }
    if let Some(age) = character.get("age").and_then(|v| v.as_i64()) {
        if !(0..=150).contains(&age) {
            return Err("这个角色包的年龄不合理，已拒绝导入。".into());
        }
    }
    let persona = m.get("daily_persona").map(|v| ext_str(v, "text")).unwrap_or("");
    if persona.trim().is_empty() {
        return Err("这个角色包的日常人设是空的，核心缺失，已拒绝导入。".into());
    }
    let original_creation = m.get("source")
        .and_then(|s| s.get("original_creation")).and_then(|v| v.as_bool()).unwrap_or(false);
    match m.get("core_anchors") {
        Some(Value::Array(a)) => {
            if a.is_empty() && !original_creation {
                return Err("这个角色包缺少核心原文锚点，核心可能已丢失，已拒绝导入。".into());
            }
        }
        _ => return Err("这个角色包缺少核心原文锚点，已拒绝导入。".into()),
    }
    let world = ext_arr(&m, "world_book");
    if world.len() > 500 {
        return Err("这个角色包世界书超过 500 条上限，已拒绝导入。".into());
    }
    for e in world {
        if ext_str(e, "content").chars().count() > 20_000 {
            return Err("这个角色包有世界书条目超过 20000 字上限，已拒绝导入。".into());
        }
    }
    let theater = m.get("theater").cloned().unwrap_or(Value::Null);
    // 0.1.14：开场上限 20→100，与备选开场上限对齐；28 条这类真实卡
    // 不再被截断丢进锚点，完整保留进开场列表可逐条选/编辑/删除。
    if ext_arr(&theater, "openings").len() > 100 {
        return Err("这个角色包开场白超过 100 条上限，已拒绝导入。".into());
    }
    if ext_arr(&theater, "status_fields").len() > 100
        || ext_arr(&theater, "regex_rules").len() > 200 {
        return Err("这个角色包状态字段或正则条数超限，已拒绝导入。".into());
    }
    // 指纹校验：checksums 必需，manifest 与头像逐一对。
    let checksums = body.get("checksums")
        .ok_or("这个角色包缺少校验文件 checksums.json，已拒绝导入。")?;
    if ext_str(checksums, "algorithm") != "SHA-256" {
        return Err("这个角色包校验方式不对，已拒绝导入。".into());
    }
    let files = checksums.get("files")
        .ok_or("这个角色包校验文件不完整，已拒绝导入。")?;
    let manifest_hash = files.get("manifest.json").and_then(|v| v.as_str()).unwrap_or("");
    if manifest_hash.to_lowercase() != sha256_hex(raw.as_bytes()) {
        return Err("这个角色包指纹对不上，文件可能已损坏，已拒绝导入。".into());
    }
    // 0.2.0：被引用的 MD 文件必须在 checksums 里逐一对指纹。
    for (path, hex) in &md_fingerprints {
        let want = files.get(path).and_then(|v| v.as_str()).unwrap_or("");
        if want.to_lowercase() != *hex {
            return Err(format!(
                "这个角色包的 MD 文件「{path}」指纹对不上或校验文件没覆盖它，已拒绝导入。"
            ));
        }
    }
    let avatar_name = character.get("avatar").and_then(|v| v.as_str()).unwrap_or("");
    let avatar_b64 = body.get("avatar_base64").and_then(|v| v.as_str()).unwrap_or("");
    let avatar = if avatar_b64.is_empty() {
        if !avatar_name.is_empty() {
            return Err("这个角色包声明有头像但包里缺头像文件，已拒绝导入。".into());
        }
        None
    } else {
        let bytes = base64_decode(avatar_b64)
            .ok_or("这个角色包的头像读不出来，已拒绝导入。")?;
        if bytes.len() > 2 * 1024 * 1024 {
            return Err("这个角色包头像超过 2MB 上限，已拒绝导入。".into());
        }
        if avatar_image_mime(&bytes).is_none() {
            return Err("这个角色包的头像不是图片，已拒绝导入。".into());
        }
        let name = if avatar_name.is_empty() { "avatar.png" } else { avatar_name };
        let want = files.get(name).and_then(|v| v.as_str()).unwrap_or("");
        if want.to_lowercase() != sha256_hex(&bytes) {
            return Err("这个角色包头像指纹对不上，文件可能已损坏，已拒绝导入。".into());
        }
        Some(bytes)
    };
    Ok((m, avatar))
}

fn character_extension_preview_json(conn: &Connection, m: &Value) -> Value {
    let character = m.get("character").cloned().unwrap_or(Value::Null);
    let theater = m.get("theater").cloned().unwrap_or(Value::Null);
    let report = m.get("conversion_report").cloned().unwrap_or(Value::Null);
    let package_id = ext_str(m, "package_id");
    let source_sha = m.get("source").map(|s| ext_str(s, "sha256")).unwrap_or("");
    let duplicate: Option<(i64, String)> = conn.query_row(
        "SELECT ce.character_id, c.name FROM character_extensions ce \
         JOIN characters c ON c.id = ce.character_id \
         WHERE ce.package_id = ?1 OR (?2 <> '' AND ce.source_sha256 = ?2) LIMIT 1",
        params![package_id, source_sha],
        |r| Ok((r.get(0)?, r.get(1)?)),
    ).optional().ok().flatten();
    json!({
        "package_type": "character",
        "package_id": package_id,
        "name": ext_str(&character, "name"),
        "gender": normalize_gender(ext_str(&character, "gender")),
        "age": character.get("age").cloned().unwrap_or(Value::Null),
        "summary": ext_str(&character, "summary"),
        "has_avatar": character.get("avatar").map(|v| !v.is_null()).unwrap_or(false),
        "multi_character": character.get("source_is_multi_character")
            .and_then(|v| v.as_bool()).unwrap_or(false),
        "other_characters": character.get("other_characters").cloned().unwrap_or(json!([])),
        "persona_chars": m.get("daily_persona").map(|v| ext_str(v, "text").chars().count()).unwrap_or(0),
        "life_chars": m.get("daily_life").map(|v| ext_str(v, "text").chars().count()).unwrap_or(0),
        "world_book_count": ext_arr(m, "world_book").len(),
        "opening_count": ext_arr(&theater, "openings").len(),
        "status_fields": ext_arr(&theater, "status_fields").iter()
            .map(|f| json!({"label": ext_str(f, "label"), "level": ext_level(f)})).collect::<Vec<_>>(),
        "regex_count": ext_arr(&theater, "regex_rules").len(),
        "theater_rules_chars": theater.get("rules")
            .map(|v| ext_str(v, "text").chars().count()).unwrap_or(0),
        "theater_level": ext_str(&theater, "level"),
        "relationship_suggestion": m.get("relationship_start")
            .map(|r| ext_str(r, "type_suggestion")).unwrap_or(""),
        "address_term_suggestion": m.get("relationship_start")
            .map(|r| ext_str(r, "address_term_suggestion")).unwrap_or(""),
        "met_days_suggestion": m.get("relationship_start")
            .and_then(|r| r.get("met_days_suggestion")).cloned().unwrap_or(Value::Null),
        // 0.2.0：初始记忆明细 + 作者签名状态/作者随预览下发。
        "initial_memories": m.get("character")
            .and_then(|c| c.get("initial_memories")).cloned().unwrap_or_else(|| json!([])),
        "signature_status": m.get("signature_status").cloned()
            .unwrap_or_else(|| json!("unsigned")),
        "signature_author": ext_str(m, "signature_author"),
        "author": if ext_str(m, "signature_author").is_empty() {
            ext_str(m, "author")
        } else {
            ext_str(m, "signature_author")
        },
        // 记性性格档位：manifest 的 memory_tier/memory_personality
        // 兼容读取，没写均衡（预览明示，入住落库）。
        "memory_tier": manifest_memory_tier(m),
        "core_anchor_count": ext_arr(m, "core_anchors").len(),
        "coverage": report.get("coverage").cloned().unwrap_or(Value::Null),
        "dropped": report.get("dropped").cloned().unwrap_or(json!([])),
        "unsupported": report.get("unsupported").cloned().unwrap_or(json!([])),
        "warnings": report.get("warnings").cloned().unwrap_or(json!([])),
        "duplicate": duplicate.map(|(id, name)| json!({"character_id": id, "name": name})),
    })
}

/// 分层查看（0.1.11）：各层字数/来源/实际注入与未带部分、锚点与报告回查。
/// 旧角色（无分层）返回 has_layers=false 与合并设定字数，不假装分层。
async fn get_character_layers(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let conn = state.conn()?;
    let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
    let (manifest, sig_status, sig_author): (Value, String, String) = conn.query_row(
        "SELECT manifest_json,COALESCE(signature_status,'unsigned'),\
         COALESCE(signature_author,'') FROM character_extensions WHERE character_id=?1",
        [id], |r| Ok((
            r.get::<_, String>(0)?,
            r.get::<_, String>(1)?,
            r.get::<_, String>(2)?,
        )),
    ).optional().ok().flatten()
        .map(|(raw, st, au)| (
            serde_json::from_str(&raw).unwrap_or(Value::Null), st, au,
        ))
        .unwrap_or((Value::Null, "unsigned".to_string(), String::new()));
    let labels = [
        ("daily_persona", "日常人设", LAYER_PERSONA_CAP),
        ("daily_life", "TA的日常", LAYER_LIFE_CAP),
        ("theater_rules", "剧场规则", LAYER_RULES_CAP),
    ];
    let layers: Vec<Value> = labels.iter().map(|(key, label, cap)| {
        let row = c.layers.iter().find(|(k, _, _, _)| k == key);
        let text = row.map(|(_, t, _, _)| t.clone()).unwrap_or_default();
        json!({
            "key": key, "label": label, "text": text,
            "chars": text.chars().count(), "cap": cap,
            "source_kind": row.map(|(_, _, s, _)| s.clone()).unwrap_or_default(),
            "enabled": row.map(|(_, _, _, e)| *e).unwrap_or(true),
            "editable": true,
        })
    }).collect();
    let carried = |key: &str, cap: usize| -> usize {
        layer_text(&c, key).map(|t| t.trim().chars().count().min(cap)).unwrap_or(0)
    };
    let daily_parts = json!([
        {"label": "日常人设", "chars": carried("daily_persona", LAYER_PERSONA_CAP)},
        {"label": "TA的日常", "chars": carried("daily_life", LAYER_LIFE_CAP)},
    ]);
    let theater_carried = if layer_enabled(&c, "theater_rules") {
        carried("theater_rules", LAYER_RULES_CAP)
    } else { 0 };
    Ok(ok_json(json!({
        // 0.2.0：角色包作者签名状态/作者（入住时验章落列）。
        "signature_status": sig_status,
        "signature_author": sig_author,
        "author": sig_author,
        "has_layers": !c.layers.is_empty(),
        "description_chars": c.description.chars().count(),
        "layers": layers,
        "anchors": manifest.get("core_anchors").cloned().unwrap_or(json!([])),
        "report": manifest.get("conversion_report").cloned().unwrap_or(Value::Null),
        "source": manifest.get("source").cloned().unwrap_or(Value::Null),
        "relationship_start": manifest.get("relationship_start").cloned().unwrap_or(Value::Null),
        "unknown_extensions": manifest.get("extensions").cloned().unwrap_or(json!({})),
        "world_book_count": ext_arr(&manifest, "world_book").len(),
        "opening_count": ext_arr(
            &manifest.get("theater").cloned().unwrap_or(Value::Null), "openings").len(),
        "injection": {
            "daily_chars": carried("daily_persona", LAYER_PERSONA_CAP)
                + carried("daily_life", LAYER_LIFE_CAP),
            "daily_parts": daily_parts,
            "daily_not_carried": ["剧场规则", "核心原文锚点", "转换报告"],
            "theater_chars": theater_carried,
            "theater_parts": [{"label": "剧场规则", "chars": theater_carried}],
            "theater_not_carried": ["日常人设长文", "TA的日常", "核心原文锚点", "转换报告"],
        },
    })))
}

/// 分层编辑：改完标手改；人设/日常同步回合并设定（兼容旧读取与备份），
/// 剧场规则同步剧场提示词；可单独开关剧场规则。
async fn put_character_layer(
    State(state): State<Arc<AppState>>,
    AxumPath((id, key)): AxumPath<(i64, String)>,
    Json(body): Json<Value>,
) -> ApiResult {
    if !["daily_persona", "daily_life", "theater_rules"].contains(&key.as_str()) {
        return Err(bad_request("这一层不能编辑。"));
    }
    let conn = state.conn()?;
    let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
    if c.layers.is_empty() {
        return Err(bad_request("这位 TA 还没有分层设定，先在角色资料里改合并设定。"));
    }
    let text = opt_str(&body, "text")
        .map(|t| truncate_chars(t.trim(), 30_000))
        .unwrap_or_else(|| layer_text(&c, &key).unwrap_or("").to_string());
    let enabled = opt_bool(&body, "enabled")
        .unwrap_or_else(|| layer_enabled(&c, &key));
    conn.execute(
        "INSERT INTO character_layers(character_id,layer_key,text,source_kind,enabled,updated_at) \
         VALUES(?1,?2,?3,'user_edited',?4,?5) \
         ON CONFLICT(character_id,layer_key) DO UPDATE SET \
         text=excluded.text,source_kind='user_edited',enabled=excluded.enabled,\
         updated_at=excluded.updated_at",
        params![id, key, text, enabled as i64, now_iso()],
    ).map_err(db_err)?;
    // 同步兼容字段。
    let c2 = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
    let persona = layer_text(&c2, "daily_persona").unwrap_or("").trim().to_string();
    let life = layer_text(&c2, "daily_life").unwrap_or("").trim().to_string();
    let description = if life.is_empty() { persona } else {
        format!("{persona}\n\n【TA的日常】\n{life}")
    };
    conn.execute("UPDATE characters SET description=?1 WHERE id=?2",
        params![description, id]).map_err(db_err)?;
    if key == "theater_rules" {
        let rules = if enabled { text.trim().to_string() } else { String::new() };
        conn.execute("UPDATE characters SET theater_prompt=?1 WHERE id=?2",
            params![rules, id]).map_err(db_err)?;
    }
    get_character_layers(State(state), AxumPath(id)).await
}

async fn character_extension_preview(
    State(state): State<Arc<AppState>>,
    Json(body): Json<Value>,
) -> ApiResult {
    let (m, _avatar) = validate_character_extension(&body).map_err(|e| {
        app_log(&state.db_path, "WARN", "extensions.character.preview", &e);
        bad_request(&e)
    })?;
    let conn = state.conn()?;
    Ok(ok_json(character_extension_preview_json(&conn, &m)))
}

/// 确认入住：单事务创建新 TA + 世界书/状态/正则/来源记录。
/// 剧场规则/状态规则/简单正则默认关，勾选才生效；重复导入也只新建。
async fn character_extension_install(
    State(state): State<Arc<AppState>>,
    Json(body): Json<Value>,
) -> ApiResult {
    let (m, avatar) = validate_character_extension(&body).map_err(|e| bad_request(&e))?;
    let character = m.get("character").cloned().unwrap_or(Value::Null);
    let theater = m.get("theater").cloned().unwrap_or(Value::Null);
    let persona = m.get("daily_persona").map(|v| ext_str(v, "text")).unwrap_or("").trim().to_string();
    let life = m.get("daily_life").map(|v| ext_str(v, "text")).unwrap_or("").trim().to_string();
    let description = if life.is_empty() {
        persona.clone()
    } else {
        format!("{persona}\n\n【TA的日常】\n{life}")
    };
    let openings: Vec<String> = ext_arr(&theater, "openings").iter()
        .map(|o| ext_str(o, "content").trim().to_string())
        .filter(|s| !s.is_empty()).collect();
    let relationship = opt_str(&body, "relationship")
        .filter(|s| !s.trim().is_empty())
        .or_else(|| m.get("relationship_start")
            .map(|r| ext_str(r, "type_suggestion").to_string())
            .filter(|s| !s.trim().is_empty()))
        .unwrap_or_else(|| "陌生人".into());
    // 0.1.15 入住时可选模式，先校验再开事务。
    let mode_input = mode_input_of(&body, None)?;
    // 记性档位随包入住（manifest 声明），确认页带了以确认页为准。
    let memory_tier = match parse_memory_tier_field(&body)? {
        Some(tier) => Some(tier),
        None => Some(manifest_memory_tier(&m).to_string()),
    };
    let enable_rules = opt_bool(&body, "enable_theater_rules").unwrap_or(false);
    let enable_status = opt_bool(&body, "enable_status_fields").unwrap_or(false);
    let enable_regex = opt_bool(&body, "enable_regex_rules").unwrap_or(false);

    let mut conn = state.conn()?;
    let tx = conn.transaction()
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    let summary_raw = ext_str(&character, "summary").trim().to_string();
    let summary = if summary_raw.is_empty() {
        first_sentence_summary(&description)
    } else { summary_raw };
    // 顶层 gender 是用户确认值（含空=未知），覆盖包内性别。
    let gender_input = confirmed_gender(&body, ext_str(&character, "gender"));
    let id = insert_character(
        &tx,
        ext_str(&character, "name").trim(),
        character.get("age").and_then(|v| v.as_i64()),
        &summary,
        &description,
        &relationship,
        &gender_input,
        "extension",
        openings.first().map(|s| s.as_str()).unwrap_or(""),
    )?;
    write_mode(&tx, id, &mode_input)?;
    write_memory_tier(&tx, id, &memory_tier)?;
    let alternates: Vec<String> = openings.iter().skip(1).cloned().collect();
    tx.execute(
        "UPDATE characters SET alternate_greetings=?1 WHERE id=?2",
        params![serde_json::to_string(&alternates).unwrap_or_else(|_| "[]".into()), id],
    ).map_err(db_err)?;
    if enable_rules {
        let rules = theater.get("rules").map(|v| ext_str(v, "text")).unwrap_or("").trim();
        if !rules.is_empty() {
            tx.execute("UPDATE characters SET theater_prompt=?1 WHERE id=?2",
                params![rules, id]).map_err(db_err)?;
        }
    }
    // 称呼建议：用户确认页带回才用；相识天数换算相识日。
    if let Some(term) = opt_str(&body, "address_term").filter(|s| !s.trim().is_empty()) {
        tx.execute("UPDATE relationships SET address_term=?1 WHERE character_id=?2",
            params![term.trim(), id]).map_err(db_err)?;
    }
    if let Some(days) = body.get("met_days").and_then(|v| v.as_i64()).filter(|d| *d >= 1) {
        let date = chrono::Utc::now().date_naive() - chrono::Duration::days(days - 1);
        tx.execute("UPDATE characters SET met_date=?1 WHERE id=?2",
            params![date.format("%Y-%m-%d").to_string(), id]).map_err(db_err)?;
    }
    for e in ext_arr(&m, "world_book") {
        let content = ext_str(e, "content").trim();
        if content.is_empty() { continue; }
        let keywords = ext_arr(e, "keywords").iter()
            .filter_map(|k| k.as_str()).collect::<Vec<_>>().join(",");
        let secondary = ext_arr(e, "secondary_keywords").iter()
            .filter_map(|k| k.as_str()).collect::<Vec<_>>().join(",");
        tx.execute(
            "INSERT INTO world_entries(character_id,keywords,content,level,enabled,secondary_keywords,is_constant,probability,depth) \
             VALUES(?1,?2,?3,?4,?5,?6,?7,?8,4)",
            params![
                id, keywords, content, ext_level(e),
                e.get("enabled").and_then(|v| v.as_bool()).unwrap_or(true) as i64,
                secondary,
                e.get("constant").and_then(|v| v.as_bool()).unwrap_or(false) as i64,
                e.get("probability").and_then(|v| v.as_f64()).unwrap_or(100.0),
            ],
        ).map_err(db_err)?;
    }
    let now = now_iso();
    for (i, f) in ext_arr(&theater, "status_fields").iter().enumerate() {
        let label = ext_str(f, "label").trim();
        if label.is_empty() { continue; }
        let on = enable_status
            && f.get("enabled").and_then(|v| v.as_bool()).unwrap_or(true);
        tx.execute(
            "INSERT INTO status_fields(character_id,label,value,enabled,level,sort_order,created_at,updated_at) \
             VALUES(?1,?2,?3,?4,?5,?6,?7,?7)",
            params![id, label, ext_str(f, "initial_value"), on as i64,
                ext_level(f), i as i64, now],
        ).map_err(db_err)?;
    }
    for r in ext_arr(&theater, "regex_rules") {
        let find = ext_str(r, "find_regex");
        if find.is_empty() { continue; }
        tx.execute(
            "INSERT INTO regex_rules(character_id,name,find_regex,replace_string,placement,enabled,level) \
             VALUES(?1,?2,?3,?4,'2',?5,?6)",
            params![id, ext_str(r, "name"), find, ext_str(r, "replace_string"),
                enable_regex as i64, ext_level(r)],
        ).map_err(db_err)?;
    }
    // 0.2.0 初始记忆入住：写进 memories 并标来源 initial_memory，
    // importance 1-5 映射到记忆重要性 0.2-1.0；与 TA 之后自己
    // 形成的记忆同表，衰减/手账口径一致。
    let initial_memories = crate::plugins::validate_initial_memories(&m)
        .map_err(|e| bad_request(&e))?;
    for mem in &initial_memories {
        let importance = mem["importance"].as_i64().unwrap_or(3) as f64 / 5.0;
        tx.execute(
            "INSERT INTO memories(character_id,content,importance,strength,level,last_touched,created_at,source) \
             VALUES(?1,?2,?3,?4,'L0',?5,?5,'initial_memory')",
            params![
                id,
                mem["content"].as_str().unwrap_or_default(),
                importance,
                importance.max(0.8),
                now,
            ],
        ).map_err(db_err)?;
    }
    tx.execute(
        "INSERT INTO character_extensions(character_id,package_id,source_sha256,manifest_json,created_at,signature_status,signature_author) \
         VALUES(?1,?2,?3,?4,?5,?6,?7)",
        params![
            id,
            ext_str(&m, "package_id"),
            m.get("source").map(|s| ext_str(s, "sha256")).unwrap_or(""),
            body.get("manifest_raw").and_then(|v| v.as_str()).unwrap_or(""),
            now,
            ext_str(&m, "signature_status"),
            ext_str(&m, "signature_author"),
        ],
    ).map_err(db_err)?;
    // 0.1.11 分层存放：人设/日常/剧场规则分开存并标来源，
    // 剧场规则启用状态与确认页勾选一致。
    let provenance = |v: Option<&Value>| -> String {
        match v.map(|x| ext_str(x, "provenance")).unwrap_or("") {
            "original" | "verbatim" => "original".into(),
            "user_edited" => "user_edited".into(),
            _ => "ai_extracted".into(),
        }
    };
    for (key, text, source, enabled) in [
        ("daily_persona", persona.clone(), provenance(m.get("daily_persona")), true),
        ("daily_life", life.clone(), provenance(m.get("daily_life")), true),
        ("theater_rules",
         theater.get("rules").map(|v| ext_str(v, "text")).unwrap_or("").trim().to_string(),
         provenance(theater.get("rules")), enable_rules),
    ] {
        tx.execute(
            "INSERT INTO character_layers(character_id,layer_key,text,source_kind,enabled,updated_at) \
             VALUES(?1,?2,?3,?4,?5,?6)",
            params![id, key, text, source, enabled as i64, now],
        ).map_err(db_err)?;
    }
    // 头像先落盘再提交；失败整包回滚不留半个 TA。
    let mut written: Option<WrittenAvatar> = None;
    if let Some(bytes) = avatar {
        let target = avatar_dir_for_db(&state.db_path).join(format!("{id}.png"));
        let pending = PendingAvatar { character_id: id, target: target.clone(), bytes };
        match write_avatar_file(&pending) {
            Ok(w) => {
                written = Some(w);
                tx.execute("UPDATE characters SET avatar_path=?1 WHERE id=?2",
                    params![target.to_string_lossy().to_string(), id]).map_err(db_err)?;
            }
            Err(e) => {
                return Err(err(StatusCode::INTERNAL_SERVER_ERROR, "db_error",
                    &format!("头像保存失败，已取消导入：{e}")));
            }
        }
    }
    if let Err(e) = tx.commit() {
        if let Some(w) = written { rollback_written_avatars(vec![w]); }
        return Err(err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()));
    }
    if let Some(w) = written {
        if let Some(backup) = w.preserved { let _ = std::fs::remove_file(backup); }
    }
    app_log(&state.db_path, "INFO", "extensions.character.install",
        &format!("角色扩展已入住：新 TA id={id}"));
    let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
    let mut detail = character_detail(&c);
    detail["initial_memories_imported"] = json!(initial_memories.len());
    detail["signature_status"] = json!(ext_str(&m, "signature_status"));
    detail["signature_author"] = json!(ext_str(&m, "signature_author"));
    Ok((StatusCode::CREATED, Json(detail)).into_response())
}

/// 导入预览：只校验不写库。指令类（词包）逐条列出，默认不生效。
async fn plugin_preview(State(state): State<Arc<AppState>>, Json(body): Json<Value>) -> ApiResult {
    let package = plugin_package_of(&body);
    // 0.2.0 混合格式：zip 内 MD 内容文件以 markdown_files 送来。
    let markdown_files = crate::plugins::parse_markdown_files(&body)
        .map_err(|m| bad_request(&m))?;
    let (manifest, warnings) =
        crate::plugins::validate_package_with_markdown(&package, &markdown_files)
            .map_err(|m| {
                app_log(&state.db_path, "WARN", "plugins.preview", &format!("插件包校验失败：{m}"));
                bad_request(&m)
            })?;
    let attachments = plugin_attachments_of(&body)?;
    let summary = attachments.as_ref()
        .map(|a| crate::plugins::attachments_summary(a))
        .unwrap_or_else(|| json!({"count": 0, "total_bytes": 0}));
    let attachment_count = summary["count"].as_u64().unwrap_or(0);
    let attachment_total_bytes = summary["total_bytes"].as_u64().unwrap_or(0);
    let conn = state.conn()?;
    let existing = crate::plugins::get_plugin(&conn, manifest["id"].as_str().unwrap_or_default());
    let signature_author = manifest["signature_author"].as_str().unwrap_or_default();
    Ok(ok_json(json!({
        "id": manifest["id"],
        "name": manifest["name"],
        "version": manifest["version"],
        // 0.2.0 契约：applies_to/预选/签名状态/作者随预览下发，
        // 导入确认页据此明示「给谁用」，不无声全开。
        "author": if signature_author.is_empty() {
            manifest["author"].clone()
        } else {
            json!(signature_author)
        },
        "package_author": manifest["author"],
        "signature_author": signature_author,
        "signature_status": manifest["signature_status"],
        "applies_to": manifest.get("applies_to").cloned().unwrap_or(Value::Null),
        "preselected_character_ids":
            crate::plugins::preselected_character_ids(&conn, &manifest),
        "category": crate::plugins::package_category(&manifest),
        "categories": crate::plugins::package_categories(&manifest),
        "description": manifest["description"],
        "counts": crate::plugins::content_counts(&manifest),
        "rules": manifest.get("contents")
            .and_then(|c| c.get("rule_pack"))
            .and_then(|rp| rp.get("rules")).cloned().unwrap_or_else(|| json!([])),
        "themes": manifest.get("contents")
            .and_then(|c| c.get("themes")).cloned().unwrap_or_else(|| json!([])),
        "random_events": manifest.get("contents")
            .and_then(|c| c.get("random_events")).cloned().unwrap_or_else(|| json!([])),
        "instructions": crate::plugins::instruction_items(&manifest),
        "warnings": warnings,
        "attachment_count": attachment_count,
        "attachment_total_bytes": attachment_total_bytes,
        "already_installed": existing.is_some(),
        "installed_version": existing.map(|p| p.version),
    })))
}

/// 安装：重新校验后单事务写入；同 id 为升级覆盖，保留按角色启用记录。
/// enable_instructions 为确认页勾选的词包 id，未勾选的默认不生效。
async fn plugin_install(
    State(state): State<Arc<AppState>>,
    Json(body): Json<Value>,
) -> ApiResult {
    let package = plugin_package_of(&body);
    let markdown_files = crate::plugins::parse_markdown_files(&body)
        .map_err(|m| bad_request(&m))?;
    let (manifest, warnings) =
        crate::plugins::validate_package_with_markdown(&package, &markdown_files)
            .map_err(|m| {
                app_log(&state.db_path, "WARN", "plugins.install", &format!("插件包校验失败：{m}"));
                bad_request(&m)
            })?;
    let enable: Vec<String> = body
        .get("enable_instructions")
        .and_then(|v| v.as_array())
        .map(|a| a.iter().filter_map(|v| v.as_str().map(|s| s.to_string())).collect())
        .unwrap_or_default();
    // 0.2.0：导入确认选中的 TA。带了就为全部现有角色写显式行
    // （选中 1/未选 0）；没带保持旧行为（按 applies_to 缺行判定）。
    let enabled_character_ids: Option<Vec<i64>> = match body.get("enabled_character_ids") {
        None | Some(Value::Null) => None,
        Some(Value::Array(a)) => {
            let mut ids: Vec<i64> = Vec::new();
            for v in a {
                let Some(id) = v.as_i64() else {
                    return Err(bad_request("enabled_character_ids 必须是角色 id 整数数组。"));
                };
                if !ids.contains(&id) {
                    ids.push(id);
                }
            }
            Some(ids)
        }
        Some(_) => {
            return Err(bad_request("enabled_character_ids 必须是角色 id 整数数组。"));
        }
    };
    let attachments = plugin_attachments_of(&body)?;
    let mut conn = state.conn()?;
    let tx = conn.transaction()
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    crate::plugins::install_plugin_preserving_edits(&tx, &manifest, &enable)
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
    if let Some(ids) = &enabled_character_ids {
        let pid = manifest["id"].as_str().unwrap_or_default();
        crate::plugins::apply_install_character_selection(&tx, pid, ids)
            .map_err(|m| bad_request(&m))?;
    }
    if let Some(attachments) = &attachments {
        let pid = manifest["id"].as_str().unwrap_or_default();
        crate::plugins::store_attachments(&tx, pid, attachments)
            .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
    }
    tx.commit()
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    let id = manifest["id"].as_str().unwrap_or_default().to_string();
    app_log(&state.db_path, "INFO", "plugins.install",
        &format!("插件 {id} 已安装，勾选生效词包 {} 个", enable.len()));
    let p = crate::plugins::get_plugin(&conn, &id)
        .ok_or_else(|| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", "插件安装后读不出来。"))?;
    let mut out = plugin_summary_json(&conn, &p);
    out["warnings"] = json!(warnings);
    Ok((StatusCode::CREATED, Json(out)).into_response())
}

/// 卸载：删包带进来的全部内容（整包存一行，删行即删净），
/// 用户自建与角色卡内容不动。
async fn plugin_uninstall(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<String>,
) -> ApiResult {
    let mut conn = state.conn()?;
    let tx = conn.transaction()
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    let removed = crate::plugins::uninstall_plugin(&tx, &id)
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
    if !removed {
        return Err(not_found("这个插件没有装，或已经卸载了。"));
    }
    tx.commit()
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    app_log(&state.db_path, "INFO", "plugins.uninstall", &format!("插件 {id} 已卸载并删除其数据"));
    Ok(ok_json(json!({"ok": true, "id": id})))
}

async fn plugin_export(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<String>,
) -> ApiResult {
    let conn = state.conn()?;
    let p = crate::plugins::get_plugin(&conn, &id)
        .ok_or_else(|| not_found("这个插件没有装。"))?;
    Ok(ok_json(p.manifest))
}

/// 场景图附件读取（0.1.9）：GET /plugins/:id/attachment?path=assets/cover.png
/// 返回 {mime, data_base64}，前端解码显示。路径先过穿越校验。
async fn plugin_attachment(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<String>,
    Query(q): Query<HashMap<String, String>>,
) -> ApiResult {
    let raw_path = q.get("path").cloned().unwrap_or_default();
    let path = crate::plugins::validate_attachment_path(&raw_path)
        .map_err(|m| bad_request(&m))?;
    let conn = state.conn()?;
    let (mime, data) = crate::plugins::get_attachment(&conn, &id, &path)
        .ok_or_else(|| not_found("这张场景图不存在。"))?;
    Ok(ok_json(json!({
        "mime": mime,
        "data_base64": base64_encode(&data),
    })))
}

/// 管理页改词包勾选（安装后也能开/关指令类内容）。
async fn plugin_set_instructions(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<String>,
    Json(body): Json<Value>,
) -> ApiResult {
    let conn = state.conn()?;
    let p = crate::plugins::get_plugin(&conn, &id)
        .ok_or_else(|| not_found("这个插件没有装。"))?;
    let enable: Vec<String> = body
        .get("enable_instructions")
        .and_then(|v| v.as_array())
        .map(|a| a.iter().filter_map(|v| v.as_str().map(|s| s.to_string())).collect())
        .unwrap_or_default();
    crate::plugins::install_plugin(&conn, &p.manifest, &enable)
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
    let p = crate::plugins::get_plugin(&conn, &id)
        .ok_or_else(|| not_found("这个插件没有装。"))?;
    Ok(ok_json(plugin_summary_json(&conn, &p)))
}

async fn plugin_set_character_enabled(
    State(state): State<Arc<AppState>>,
    AxumPath((id, cid)): AxumPath<(String, i64)>,
    Json(body): Json<Value>,
) -> ApiResult {
    let conn = state.conn()?;
    let Some(plugin) = crate::plugins::get_plugin(&conn, &id) else {
        return Err(not_found("这个插件没有装。"));
    };
    if load_character(&conn, cid)?.is_none() {
        return Err(not_found("角色不存在。"));
    }
    // 0.2.0 定版：范围外的 TA 后端直接拒绝（界面不列）。
    if !crate::plugins::plugin_in_scope(&conn, &plugin, cid) {
        return Err(bad_request(
            "这个扩展包声明只给指定角色包入住的 TA 用，这位 TA 不在适用范围内。",
        ));
    }
    let enabled = opt_bool(&body, "enabled")
        .ok_or_else(|| bad_request("缺少 enabled（true/false）。"))?;
    crate::plugins::set_plugin_enabled_for(&conn, &id, cid, enabled)
        .map_err(|e| bad_request(&e))?;
    Ok(ok_json(json!({"ok": true, "plugin_id": id, "character_id": cid, "enabled": enabled})))
}

/// 状态字段模板应用到某角色：同名字段跳过不覆盖用户已有值，
/// 新增字段记来源无从追溯——卸载插件不删已应用字段（已成为角色自己的），
/// 管理页文案明示。
async fn plugin_apply_status_template(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<String>,
    Json(body): Json<Value>,
) -> ApiResult {
    let conn = state.conn()?;
    let p = crate::plugins::get_plugin(&conn, &id)
        .ok_or_else(|| not_found("这个插件没有装。"))?;
    let character_id = opt_i64(&body, "character_id")
        .ok_or_else(|| bad_request("缺少 character_id。"))?;
    if load_character(&conn, character_id)?.is_none() {
        return Err(not_found("角色不存在。"));
    }
    let template_id = opt_str(&body, "template_id").unwrap_or_default();
    let template = p.manifest.get("contents")
        .and_then(|c| c.get("status_field_templates"))
        .and_then(|v| v.as_array())
        .and_then(|arr| arr.iter().find(|t| t["id"].as_str() == Some(template_id.trim())))
        .cloned()
        .ok_or_else(|| bad_request("没有这个状态字段模板。"))?;
    let existing: Vec<String> = load_status_fields(&conn, character_id)
        .iter().map(|f| f.label.clone()).collect();
    let mut added = 0usize;
    let mut skipped = 0usize;
    let base_order = existing.len() as i64;
    if let Some(fields) = template.get("fields").and_then(|v| v.as_array()) {
        for (i, f) in fields.iter().enumerate() {
            let label = f["label"].as_str().unwrap_or_default().trim().to_string();
            // 剧场级字段只在剧场级内容对该角色可用时应用；没装跳过并计数。
            let field_level = Level::parse(f["level"].as_str().unwrap_or("L0"))
                .unwrap_or(Level::L0);
            if field_level == Level::L2
                && !crate::plugins::theater_level_available_for(&conn, character_id)
            {
                skipped += 1;
                continue;
            }
            if label.is_empty() || existing.iter().any(|l| l == &label) {
                skipped += 1;
                continue;
            }
            conn.execute(
                "INSERT INTO status_fields(character_id,label,value,enabled,level,sort_order,created_at,updated_at) \
                 VALUES(?1,?2,?3,1,?4,?5,?6,?6)",
                params![character_id, label,
                    f["value"].as_str().unwrap_or_default(),
                    f["level"].as_str().unwrap_or("L0"),
                    base_order + i as i64, now_iso()],
            ).map_err(db_err)?;
            added += 1;
        }
    }
    Ok(ok_json(json!({"ok": true, "added": added, "skipped": skipped})))
}

async fn theater_scenes_list(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let conn = state.conn()?;
    let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
    let (tl_global, tl_char) = theater_level_flags(&conn, id);
    let theater_level_available = crate::plugins::theater_level_available_for(&conn, id);
    let mut scenes: Vec<Value> = Vec::new();
    // 导入卡开场白作为一个场景排在最前；分寸 level 按开场白内容定
    // （剧场级 L2/暧昧 L1/其余 L0），L1/L2 与预设场景一样按三条件锁定，
    // 锁定时副标题不露开场白原文。
    // C 批 S4：存量孤儿（主空备选有）也下发卡片开场场景，按第一条
    // 有效开场定级/预览；主+备选删光则不下发这一个场景。
    if let Some(first_greeting) = effective_greetings(&c).first().copied() {
        let opening_level = theater_opening_level(&c);
        // 没装剧场级插件时 L2 卡片开场幕整幕隐藏（不是显示点不进去）。
        if theater_level_available || opening_level != Level::L2 {
        let reason = level_lock_reason_for(opening_level, tl_global, tl_char, theater_level_available);
        let subtitle = if reason.is_some() {
            if theater_level_available {
                "开场白含剧场级内容，解锁后可见".to_string()
            } else {
                "含剧场级内容".to_string()
            }
        } else {
            let user_name = user_name_of(&conn);
            let (preview, _) = strip_status_bar(&expand_macros(
                first_greeting,
                &user_name,
                &c.name,
            ));
            let preview = truncate_chars(preview.trim(), 60);
            if preview.is_empty() {
                "从角色卡的开场白开始演".to_string()
            } else {
                preview
            }
        };
        scenes.push(json!({
            "id": "card_opening",
            "title": "卡片开场",
            "subtitle": subtitle,
            "level": opening_level.as_str(),
            "locked": reason.is_some(),
            "lock_reason": reason,
            "is_card_opening": true,
            "category": "card",
            "source": "card",
            "prompt": "",
        }));
        }
    }
    let stage = effective_stage(&c);
    let hidden = hidden_preset_ids(&conn);
    scenes.extend(visible_theater_scenes(&hidden).iter().map(|scene| {
        // 阶段门槛（0.0.18）：约会剧情亲近起、新场景交心起、专属场景专属起；
        // 未解锁给自然提示，不做商城式锁定墙。原有预设场景 min_stage=0 不上锁。
        let stage_reason = if stage < scene.min_stage {
            Some(match scene.category {
                "date" => with_pronoun("再亲近一点，她会愿意约你一起做点什么。", &c.gender),
                _ if scene.min_stage >= 4 => {
                    "等你们成了只属于彼此的人，这一个场景自然就来了。".to_string()
                }
                _ => with_pronoun("再交心一点，她会愿意带你去这样的地方。", &c.gender),
            })
        } else {
            None
        };
        let reason = stage_reason.or_else(|| {
            level_lock_reason_for(scene.level, tl_global, tl_char, theater_level_available)
        });
        json!({
            "id": scene.id,
            "title": scene.title,
            "subtitle": with_pronoun(scene.subtitle, &c.gender),
            "level": scene.level.as_str(),
            "locked": reason.is_some(),
            "lock_reason": reason,
            "is_card_opening": false,
            "min_stage": scene.min_stage,
            "category": scene.category,
            "source": "preset",
            "prompt": scene.scene_prompt,
        })
    }));
    // 自建/编辑场景（0.1.8）：排在预设场景之后、扩展包场景之前；L2 没装剧场级时隐藏。
    for scene in load_user_scenes(&conn) {
        if !theater_level_available && scene.level == Level::L2 {
            continue;
        }
        let stage_reason = if stage < scene.min_stage {
            Some("再亲近一点，这一个场景自然就来了。".to_string())
        } else {
            None
        };
        let reason = stage_reason.or_else(|| {
            level_lock_reason_for(scene.level, tl_global, tl_char, theater_level_available)
        });
        scenes.push(json!({
            "id": format!("user:{}", scene.id),
            "title": scene.title,
            "subtitle": scene.subtitle,
            "level": scene.level.as_str(),
            "locked": reason.is_some(),
            "lock_reason": reason,
            "is_card_opening": false,
            "min_stage": scene.min_stage,
            "category": "user",
            "source": "user",
            "prompt": scene.scene_prompt,
        }));
    }
    // 扩展包场景（地基批）：该角色启用的扩展包场景排在预设场景之后，
    // 阶段/分级锁定与预设场景同口径，副标题标明来源插件。
    for plugin in crate::plugins::plugins_for_character(&conn, id) {
        let plugin_scenes = crate::plugins::scenes_of(&plugin);
        let completed_ids = crate::plugins::completed_scene_ids(&conn, id, &plugin.id);
        for scene in &plugin_scenes {
            // 没装剧场级插件时任何插件的 L2 幕都隐藏；用户已删的插件
            // 两幕（hidden 清单）不因拆分复活。
            if !theater_level_available && scene.level == Level::L2 {
                continue;
            }
            // 已删扩展包场景不复活：hidden 存完整 id，旧清单存场景内 id 兼容。
            if hidden.iter().any(|h| {
                h == &crate::plugins::scene_full_id(&scene.plugin_id, &scene.scene_id)
                    || h == &scene.scene_id
            }) {
                continue;
            }
            let stage_reason = if stage < scene.min_stage {
                Some("再亲近一点，这一个场景自然就来了。".to_string())
            } else {
                None
            };
            // 连载顺序解锁（0.1.9）：未完成前一章锁定后章。
            let serial_reason = crate::plugins::serial_lock_reason(
                &plugin_scenes, &completed_ids, scene);
            let reason = serial_reason.or(stage_reason).or_else(|| {
                level_lock_reason_for(scene.level, tl_global, tl_char, theater_level_available)
            });
            scenes.push(json!({
                "id": crate::plugins::scene_full_id(&scene.plugin_id, &scene.scene_id),
                "title": scene.title,
                "subtitle": if scene.subtitle.is_empty() {
                    format!("插件「{}」", plugin.name)
                } else {
                    format!("{} · 插件「{}」", scene.subtitle, plugin.name)
                },
                "level": scene.level.as_str(),
                "locked": reason.is_some(),
                "lock_reason": reason,
                "is_card_opening": false,
                "min_stage": scene.min_stage,
                "category": "plugin",
                "source": "plugin",
                "prompt": scene.scene_prompt,
                "chapter": scene.chapter,
                "goal": scene.goal,
                "completed": completed_ids.iter().any(|cid| cid == &scene.scene_id),
                "plugin_id": scene.plugin_id,
                "image_path": scene.image,
            }));
        }
    }
    // 0.0.23：身份列表、多开场白、未结束的存档（续演）一并下发选场景页。
    // S6 连带：每个开场（含主开场）按原文定级，锁定时 preview 遮蔽，
    // 不再明文下发绕过卡副标题的遮蔽。
    let user_name = user_name_of(&conn);
    // 索引 = effective_greetings 下标，与开演 greeting_index 同口径；
    // 主开场在时与旧口径一致（主 0、备选 1..），孤儿时备选从 0 起。
    let greetings: Vec<Value> = effective_greetings(&c)
        .iter()
        .enumerate()
        .map(|(i, g)| {
            greeting_preview_value(i, g, &user_name, &c.name, tl_global, tl_char, theater_level_available)
        })
        .collect();
    let active_session: Option<Value> = conn.query_row(
        "SELECT id,title,level,COALESCE(persona_name,'') FROM theater_sessions \
         WHERE character_id=?1 AND status='active' ORDER BY id DESC LIMIT 1",
        [id], |r| Ok(json!({
            "session_id": r.get::<_, i64>(0)?, "title": r.get::<_, String>(1)?,
            "level": r.get::<_, String>(2)?, "persona_name": r.get::<_, String>(3)?,
        }))).optional().ok().flatten()
        // 没装剧场级插件时 L2 进行中场次不下发（记录保留，装回可续）。
        .filter(|v| theater_level_available || v["level"].as_str() != Some("L2"));
    Ok(ok_json(json!({
        "theater_level_available": theater_level_available,
        "scenes": scenes,
        "hidden_preset_count": hidden.len(),
        "personas": list_personas(&conn),
        "greetings": greetings,
        "active_session": active_session,
        // 全局选项开关（演出页本场临时开关以此为初值，离开恢复）。
        "choices_enabled": theater_choices_enabled(&conn),
        // 连载进度与结局收集（选场景页可见）。
        "serial_progress": crate::plugins::serial_progress_json(&conn, id),
    })))
}

/// 连载上下文（0.1.9）：本场景目标/结束条件/可记录旗标 + 之前章节
/// 已记录的选择。普通预设场景/自建场景/卡片开场为 None，不受影响。
#[derive(Clone, Default)]
struct SerialContext {
    chapter: i64,
    goal: String,
    end_condition: String,
    flags: Vec<(String, String)>,
    prior_flags: Vec<(String, String)>,
}

struct TheaterTurnOut {
    display: String,
    choices: Vec<String>,
    status: Vec<(String, String)>,
    markers: SerialMarkers,
    stream_truncated: bool,
}

/// 选项补生成（0.1.9）：没解析到模型选项时，用后台模型按本轮剧情
/// 补 3 个贴剧情选项；失败/不可用返回空，调用方才走兜底。
/// 选项开关关时调用方根本不进这里。
async fn supplement_theater_choices(
    state: &AppState,
    character_id: i64,
    title: &str,
    reply: &str,
) -> Vec<String> {
    let profiles = {
        let Ok(conn) = state.conn() else { return Vec::new() };
        background_attempt_profiles(&conn)
    };
    if profiles.is_empty() {
        return Vec::new();
    }
    let _ = character_id;
    let system = "你是小剧场选项生成器。根据刚演完的这一段，给对方 3 个接下来可以说的话或动作：每个不超过 12 个字、一行说完；三个走向不同（一个追问、一个表态、一个动作推进）；贴合刚发生的剧情，禁止复述对方刚说的话。只输出一个 JSON 数组，如 [\"选项一\",\"选项二\",\"选项三\"]，不要输出其它文字。";
    let user = format!("这一个场景：《{}》\n刚演完的这一段：\n{}",
        truncate_chars(title, 60), truncate_chars(reply, 900));
    let messages = assemble_prompt(system, &[("user".to_string(), user)]);
    match call_model_background(state, "theater.choices", &profiles, messages).await {
        Ok(raw) => {
            let kept = parse_supplement_choices(&raw, reply);
            app_log(&state.db_path, "INFO", "theater.choices",
                &format!("source=supplement kept={}", kept.len()));
            kept
        }
        Err(e) => {
            app_log(&state.db_path, "WARN", "theater.choices",
                &format!("source=supplement_failed code={}", e.0));
            Vec::new()
        }
    }
}

/// 剧场一轮：组装 system（人设/关系/称呼/时间/场景/按 level 过滤的世界书与记忆，
/// 剧场级词包仅 L2 注入）+ 本场历史，调模型并解析 {reply, choices}。
/// 回复落库前处理：宏展开 -> 连载标记剥离 -> 状态栏剥离 -> 正则 placement=2。
#[allow(clippy::too_many_arguments)]
async fn theater_turn(
    state: &AppState,
    c: &CharacterRow,
    title: &str,
    scene_prompt: &str,
    level: Level,
    history: Vec<(String, String)>,
    local_time: Option<&str>,
    persona: &UserIdentity,
    summary: &str,
    choices_override: Option<bool>,
    serial: Option<SerialContext>,
    stream_tx: Option<StreamTx>,
) -> Result<TheaterTurnOut, Response> {
    state.mark_foreground();
    let (messages, profiles, user_name, regex_rules, status_labels, choices_enabled) = {
        let conn = state.conn()?;
        let profiles = model_attempt_profiles(&conn);
        if profiles.is_empty() {
            return Err(no_api_key_err());
        }
        // 本场身份优先于设置名字（{{user}} 替换与称呼都按身份走）；
        // 没选身份（name 空）按主身份性别/代词/一句话设定走，
        // 选了就只按所选身份（性别未填也不借主身份，见不要推断句）。
        let identity = if persona.name.trim().is_empty() {
            main_identity_of(&conn)
        } else {
            // 所选身份的一句话设定在下方【本场身份】行注入，这里不重复。
            let mut selected = persona.clone();
            selected.intro.clear();
            selected
        };
        let user_name = if persona.name.trim().is_empty() {
            user_name_of(&conn)
        } else { persona.name.trim().to_string() };
        // 本场临时开关（演出页「选项」按钮）优先于全局，离开恢复全局。
        let choices_enabled = choices_override.unwrap_or_else(|| theater_choices_enabled(&conn));
        ensure_default_status_fields(&conn, c, level, title);
        let regex_rules = load_regex_rules(&conn, c.id);
        // 防串账：剧场内只注入 level <= 本场 level 的世界书/记忆/自定义状态字段。
        let allowed = |l: Level| l <= level;
        let status_pairs = enabled_status_pairs(&conn, c.id, &allowed);
        let status_labels: Vec<String> =
            status_pairs.iter().map(|(label, _)| label.clone()).collect();
        let query = history
            .last()
            .map(|(_, content)| content.clone())
            .unwrap_or_else(|| scene_prompt.to_string());
        let mut hit_text = scene_prompt.to_string();
        for (_, content) in history.iter().rev().take(4) {
            hit_text.push('\n');
            hit_text.push_str(content);
        }
        let ctx = collect_context(&conn, c.id, &query, &hit_text, &allowed, &user_name, &c.name)?;

        let mut system = base_system_stable(c, &user_name, &identity, false);
        system.push_str(&with_pronoun(THEATER_STYLE_GUIDE, &c.gender));
        system.push_str(&plugin_pack_context(&conn, c.id, &allowed, true, &user_name, &c.name));
        // 0.2.0：theater 规则进剧场提示（priority 降序）。
        system.push_str(&rule_pack_context(&conn, c.id, "theater", &user_name, &c.name));
        system.push_str(&life_pack_context(&conn, c, local_time, &user_name));
        // 0.1.15 随机事件（剧场 scope，本场 level 内才注入，不串账）。
        system.push_str(&random_event_context(
            &conn, c, "theater", local_time, &allowed,
            &format!("theater:{title}:{}:{}", history.len(),
                     history.last().map(|(_, content)| content.as_str()).unwrap_or("")),
            &user_name));
        system.push_str(&with_pronoun(
            "你就是她本人，沉浸在这一个场景里，不要跳出角色，不要提自己是 AI 或模型。\n【长度与节奏】每轮 reply 写 300-600 字、4-8 个短段落：先一两句环境或动作旁白定场，再台词与动作交替推进，段落之间用空行分隔；不要一句话就停，也不要大段独白灌水，结尾留一个能让对方接的钩子（动作、问题或未说完的话）。\n【排版】旁白段以（开头、）结尾写动作神态与环境；台词段用「」包裹她说的话；旁白与台词分段交替，不要混在同一段。\n", &c.gender));
        system.push_str(&base_system_dynamic(c, local_time, false));
        if !persona.name.trim().is_empty() {
            system.push_str(&format!("【本场身份】这一个场景里对方是「{}」{}。只在这一个场景里按这个身份演，日常关系不受影响。\n",
                persona.name.trim(),
                if persona.intro.trim().is_empty() { String::new() } else { format!("：{}", persona.intro.trim()) }));
        }
        if !summary.trim().is_empty() {
            system.push_str(&format!("【此前剧情摘要】{}\n顺着摘要与最近台词继续，不要重复已经演过的内容。\n", truncate_chars(summary.trim(), 2000)));
        }
        system.push_str(&format!(
            "现在你们不在日常聊天，而是在演一个场景小剧场：《{}》。\n【场景】{}\n",
            expand_macros(title, &user_name, &c.name),
            expand_macros(scene_prompt, &user_name, &c.name)
        ));
        // 连载规则层（0.1.9）：目标+结束条件注入，完成时输出标记，
        // 后端判定后结算解锁下一章。之前的选择自然带回来。
        if let Some(serial) = &serial {
            if !serial.prior_flags.is_empty() {
                let labels: Vec<String> = serial.prior_flags.iter()
                    .map(|(_, label)| label.clone()).collect();
                system.push_str(&format!(
                    "【之前的选择】对方在前面的章节里做过这些选择：{}。演的时候自然承接，不要复述清单。\n",
                    labels.join("；")));
            }
            if !serial.goal.trim().is_empty() {
                system.push_str(&format!("【本场景目标】{}\n",
                    expand_macros(serial.goal.trim(), &user_name, &c.name)));
            }
            if !serial.end_condition.trim().is_empty() {
                system.push_str(&format!(
                    "【结束条件】{}\n朝着结束条件自然推进，不要提前收尾，也不要拖着不收。当这一轮 reply 里结束条件真的已经达成时，在 reply 正文最后另起一行只写【本场景完成】，再另起一行写【关键选择】一句话概括对方这一个场景最关键的选择{}。没达成时绝不要写这些标记。\n",
                    expand_macros(serial.end_condition.trim(), &user_name, &c.name),
                    if serial.flags.is_empty() { String::new() } else {
                        format!("；如果对方的选择命中了这些情况，再逐行写【旗标】id（可选 id：{}）",
                            serial.flags.iter()
                                .map(|(id, label)| format!("{id}={label}"))
                                .collect::<Vec<_>>().join("、"))
                    }));
            }
        }
        match level {
            Level::L0 => system.push_str(
                "这一个场景是日常向的：保持日常分寸，温馨自然，不写超出日常分寸的内容。\n",
            ),
            Level::L1 => system.push_str(
                "这一个场景是暧昧向的：可以亲昵、心跳、欲说还休，张力拉满；但不写剧场级细节，点到为止。\n",
            ),
            Level::L2 => {
                system.push_str("这一个场景是剧场级的：按这一个场景的场景与双方关系自然推进。\n");
            }
        }
        append_context(&mut system, &ctx);
        if !status_pairs.is_empty() {
            system.push_str(&with_pronoun("【状态字段】她当前的状态如下，演的时候心里有数、自然体现在台词里：\n", &c.gender));
            for (label, value) in &status_pairs {
                system.push_str(&format!("- {label}：{value}\n"));
            }
            system.push_str(
                "状态有变化时，在 reply 正文末尾逐行用状态栏格式更新，只写变化的字段，每行一个，格式如 **字段名: 新值**；没变化的不要写，字段名必须与上面完全一致。\n",
            );
        }
        let format_rule = if choices_enabled {
            "只输出一个 JSON 对象，不要输出其它文字：{\"reply\":\"旁白与台词分段的正文\",\"choices\":['短选项一','短选项二','短选项三']}。choices 是给对方的 3 个短选项，硬性要求：每个不超过 12 个字、一行说完；动作与台词二选一，不要写成（动作）「台词」组合；禁止复述她刚说的话，禁止把她的台词整句抄进选项；三个走向不同（一个追问、一个表态、一个动作推进），贴合刚发生的剧情，且必须随本轮剧情变化，不要沿用上一轮的选项。\n"
        } else {
            "直接输出旁白与台词分段的正文，不要输出 JSON，不要附带任何选项或【选择】段。\n"
        };
        system.push_str(&with_pronoun(format_rule, &c.gender));
        let mut messages = assemble_prompt(&system, &history);
        push_post_history(&mut messages, c, &user_name, true);
        messages.push(json!({"role": "system", "content": with_pronoun(
            &format!("【输出格式】{format_rule}"), &c.gender)}));
        (
            messages,
            profiles,
            user_name,
            regex_rules,
            status_labels,
            choices_enabled,
        )
    };
    let (raw, stream_truncated) = call_model_stream_with_fallback(
        state, &profiles, messages, true, stream_tx.as_ref())
        .await
        .map_err(model_err)?;
    let (reply, parsed_choices, info) = parse_theater_reply_detailed(&raw);
    // 解析路径日志（0.1.9）：只记来源与计数，不记内容。
    app_log(&state.db_path, "INFO", "theater.choices",
        &format!("source={} raw={} kept={} enabled={}",
            info.source.as_str(), info.raw_count, info.kept_count, choices_enabled));
    // 连载标记先剥（只在连载场景认，普通场景标记当正文不结算）。
    let (reply, markers) = if serial.as_ref()
        .map(|sc| !sc.end_condition.trim().is_empty()).unwrap_or(false) {
        parse_serial_markers(&reply)
    } else {
        (reply, SerialMarkers::default())
    };
    let (clean, parsed_status) = strip_status_bar_with_labels(
        &expand_macros(&reply, &user_name, &c.name),
        &status_labels,
    );
    let mut display = apply_regex_rules(&clean, &regex_rules, 2, &user_name, &c.name);
    if display.trim().is_empty() && stream_truncated {
        // 断流时 JSON 未闭合解析不出 reply：用流式展示文本保留已出部分。
        display = stream_display_text(&raw, true);
    }
    if display.trim().is_empty() {
        return Err(model_err(model_empty_failure()));
    }
    let choices = if !choices_enabled {
        Vec::new()
    } else if info.kept_count == 0 && stream_truncated {
        sanitize_theater_choices(parsed_choices, &display)
    } else if info.kept_count == 0 {
        // 没解析到模型选项：后台模型补生成，失败才用贴剧情兜底。
        let supplemented = supplement_theater_choices(state, c.id, title, &display).await;
        if supplemented.len() >= 2 {
            sanitize_theater_choices(supplemented, &display)
        } else {
            sanitize_theater_choices(parsed_choices, &display)
        }
    } else {
        let expanded: Vec<String> = parsed_choices.iter()
            .map(|choice| strip_status_bar_with_labels(
                &expand_macros(choice, &user_name, &c.name), &status_labels).0)
            .collect();
        sanitize_theater_choices(expanded, &display)
    };
    let status = {
        let conn = state.conn()?;
        let allowed = |l: Level| l <= level;
        merge_and_apply_status(&conn, c.id, &parsed_status, &allowed)
    };
    Ok(TheaterTurnOut { display, choices, status, markers, stream_truncated })
}

/// 开新场景前结束同角色旧 active 场（0.1.17）：以前多场 active 并存，
/// 选场景页只下发最新一场，旧场成孤儿再也回不去。现在开新场自动
/// 结束旧场（台词保留、状态 ended），返回被结束的场次 id。
fn end_active_theater_sessions(conn: &Connection, character_id: i64) -> Vec<i64> {
    let ids: Vec<i64> = conn
        .prepare("SELECT id FROM theater_sessions \
                  WHERE character_id=?1 AND status='active' ORDER BY id ASC")
        .and_then(|mut stmt| {
            let rows = stmt.query_map([character_id], |r| r.get::<_, i64>(0))?;
            Ok(rows.flatten().collect())
        })
        .unwrap_or_default();
    if !ids.is_empty() {
        let _ = conn.execute(
            "UPDATE theater_sessions SET status='ended',ended_at=?1 \
             WHERE character_id=?2 AND status='active'",
            params![now_iso(), character_id],
        );
    }
    ids
}

async fn theater_start(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    let local_time = opt_str(&body, "local_time");
    let scene_id = opt_str(&body, "scene_id")
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    let is_card_opening = scene_id.as_deref() == Some("card_opening");
    let greeting_index = body.get("greeting_index").and_then(|v| v.as_i64()).unwrap_or(0).max(0) as usize;
    let choices_override = opt_bool(&body, "choices_enabled");
    state.mark_foreground();
    let (c, title, scene_prompt, level, persona, greeting_text,
         serial_ctx, session_meta, global_choices_enabled) = {
        let conn = state.conn()?;
        let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
        // greeting_index 是 effective_greetings 下标（孤儿备选从 0 起，
        // 主开场在时与旧口径一致）；越界/删光时为空，下方卡片开场拦截。
        let greeting_text = effective_greetings(&c)
            .get(greeting_index)
            .map(|g| g.to_string())
            .unwrap_or_default();
        if is_card_opening && greeting_text.trim().is_empty() {
            return Err(bad_request(
                "这张角色卡没有开场白，换一个场景开始吧。",
            ));
        }
        // 预设场景打底，显式 title/prompt/level 可覆盖；无 scene_id 即自定义场景；
        // card_opening 为卡片开场幕（L0 不锁，开场白本身即 opening）。
        // 扩展包场景 id 形如 plugin:{plugin_id}:{scene_id}；插件没装/对该角色
        // 已关闭/场景不存在都明确报错，不静默当自定义场景。
        let plugin_scene = match &scene_id {
            Some(sid) if sid.starts_with("plugin:") => {
                let (plugin_id, scene_key) = crate::plugins::parse_scene_full_id(sid)
                    .ok_or_else(|| bad_request("这一个场景的标识不对，换一个场景试试。"))?;
                let plugin = crate::plugins::plugins_for_character(&conn, id)
                    .into_iter()
                    .find(|p| p.id == plugin_id)
                    .ok_or_else(|| bad_request("这一个场景来自的插件没有装，或已对这位角色关闭。"))?;
                Some(
                    crate::plugins::scenes_of(&plugin)
                        .into_iter()
                        .find(|s| s.scene_id == scene_key)
                        .ok_or_else(|| bad_request("插件里没有这一个场景，换一个场景试试。"))?,
                )
            }
            _ => None,
        };
        let user_scene = match &scene_id {
            Some(sid) if sid.starts_with("user:") => {
                let user_id: i64 = sid[5..].parse()
                    .map_err(|_| bad_request("这一个场景的标识不对，换一个场景试试。"))?;
                Some(load_user_scenes(&conn).into_iter().find(|sc| sc.id == user_id)
                    .ok_or_else(|| bad_request("这一场景已经删掉了，换一个场景试试。"))?)
            }
            _ => None,
        };
        let preset = match &scene_id {
            Some(sid) if sid != "card_opening" && plugin_scene.is_none() && user_scene.is_none() => Some(
                find_scene(sid).ok_or_else(|| bad_request("没有这一个场景，换一个场景试试。"))?,
            ),
            _ => None,
        };
        // 已删除的预设场景不能开演（旧界面残留入口也拦住）。
        if let Some(p) = &preset {
            if p.category == "preset"
                && hidden_preset_ids(&conn).iter().any(|h| h == p.id)
            {
                return Err(bad_request(
                    "这一个场景预设已删除，不能恢复。",
                ));
            }
        }
        let title = opt_str(&body, "title")
            .filter(|t| !t.trim().is_empty())
            .map(|t| t.trim().to_string())
            .or_else(|| preset.as_ref().map(|p| p.title.to_string()))
            .or_else(|| user_scene.as_ref().map(|p| p.title.clone()))
            .or_else(|| plugin_scene.as_ref().map(|p| p.title.clone()))
            .unwrap_or_else(|| {
                if is_card_opening {
                    "卡片开场".to_string()
                } else {
                    "即兴一个场景".to_string()
                }
            });
        let scene_prompt = opt_str(&body, "prompt")
            .filter(|p| !p.trim().is_empty())
            .map(|p| p.trim().to_string())
            .or_else(|| preset.as_ref().map(|p| with_pronoun(p.scene_prompt, &c.gender)))
            .or_else(|| user_scene.as_ref().map(|p| with_pronoun(&p.scene_prompt, &c.gender)))
            .or_else(|| plugin_scene.as_ref().map(|p| with_pronoun(&p.scene_prompt, &c.gender)))
            .unwrap_or_else(|| {
                if is_card_opening {
                    // 后续 theater/chat 的场景上下文：开场白剥状态后截断注入。
                    let pname = resolve_persona(&conn, &body).name;
                    let user_name = if pname.is_empty() { user_name_of(&conn) } else { pname };
                    let (clean, _) = strip_status_bar(&expand_macros(
                        &greeting_text,
                        &user_name,
                        &c.name,
                    ));
                    format!(
                        "这一个场景从角色卡的开场白开始，{}刚刚这样开口：{}。顺着这个场景和气氛继续演下去。",
                        pronoun_for_gender(&c.gender),
                        truncate_chars(clean.trim(), 1500)
                    )
                } else {
                    "一个只属于你们两个人的场景，气氛由你们的互动决定。".to_string()
                }
            });
        let level = match opt_str(&body, "level") {
            Some(l) if !l.trim().is_empty() => {
                Level::parse(&l).ok_or_else(|| bad_request("level 只能是 L0、L1 或 L2。"))?
            }
            _ => preset
                .as_ref()
                .map(|p| p.level)
                .or_else(|| user_scene.as_ref().map(|p| p.level))
                .or_else(|| plugin_scene.as_ref().map(|p| p.level))
                .unwrap_or(Level::L0),
        };
        // 卡片开场分寸按开场白内容定：显式 level 只能升不能降，
        // 传 L0 也绕不过剧场级开场白的锁定。
        let level = if is_card_opening {
            level.max(classify_content_level(&greeting_text))
        } else if let Some(p) = &plugin_scene {
            level.max(p.level)
        } else {
            level
        };
        // 已删的扩展包场景不能开演（hidden 清单继续生效，旧清单存场景内 id 兼容）。
        if let Some(p) = &plugin_scene {
            if hidden_preset_ids(&conn).iter().any(|h| {
                h == &crate::plugins::scene_full_id(&p.plugin_id, &p.scene_id)
                    || h == &p.scene_id
            }) {
                return Err(bad_request(
                    "这一个场景预设已删除，不能恢复。",
                ));
            }
        }
        // 阶段门槛先于分级锁定校验：没解锁的幕直接自然提示。
        if let Some(p) = &preset {
            if effective_stage(&c) < p.min_stage {
                return Err(err(
                    StatusCode::FORBIDDEN,
                    "stage_locked",
                    &with_pronoun(
                        match p.category {
                            "date" => "再亲近一点，她会愿意约你一起做点什么。",
                            _ if p.min_stage >= 4 => {
                                "等你们成了只属于彼此的人，这一个场景自然就来了。"
                            }
                            _ => "再交心一点，她会愿意带你去这样的地方。",
                        },
                        &c.gender,
                    ),
                ));
            }
        }
        if let Some(p) = &plugin_scene {
            if effective_stage(&c) < p.min_stage {
                return Err(err(
                    StatusCode::FORBIDDEN,
                    "stage_locked",
                    "再亲近一点，这一个场景自然就来了。",
                ));
            }
            // 连载顺序解锁（0.1.9）：未完成前一章不能跳章开演。
            if p.chapter > 1 {
                if let Some(plugin) = crate::plugins::get_plugin(&conn, &p.plugin_id) {
                    let scenes = crate::plugins::scenes_of(&plugin);
                    let completed = crate::plugins::completed_scene_ids(&conn, id, &p.plugin_id);
                    if let Some(reason) = crate::plugins::serial_lock_reason(&scenes, &completed, p) {
                        return Err(err(StatusCode::FORBIDDEN, "serial_locked", &reason));
                    }
                }
            }
        }
        if let Some(p) = &user_scene {
            if effective_stage(&c) < p.min_stage {
                return Err(err(
                    StatusCode::FORBIDDEN,
                    "stage_locked",
                    "再亲近一点，这一个场景自然就来了。",
                ));
            }
        }
        // 先校验分级锁定（403），再谈密钥与模型。
        check_level_unlocked(&conn, &c, level)?;
        let persona = resolve_persona(&conn, &body);
        ensure_default_status_fields(&conn, &c, level, &title);
        // 连载上下文与会话元数据（普通场景为空，不受影响）。
        let serial_ctx = plugin_scene.as_ref()
            .filter(|p| p.chapter >= 1 || !p.end_condition.trim().is_empty())
            .map(|p| SerialContext {
                chapter: p.chapter,
                goal: p.goal.clone(),
                end_condition: p.end_condition.clone(),
                flags: p.flags.clone(),
                prior_flags: crate::plugins::serial_flags_for(&conn, id, &p.plugin_id),
            });
        let session_meta = plugin_scene.as_ref().map(|p| (
            p.scene_id.clone(), p.plugin_id.clone(), p.chapter,
            p.goal.clone(), p.end_condition.clone(),
            serde_json::to_string(&p.flags.iter()
                .map(|(fid, label)| json!({"id": fid, "label": label}))
                .collect::<Vec<_>>()).unwrap_or_else(|_| "[]".into()),
            p.image.clone(),
        )).unwrap_or_default();
        let global_choices_enabled = theater_choices_enabled(&conn);
        (c, title, scene_prompt, level, persona, greeting_text,
         serial_ctx, session_meta, global_choices_enabled)
    };
    let choices_enabled_now = choices_override.unwrap_or(global_choices_enabled);
    let (opening, choices, status) = if is_card_opening {
        // 卡片开场：不调模型（无密钥/模型故障也能开场），开场白剥状态栏入
        // status（自定义字段同名更新落库并合并），choices 用默认三项。
        let conn = state.conn()?;
        let user_name = if persona.name.is_empty() { user_name_of(&conn) } else { persona.name.clone() };
        let allowed = |l: Level| l <= level;
        let status_labels: Vec<String> = enabled_status_pairs(&conn, id, &allowed)
            .iter()
            .map(|(label, _)| label.clone())
            .collect();
        let regex_rules = load_regex_rules(&conn, id);
        let (clean, parsed_status) = strip_status_bar_with_labels(
            &expand_macros(&greeting_text, &user_name, &c.name),
            &status_labels,
        );
        let mut opening = apply_regex_rules(&clean, &regex_rules, 2, &user_name, &c.name);
        if opening.trim().is_empty() {
            opening = with_pronoun("（她就在你面前，像是刚从那一个场景里醒来，目光落在你身上。）", &c.gender);
        }
        let status = merge_and_apply_status(&conn, id, &parsed_status, &allowed);
        let choices = if choices_enabled_now {
            app_log(&state.db_path, "INFO", "theater.choices",
                "source=fallback raw=0 kept=0 enabled=true card_opening=1");
            contextual_theater_choices(&opening)
        } else { Vec::new() };
        (opening, choices, status)
    } else {
        let history = vec![(
            "user".to_string(),
            format!("（小剧场《{title}》开场，请你先开口，把我带进这一个场景。）"),
        )];
        let out = theater_turn(
            &state,
            &c,
            &title,
            &scene_prompt,
            level,
            history,
            local_time.as_deref(),
            &persona,
            "",
            choices_override,
            serial_ctx.clone(),
            None,
        )
        .await?;
        (out.display, out.choices, out.status)
    };
    let conn = state.conn()?;
    // 新场景开场已生成成功，这才结束旧 active 场；模型失败时旧场原样保留可续演。
    let ended_previous = end_active_theater_sessions(&conn, id);
    if !ended_previous.is_empty() {
        app_log(&state.db_path, "INFO", "theater.start",
            &format!("开新场景自动结束旧 active 场 character={id} sessions={ended_previous:?}"));
    }
    conn.execute(
        "INSERT INTO theater_sessions(character_id,title,scene_prompt,level,status,persona_name,persona_desc,persona_gender,persona_pronoun,scene_id,plugin_id,chapter,goal,end_condition,flags_json,image_path,created_at,ended_at) \
         VALUES(?1,?2,?3,?4,'active',?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,NULL)",
        params![id, title, scene_prompt, level.as_str(), persona.name, persona.intro,
            persona.gender, persona.pronoun,
            session_meta.0, session_meta.1, session_meta.2, session_meta.3,
            session_meta.4, session_meta.5, session_meta.6, now_iso()],
    )
    .map_err(db_err)?;
    let session_id = conn.last_insert_rowid();
    conn.execute(
        "INSERT INTO messages(character_id,kind,msg_type,role,content,level,session_id,status_json,choices_json,created_at) \
         VALUES(?1,'theater','opening','assistant',?2,?3,?4,?5,?6,?7)",
        params![
            id,
            opening,
            level.as_str(),
            session_id,
            status_json_string(&status),
            choices_to_json(&choices),
            now_iso()
        ],
    )
    .map_err(db_err)?;
    Ok(ok_json(json!({
        "session_id": session_id,
        "scene_id": scene_id,
        "title": title,
        "level": level.as_str(),
        "opening": opening,
        "choices": choices,
        "status": status_value(&status),
        "address_term": c.address_term,
        "persona_name": persona.name,
        "persona_gender": persona.gender,
        "persona_pronoun": persona.pronoun,
        "choices_enabled": global_choices_enabled,
        "chapter": session_meta.2,
        "plugin_id": session_meta.1,
        "image_path": session_meta.6,
        // 开新场景时被自动结束的旧场（前端可提示「上一个场景已落幕」）。
        "ended_previous_session_ids": ended_previous,
    })))
}

/// 会话旗标 JSON：开演时是声明数组 [{id,label}]；演出中命中后写成
/// {declared:[...], hit:[...]} 累积，结算时一并记录。两种形状都认。
fn parse_session_flags(raw: &str) -> (Vec<(String, String)>, Vec<(String, String)>) {
    let parse_arr = |v: &Value| -> Vec<(String, String)> {
        v.as_array().map(|arr| arr.iter().filter_map(|f| {
            let fid = f["id"].as_str().unwrap_or_default().to_string();
            if fid.is_empty() { None } else {
                let label = f["label"].as_str().unwrap_or_default().to_string();
                Some((fid.clone(), if label.is_empty() { fid } else { label }))
            }
        }).collect()).unwrap_or_default()
    };
    match serde_json::from_str::<Value>(raw) {
        Ok(v) if v.is_array() => (parse_arr(&v), Vec::new()),
        Ok(v) if v.is_object() => (
            v.get("declared").map(&parse_arr).unwrap_or_default(),
            v.get("hit").map(&parse_arr).unwrap_or_default(),
        ),
        _ => (Vec::new(), Vec::new()),
    }
}

fn session_flags_json(
    declared: &[(String, String)],
    hit: &[(String, String)],
) -> String {
    let arr = |flags: &[(String, String)]| flags.iter()
        .map(|(id, label)| json!({"id": id, "label": label})).collect::<Vec<_>>();
    json!({"declared": arr(declared), "hit": arr(hit)}).to_string()
}

async fn theater_chat(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    theater_chat_core(state, id, body, None).await
}

async fn theater_chat_stream(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> Response {
    let enabled = state.conn().map(|c| streaming_enabled(&c)).unwrap_or(true);
    spawn_ndjson(move |tx| async move {
        theater_chat_core(state, id, body, if enabled { Some(tx) } else { None }).await
    })
}

/// 结算落库失败时的 settlement 响应（0.1.17）：明确未完成、未解锁，
/// 前端据此提示重试，绝不显示已解锁下一章。
fn settlement_failure_value(chapter: i64, title: &str) -> Value {
    json!({
        "completed": false,
        "unlocked": false,
        "settlement_failed": true,
        "chapter": chapter,
        "title": title,
        "next_scene_id": Value::Null,
        "next_title": Value::Null,
        "message": "这一个场景演完了，但进度没能保存，下一章还没有解锁。请再发一句，或稍后重试。",
    })
}

async fn theater_chat_core(
    state: Arc<AppState>,
    id: i64,
    body: Value,
    stream_tx: Option<StreamTx>,
) -> ApiResult {
    let session_id = body
        .get("session_id")
        .and_then(|v| v.as_i64())
        .ok_or_else(|| bad_request("缺少 session_id。"))?;
    let text = opt_str(&body, "text").unwrap_or_default();
    if text.trim().is_empty() {
        return Err(bad_request("消息不能为空。"));
    }
    let text = text.trim().to_string();
    let local_time = opt_str(&body, "local_time");
    let choices_override = opt_bool(&body, "choices_enabled");
    let client_msg_id = client_msg_id_of(&body);
    state.mark_foreground();
    // 幂等重发：已有回复直接回（含结算），不重复落台词、不再调模型。
    if let Some((_, Some((_, reply, choices_json, status_json)))) = {
        let conn = state.conn()?;
        find_idempotent(&conn, id, "theater", &client_msg_id)
    } {
        let conn = state.conn()?;
        let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
        let session = load_session(&conn, session_id)?
            .filter(|s| s.character_id == id)
            .ok_or_else(|| not_found("这一场景不存在。"))?;
        let settlement: Value = serde_json::from_str(&session.settlement_json)
            .unwrap_or(Value::Null);
        return Ok(ok_json(json!({
            "session_id": session_id,
            "level": session.level.as_str(),
            "reply": reply,
            "choices": choices_from_json(&choices_json),
            "status": parse_status_json(status_json.as_deref()),
            "address_term": c.address_term,
            "settlement": settlement,
            "idempotent_replay": true,
        })));
    }
    let (c, session, history, user_message_id) = {
        let conn = state.conn()?;
        let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
        let session = load_session(&conn, session_id)?
            .filter(|s| s.character_id == id)
            .ok_or_else(|| not_found("这一场景不存在。"))?;
        if session.status != "active" {
            return Err(bad_request("这一场景已经结束了，重新开一场景吧。"));
        }
        // 开关中途关掉也要拦：每轮复核分级。
        check_level_unlocked(&conn, &c, session.level)?;
        // 用户台词原文落库；幂等键已存在就不重复落（上次失败重发）。
        let user_message_id = match find_idempotent(&conn, id, "theater", &client_msg_id) {
            Some((existing_id, _)) => existing_id,
            None => {
                conn.execute(
                    "INSERT INTO messages(character_id,kind,msg_type,role,content,level,session_id,client_msg_id,created_at) \
                     VALUES(?1,'theater','chat','user',?2,?3,?4,?5,?6)",
                    params![id, text, session.level.as_str(), session_id, client_msg_id, now_iso()],
                )
                .map_err(db_err)?;
                conn.last_insert_rowid()
            }
        };
        let user_name = if session.persona_name.trim().is_empty() {
            user_name_of(&conn)
        } else { session.persona_name.clone() };
        let regex_rules = load_regex_rules(&conn, id);
        // 历史只取本 session 的剧场消息，绝不混日常。
        let mut stmt = conn
            .prepare(
                "SELECT role,content FROM messages \
                 WHERE character_id=?1 AND kind='theater' AND session_id=?2 AND id>?3 \
                 ORDER BY id DESC LIMIT 30",
            )
            .map_err(db_err)?;
        let mut history: Vec<(String, String)> = stmt
            .query_map(params![id, session_id, session.summary_upto_id], |r| {
                Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
            })
            .map_err(db_err)?
            .filter_map(|r| r.ok())
            .map(|(role, content)| {
                let injected = if role == "user" {
                    apply_regex_rules(
                        &expand_macros(&content, &user_name, &c.name),
                        &regex_rules,
                        1,
                        &user_name,
                        &c.name,
                    )
                } else {
                    // 她的历史已是剥过状态/应用过正则的展示文本，只展开宏、再剥一遍旧状态块。
                    expand_macros(&strip_status_bar(&content).0, &user_name, &c.name)
                };
                (role, injected)
            })
            .collect();
        drop(stmt);
        history.reverse();
        (c, session, history, user_message_id)
    };
    let (declared_flags, hit_flags) = parse_session_flags(&session.flags_json);
    let serial_ctx = if session.chapter >= 1 || !session.end_condition.trim().is_empty() {
        let prior_flags = {
            let conn = state.conn()?;
            crate::plugins::serial_flags_for(&conn, id, &session.plugin_id)
        };
        Some(SerialContext {
            chapter: session.chapter,
            goal: session.goal.clone(),
            end_condition: session.end_condition.clone(),
            flags: declared_flags.clone(),
            prior_flags,
        })
    } else { None };
    let out = theater_turn(
        &state,
        &c,
        &session.title,
        &session.scene_prompt,
        session.level,
        history,
        local_time.as_deref(),
        &UserIdentity::new(
            &session.persona_name,
            &session.persona_desc,
            &session.persona_gender,
            &session.persona_pronoun,
        ),
        &session.summary,
        choices_override,
        serial_ctx,
        stream_tx.clone(),
    )
    .await?;
    let (reply, choices, status, markers, out_truncated) =
        (out.display, out.choices, out.status, out.markers, out.stream_truncated);
    let conn = state.conn()?;
    // 并发重复请求：回复已落就回已有那条。
    if let Some((_, Some((_, existing_reply, existing_choices, existing_status)))) =
        find_idempotent(&conn, id, "theater", &client_msg_id)
    {
        let settlement: Value = load_session(&conn, session_id)?
            .and_then(|s| serde_json::from_str(&s.settlement_json).ok())
            .unwrap_or(Value::Null);
        return Ok(ok_json(json!({
            "session_id": session_id,
            "level": session.level.as_str(),
            "reply": existing_reply,
            "choices": choices_from_json(&existing_choices),
            "status": parse_status_json(existing_status.as_deref()),
            "address_term": c.address_term,
            "settlement": settlement,
            "idempotent_replay": true,
        })));
    }
    conn.execute(
        "INSERT INTO messages(character_id,kind,msg_type,role,content,level,session_id,status_json,choices_json,reply_to_user_message_id,created_at) \
         VALUES(?1,'theater','chat','assistant',?2,?3,?4,?5,?6,?7,?8)",
        params![
            id,
            reply,
            session.level.as_str(),
            session_id,
            status_json_string(&status),
            choices_to_json(&choices),
            user_message_id,
            now_iso()
        ],
    )
    .map_err(db_err)?;
    // 连载结算（0.1.9）：模型标记 + 本场景有结束条件 + 未完成过，
    // 后端判定后记录进度/旗标/结局并解锁下一章。手动落幕不走这里。
    let mut settlement = Value::Null;
    let mut all_hit = hit_flags.clone();
    for fid in &markers.flag_ids {
        if let Some(flag) = declared_flags.iter().find(|(did, _)| did == fid) {
            if !all_hit.iter().any(|(hid, _)| hid == fid) {
                all_hit.push(flag.clone());
            }
        }
    }
    if markers.completed && !session.end_condition.trim().is_empty() && !session.completed {
        // 下一章与结局名从已装扩展包场景里找（插件已卸则无下一章）。
        let (next_scene, ending) = crate::plugins::get_plugin(&conn, &session.plugin_id)
            .map(|plugin| {
                let scenes = crate::plugins::scenes_of(&plugin);
                let next = scenes.iter()
                    .filter(|sc| sc.chapter > session.chapter)
                    .min_by_key(|sc| sc.chapter)
                    .map(|sc| (crate::plugins::scene_full_id(&sc.plugin_id, &sc.scene_id),
                               sc.title.clone()));
                let ending = scenes.iter()
                    .find(|sc| sc.scene_id == session.scene_id)
                    .map(|sc| sc.ending.clone())
                    .unwrap_or_default();
                (next, ending)
            })
            .unwrap_or((None, String::new()));
        let ending = if !ending.trim().is_empty() {
            ending
        } else if next_scene.is_none() && session.chapter >= 1 {
            format!("《{}》· 全剧终", session.title)
        } else {
            String::new()
        };
        let scene_for_record = crate::plugins::PluginScene {
            plugin_id: session.plugin_id.clone(),
            scene_id: session.scene_id.clone(),
            title: session.title.clone(),
            subtitle: String::new(),
            level: session.level,
            min_stage: 0,
            scene_prompt: session.scene_prompt.clone(),
            chapter: session.chapter,
            goal: session.goal.clone(),
            end_condition: session.end_condition.clone(),
            flags: declared_flags.clone(),
            ending: ending.clone(),
            image: session.image_path.clone(),
        };
        // 结算落库失败不假宣称解锁（0.1.17）：进度没记上就明确回
        // completed=false/unlocked=false，本场保持 active 可再发一句重试，
        // 不把场次标 completed/ended，也不给 next_scene_id。
        match crate::plugins::record_serial_completion(
            &conn, id, &scene_for_record, &markers.key_choice, &ending, &all_hit,
        ) {
            Err(e) => {
                app_log(&state.db_path, "ERROR", "serial.settle",
                    &format!("连载进度记录失败 session={session_id}：{e}"));
                settlement = settlement_failure_value(session.chapter, &session.title);
                // 旗标仍累积在本场，重试结算时一并记录。
                let _ = conn.execute(
                    "UPDATE theater_sessions SET flags_json=?1 WHERE id=?2",
                    params![session_flags_json(&declared_flags, &all_hit), session_id],
                );
            }
            Ok(()) => {
                settlement = json!({
                    "completed": true,
                    "unlocked": next_scene.is_some(),
                    "chapter": session.chapter,
                    "title": session.title,
                    "key_choice": markers.key_choice,
                    "flags": all_hit.iter().map(|(_, label)| label.clone()).collect::<Vec<_>>(),
                    "ending": ending,
                    "next_scene_id": next_scene.as_ref().map(|(sid, _)| sid.clone()),
                    "next_title": next_scene.as_ref().map(|(_, t)| t.clone()),
                });
                let _ = conn.execute(
                    "UPDATE theater_sessions SET completed=1,status='ended',ended_at=?1,\
                     settlement_json=?2,flags_json=?3 WHERE id=?4",
                    params![now_iso(), settlement.to_string(),
                        session_flags_json(&declared_flags, &all_hit), session_id],
                );
                app_log(&state.db_path, "INFO", "serial.settle",
                    &format!("session={session_id} chapter={} completed=1 flags={}",
                        session.chapter, all_hit.len()));
            }
        }
    } else if all_hit.len() != hit_flags.len() {
        // 旗标先累积在本场，结算时一并记录注入后续场景。
        let _ = conn.execute(
            "UPDATE theater_sessions SET flags_json=?1 WHERE id=?2",
            params![session_flags_json(&declared_flags, &all_hit), session_id],
        );
    }
    drop(conn);
    // 摘要后台异步生成，不挡本轮回复；失败自动回退本地抽取。
    {
        let bg_state = state.clone();
        tokio::spawn(async move {
            refresh_theater_summary_model(&bg_state, id, session_id).await;
        });
    }
    Ok(ok_json(json!({
        "session_id": session_id,
        "level": session.level.as_str(),
        "reply": reply,
        "choices": choices,
        "status": status_value(&status),
        "address_term": c.address_term,
        "settlement": settlement,
        "stream_truncated": out_truncated,
    })))
}


/// 续演未结束的一场（0.0.23）：返回全部台词、当前状态与上轮选项
/// （0.1.9 选项落库随会话恢复，不再现编一组新的）。
async fn theater_resume(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    let session_id = body.get("session_id").and_then(|v| v.as_i64())
        .ok_or_else(|| bad_request("缺少 session_id。"))?;
    let conn = state.conn()?;
    let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
    let session = load_session(&conn, session_id)?
        .filter(|s| s.character_id == id)
        .ok_or_else(|| not_found("这一场景不存在。"))?;
    if session.status != "active" {
        return Err(bad_request("这一场景已经结束了，重新开一场景吧。"));
    }
    check_level_unlocked(&conn, &c, session.level)?;
    let lines: Vec<Value> = theater_lines(&conn, id, session_id).into_iter()
        .map(|(mid, role, content, created)| json!({
            "id": mid, "role": role, "content": content, "created_at": created,
        })).collect();
    let last_reply = lines.iter().rev()
        .find(|l| l["role"] == "assistant")
        .and_then(|l| l["content"].as_str()).unwrap_or("").to_string();
    // 上轮选项落库恢复；旧场次没存过才用贴剧情兜底现编。
    let stored_choices: Vec<String> = conn.query_row(
        "SELECT COALESCE(choices_json,'') FROM messages \
         WHERE character_id=?1 AND kind='theater' AND session_id=?2 AND role='assistant' \
         ORDER BY id DESC LIMIT 1",
        params![id, session_id], |r| r.get::<_, String>(0),
    ).optional().ok().flatten()
        .map(|raw| choices_from_json(&raw)).unwrap_or_default();
    let choices = if !stored_choices.is_empty() {
        stored_choices
    } else if theater_choices_enabled(&conn) {
        contextual_theater_choices(&last_reply)
    } else {
        Vec::new()
    };
    let allowed = |l: Level| l <= session.level;
    let status = enabled_status_pairs(&conn, id, &allowed);
    Ok(ok_json(json!({
        "session_id": session_id,
        "title": session.title,
        "level": session.level.as_str(),
        "opening": "",
        "lines": lines,
        "choices": choices,
        "status": status_value(&status),
        "address_term": c.address_term,
        "persona_name": session.persona_name,
        "persona_gender": normalize_gender(&session.persona_gender),
        "persona_pronoun": effective_pronoun(&session.persona_pronoun, &session.persona_gender),
        "choices_enabled": theater_choices_enabled(&conn),
        "chapter": session.chapter,
        "plugin_id": session.plugin_id,
        "image_path": session.image_path,
    })))
}

async fn theater_end(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    let session_id = body
        .get("session_id")
        .and_then(|v| v.as_i64())
        .ok_or_else(|| bad_request("缺少 session_id。"))?;
    let conn = state.conn()?;
    let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
    let session = load_session(&conn, session_id)?
        .filter(|s| s.character_id == id)
        .ok_or_else(|| not_found("这一场景不存在。"))?;

    let (tl_global, tl_char) = theater_level_flags(&conn, id);
    let l1_allowed = daily_level_allowed(Level::L1);
    let daily_cap = if l1_allowed { Level::L1 } else { Level::L0 };

    // 余韵可选（0.0.23）：carry=false 就留在剧场，日常不提、不写记忆。
    // 余韵句按本场标题与最后一句生成，不再写死；不带剧场身份与剧场级细节。
    let carry = opt_bool(&body, "carry_to_daily").unwrap_or(true);
    let last_line = theater_lines(&conn, id, session_id).into_iter().rev()
        .find(|(_, role, _, _)| role == "assistant")
        .map(|(_, _, content, _)| strip_status_bar(&content).0)
        .unwrap_or_default();
    let seed = (session_id.unsigned_abs() as usize + last_line.chars().count()) % 3;
    let title_part = if session.title.trim().is_empty() { "刚才那一个场景".to_string() }
        else { format!("《{}》", session.title.trim()) };
    let afterglow = with_pronoun(&match (session.level, seed) {
        (Level::L2, 0) => format!("（她像是还没完全出戏，声音放得很轻）{title_part}……我还在回味呢。先陪我待一会儿，好不好？"),
        (Level::L2, 1) => format!("（她靠过来，呼吸还没平）{title_part}演完，我心里还烫着。别急着走。"),
        (Level::L2, _) => format!("（她笑着躲开你的目光）{title_part}这一个场景，我大概会记很久。"),
        (Level::L1, 0) => format!("（她脸还有点烫）{title_part}里那一下，我心跳还没平下来呢。"),
        (Level::L1, 1) => format!("（她抿着笑看你）{title_part}演得我有点入戏了，你呢？"),
        (Level::L1, _) => format!("（她轻轻呼了口气）{title_part}落幕了，可我还想和你多待会儿。"),
        (Level::L0, 0) => format!("{title_part}演得真开心，我还没出戏呢。接下来想聊点什么？"),
        (Level::L0, 1) => format!("（她意犹未尽地笑）{title_part}这一个场景，我喜欢。改天再续？"),
        (Level::L0, _) => format!("{title_part}落幕啦。刚才有几处，我到现在还在想。"),
    }, &c.gender);

    if session.status != "active" {
        // 已结束的重复调用不重复落消息/记忆；已结算的把结算一并回。
        let settlement: Value = serde_json::from_str(&session.settlement_json)
            .unwrap_or(Value::Null);
        return Ok(ok_json(json!({
            "session_id": session_id,
            "status": "ended",
            "afterglow": afterglow,
            "carried_to_daily": carry,
            "settlement": settlement,
        })));
    }
    // 手动落幕（0.1.9）：不算完成、不写连载进度、不解锁下一章。
    conn.execute(
        "UPDATE theater_sessions SET status='ended', ended_at=?1 WHERE id=?2",
        params![now_iso(), session_id],
    )
    .map_err(db_err)?;
    // 余韵回日常（可选）：level 按日常允许上限；留在剧场则日常不提。
    if carry {
    conn.execute(
        "INSERT INTO messages(character_id,kind,msg_type,role,content,level,created_at) \
         VALUES(?1,'daily','chat','assistant',?2,?3,?4)",
        params![id, afterglow, daily_cap.as_str(), now_iso()],
    )
    .map_err(db_err)?;
    // 模糊记忆：L2 只记 gist，level 至多 L1，否则 L0。
    let (memory_content, memory_level, importance) = match session.level {
        Level::L2 => (
            with_pronoun("一起演了一场很亲密的戏，她到现在还记得那种心跳。", &c.gender),
            daily_cap,
            0.8,
        ),
        Level::L1 if l1_allowed => (
            with_pronoun(&format!("一起演了一场暧昧的小剧场《{}》，她有点心动。", session.title), &c.gender),
            Level::L1,
            0.7,
        ),
        Level::L1 => (
            with_pronoun("一起演了一场小剧场，她玩得很投入。", &c.gender),
            Level::L0,
            0.6,
        ),
        Level::L0 => (
            with_pronoun(&format!("一起演了小剧场《{}》，她玩得很开心。", session.title), &c.gender),
            Level::L0,
            0.6,
        ),
    };
    // 0.1.15 记忆提取关：落幕不写模糊记忆（余韵消息本身保留，
    // 那是用户选的带回日常，不是后台生成）。
    if c.switches.memory_extract {
        upsert_memory(&conn, id, &memory_content, importance, memory_level)?;
    }
    }
    // 亲近微涨，封顶 1。0.1.15 关系成长关时不涨。
    if c.switches.relationship_growth {
        let _ = conn.execute(
            "UPDATE relationships SET closeness=MIN(1.0, closeness+0.005) WHERE character_id=?1",
            [id],
        );
    }
    if let Ok(Some(updated)) = load_character(&conn, id) {
        sync_stage(&conn, &updated);
    }
    Ok(ok_json(json!({
        "session_id": session_id,
        "status": "ended",
        "afterglow": afterglow,
        "carried_to_daily": carry,
    })))
}

/// 记忆写入（去重）：与已有记忆相似则强化（strength+0.1、重要度取高、刷新触碰），
/// 否则新建。返回 true=新建，false=强化已有。
fn upsert_memory(
    conn: &Connection,
    character_id: i64,
    content: &str,
    importance: f64,
    level: Level,
) -> Result<bool, Response> {
    // 重要性倍率 = 记性档位 × 记忆性格包（0.1.12），正/负向权重
    // 同样相乘钳制 0..3（记仇/只记甜蜜）；没装包只剩档位倍率，
    // 均衡档即现状（原样落库）。
    let importance = {
        const NEG: &[&str] = &["吵", "委屈", "生气", "失望", "难过", "哭", "冷战", "误会", "伤心", "讨厌"];
        const POS: &[&str] = &["开心", "喜欢", "礼物", "惊喜", "甜", "笑", "抱", "亲", "幸福", "感动"];
        let tier = memory_tier_weights(&character_memory_tier(conn, character_id));
        let traits = crate::plugins::memory_traits_for_character(conn, character_id);
        let (trait_importance, trait_positive, trait_negative) = match &traits {
            Some(t) => (t.importance_weight, t.positive_weight, t.negative_weight),
            None => (1.0, 1.0, 1.0),
        };
        let sentiment = if NEG.iter().any(|k| content.contains(k)) {
            combined_memory_weight(tier.negative_weight, trait_negative)
        } else if POS.iter().any(|k| content.contains(k)) {
            combined_memory_weight(tier.positive_weight, trait_positive)
        } else { 1.0 };
        clamp01(
            importance
                * combined_memory_weight(tier.importance_weight, trait_importance)
                * sentiment,
        )
    };
    let existing: Vec<(i64, String)> = conn
        .prepare("SELECT id,content FROM memories WHERE character_id=?1")
        .map_err(db_err)?
        .query_map([character_id], |r| {
            Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?))
        })
        .map_err(db_err)?
        .filter_map(|r| r.ok())
        .collect();
    for (mid, old) in &existing {
        if memory_similar(old, content) {
            conn.execute(
                "UPDATE memories SET strength=MIN(1.0, strength+0.1), \
                 importance=MAX(importance, ?1), last_touched=?2 WHERE id=?3",
                params![clamp01(importance), now_iso(), mid],
            )
            .map_err(db_err)?;
            return Ok(false);
        }
    }
    conn.execute(
        "INSERT INTO memories(character_id,content,importance,strength,level,last_touched,created_at) \
         VALUES(?1,?2,?3,0.8,?4,?5,?5)",
        params![character_id, content, clamp01(importance), level.as_str(), now_iso()],
    )
    .map_err(db_err)?;
    Ok(true)
}

// ---------- 记忆提取与关系成长 ----------

/// 跑一次记忆提取：读游标之后未提取的日常消息，调模型抽记忆/三维变化/称呼，
/// 落库并推进游标。失败时游标与计数都不动，可重试。
async fn run_extraction(state: &AppState, id: i64) -> Result<Value, Response> {
    let (messages, profiles, cursor_to, daily_cap, assistant_rounds, user_name, char_name) = {
        let conn = state.conn()?;
        let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
        // 0.1.15 记忆提取与关系成长都关：整段跳过、不调模型、
        // 不推进游标（重新打开后从原处继续提取，不丢这段聊天）。
        if !c.switches.memory_extract && !c.switches.relationship_growth {
            return Ok(json!({
                "ok": true,
                "skipped": true,
                "reason": "mode_off",
                "extracted_memories": 0,
                "reinforced_memories": 0,
                "address_term": c.address_term,
            }));
        }
        let user_name = user_name_of(&conn);
        let profiles = background_attempt_profiles(&conn);
        if profiles.is_empty() {
            return Err(no_api_key_err());
        }
        let (tl_global, tl_char) = theater_level_flags(&conn, id);
        let daily_cap = if daily_level_allowed(Level::L1) {
            Level::L1
        } else {
            Level::L0
        };
        let last_id: i64 = conn
            .query_row(
                "SELECT COALESCE(last_extract_msg_id,0) FROM relationships WHERE character_id=?1",
                [id],
                |r| r.get(0),
            )
            .unwrap_or(0);
        let mut stmt = conn
            .prepare(
                "SELECT id,role,content,level FROM messages \
                 WHERE character_id=?1 AND kind='daily' AND msg_type<>'opening' AND id>?2 \
                 ORDER BY id ASC LIMIT 60",
            )
            .map_err(db_err)?;
        let rows: Vec<(i64, String, String, String)> = stmt
            .query_map(params![id, last_id], |r| {
                Ok((
                    r.get::<_, i64>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?,
                    r.get::<_, String>(3)?,
                ))
            })
            .map_err(db_err)?
            .filter_map(|r| r.ok())
            .collect();
        drop(stmt);
        if rows.is_empty() {
            let _ = conn.execute(
                "UPDATE relationships SET turns_since_extract=0 WHERE character_id=?1",
                [id],
            );
            return Ok(json!({
                "ok": true,
                "extracted_memories": 0,
                "reinforced_memories": 0,
                "address_term": c.address_term,
            }));
        }
        let cursor_to = rows.last().map(|r| r.0).unwrap_or(last_id);
        // 防串账：超日常上限级别的消息不进提取 prompt（游标仍推进越过它们）。
        let mut transcript = String::new();
        let mut assistant_rounds = 0i64;
        for (_, role, content, level) in &rows {
            let lvl = Level::parse(level).unwrap_or(Level::L2);
            if lvl > daily_cap {
                continue;
            }
            if role == "assistant" {
                assistant_rounds += 1;
            }
            let who = if role == "user" { "对方" } else { &c.name };
            // 注入提取模型前：宏展开，角色的话剥状态栏。
            let cleaned = if role == "assistant" {
                strip_status_bar(content).0
            } else {
                content.clone()
            };
            let expanded = expand_macros(&cleaned, &user_name, &c.name);
            transcript.push_str(&format!("{who}：{}\n", truncate_chars(&expanded, 500)));
        }
        // 0.1.18：主身份性别/代词一句话 + 角色性别/代词；
        // 示例代词按字段生成，未填时用「对方」，不写死他/她。
        let identity = main_identity_of(&conn);
        let user_ref = if identity.pronoun.is_empty() {
            "对方".to_string()
        } else {
            identity.pronoun.clone()
        };
        let char_gender_line = if normalize_gender(&c.gender).is_empty() {
            format!("{}的性别没有填写，称呼{}时用名字或「TA」，不要推断{}的性别与身体特征。\n",
                c.name, c.name, c.name)
        } else {
            format!("{}的性别是{}，称呼{}时用代词「{}」。\n",
                c.name, c.gender, c.name, pronoun_for_gender(&c.gender))
        };
        let system = format!(
            "你是关系与记忆分析器。根据下面{}与对方的日常聊天记录，提取值得长期记住的事，并评估关系变化。\n\
             {}{}\
             只输出一个 JSON 对象，不要输出其它文字，格式：\
             {{\"memories\":[{{\"content\":\"一句陈述\",\"importance\":0.0,\"level\":\"L0\"}}],\
             \"closeness_delta\":0.0,\"trust_delta\":0.0,\"initiative_delta\":0.0,\"address_term\":\"\",\"emotion_delta\":0.0,\"emotion_reason\":\"\"}}\n\
             规则：\n\
             - memories 只记真正值得记住的：对方的喜好、习惯、重要经历、约定、情绪事件；寒暄和流水账不要记。没有就给空数组。content 用第三人称一句陈述（如「{}喜欢喝手冲咖啡」），importance 0-1，level 只能是 L0 或 L1（暧昧亲昵相关才 L1）。\n\
             - 三个 delta 是亲近/信任/主动的变化量，范围 -0.03 到 0.03。证据驱动：记录里有明确证据（对方倾诉、示好、冷淡、争执等）才给非零值，没有证据一律给 0，不要为了变化而变化。\n\
             - address_term：只有当对方在记录里明确希望被这样称呼、或关系明显进了一步时才填新称呼，否则填空字符串。\n\
             - emotion_delta：{}当前心情的变化，范围 -0.5 到 0.5（正=更开心，负=更低落）。有明确情绪事件（被夸、被冷落、吵架、和好、收到惊喜、对方说准备了礼物等）必须给幅度至少 0.3 的非零值（如开心 0.35、委屈 -0.35），不要只给 0.05 这种小数值；没有明确事件才给 0。emotion_reason 用一句话写缘由（如「{}记得{}提过的小事」），没有就填空字符串。\n\
             当前关系：「{}」，亲近 {:.2}，信任 {:.2}，主动 {:.2}，{}称呼对方为「{}」。",
            c.name, char_gender_line, identity.context(), user_ref,
            c.name, user_ref, pronoun_for_gender(&c.gender),
            c.relationship, c.closeness, c.trust, c.initiative, c.name, c.address_term
        );
        let messages = assemble_prompt(
            &system,
            &[("user".to_string(), format!("聊天记录：\n{transcript}"))],
        );
        (
            messages,
            profiles,
            cursor_to,
            daily_cap,
            assistant_rounds,
            user_name,
            c.name.clone(),
        )
    };
    let raw = call_model_background(state, "memory.extract", &profiles, messages)
        .await
        .map_err(model_err)?;
    let result = parse_extract_json(&raw).ok_or_else(|| {
        model_err(model_error_failure("记忆提取没能解析模型返回，稍后会再试"))
    })?;

    let conn = state.conn()?;
    let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
    // 0.1.15 以落库时开关为准（模型调用期间用户可能刚改模式）：
    // 记忆关只停记新记忆，成长关只停三维/称呼/情绪，两者互不拖累。
    let mut extracted = 0usize;
    let mut reinforced = 0usize;
    for m in if c.switches.memory_extract { &result.memories[..] } else { &[] } {
        // level 钳制到日常允许上限，剧场级内容永不借提取进日常记忆。
        let level = m.level.min(daily_cap);
        let content = expand_macros(&m.content, &user_name, &char_name);
        if upsert_memory(&conn, id, &content, m.importance, level)? {
            extracted += 1;
        } else {
            reinforced += 1;
        }
    }
    let growth_on = c.switches.relationship_growth;
    let (closeness_delta, trust_delta, initiative_delta) = if growth_on {
        (result.closeness_delta, result.trust_delta, result.initiative_delta)
    } else { (0.0, 0.0, 0.0) };
    let closeness = clamp01(c.closeness + closeness_delta);
    let trust = clamp01(c.trust + trust_delta);
    let initiative = clamp01(c.initiative + initiative_delta);
    // 称呼（C 批 S3）：手动称呼优先，提取建议与自动演化都不得改；
    // 非手动时提取建议需达阈值才采纳，否则按新三维的有效阶段
    // 自动演化（非亲密关系也渐进，自定义称呼保留）。
    let stage_slot = address_stage_slots(&c)[effective_stage(&c) as usize].clone();
    let address_term = if !growth_on {
        // 成长关：称呼原样保留，提取建议/自动演化都不改。
        c.address_term.clone()
    } else if !stage_slot.is_empty() {
        stage_slot
    } else if c.address_term_manual
        && address_stage_slots(&c).iter().all(|s| s.is_empty()) {
        c.address_term.clone()
    } else {
        match &result.address_term {
            Some(term) if address_term_acceptable_for(term, closeness, &c.relationship) => {
                term.clone()
            }
            _ => {
                let stage = relationship_stage(&c.relationship, closeness, trust, initiative)
                    .max(c.unlocked_stage)
                    .clamp(0, 4);
                auto_upgrade_address(
                    &c.address_term,
                    &c.relationship,
                    stage,
                    closeness,
                    &user_name,
                )
            }
        }
    };
    conn.execute(
        "INSERT OR IGNORE INTO relationships(character_id) VALUES(?1)",
        [id],
    )
    .map_err(db_err)?;
    // 情绪持久化：先按半衰期衰减到现在，再叠加本次变化，钳制 -1..1。
    // 成长关时情绪三字段原样写回，不叠加、不刷新衰减基线。
    let emotion = if growth_on {
        (current_emotion(&c) + result.emotion_delta).clamp(-1.0, 1.0)
    } else { c.emotion_value };
    let emotion_reason = if !growth_on {
        c.emotion_reason.clone()
    } else if result.emotion_delta.abs() > 0.01 && !result.emotion_reason.trim().is_empty() {
        result.emotion_reason.trim().to_string()
    } else if emotion.abs() < 0.1 {
        String::new()
    } else {
        c.emotion_reason.clone()
    };
    conn.execute(
        "UPDATE relationships SET closeness=?1, trust=?2, initiative=?3, address_term=?4, \
         last_extract_msg_id=?5, \
         turns_since_extract=MAX(0, turns_since_extract-?6), \
         emotion_value=?8, emotion_reason=?9, emotion_updated_at=?10 \
         WHERE character_id=?7",
        params![
            closeness,
            trust,
            initiative,
            address_term,
            cursor_to,
            assistant_rounds.max(1),
            id,
            emotion,
            emotion_reason,
            if growth_on { now_iso() } else { c.emotion_updated_at.clone() }
        ],
    )
    .map_err(db_err)?;
    if let Ok(Some(updated)) = load_character(&conn, id) {
        sync_stage(&conn, &updated);
    }
    Ok(json!({
        "ok": true,
        "skipped": false,
        "extracted_memories": extracted,
        "reinforced_memories": reinforced,
        "closeness_delta": closeness_delta,
        "trust_delta": trust_delta,
        "initiative_delta": initiative_delta,
        "address_term": address_term,
    }))
}

async fn extract_memories(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    Ok(ok_json(run_extraction(&state, id).await?))
}


// ---------- 正则规则（仅剧场生效，日常永不应用） ----------

async fn list_regex_rules(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let conn = state.conn()?;
    if load_character(&conn, id)?.is_none() {
        return Err(not_found("角色不存在。"));
    }
    let mut stmt = conn
        .prepare(
            "SELECT id,name,find_regex,replace_string,placement,enabled,level FROM regex_rules \
             WHERE character_id=?1 ORDER BY id ASC",
        )
        .map_err(db_err)?;
    let mut rows: Vec<Value> = Vec::new();
    let mut skipped = 0usize;
    for row in stmt
        .query_map([id], |r| {
            let rule = ParsedRegexRule {
                name: r.get(1)?,
                find_regex: r.get(2)?,
                replace_string: r.get(3)?,
                placement: r.get(4)?,
                enabled: r.get::<_, i64>(5)? != 0,
                level: Level::parse(&r.get::<_, String>(6)?).unwrap_or(Level::L0),
            };
            Ok(regex_rule_json(r.get(0)?, id, &rule))
        })
        .map_err(db_err)?
    {
        match row {
            Ok(v) => rows.push(v),
            Err(_) => skipped += 1,
        }
    }
    drop(stmt);
    if skipped > 0 {
        app_log(
            &state.db_path,
            "ERROR",
            "regex_rules.load",
            &format!("角色 id={id} 有 {skipped} 条正则规则读不出，列表已跳过"),
        );
    }
    Ok(ok_json(Value::Array(rows)))
}

/// 从请求体解析一条规则（本应用字段名，也兼容酒馆字段名）。
fn regex_rule_from_body(body: &Value) -> Result<ParsedRegexRule, Response> {
    if let Some(l) = opt_str(body, "level") {
        if !l.trim().is_empty() && Level::parse(&l).is_none() {
            return Err(bad_request("level 只能是 L0、L1 或 L2。"));
        }
    }
    parse_regex_script(body).ok_or_else(|| bad_request("正则表达式（find_regex）不能为空。"))
}

async fn create_regex_rule(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    let rule = regex_rule_from_body(&body)?;
    let conn = state.conn()?;
    if load_character(&conn, id)?.is_none() {
        return Err(not_found("角色不存在。"));
    }
    let rid = insert_regex_rule(&conn, id, &rule)?;
    Ok((StatusCode::CREATED, Json(regex_rule_json(rid, id, &rule))).into_response())
}

/// 导入正则规则：body {rules: 数组 | 含 regex_scripts 的对象 | 整张酒馆卡}。
/// 与已有规则完全相同的跳过；无效条目跳过。返回 {imported, skipped, total}。
async fn import_regex_rules(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    let input = body.get("rules").cloned().unwrap_or_else(|| body.clone());
    let (rules, mut skipped) = parse_regex_rules_input(&input);
    if rules.len() + skipped > MAX_REGEX_RULES_PER_CHARACTER {
        return Err(bad_request(&format!(
            "正则规则太多（超过 {MAX_REGEX_RULES_PER_CHARACTER} 条），已取消导入（原有数据未改动）。"
        )));
    }
    let mut conn = state.conn()?;
    if load_character(&conn, id)?.is_none() {
        return Err(not_found("角色不存在。"));
    }
    // 整包一个事务：中途失败回滚，不留半成品（M7）。
    let tx = conn
        .transaction()
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    let existing = load_regex_rules(&tx, id);
    let mut imported = 0usize;
    let mut imported_rules: Vec<ParsedRegexRule> = Vec::new();
    for rule in &rules {
        if existing.contains(rule) {
            skipped += 1;
            continue;
        }
        insert_regex_rule(&tx, id, rule)?;
        imported += 1;
        imported_rules.push(rule.clone());
    }
    tx.commit()
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    // S10：试编译统计语法不支持（如环视）的条数，明示给用户；
    // 这类规则仍导入保存，应用时自动跳过，不再静默永不生效。
    let unsupported = count_unsupported_regex_rules(&imported_rules);
    app_log(
        &state.db_path,
        "INFO",
        "regex_rules.import",
        &format!(
            "角色 id={id} 正则导入 {imported} 条，跳过 {skipped} 条，语法不支持 {unsupported} 条"
        ),
    );
    Ok(ok_json(json!({
        "imported": imported,
        "skipped": skipped,
        "unsupported": unsupported,
        "total": imported + skipped,
    })))
}

async fn update_regex_rule(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    let conn = state.conn()?;
    let existing: Option<(i64, ParsedRegexRule)> = conn
        .query_row(
            "SELECT character_id,name,find_regex,replace_string,placement,enabled,level \
             FROM regex_rules WHERE id=?1",
            [id],
            |r| {
                Ok((
                    r.get(0)?,
                    ParsedRegexRule {
                        name: r.get(1)?,
                        find_regex: r.get(2)?,
                        replace_string: r.get(3)?,
                        placement: r.get(4)?,
                        enabled: r.get::<_, i64>(5)? != 0,
                        level: Level::parse(&r.get::<_, String>(6)?).unwrap_or(Level::L0),
                    },
                ))
            },
        )
        .optional()
        .map_err(db_err)?;
    let (character_id, mut rule) = existing.ok_or_else(|| not_found("正则规则不存在。"))?;
    if let Some(name) = opt_str(&body, "name").or_else(|| opt_str(&body, "scriptName")) {
        rule.name = name.trim().to_string();
    }
    if let Some(find) = opt_str(&body, "find_regex").or_else(|| opt_str(&body, "findRegex")) {
        if find.trim().is_empty() {
            return Err(bad_request("正则表达式（find_regex）不能为空。"));
        }
        rule.find_regex = find;
    }
    if let Some(replace) =
        opt_str(&body, "replace_string").or_else(|| opt_str(&body, "replaceString"))
    {
        rule.replace_string = replace;
    }
    if body.get("placement").is_some() {
        rule.placement = normalize_placement_value(body.get("placement"));
    }
    if let Some(b) = opt_bool(&body, "enabled") {
        rule.enabled = b;
    } else if let Some(disabled) = opt_bool(&body, "disabled") {
        rule.enabled = !disabled;
    }
    if let Some(l) = opt_str(&body, "level") {
        rule.level = Level::parse(&l).ok_or_else(|| bad_request("level 只能是 L0、L1 或 L2。"))?;
    }
    conn.execute(
        "UPDATE regex_rules SET name=?1,find_regex=?2,replace_string=?3,placement=?4,enabled=?5,level=?6 \
         WHERE id=?7",
        params![
            rule.name,
            rule.find_regex,
            rule.replace_string,
            rule.placement,
            rule.enabled as i64,
            rule.level.as_str(),
            id
        ],
    )
    .map_err(db_err)?;
    Ok(ok_json(regex_rule_json(id, character_id, &rule)))
}

async fn delete_regex_rule(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let conn = state.conn()?;
    let n = conn
        .execute("DELETE FROM regex_rules WHERE id=?1", [id])
        .map_err(db_err)?;
    if n == 0 {
        return Err(not_found("正则规则不存在。"));
    }
    Ok(ok_json(json!({"ok": true})))
}


// ---------- 0.1.0 生活事件池 + 双城市天气 ----------

fn today_key(local_time: Option<&str>) -> String {
    let (y, m, d) = resolve_local_date(local_time);
    format!("{y:04}-{m:02}-{d:02}")
}

/// 今日生活事件（id, 内容, used_in）。坏行跳过。
fn life_events_today(conn: &Connection, character_id: i64, date: &str) -> Vec<(i64, String, String)> {
    conn.prepare(
        "SELECT CAST(id AS INTEGER),COALESCE(CAST(content AS TEXT),''),COALESCE(CAST(used_in AS TEXT),'') \
         FROM life_events WHERE character_id=?1 AND event_date=?2 ORDER BY id ASC",
    ).and_then(|mut stmt| {
        let rows = stmt.query_map(params![character_id, date], |r| {
            Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?, r.get::<_, String>(2)?))
        })?;
        Ok(rows.filter_map(|r| r.ok()).filter(|(_, c, _)| !c.trim().is_empty()).collect())
    }).unwrap_or_default()
}

/// 生活事件注入文本 + 待标记 id。
/// purpose=chat：全池注入、不标记（靠提示词控制不重复讲）；
/// proactive：只给第一件没在主动消息里讲过的，成功后标记；
/// diary：给没在日记里写过的，成功后标记。
fn life_context(conn: &Connection, c: &CharacterRow, local_time: Option<&str>, purpose: &str)
    -> (String, Vec<i64>)
{
    // 0.1.15 生活线关：已有生活事件不注入（不删数据），
    // 聊天/主动/日记都不带，重新打开后恢复注入。
    if !c.switches.life_events {
        return (String::new(), Vec::new());
    }
    let hour = resolve_local_hour(local_time);
    // 0.1.1 时间截断：只注入已到时段的事件（上午不讲中午的事）。
    let events: Vec<(i64, String, String)> = life_events_today(conn, c.id, &today_key(local_time))
        .into_iter()
        .filter(|(_, content, _)| {
            life_event_period_rank(content)
                .map(|r| r <= period_rank_of_hour(hour)).unwrap_or(true)
        })
        .collect();
    if events.is_empty() { return (String::new(), Vec::new()); }
    match purpose {
        "proactive" => {
            if let Some((id, content, _)) = events.iter().find(|(_, _, used)| !used.contains("proactive")) {
                (format!("【你今天的小事】{content}。这次主动找对方，可以自然地分享这件小事（一句带过，别像汇报）。\n"),
                 vec![*id])
            } else { (String::new(), Vec::new()) }
        }
        "diary" => {
            let fresh: Vec<&(i64, String, String)> = events.iter()
                .filter(|(_, _, used)| !used.contains("diary")).collect();
            if fresh.is_empty() { return (String::new(), Vec::new()); }
            let lines: Vec<String> = fresh.iter().map(|(_, c, _)| format!("- {c}")).collect();
            (format!("【你今天经历的小事】\n{}\n写日记时可以自然带上其中一两件，和聊天里提过的保持一致，不要编造冲突的版本。\n", lines.join("\n")),
             fresh.iter().map(|(id, _, _)| *id).collect())
        }
        _ => {
            let lines: Vec<String> = events.iter().map(|(_, c, _)| format!("- {c}")).collect();
            (format!("【你今天的小事】\n{}\n这是你今天到现在为止真实经历的：聊到相关话题时自然带出一件就够，不要每句都提、不要重复讲同一件、不要编造与之冲突的版本。还没到的时段绝不能当成已经发生来叙述。\n", lines.join("\n")),
             Vec::new())
        }
    }
}

fn mark_life_used(conn: &Connection, ids: &[i64], purpose: &str) {
    for id in ids {
        let _ = conn.execute(
            "UPDATE life_events SET used_in=CASE WHEN used_in='' THEN ?1 ELSE used_in || ',' || ?1 END \
             WHERE id=?2 AND used_in NOT LIKE '%' || ?1 || '%'",
            params![purpose, id],
        );
    }
}

/// 解析模型生成的生活事件 JSON：{"events":["...","..."]} 或裸数组。容错截断。
fn parse_life_events_json(raw: &str) -> Vec<String> {
    let start = raw.find(['{', '[']);
    let end = raw.rfind(['}', ']']);
    let (Some(start), Some(end)) = (start, end) else { return Vec::new() };
    if end < start { return Vec::new(); }
    let Ok(v) = serde_json::from_str::<Value>(&raw[start..=end]) else { return Vec::new() };
    let arr = v.get("events").and_then(|e| e.as_array()).cloned()
        .or_else(|| v.as_array().cloned()).unwrap_or_default();
    arr.iter().filter_map(|x| x.as_str())
        .map(|s| truncate_chars(s.trim(), 120))
        .filter(|s| !s.is_empty()).take(3).collect()
}

/// 生活事件池（0.1.1 按时段分批）：只生成已到时段的事件；
/// 下午/晚上到点再补新时段的，不在上午提前编中午晚上的事。
/// 先记尝试时段防刷屏；有模型走模型，失败/无模型用预设兜底池。
async fn ensure_life_events(state: &AppState, local_time: Option<&str>) {
    ensure_life_events_mode(state, local_time, false).await
}

async fn ensure_life_events_mode(
    state: &AppState,
    local_time: Option<&str>,
    supplement_only: bool,
) {
    let date = today_key(local_time);
    let (hour, minute) = resolve_local_hm(local_time);
    let rank = period_rank_of_hour(hour);
    let attempt_key = format!("{date}#{rank}");
    let ids: Vec<i64> = {
        let Ok(conn) = state.conn() else { return };
        conn.prepare("SELECT CAST(id AS INTEGER) FROM characters ORDER BY CAST(id AS INTEGER) ASC")
            .and_then(|mut stmt| {
                let rows = stmt.query_map([], |r| r.get::<_, i64>(0))?;
                Ok(rows.filter_map(|r| r.ok()).collect())
            }).unwrap_or_default()
    };
    for id in ids {
        let job = {
            let Ok(conn) = state.conn() else { continue };
            let Ok(Some(c)) = load_character(&conn, id) else { continue };
            // 0.1.15 生活线关：不生成新生活事件，也不记尝试
            // （重新打开后当天还能生成）。
            if !c.switches.life_events { continue; }
            let attempted: String = conn.query_row(
                "SELECT COALESCE(life_event_attempt_date,'') FROM character_prefs WHERE character_id=?1",
                [id], |r| r.get(0)).unwrap_or_default();
            // 已尝试过当前或更晚时段就不再生成；旧格式（纯日期）视为已生成全天。
            let attempted_rank = if attempted == date {
                99
            } else if let Some((d, r)) = attempted.split_once('#') {
                if d == date { r.parse::<i32>().unwrap_or(99) } else { -1 }
            } else { -1 };
            if attempted_rank >= rank { continue; }
            let existing = life_events_today(&conn, id, &date);
            // 聊天触发只补新时段，不做首次生成（首次走打开应用的检查），
            // 避免每聊一句多一次模型调用。
            if supplement_only && existing.is_empty() { continue; }
            let _ = conn.execute("INSERT OR IGNORE INTO character_prefs(character_id) VALUES(?1)", [id]);
            let _ = conn.execute(
                "UPDATE character_prefs SET life_event_attempt_date=?1 WHERE character_id=?2",
                params![attempt_key, id]);
            let profiles = background_attempt_profiles(&conn);
            let user_city = get_setting(&conn, "user_city");
            let weather = weather_context(&conn, &c, &user_city);
            (c, profiles, weather, existing)
        };
        let (c, profiles, weather, existing) = job;
        let supplement = !existing.is_empty();
        let mut events: Vec<String> = Vec::new();
        // 0.1.11 生活事件包：装了就从包里按时段轮换取，不再调模型编。
        {
            if let Ok(conn) = state.conn() {
                let pack = crate::plugins::life_events_for_character(&conn, id);
                if !pack.is_empty() {
                    let period = period_of_day(hour);
                    let due: Vec<&String> = pack.iter()
                        .filter(|(p, _)| p == period || p == "any")
                        .map(|(_, t)| t).collect();
                    if !due.is_empty() {
                        // 按日期+角色轮换，同一天稳定、不同天换一件。
                        let seed = date.bytes().fold(id as usize, |a, b| a.wrapping_mul(31) + b as usize);
                        let take = if supplement { 1 } else { 2 };
                        for i in 0..take.min(due.len()) {
                            events.push(due[(seed + i) % due.len()].clone());
                        }
                    }
                }
            }
        }
        if events.is_empty() && !profiles.is_empty() {
            let period = period_of_day(hour);
            let system = format!(
                "你是{}。现在是{} {} {:02}:{:02}。请为你自己编排今天到现在为止（{}）真实经历的 {} 生活小事，贴合你的性格、作息{}。\
                 只写已经发生的时段（现在是{}，绝不能写还没到的中午/下午/晚上发生的事）；每件一句话、具体有画面感、日常向，不要涉及对方，不要超出日常分寸，不要大事。\
                 只输出 JSON：{{\"events\":[\"一句具体的小事\",\"...\"]}}。",
                c.name, date, period, hour, minute, period,
                if supplement { "1-2 件新的" } else { "2-3 件" },
                if weather.is_empty() { String::new() } else { format!("，并参考天气：{}", weather.trim()) },
                period,
            );
            let messages = assemble_prompt(&system, &[("user".to_string(), "生成今天到现在的小事。".to_string())]);
            if let Ok(raw) = call_model_background(state, "life.events", &profiles, messages).await {
                events = parse_life_events_json(&raw);
            }
        }
        // 生成结果再按当前时刻过滤一遍，模型提前编的未来事件直接丢。
        events = filter_life_events_for_hour(events, hour);
        if events.is_empty() && !supplement {
            events = fallback_life_events_at(c.id, &date, hour);
        }
        if let Ok(conn) = state.conn() {
            let current = life_events_today(&conn, id, &date);
            for content in events.iter().take(if supplement { 2 } else { 3 }) {
                if current.iter().any(|(_, old, _)| old == content) { continue; }
                let _ = conn.execute(
                    "INSERT INTO life_events(character_id,event_date,content,used_in,created_at) VALUES(?1,?2,?3,'',?4)",
                    params![id, date, content, now_iso()]);
            }
        }
    }
}

// ----- 天气（open-meteo 免费无 key；查不到静默不注入） -----

fn weather_cache_key(city: &str) -> String {
    format!("weather_cache_{}", city.trim())
}

/// 读天气缓存（3 小时内有效）。返回「城市 晴 18°C」一类短句。
fn cached_weather(conn: &Connection, city: &str) -> Option<String> {
    let city = city.trim();
    if city.is_empty() { return None; }
    let raw = get_setting(conn, &weather_cache_key(city));
    let v: Value = serde_json::from_str(&raw).ok()?;
    let at = v.get("at").and_then(|x| x.as_str())?;
    if days_since(at) * 24.0 > 3.0 { return None; }
    // MET 备源尊重 Expires：过期即失效（3 小时上限同时满足
    // 北欧以外不频繁重查的规矩）。
    if let Some(exp) = v.get("expires_at").and_then(|x| x.as_str()) {
        if let Ok(exp) = chrono::DateTime::parse_from_rfc3339(exp) {
            if chrono::Utc::now() > exp.with_timezone(&chrono::Utc) {
                return None;
            }
        }
    }
    let text = v.get("text").and_then(|x| x.as_str())?.trim().to_string();
    if text.is_empty() { None } else { Some(text) }
}

/// 双城市天气注入（只读缓存，同步组装 prompt 时用；刷新走 refresh_weather）。
fn weather_context(conn: &Connection, c: &CharacterRow, user_city: &str) -> String {
    if !weather_enabled(conn) { return String::new(); }
    let mut lines: Vec<String> = Vec::new();
    if let Some(w) = cached_weather(conn, &c.city) {
        lines.push(format!("你所在的{}今天{}。", c.city.trim(), w));
    }
    let user_city = user_city.trim();
    if !user_city.is_empty() && user_city != c.city.trim() {
        if let Some(w) = cached_weather(conn, user_city) {
            lines.push(format!("对方所在的{}今天{}。", user_city, w));
        }
    }
    weather_context_text(&lines)
}

/// 天气注入措辞（S5 纯函数，可单测）：真实数据行保留，但只作背景
/// 感知——心里有数即可，不主动播报城市+温度；聊到出门/穿衣/冷暖
/// 才自然带过感受；用户主动问天气才报具体数字。删照抄式播报例句。
fn weather_context_text(lines: &[String]) -> String {
    if lines.is_empty() {
        return String::new();
    }
    format!(
        "【天气】{}这是真实查到的天气，只作背景感知：你心里有数就好，\
         不要主动播报城市、温度或天气状况，也不要用报天气的句式说话；\
         只有聊到出门、穿衣、冷暖时，才顺着话自然带过一句感受\
         （比如有点凉、记得多穿点），不报具体数字；\
         只有对方主动问起天气时，才告诉对方具体的城市、天气和温度数字。\n",
        lines.join("")
    )
}

/// 天气失败分类（0.4.1）：限流 / 接口异常 / 查不到城市 / 网络问题，
/// 设置页文案与日志都按类别说人话，不再一律报「缺少当前数据」。
#[derive(Debug)]
struct WeatherError {
    category: &'static str,
    message: String,
}

impl WeatherError {
    fn new(category: &'static str, message: impl Into<String>) -> Self {
        Self { category, message: message.into() }
    }
    fn rate_limited() -> Self {
        Self::new("rate_limited",
            "天气服务暂时限流了（查得太频繁或今日额度用完），不是城市填错；先歇一会儿，晚点会自动再试")
    }
    fn api(status: u16) -> Self {
        Self::new("api_error",
            format!("天气服务暂时异常（HTTP {status}），晚点会自动再试"))
    }
    fn network(timeout: bool) -> Self {
        Self::new("network", if timeout {
            "查天气超时（网络慢或天气服务连不上），晚点会自动再试"
        } else {
            "连不上天气服务（网络问题），晚点会自动再试"
        })
    }
}

/// 失败退避分钟数：限流歇久点（反复重试只会加重限流），
/// 查不到城市一天内不自动重试（改了城市名是新键、手动查可绕过），
/// 网络/接口异常短退避。
fn weather_backoff_minutes(category: &str) -> f64 {
    match category {
        "rate_limited" => 180.0,
        "city_not_found" => 1440.0,
        "api_error" => 60.0,
        _ => 30.0,
    }
}

/// 纯函数：距上次失败 elapsed 分钟时是否还在退避期内。
fn weather_backoff_active(category: &str, elapsed_minutes: f64) -> bool {
    elapsed_minutes >= 0.0 && elapsed_minutes < weather_backoff_minutes(category)
}

fn weather_fail_key(city: &str) -> String {
    format!("weather_fail_{}", city.trim())
}

/// 读失败退避记录；还在退避期内返回类别。记录损坏/时间读不出按无退避。
fn weather_failure_backoff(conn: &Connection, city: &str) -> Option<&'static str> {
    let raw = get_setting(conn, &weather_fail_key(city));
    let v: Value = serde_json::from_str(&raw).ok()?;
    let at = v.get("at").and_then(|x| x.as_str())?;
    // days_since 解析失败回 0 会误判刚失败，先确认时间本身可解析。
    chrono::DateTime::parse_from_rfc3339(at).ok()?;
    let category = match v.get("category").and_then(|x| x.as_str()).unwrap_or("") {
        "rate_limited" => "rate_limited",
        "city_not_found" => "city_not_found",
        "api_error" => "api_error",
        _ => "network",
    };
    if weather_backoff_active(category, days_since(at) * 24.0 * 60.0) {
        Some(category)
    } else {
        None
    }
}

/// 状态码/错误体分类（纯函数，脱敏样本单测）：429=限流，
/// 非 2xx 或 error:true=接口异常；正常返回 None。
fn weather_status_error(status: u16, body: &Value) -> Option<WeatherError> {
    if status == 429 {
        return Some(WeatherError::rate_limited());
    }
    if !(200..300).contains(&status)
        || body.get("error").and_then(|v| v.as_bool()) == Some(true)
    {
        return Some(WeatherError::api(status));
    }
    None
}

/// 解析地理编码返回（纯函数）：Ok(Some)=挑中结果，Ok(None)=没这个城市，
/// Err=限流/接口异常（调用方立即停，不再试其他变体加重限流）。
fn parse_geocode_response(status: u16, body: &Value) -> Result<Option<Value>, WeatherError> {
    if let Some(e) = weather_status_error(status, body) {
        return Err(e);
    }
    if !body.is_object() {
        return Err(WeatherError::new("api_error", "天气服务返回读不懂，晚点会自动再试"));
    }
    match body.get("results").and_then(|r| r.as_array()) {
        Some(results) => Ok(pick_geocode_result(results)),
        None => Ok(None),
    }
}

/// 解析预报返回（纯函数）：先查状态码再找 current，429 不再误报缺数据。
fn parse_forecast_response(status: u16, body: &Value) -> Result<String, WeatherError> {
    if let Some(e) = weather_status_error(status, body) {
        return Err(e);
    }
    let current = body.get("current").ok_or_else(|| WeatherError::new(
        "api_error", "天气服务这次没给当前天气，晚点会自动再试"))?;
    let temp = current.get("temperature_2m").and_then(|v| v.as_f64())
        .ok_or_else(|| WeatherError::new(
            "api_error", "天气服务这次没给温度，晚点会自动再试"))?;
    let code = current.get("weather_code").and_then(|v| v.as_i64()).unwrap_or(-1);
    Ok(format!("{}，约 {:.0}°C", weather_code_label(code), temp))
}


/// 天气查询结果：文本 + 来源（设置页可见标注）+ 切换原因 + 过期时刻。
struct WeatherOutcome {
    text: String,
    source: &'static str,
    fallback_reason: Option<String>,
    expires_at: Option<String>,
}

/// 主源哪些失败切备源（纯函数）：429 限流 / 接口异常切 MET Norway；
/// 查不到城市、网络问题不切（备源也救不了）。
fn should_fallback_to_met(category: &str) -> bool {
    matches!(category, "rate_limited" | "api_error")
}

/// MET 规矩：经纬度截断到 4 位小数（纯函数）。
fn truncate_coord(v: f64) -> f64 {
    (v * 10_000.0).trunc() / 10_000.0
}

/// MET symbol_code 人话（纯函数）：去掉 _day/_night 等后缀再匹配。
fn met_symbol_label(code: &str) -> &'static str {
    let base = code.trim()
        .trim_end_matches("_polartwilight")
        .trim_end_matches("_day")
        .trim_end_matches("_night");
    if base.contains("thunder") { return "雷阵雨"; }
    match base {
        "clearsky" => "晴",
        "fair" => "少云",
        "partlycloudy" => "多云",
        "cloudy" => "阴",
        "fog" => "有雾",
        "lightrain" | "lightrainshowers" => "小雨",
        "rain" | "rainshowers" => "下雨",
        "heavyrain" | "heavyrainshowers" => "大雨",
        "lightsnow" | "lightsnowshowers" => "小雪",
        "snow" | "snowshowers" => "下雪",
        "heavysnow" | "heavysnowshowers" => "大雪",
        "lightsleet" | "sleet" | "heavysleet"
        | "lightsleetshowers" | "sleetshowers" | "heavysleetshowers" => "雨夹雪",
        _ => "天气多变",
    }
}

/// 解析 MET Norway compact 返回（纯函数，脱敏样本单测）：
/// properties.timeseries[0] 的即时温度 + next_1_hours 天气符号。
fn parse_met_response(status: u16, body: &Value) -> Result<String, WeatherError> {
    if let Some(e) = weather_status_error(status, body) {
        return Err(e);
    }
    let first = body.pointer("/properties/timeseries/0").ok_or_else(|| {
        WeatherError::new("api_error", "备源天气这次没给数据，晚点会自动再试")
    })?;
    let temp = first.pointer("/data/instant/details/air_temperature")
        .and_then(|v| v.as_f64())
        .ok_or_else(|| WeatherError::new(
            "api_error", "备源天气这次没给温度，晚点会自动再试"))?;
    let symbol = first.pointer("/data/next_1_hours/summary/symbol_code")
        .or_else(|| first.pointer("/data/next_6_hours/summary/symbol_code"))
        .and_then(|v| v.as_str()).unwrap_or("");
    Ok(format!("{}，约 {:.0}°C", met_symbol_label(symbol), temp))
}

fn weather_geo_key(city: &str) -> String {
    format!("weather_geo_{}", city.trim())
}

/// 读缓存坐标：地理编码结果缓存复用，避免每次重查（也少打主源）。
fn cached_geocode(conn: &Connection, city: &str) -> Option<(f64, f64)> {
    let raw = get_setting(conn, &weather_geo_key(city));
    let v: Value = serde_json::from_str(&raw).ok()?;
    Some((v.get("lat")?.as_f64()?, v.get("lon")?.as_f64()?))
}

/// MET Norway 备源查询：User-Agent 标识应用名+版本+官网/联系邮箱
/// （MET 规矩，缺了会被 403）；坐标截断 4 位；Expires 透传给缓存。
async fn fetch_met_weather(
    state: &AppState, lat: f64, lon: f64,
) -> Result<(String, Option<String>), WeatherError> {
    let resp = state.http
        .get("https://api.met.no/weatherapi/locationforecast/2.0/compact")
        .query(&[("lat", format!("{:.4}", truncate_coord(lat))),
                 ("lon", format!("{:.4}", truncate_coord(lon)))])
        .header("User-Agent",
            "ZhaoshouMuhou/0.4.1 (+https://zsmh.pages.dev; contact siben8@gmail.com)")
        .header("Accept", "application/json")
        .timeout(Duration::from_secs(8))
        .send().await
        .map_err(|e| WeatherError::network(e.is_timeout()))?;
    let status = resp.status().as_u16();
    let expires_at = resp.headers().get("expires")
        .and_then(|h| h.to_str().ok())
        .and_then(|h| chrono::DateTime::parse_from_rfc2822(h).ok())
        .map(|t| t.with_timezone(&chrono::Utc).to_rfc3339());
    let body: Value = resp.json().await.unwrap_or(Value::Null);
    Ok((parse_met_response(status, &body)?, expires_at))
}

/// 刷新双城市天气缓存（异步；失败静默不注入聊天，但写日志、
/// 记录到设置页可见，并退避一段时间不自动重试）。
async fn refresh_weather(state: &AppState, character_id: i64) {
    let cities: Vec<String> = {
        let Ok(conn) = state.conn() else { return };
        let mut out: Vec<String> = Vec::new();
        if let Ok(Some(c)) = load_character(&conn, character_id) {
            if !c.city.trim().is_empty()
                && cached_weather(&conn, &c.city).is_none()
                && weather_failure_backoff(&conn, &c.city).is_none() {
                out.push(c.city.trim().to_string());
            }
        }
        let user_city = get_setting(&conn, "user_city");
        if !user_city.trim().is_empty()
            && !out.iter().any(|x| x == user_city.trim())
            && cached_weather(&conn, &user_city).is_none()
            && weather_failure_backoff(&conn, &user_city).is_none() {
            out.push(user_city.trim().to_string());
        }
        out
    };
    for city in cities {
        refresh_weather_city(state, &city, false).await;
    }
}

async fn refresh_weather_city(state: &AppState, city: &str, force: bool) {
    if let Ok(conn) = state.conn() {
        if !force && cached_weather(&conn, city).is_some() { return; }
        // 退避期内不自动重试；手动「查一下天气」可绕过一般退避，
        // 但限流退避连手动也尊重——再查只会加重限流，设置页已有说明。
        if let Some(category) = weather_failure_backoff(&conn, city) {
            if !force || category == "rate_limited" { return; }
        }
    }
    match fetch_weather_text(state, city).await {
        Ok(outcome) => {
            // 日志记明用了哪个源、为何切换（只记城市/来源/类别）。
            app_log(&state.db_path, "INFO", "weather.fetch",
                &format!("城市「{city}」天气查询成功（来源 {}）{}",
                    outcome.source,
                    outcome.fallback_reason.as_deref()
                        .map(|r| format!("；主源{r}，已自动切换备源"))
                        .unwrap_or_default()));
            if let Ok(conn) = state.conn() {
                let _ = set_setting(&conn, &weather_cache_key(city),
                    &json!({"at": now_iso(), "text": outcome.text,
                            "source": outcome.source,
                            "expires_at": outcome.expires_at}).to_string());
                let _ = set_setting(&conn, &weather_fail_key(city), "");
                record_weather_result(&conn, city, true, &outcome.text, "",
                    outcome.source);
            }
        }
        Err(e) => {
            // 失败写应用日志：只记城市与原因类别/人话，不记密钥与对话。
            app_log(&state.db_path, "WARN", "weather.fetch",
                &format!("城市「{city}」天气查询失败（{}）：{}；{} 分钟内不自动重试",
                    e.category, e.message,
                    weather_backoff_minutes(e.category) as i64));
            if let Ok(conn) = state.conn() {
                let _ = set_setting(&conn, &weather_fail_key(city),
                    &json!({"at": now_iso(), "category": e.category,
                            "error": e.message}).to_string());
                record_weather_result(&conn, city, false, "", &e.message, "");
            }
        }
    }
}

/// 查天气（双源）：坐标优先用缓存，没有才逐个变体试地理编码并缓存；
/// Open-Meteo 主源预报，429 限流/接口异常自动切 MET Norway 备源。
/// 限流/接口异常/网络问题立即停试变体，只有「没这个城市」继续试。
async fn fetch_weather_text(state: &AppState, city: &str) -> Result<WeatherOutcome, WeatherError> {
    let cached = state.conn().ok()
        .and_then(|conn| cached_geocode(&conn, city));
    let (lat, lon) = match cached {
        Some(pair) => pair,
        None => {
            let mut best: Option<Value> = None;
            for variant in weather_city_variants(city) {
                let resp = state.http
                    .get("https://geocoding-api.open-meteo.com/v1/search")
                    .query(&[("name", variant.as_str()), ("count", "5"),
                             ("language", "zh"), ("format", "json")])
                    .timeout(Duration::from_secs(8))
                    .send().await
                    .map_err(|e| WeatherError::network(e.is_timeout()))?;
                let status = resp.status().as_u16();
                let body: Value = resp.json().await.unwrap_or(Value::Null);
                if let Some(picked) = parse_geocode_response(status, &body)? {
                    best = Some(picked);
                    break;
                }
            }
            let first = best.ok_or_else(|| WeatherError::new("city_not_found",
                format!("没找到「{city}」这个城市，试试写全称（如泉州市）")))?;
            let lat = first.get("latitude").and_then(|v| v.as_f64())
                .ok_or_else(|| WeatherError::new("api_error",
                    "天气服务给的城市坐标不完整，晚点会自动再试"))?;
            let lon = first.get("longitude").and_then(|v| v.as_f64())
                .ok_or_else(|| WeatherError::new("api_error",
                    "天气服务给的城市坐标不完整，晚点会自动再试"))?;
            if let Ok(conn) = state.conn() {
                let _ = set_setting(&conn, &weather_geo_key(city),
                    &json!({"lat": lat, "lon": lon, "at": now_iso()}).to_string());
            }
            (lat, lon)
        }
    };
    // 主源预报。
    let primary: Result<String, WeatherError> = async {
        let resp = state.http
            .get("https://api.open-meteo.com/v1/forecast")
            .query(&[
                ("latitude", lat.to_string()), ("longitude", lon.to_string()),
                ("current", "temperature_2m,weather_code".to_string()),
                ("timezone", "auto".to_string()),
            ])
            .timeout(Duration::from_secs(8))
            .send().await
            .map_err(|e| WeatherError::network(e.is_timeout()))?;
        let status = resp.status().as_u16();
        let body: Value = resp.json().await.unwrap_or(Value::Null);
        parse_forecast_response(status, &body)
    }.await;
    match primary {
        Ok(text) => Ok(WeatherOutcome {
            text, source: "open-meteo", fallback_reason: None, expires_at: None,
        }),
        Err(e) if should_fallback_to_met(e.category) => {
            let reason = if e.category == "rate_limited" {
                "限流（HTTP 429）".to_string()
            } else {
                "接口异常".to_string()
            };
            match fetch_met_weather(state, lat, lon).await {
                Ok((text, expires_at)) => Ok(WeatherOutcome {
                    text, source: "met-norway",
                    fallback_reason: Some(reason), expires_at,
                }),
                Err(met_e) => Err(WeatherError::new(e.category, format!(
                    "{}；备源 MET Norway 也没查到（{}），晚点会自动再试",
                    e.message, met_e.message))),
            }
        }
        Err(e) => Err(e),
    }
}

// ---------- 主动消息与日记 ----------

/// 去掉整段包裹的引号（模型偶尔把消息写成「……」或 "……"）。
fn strip_wrapping_quotes(text: &str) -> String {
    let t = text.trim();
    for (open, close) in [('「', '」'), ('“', '”'), ('"', '"')] {
        if t.starts_with(open) && t.ends_with(close) && t.chars().count() >= 2 {
            return t[open.len_utf8()..t.len() - close.len_utf8()].trim().to_string();
        }
    }
    t.to_string()
}

/// 日常上限分级：三条件齐备且阶段够亲近（或亲密关系）才 L1，
/// 否则 L0（L2 永不进日常）。
fn daily_cap_level(conn: &Connection, c: &CharacterRow) -> Level {
    let (tl_global, tl_char) = theater_level_flags(conn, c.id);
    if daily_level_allowed(Level::L1)
        && (effective_stage(c) >= 2 || is_intimate_relationship(&c.relationship))
    {
        Level::L1
    } else {
        Level::L0
    }
}

fn anniversary_json(id: i64, character_id: i64, title: &str, month: i64, day: i64) -> Value { anniversary_json_tz(id, character_id, title, month, day, 480) }
fn anniversary_json_tz(id: i64, character_id: i64, title: &str, month: i64, day: i64, offset_minutes: i32) -> Value {
    json!({
        "id": id,
        "character_id": character_id,
        "title": title,
        "month": month,
        "day": day,
        "is_today": anniversary_is_today(month as u32, day as u32, local_date_hour_with_offset(offset_minutes).0),
    })
}

/// 手账「关系变化」记录：阶段上升时落的一句话，最新在前。
async fn list_relationship_events(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let conn = state.conn()?;
    let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
    sync_stage(&conn, &c);
    let mut stmt = conn
        .prepare(
            "SELECT CAST(id AS INTEGER),COALESCE(CAST(from_stage AS INTEGER),0),\
             COALESCE(CAST(to_stage AS INTEGER),0),COALESCE(CAST(note AS TEXT),''),\
             COALESCE(CAST(created_at AS TEXT),'') FROM relationship_events \
             WHERE character_id=?1 ORDER BY id DESC LIMIT 50",
        )
        .map_err(db_err)?;
    let rows: Vec<Value> = stmt
        .query_map([id], |r| {
            Ok(json!({
                "id": r.get::<_, i64>(0)?,
                "from_stage": r.get::<_, i64>(1)?,
                "to_stage": r.get::<_, i64>(2)?,
                "note": r.get::<_, String>(3)?,
                "created_at": r.get::<_, String>(4)?,
            }))
        })
        .map_err(db_err)?
        .filter_map(|r| r.ok())
        .collect();
    Ok(ok_json(json!({ "events": rows })))
}

async fn list_anniversaries(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Query(q): Query<HashMap<String,String>>,
) -> ApiResult {
    let offset_minutes = tz_offset_of(&q);
    let conn = state.conn()?;
    let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
    let mut stmt = conn
        .prepare(
            "SELECT CAST(id AS INTEGER),COALESCE(CAST(title AS TEXT),''),\
             COALESCE(CAST(month AS INTEGER),1),COALESCE(CAST(day AS INTEGER),1) \
             FROM anniversaries WHERE character_id=?1 ORDER BY month ASC, day ASC, id ASC",
        )
        .map_err(db_err)?;
    let rows: Vec<Value> = stmt
        .query_map([id], |r| {
            Ok(anniversary_json_tz(
                r.get(0)?,
                id,
                &r.get::<_, String>(1)?,
                r.get::<_, i64>(2)?,
                r.get::<_, i64>(3)?,
                offset_minutes,
            ))
        })
        .map_err(db_err)?
        .filter_map(|r| r.ok())
        .collect();
    Ok(ok_json(json!({
        "anniversaries": rows,
        "met_date": met_date_with_offset(&c, offset_minutes).map(|(y, m, d)| format!("{y:04}-{m:02}-{d:02}")),
        "days_together": met_date_with_offset(&c, offset_minutes).map(|met| days_together(met, local_date_hour_with_offset(offset_minutes).0)),
    })))
}

async fn create_anniversary(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Json(body): Json<Value>,
) -> ApiResult {
    let conn = state.conn()?;
    if load_character(&conn, id)?.is_none() {
        return Err(not_found("角色不存在。"));
    }
    let title = opt_str(&body, "title").unwrap_or_default();
    let month = opt_i64(&body, "month").unwrap_or(0);
    let day = opt_i64(&body, "day").unwrap_or(0);
    let (title, month, day) =
        validate_anniversary(&title, month, day).map_err(|m| bad_request(&m))?;
    conn.execute(
        "INSERT INTO anniversaries(character_id,title,month,day,created_at) VALUES(?1,?2,?3,?4,?5)",
        params![id, title, month, day, now_iso()],
    )
    .map_err(db_err)?;
    let new_id = conn.last_insert_rowid();
    Ok((
        StatusCode::CREATED,
        Json(anniversary_json(new_id, id, &title, month as i64, day as i64)),
    )
        .into_response())
}

async fn delete_anniversary(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let conn = state.conn()?;
    let n = conn
        .execute("DELETE FROM anniversaries WHERE id=?1", [id])
        .map_err(db_err)?;
    if n == 0 {
        return Err(not_found("这个日子不存在了。"));
    }
    Ok(ok_json(json!({ "ok": true })))
}

/// 主动消息：POST {local_time?, force?}。
/// off -> {sent:false, reason:"off"}（force 也不能发）；
/// 间隔未到 -> {sent:false, reason:"not_due", next_at}（rare24h/normal8h/often3h）；
/// 无密钥 -> {sent:false, reason:"no_api_key"}（不报错）；
/// 成功 -> {sent:true, message:{...}, content, address_term}，落 daily 并更新 last_proactive_at。
async fn proactive_message(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    body: Option<Json<Value>>,
) -> ApiResult {
    state.mark_foreground();
    let body = body.map(|Json(v)| v).unwrap_or_else(|| json!({}));
    let local_time = opt_str(&body, "local_time");
    let force = opt_bool(&body, "force").unwrap_or(false);
    // S10：同 chat，天气刷新后台跑，本轮用旧缓存不阻塞主动消息。
    {
        let bg_state = state.clone();
        tokio::spawn(async move { refresh_weather(&bg_state, id).await; });
    }

    // 同步块一：判定。未到/关闭/无密钥都以 sent:false 正常返回。
    let (c, user_name, l1_allowed) = {
        let conn = state.conn()?;
        let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
        // 0.1.15 主动关（模式/单项开关）：手动 force 也不生成，
        // 与 proactive_freq=off 区分 reason，方便前端提示去改模式。
        if !c.switches.proactive {
            return Ok(ok_json(json!({"sent": false, "reason": "mode_off"})));
        }
        conn.execute(
            "INSERT OR IGNORE INTO character_prefs(character_id,theater_level_enabled,proactive_freq,level) \
             VALUES(?1,0,'normal','L0')",
            [id],
        )
        .map_err(db_err)?;
        let (freq, last_proactive_at): (String, Option<String>) = conn
            .query_row(
                "SELECT proactive_freq,last_proactive_at FROM character_prefs WHERE character_id=?1",
                [id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .unwrap_or_else(|_| ("normal".to_string(), None));
        let decision = proactive_decision(
            &freq,
            last_proactive_at.as_deref().and_then(parse_iso_utc),
            chrono::Utc::now(),
            force,
        );
        match decision {
            ProactiveDecision::Off => {
                return Ok(ok_json(json!({"sent": false, "reason": "off"})));
            }
            ProactiveDecision::NotDue { next_at } => {
                return Ok(ok_json(json!({
                    "sent": false,
                    "reason": "not_due",
                    "next_at": format_iso_utc(next_at),
                    "last_proactive_at": last_proactive_at,
                })));
            }
            ProactiveDecision::Due => {}
        }
        // 0.1.11 作息包：当前时段标了不主动（如睡觉/上班）就不打扰；
        // 用户手动点「让她主动找我」(force) 不受此限。
        if !force {
            if let Some((_, false)) = crate::plugins::routine_for_character(
                &conn, id, resolve_local_hour(local_time.as_deref())) {
                return Ok(ok_json(json!({"sent": false, "reason": "routine_quiet"})));
            }
        }
        if !force {
            let (on, start_h, start_m, end_h, end_m) = quiet_hours(&conn);
            if on && in_quiet_minutes(
                resolve_local_minutes(local_time.as_deref()) as i64,
                start_h * 60 + start_m,
                end_h * 60 + end_m,
            ) {
                return Ok(ok_json(json!({"sent": false, "reason": "quiet_hours"})));
            }
        }
        if background_attempt_profiles(&conn).is_empty() {
            return Ok(ok_json(json!({"sent": false, "reason": "no_api_key"})));
        }
        let l1_allowed = daily_cap_level(&conn, &c) == Level::L1;
        (c, user_name_of(&conn), l1_allowed)
    };

    // 同步块二：组装 prompt（人设+关系三维+称呼+时间+日常分级过滤的记忆/世界书）。
    let (messages, profiles, life_used_ids, weekly_used_id) = {
        let conn = state.conn()?;
        let profiles = background_attempt_profiles(&conn);
        let (tl_global, tl_char) = theater_level_flags(&conn, id);
        let age = c.age;
        let allowed = |l: Level| daily_level_allowed(l);
        // 最近几条日常（分级过滤、剥状态、宏展开），免得主动消息和刚聊的重复。
        let mut stmt = conn
            .prepare(
                "SELECT role,content,level FROM messages \
                 WHERE character_id=?1 AND kind='daily' AND msg_type<>'opening' \
                 ORDER BY id DESC LIMIT 12",
            )
            .map_err(db_err)?;
        let mut recent: Vec<(String, String)> = stmt
            .query_map([id], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?,
                ))
            })
            .map_err(db_err)?
            .filter_map(|r| r.ok())
            .filter(|(_, _, level)| Level::parse(level).map(|l| allowed(l)).unwrap_or(false))
            .take(6)
            .map(|(role, content, _)| {
                let cleaned = if role == "assistant" {
                    strip_status_bar(&content).0
                } else {
                    content
                };
                (role, expand_macros(&cleaned, &user_name, &c.name))
            })
            .collect();
        drop(stmt);
        recent.reverse();
        let hit_text = recent
            .iter()
            .map(|(_, content)| content.as_str())
            .collect::<Vec<_>>()
            .join("\n");
        let query = recent.last().map(|(_, c)| c.clone()).unwrap_or_default();
        let ctx = collect_context(&conn, id, &query, &hit_text, &allowed, &user_name, &c.name)?;

        let mut system = base_system(&c, local_time.as_deref(), &user_name, &main_identity_of(&conn), true);
        system.push_str("你想主动给对方发一条消息——不是回复，是你先开口找对方。\n");
        system.push_str(&proactive_tone(&c.relationship, c.closeness, l1_allowed));
        system.push('\n');
        system.push_str(&emoji_guidance(&c));
        {
            let recent_assistant: Vec<String> = recent.iter()
                .filter(|(role, _)| role == "assistant")
                .map(|(_, content)| content.clone()).collect();
            system.push_str(&topic_guidance(&c, &recent_assistant));
        }
        if l1_allowed {
            system.push_str("这是日常消息：剧场级内容只属于小剧场，这里自然带过、不要展开。\n");
        } else {
            system.push_str("这是日常消息：保持日常分寸，不写超出日常分寸的内容。\n");
        }
        append_daily_status_fields(&mut system, &conn, &c);
        system.push_str(&anniversary_context(&conn, &c, local_time.as_deref()));
        system.push_str(&emotion_context(&c));
        let (life_text, life_ids) = life_context(&conn, &c, local_time.as_deref(), "proactive");
        system.push_str(&life_text);
        // 0.1.16 生活线推进进主动消息，成功后标记防重复。
        let (weekly_text, weekly_id) = weekly_context(&conn, &c, local_time.as_deref(), "proactive");
        system.push_str(&weekly_text);
        system.push_str(&shared_context(&conn, &c, local_time.as_deref()));
        system.push_str(&weather_context(&conn, &c, &get_setting(&conn, "user_city")));
        // 0.5.0 今日事实单 + 日常话题：与聊天共用同一份事实。
        system.push_str(&daily_fact_context(&conn, &c, local_time.as_deref(), "proactive"));
        {
            let recent_assistant: Vec<String> = recent.iter()
                .filter(|(role, _)| role == "assistant")
                .map(|(_, content)| content.clone()).collect();
            let recent_user: Vec<String> = recent.iter()
                .filter(|(role, _)| role == "user")
                .map(|(_, content)| content.clone()).collect();
            system.push_str(&daily_topic_context(
                &conn, &c, local_time.as_deref(), &recent_assistant, &recent_user, "proactive"));
        }
        append_context(&mut system, &ctx);
        if !recent.is_empty() {
            system.push_str("【你们最近聊的】\n");
            for (role, content) in &recent {
                let who = if role == "user" { "对方" } else { "你" };
                system.push_str(&format!("{who}：{}\n", truncate_chars(content, 200)));
            }
        }
        system.push_str(
            &format!(
                "只输出这一条消息本身：一句自然的话（最多两句），像真人随手发消息，口语、具体、贴合现在的时间。\
                 这次优先{}，像分享日常而不是客服问候；也可以顺带问一句近况或表达想念。\
                 不要旁白、不要括号动作、不要引号包裹，不要提自己是 AI。\n",
                proactive_share_hint(resolve_local_hour(local_time.as_deref()), c.id)
            ),
        );
        let mut messages = assemble_prompt(
            &system,
            &[("user".to_string(), "（请你主动发一条消息。）".to_string())],
        );
        push_post_history(&mut messages, &c, &user_name, false);
        (messages, profiles, life_ids, weekly_id)
    };
    // 主动消息常由后台触发：模型失败不报错崩掉，返回 sent:false + error code，
    // 不落消息、不更新 last_proactive_at，下次可重试。
    let raw = match call_model_with_fallback(&state, &profiles, messages).await {
        Ok(raw) => raw,
        Err((code, message)) => {
            return Ok(ok_json(json!({
                "sent": false,
                "reason": code,
                "error": {"code": code, "message": message, "retryable": true},
            })));
        }
    };
    let (clean, _) = strip_status_bar(&expand_macros(&raw, &user_name, &c.name));
    let content = strip_wrapping_quotes(&clean);
    if content.is_empty() {
        let (code, message) = model_empty_failure();
        return Ok(ok_json(json!({
            "sent": false,
            "reason": code,
            "error": {"code": code, "message": message, "retryable": true},
        })));
    }
    let level = if l1_allowed { "L1" } else { "L0" };
    let created_at = now_iso();
    let conn = state.conn()?;
    conn.execute(
        "INSERT INTO messages(character_id,kind,msg_type,role,content,level,created_at) \
         VALUES(?1,'daily','chat','assistant',?2,?3,?4)",
        params![id, content, level, created_at],
    )
    .map_err(db_err)?;
    let message_id = conn.last_insert_rowid();
    conn.execute(
        "UPDATE character_prefs SET last_proactive_at=?1 WHERE character_id=?2",
        params![created_at, id],
    )
    .map_err(db_err)?;
    mark_life_used(&conn, &life_used_ids, "proactive");
    if let Some(line_id) = weekly_used_id {
        mark_weekly_mentioned(&conn, line_id, &today_key(local_time.as_deref()));
    }
    Ok(ok_json(json!({
        "sent": true,
        "message": {
            "id": message_id,
            "kind": "daily",
            "msg_type": "chat",
            "role": "assistant",
            "content": content,
            "level": level,
            "session_id": null,
            "created_at": created_at,
            "status": [],
        },
        "content": content,
        "address_term": c.address_term,
    })))
}

/// 日记给界面的 JSON：落库 created_at 是 UTC，出口换算成本地
/// （UTC+8）ISO 再给界面，界面截取显示的日期/时间与正文对得上
/// （凌晨 01:53 生成的不再标成前一天 17:53）。备份导出走原始
/// 落库值，不经这里。口径见 domain::diary_display_created_at。
fn diary_json(id: i64, character_id: i64, content: &str, level: &str, created_at: &str, offset_minutes: i32) -> Value {
    json!({
        "id": id,
        "character_id": character_id,
        "content": content,
        "level": level,
        "created_at": diary_display_created_at_with_offset(created_at, offset_minutes),
    })
}

async fn list_diaries(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    Query(q): Query<HashMap<String, String>>,
) -> ApiResult {
    // 前端传手机时区偏移（分钟），缺省 UTC+8 兼容旧版。
    let offset_minutes: i32 = q.get("tz_offset_minutes")
        .and_then(|v| v.parse().ok())
        .filter(|v| (-720..=840).contains(v))
        .unwrap_or(480);
    let conn = state.conn()?;
    if load_character(&conn, id)?.is_none() {
        return Err(not_found("角色不存在。"));
    }
    let mut stmt = conn
        .prepare(
            "SELECT id,content,level,created_at FROM diaries \
             WHERE character_id=?1 ORDER BY id DESC",
        )
        .map_err(db_err)?;
    let mut rows: Vec<Value> = Vec::new();
    let mut skipped = 0usize;
    for row in stmt
        .query_map([id], |r| {
            Ok(diary_json(
                r.get(0)?,
                id,
                &r.get::<_, String>(1)?,
                &r.get::<_, String>(2)?,
                &r.get::<_, String>(3)?,
                offset_minutes,
            ))
        })
        .map_err(db_err)?
    {
        match row {
            Ok(v) => rows.push(v),
            Err(_) => skipped += 1,
        }
    }
    drop(stmt);
    if skipped > 0 {
        app_log(
            &state.db_path,
            "ERROR",
            "diaries.load",
            &format!("角色 id={id} 有 {skipped} 篇日记读不出，列表已跳过"),
        );
    }
    Ok(ok_json(Value::Array(rows)))
}

/// 生成今日日记：POST {local_time?, force?}。
/// 今日已有且非 force -> {diary, created:false}；今日日常素材 <2 条 -> 400 中文提示；
/// 成功 -> {diary, created:true}，level 为日常上限，素材按日常分级过滤。
async fn generate_diary(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
    body: Option<Json<Value>>,
) -> ApiResult {
    let body = body.map(|Json(v)| v).unwrap_or_else(|| json!({}));
    let local_time = opt_str(&body, "local_time");
    let force = opt_bool(&body, "force").unwrap_or(false);
    state.mark_foreground();
    let value = generate_diary_inner(&state, id, local_time.as_deref(), force, false).await?;
    Ok(ok_json(value))
}

/// 日记生成核心（手动按钮与自动写共用）：今日已有绝不重复（非 force），
/// 素材门槛沿用 diary_generate_decision。
async fn generate_diary_inner(
    state: &AppState,
    id: i64,
    local_time: Option<&str>,
    force: bool,
    background: bool,
) -> Result<Value, Response> {
    let local_time = local_time.map(|v| v.to_string());
    refresh_weather(state, id).await;
    let today = resolve_local_date(local_time.as_deref());
    let offset_minutes = resolve_tz_offset_minutes(local_time.as_deref());

    let (messages, profiles, c, user_name, cap, life_used_ids, weekly_used_id) = {
        let conn = state.conn()?;
        let c = load_character(&conn, id)?.ok_or_else(|| not_found("角色不存在。"))?;
        let user_name = user_name_of(&conn);
        let cap = daily_cap_level(&conn, &c);

        // 今日已有日记（最新一篇）。
        let existing_today: Option<Value> = {
            let mut stmt = conn
                .prepare(
                    "SELECT id,content,level,created_at FROM diaries \
                     WHERE character_id=?1 ORDER BY id DESC",
                )
                .map_err(db_err)?;
            let rows: Vec<(i64, String, String, String)> = stmt
                .query_map([id], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)))
                .map_err(db_err)?
                .filter_map(|r| r.ok())
                .collect();
            rows.into_iter()
                .find(|(_, _, _, created_at)| diary_is_today_with_offset(created_at, today, offset_minutes))
                .map(|(did, content, level, created_at)| {
                    diary_json(did, id, &content, &level, &created_at, offset_minutes)
                })
        };

        // 0.1.15 日记关：不生成新日记（手动 force 也不写）；
        // 今日已有照常返回，已有日记不删。
        if !c.switches.diary {
            return Ok(match existing_today {
                Some(diary) => json!({"diary": diary, "created": false}),
                None => json!({
                    "diary": null, "created": false,
                    "skipped": true, "reason": "mode_off",
                }),
            });
        }

        // 今日日常素材：分级过滤（level <= 日常上限，L2 永不进），开场白不算聊天。
        let material: Vec<(String, String)> = {
            let mut stmt = conn
                .prepare(
                    "SELECT role,content,level,created_at FROM messages \
                     WHERE character_id=?1 AND kind='daily' AND msg_type='chat' \
                     ORDER BY id DESC LIMIT 200",
                )
                .map_err(db_err)?;
            let mut rows: Vec<(String, String)> = stmt
                .query_map([id], |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, String>(2)?,
                        r.get::<_, String>(3)?,
                    ))
                })
                .map_err(db_err)?
                .filter_map(|r| r.ok())
                .filter(|(_, _, level, created_at)| {
                    Level::parse(level).map(|l| l <= cap).unwrap_or(false)
                        && diary_is_today_with_offset(created_at, today, offset_minutes)
                })
                .take(40)
                .map(|(role, content, _, _)| {
                    let cleaned = if role == "assistant" {
                        strip_status_bar(&content).0
                    } else {
                        content
                    };
                    (role, expand_macros(&cleaned, &user_name, &c.name))
                })
                .collect();
            rows.reverse();
            rows
        };

        match diary_generate_decision(existing_today.is_some(), force, material.len()) {
            DiaryDecision::ReturnExisting => {
                return Ok(json!({
                    "diary": existing_today.unwrap(),
                    "created": false,
                }));
            }
            DiaryDecision::InsufficientMessages => {
                return Err(bad_request(
                    "今天还没怎么聊过呢，先和TA聊几句，再来写今天的日记吧。",
                ));
            }
            DiaryDecision::Generate => {}
        }

        let profiles = background_attempt_profiles(&conn);
        if profiles.is_empty() {
            return Err(no_api_key_err());
        }
        let mut transcript = String::new();
        for (role, content) in &material {
            let who = if role == "user" {
                if user_name.trim().is_empty() {
                    "对方".to_string()
                } else {
                    user_name.trim().to_string()
                }
            } else {
                "我".to_string()
            };
            transcript.push_str(&format!("{who}：{}\n", truncate_chars(content, 400)));
        }
        let mut system = base_system(&c, local_time.as_deref(), &user_name, &main_identity_of(&conn), true);
        system.push_str(&anniversary_context(&conn, &c, local_time.as_deref()));
        system.push_str(&emotion_context(&c));
        let (life_text, life_ids) = life_context(&conn, &c, local_time.as_deref(), "diary");
        system.push_str(&life_text);
        let (weekly_text, weekly_id) = weekly_context(&conn, &c, local_time.as_deref(), "diary");
        system.push_str(&weekly_text);
        system.push_str(&weather_context(&conn, &c, &get_setting(&conn, "user_city")));
        // 0.5.0 今日事实单：日记与聊天/主动共用同一份事实。
        system.push_str(&daily_fact_context(&conn, &c, local_time.as_deref(), "diary"));
        // 0.1.10 日记改版：以 TA 自己的生活为主，用户只是生活一部分。
        // 阶段越深用户占比自然升高，但自己的生活永不归零。
        let stage = effective_stage(&c);
        let user_share = match stage {
            0 => "对方在你生活里还只是刚认识的人，日记里最多顺带提一句，主体是你自己的日子",
            1 => "对方是熟悉的人了，可以自然提到，但主体仍是你自己的生活，大约七成写自己、三成写和对方有关的事",
            2 => "对方已经走进你的日常，可以多写一点，但仍要留一半以上给你自己的工作、作息、身边人和小心事",
            3 => "对方是你交心的人，日记里可以常有对方，但不要整篇围着对方转，你自己的生活和情绪同样要写",
            _ => "对方已经是你生活的一部分，可以自然地多写，但你依然有自己的日子、朋友和心事，不要每篇只写对方",
        };
        system.push_str(diary_time_scope(resolve_local_hour(local_time.as_deref())));
        system.push('\n');
        system.push_str(&format!(
            "现在你要以第一人称写今天（{}年{}月{}日）的日记。日记写的是你自己的生活：你的工作或学业、作息、身边的人、今天发生的小事、你的心情和没说出口的话。{user_share}。不要把日记写成和对方的聊天记录复述，也不要每段都提到对方。\n",
            today.0, today.1, today.2
        ));
        if cap == Level::L1 {
            system.push_str("日记是私密的：可以写暧昧心动的心情，但剧场级细节只属于小剧场，这里不展开。\n");
        } else {
            system.push_str("保持日常分寸，不写超出日常分寸的内容。\n");
        }
        system.push_str(
            "只输出日记正文：像真人写日记那样自然、具体、有细节，150-400 字，可以分段；\
             不要标题、不要日期落款、不要旁白解说，不要提自己是 AI。\n",
        );
        let mut messages = assemble_prompt(
            &system,
            &[("user".to_string(), format!(
                "今天你和对方聊了这些（这只是你今天生活的一部分，写日记时挑真正触动你的带一两处即可，不要逐条复述）：\n{transcript}"))],
        );
        push_post_history(&mut messages, &c, &user_name, false);
        (messages, profiles, c, user_name, cap, life_ids, weekly_id)
    };
    // 自动写日记是后台活：聊天进行中让路、失败退避；手动写不挡。
    let raw = if background {
        call_model_background(state, "diary.auto", &profiles, messages).await
    } else {
        call_model_with_fallback(state, &profiles, messages).await
    }
    .map_err(model_err)?;
    let (clean, _) = strip_status_bar(&expand_macros(&raw, &user_name, &c.name));
    let content = clean.trim().to_string();
    if content.is_empty() {
        return Err(model_err(model_empty_failure()));
    }
    // 归属日 = 组装提示词/筛选素材时的本地日（today，凌晨生成归
    // 当天）；模型调用跨午夜返回时时间戳收回归属日，不错归次日。
    let created_at = diary_created_at_for_day_with_offset(&now_iso(), today, resolve_tz_offset_minutes(local_time.as_deref()));
    let conn = state.conn()?;
    conn.execute(
        "INSERT INTO diaries(character_id,content,level,created_at) VALUES(?1,?2,?3,?4)",
        params![id, content, cap.as_str(), created_at],
    )
    .map_err(db_err)?;
    let diary_id = conn.last_insert_rowid();
    mark_life_used(&conn, &life_used_ids, "diary");
    if let Some(line_id) = weekly_used_id {
        mark_weekly_mentioned(&conn, line_id, &today_key(local_time.as_deref()));
    }
    Ok(json!({
        "diary": diary_json(diary_id, id, &content, cap.as_str(), &created_at, resolve_tz_offset_minutes(local_time.as_deref())),
        "created": true,
    }))
}

/// 日记自动写（0.0.20）：打开应用/进对话或手账时前端后台调用。
/// 每角色每天最多自动写一篇：今日已有跳过、素材不足跳过（不记尝试，
/// 之后聊够了还能触发）、当天已自动尝试过（无论成败）不再重试防刷屏。
/// 单个角色失败静默跳过，不影响其他角色与界面。
async fn diaries_auto_check(
    State(state): State<Arc<AppState>>,
    body: Option<Json<Value>>,
) -> ApiResult {
    let body = body.map(|Json(v)| v).unwrap_or_else(|| json!({}));
    let local_time = opt_str(&body, "local_time");
    let today = resolve_local_date(local_time.as_deref());
    let offset_minutes = resolve_tz_offset_minutes(local_time.as_deref());
    let today_key = format!("{:04}-{:02}-{:02}", today.0, today.1, today.2);
    // 0.1.0：打开应用/进对话时先生成今日生活事件池（每角色每天一次，失败兜底不刷屏）。
    ensure_life_events(&state, local_time.as_deref()).await;
    // 0.5.0 今日事实单：生活事件池先有，再组装落库（模型只压缩措辞）。
    ensure_daily_facts(&state, local_time.as_deref()).await;
    let ids: Vec<i64> = {
        let conn = state.conn()?;
        let mut stmt = conn
            .prepare("SELECT CAST(id AS INTEGER) FROM characters ORDER BY CAST(id AS INTEGER) ASC")
            .map_err(db_err)?;
        let rows = stmt
            .query_map([], |r| r.get::<_, i64>(0))
            .map_err(db_err)?
            .filter_map(|r| r.ok())
            .collect();
        rows
    };
    let mut created = 0usize;
    for id in ids {
        // 预检：今日已有 / 当天已尝试 / 素材不足 -> 跳过（素材不足不记尝试）。
        let should_try = {
            let conn = match state.conn() {
                Ok(c) => c,
                Err(_) => continue,
            };
            let c = match load_character(&conn, id) {
                Ok(Some(c)) => c,
                _ => continue,
            };
            // 0.1.15 日记关：自动写跳过且不记尝试，
            // 重新打开后当天还能自动写。
            if !c.switches.diary {
                continue;
            }
            let attempted: String = conn
                .query_row(
                    "SELECT COALESCE(diary_auto_attempt_date,'') FROM character_prefs WHERE character_id=?1",
                    [id],
                    |r| r.get(0),
                )
                .unwrap_or_default();
            if attempted == today_key {
                false
            } else {
                let has_today = {
                    let mut stmt = match conn.prepare(
                        "SELECT created_at FROM diaries WHERE character_id=?1 ORDER BY id DESC LIMIT 20",
                    ) {
                        Ok(s) => s,
                        Err(_) => continue,
                    };
                    let found = stmt
                        .query_map([id], |r| r.get::<_, String>(0))
                        .map(|rows| {
                            rows.filter_map(|r| r.ok())
                                .any(|at| diary_is_today_with_offset(&at, today, offset_minutes))
                        })
                        .unwrap_or(false);
                    found
                };
                if has_today {
                    false
                } else {
                    // 素材门槛与手动一致：今日日常消息（分级过滤）>=2 条。
                    let cap = daily_cap_level(&conn, &c);
                    let mut stmt = match conn.prepare(
                        "SELECT level,created_at FROM messages \
                         WHERE character_id=?1 AND kind='daily' AND msg_type='chat' \
                         ORDER BY id DESC LIMIT 200",
                    ) {
                        Ok(s) => s,
                        Err(_) => continue,
                    };
                    let material = stmt
                        .query_map([id], |r| {
                            Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
                        })
                        .map(|rows| {
                            rows.filter_map(|r| r.ok())
                                .filter(|(level, at)| {
                                    Level::parse(level).map(|l| l <= cap).unwrap_or(false)
                                        && diary_is_today_with_offset(at, today, offset_minutes)
                                })
                                .count()
                        })
                        .unwrap_or(0);
                    material >= 2
                }
            }
        };
        if !should_try {
            continue;
        }
        // 先记尝试日期再生成：失败当天也不再自动重试，防刷屏/防重复调用模型。
        if let Ok(conn) = state.conn() {
            let _ = conn.execute(
                "INSERT OR IGNORE INTO character_prefs(character_id) VALUES(?1)",
                [id],
            );
            let _ = conn.execute(
                "UPDATE character_prefs SET diary_auto_attempt_date=?1 WHERE character_id=?2",
                params![today_key, id],
            );
        }
        match generate_diary_inner(&state, id, local_time.as_deref(), false, true).await {
            Ok(v) => {
                if v.get("created").and_then(|x| x.as_bool()) == Some(true) {
                    created += 1;
                }
            }
            Err(_) => {
                // 静默：自动写失败不打扰用户，手动按钮还在。
                app_log(
                    &state.db_path,
                    "WARN",
                    "diary.auto",
                    "自动日记生成失败，已跳过（当天不再自动重试）",
                );
            }
        }
    }
    Ok(ok_json(json!({"ok": true, "created": created})))
}

// ---------- 备份 ----------

/// 导出子表行：单行读不出只跳过那一行并记日志，不让整个角色/整份
/// 备份导出失败；各查询已做 CAST 严格类型容错，跳过应极少发生。
/// 返回 (行, 跳过的坏行数)，跳过数汇总进导出响应的完整性标记（M7），
/// 用户拿到残缺备份时能看出来，而不是「看起来成功」。
fn query_json_rows(
    conn: &Connection,
    db_path: &std::path::Path,
    label: &str,
    sql: &str,
    character_id: i64,
    map: impl Fn(&rusqlite::Row) -> rusqlite::Result<Value>,
) -> Result<(Vec<Value>, usize), Response> {
    let mut stmt = conn.prepare(sql).map_err(|e| {
        app_log(
            db_path,
            "ERROR",
            "backup.export",
            &format!("角色 id={character_id} 的 {label} 导出查询失败：{e}"),
        );
        db_err(e)
    })?;
    let mut rows = Vec::new();
    let mut skipped = 0usize;
    for row in stmt.query_map([character_id], map).map_err(db_err)? {
        match row {
            Ok(v) => rows.push(v),
            Err(_) => skipped += 1,
        }
    }
    if skipped > 0 {
        app_log(
            db_path,
            "ERROR",
            "backup.export",
            &format!("角色 id={character_id} 的 {label} 有 {skipped} 行读不出，导出时已跳过"),
        );
    }
    Ok((rows, skipped))
}

/// 头像随备份的单图上限：超过不带字节、计入导出 skipped，导入端
/// 同样拒绝超限头像（计入 skipped_detail.avatar_images）。
const MAX_AVATAR_IMAGE_BYTES: usize = 2 * 1024 * 1024;
/// 2MiB 字节的 base64 最大长度（解码前先按它挡超限串，不白分配）。
const MAX_AVATAR_IMAGE_BASE64_LEN: usize = (MAX_AVATAR_IMAGE_BYTES + 2) / 3 * 4;

/// 按魔数认图片格式（不信文件名/mime 声明）：PNG/JPEG/WebP/GIF。
fn avatar_image_mime(bytes: &[u8]) -> Option<&'static str> {
    if bytes.starts_with(b"\x89PNG\r\n\x1a\n") {
        Some("image/png")
    } else if bytes.starts_with(&[0xff, 0xd8, 0xff]) {
        Some("image/jpeg")
    } else if bytes.starts_with(b"GIF87a") || bytes.starts_with(b"GIF89a") {
        Some("image/gif")
    } else if bytes.len() >= 12 && &bytes[..4] == b"RIFF" && &bytes[8..12] == b"WEBP" {
        Some("image/webp")
    } else {
        None
    }
}

const BASE64_ALPHABET: &[u8; 64] =
    b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

pub(crate) fn base64_encode(data: &[u8]) -> String {
    let mut out = String::with_capacity((data.len() + 2) / 3 * 4);
    for chunk in data.chunks(3) {
        let b = [
            chunk[0] as u32,
            *chunk.get(1).unwrap_or(&0) as u32,
            *chunk.get(2).unwrap_or(&0) as u32,
        ];
        let n = (b[0] << 16) | (b[1] << 8) | b[2];
        out.push(BASE64_ALPHABET[(n >> 18) as usize & 63] as char);
        out.push(BASE64_ALPHABET[(n >> 12) as usize & 63] as char);
        out.push(if chunk.len() > 1 {
            BASE64_ALPHABET[(n >> 6) as usize & 63] as char
        } else {
            '='
        });
        out.push(if chunk.len() > 2 {
            BASE64_ALPHABET[n as usize & 63] as char
        } else {
            '='
        });
    }
    out
}

/// 严格 base64 解码：容忍空白与缺省填充，其余（非法字符、填充位置/
/// 个数不对、长度 %4==1）一律 None。
pub(crate) fn base64_decode(input: &str) -> Option<Vec<u8>> {
    let cleaned: Vec<u8> = input
        .bytes()
        .filter(|b| !b.is_ascii_whitespace())
        .collect();
    if cleaned.is_empty() || cleaned.len() % 4 == 1 {
        return None;
    }
    let padding = cleaned.iter().rev().take_while(|b| **b == b'=').count();
    if padding > 2 || (padding > 0 && cleaned.len() % 4 != 0) {
        return None;
    }
    let body = &cleaned[..cleaned.len() - padding];
    if body.contains(&b'=') {
        return None;
    }
    // 带填充时末组长度必须对得上：=1 个填充对应 3 字符、2 个对应 2 字符。
    match padding {
        1 if body.len() % 4 != 3 => return None,
        2 if body.len() % 4 != 2 => return None,
        _ => {}
    }
    let value = |b: u8| -> Option<u32> {
        match b {
            b'A'..=b'Z' => Some((b - b'A') as u32),
            b'a'..=b'z' => Some((b - b'a' + 26) as u32),
            b'0'..=b'9' => Some((b - b'0' + 52) as u32),
            b'+' => Some(62),
            b'/' => Some(63),
            _ => None,
        }
    };
    let mut out = Vec::with_capacity(cleaned.len() / 4 * 3 + 3);
    let (mut acc, mut nbits) = (0u32, 0u32);
    for &b in body {
        acc = (acc << 6) | value(b)?;
        nbits += 6;
        if nbits >= 8 {
            nbits -= 8;
            out.push((acc >> nbits) as u8);
        }
    }
    Some(out)
}

/// 导出头像：avatar_path 指向的文件 <=2MiB 且魔数是图片时组
/// avatar_image{mime,data_base64}；没设头像不算跳过，超限/读不出/
/// 非图片计 1 项 skipped 并记日志（不记路径原文）。
fn export_avatar_image(
    db_path: &Path,
    character_id: i64,
    avatar_path: &str,
) -> (Option<Value>, usize) {
    use std::io::Read as _;
    if avatar_path.trim().is_empty() {
        return (None, 0);
    }
    let skip = |reason: String| {
        app_log(
            db_path,
            "ERROR",
            "backup.export",
            &format!("角色 id={character_id} 头像{reason}，导出时已跳过头像"),
        );
        (None, 1)
    };
    let path = Path::new(avatar_path);
    match std::fs::metadata(path) {
        Ok(meta) if meta.is_file() && meta.len() <= MAX_AVATAR_IMAGE_BYTES as u64 => {}
        Ok(meta) if meta.is_file() => {
            return skip(format!(
                "文件超过 2MiB（{} 字节）",
                meta.len()
            ));
        }
        Ok(_) => return skip("路径不是文件".to_string()),
        Err(e) => return skip(format!("文件读不出（{e}）")),
    }
    // 限读 MAX+1 字节：文件在 metadata 后被换大也挡得住。
    let mut bytes = Vec::new();
    let read = std::fs::File::open(path).and_then(|f| {
        f.take(MAX_AVATAR_IMAGE_BYTES as u64 + 1)
            .read_to_end(&mut bytes)
    });
    if let Err(e) = read {
        return skip(format!("文件读不出（{e}）"));
    }
    if bytes.len() > MAX_AVATAR_IMAGE_BYTES {
        return skip("文件超过 2MiB".to_string());
    }
    match avatar_image_mime(&bytes) {
        Some(mime) => (
            Some(json!({"mime": mime, "data_base64": base64_encode(&bytes)})),
            0,
        ),
        None => skip("文件不是 PNG/JPEG/WebP/GIF 图片".to_string()),
    }
}

/// 头像落盘目录：db 在 filesDir/tazai-data/tazai.db，头像在
/// filesDir/avatars，即 db_path 父目录的上一级下的 avatars/。
fn avatar_dir_for_db(db_path: &Path) -> PathBuf {
    db_path
        .parent()
        .and_then(|p| p.parent())
        .map(|p| p.join("avatars"))
        .unwrap_or_else(|| PathBuf::from("avatars"))
}

/// 导入头像校验：avatar_image 必须是对象、data_base64 必须是字符串，
/// 解码后非空、<=2MiB 且魔数是 PNG/JPEG/WebP/GIF；mime 声明不作数。
fn decode_avatar_image(image: &Value) -> Option<Vec<u8>> {
    let data = image.get("data_base64")?.as_str()?;
    if data.bytes().filter(|b| !b.is_ascii_whitespace()).count()
        > MAX_AVATAR_IMAGE_BASE64_LEN
    {
        return None;
    }
    let bytes = base64_decode(data)?;
    if bytes.is_empty() || bytes.len() > MAX_AVATAR_IMAGE_BYTES {
        return None;
    }
    avatar_image_mime(&bytes)?;
    Some(bytes)
}

/// 待落盘头像：事务内先解码校验并把 avatar_path 写成目标路径，
/// 文件等全部 DB 写入与 replace 删旧都完成、commit 之前才写；
/// 写失败的那张清回 avatar_path 并计 skipped，commit 失败则把
/// 已写文件全部撤掉（原有同名文件先挪开、失败时挪回），
/// 保证失败不损坏原数据、不留指向不存在文件的路径。
struct PendingAvatar {
    character_id: i64,
    target: PathBuf,
    bytes: Vec<u8>,
}

struct WrittenAvatar {
    target: PathBuf,
    preserved: Option<PathBuf>,
}

fn write_avatar_file(pending: &PendingAvatar) -> std::io::Result<WrittenAvatar> {
    use std::io::Write as _;
    let dir = pending
        .target
        .parent()
        .map(|p| p.to_path_buf())
        .unwrap_or_else(|| PathBuf::from("avatars"));
    std::fs::create_dir_all(&dir)?;
    let suffix = format!(
        "{}-{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0)
    );
    let tmp = dir.join(format!(".{}.png.tmp-{suffix}", pending.character_id));
    let write_tmp = (|| -> std::io::Result<()> {
        let mut f = std::fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&tmp)?;
        f.write_all(&pending.bytes)?;
        f.sync_all()
    })();
    if let Err(e) = write_tmp {
        let _ = std::fs::remove_file(&tmp);
        return Err(e);
    }
    // 目标已有文件（残留孤儿等）先挪开：commit 成功才删，
    // 失败挪回原位，不覆盖掉原有文件。
    let preserved = if pending.target.exists() {
        let backup = dir.join(format!(".{}.png.bak-{suffix}", pending.character_id));
        if let Err(e) = std::fs::rename(&pending.target, &backup) {
            let _ = std::fs::remove_file(&tmp);
            return Err(e);
        }
        Some(backup)
    } else {
        None
    };
    if let Err(e) = std::fs::rename(&tmp, &pending.target) {
        let _ = std::fs::remove_file(&tmp);
        if let Some(backup) = &preserved {
            let _ = std::fs::rename(backup, &pending.target);
        }
        return Err(e);
    }
    // 目录 fsync 尽力而为（部分文件系统不支持打开目录）。
    if let Ok(dir_file) = std::fs::File::open(&dir) {
        let _ = dir_file.sync_all();
    }
    Ok(WrittenAvatar {
        target: pending.target.clone(),
        preserved,
    })
}

fn rollback_written_avatars(written: Vec<WrittenAvatar>) {
    for w in written {
        let _ = std::fs::remove_file(&w.target);
        if let Some(backup) = w.preserved {
            let _ = std::fs::rename(&backup, &w.target);
        }
    }
}

/// 单个角色全数据组装（资料/三维/偏好/记忆/消息/世界书/日记/剧场场次/
/// 正则/状态字段）。全量备份与单角色导出共用；绝不含任何密钥/设置。
/// 返回 (角色 JSON, 导出时跳过的坏行/失败计数)，计数进响应完整性标记。
/// 0.1.16 三表导出（白名单表名，坏行跳过不拖整份备份）。
fn life_line_export(conn: &Connection, id: i64, table: &str) -> Vec<Value> {
    let sql = match table {
        "weekly_lines" => "SELECT week_key,theme,title,detail,beats_json,status,last_mentioned_date,mention_count FROM weekly_lines WHERE character_id=?1 ORDER BY id ASC",
        "keepsakes" => "SELECT title,quote,kept_date FROM keepsakes WHERE character_id=?1 ORDER BY id ASC",
        _ => "SELECT kind,title,status,invited_date,done_at,note FROM shared_moments WHERE character_id=?1 ORDER BY id ASC",
    };
    let Ok(mut stmt) = conn.prepare(sql) else { return Vec::new() };
    let cols = stmt.column_count();
    let Ok(rows) = stmt.query_map([id], |r| {
        let mut obj = serde_json::Map::new();
        for i in 0..cols {
            let name = match (table, i) {
                ("weekly_lines", 0) => "week_key", ("weekly_lines", 1) => "theme",
                ("weekly_lines", 2) => "title", ("weekly_lines", 3) => "detail",
                ("weekly_lines", 4) => "beats_json", ("weekly_lines", 5) => "status",
                ("weekly_lines", 6) => "last_mentioned_date", ("weekly_lines", _) => "mention_count",
                ("keepsakes", 0) => "title", ("keepsakes", 1) => "quote",
                ("keepsakes", _) => "kept_date",
                (_, 0) => "kind", (_, 1) => "title", (_, 2) => "status",
                (_, 3) => "invited_date", (_, 4) => "done_at", (_, _) => "note",
            };
            if name == "mention_count" {
                obj.insert(name.into(), json!(r.get::<_, i64>(i).unwrap_or(0)));
            } else {
                obj.insert(name.into(), json!(r.get::<_, String>(i).unwrap_or_default()));
            }
        }
        Ok(Value::Object(obj))
    }) else { return Vec::new() };
    rows.flatten().collect()
}

fn hearts_export(conn: &Connection, id: i64) -> Vec<Value> {
    let Ok(mut stmt) = conn.prepare(
        "SELECT kind,content,source,status,created_at FROM character_hearts WHERE character_id=?1 ORDER BY id ASC",
    ) else { return Vec::new() };
    let Ok(rows) = stmt.query_map([id], |r| {
        Ok(json!({"kind": r.get::<_, String>(0)?, "content": r.get::<_, String>(1)?,
            "source": r.get::<_, String>(2)?, "status": r.get::<_, String>(3)?,
            "created_at": r.get::<_, String>(4)?}))
    }) else { return Vec::new() };
    rows.flatten().collect()
}

fn daily_facts_export(conn: &Connection, id: i64) -> Vec<Value> {
    let Ok(mut stmt) = conn.prepare(
        "SELECT fact_date,where_text,busy_text,mood_text,open_items_json,agreements_json,yesterday_summary \
         FROM daily_facts WHERE character_id=?1 ORDER BY fact_date ASC LIMIT 400",
    ) else { return Vec::new() };
    let Ok(rows) = stmt.query_map([id], |r| {
        Ok(json!({"fact_date": r.get::<_, String>(0)?, "where_text": r.get::<_, String>(1)?,
            "busy_text": r.get::<_, String>(2)?, "mood_text": r.get::<_, String>(3)?,
            "open_items_json": r.get::<_, String>(4)?, "agreements_json": r.get::<_, String>(5)?,
            "yesterday_summary": r.get::<_, String>(6)?}))
    }) else { return Vec::new() };
    rows.flatten().collect()
}

fn export_character_json(
    conn: &Connection,
    db_path: &std::path::Path,
    id: i64,
) -> Result<Option<(Value, usize)>, Response> {
    let c = match load_character(conn, id)? {
        Some(c) => c,
        None => return Ok(None),
    };
    let mut prefs = prefs_json(conn, id);
    // 备份里保留原始剧场级开关（插件对该角色关闭时界面掩码为关，
    // 但开关本身要往返）；没装剧场级插件时导出关，不带隐藏状态。
    if crate::plugins::theater_level_installed(conn) {
        let raw: i64 = conn
            .query_row(
                "SELECT COALESCE(CAST(theater_level_enabled AS INTEGER),0) FROM character_prefs WHERE character_id=?1",
                [id],
                |r| r.get(0),
            )
            .unwrap_or(0);
        prefs["theater_level_enabled"] = json!(raw != 0);
    }
    let (memories, skipped_memories) = query_json_rows(
        conn,
        db_path,
        "memories",
        "SELECT CAST(id AS INTEGER),COALESCE(CAST(content AS TEXT),''),\
         COALESCE(CAST(importance AS REAL),0.5),COALESCE(CAST(strength AS REAL),0.8),\
         COALESCE(CAST(level AS TEXT),'L0'),COALESCE(CAST(last_touched AS TEXT),''),\
         COALESCE(CAST(created_at AS TEXT),''),COALESCE(CAST(source AS TEXT),'') FROM memories \
         WHERE CAST(character_id AS INTEGER)=?1 ORDER BY CAST(id AS INTEGER) ASC",
        id,
        |r| {
            Ok(json!({
                "id": r.get::<_, i64>(0)?,
                "content": r.get::<_, String>(1)?,
                "importance": r.get::<_, f64>(2)?,
                "strength": r.get::<_, f64>(3)?,
                "level": r.get::<_, String>(4)?,
                "last_touched": r.get::<_, String>(5)?,
                "created_at": r.get::<_, String>(6)?,
                "source": r.get::<_, String>(7)?,
            }))
        },
    )?;
    let (messages, skipped_messages) = query_json_rows(
        conn,
        db_path,
        "messages",
        "SELECT CAST(id AS INTEGER),COALESCE(CAST(kind AS TEXT),'daily'),\
         COALESCE(CAST(msg_type AS TEXT),'chat'),COALESCE(CAST(role AS TEXT),'assistant'),\
         COALESCE(CAST(content AS TEXT),''),COALESCE(CAST(level AS TEXT),'L0'),\
         CAST(session_id AS INTEGER),COALESCE(CAST(created_at AS TEXT),''),\
         CAST(status_json AS TEXT),COALESCE(CAST(quote_content AS TEXT),''),\
         COALESCE(CAST(quote_role AS TEXT),''),\
         COALESCE(CAST(choices_json AS TEXT),''),\
         COALESCE(CAST(reply_to_user_message_id AS INTEGER),0) FROM messages \
         WHERE CAST(character_id AS INTEGER)=?1 ORDER BY CAST(id AS INTEGER) ASC",
        id,
        |r| {
            Ok(json!({
                "id": r.get::<_, i64>(0)?,
                "kind": r.get::<_, String>(1)?,
                "msg_type": r.get::<_, String>(2)?,
                "role": r.get::<_, String>(3)?,
                "content": r.get::<_, String>(4)?,
                "level": r.get::<_, String>(5)?,
                "session_id": r.get::<_, Option<i64>>(6)?,
                "created_at": r.get::<_, String>(7)?,
                "status": parse_status_json(r.get::<_, Option<String>>(8)?.as_deref()),
                "quote_content": r.get::<_, String>(9)?,
                "quote_role": r.get::<_, String>(10)?,
                // 上轮选项随备份（续演恢复）；幂等键不导出，避免导入撞唯一索引。
                "choices": choices_from_json(&r.get::<_, String>(11)?),
                // 回复绑定随备份（旧 id，导入时重映射到新用户消息 id）。
                "reply_to_user_message_id": r.get::<_, i64>(12)?,
            }))
        },
    )?;
    let (world_entries, skipped_world_entries) = query_json_rows(
        conn,
        db_path,
        "world_entries",
        "SELECT CAST(id AS INTEGER),COALESCE(CAST(keywords AS TEXT),''),\
         COALESCE(CAST(content AS TEXT),''),COALESCE(CAST(level AS TEXT),'L0'),\
         COALESCE(CAST(enabled AS INTEGER),1),COALESCE(CAST(secondary_keywords AS TEXT),''),\
         COALESCE(CAST(is_constant AS INTEGER),0),COALESCE(CAST(probability AS REAL),100),\
         COALESCE(CAST(depth AS INTEGER),4),COALESCE(CAST(level_manual AS INTEGER),0) \
         FROM world_entries \
         WHERE CAST(character_id AS INTEGER)=?1 ORDER BY CAST(id AS INTEGER) ASC",
        id,
        |r| {
            Ok(json!({
                "id": r.get::<_, i64>(0)?,
                "keywords": r.get::<_, String>(1)?,
                "content": r.get::<_, String>(2)?,
                "level": r.get::<_, String>(3)?,
                "enabled": r.get::<_, i64>(4)? != 0,
                "secondary_keywords": r.get::<_, String>(5)?,
                "is_constant": r.get::<_, i64>(6)? != 0,
                "probability": r.get::<_, f64>(7)?,
                "depth": r.get::<_, i64>(8)?,
                "level_manual": r.get::<_, i64>(9)? != 0,
            }))
        },
    )?;
    let (diaries, skipped_diaries) = query_json_rows(
        conn,
        db_path,
        "diaries",
        "SELECT CAST(id AS INTEGER),COALESCE(CAST(content AS TEXT),''),\
         COALESCE(CAST(level AS TEXT),'L0'),COALESCE(CAST(created_at AS TEXT),'') \
         FROM diaries WHERE CAST(character_id AS INTEGER)=?1 \
         ORDER BY CAST(id AS INTEGER) ASC",
        id,
        |r| {
            Ok(json!({
                "id": r.get::<_, i64>(0)?,
                "content": r.get::<_, String>(1)?,
                "level": r.get::<_, String>(2)?,
                "created_at": r.get::<_, String>(3)?,
            }))
        },
    )?;
    let (theater_sessions, skipped_theater_sessions) = query_json_rows(
        conn,
        db_path,
        "theater_sessions",
        "SELECT CAST(id AS INTEGER),COALESCE(CAST(title AS TEXT),''),\
         COALESCE(CAST(scene_prompt AS TEXT),''),COALESCE(CAST(level AS TEXT),'L0'),\
         COALESCE(CAST(status AS TEXT),'active'),COALESCE(CAST(created_at AS TEXT),''),\
         CAST(ended_at AS TEXT),COALESCE(CAST(persona_name AS TEXT),''),\
         COALESCE(CAST(persona_desc AS TEXT),''),COALESCE(CAST(summary AS TEXT),''),\
         COALESCE(CAST(summary_upto_id AS INTEGER),0),\
         COALESCE(CAST(scene_id AS TEXT),''),COALESCE(CAST(plugin_id AS TEXT),''),\
         COALESCE(CAST(chapter AS INTEGER),0),COALESCE(CAST(goal AS TEXT),''),\
         COALESCE(CAST(end_condition AS TEXT),''),COALESCE(CAST(flags_json AS TEXT),'[]'),\
         COALESCE(CAST(completed AS INTEGER),0),\
         COALESCE(CAST(settlement_json AS TEXT),''),\
         COALESCE(CAST(image_path AS TEXT),''),\
         COALESCE(CAST(persona_gender AS TEXT),''),\
         COALESCE(CAST(persona_pronoun AS TEXT),'') FROM theater_sessions \
         WHERE CAST(character_id AS INTEGER)=?1 ORDER BY CAST(id AS INTEGER) ASC",
        id,
        |r| {
            Ok(json!({
                "id": r.get::<_, i64>(0)?,
                "title": r.get::<_, String>(1)?,
                "scene_prompt": r.get::<_, String>(2)?,
                "level": r.get::<_, String>(3)?,
                "status": r.get::<_, String>(4)?,
                "created_at": r.get::<_, String>(5)?,
                "ended_at": r.get::<_, Option<String>>(6)?,
                "persona_name": r.get::<_, String>(7)?,
                "persona_desc": r.get::<_, String>(8)?,
                "summary": r.get::<_, String>(9)?,
                "summary_upto_id": r.get::<_, i64>(10)?,
                "scene_id": r.get::<_, String>(11)?,
                "plugin_id": r.get::<_, String>(12)?,
                "chapter": r.get::<_, i64>(13)?,
                "goal": r.get::<_, String>(14)?,
                "end_condition": r.get::<_, String>(15)?,
                "flags_json": r.get::<_, String>(16)?,
                "completed": r.get::<_, i64>(17)? != 0,
                "settlement_json": r.get::<_, String>(18)?,
                "image_path": r.get::<_, String>(19)?,
                "persona_gender": normalize_gender(&r.get::<_, String>(20)?),
                "persona_pronoun": effective_pronoun(
                    &r.get::<_, String>(21)?, &r.get::<_, String>(20)?),
            }))
        },
    )?;
    let (regex_rules, skipped_regex_rules) = query_json_rows(
        conn,
        db_path,
        "regex_rules",
        "SELECT CAST(id AS INTEGER),COALESCE(CAST(name AS TEXT),''),\
         COALESCE(CAST(find_regex AS TEXT),''),COALESCE(CAST(replace_string AS TEXT),''),\
         COALESCE(CAST(placement AS TEXT),'2'),COALESCE(CAST(enabled AS INTEGER),1),\
         COALESCE(CAST(level AS TEXT),'L0') FROM regex_rules \
         WHERE CAST(character_id AS INTEGER)=?1 ORDER BY CAST(id AS INTEGER) ASC",
        id,
        |r| {
            Ok(json!({
                "id": r.get::<_, i64>(0)?,
                "name": r.get::<_, String>(1)?,
                "find_regex": r.get::<_, String>(2)?,
                "replace_string": r.get::<_, String>(3)?,
                "placement": r.get::<_, String>(4)?,
                "enabled": r.get::<_, i64>(5)? != 0,
                "level": r.get::<_, String>(6)?,
            }))
        },
    )?;
    // 状态字段查询失败计数+日志（load_status_fields_counted 内记），
    // 不再 unwrap_or_default 静默全丢。
    let (status_field_rows, skipped_status_fields) =
        load_status_fields_counted(conn, id);
    let status_fields: Vec<Value> = status_field_rows
        .iter()
        .map(status_field_json)
        .collect();
    let (anniversaries, skipped_anniversaries) = query_json_rows(
        conn,
        db_path,
        "anniversaries",
        "SELECT CAST(id AS INTEGER),COALESCE(CAST(title AS TEXT),''),\
         COALESCE(CAST(month AS INTEGER),1),COALESCE(CAST(day AS INTEGER),1),\
         COALESCE(CAST(created_at AS TEXT),'') FROM anniversaries \
         WHERE CAST(character_id AS INTEGER)=?1 ORDER BY CAST(id AS INTEGER) ASC",
        id,
        |r| {
            Ok(json!({
                "id": r.get::<_, i64>(0)?,
                "title": r.get::<_, String>(1)?,
                "month": r.get::<_, i64>(2)?,
                "day": r.get::<_, i64>(3)?,
                "created_at": r.get::<_, String>(4)?,
            }))
        },
    )?;
    let (relationship_events, skipped_relationship_events) = query_json_rows(
        conn,
        db_path,
        "relationship_events",
        "SELECT CAST(id AS INTEGER),COALESCE(CAST(from_stage AS INTEGER),0),\
         COALESCE(CAST(to_stage AS INTEGER),0),COALESCE(CAST(note AS TEXT),''),\
         COALESCE(CAST(created_at AS TEXT),'') FROM relationship_events \
         WHERE CAST(character_id AS INTEGER)=?1 ORDER BY CAST(id AS INTEGER) ASC",
        id,
        |r| {
            Ok(json!({
                "id": r.get::<_, i64>(0)?,
                "from_stage": r.get::<_, i64>(1)?,
                "to_stage": r.get::<_, i64>(2)?,
                "note": r.get::<_, String>(3)?,
                "created_at": r.get::<_, String>(4)?,
            }))
        },
    )?;
    // life_events 查询失败：计数+日志（query_json_rows 内已记 ERROR），
    // 导出继续但完整性标记会显示不完整，不再静默全丢。
    let (life_events, skipped_life_events) = match query_json_rows(
        conn, db_path, "life_events",
        "SELECT CAST(id AS INTEGER),COALESCE(CAST(event_date AS TEXT),''),\
         COALESCE(CAST(content AS TEXT),''),COALESCE(CAST(used_in AS TEXT),''),\
         COALESCE(CAST(created_at AS TEXT),'') FROM life_events \
         WHERE CAST(character_id AS INTEGER)=?1 ORDER BY CAST(id AS INTEGER) ASC",
        id,
        |r| Ok(json!({
            "id": r.get::<_, i64>(0)?, "event_date": r.get::<_, String>(1)?,
            "content": r.get::<_, String>(2)?, "used_in": r.get::<_, String>(3)?,
            "created_at": r.get::<_, String>(4)?,
        })),
    ) {
        Ok(pair) => pair,
        Err(_) => (Vec::new(), 1),
    };
    // 记忆提取游标进备份（M2）：不带的话恢复后游标归零，下次提取从
    // 最旧消息重读，三维/情绪增量被重复施加。查询失败时宁可不写
    // 字段（导入端缺字段会把游标设到导入消息最大 id 防重读），
    // 并计数+日志，绝不写一个假的 0。
    let (extract_cursor, skipped_extract_cursor) = match conn
        .query_row(
            "SELECT COALESCE(CAST(last_extract_msg_id AS INTEGER),0),\
             COALESCE(CAST(turns_since_extract AS INTEGER),0) \
             FROM relationships WHERE character_id=?1",
            [id],
            |r| Ok((r.get::<_, i64>(0)?, r.get::<_, i64>(1)?)),
        )
        .optional()
    {
        Ok(row) => (Some(row.unwrap_or((0, 0))), 0),
        Err(e) => {
            app_log(
                db_path,
                "ERROR",
                "backup.export",
                &format!("角色 id={id} 记忆提取游标导出查询失败，已省略该字段：{e}"),
            );
            (None, 1)
        }
    };
    let mut relationship_detail = json!({
        "closeness": c.closeness,
        "trust": c.trust,
        "initiative": c.initiative,
        "address_term": c.address_term,
        "address_term_manual": c.address_term_manual,
        "address_terms_by_stage": address_stage_slots(&c),
        "unlocked_stage": effective_stage(&c),
    });
    if let Some((last_extract_msg_id, turns_since_extract)) = extract_cursor {
        relationship_detail["last_extract_msg_id"] = json!(last_extract_msg_id);
        relationship_detail["turns_since_extract"] = json!(turns_since_extract);
    }
    // 头像字节随备份（D 批）：avatar_path 保留作同机参考，真正的
    // 图片进 avatar_image；超限/读不出计入 skipped，完整性标记可见。
    let (avatar_image, skipped_avatar) = export_avatar_image(db_path, id, &c.avatar_path);
    let skipped_total = skipped_memories
        + skipped_messages
        + skipped_world_entries
        + skipped_diaries
        + skipped_theater_sessions
        + skipped_regex_rules
        + skipped_status_fields
        + skipped_anniversaries
        + skipped_relationship_events
        + skipped_life_events
        + skipped_extract_cursor
        + skipped_avatar;
    let layers_export: Vec<Value> = c.layers.iter().map(|(k, t, s, e)| json!({
        "layer_key": k, "text": t, "source_kind": s, "enabled": e,
    })).collect();
    let extension_export: Option<Value> = conn.query_row(
        "SELECT package_id,source_sha256,manifest_json,created_at,\
         COALESCE(signature_status,'unsigned'),COALESCE(signature_author,'') \
         FROM character_extensions WHERE character_id=?1",
        [id], |r| Ok(json!({
            "package_id": r.get::<_, String>(0)?,
            "source_sha256": r.get::<_, String>(1)?,
            "manifest_json": r.get::<_, String>(2)?,
            "created_at": r.get::<_, String>(3)?,
            "signature_status": r.get::<_, String>(4)?,
            "signature_author": r.get::<_, String>(5)?,
        }))).optional().ok().flatten();
    let mut exported = json!({
        "id": c.id,
        "name": c.name,
        "age": c.age,
        "summary": c.summary,
        "description": c.description,
        "avatar_path": c.avatar_path,
        "relationship": c.relationship,
        "gender": c.gender,
        "pronoun": pronoun_for_gender(&c.gender),
        "source": c.source,
        "theater_opening": c.theater_opening,
        "alternate_greetings": c.alternate_greetings,
        "card_system_prompt": c.card_system_prompt,
        "card_post_history": c.card_post_history,
        "theater_prompt": c.theater_prompt,
        "card_system_prompt_original": c.card_system_prompt_original,
        "card_post_history_original": c.card_post_history_original,
        "met_date": c.met_date_text,
        "use_card_system_prompt": c.use_card_system_prompt,
        "use_card_post_history": c.use_card_post_history,
        "city": c.city,
        "emotion": {
            "value": c.emotion_value, "reason": c.emotion_reason,
            "updated_at": c.emotion_updated_at,
        },
        "life_events": life_events,
        "theater_opening_level": theater_opening_level(&c).as_str(),
        "created_at": c.created_at,
        "relationship_detail": relationship_detail,
        "relationship_events": relationship_events,
        "prefs": {
            "theater_level_enabled": prefs["theater_level_enabled"],
            "proactive_freq": prefs["proactive_freq"],
            "last_proactive_at": prefs["last_proactive_at"],
            "journal_seen_diary_id": prefs["journal_seen_diary_id"],
            "journal_seen_memory_id": prefs["journal_seen_memory_id"],
            "chat_seen_message_id": prefs["chat_seen_message_id"],
        },
        "memories": memories,
        "messages": messages,
        "world_entries": world_entries,
        "diaries": diaries,
        "theater_sessions": theater_sessions,
        "regex_rules": regex_rules,
        "status_fields": status_fields,
        "anniversaries": anniversaries,
        // 连载进度/关键选择/旗标/结局随备份（0.1.9）。
        "serial_progress": crate::plugins::export_serial_progress(conn, id),
        // 0.1.11 分层与角色扩展来源随全量+单角色备份。
        "character_layers": layers_export,
        "hearts": hearts_export(conn, id),
        "character_extension": extension_export,
    });
    // 0.1.15 模式与生效开关随全量+单角色备份往返（避 json! 递归上限）。
    // 0.1.16 生活线/纪念物/共同小事随备份往返（避 json! 递归上限）。
    exported["weekly_lines"] = json!(life_line_export(conn, id, "weekly_lines"));
    exported["keepsakes"] = json!(life_line_export(conn, id, "keepsakes"));
    exported["shared_moments"] = json!(life_line_export(conn, id, "shared_moments"));
    // 0.5.0 今日事实单随备份往返（恢复后昨日小结不断线）。
    exported["daily_facts"] = json!(daily_facts_export(conn, id));
    exported["mode"] = json!(c.mode);
    exported["mode_switches"] = c.switches.to_json();
    exported["memory_tier"] = json!(c.memory_tier);
    exported["likes"] = json!(c.likes);
    exported["voice_id"] = json!(c.voice_id);
    if let Some(image) = avatar_image {
        exported["avatar_image"] = image;
    }
    Ok(Some((exported, skipped_total)))
}

/// 导出全部数据。绝不含任何密钥：settings 只导 base_url/model/开关/词包/主身份等非密钥项，
/// model_profiles 只导 name/base_url/model/主备标记/时间戳（连密钥字段名都不出现）。
async fn backup_export(State(state): State<Arc<AppState>>) -> ApiResult {
    let conn = state.conn()?;
    let mut stmt = conn
        .prepare("SELECT CAST(id AS INTEGER) FROM characters ORDER BY CAST(id AS INTEGER) ASC")
        .map_err(|e| {
            app_log(&state.db_path, "ERROR", "backup.export", &format!("备份导出角色列表查询失败：{e}"));
            db_err(e)
        })?;
    let mut ids: Vec<i64> = Vec::new();
    let mut unreadable = 0usize;
    for row in stmt.query_map([], |r| r.get::<_, i64>(0)).map_err(db_err)? {
        match row {
            Ok(id) => ids.push(id),
            Err(_) => unreadable += 1,
        }
    }
    drop(stmt);
    if unreadable > 0 {
        app_log(
            &state.db_path,
            "ERROR",
            "backup.export",
            &format!("备份导出有 {unreadable} 行角色 id 读不出，已跳过"),
        );
    }
    let mut characters = Vec::new();
    // 完整性标记（M7）：跳过的角色/坏行全部计数进响应，前端明示，
    // 不让用户拿到「看起来成功」的残缺备份还不自知。
    let mut export_skipped = unreadable;
    let mut export_skipped_characters = unreadable;
    for id in ids {
        // 单个角色导出失败只跳过这一位并记日志，不让整份备份导不出来。
        match export_character_json(&conn, &state.db_path, id) {
            Ok(Some((ch, skipped_rows))) => {
                export_skipped += skipped_rows;
                characters.push(ch);
            }
            Ok(None) => {}
            Err(_) => {
                export_skipped += 1;
                export_skipped_characters += 1;
                app_log(
                    &state.db_path,
                    "ERROR",
                    "backup.export",
                    &format!("角色 id={id} 导出失败，已跳过，其余角色继续导出"),
                );
            }
        }
    }
    let primary = primary_model_profile(&conn);
    let (primary_base, primary_model) = match &primary {
        Some(p) => (p.base_url.clone(), p.model.clone()),
        None => (
            normalize_base_url(&get_setting(&conn, "base_url")),
            normalize_model(&get_setting(&conn, "model")),
        ),
    };
    let (profile_rows, skipped_profiles) = load_model_profiles_counted(&conn);
    export_skipped += skipped_profiles;
    let model_profiles: Vec<Value> = profile_rows
        .iter()
        .map(|p| {
            json!({
                "id": p.id,
                "name": p.name,
                "base_url": p.base_url,
                "model": p.model,
                "is_primary": p.is_primary,
                "is_fallback": p.is_fallback,
                "is_background": p.is_background,
                "thinking_mode": p.thinking_mode,
        "temperature": p.temperature,
                "created_at": p.created_at,
                "updated_at": p.updated_at,
            })
        })
        .collect();
    // 身份导出全量无 LIMIT（M2），读不出的行计数进完整性标记。
    let (theater_personas, skipped_personas) = export_personas(&conn);
    export_skipped += skipped_personas;
    // 已装插件与启用状态进全量备份（地基批），坏行计数明示。
    let (plugins_export, skipped_plugins) = crate::plugins::export_plugins(&conn);
    export_skipped += skipped_plugins;
    app_log(
        &state.db_path,
        "INFO",
        "backup.export",
        &format!(
            "备份导出 {} 位角色，跳过 {export_skipped} 项（其中角色 {export_skipped_characters} 位）",
            characters.len()
        ),
    );
    Ok(ok_json(json!({
        "app": "tazai",
        "backup_version": 1,
        "export_scope": "full",
        "exported_at": now_iso(),
        // 完整性标记：complete=false 时这份备份有内容没导出来，
        // skipped 为跳过的坏行/失败项总数（含整位角色失败）。
        "export_complete": export_skipped == 0,
        "export_skipped": export_skipped,
        "export_skipped_characters": export_skipped_characters,
        "characters": characters,
        "settings": {
            "base_url": primary_base,
            "model": primary_model,
            // 剧场级状态进备份：区分「没装剧场级插件」与旧备份。
            // 没装时不带开关；旧词包文本残留原样带走，导入后手动装包时迁入。
            "theater_level_state": if crate::plugins::theater_level_installed(&conn) {
                "installed"
            } else {
                "not_installed"
            },
            "theater_level_global": get_setting(&conn, "theater_level_global") == "1",
            "theater_choices_enabled": theater_choices_enabled(&conn),
            "streaming_enabled": streaming_enabled(&conn),
            "weather_enabled": weather_enabled(&conn),
            "quiet_hours_enabled": quiet_hours(&conn).0,
            "quiet_hours_start": quiet_hours(&conn).1,
            "quiet_hours_start_minute": quiet_hours(&conn).2,
            "quiet_hours_end": quiet_hours(&conn).3,
            "quiet_hours_end_minute": quiet_hours(&conn).4,
            "custom_prompt_pack": get_setting(&conn, "custom_prompt_pack"),
            "prompt_pack": if crate::plugins::theater_level_installed(&conn) {
                crate::plugins::theater_level_prompt_pack(&conn).unwrap_or_default()
            } else {
                get_setting(&conn, "prompt_pack")
            },
            "user_name": get_setting(&conn, "user_name"),
            "user_gender": main_identity_of(&conn).gender,
            "user_pronoun": main_identity_of(&conn).pronoun,
            "user_intro": get_setting(&conn, "user_intro"),
            "user_city": get_setting(&conn, "user_city"),
            "hidden_preset_scenes": hidden_preset_ids(&conn),
            // TTS 非密钥项随备份（服务商/地址/模型/音色/频率）；密钥绝不进备份。
            "tts_provider": normalize_tts_provider(&get_setting(&conn, "tts_provider")),
            "tts_base_url": get_setting(&conn, "tts_base_url"),
            "tts_app_id": get_setting(&conn, "tts_app_id"),
            "tts_model": get_setting(&conn, "tts_model"),
            "tts_voice": get_setting(&conn, "tts_voice"),
            "tts_frequency": normalize_tts_frequency(&get_setting(&conn, "tts_frequency")),
        },
        "model_profiles": model_profiles,
        "theater_personas": theater_personas,
        "theater_user_scenes": export_user_scenes(&conn),
        "plugins": plugins_export,
    })))
}

fn v_str(v: &Value, key: &str) -> String {
    // 容错：备份字段类型怪异（数字/数组/对象）转文本，不 panic。
    v.get(key).map(value_to_text).unwrap_or_default()
}
fn v_f64(v: &Value, key: &str, default: f64) -> f64 {
    // 数字与数字字符串都认（校验已保证类型合法），不静默回默认值。
    match v.get(key) {
        Some(Value::Number(n)) => n.as_f64().filter(|f| f.is_finite()).unwrap_or(default),
        Some(Value::String(s)) => s
            .trim()
            .parse::<f64>()
            .ok()
            .filter(|f| f.is_finite())
            .unwrap_or(default),
        _ => default,
    }
}
fn v_level(v: &Value) -> Level {
    v.get("level")
        .and_then(|x| x.as_str())
        .and_then(Level::parse)
        .unwrap_or(Level::L0)
}
fn v_array<'a>(v: &'a Value, key: &str) -> Vec<&'a Value> {
    v.get(key)
        .and_then(|x| x.as_array())
        .map(|a| a.iter().collect())
        .unwrap_or_default()
}

// ---------- 备份导入前完整校验 ----------
//
// 导入（尤其 replace 覆盖）之前先把整份备份的结构与字段类型验完：
// 任何一处不对就整份拒绝、原有数据一根汗毛不动。未知额外字段忽略
// （向前兼容，混入的 api_key 等密钥字段也只会被忽略、绝不读取）。

fn is_scalar_text(v: &Value) -> bool {
    matches!(v, Value::Null | Value::String(_) | Value::Number(_) | Value::Bool(_))
}
fn is_numberish(v: &Value) -> bool {
    match v {
        Value::Null | Value::Number(_) => true,
        Value::String(s) => s.trim().is_empty() || s.trim().parse::<f64>().is_ok(),
        _ => false,
    }
}
fn is_boolish(v: &Value) -> bool {
    match v {
        Value::Null | Value::Bool(_) | Value::Number(_) => true,
        Value::String(s) => matches!(
            s.trim().to_ascii_lowercase().as_str(),
            "1" | "true" | "yes" | "on" | "0" | "false" | "no" | "off" | ""
        ),
        _ => false,
    }
}

fn validate_scalar_fields(
    obj: &Value,
    ctx: &str,
    text_fields: &[&str],
    number_fields: &[&str],
    bool_fields: &[&str],
) -> Result<(), Response> {
    let bad = |field: &str| {
        bad_request(&format!(
            "{ctx} 的 {field} 类型不对，备份文件可能损坏，已取消导入（原有数据未改动）。"
        ))
    };
    for field in text_fields {
        if let Some(v) = obj.get(field) {
            if !is_scalar_text(v) {
                return Err(bad(field));
            }
        }
    }
    for field in number_fields {
        if let Some(v) = obj.get(field) {
            if !is_numberish(v) {
                return Err(bad(field));
            }
        }
    }
    for field in bool_fields {
        if let Some(v) = obj.get(field) {
            if !is_boolish(v) {
                return Err(bad(field));
            }
        }
    }
    // level 写错不能默认降回 L0 漏进日常：出现就必须是合法分级。
    if let Some(v) = obj.get("level") {
        if !v.is_null() && v.as_str().and_then(Level::parse).is_none() {
            return Err(bad("level"));
        }
    }
    Ok(())
}

fn validate_enum_field(
    obj: &Value,
    ctx: &str,
    field: &str,
    allowed: &[&str],
) -> Result<(), Response> {
    match obj.get(field) {
        None | Some(Value::Null) => Ok(()),
        Some(v) => match v.as_str() {
            Some(s) if allowed.contains(&s) => Ok(()),
            _ => Err(bad_request(&format!(
                "{ctx} 的 {field} 取值不对，备份文件可能损坏，已取消导入（原有数据未改动）。"
            ))),
        },
    }
}

/// 校验整份备份，返回角色数组。校验不过一律 400 且不碰数据库。
fn validate_backup_value(backup: &Value, mode: &str) -> Result<Vec<Value>, Response> {
    if mode != "merge" && mode != "replace" {
        return Err(bad_request("mode 只能是 merge（合并）或 replace（覆盖）。"));
    }
    if !backup.is_object() {
        return Err(bad_request("备份内容不是完整的备份文件，已取消导入（原有数据未改动）。"));
    }
    if backup.get("app").and_then(|a| a.as_str()) != Some("tazai") {
        return Err(bad_request("这不是《朝守暮候》的备份文件，没法导入。"));
    }
    let version_ok = backup
        .get("backup_version")
        .map(|v| v.as_i64() == Some(1) || v.as_f64() == Some(1.0))
        .unwrap_or(false);
    if !version_ok {
        return Err(bad_request("备份版本不支持，请用当前版本重新导出。"));
    }
    // export_scope 写了就必须是 full/character（缺失=旧备份，入口层另行把关）。
    match backup.get("export_scope") {
        None | Some(Value::Null) => {}
        Some(Value::String(v)) if matches!(v.trim(), "full" | "character" | "") => {}
        Some(_) => {
            return Err(bad_request(
                "备份的 export_scope 取值不对，文件可能损坏，已取消导入（原有数据未改动）。",
            ))
        }
    }
    let characters = backup
        .get("characters")
        .and_then(|c| c.as_array())
        .cloned()
        .ok_or_else(|| bad_request("备份里没有角色数据，文件可能损坏，已取消导入（原有数据未改动）。"))?;
    if mode == "replace" && characters.is_empty() {
        return Err(bad_request(
            "覆盖导入的备份里没有角色，已取消导入以免清空现有数据。",
        ));
    }
    if characters.len() > MAX_BACKUP_CHARACTERS {
        return Err(bad_request(&format!(
            "备份里角色太多（超过 {MAX_BACKUP_CHARACTERS} 位），已取消导入（原有数据未改动）。"
        )));
    }
    // settings：出现就必须是对象，认的字段类型必须对（api_key 等不读不验）。
    if let Some(settings) = backup.get("settings").filter(|v| !v.is_null()) {
        if !settings.is_object() {
            return Err(bad_request("备份里的 settings 类型不对，文件可能损坏，已取消导入（原有数据未改动）。"));
        }
        for field in ["base_url", "model", "user_name", "user_gender", "user_pronoun", "user_intro", "user_city", "prompt_pack", "theater_level_state", "adult_plugin_state"] {
            if let Some(v) = settings.get(field) {
                if !v.is_null() && !v.is_string() {
                    return Err(bad_request(&format!(
                        "备份 settings 的 {field} 类型不对，文件可能损坏，已取消导入（原有数据未改动）。"
                    )));
                }
            }
        }
        for field in ["theater_level_global", "nsfw_global", "theater_choices_enabled"] {
            if let Some(v) = settings.get(field) {
                if !is_boolish(v) {
                    return Err(bad_request(&format!(
                        "备份 settings 的 {field} 类型不对，文件可能损坏，已取消导入（原有数据未改动）。"
                    )));
                }
            }
        }
        for state_field in ["theater_level_state", "adult_plugin_state"] {
            if let Some(v) = settings.get(state_field).filter(|v| !v.is_null()) {
                if !matches!(v.as_str(), Some("installed") | Some("not_installed")) {
                    return Err(bad_request(&format!(
                        "备份 settings 的 {state_field} 取值不对，文件可能损坏，已取消导入（原有数据未改动）。"
                    )));
                }
            }
        }
        // 已删预设场景清单：出现就必须是字符串数组。
        if let Some(v) = settings.get("hidden_preset_scenes").filter(|v| !v.is_null()) {
            let ok = v
                .as_array()
                .map(|arr| arr.iter().all(|x| x.is_string()))
                .unwrap_or(false);
            if !ok {
                return Err(bad_request("备份 settings 的 hidden_preset_scenes 类型不对，文件可能损坏，已取消导入（原有数据未改动）。"));
            }
        }
    }
    // model_profiles：出现就必须是对象数组。
    let profiles: &[Value] = match backup.get("model_profiles") {
        None | Some(Value::Null) => &[],
        Some(Value::Array(arr)) => arr,
        Some(_) => {
            return Err(bad_request(
                "备份里的 model_profiles 类型不对，文件可能损坏，已取消导入（原有数据未改动）。",
            ))
        }
    };
    for (i, profile) in profiles.iter().enumerate() {
        let ctx = format!("备份第 {} 条模型配置", i + 1);
        if !profile.is_object() {
            return Err(bad_request(&format!(
                "{ctx} 不是完整的配置，文件可能损坏，已取消导入（原有数据未改动）。"
            )));
        }
        validate_scalar_fields(
            profile,
            &ctx,
            &["name", "base_url", "model", "created_at", "updated_at"],
            &["id"],
            &["is_primary", "is_fallback", "is_background"],
        )?;
    }
    if profiles.len() > MAX_MODEL_PROFILES {
        return Err(bad_request(&format!(
            "备份里模型配置太多（超过 {MAX_MODEL_PROFILES} 条），已取消导入（原有数据未改动）。"
        )));
    }
    // theater_personas：出现就必须是对象数组（旧备份无此字段容错）。
    let personas: &[Value] = match backup.get("theater_personas") {
        None | Some(Value::Null) => &[],
        Some(Value::Array(arr)) => arr,
        Some(_) => {
            return Err(bad_request(
                "备份里的 theater_personas 类型不对，文件可能损坏，已取消导入（原有数据未改动）。",
            ))
        }
    };
    if personas.len() > MAX_THEATER_PERSONAS {
        return Err(bad_request(&format!(
            "备份里剧场身份太多（超过 {MAX_THEATER_PERSONAS} 个），已取消导入（原有数据未改动）。"
        )));
    }
    for (i, persona) in personas.iter().enumerate() {
        let ctx = format!("备份第 {} 个剧场身份", i + 1);
        if !persona.is_object() {
            return Err(bad_request(&format!(
                "{ctx} 数据不完整，文件可能损坏，已取消导入（原有数据未改动）。"
            )));
        }
        validate_scalar_fields(
            persona,
            &ctx,
            &["name", "description", "gender", "pronoun"],
            &["id", "bound_character_id"],
            &[],
        )?;
    }
    // theater_user_scenes：出现就必须是对象数组（旧备份无此字段容错）。
    let user_scenes: &[Value] = match backup.get("theater_user_scenes") {
        None | Some(Value::Null) => &[],
        Some(Value::Array(arr)) => arr,
        Some(_) => {
            return Err(bad_request(
                "备份里的 theater_user_scenes 类型不对，文件可能损坏，已取消导入（原有数据未改动）。",
            ))
        }
    };
    if user_scenes.len() > 500 {
        return Err(bad_request(
            "备份里自建场景太多（超过 500 场景），已取消导入（原有数据未改动）。",
        ));
    }
    for (i, scene) in user_scenes.iter().enumerate() {
        let ctx = format!("备份第 {} 个自建场景", i + 1);
        if !scene.is_object() {
            return Err(bad_request(&format!(
                "{ctx} 数据不完整，文件可能损坏，已取消导入（原有数据未改动）。"
            )));
        }
        validate_scalar_fields(
            scene,
            &ctx,
            &["override_key", "title", "subtitle", "scene_prompt"],
            &["min_stage"],
            &[],
        )?;
        if let Some(v) = scene.get("level") {
            if !v.is_null() && v.as_str().and_then(Level::parse).is_none() {
                return Err(bad_request(&format!(
                    "{ctx} 的 level 取值不对，文件可能损坏，已取消导入（原有数据未改动）。"
                )));
            }
        }
    }
    if characters.is_empty()
        && profiles.is_empty()
        && backup.get("settings").map(|v| v.is_null()).unwrap_or(true)
    {
        return Err(bad_request("备份里没有可导入的数据，已取消导入（原有数据未改动）。"));
    }
    // 每个角色及其全部子集合逐项校验。avatar_image 例外：坏头像只
    // 跳过头像并计 skipped_detail.avatar_images，不整份拒绝导入，
    // 故这里不验它的结构，导入时 decode_avatar_image 把关。
    let mut total_messages = 0usize;
    for (i, ch) in characters.iter().enumerate() {
        let ctx = format!("备份第 {} 位角色", i + 1);
        if !ch.is_object() {
            return Err(bad_request(&format!(
                "{ctx} 数据不完整，文件可能损坏，已取消导入（原有数据未改动）。"
            )));
        }
        validate_scalar_fields(
            ch,
            &ctx,
            &[
                "name", "summary", "description", "avatar_path", "relationship",
                "gender", "pronoun", "source", "theater_opening", "theater_opening_level", "created_at",
                "card_system_prompt", "card_post_history", "city", "theater_prompt",
                "card_system_prompt_original", "card_post_history_original", "met_date",
            ],
            &["id", "age"],
            &["use_card_system_prompt", "use_card_post_history"],
        )?;
        // 0.1.15 模式：旧备份无字段容错（导入默认 long 全开）；
        // 写了就必须是合法模式/开关对象，坏了整份拒绝不悄悄改行为。
        match ch.get("mode") {
            None | Some(Value::Null) => {}
            Some(Value::String(v))
                if v.trim().is_empty()
                    || matches!(v.trim(), "long" | "light" | "oneshot") => {}
            Some(_) => {
                return Err(bad_request(&format!(
                    "{ctx} 的 mode 取值不对，备份文件可能损坏，已取消导入（原有数据未改动）。"
                )))
            }
        }
        match ch.get("mode_switches") {
            None | Some(Value::Null) => {}
            Some(obj @ Value::Object(_)) => {
                for key in MODE_SWITCH_KEYS {
                    if let Some(v) = obj.get(key).filter(|v| !v.is_null()) {
                        if !is_boolish(v) {
                            return Err(bad_request(&format!(
                                "{ctx} 的 mode_switches.{key} 类型不对，备份文件可能损坏，已取消导入（原有数据未改动）。"
                            )));
                        }
                    }
                }
            }
            Some(_) => {
                return Err(bad_request(&format!(
                    "{ctx} 的 mode_switches 类型不对，备份文件可能损坏，已取消导入（原有数据未改动）。"
                )))
            }
        }
        // 记性档位：旧备份无字段容错（导入默认均衡）；写了必须是
        // 五档 key/中文档名，坏了整份拒绝不悄悄改记性。
        match ch.get("memory_tier") {
            None | Some(Value::Null) => {}
            Some(Value::String(v)) if memory_tier_known(v) => {}
            Some(_) => {
                return Err(bad_request(&format!(
                    "{ctx} 的 memory_tier 取值不对，备份文件可能损坏，已取消导入（原有数据未改动）。"
                )))
            }
        }
        if let Some(detail) = ch.get("relationship_detail").filter(|v| !v.is_null()) {
            if !detail.is_object() {
                return Err(bad_request(&format!(
                    "{ctx} 的 relationship_detail 类型不对，已取消导入（原有数据未改动）。"
                )));
            }
            if let Some(v) = detail.get("address_terms_by_stage").filter(|v| !v.is_null()) {
                let ok = v.as_array().map(|arr| arr.len() <= 5
                    && arr.iter().all(|x| x.is_string())).unwrap_or(false);
                if !ok {
                    return Err(bad_request(&format!(
                        "{ctx} 的五阶段称呼类型不对，已取消导入（原有数据未改动）。"
                    )));
                }
            }
            validate_scalar_fields(
                detail,
                &format!("{ctx} 的关系数据"),
                &["address_term"],
                &[
                    "closeness",
                    "trust",
                    "initiative",
                    "unlocked_stage",
                    "last_extract_msg_id",
                    "turns_since_extract",
                ],
                &["address_term_manual"],
            )?;
        }
        if let Some(prefs) = ch.get("prefs").filter(|v| !v.is_null()) {
            if !prefs.is_object() {
                return Err(bad_request(&format!(
                    "{ctx} 的 prefs 类型不对，已取消导入（原有数据未改动）。"
                )));
            }
            validate_scalar_fields(
                prefs,
                &format!("{ctx} 的偏好"),
                &["proactive_freq", "last_proactive_at"],
                &["journal_seen_diary_id", "journal_seen_memory_id", "chat_seen_message_id"],
                &["theater_level_enabled", "nsfw_enabled"],
            )?;
        }
        // emotion：出现就必须是对象，字段类型逐项验（旧备份无此项容错）。
        if let Some(emotion) = ch.get("emotion").filter(|v| !v.is_null()) {
            if !emotion.is_object() {
                return Err(bad_request(&format!(
                    "{ctx} 的 emotion 类型不对，已取消导入（原有数据未改动）。"
                )));
            }
            validate_scalar_fields(
                emotion,
                &format!("{ctx} 的情绪数据"),
                &["reason", "updated_at"],
                &["value"],
                &[],
            )?;
        }
        // alternate_greetings：出现就必须是字符串数组且不超上限，
        // 类型坏了整份拒绝，不默默降级成空丢多开场白。
        if let Some(v) = ch.get("alternate_greetings").filter(|v| !v.is_null()) {
            let arr = v.as_array().ok_or_else(|| {
                bad_request(&format!(
                    "{ctx} 的 alternate_greetings 类型不对，已取消导入（原有数据未改动）。"
                ))
            })?;
            if arr.len() > MAX_ALTERNATE_GREETINGS {
                return Err(bad_request(&format!(
                    "{ctx} 的多开场白太多（超过 {MAX_ALTERNATE_GREETINGS} 条），已取消导入（原有数据未改动）。"
                )));
            }
            if !arr.iter().all(|x| x.is_string()) {
                return Err(bad_request(&format!(
                    "{ctx} 的 alternate_greetings 类型不对，已取消导入（原有数据未改动）。"
                )));
            }
        }
        // 子集合：出现就必须是对象数组，条目字段类型逐项验；
        // 每集合带条数上限，超限整份拒绝不静默截断。
        let collections: &[(&str, usize, &[&str], &[&str], &[&str])] = &[
            (
                "memories",
                MAX_MEMORIES_PER_CHARACTER,
                &["content", "level", "last_touched", "created_at"],
                &["id", "importance", "strength"],
                &[],
            ),
            (
                "messages",
                MAX_MESSAGES_PER_CHARACTER,
                &[
                    "kind", "msg_type", "role", "content", "level", "created_at",
                    "quote_content", "quote_role",
                ],
                &["id", "session_id", "reply_to_user_message_id"],
                &[],
            ),
            (
                "world_entries",
                MAX_WORLD_ENTRIES_PER_CHARACTER,
                &["keywords", "content", "level", "secondary_keywords"],
                &["id", "probability", "depth"],
                &["enabled", "is_constant"],
            ),
            (
                "diaries",
                MAX_DIARIES_PER_CHARACTER,
                &["content", "level", "created_at"],
                &["id"],
                &[],
            ),
            (
                "theater_sessions",
                MAX_THEATER_SESSIONS_PER_CHARACTER,
                &[
                    "title", "scene_prompt", "level", "status", "created_at", "ended_at",
                    "persona_name", "persona_desc", "persona_gender", "persona_pronoun", "summary",
                    "scene_id", "plugin_id", "goal", "end_condition",
                    "flags_json", "settlement_json", "image_path",
                ],
                &["id", "summary_upto_id", "chapter"],
                &["completed"],
            ),
            (
                "serial_progress",
                1000,
                &[
                    "plugin_id", "scene_id", "title", "key_choice", "ending",
                    "completed_at",
                ],
                &["chapter"],
                &["completed"],
            ),
            (
                "regex_rules",
                MAX_REGEX_RULES_PER_CHARACTER,
                &[
                    "name", "scriptName", "find_regex", "findRegex", "find",
                    "replace_string", "replaceString", "replace", "level", "placement",
                ],
                &["id"],
                &["enabled", "disabled"],
            ),
            (
                "life_events",
                MAX_LIFE_EVENTS_PER_CHARACTER,
                &["event_date", "content", "used_in", "created_at"],
                &["id"],
                &[],
            ),
            (
                "status_fields",
                MAX_STATUS_FIELDS_PER_CHARACTER,
                &["label", "value", "level", "created_at", "updated_at"],
                &["id", "sort_order"],
                &["enabled"],
            ),
            (
                "anniversaries",
                MAX_ANNIVERSARIES_PER_CHARACTER,
                &["title", "created_at"],
                &["id", "month", "day"],
                &[],
            ),
            (
                "character_layers",
                10,
                &["layer_key", "text", "source_kind"],
                &[],
                &["enabled"],
            ),
            (
                "relationship_events",
                MAX_RELATIONSHIP_EVENTS_PER_CHARACTER,
                &["note", "created_at"],
                &["id", "from_stage", "to_stage"],
                &[],
            ),
        ];
        for (key, cap, text_fields, number_fields, bool_fields) in collections {
            let items: &[Value] = match ch.get(key) {
                None | Some(Value::Null) => continue,
                Some(Value::Array(arr)) => arr,
                Some(_) => {
                    return Err(bad_request(&format!(
                        "{ctx} 的 {key} 类型不对，文件可能损坏，已取消导入（原有数据未改动）。"
                    )))
                }
            };
            if items.len() > *cap {
                return Err(bad_request(&format!(
                    "{ctx} 的 {key} 太多（超过 {cap} 条），已取消导入（原有数据未改动）。"
                )));
            }
            if *key == "messages" {
                total_messages += items.len();
                if total_messages > MAX_TOTAL_MESSAGES {
                    return Err(bad_request(&format!(
                        "备份里消息总量太多（超过 {MAX_TOTAL_MESSAGES} 条），已取消导入（原有数据未改动）。"
                    )));
                }
            }
            for (j, item) in items.iter().enumerate() {
                let item_ctx = format!("{ctx} 的 {key} 第 {} 条", j + 1);
                if !item.is_object() {
                    return Err(bad_request(&format!(
                        "{item_ctx} 数据不完整，文件可能损坏，已取消导入（原有数据未改动）。"
                    )));
                }
                validate_scalar_fields(item, &item_ctx, text_fields, number_fields, bool_fields)?;
                match *key {
                    "messages" => {
                        validate_enum_field(item, &item_ctx, "kind", &["daily", "theater"])?;
                        validate_enum_field(item, &item_ctx, "msg_type", &["chat", "opening"])?;
                        validate_enum_field(
                            item,
                            &item_ctx,
                            "role",
                            &["user", "assistant", "system"],
                        )?;
                        if let Some(status) = item.get("status") {
                            if !status.is_null() && !status.is_array() {
                                return Err(bad_request(&format!(
                                    "{item_ctx} 的 status 类型不对，已取消导入（原有数据未改动）。"
                                )));
                            }
                        }
                        if let Some(choices) = item.get("choices") {
                            let ok = choices.is_null()
                                || choices.as_array()
                                    .map(|a| a.len() <= 8
                                        && a.iter().all(|x| x.is_string()))
                                    .unwrap_or(false);
                            if !ok {
                                return Err(bad_request(&format!(
                                    "{item_ctx} 的 choices 类型不对，已取消导入（原有数据未改动）。"
                                )));
                            }
                        }
                    }
                    "theater_sessions" => {
                        validate_enum_field(item, &item_ctx, "status", &["active", "ended"])?;
                    }
                    "serial_progress" => {
                        if let Some(flags) = item.get("flags") {
                            if !flags.is_null() && !flags.is_array() {
                                return Err(bad_request(&format!(
                                    "{item_ctx} 的 flags 类型不对，已取消导入（原有数据未改动）。"
                                )));
                            }
                        }
                    }
                    _ => {}
                }
            }
        }
    }
    Ok(characters)
}

/// 导入备份：merge 作为新角色追加（新 id，session_id 重映射）；
/// replace 先完整校验并导入新数据、最后才删旧角色。settings 导入忽略 api_key；
/// 备份含 model_profiles 时整表替换为备份的配置（备份不含密钥、混入的密钥字段忽略；
/// 同名同址同模型保留本机密钥，其余为空需重填）；旧备份无此字段时只按 settings 更新主配置。
/// 备份范围与入口匹配校验（0.1.17）：全量入口不收单角色文件、
/// 单角色入口不收全量文件，免得用户选错文件把数据导错地方。
/// export_scope 缺失/为空是旧备份，不拦（旧全量与旧单角色包都无此字段）。
fn check_backup_scope(backup: &Value, entry: &str) -> Result<(), Response> {
    let scope = backup.get("export_scope").and_then(|v| v.as_str())
        .unwrap_or("").trim();
    match (entry, scope) {
        ("full", "character") => Err(bad_request(
            "这是单角色导出文件，不能用全量备份导入。请到「数据与备份」里用单角色导入入口导入这一位角色。",
        )),
        ("character", "full") => Err(bad_request(
            "这是全量备份文件，不能用单角色导入。请到「数据与备份」里用全量备份导入（合并或覆盖恢复）。",
        )),
        _ => Ok(()),
    }
}

async fn backup_import(
    State(state): State<Arc<AppState>>,
    Json(body): Json<Value>,
) -> ApiResult {
    let backup = body.get("backup").cloned().ok_or_else(|| {
        app_log(&state.db_path, "WARN", "backup.import", "导入请求缺少备份内容，已拒绝");
        bad_request("缺少备份内容（backup）。")
    })?;
    let mode = opt_str(&body, "mode").unwrap_or_else(|| "merge".to_string());
    if mode != "merge" && mode != "replace" {
        app_log(&state.db_path, "WARN", "backup.import", "导入 mode 不合法，已拒绝");
        return Err(bad_request("mode 只能是 merge（合并）或 replace（覆盖）。"));
    }
    // 入口范围：默认全量入口；前端单角色导入可带 import_scope=character
    // 走同一接口（或改走 /characters/import-package），此时只收单角色
    // 文件、只许 merge、且文件里只能有一位角色。
    let import_scope = opt_str(&body, "import_scope").unwrap_or_default();
    let entry = if import_scope.trim() == "character" { "character" } else { "full" };
    if let Err(resp) = check_backup_scope(&backup, entry) {
        app_log(&state.db_path, "WARN", "backup.import",
            &format!("备份范围与{entry}导入入口不匹配，已拒绝"));
        return Err(resp);
    }
    if entry == "character" {
        if mode == "replace" {
            return Err(bad_request("单角色导入只能合并进来，不能覆盖恢复。"));
        }
        let count = backup.get("characters").and_then(|c| c.as_array())
            .map(|a| a.len()).unwrap_or(0);
        if count != 1 {
            return Err(bad_request(
                "这不是单角色导出文件。请选择从「数据与备份」里导出的那一位角色文件。",
            ));
        }
    }
    let mut conn = state.conn()?;
    let (imported_ids, imported_model_profiles, skipped) =
        import_backup_value(&mut conn, &backup, &mode, &state.db_path)?;
    Ok(ok_json(json!({
        "ok": true,
        "mode": mode,
        "imported_characters": imported_ids.len(),
        "imported_model_profiles": imported_model_profiles,
        // 丢弃计数（M7）：空内容/无效条目跳过多少明示，不静默。
        "skipped": skipped.total(),
        "skipped_detail": skipped.to_json(),
    })))
}

/// 导入时丢弃的条目计数（空内容记忆/日记/世界书/消息、无效纪念日、
/// 同名/无效状态字段、解析不了的正则等）。响应回报总数+分类明细。
#[derive(Default)]
struct ImportSkipped {
    memories: usize,
    messages: usize,
    world_entries: usize,
    diaries: usize,
    anniversaries: usize,
    relationship_events: usize,
    life_events: usize,
    status_fields: usize,
    regex_rules: usize,
    alternate_greetings: usize,
    theater_personas: usize,
    avatar_images: usize,
    plugins: usize,
}

impl ImportSkipped {
    fn total(&self) -> usize {
        self.memories
            + self.messages
            + self.world_entries
            + self.diaries
            + self.anniversaries
            + self.relationship_events
            + self.life_events
            + self.status_fields
            + self.regex_rules
            + self.alternate_greetings
            + self.theater_personas
            + self.avatar_images
            + self.plugins
    }
    fn to_json(&self) -> Value {
        json!({
            "memories": self.memories,
            "messages": self.messages,
            "world_entries": self.world_entries,
            "diaries": self.diaries,
            "anniversaries": self.anniversaries,
            "relationship_events": self.relationship_events,
            "life_events": self.life_events,
            "status_fields": self.status_fields,
            "regex_rules": self.regex_rules,
            "alternate_greetings": self.alternate_greetings,
            "theater_personas": self.theater_personas,
            "avatar_images": self.avatar_images,
            "plugins": self.plugins,
        })
    }
}

/// 备份导入核心（全量备份与单角色包共用）：先完整校验，再在一个事务里
/// 导入全部角色；replace 最后才删旧角色，任何一步失败整事务回滚、
/// 原有数据不动。返回 (新角色 id 列表, 导入的模型配置数, 丢弃计数)。
/// settings/model_profiles 只在 backup 里带了才处理，且绝不读密钥字段。
/// 导入失败统一进运行日志（只记 mode 与状态，不记备份内容）。
fn import_backup_value(
    conn: &mut Connection,
    backup: &Value,
    mode: &str,
    db_path: &std::path::Path,
) -> Result<(Vec<i64>, usize, ImportSkipped), Response> {
    match import_backup_value_inner(conn, backup, mode, db_path) {
        Ok(result) => Ok(result),
        Err(resp) => {
            let status = resp.status();
            app_log(
                db_path,
                if status.is_client_error() { "WARN" } else { "ERROR" },
                "backup.import",
                &format!("mode={mode} 导入失败（HTTP {}），原有数据未改动", status.as_u16()),
            );
            Err(resp)
        }
    }
}

/// 同服务商判定（0.3.2）：地址归一后相等，或只差尾部 /v1
/// （引导带 /v1、旧默认不带，同一家 DeepSeek）。
fn same_provider(a: &str, b: &str) -> bool {
    fn norm(u: &str) -> String {
        let u = normalize_base_url(u).to_lowercase();
        u.strip_suffix("/v1").map(|s| s.to_string()).unwrap_or(u)
    }
    norm(a) == norm(b)
}

fn import_backup_value_inner(
    conn: &mut Connection,
    backup: &Value,
    mode: &str,
    db_path: &std::path::Path,
) -> Result<(Vec<i64>, usize, ImportSkipped), Response> {
    // 导入前完整校验：不过关整份拒绝，数据库一根汗毛不动。
    let characters = validate_backup_value(backup, mode)?;
    // 插件包同样先验后写：任一包校验不过整份备份拒绝。
    // 旧备份无 plugins 字段时不碰本机已装插件。
    let plugin_entries: Option<Vec<(Value, Vec<String>, Vec<(i64, bool)>, Option<Vec<crate::plugins::PluginAttachment>>)>> =
        match backup.get("plugins") {
            None | Some(Value::Null) => None,
            Some(Value::Array(items)) => {
                if items.len() > 200 {
                    return Err(bad_request("备份里的插件太多（上限 200 个），已拒绝导入。"));
                }
                let mut parsed = Vec::new();
                for item in items {
                    let package = item.get("package").cloned().unwrap_or_else(|| item.clone());
                    let (mut manifest, _warnings) = crate::plugins::validate_package(&package)
                        .map_err(|m| bad_request(&format!("备份里的插件包校验不过：{m}")))?;
                    // 0.2.0：备份里带了验章结果就以它为准（规范化包
                    // 重算会把 verified 降成 mismatch）；没带才用重算值。
                    if let Some(st) = item.get("signature_status").and_then(|v| v.as_str()) {
                        if matches!(st, "verified" | "unsigned" | "mismatch") {
                            manifest["signature_status"] = json!(st);
                        }
                    }
                    if let Some(au) = item.get("signature_author").and_then(|v| v.as_str()) {
                        if !au.trim().is_empty() {
                            manifest["signature_author"] = json!(au.trim());
                        }
                    }
                    let enabled: Vec<String> = item
                        .get("enabled_instructions")
                        .and_then(|v| v.as_array())
                        .map(|a| a.iter().filter_map(|v| v.as_str().map(|s| s.to_string())).collect())
                        .unwrap_or_default();
                    let character_enabled: Vec<(i64, bool)> = item
                        .get("character_enabled")
                        .and_then(|v| v.as_array())
                        .map(|a| {
                            a.iter()
                                .filter_map(|e| {
                                    let cid = e.get("character_id").and_then(|v| v.as_i64())?;
                                    let en = e.get("enabled").and_then(|v| v.as_bool()).unwrap_or(true);
                                    Some((cid, en))
                                })
                                .collect()
                        })
                        .unwrap_or_default();
                    // 附件随备份恢复（0.1.9）：校验不过整份拒绝，不静默丢图。
                    let attachments = match item.get("attachments") {
                        None | Some(Value::Null) => None,
                        Some(v) => Some(crate::plugins::validate_attachments(v)
                            .map_err(|m| bad_request(&format!("备份里的插件附件校验不过：{m}")))?),
                    };
                    parsed.push((manifest, enabled, character_enabled, attachments));
                }
                Some(parsed)
            }
            Some(_) => {
                return Err(bad_request("备份里的 plugins 格式不对，已拒绝导入。"));
            }
        };

    let tx = conn
        .transaction()
        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e.to_string()))?;
    // replace 先记下旧角色 id，全部新数据导入并校验可见后最后才删；
    // 旧 id 读不出就取消，免得删不干净或误删。
    let old_character_ids: Vec<i64> = if mode == "replace" {
        let mut stmt = tx
            .prepare("SELECT CAST(id AS INTEGER) FROM characters")
            .map_err(db_err)?;
        let mut ids = Vec::new();
        for row in stmt.query_map([], |r| r.get::<_, i64>(0)).map_err(db_err)? {
            ids.push(row.map_err(|e| {
                app_log(db_path, "ERROR", "backup.import", &format!("覆盖导入前旧角色 id 读不出，已取消：{e}"));
                db_err(e)
            })?);
        }
        drop(stmt);
        ids
    } else {
        Vec::new()
    };
    let mut imported_ids: Vec<i64> = Vec::new();
    let mut character_id_map: Vec<(i64, i64)> = Vec::new();
    let mut skipped = ImportSkipped::default();
    // 头像字节先在内存里攒着，文件 commit 前才落盘（见 PendingAvatar）。
    let mut pending_avatars: Vec<PendingAvatar> = Vec::new();
    for ch in &characters {
        let name_raw = v_str(ch, "name");
        // 空名兜底：不丢弃整位角色，用「未命名角色」导入并记日志。
        let name = if name_raw.trim().is_empty() {
            app_log(db_path, "WARN", "backup.import", "备份角色缺少名字，已用未命名角色导入");
            "未命名角色".to_string()
        } else {
            name_raw
        };
        let age = opt_age(ch).flatten().filter(|a| (0..=150).contains(a));
        let relationship = {
            let r = v_str(ch, "relationship");
            if r.trim().is_empty() {
                "陌生人".to_string()
            } else {
                r
            }
        };
        let source = {
            let s = v_str(ch, "source");
            if s.trim().is_empty() {
                "backup".to_string()
            } else {
                s
            }
        };
        // 旧备份无 theater_opening 时为空，兼容；旧备份的 daily opening
        // 消息在下面 messages 导入时迁移进来，不丢。
        let mut theater_opening = truncate_chars(v_str(ch, "theater_opening").trim(), 12_000);
        let new_id = insert_character(
            &tx,
            name.trim(),
            age,
            &v_str(ch, "summary"),
            &v_str(ch, "description"),
            &relationship,
            &v_str(ch, "gender"),
            &source,
            &theater_opening,
        )?;
        {
            // 0.1.15 模式恢复：旧备份无字段默认 long 全开；
            // 带开关时合并到该模式预设后存生效值。
            let imported_mode = normalize_mode(&v_str(ch, "mode")).to_string();
            let imported_switches = parse_mode_switches(ch, &imported_mode)?;
            write_mode(&tx, new_id, &Some((
                imported_mode,
                imported_switches.map(|s| s.to_json().to_string()).unwrap_or_default(),
            )))?;
        }
        {
            // 记性档位恢复：旧备份无字段默认均衡（列默认值），
            // 带了按备份值归一落库。
            let imported_tier = normalize_memory_tier(&v_str(ch, "memory_tier")).to_string();
            write_memory_tier(&tx, new_id, &Some(imported_tier))?;
            let imported_likes = truncate_chars(v_str(ch, "likes").trim(), 200);
            if !imported_likes.is_empty() {
                tx.execute("UPDATE characters SET likes=?1 WHERE id=?2",
                    params![imported_likes, new_id]).map_err(db_err)?;
            }
            let imported_voice = truncate_chars(v_str(ch, "voice_id").trim(), 200);
            if !imported_voice.is_empty() {
                tx.execute("UPDATE characters SET voice_id=?1 WHERE id=?2",
                    params![imported_voice, new_id]).map_err(db_err)?;
            }
        }
        {
            // 多开场白：空条目与超过上限的计数丢弃，不静默截断。
            let mut alternates: Vec<String> = Vec::new();
            if let Some(arr) = ch
                .get("alternate_greetings")
                .and_then(|v| v.as_array())
            {
                for v in arr {
                    let s = v
                        .as_str()
                        .map(|s| truncate_chars(s.trim(), 12_000))
                        .unwrap_or_default();
                    if s.is_empty() || alternates.len() >= MAX_ALTERNATE_GREETINGS {
                        skipped.alternate_greetings += 1;
                    } else {
                        alternates.push(s);
                    }
                }
            }
            if !alternates.is_empty() {
                tx.execute("UPDATE characters SET alternate_greetings=?1 WHERE id=?2",
                    params![serde_json::to_string(&alternates).unwrap_or_else(|_| "[]".into()), new_id])
                    .map_err(db_err)?;
            }
        }
        // 0.1.0：卡内指令+勾选、城市、情绪、生活事件（旧备份无此项保持默认）。
        // 旧备份无原版字段：以编辑版为原版兜底；met_date 不合法忽略。
        let card_sys = truncate_chars(&v_str(ch, "card_system_prompt"), 12_000);
        let card_post = truncate_chars(&v_str(ch, "card_post_history"), 12_000);
        let card_sys_orig = {
            let v = truncate_chars(&v_str(ch, "card_system_prompt_original"), 12_000);
            if v.is_empty() { card_sys.clone() } else { v }
        };
        let card_post_orig = {
            let v = truncate_chars(&v_str(ch, "card_post_history_original"), 12_000);
            if v.is_empty() { card_post.clone() } else { v }
        };
        let met = parse_met_date(&v_str(ch, "met_date"))
            .map(|(y, m, d)| format!("{y:04}-{m:02}-{d:02}")).unwrap_or_default();
        // 事务内写失败一律传播回滚，不吞错报成功（M7）。
        tx.execute(
            "UPDATE characters SET card_system_prompt=?1, card_post_history=?2, \
             use_card_system_prompt=?3, use_card_post_history=?4, city=?5, \
             card_system_prompt_original=?6, card_post_history_original=?7, met_date=?8, \
             theater_prompt=?9 WHERE id=?10",
            params![
                card_sys, card_post,
                opt_bool(ch, "use_card_system_prompt").unwrap_or(false) as i64,
                opt_bool(ch, "use_card_post_history").unwrap_or(false) as i64,
                truncate_chars(v_str(ch, "city").trim(), 40),
                card_sys_orig, card_post_orig, met,
                truncate_chars(&v_str(ch, "theater_prompt"), 12_000),
                new_id
            ],
        )
        .map_err(db_err)?;
        if let Some(emotion) = ch.get("emotion").filter(|v| v.is_object()) {
            tx.execute(
                "UPDATE relationships SET emotion_value=?1, emotion_reason=?2, emotion_updated_at=?3 \
                 WHERE character_id=?4",
                params![
                    v_f64(emotion, "value", 0.0).clamp(-1.0, 1.0),
                    truncate_chars(&v_str(emotion, "reason"), 60),
                    v_str(emotion, "updated_at"),
                    new_id
                ],
            )
            .map_err(db_err)?;
        }
        for ev in v_array(ch, "life_events") {
            let content = truncate_chars(v_str(ev, "content").trim(), 200);
            let date = v_str(ev, "event_date");
            if content.is_empty() || date.trim().is_empty() {
                skipped.life_events += 1;
                continue;
            }
            let created = { let t = v_str(ev, "created_at"); if t.is_empty() { now_iso() } else { t } };
            tx.execute(
                "INSERT INTO life_events(character_id,event_date,content,used_in,created_at) VALUES(?1,?2,?3,?4,?5)",
                params![new_id, date.trim(), content, v_str(ev, "used_in"), created],
            )
            .map_err(db_err)?;
        }
        // 头像（D 批）：带 avatar_image 就解码校验（base64/大小/魔数），
        // 合法才把 avatar_path 指向 avatars/{new_id}.png 并排队落盘；
        // 无效/超限计 skipped、avatar_path 留空，不回退到备份里的旧
        // 绝对路径。旧备份只有 avatar_path：文件在本机存在才保留，
        // 不存在就清空并计数，绝不留指向空气的假路径。
        match ch.get("avatar_image").filter(|v| !v.is_null()) {
            Some(image) => match decode_avatar_image(image) {
                Some(bytes) => {
                    let target = avatar_dir_for_db(db_path).join(format!("{new_id}.png"));
                    tx.execute(
                        "UPDATE characters SET avatar_path=?1 WHERE id=?2",
                        params![target.to_string_lossy(), new_id],
                    )
                    .map_err(db_err)?;
                    pending_avatars.push(PendingAvatar {
                        character_id: new_id,
                        target,
                        bytes,
                    });
                }
                None => {
                    skipped.avatar_images += 1;
                    app_log(
                        db_path,
                        "WARN",
                        "backup.import",
                        &format!(
                            "角色 id={new_id} 头像数据无效或超过 2MiB，已跳过头像，其余数据照常导入"
                        ),
                    );
                }
            },
            None => {
                let avatar_path = v_str(ch, "avatar_path");
                if !avatar_path.trim().is_empty() {
                    if Path::new(&avatar_path).is_file() {
                        tx.execute(
                            "UPDATE characters SET avatar_path=?1 WHERE id=?2",
                            params![avatar_path, new_id],
                        )
                        .map_err(db_err)?;
                    } else {
                        skipped.avatar_images += 1;
                        app_log(
                            db_path,
                            "WARN",
                            "backup.import",
                            &format!(
                                "角色 id={new_id} 旧备份头像路径在本机不存在，已清空头像路径"
                            ),
                        );
                    }
                }
            }
        }
        let created_at = v_str(ch, "created_at");
        if !created_at.is_empty() {
            tx.execute(
                "UPDATE characters SET created_at=?1 WHERE id=?2",
                params![created_at, new_id],
            )
            .map_err(db_err)?;
        }
        // 关系三维与称呼（缺失时保留 insert_character 的初始值）
        if let Some(detail) = ch.get("relationship_detail") {
            let raw_address = truncate_chars(v_str(detail, "address_term").trim(), 20);
            // 旧备份无 address_term_manual：默认非手动（自动演化）；
            // 称呼为空时标记不成立（空称呼兜底「你」不该被手动锁死），
            // 但手动明确设的「你」要保留标记往返。
            let address_manual = opt_bool(detail, "address_term_manual").unwrap_or(false)
                && !raw_address.is_empty();
            let address = if raw_address.is_empty() {
                "你".to_string()
            } else {
                raw_address
            };
            // 已解锁阶段：旧备份无此字段时按三维算，绝不因缺字段丢解锁。
            let imported_stage = opt_i64(detail, "unlocked_stage")
                .map(|n| n.clamp(0, 4))
                .unwrap_or_else(|| {
                    relationship_stage(
                        &relationship,
                        clamp01(v_f64(detail, "closeness", 0.05)),
                        clamp01(v_f64(detail, "trust", 0.05)),
                        clamp01(v_f64(detail, "initiative", 0.10)),
                    )
                });
            let mut slots: Vec<String> = (0..5).map(|i| detail
                .get("address_terms_by_stage").and_then(|v| v.as_array())
                .and_then(|arr| arr.get(i)).and_then(|v| v.as_str())
                .map(|s| truncate_chars(s.trim(), 20)).unwrap_or_default()).collect();
            // 旧备份只有单栏手动称呼：迁入导入时当前阶段栏。
            if slots.iter().all(|s| s.is_empty()) && address_manual {
                slots[imported_stage as usize] = address.clone();
            }
            let address = if !slots[imported_stage as usize].is_empty() {
                slots[imported_stage as usize].clone()
            } else { address };
            let address_manual = !slots[imported_stage as usize].is_empty();
            tx.execute(
                "UPDATE relationships SET closeness=?1, trust=?2, initiative=?3, address_term=?4, \
                 unlocked_stage=?5, address_term_manual=?6, address_terms_by_stage=?7 \
                 WHERE character_id=?8",
                params![
                    clamp01(v_f64(detail, "closeness", 0.05)),
                    clamp01(v_f64(detail, "trust", 0.05)),
                    clamp01(v_f64(detail, "initiative", 0.10)),
                    address,
                    imported_stage,
                    address_manual as i64,
                    serde_json::to_string(&slots).unwrap_or_else(|_| "[]".into()),
                    new_id
                ],
            )
            .map_err(db_err)?;
        }
        if let Some(prefs) = ch.get("prefs") {
            // 旧备份字段名只读兼容，落库一律新列。
            let tl_enabled = opt_bool(prefs, "theater_level_enabled")
                .or_else(|| opt_bool(prefs, "nsfw_enabled"))
                .unwrap_or(false);
            let freq = {
                let f = v_str(prefs, "proactive_freq");
                if f.trim().is_empty() {
                    "normal".to_string()
                } else {
                    f
                }
            };
            // 旧备份无 last_proactive_at 时为 NULL，兼容。
            let last_proactive_at = prefs
                .get("last_proactive_at")
                .and_then(|x| x.as_str())
                .map(|x| x.to_string());
            tx.execute(
                "UPDATE character_prefs SET theater_level_enabled=?1, proactive_freq=?2, level=?3, \
                 last_proactive_at=?4 WHERE character_id=?5",
                params![
                    tl_enabled as i64,
                    freq,
                    if tl_enabled { "L1" } else { "L0" },
                    last_proactive_at,
                    new_id
                ],
            )
            .map_err(db_err)?;
        }
        // 正则规则（旧备份无此字段时为空，兼容；也兼容酒馆字段名）。
        // 解析不了的（find_regex 为空等）计数丢弃，不静默。
        for r in v_array(ch, "regex_rules") {
            match parse_regex_script(r) {
                Some(rule) => {
                    insert_regex_rule(&tx, new_id, &rule)?;
                }
                None => skipped.regex_rules += 1,
            }
        }
        // 自定义状态字段（旧备份无此字段时为空，兼容；无效/同名条目
        // 跳过并计数）。
        for f in v_array(ch, "status_fields") {
            let (label, value) = match validate_status_field(&v_str(f, "label"), &v_str(f, "value"))
            {
                Ok(pair) => pair,
                Err(_) => {
                    skipped.status_fields += 1;
                    continue;
                }
            };
            if status_label_taken(&tx, new_id, &label, None) {
                skipped.status_fields += 1;
                continue;
            }
            let enabled = opt_bool(f, "enabled").unwrap_or(true);
            let sort_order = opt_i64(f, "sort_order")
                .map(|n| n.clamp(-10_000, 10_000))
                .unwrap_or_else(|| {
                    load_status_fields(&tx, new_id)
                        .iter()
                        .map(|x| x.sort_order)
                        .max()
                        .map(|m| m + 1)
                        .unwrap_or(0)
                });
            let created = {
                let t = v_str(f, "created_at");
                if t.is_empty() { now_iso() } else { t }
            };
            let updated = {
                let t = v_str(f, "updated_at");
                if t.is_empty() { created.clone() } else { t }
            };
            tx.execute(
                "INSERT INTO status_fields(character_id,label,value,enabled,level,sort_order,created_at,updated_at) \
                 VALUES(?1,?2,?3,?4,?5,?6,?7,?8)",
                params![
                    new_id,
                    label,
                    value,
                    enabled as i64,
                    v_level(f).as_str(),
                    sort_order,
                    created,
                    updated
                ],
            )
            .map_err(db_err)?;
        }
        for a in v_array(ch, "anniversaries") {
            let (title, month, day) = match validate_anniversary(
                &v_str(a, "title"),
                opt_i64(a, "month").unwrap_or(0),
                opt_i64(a, "day").unwrap_or(0),
            ) {
                Ok(v) => v,
                Err(_) => {
                    skipped.anniversaries += 1;
                    continue;
                }
            };
            let created = {
                let t = v_str(a, "created_at");
                if t.is_empty() { now_iso() } else { t }
            };
            tx.execute(
                "INSERT INTO anniversaries(character_id,title,month,day,created_at) \
                 VALUES(?1,?2,?3,?4,?5)",
                params![new_id, title, month, day, created],
            )
            .map_err(db_err)?;
        }
        for ev in v_array(ch, "relationship_events") {
            let note = v_str(ev, "note");
            if note.trim().is_empty() {
                skipped.relationship_events += 1;
                continue;
            }
            let created = {
                let t = v_str(ev, "created_at");
                if t.is_empty() { now_iso() } else { t }
            };
            tx.execute(
                "INSERT INTO relationship_events(character_id,from_stage,to_stage,note,created_at) \
                 VALUES(?1,?2,?3,?4,?5)",
                params![
                    new_id,
                    opt_i64(ev, "from_stage").unwrap_or(0).clamp(0, 4),
                    opt_i64(ev, "to_stage").unwrap_or(0).clamp(0, 4),
                    note,
                    created
                ],
            )
            .map_err(db_err)?;
        }
        for e in v_array(ch, "world_entries") {
            let content = v_str(e, "content");
            if content.trim().is_empty() {
                skipped.world_entries += 1;
                continue;
            }
            let enabled = opt_bool(e, "enabled").unwrap_or(true);
            let keywords = v_str(e, "keywords");
            let level_manual = opt_bool(e, "level_manual").unwrap_or(false);
            let level = if level_manual {
                v_level(e)
            } else {
                v_level(e).max(classify_world_entry_level(&keywords, &content))
            };
            tx.execute(
                "INSERT INTO world_entries(character_id,keywords,content,level,enabled,secondary_keywords,is_constant,probability,depth,level_manual) \
                 VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?10)",
                params![new_id, keywords, content, level.as_str(), enabled as i64,
                    v_str(e, "secondary_keywords"),
                    opt_bool(e, "is_constant").unwrap_or(false) as i64,
                    v_f64(e, "probability", 100.0).clamp(0.0, 100.0),
                    opt_i64(e, "depth").unwrap_or(4).clamp(0, 50),
                    level_manual as i64],
            )
            .map_err(db_err)?;
        }
        for m in v_array(ch, "memories") {
            let content = v_str(m, "content");
            if content.trim().is_empty() {
                skipped.memories += 1;
                continue;
            }
            let touched = {
                let t = v_str(m, "last_touched");
                if t.is_empty() {
                    now_iso()
                } else {
                    t
                }
            };
            let created = {
                let t = v_str(m, "created_at");
                if t.is_empty() {
                    touched.clone()
                } else {
                    t
                }
            };
            tx.execute(
                "INSERT INTO memories(character_id,content,importance,strength,level,last_touched,created_at,source) \
                 VALUES(?1,?2,?3,?4,?5,?6,?7,?8)",
                params![
                    new_id,
                    content,
                    clamp01(v_f64(m, "importance", 0.5)),
                    clamp01(v_f64(m, "strength", 0.8)),
                    v_level(m).as_str(),
                    touched,
                    created,
                    if v_str(m, "source") == "initial_memory" {
                        "initial_memory"
                    } else {
                        ""
                    }
                ],
            )
            .map_err(db_err)?;
        }
        for d in v_array(ch, "diaries") {
            let content = v_str(d, "content");
            if content.trim().is_empty() {
                skipped.diaries += 1;
                continue;
            }
            let created = {
                let t = v_str(d, "created_at");
                if t.is_empty() {
                    now_iso()
                } else {
                    t
                }
            };
            tx.execute(
                "INSERT INTO diaries(character_id,content,level,created_at) VALUES(?1,?2,?3,?4)",
                params![new_id, content, v_level(d).as_str(), created],
            )
            .map_err(db_err)?;
        }
        // 剧场场次先导入，建旧 id -> 新 id 映射，消息 session_id 随之重映射。
        // 摘要游标 summary_upto_id 是旧消息 id，须等消息导入后按新 id
        // 重映射（M2：旧实现写死 0，续演把早期台词再追加一遍进摘要）。
        let mut session_map: HashMap<i64, i64> = HashMap::new();
        // (新 session id, 旧 session id, 摘要, 旧摘要游标)
        let mut session_summaries: Vec<(i64, Option<i64>, String, i64)> = Vec::new();
        for s in v_array(ch, "theater_sessions") {
            let status = if v_str(s, "status") == "ended" {
                "ended"
            } else {
                "active"
            };
            let created = {
                let t = v_str(s, "created_at");
                if t.is_empty() {
                    now_iso()
                } else {
                    t
                }
            };
            let ended_at = s
                .get("ended_at")
                .and_then(|x| x.as_str())
                .map(|x| x.to_string());
            tx.execute(
                "INSERT INTO theater_sessions(character_id,title,scene_prompt,level,status,created_at,ended_at,persona_name,persona_desc,persona_gender,persona_pronoun,summary,summary_upto_id,scene_id,plugin_id,chapter,goal,end_condition,flags_json,completed,settlement_json,image_path) \
                 VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,0,?13,?14,?15,?16,?17,?18,?19,?20,?21)",
                params![
                    new_id,
                    v_str(s, "title"),
                    v_str(s, "scene_prompt"),
                    v_level(s).as_str(),
                    status,
                    created,
                    ended_at,
                    v_str(s, "persona_name"),
                    v_str(s, "persona_desc"),
                    // 旧备份无此二字段=未填空串。
                    normalize_gender(&v_str(s, "persona_gender")).to_string(),
                    truncate_chars(v_str(s, "persona_pronoun").trim(), 20),
                    v_str(s, "summary"),
                    truncate_chars(&v_str(s, "scene_id"), 200),
                    truncate_chars(&v_str(s, "plugin_id"), 200),
                    opt_i64(s, "chapter").unwrap_or(0).clamp(0, 999),
                    truncate_chars(&v_str(s, "goal"), 500),
                    truncate_chars(&v_str(s, "end_condition"), 500),
                    {
                        let f = v_str(s, "flags_json");
                        if f.trim().is_empty() { "[]".to_string() } else { truncate_chars(&f, 4000) }
                    },
                    opt_bool(s, "completed").unwrap_or(false) as i64,
                    truncate_chars(&v_str(s, "settlement_json"), 4000),
                    truncate_chars(&v_str(s, "image_path"), 200),
                ],
            )
            .map_err(db_err)?;
            let new_session_id = tx.last_insert_rowid();
            let old_session_id = opt_i64(s, "id");
            if let Some(old_id) = old_session_id {
                session_map.insert(old_id, new_session_id);
            }
            session_summaries.push((
                new_session_id,
                old_session_id,
                v_str(s, "summary"),
                opt_i64(s, "summary_upto_id").unwrap_or(0),
            ));
        }
        // 导入消息的旧->新映射：提取游标/摘要游标重映射都靠它。
        // (旧消息 id, 新消息 id, kind, 旧 session id)
        let mut imported_msgs: Vec<(Option<i64>, i64, String, Option<i64>)> = Vec::new();
        // 回复绑定待重映射：(新助手消息 id, 旧 reply_to_user_message_id)
        let mut pending_reply_bindings: Vec<(i64, i64)> = Vec::new();
        for m in v_array(ch, "messages") {
            let content = v_str(m, "content");
            if content.is_empty() {
                skipped.messages += 1;
                continue;
            }
            let kind = if v_str(m, "kind") == "theater" {
                "theater"
            } else {
                "daily"
            };
            let msg_type = if v_str(m, "msg_type") == "opening" {
                "opening"
            } else {
                "chat"
            };
            if kind == "daily" && msg_type == "opening" {
                // 旧备份的日常开场白迁移到 theater_opening，不进日常线、不丢。
                let content = content.trim();
                if content.is_empty() {
                    skipped.messages += 1;
                } else if !theater_opening.contains(content) {
                    if !theater_opening.trim().is_empty() {
                        theater_opening.push_str("\n\n");
                    }
                    theater_opening.push_str(content);
                    tx.execute(
                        "UPDATE characters SET theater_opening=?1 WHERE id=?2",
                        params![theater_opening, new_id],
                    )
                    .map_err(db_err)?;
                }
                continue;
            }
            let role = match v_str(m, "role").as_str() {
                "user" => "user",
                "system" => "system",
                _ => "assistant",
            };
            let session_id = opt_i64(m, "session_id")
                .and_then(|old| session_map.get(&old).copied());
            let created = {
                let t = v_str(m, "created_at");
                if t.is_empty() {
                    now_iso()
                } else {
                    t
                }
            };
            // 剧场状态栏（旧备份无 status 时为 NULL，兼容）。
            let status_json = m
                .get("status")
                .filter(|v| v.as_array().map(|a| !a.is_empty()).unwrap_or(false))
                .map(|v| v.to_string());
            let choices_json = m.get("choices")
                .and_then(|v| v.as_array())
                .map(|a| choices_to_json(&a.iter()
                    .filter_map(|x| x.as_str().map(|t| truncate_chars(t, 60)))
                    .collect::<Vec<_>>()))
                .unwrap_or_default();
            tx.execute(
                "INSERT INTO messages(character_id,kind,msg_type,role,content,level,session_id,status_json,quote_content,quote_role,choices_json,created_at) \
                 VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12)",
                params![
                    new_id,
                    kind,
                    msg_type,
                    role,
                    content,
                    v_level(m).as_str(),
                    session_id,
                    status_json,
                    v_str(m, "quote_content"),
                    v_str(m, "quote_role"),
                    choices_json,
                    created
                ],
            )
            .map_err(db_err)?;
            let new_msg_id = tx.last_insert_rowid();
            if role == "assistant" {
                if let Some(old_reply_to) = opt_i64(m, "reply_to_user_message_id")
                    .filter(|v| *v > 0)
                {
                    pending_reply_bindings.push((new_msg_id, old_reply_to));
                }
            }
            imported_msgs.push((
                opt_i64(m, "id"),
                new_msg_id,
                kind.to_string(),
                opt_i64(m, "session_id"),
            ));
        }
        // 回复绑定重映射：旧用户消息 id -> 新 id；对不上号就留 0
        // （未绑定，幂等走安全降级），绝不指向别的消息。
        for (new_msg_id, old_reply_to) in &pending_reply_bindings {
            if let Some((_, new_user_id, _, _)) = imported_msgs.iter()
                .find(|msg| msg.0 == Some(*old_reply_to))
            {
                tx.execute(
                    "UPDATE messages SET reply_to_user_message_id=?1 WHERE id=?2",
                    params![new_user_id, new_msg_id],
                )
                .map_err(db_err)?;
            }
        }
        // 游标重映射（M2）：备份里的游标是旧消息 id，导入后必须换成
        // 对应新消息 id。游标指向的消息不在备份里时，落到不大于它
        // 的最近一条已导入消息，宁可少读不可重读（重读会重复施加
        // 三维/情绪增量、重复追加摘要）。
        let remap_cursor = |old_cursor: i64,
                            filter: &dyn Fn(&(Option<i64>, i64, String, Option<i64>)) -> bool|
         -> i64 {
            if old_cursor <= 0 {
                return 0;
            }
            imported_msgs
                .iter()
                .filter(|msg| filter(msg))
                .filter_map(|msg| msg.0.map(|old| (old, msg.1)))
                .filter(|(old, _)| *old <= old_cursor)
                .max_by_key(|(old, _)| *old)
                .map(|(_, new)| new)
                .unwrap_or(0)
        };
        // 剧场摘要游标：摘要为空时游标清零重建（否则历史被游标挡住
        // 又没有摘要可看）；摘要在但旧游标缺失/为 0 且场次很长时，
        // 按摘要刷新规则（保留最近 16 条）落游标，防早期台词重复追加。
        for (new_session_id, old_session_id, summary, old_upto) in &session_summaries {
            let new_upto = if summary.trim().is_empty() {
                0
            } else if *old_upto > 0 {
                remap_cursor(*old_upto, &|msg| {
                    msg.2 == "theater" && msg.3 == *old_session_id
                })
            } else {
                let session_msgs: Vec<i64> = imported_msgs
                    .iter()
                    .filter(|msg| msg.2 == "theater" && msg.3 == *old_session_id)
                    .map(|msg| msg.1)
                    .collect();
                if session_msgs.len() > 24 {
                    session_msgs[session_msgs.len() - 17]
                } else {
                    0
                }
            };
            if new_upto != 0 {
                tx.execute(
                    "UPDATE theater_sessions SET summary_upto_id=?1 WHERE id=?2",
                    params![new_upto, new_session_id],
                )
                .map_err(db_err)?;
            }
        }
        // 记忆提取游标：新备份带字段按新消息 id 重映射并恢复计数；
        // 旧备份无字段时游标设为导入日常消息最大 id，防从最旧重读。
        let detail = ch.get("relationship_detail");
        let turns_since_extract = detail
            .and_then(|d| opt_i64(d, "turns_since_extract"))
            .unwrap_or(0)
            .clamp(0, 100_000);
        let last_extract_msg_id = match detail.and_then(|d| opt_i64(d, "last_extract_msg_id")) {
            Some(old_cursor) => remap_cursor(old_cursor, &|msg| msg.2 == "daily"),
            None => imported_msgs
                .iter()
                .filter(|msg| msg.2 == "daily")
                .map(|msg| msg.1)
                .max()
                .unwrap_or(0),
        };
        tx.execute(
            "UPDATE relationships SET last_extract_msg_id=?1, turns_since_extract=?2 \
             WHERE character_id=?3",
            params![last_extract_msg_id, turns_since_extract, new_id],
        )
        .map_err(db_err)?;
        // 手账已读游标：备份里的旧 id 导入后对不上新 id，
        // 直接以导入后的最新日记/记忆为已读基线，不亮一片红点。
        tx.execute(
            "UPDATE character_prefs SET \
             journal_seen_diary_id=COALESCE((SELECT MAX(id) FROM diaries WHERE character_id=?1),0),\
             journal_seen_memory_id=COALESCE((SELECT MAX(id) FROM memories WHERE character_id=?1),0) \
             WHERE character_id=?1",
            [new_id],
        )
        .map_err(db_err)?;
        // 对话已读游标随备份往返：新备份带字段时按旧->新消息 id
        // 重映射，未读条数原样保留；旧备份无字段时以导入的最新
        // 日常消息为已读基线，不亮一片红点。
        let chat_seen = match ch
            .get("prefs")
            .and_then(|prefs| opt_i64(prefs, "chat_seen_message_id"))
        {
            Some(old_cursor) => remap_cursor(old_cursor, &|msg| msg.2 == "daily"),
            None => imported_msgs
                .iter()
                .filter(|msg| msg.2 == "daily")
                .map(|msg| msg.1)
                .max()
                .unwrap_or(0),
        };
        tx.execute(
            "UPDATE character_prefs SET chat_seen_message_id=?1 WHERE character_id=?2",
            params![chat_seen, new_id],
        )
        .map_err(db_err)?;
        // 连载进度/旗标/结局恢复（0.1.9，旧备份无此项容错）。
        for row in v_array(ch, "serial_progress") {
            let plugin_id = truncate_chars(v_str(row, "plugin_id").trim(), 200);
            let scene_id = truncate_chars(v_str(row, "scene_id").trim(), 200);
            if plugin_id.is_empty() || scene_id.is_empty() {
                continue;
            }
            let flags_json = row.get("flags")
                .filter(|v| v.is_array())
                .map(|v| truncate_chars(&v.to_string(), 4000))
                .unwrap_or_else(|| "[]".to_string());
            tx.execute(
                "INSERT INTO serial_progress(character_id,plugin_id,scene_id,chapter,title,completed,key_choice,ending,flags_json,completed_at) \
                 VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?10) \
                 ON CONFLICT(character_id,plugin_id,scene_id) DO UPDATE SET \
                 chapter=excluded.chapter,title=excluded.title,completed=excluded.completed,\
                 key_choice=excluded.key_choice,ending=excluded.ending,\
                 flags_json=excluded.flags_json,completed_at=excluded.completed_at",
                params![
                    new_id, plugin_id, scene_id,
                    opt_i64(row, "chapter").unwrap_or(0).clamp(0, 999),
                    truncate_chars(&v_str(row, "title"), 200),
                    opt_bool(row, "completed").unwrap_or(true) as i64,
                    truncate_chars(&v_str(row, "key_choice"), 500),
                    truncate_chars(&v_str(row, "ending"), 200),
                    flags_json,
                    truncate_chars(&v_str(row, "completed_at"), 40),
                ],
            )
            .map_err(db_err)?;
        }
        // 0.1.11 分层与来源恢复（旧备份无此项容错）。
        for row in v_array(ch, "character_layers") {
            let key = v_str(row, "layer_key");
            if !["daily_persona", "daily_life", "theater_rules"].contains(&key.as_str()) {
                continue;
            }
            tx.execute(
                "INSERT INTO character_layers(character_id,layer_key,text,source_kind,enabled,updated_at) \
                 VALUES(?1,?2,?3,?4,?5,?6) \
                 ON CONFLICT(character_id,layer_key) DO UPDATE SET \
                 text=excluded.text,source_kind=excluded.source_kind,enabled=excluded.enabled",
                params![new_id, key,
                    truncate_chars(&v_str(row, "text"), 30_000),
                    truncate_chars(&v_str(row, "source_kind"), 40),
                    opt_bool(row, "enabled").unwrap_or(true) as i64,
                    now_iso()],
            ).map_err(db_err)?;
        }
        // 0.1.13 心事恢复（旧备份无此项容错）。
        for row in v_array(ch, "hearts").iter().take(500) {
            let kind = v_str(row, "kind");
            let content = truncate_chars(v_str(row, "content").trim(), 200);
            if content.is_empty() || !["wish", "complaint"].contains(&kind.as_str()) {
                continue;
            }
            let status = v_str(row, "status");
            tx.execute(
                "INSERT INTO character_hearts(character_id,kind,content,source,status,created_at) \
                 VALUES(?1,?2,?3,?4,?5,?6)",
                params![new_id, kind, content,
                    truncate_chars(&v_str(row, "source"), 40),
                    if ["open", "done", "seen"].contains(&status.as_str()) { status } else { "open".to_string() },
                    truncate_chars(&v_str(row, "created_at"), 40)],
            ).map_err(db_err)?;
        }
        // 0.1.16 生活线/纪念物/共同小事恢复（旧备份无此项容错，坏行跳过）。
        for row in v_array(ch, "weekly_lines").iter().take(200) {
            let week_key = truncate_chars(v_str(row, "week_key").trim(), 20);
            if week_key.is_empty() { continue; }
            let status = v_str(row, "status");
            tx.execute(
                "INSERT OR IGNORE INTO weekly_lines(character_id,week_key,theme,title,detail,beats_json,status,last_mentioned_date,mention_count,created_at,updated_at) \
                 VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?10)",
                params![new_id, week_key,
                    truncate_chars(&v_str(row, "theme"), 40),
                    truncate_chars(&v_str(row, "title"), 80),
                    truncate_chars(&v_str(row, "detail"), 200),
                    truncate_chars(&v_str(row, "beats_json"), 4000),
                    if status == "quiet" { "quiet" } else { "active" },
                    truncate_chars(&v_str(row, "last_mentioned_date"), 20),
                    row.get("mention_count").and_then(|v| v.as_i64()).unwrap_or(0).clamp(0, 999),
                    now_iso()],
            ).map_err(db_err)?;
        }
        for row in v_array(ch, "keepsakes").iter().take(500) {
            let title = truncate_chars(v_str(row, "title").trim(), 60);
            if title.is_empty() { continue; }
            tx.execute(
                "INSERT INTO keepsakes(character_id,heart_id,title,quote,kept_date,created_at) \
                 VALUES(?1,0,?2,?3,?4,?5)",
                params![new_id, title,
                    truncate_chars(&v_str(row, "quote"), 200),
                    truncate_chars(&v_str(row, "kept_date"), 20), now_iso()],
            ).map_err(db_err)?;
        }
        for row in v_array(ch, "shared_moments").iter().take(500) {
            let title = truncate_chars(v_str(row, "title").trim(), 60);
            if title.is_empty() { continue; }
            let status = v_str(row, "status");
            tx.execute(
                "INSERT INTO shared_moments(character_id,kind,title,status,invited_date,done_at,note,created_at) \
                 VALUES(?1,?2,?3,?4,?5,?6,?7,?8)",
                params![new_id,
                    truncate_chars(&v_str(row, "kind"), 40), title,
                    if ["invited", "done", "declined"].contains(&status.as_str()) { status } else { "done".to_string() },
                    truncate_chars(&v_str(row, "invited_date"), 20),
                    truncate_chars(&v_str(row, "done_at"), 40),
                    truncate_chars(&v_str(row, "note"), 200), now_iso()],
            ).map_err(db_err)?;
        }
        // 0.5.0 今日事实单恢复（旧备份无此项容错，坏行跳过）。
        for row in v_array(ch, "daily_facts").iter().take(400) {
            let fact_date = truncate_chars(v_str(row, "fact_date").trim(), 20);
            if fact_date.is_empty() { continue; }
            tx.execute(
                "INSERT OR IGNORE INTO daily_facts(character_id,fact_date,where_text,busy_text,mood_text,open_items_json,agreements_json,yesterday_summary,updated_at) \
                 VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9)",
                params![new_id, fact_date,
                    truncate_chars(&v_str(row, "where_text"), 120),
                    truncate_chars(&v_str(row, "busy_text"), 160),
                    truncate_chars(&v_str(row, "mood_text"), 120),
                    truncate_chars(&v_str(row, "open_items_json"), 1000),
                    truncate_chars(&v_str(row, "agreements_json"), 1000),
                    truncate_chars(&v_str(row, "yesterday_summary"), 160), now_iso()],
            ).map_err(db_err)?;
        }
        if let Some(ext) = ch.get("character_extension").filter(|v| v.is_object()) {
            let manifest_json = v_str(ext, "manifest_json");
            if !manifest_json.is_empty() && manifest_json.len() <= 20 * 1024 * 1024 {
                tx.execute(
                    "INSERT INTO character_extensions(character_id,package_id,source_sha256,manifest_json,created_at,signature_status,signature_author) \
                     VALUES(?1,?2,?3,?4,?5,?6,?7) \
                     ON CONFLICT(character_id) DO UPDATE SET \
                     package_id=excluded.package_id,source_sha256=excluded.source_sha256,\
                     manifest_json=excluded.manifest_json,\
                     signature_status=excluded.signature_status,\
                     signature_author=excluded.signature_author",
                    params![new_id,
                        truncate_chars(&v_str(ext, "package_id"), 200),
                        truncate_chars(&v_str(ext, "source_sha256"), 128),
                        manifest_json,
                        truncate_chars(&v_str(ext, "created_at"), 40),
                        match v_str(ext, "signature_status").as_str() {
                            "verified" | "mismatch" => v_str(ext, "signature_status"),
                            _ => "unsigned".to_string(),
                        },
                        truncate_chars(&v_str(ext, "signature_author"), 80)],
                ).map_err(db_err)?;
            }
        }
        if let Some(old_id) = ch.get("id").and_then(|v| v.as_i64()) {
            character_id_map.push((old_id, new_id));
        }
        imported_ids.push(new_id);
    }
    // 插件导入：replace 用备份的插件集替换本机全部；merge 按 id 覆盖/新增。
    // 按角色启用记录按旧→新角色 id 重映射，对不上号的计数跳过。
    if let Some(entries) = &plugin_entries {
        if mode == "replace" {
            // 备份里没有的旧插件：附件与连载进度一并清，不留孤儿。
            let keep: Vec<String> = entries.iter()
                .map(|(m, _, _, _)| m["id"].as_str().unwrap_or_default().to_string())
                .collect();
            let old_ids: Vec<String> = {
                let mut stmt = tx.prepare("SELECT id FROM plugins").map_err(db_err)?;
                let rows = stmt.query_map([], |r| r.get::<_, String>(0))
                    .map_err(db_err)?.filter_map(|r| r.ok()).collect();
                rows
            };
            for old_id in old_ids.iter().filter(|oid| !keep.contains(oid)) {
                let _ = tx.execute(
                    "DELETE FROM plugin_attachments WHERE plugin_id=?1", [old_id]);
                let _ = tx.execute(
                    "DELETE FROM serial_progress WHERE plugin_id=?1", [old_id]);
            }
            tx.execute("DELETE FROM plugin_character_enabled", []).map_err(db_err)?;
            tx.execute("DELETE FROM plugins", []).map_err(db_err)?;
        }
        for (manifest, enabled, character_enabled, attachments) in entries {
            crate::plugins::install_plugin(&tx, manifest, enabled)
                .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
            let plugin_id = manifest["id"].as_str().unwrap_or_default();
            if let Some(attachments) = attachments {
                crate::plugins::store_attachments(&tx, plugin_id, attachments)
                    .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
            }
            for (old_cid, en) in character_enabled {
                match character_id_map.iter().find(|(old, _)| old == old_cid) {
                    Some((_, new_cid)) => {
                        // 0.2.0：备份里范围外 TA 的启用行跳过计数，
                        // 不让一份备份因适用范围整份恢复失败。
                        if crate::plugins::set_plugin_enabled_for(
                            &tx, plugin_id, *new_cid, *en,
                        )
                        .is_err()
                        {
                            skipped.plugins += 1;
                        }
                    }
                    None => skipped.plugins += 1,
                }
            }
        }
    }
    // settings 导入：只认这几项，api_key 即使备份里有也忽略，绝不覆盖本机密钥。
    // 旧备份无 user_name/主身份三字段时不改本机现有值（容错）。
    if let Some(settings) = backup.get("settings") {
        // base/model 写到主配置（旧名 deepseek-chat 归一为 deepseek-flash），
        // 密钥不碰；user_name 存 settings。
        let base = settings.get("base_url").and_then(|x| x.as_str());
        let model = settings.get("model").and_then(|x| x.as_str());
        if base.is_some() || model.is_some() {
            update_primary_fields(&tx, base, model, None)?;
        }
        // TTS 非密钥项随备份恢复；tts_api_key 即使备份里混入也忽略，
        // 绝不覆盖本机语音密钥（同模型密钥口径）。
        for (field, max) in [("tts_base_url", 500usize), ("tts_app_id", 200),
            ("tts_model", 200), ("tts_voice", 200)] {
            if let Some(v) = settings.get(field).and_then(|x| x.as_str()) {
                let _ = set_setting(&tx, field, &truncate_chars(v.trim(), max));
            }
        }
        if let Some(v) = settings.get("tts_provider").and_then(|x| x.as_str()) {
            let _ = set_setting(&tx, "tts_provider", normalize_tts_provider(v));
        }
        if let Some(v) = settings.get("tts_frequency").and_then(|x| x.as_str()) {
            let _ = set_setting(&tx, "tts_frequency", normalize_tts_frequency(v));
        }
        if let Some(v) = settings.get("user_city").and_then(|x| x.as_str()) {
            set_setting(&tx, "user_city", &truncate_chars(v.trim(), 40))
                .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
        }
        if let Some(v) = settings.get("user_name").and_then(|x| x.as_str()) {
            set_setting(&tx, "user_name", v.trim())
                .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
        }
        // 主身份三字段随备份往返：带了才写（空串=未填原样恢复），
        // gender 归一、pronoun/intro 截断，与 settings 接口同口径。
        if let Some(v) = settings.get("user_gender").and_then(|x| x.as_str()) {
            set_setting(&tx, "user_gender", normalize_gender(v))
                .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
        }
        if let Some(v) = settings.get("user_pronoun").and_then(|x| x.as_str()) {
            set_setting(&tx, "user_pronoun", &truncate_chars(v.trim(), 20))
                .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
        }
        if let Some(v) = settings.get("user_intro").and_then(|x| x.as_str()) {
            set_setting(&tx, "user_intro", &truncate_chars(v.trim(), 300))
                .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
        }
        // 已删预设场景清单：只认现存 preset 幕 + 扩展包场景 id
        // （拆分前已删的不能因主应用无此场景而丢弃、复活）；怪值忽略。
        if let Some(arr) = settings
            .get("hidden_preset_scenes")
            .and_then(|v| v.as_array())
        {
            let ids: Vec<String> = arr
                .iter()
                .filter_map(|v| v.as_str())
                .filter(|sid| {
                    // 预设场景 id、扩展包场景完整 id，或旧清单的场景内 id（短 slug）。
                    find_scene(sid).map(|s| s.category == "preset").unwrap_or(false)
                        || (sid.starts_with("plugin:") && sid.len() <= 200)
                        || (!sid.is_empty()
                            && sid.len() <= 80
                            && sid.chars().all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-'))
                })
                .map(|s| s.to_string())
                .collect();
            // 与本机已删清单取并集：导入旧备份也不能让已删幕复活。
            let mut merged = hidden_preset_ids(&tx);
            for sid in ids { if !merged.contains(&sid) { merged.push(sid); } }
            set_hidden_preset_ids(&tx, &merged)?;
        }
    }
    // 剧场级备份状态机（中性化）：
    // - theater_level_state=not_installed（旧字段 adult_plugin_state 同义）：
    //   尊重没装，replace 移除本机剧场级插件并重置开关；
    //   merge 不卸载本机已装包，但不应用备份开关/词包。
    // - =installed 或旧备份带开关/词包：不自动安装任何包；
    //   备份 plugins 里带剧场级包则已按备份恢复，此时应用开关与词包；
    //   没带包时词包文本留 settings，用户手动装包时迁入。
    // - 单角色包无 settings：最终没装剧场级插件时导入角色开关重置。
    {
        let settings = backup.get("settings").filter(|v| v.is_object());
        let tl_state = settings.and_then(|s| {
            s.get("theater_level_state")
                .or_else(|| s.get("adult_plugin_state"))
                .and_then(|v| v.as_str())
        });
        let backup_prompt = settings
            .and_then(|s| s.get("prompt_pack"))
            .and_then(|v| v.as_str())
            .map(|v| v.trim().to_string());
        // 旧备份字段名只读兼容，落库一律新名。
        let backup_global = settings.and_then(|s| {
            opt_bool(s, "theater_level_global").or_else(|| opt_bool(s, "nsfw_global"))
        });
        if let Some(b) = settings.and_then(|s| opt_bool(s, "theater_choices_enabled")) {
            let _ = set_setting(&tx, "theater_choices_enabled", if b { "1" } else { "0" });
        }
        if let Some(b) = settings.and_then(|s| opt_bool(s, "streaming_enabled")) {
            let _ = set_setting(&tx, "streaming_enabled", if b { "1" } else { "0" });
        }
        if let Some(b) = settings.and_then(|s| opt_bool(s, "weather_enabled")) {
            let _ = set_setting(&tx, "weather_enabled", if b { "1" } else { "0" });
        }
        if let Some(b) = settings.and_then(|s| opt_bool(s, "quiet_hours_enabled")) {
            let _ = set_setting(&tx, "quiet_hours_enabled", if b { "1" } else { "0" });
        }
        for key in ["quiet_hours_start", "quiet_hours_end"] {
            if let Some(h) = settings.and_then(|s| opt_i64(s, key))
                .filter(|h| (0..=23).contains(h)) {
                let _ = set_setting(&tx, key, &h.to_string());
            }
        }
        // 安静时段分钟随备份往返；旧备份无此字段不改本机（默认 0 口径）。
        for key in ["quiet_hours_start_minute", "quiet_hours_end_minute"] {
            if let Some(m) = settings.and_then(|s| opt_i64(s, key))
                .filter(|m| (0..=59).contains(m)) {
                let _ = set_setting(&tx, key, &m.to_string());
            }
        }
        // 自写词包与总开关常驻：备份带了就恢复，不依赖插件包。
        if let Some(custom) = settings
            .and_then(|s| s.get("custom_prompt_pack"))
            .and_then(|v| v.as_str())
        {
            let _ = set_setting(&tx, "custom_prompt_pack",
                &truncate_chars(custom.trim(), 20000));
        }
        if let Some(b) = backup_global {
            if tl_state != Some("not_installed") || mode != "replace" {
                let _ = set_setting(&tx, "theater_level_global", if b { "1" } else { "0" });
            }
        }
        if tl_state == Some("not_installed") {
            if mode == "replace" {
                let l2_ids: Vec<String> = crate::plugins::list_plugins(&tx)
                    .0
                    .into_iter()
                    .filter(|pl| crate::plugins::manifest_has_theater_level(&pl.manifest))
                    .map(|pl| pl.id)
                    .collect();
                for pid in l2_ids {
                    crate::plugins::uninstall_plugin(&tx, &pid)
                        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
                }
            }
        } else if settings.is_some() {
            if crate::plugins::theater_level_installed(&tx) {
                if let Some(prompt) = &backup_prompt {
                    if !prompt.is_empty() {
                        crate::plugins::set_theater_level_prompt_pack(&tx, prompt)
                            .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
                    }
                }
                if let Some(b) = backup_global {
                    set_setting(&tx, "theater_level_global", if b { "1" } else { "0" })
                        .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
                }
            } else if let Some(prompt) = &backup_prompt {
                // 没带包：词包文本留待用户手动装剧场级包时迁入，不自动装包。
                if !prompt.is_empty() {
                    let _ = set_setting(&tx, "prompt_pack", prompt);
                }
            }
        }
        // 入口常驻后开关不再因没装插件包重置：导入角色的按角色开关
        // 与总开关按备份原样恢复，自写词包同理。
    }
    // 剧场身份导入：merge 同名同描述去重不计数，空名计数丢弃；
    // 条数上限在校验层把关。replace 是「替换现在的一切」（0.1.17）：
    // 先删光本机旧身份再按备份恢复，备份里没有的旧身份不残留，
    // 绑定角色按旧->新 id 重映射（对不上号的解绑为 0，不指向已删角色）。
    // 旧备份无 theater_personas 字段时 replace 同样删光（备份外即无）。
    if mode == "replace" {
        tx.execute("DELETE FROM theater_personas", []).map_err(db_err)?;
    }
    if let Some(personas) = backup.get("theater_personas").and_then(|v| v.as_array()) {
        for item in personas {
            let name = truncate_chars(v_str(item, "name").trim(), 40);
            if name.is_empty() {
                skipped.theater_personas += 1;
                continue;
            }
            let desc = truncate_chars(v_str(item, "description").trim(), 300);
            // 性别/代词随备份往返；旧备份无字段=未填空串。
            let gender = normalize_gender(&v_str(item, "gender")).to_string();
            let pronoun = truncate_chars(v_str(item, "pronoun").trim(), 20);
            let old_bound = item.get("bound_character_id").and_then(|v| v.as_i64()).unwrap_or(0);
            let bound = character_id_map.iter()
                .find(|(old, _)| *old == old_bound).map(|(_, new)| *new).unwrap_or(0);
            let exists: bool = tx.query_row(
                "SELECT 1 FROM theater_personas WHERE name=?1 AND description=?2",
                params![name, desc], |_| Ok(true)).unwrap_or(false);
            if !exists {
                tx.execute(
                    "INSERT INTO theater_personas(name,description,gender,pronoun,created_at,last_used_at,bound_character_id) VALUES(?1,?2,?3,?4,?5,?5,?6)",
                    params![name, desc, gender, pronoun, now_iso(), bound])
                    .map_err(db_err)?;
            } else if !gender.is_empty() || !pronoun.is_empty() {
                // merge 去重命中：本机性别/代词为空时用备份补上，不覆盖已有。
                let _ = tx.execute(
                    "UPDATE theater_personas SET \
                     gender=CASE WHEN COALESCE(gender,'')='' THEN ?1 ELSE gender END,\
                     pronoun=CASE WHEN COALESCE(pronoun,'')='' THEN ?2 ELSE pronoun END \
                     WHERE name=?3 AND description=?4",
                    params![gender, pronoun, name, desc]);
            }
        }
    }
    // 自建场景导入：merge 按 override_key/标题+设定去重，replace 整表替换；
    // override 的原幕同步进 hidden 清单，导入不复活已编辑掉的原场景。
    if let Some(scenes) = backup.get("theater_user_scenes").and_then(|v| v.as_array()) {
        if mode == "replace" {
            tx.execute("DELETE FROM theater_user_scenes", []).map_err(db_err)?;
        }
        for item in scenes {
            let title = truncate_chars(v_str(item, "title").trim(), 60);
            let prompt = truncate_chars(v_str(item, "scene_prompt").trim(), 4000);
            if title.is_empty() || prompt.is_empty() {
                continue;
            }
            let override_key = truncate_chars(v_str(item, "override_key").trim(), 200);
            let exists = load_user_scenes(&tx).iter().any(|sc| {
                (!override_key.is_empty() && sc.override_key == override_key)
                    || (override_key.is_empty() && sc.override_key.is_empty()
                        && sc.title == title && sc.scene_prompt == prompt)
            });
            if !exists {
                save_user_scene(
                    &tx, None, &override_key, &title,
                    &truncate_chars(v_str(item, "subtitle").trim(), 120),
                    &prompt, v_level(item),
                )?;
            } else if !override_key.is_empty() {
                let mut hidden = hidden_preset_ids(&tx);
                if !hidden.iter().any(|h| h == &override_key) {
                    hidden.push(override_key.clone());
                    set_hidden_preset_ids(&tx, &hidden)?;
                }
            }
        }
    }
    // model_profiles 导入（0.3.2 修密钥被覆盖）：备份不含密钥、
    // 混入的密钥字段绝不读。密钥保留匹配放宽：同服务商（地址
    // 归一等价，/v1 有无都算同一家）+同模型即搬本机密钥，不看
    // 配置名——引导新建「DeepSeek」+带 /v1、旧备份「默认配置」
    // +无 /v1 也能对上。合并导入保留本机已有密钥的配置不删；
    // 覆盖导入整表替换但密钥按上面规则搬。主备标记做不变量修复。
    let mut imported_model_profiles = 0usize;
    if let Some(profiles) = backup.get("model_profiles").and_then(|v| v.as_array()) {
        if !profiles.is_empty() {
            let local_profiles = load_model_profiles(&tx);
            // 合并模式：本机已有密钥的配置整条保留（不删），
            // 备份配置只补充进来；覆盖模式才删旧配置。
            let keep_local_ids: Vec<i64> = if mode == "merge" {
                local_profiles.iter()
                    .filter(|p| !p.api_key.trim().is_empty())
                    .map(|p| p.id).collect()
            } else { Vec::new() };
            let old_profile_ids: Vec<i64> = local_profiles.iter()
                .map(|p| p.id)
                .filter(|id| !keep_local_ids.contains(id)).collect();
            let mut local_keys: Vec<(String, String, String, String)> = local_profiles
                .into_iter()
                .filter(|p| !p.api_key.trim().is_empty())
                .map(|p| (p.name, p.base_url, p.model, p.api_key))
                .collect();
            // 先插入新配置、最后才删旧配置（同事务，失败整份回滚）。
            for item in profiles {
                let name = {
                    let n = v_str(item, "name");
                    if n.trim().is_empty() {
                        "未命名配置".to_string()
                    } else {
                        n.trim().to_string()
                    }
                };
                let base_raw = v_str(item, "base_url");
                let base_url = if base_raw.trim().starts_with("http://")
                    || base_raw.trim().starts_with("https://")
                {
                    normalize_base_url(&base_raw)
                } else {
                    crate::db::DEFAULT_BASE_URL.to_string()
                };
                let created = {
                    let t = v_str(item, "created_at");
                    if t.trim().is_empty() { now_iso() } else { t }
                };
                let updated = {
                    let t = v_str(item, "updated_at");
                    if t.trim().is_empty() { created.clone() } else { t }
                };
                let model = normalize_model(&v_str(item, "model"));
                // 同服务商+同模型搬密钥（不看名字）；对不上时，
                // 若备份这条是主用且本机主用有密钥且同服务商，
                // 也搬——同机刚填完密钥紧接着导备份不能丢。
                let preserved_key = local_keys
                    .iter()
                    .position(|(_, b, m, _)| {
                        same_provider(b, &base_url) && *m == model
                    })
                    .map(|idx| local_keys[idx].3.clone())
                    .unwrap_or_default();
                tx.execute(
                    "INSERT INTO model_profiles(name,base_url,api_key,model,is_primary,is_fallback,is_background,thinking_mode,temperature,created_at,updated_at) \
                     VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11)",
                    params![
                        name,
                        base_url,
                        preserved_key,
                        model,
                        opt_bool(item, "is_primary").unwrap_or(false) as i64,
                        opt_bool(item, "is_fallback").unwrap_or(false) as i64,
                        opt_bool(item, "is_background").unwrap_or(false) as i64,
                        normalize_thinking_mode(&v_str(item, "thinking_mode")),
                        normalize_temperature(item.get("temperature").and_then(|v| v.as_f64())),
                        created,
                        updated
                    ],
                )
                .map_err(db_err)?;
                imported_model_profiles += 1;
            }
            for old_id in &old_profile_ids {
                tx.execute(
                    "DELETE FROM model_profiles WHERE CAST(id AS INTEGER)=?1",
                    [old_id],
                )
                .map_err(db_err)?;
            }
            crate::db::migrate_model_profiles(&tx)
                .map_err(|e| err(StatusCode::INTERNAL_SERVER_ERROR, "db_error", &e))?;
        }
    }
    // 提交前可见校验：新角色在事务内必须能被列表读出来；不可见就整份
    // 回滚（replace 的旧角色还没删，原有数据完好）。
    let visible_in_tx = imported_ids
        .iter()
        .filter(|id| matches!(load_character(&tx, **id), Ok(Some(_))))
        .count();
    if visible_in_tx != imported_ids.len() {
        app_log(
            db_path,
            "ERROR",
            "backup.import",
            &format!(
                "mode={mode} 导入后有角色不可见（{visible_in_tx}/{}），已回滚",
                imported_ids.len()
            ),
        );
        return Err(err(
            StatusCode::INTERNAL_SERVER_ERROR,
            "import_invisible",
            "导入校验没通过，已取消导入，原有数据未改动。请导出运行日志发给开发者。",
        ));
    }
    // replace 最后才删旧角色（新数据已导入并校验可见）。
    for old_id in &old_character_ids {
        let _ = tx.execute(
            "DELETE FROM serial_progress WHERE character_id=?1", [old_id]);
        let _ = tx.execute("DELETE FROM random_event_triggers WHERE character_id=?1", [old_id]);
        tx.execute("DELETE FROM characters WHERE CAST(id AS INTEGER)=?1", [old_id])
            .map_err(db_err)?;
    }
    // 头像文件在 commit 前落盘：写失败的那张在事务内清回
    // avatar_path 并计 skipped，其余照常提交；commit 本身失败则
    // 把已写文件全部撤掉（挪开的原文件挪回），原有数据完好。
    let mut written_avatars: Vec<WrittenAvatar> = Vec::new();
    for pending in pending_avatars {
        match write_avatar_file(&pending) {
            Ok(written) => written_avatars.push(written),
            Err(e) => {
                skipped.avatar_images += 1;
                app_log(
                    db_path,
                    "ERROR",
                    "backup.import",
                    &format!(
                        "角色 id={} 头像写入失败（{e}），已跳过头像，其余数据照常导入",
                        pending.character_id
                    ),
                );
                if let Err(db_e) = tx.execute(
                    "UPDATE characters SET avatar_path='' WHERE id=?1",
                    [pending.character_id],
                ) {
                    rollback_written_avatars(written_avatars);
                    return Err(db_err(db_e));
                }
            }
        }
    }
    match tx.commit() {
        Ok(()) => {
            // 提交成功：挪开的旧同名文件这才删。
            for written in written_avatars {
                if let Some(backup) = written.preserved {
                    let _ = std::fs::remove_file(backup);
                }
            }
        }
        Err(e) => {
            rollback_written_avatars(written_avatars);
            return Err(err(
                StatusCode::INTERNAL_SERVER_ERROR,
                "db_error",
                &e.to_string(),
            ));
        }
    }
    // 提交后复查可见性并记日志。
    let visible = imported_ids
        .iter()
        .filter(|id| matches!(load_character(conn, **id), Ok(Some(_))))
        .count();
    app_log(
        db_path,
        "INFO",
        "backup.import",
        &format!(
            "mode={mode} 导入 {} 位 ids={imported_ids:?} 列表可见 {visible} 位，丢弃无效条目 {} 条",
            imported_ids.len(),
            skipped.total()
        ),
    );
    if visible != imported_ids.len() {
        app_log(db_path, "ERROR", "backup.import", "导入后有角色在列表中不可见");
        return Err(err(
            StatusCode::INTERNAL_SERVER_ERROR,
            "import_invisible",
            "备份已写入，但有角色没能显示出来，请导出运行日志发给开发者。",
        ));
    }
    Ok((imported_ids, imported_model_profiles, skipped))
}

/// 分角色导出：单角色全数据包（资料/三维/偏好/记忆/消息/世界书/日记/
/// 剧场场次/正则/状态字段）。不含 settings/model_profiles，绝不含密钥。
async fn export_character(
    State(state): State<Arc<AppState>>,
    AxumPath(id): AxumPath<i64>,
) -> ApiResult {
    let conn = state.conn()?;
    let (character, export_skipped) = export_character_json(&conn, &state.db_path, id)
        .map_err(|e| {
            app_log(&state.db_path, "ERROR", "backup.export", &format!("角色 id={id} 单独导出失败"));
            e
        })?
        .ok_or_else(|| not_found("角色不存在。"))?;
    Ok(ok_json(json!({
        "app": "tazai",
        "character_export_version": 1,
        "export_scope": "character",
        "exported_at": now_iso(),
        "export_complete": export_skipped == 0,
        "export_skipped": export_skipped,
        "character": character,
    })))
}

/// 分角色导入：body 为 {package: <单角色导出包>}，也可直接传包本体，
/// 或 {character: {...}}；全量备份包里只有一个角色时也可导入。
/// 始终作为新角色追加（新 id，剧场 session_id 重映射），不覆盖现有角色；
/// 包里即使混入 settings/model_profiles/api_key 也一律忽略，密钥不入。
async fn import_character_package(
    State(state): State<Arc<AppState>>,
    Json(body): Json<Value>,
) -> ApiResult {
    let package = body
        .get("package")
        .cloned()
        .or_else(|| body.get("backup").cloned())
        .unwrap_or_else(|| body.clone());
    if let Some(app) = package.get("app").and_then(|a| a.as_str()) {
        if app != "tazai" {
            app_log(&state.db_path, "WARN", "character_package.import", "角色包来源不符，已拒绝");
            return Err(bad_request("这不是《朝守暮候》的角色包，没法导入。"));
        }
    }
    if let Some(v) = package.get("character_export_version").and_then(|v| v.as_i64()) {
        if v != 1 {
            app_log(&state.db_path, "WARN", "character_package.import", "角色包版本不支持，已拒绝");
            return Err(bad_request("角色包版本不支持，请用当前版本重新导出。"));
        }
    }
    // 单角色入口不收全量备份文件（0.1.17）。
    if let Err(resp) = check_backup_scope(&package, "character") {
        app_log(&state.db_path, "WARN", "character_package.import", "全量备份文件误入单角色入口，已拒绝");
        return Err(resp);
    }
    let character = if let Some(ch) = package.get("character").filter(|c| c.is_object()) {
        ch.clone()
    } else if let Some(chars) = package.get("characters").and_then(|c| c.as_array()) {
        if chars.len() != 1 {
            return Err(bad_request(
                "这个包里不止一个角色，请用全量备份导入。",
            ));
        }
        chars[0].clone()
    } else if package.get("name").is_some()
        || package.get("description").is_some()
        || package.get("summary").is_some()
    {
        package.clone()
    } else {
        app_log(&state.db_path, "WARN", "character_package.import", "角色包里没有角色数据，已拒绝");
        return Err(bad_request("角色包里没有角色数据，文件可能损坏。"));
    };
    // 空名不拒绝：导入核心会用「未命名角色」兜底并记日志。
    // 只把角色数据喂给导入核心：settings/model_profiles/密钥字段不进包、不读。
    let backup = json!({
        "app": "tazai",
        "backup_version": 1,
        "characters": [character],
    });
    let mut conn = state.conn()?;
    let (imported_ids, _, skipped) =
        import_backup_value(&mut conn, &backup, "merge", &state.db_path)?;
    let new_id = imported_ids
        .first()
        .copied()
        .ok_or_else(|| bad_request("角色包里没有可导入的角色。"))?;
    let c = load_character(&conn, new_id)?.ok_or_else(|| {
        app_log(
            &state.db_path,
            "ERROR",
            "character_package.import",
            &format!("角色包导入后角色 id={new_id} 不可见"),
        );
        not_found("角色不存在。")
    })?;
    let mut detail = character_detail(&c);
    detail["imported_character_id"] = json!(new_id);
    detail["skipped"] = json!(skipped.total());
    detail["skipped_detail"] = skipped.to_json();
    Ok((StatusCode::CREATED, Json(detail)).into_response())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn backup_validation_rejects_corrupt_shapes() {
        let valid = json!({"app":"tazai","backup_version":1,
            "characters":[{"name":"","messages":[{"kind":"daily","role":"user","content":"在吗","level":"L0"}]}]});
        assert!(validate_backup_value(&valid, "merge").is_ok());
        assert!(validate_backup_value(&valid, "replace").is_ok());
        // replace 空角色：拒绝，免得清空现有数据
        let empty = json!({"app":"tazai","backup_version":1,"characters":[]});
        assert!(validate_backup_value(&empty, "replace").is_err());
        assert!(validate_backup_value(&empty, "merge").is_err());
        // 角色非对象 / 子集合类型不对 / 条目非对象
        for bad in [
            json!({"app":"tazai","backup_version":1,"characters":[123]}),
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲","messages":"oops"}]}),
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲","memories":[42]}]}),
            json!({"app":"tazai","backup_version":1,"characters":[{"name":{"x":1}}]}),
            // level 写错不能默认降回 L0
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲","world_entries":[{"content":"设定","level":"L9"}]}]}),
            // kind 写错不能把剧场消息默认成日常
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲","messages":[{"kind":"theatre","content":"开场"}]}]}),
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲"}],"settings":"oops"}),
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲"}],"model_profiles":{}}),
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲","relationship_detail":[]}]}),
            // A 批补齐的校验清单：纪念日/关系事件/多开场白/情绪/身份/
            // 已删预设场景/世界书深触发/摘要游标，类型坏了整份拒绝。
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲","anniversaries":"oops"}]}),
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲","anniversaries":[{"title":"纪念日","month":{"x":1},"day":1}]}]}),
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲","relationship_events":[42]}]}),
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲","alternate_greetings":"oops"}]}),
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲","alternate_greetings":[123]}]}),
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲","emotion":[]}]}),
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲","emotion":{"value":"abc"}}]}),
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲"}],"theater_personas":{}}),
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲"}],"theater_personas":[42]}),
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲"}],"settings":{"hidden_preset_scenes":"oops"}}),
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲"}],"settings":{"hidden_preset_scenes":[1]}}),
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲","world_entries":[{"content":"设定","secondary_keywords":{"x":1}}]}]}),
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲","world_entries":[{"content":"设定","probability":"abc"}]}]}),
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲","world_entries":[{"content":"设定","is_constant":{"x":1}}]}]}),
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲","theater_sessions":[{"title":"幕","summary_upto_id":"abc"}]}]}),
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲","relationship_detail":{"last_extract_msg_id":"abc"}}]}),
        ] {
            assert!(validate_backup_value(&bad, "replace").is_err(), "{bad}");
        }
        // 条数上限：超限整份拒绝，不静默截断。
        let many_characters = json!({"app":"tazai","backup_version":1,
            "characters": (0..=MAX_BACKUP_CHARACTERS).map(|i| json!({"name": format!("角色{i}")})).collect::<Vec<_>>()});
        assert!(validate_backup_value(&many_characters, "merge").is_err());
        let many_personas = json!({"app":"tazai","backup_version":1,
            "characters":[{"name":"甲"}],
            "theater_personas": (0..=MAX_THEATER_PERSONAS).map(|i| json!({"name": format!("身份{i}")})).collect::<Vec<_>>()});
        assert!(validate_backup_value(&many_personas, "merge").is_err());
        // 只导模型配置的 merge（空角色）仍合法
        let profiles_only = json!({"app":"tazai","backup_version":1,"characters":[],
            "model_profiles":[{"name":"配置","base_url":"https://example.com","model":"m"}]});
        assert!(validate_backup_value(&profiles_only, "merge").is_ok());
    }

    #[test]
    fn backup_export_tolerates_strict_column_types() {
        let dir = std::env::temp_dir().join(format!("tazai-api-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let db = dir.join("tazai.db");
        crate::db::init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        conn.execute(
            "INSERT INTO characters(name,created_at) VALUES('阿渔','2026-12-28T00:00:00Z')",
            [],
        )
        .unwrap();
        let cid = conn.last_insert_rowid();
        // 各子表以 BLOB/怪类型存文本，严格 String 读取会整行失败
        conn.execute_batch(&format!(
            "INSERT INTO memories(character_id,content,importance,strength,level,last_touched,created_at) \
             VALUES({cid},CAST('他喜欢茶' AS BLOB),'0.6','0.8','L0','2026-12-28T00:00:00Z','2026-12-28T00:00:00Z');
             INSERT INTO messages(character_id,kind,msg_type,role,content,level,created_at) \
             VALUES({cid},'daily','chat','user',CAST('在吗' AS BLOB),'L0','2026-12-28T00:00:00Z');
             INSERT INTO world_entries(character_id,keywords,content,level,enabled) \
             VALUES({cid},CAST('码头' AS BLOB),CAST('码头清晨最热闹。' AS BLOB),'L0','1');
             INSERT INTO diaries(character_id,content,level,created_at) \
             VALUES({cid},CAST('今天很开心' AS BLOB),'L0','2026-12-28T00:00:00Z');
             INSERT INTO theater_sessions(character_id,title,scene_prompt,level,status,created_at) \
             VALUES({cid},CAST('雨天咖啡馆' AS BLOB),'场景','L0','ended','2026-12-28T00:00:00Z');
             INSERT INTO regex_rules(character_id,name,find_regex,replace_string,placement,enabled,level) \
             VALUES({cid},CAST('规则' AS BLOB),'a','b','2','1','L0');
             INSERT INTO status_fields(character_id,label,value,enabled,level,sort_order,created_at,updated_at) \
             VALUES({cid},CAST('心情' AS BLOB),'好','1','L0','0','2026-12-28T00:00:00Z','2026-12-28T00:00:00Z');
             UPDATE model_profiles SET name=CAST('主配置' AS BLOB);"
        ))
        .unwrap();
        let (exported, export_skipped) =
            export_character_json(&conn, &db, cid).unwrap().unwrap();
        assert_eq!(export_skipped, 0);
        assert_eq!(exported["memories"][0]["content"], "他喜欢茶");
        assert_eq!(exported["messages"][0]["content"], "在吗");
        assert_eq!(exported["world_entries"][0]["keywords"], "码头");
        assert_eq!(exported["world_entries"][0]["enabled"], true);
        assert_eq!(exported["diaries"][0]["content"], "今天很开心");
        assert_eq!(exported["theater_sessions"][0]["title"], "雨天咖啡馆");
        assert_eq!(exported["regex_rules"][0]["name"], "规则");
        assert_eq!(exported["status_fields"][0]["label"], "心情");
        assert_eq!(load_model_profiles(&conn)[0].name, "主配置");
        assert_eq!(load_status_fields(&conn, cid)[0].label, "心情");
        assert_eq!(load_regex_rules(&conn, cid)[0].name, "规则");
    }

    #[test]
    fn messages_pagination_before_id() {
        let dir = std::env::temp_dir()
            .join(format!("tazai-api-page-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let db = dir.join("tazai.db");
        crate::db::init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        conn.execute(
            "INSERT INTO characters(name,created_at) VALUES('阿渔','2026-12-28T00:00:00Z')",
            [],
        )
        .unwrap();
        let cid = conn.last_insert_rowid();
        for i in 1..=10 {
            conn.execute(
                "INSERT INTO messages(character_id,kind,msg_type,role,content,level,created_at) \
                 VALUES(?1,'daily','chat','user',?2,'L0','2026-12-28T00:00:00Z')",
                params![cid, format!("第{i}条")],
            )
            .unwrap();
        }
        // 第一窗：最近 4 条，最新在后
        let page1 = fetch_messages(&conn, cid, Some("daily"), None, 4, None).unwrap();
        let contents: Vec<&str> = page1
            .iter()
            .map(|m| m["content"].as_str().unwrap())
            .collect();
        assert_eq!(contents, vec!["第7条", "第8条", "第9条", "第10条"]);
        // 第二窗：以第一窗最旧 id 为游标往前取，不重不漏
        let cursor = page1[0]["id"].as_i64().unwrap();
        let page2 =
            fetch_messages(&conn, cid, Some("daily"), None, 4, Some(cursor)).unwrap();
        let contents2: Vec<&str> = page2
            .iter()
            .map(|m| m["content"].as_str().unwrap())
            .collect();
        assert_eq!(contents2, vec!["第3条", "第4条", "第5条", "第6条"]);
        let cursor2 = page2[0]["id"].as_i64().unwrap();
        let page3 =
            fetch_messages(&conn, cid, Some("daily"), None, 4, Some(cursor2)).unwrap();
        assert_eq!(page3.len(), 2);
        let cursor3 = page3[0]["id"].as_i64().unwrap();
        let page4 =
            fetch_messages(&conn, cid, Some("daily"), None, 4, Some(cursor3)).unwrap();
        assert!(page4.is_empty());
    }

    #[test]
    fn hidden_presets_filter_only_preset_category() {
        let hidden = vec![
            "rainy_cafe".to_string(),
            "date_cooking".to_string(),
            "our_secret_base".to_string(),
        ];
        let visible = visible_theater_scenes(&hidden);
        // 预设场景被删；约会与解锁幕即使误入清单也不受影响
        assert!(!visible.iter().any(|s| s.id == "rainy_cafe"));
        assert!(visible.iter().any(|s| s.id == "date_cooking"));
        assert!(visible.iter().any(|s| s.id == "our_secret_base"));
        assert_eq!(visible.len(), theater_scenes().len() - 1);
        // 空清单 = 全部可见
        assert_eq!(visible_theater_scenes(&[]).len(), theater_scenes().len());
    }

    #[test]
    fn user_scenes_crud_override_and_backup_roundtrip() {
        let dir = std::env::temp_dir().join(format!("tazai-user-scenes-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let db = dir.join("tazai.db");
        crate::db::init_db(&db).unwrap();
        let mut conn = open_conn(&db).unwrap();
        let id = save_user_scene(&conn, None, "", "天台晚风", "一起看晚霞", "在天台吹晚风。", Level::L0).unwrap();
        assert!(id > 0);
        assert_eq!(load_user_scenes(&conn).len(), 1);
        // 编辑预设场景：存用户版本并隐藏原预设；再编辑更新同一行
        let oid = save_user_scene(&conn, None, "rainy_cafe", "雨天书店", "躲雨看书", "在书店躲雨。", Level::L1).unwrap();
        assert!(hidden_preset_ids(&conn).iter().any(|h| h == "rainy_cafe"));
        let oid2 = save_user_scene(&conn, None, "rainy_cafe", "雨天书店二", "躲雨看书", "在书店躲雨。", Level::L1).unwrap();
        assert_eq!(oid, oid2);
        assert_eq!(load_user_scenes(&conn).len(), 2);
        // 备份往返 merge 去重
        let exported = export_user_scenes(&conn);
        assert_eq!(exported.len(), 2);
        let backup = json!({"app":"tazai","backup_version":1,
            "characters":[{"name":"甲"}], "theater_user_scenes": exported});
        import_backup_value(&mut conn, &backup, "merge", &db).unwrap();
        assert_eq!(load_user_scenes(&conn).len(), 2);
        // 删除自建场景；删编辑版后原预设仍隐藏（不可恢复）
        assert!(delete_user_scene(&conn, id).unwrap());
        assert!(delete_user_scene(&conn, oid).unwrap());
        assert!(load_user_scenes(&conn).is_empty());
        assert!(hidden_preset_ids(&conn).iter().any(|h| h == "rainy_cafe"));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn background_model_attempts_fallback_to_chat() {
        let dir = std::env::temp_dir().join(format!("tazai-bg-model-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let db = dir.join("tazai.db");
        crate::db::init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        conn.execute("DELETE FROM model_profiles", []).unwrap();
        conn.execute("INSERT INTO model_profiles(name,base_url,api_key,model,is_primary,is_fallback,is_background,created_at,updated_at) VALUES('聊天','https://a.example','k1','m1',1,0,0,'t','t')", []).unwrap();
        // 未设后台：后台任务回退聊天模型
        let attempts = background_attempt_profiles(&conn);
        assert_eq!(attempts.len(), 1);
        assert_eq!(attempts[0].name, "聊天");
        conn.execute("INSERT INTO model_profiles(name,base_url,api_key,model,is_primary,is_fallback,is_background,created_at,updated_at) VALUES('后台','https://b.example','k2','m2',0,0,1,'t','t')", []).unwrap();
        // 设了后台：后台优先、聊天兜底；聊天任务不受影响
        let attempts = background_attempt_profiles(&conn);
        assert_eq!(attempts.iter().map(|p| p.name.as_str()).collect::<Vec<_>>(), vec!["后台", "聊天"]);
        assert_eq!(model_attempt_profiles(&conn)[0].name, "聊天");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn prompt_cache_stable_prefix_before_dynamic() {
        let dir = std::env::temp_dir().join(format!("tazai-cache-order-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let db = dir.join("tazai.db");
        crate::db::init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        conn.execute("INSERT INTO characters(name,description,card_system_prompt,use_card_system_prompt,created_at) VALUES('阿渔','性格开朗','卡指令固定文本',1,'t')", []).unwrap();
        let cid = conn.last_insert_rowid();
        let c = load_character(&conn, cid).unwrap().unwrap();
        let system = base_system(&c, Some("2026-12-29T20:00:00+08:00"), "小明", &UserIdentity::default(), true);
        let card_at = system.find("卡指令固定文本").unwrap();
        let time_at = system.find("2026").unwrap_or(usize::MAX);
        assert!(card_at < time_at, "固定卡指令应在动态时间之前: {system}");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn theater_batch_persona_status_summary_and_deep_world() {
        let dir = std::env::temp_dir().join(format!("tazai-theater-batch-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let db = dir.join("tazai.db");
        crate::db::init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        conn.execute(
            "INSERT INTO characters(name,description,created_at) VALUES('阿渔','性格开朗','2026-12-29T00:00:00Z')",
            [],
        ).unwrap();
        let cid = conn.last_insert_rowid();
        let c = load_character(&conn, cid).unwrap().unwrap();
        // 默认状态栏：无字段时种五字段，重复调用不重复种
        ensure_default_status_fields(&conn, &c, Level::L0, "市集");
        let fields = load_status_fields(&conn, cid);
        assert_eq!(fields.len(), 5);
        assert!(fields.iter().any(|f| f.label == "心情" && f.value.contains("明亮")));
        ensure_default_status_fields(&conn, &c, Level::L0, "市集");
        assert_eq!(load_status_fields(&conn, cid).len(), 5);
        // 身份保存与复用
        let p1 = resolve_persona(&conn, &json!({"persona_name":"陈主管","persona_desc":"部门主管","persona_gender":"女性"}));
        assert_eq!((p1.name.as_str(), p1.intro.as_str()), ("陈主管", "部门主管"));
        assert_eq!((p1.gender.as_str(), p1.pronoun.as_str()), ("女", "她"));
        let _ = resolve_persona(&conn, &json!({"persona_name":"陈主管","persona_desc":"部门主管"}));
        assert_eq!(list_personas(&conn).len(), 1);
        assert_eq!(list_personas(&conn)[0]["gender"], "女");
        assert_eq!(resolve_persona(&conn, &json!({})), UserIdentity::default());
        // 世界书深触发：常驻恒带、次级需双命中、概率 0 永不带
        conn.execute_batch(&format!(
            "INSERT INTO world_entries(character_id,keywords,content,level,enabled,is_constant,probability,depth) VALUES({cid},'','常驻设定','L0',1,1,100,4);
             INSERT INTO world_entries(character_id,keywords,content,level,enabled,secondary_keywords,probability,depth) VALUES({cid},'雨夜','双命中设定','L0',1,'打雷',100,4);
             INSERT INTO world_entries(character_id,keywords,content,level,enabled,probability,depth) VALUES({cid},'雨夜','零概率设定','L0',1,0,4);"
        )).unwrap();
        let ctx = collect_context(&conn, cid, "雨夜", "雨夜", &|_| true, "我", "阿渔").unwrap();
        assert!(ctx.world_hits.join(" ").contains("常驻设定"));
        assert!(!ctx.world_hits.join(" ").contains("双命中设定"));
        assert!(!ctx.world_hits.join(" ").contains("零概率设定"));
        let ctx2 = collect_context(&conn, cid, "雨夜打雷", "雨夜打雷", &|_| true, "我", "阿渔").unwrap();
        assert!(ctx2.world_hits.join(" ").contains("双命中设定"));
        // 长篇摘要：超过 24 条后早期剧情被压成摘要
        conn.execute(
            "INSERT INTO theater_sessions(character_id,title,level,status,created_at) VALUES(?1,'市集','L0','active','2026-12-29T00:00:00Z')",
            [cid],
        ).unwrap();
        let sid = conn.last_insert_rowid();
        for i in 1..=30 {
            conn.execute(
                "INSERT INTO messages(character_id,kind,session_id,role,content,level,created_at) VALUES(?1,'theater',?2,'assistant',?3,'L0','2026-12-29T00:00:00Z')",
                params![cid, sid, format!("第{i}句台词")],
            ).unwrap();
        }
        let (summary, upto) = refresh_theater_summary(&conn, cid, sid);
        assert!(summary.contains("阿渔：第1句台词"), "{summary}");
        assert!(!summary.contains("她："), "{summary}");
        assert!(upto > 0);
    }
    #[test]
    fn weather_context_text_is_background_only() {
        let text = weather_context_text(&["你所在的泉州今天晴，约18°C。".to_string()]);
        // 真实数据行保留
        assert!(text.contains("泉州") && text.contains("18°C"), "{text}");
        // 不再命令播报城市+温度、不给照抄例句
        assert!(!text.contains("自然带上具体城市和温度"), "{text}");
        assert!(!text.contains("不要只笼统说冷或热"), "{text}");
        // 背景感知：心里有数、聊到出门/穿衣/冷暖才带、主动问才报数字
        assert!(text.contains("心里有数"), "{text}");
        assert!(text.contains("出门") && text.contains("穿衣") && text.contains("冷暖"), "{text}");
        assert!(text.contains("主动问") && text.contains("才") && text.contains("数字"), "{text}");
        assert!(weather_context_text(&[]).is_empty());
    }

    #[test]
    fn weather_forecast_429_is_rate_limited_not_missing_data() {
        // 脱敏样本：open-meteo 限流返回（0.4.1 实测预报接口 HTTP 429）。
        let body = json!({"error": true,
            "reason": "Daily API request limit exceeded. Please try again tomorrow."});
        let e = parse_forecast_response(429, &body).unwrap_err();
        assert_eq!(e.category, "rate_limited");
        assert!(e.message.contains("限流"), "{}", e.message);
        assert!(!e.message.contains("缺少"), "{}", e.message);
    }

    #[test]
    fn weather_forecast_status_and_shape_classified() {
        // 接口异常：非 2xx / 200 带 error / 缺 current 都归 api_error。
        let e = parse_forecast_response(500, &json!({"error": true, "reason": "x"}))
            .unwrap_err();
        assert_eq!(e.category, "api_error");
        let e = parse_forecast_response(200, &json!({"error": true})).unwrap_err();
        assert_eq!(e.category, "api_error");
        let e = parse_forecast_response(200, &json!({"latitude": 30.0})).unwrap_err();
        assert_eq!(e.category, "api_error");
        // 正常样本照常出人话。
        let ok = parse_forecast_response(200, &json!({
            "current": {"temperature_2m": 18.4, "weather_code": 0}})).unwrap();
        assert_eq!(ok, "晴，约 18°C");
    }

    #[test]
    fn weather_geocode_not_found_vs_rate_limited() {
        // 查不到城市：200 无 results → Ok(None)，调用方继续试变体，
        // 全试完才报 city_not_found。
        assert!(parse_geocode_response(200, &json!({"generationtime_ms": 0.1}))
            .unwrap().is_none());
        assert!(parse_geocode_response(200, &json!({"results": []}))
            .unwrap().is_none());
        // 限流立即 Err，调用方停试变体。
        let e = parse_geocode_response(429, &json!({"error": true})).unwrap_err();
        assert_eq!(e.category, "rate_limited");
        // 正常样本挑得中。
        let picked = parse_geocode_response(200, &json!({"results": [
            {"name": "杭州", "latitude": 30.29, "longitude": 120.16,
             "country_code": "CN", "feature_code": "PPLA", "population": 1000000}
        ]})).unwrap().unwrap();
        assert_eq!(picked["name"], "杭州");
    }

    #[test]
    fn weather_failure_backoff_windows() {
        assert!(weather_backoff_active("rate_limited", 60.0));
        assert!(!weather_backoff_active("rate_limited", 181.0));
        assert!(weather_backoff_active("city_not_found", 600.0));
        assert!(!weather_backoff_active("city_not_found", 1441.0));
        assert!(weather_backoff_active("network", 10.0));
        assert!(!weather_backoff_active("network", 31.0));
        assert!(weather_backoff_active("api_error", 30.0));
        assert!(!weather_backoff_active("api_error", 61.0));
    }

    #[test]
    fn weather_met_compact_sample_parses() {
        // 脱敏样本：MET Norway compact 形状（坐标/时间均为示例）。
        let body = json!({"properties": {"timeseries": [{
            "time": "2027-01-02T04:00:00Z",
            "data": {
                "instant": {"details": {"air_temperature": 9.6}},
                "next_1_hours": {"summary": {"symbol_code": "partlycloudy_day"}}
            }}]}});
        assert_eq!(parse_met_response(200, &body).unwrap(), "多云，约 10°C");
        // next_6_hours 兜底 + 夜间后缀。
        let body6 = json!({"properties": {"timeseries": [{
            "data": {
                "instant": {"details": {"air_temperature": -2.4}},
                "next_6_hours": {"summary": {"symbol_code": "lightsnow_night"}}
            }}]}});
        assert_eq!(parse_met_response(200, &body6).unwrap(), "小雪，约 -2°C");
        // 备源异常也分类，不误报。
        assert_eq!(parse_met_response(403, &json!({})).unwrap_err().category,
            "api_error");
        assert_eq!(parse_met_response(200, &json!({})).unwrap_err().category,
            "api_error");
    }

    #[test]
    fn weather_primary_429_falls_back_to_met() {
        // 主源 429 → 切备源；查不到城市/网络问题不切。
        let e = parse_forecast_response(429, &json!({"error": true})).unwrap_err();
        assert!(should_fallback_to_met(e.category));
        assert!(should_fallback_to_met("api_error"));
        assert!(!should_fallback_to_met("city_not_found"));
        assert!(!should_fallback_to_met("network"));
        // MET 坐标截断 4 位小数。
        assert_eq!(truncate_coord(30.29365), 30.2936);
        assert_eq!(truncate_coord(120.16199), 120.1619);
        assert_eq!(truncate_coord(-0.123456), -0.1234);
    }

    #[test]
    fn greeting_preview_masks_locked_openings() {
        // 去开关：剧场级开场不再遮蔽，选了即可开演，预览明文。
        let open = greeting_preview_value(1, "她描述了性交的过程，呻吟出声。", "我", "阿渔", false, false, false);
        assert_eq!(open["locked"], false);
        assert!(open["preview"].as_str().unwrap().contains("性交"));
        assert_eq!(open["index"], 1);
        // 日常开场不锁，状态段不进预览
        let daily = greeting_preview_value(0, "【状态】心情：开心
【现场】她在码头等你。", "我", "阿渔", false, false, true);
        assert_eq!(daily["locked"], false);
        assert!(daily["preview"].as_str().unwrap().contains("码头"));
        assert!(!daily["preview"].as_str().unwrap().contains("心情"));
    }

    #[test]
    fn status_fields_relabel_seed_and_merge_filtering() {
        let dir = std::env::temp_dir().join(format!("tazai-status-level-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let db = dir.join("tazai.db");
        crate::db::init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        conn.execute(
            "INSERT INTO characters(name,description,theater_opening,created_at) \
             VALUES('阿渔','性格开朗','【状态】性欲 80 | 心情：开心 | 服装：睡裙\n【现场】她来了。','2026-12-29T00:00:00Z')",
            [],
        ).unwrap();
        let cid = conn.last_insert_rowid();
        // 卡内 L2 字段只在装了剧场级插件时种入（中性等价测试包）。
        let (manifest, _) = crate::plugins::validate_package(&json!({
            "format": "tazai-plugin", "format_version": 1,
            "id": "com.example.theater", "name": "剧场级示例包", "version": "1.0.0",
            "contents": {"scenes": [{"id": "late_talk", "title": "深夜长谈",
                "level": "L2", "scene_prompt": "深夜里慢慢聊。"}]}
        })).unwrap();
        crate::plugins::install_plugin(&conn, &manifest, &[]).unwrap();
        let c = load_character(&conn, cid).unwrap().unwrap();
        // 种入卡字段逐字段定级（在日常幕 L0 种入，剧场级字段不再整批 L0）
        ensure_default_status_fields(&conn, &c, Level::L0, "市集");
        let fields = load_status_fields(&conn, cid);
        let level_of = |label: &str| fields.iter().find(|f| f.label == label).map(|f| f.level);
        assert_eq!(level_of("性欲"), Some(Level::L2));
        assert_eq!(level_of("服装"), Some(Level::L1));
        assert_eq!(level_of("心情"), Some(Level::L0));
        // 日常注入只带 L0
        let daily_pairs = enabled_status_pairs(&conn, cid, &|l| l == Level::L0);
        assert_eq!(daily_pairs.len(), 1);
        assert_eq!(daily_pairs[0].0, "心情");
        // 存量错标只升不降：手工把性欲改回 L0、亲密程度 L2 低值字段不降级
        conn.execute("UPDATE status_fields SET level='L0' WHERE character_id=?1 AND label='性欲'", [cid]).unwrap();
        conn.execute(
            "INSERT INTO status_fields(character_id,label,value,enabled,level,sort_order,created_at,updated_at) \
             VALUES(?1,'亲密程度','刚开始升温',1,'L2',9,'2026-12-29T00:00:00Z','2026-12-29T00:00:00Z')",
            [cid],
        ).unwrap();
        let fields = load_status_fields(&conn, cid);
        assert_eq!(fields.iter().find(|f| f.label == "性欲").unwrap().level, Level::L2);
        assert_eq!(fields.iter().find(|f| f.label == "亲密程度").unwrap().level, Level::L2);
        // 重标落库（不是只改内存）
        let stored: String = conn.query_row(
            "SELECT level FROM status_fields WHERE character_id=?1 AND label='性欲'", [cid], |r| r.get(0),
        ).unwrap();
        assert_eq!(stored, "L2");
        // merge：L0 场景下模型自创剧场级字段不返回，同名已存剧场级字段不显示，
        // 普通自创字段照常追加
        let parsed = vec![
            ("性欲".to_string(), "90".to_string()),
            ("调教值".to_string(), "20".to_string()),
            ("亲密值".to_string(), "30".to_string()),
            ("天气".to_string(), "晴".to_string()),
        ];
        let merged = merge_and_apply_status(&conn, cid, &parsed, &|l| l == Level::L0);
        let labels: Vec<&str> = merged.iter().map(|(l, _)| l.as_str()).collect();
        assert_eq!(labels, vec!["心情", "天气"], "{merged:?}");
        // 同名普通字段新值本身剧场级时不应用、不上屏
        let parsed2 = vec![("心情".to_string(), "满脑子精液".to_string())];
        let merged2 = merge_and_apply_status(&conn, cid, &parsed2, &|l| l == Level::L0);
        assert_eq!(merged2[0], ("心情".to_string(), "开心".to_string()));
        // L2 场景下剧场级字段照常显示与更新
        let merged3 = merge_and_apply_status(&conn, cid, &parsed, &|_| true);
        assert!(merged3.iter().any(|(l, v)| l == "性欲" && v == "90"), "{merged3:?}");
        assert!(merged3.iter().any(|(l, _)| l == "调教值"), "{merged3:?}");
    }

    // D 批：头像随备份。测试目录按安卓真实布局搭：
    // root/tazai-data/tazai.db + root/avatars/{id}.png。
    fn avatar_test_db(name: &str) -> (PathBuf, PathBuf, Connection) {
        let root = std::env::temp_dir()
            .join(format!("tazai-avatar-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(root.join("tazai-data")).unwrap();
        std::fs::create_dir_all(root.join("avatars")).unwrap();
        let db = root.join("tazai-data").join("tazai.db");
        crate::db::init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        (root, db, conn)
    }

    fn avatar_test_character(conn: &Connection, name: &str, avatar_path: &str) -> i64 {
        conn.execute(
            "INSERT INTO characters(name,avatar_path,created_at) \
             VALUES(?1,?2,'2026-12-29T00:00:00Z')",
            params![name, avatar_path],
        )
        .unwrap();
        conn.last_insert_rowid()
    }

    #[test]
    fn avatar_backup_roundtrip_to_fresh_root() {
        let (root, db, conn) = avatar_test_db("roundtrip-src");
        // 安卓把原图字节写进 {id}.png，内容可能是 JPEG：mime 按魔数认。
        let jpeg: Vec<u8> = vec![0xff, 0xd8, 0xff, 0xe0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0];
        let cid = avatar_test_character(&conn, "阿渔", "");
        let avatar_file = root.join("avatars").join(format!("{cid}.png"));
        std::fs::write(&avatar_file, &jpeg).unwrap();
        conn.execute(
            "UPDATE characters SET avatar_path=?1 WHERE id=?2",
            params![avatar_file.to_string_lossy(), cid],
        )
        .unwrap();
        let (exported, export_skipped) =
            export_character_json(&conn, &db, cid).unwrap().unwrap();
        assert_eq!(export_skipped, 0, "{exported}");
        assert_eq!(exported["avatar_image"]["mime"], "image/jpeg");
        assert_eq!(
            exported["avatar_image"]["data_base64"],
            "/9j/4AAAAAAAAAAAAAA="
        );
        drop(conn);
        // 原文件删掉、换一个全新 root 导入：头像只能来自备份里的字节，
        // 落到新 root/avatars/{new_id}.png，avatar_path 指向新文件。
        std::fs::remove_file(&avatar_file).unwrap();
        let (root2, db2, mut conn2) = avatar_test_db("roundtrip-dst");
        let backup = json!({
            "app": "tazai", "backup_version": 1, "characters": [exported],
        });
        let (ids, _, skipped) =
            import_backup_value(&mut conn2, &backup, "merge", &db2).unwrap();
        assert_eq!(ids.len(), 1);
        assert_eq!(skipped.total(), 0, "{}", skipped.to_json());
        assert_eq!(skipped.to_json()["avatar_images"], 0);
        let new_id = ids[0];
        let expected_file = root2.join("avatars").join(format!("{new_id}.png"));
        assert_eq!(std::fs::read(&expected_file).unwrap(), jpeg);
        let stored_path: String = conn2
            .query_row(
                "SELECT avatar_path FROM characters WHERE id=?1",
                [new_id],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(stored_path, expected_file.to_string_lossy());
    }

    #[test]
    fn avatar_export_oversized_missing_and_invalid_skipped() {
        let (root, db, conn) = avatar_test_db("export-skip");
        let mib2 = 2 * 1024 * 1024usize;
        // 恰好 2MiB：带走。
        let mut exact = vec![0u8; mib2];
        exact[..8].copy_from_slice(b"\x89PNG\r\n\x1a\n");
        let exact_file = root.join("avatars").join("exact.png");
        std::fs::write(&exact_file, &exact).unwrap();
        let cid = avatar_test_character(&conn, "恰好", &exact_file.to_string_lossy());
        let (exported, skipped) = export_character_json(&conn, &db, cid).unwrap().unwrap();
        assert_eq!(skipped, 0);
        assert_eq!(exported["avatar_image"]["mime"], "image/png");
        assert_eq!(
            exported["avatar_image"]["data_base64"]
                .as_str()
                .unwrap()
                .len(),
            2_796_204
        );
        // 超过 2MiB / 文件不存在 / 不是图片：不带头像字节，计入 skipped，
        // 角色其余数据照常导出。
        let mut over = vec![0u8; mib2 + 1];
        over[..8].copy_from_slice(b"\x89PNG\r\n\x1a\n");
        let over_file = root.join("avatars").join("over.png");
        std::fs::write(&over_file, &over).unwrap();
        let text_file = root.join("avatars").join("text.png");
        std::fs::write(&text_file, b"not an image").unwrap();
        for (name, path) in [
            ("超限", over_file.to_string_lossy().into_owned()),
            (
                "缺失",
                root.join("avatars")
                    .join("gone.png")
                    .to_string_lossy()
                    .into_owned(),
            ),
            ("非图片", text_file.to_string_lossy().into_owned()),
        ] {
            let cid = avatar_test_character(&conn, name, &path);
            let (exported, skipped) =
                export_character_json(&conn, &db, cid).unwrap().unwrap();
            assert_eq!(skipped, 1, "{name} 应计 1 项跳过");
            assert!(
                exported.get("avatar_image").is_none(),
                "{name} 不应带 avatar_image"
            );
            assert_eq!(exported["name"], name);
        }
        // 没设头像不是跳过。
        let cid = avatar_test_character(&conn, "无头像", "");
        let (exported, skipped) = export_character_json(&conn, &db, cid).unwrap().unwrap();
        assert_eq!(skipped, 0);
        assert!(exported.get("avatar_image").is_none());
    }

    #[test]
    fn avatar_import_invalid_oversized_and_legacy_paths_skipped() {
        let (root, db, mut conn) = avatar_test_db("import-skip");
        // 旧备份只有 avatar_path 且文件还在：保留原路径。
        let legacy_file = root.join("legacy-avatar.png");
        let png: Vec<u8> = vec![0x89, b'P', b'N', b'G', 13, 10, 26, 10, 1, 2, 3, 4];
        std::fs::write(&legacy_file, &png).unwrap();
        let legacy_path = legacy_file.to_string_lossy().into_owned();
        let gone_path = root
            .join("avatars")
            .join("gone.png")
            .to_string_lossy()
            .into_owned();
        // 恰好 2MiB 的 JPEG（魔数 + 零字节）合法；再多就超限。
        let exact_b64 = format!("/9j/{}AAA=", "AAAA".repeat(699_049));
        let over_b64 = format!("/9j/{}", "AAAA".repeat(699_051));
        let backup = json!({
            "app": "tazai", "backup_version": 1,
            "characters": [
                {"name": "坏编码", "avatar_image": {"mime": "image/png", "data_base64": "!!!"}},
                {"name": "非图片", "avatar_image": {"data_base64": "aGVsbG8="}},
                {"name": "超限", "avatar_image": {"data_base64": over_b64}},
                {"name": "类型错", "avatar_image": 123},
                {"name": "数据错", "avatar_image": {"data_base64": 123}},
                {"name": "旧路径缺失", "avatar_path": gone_path},
                {"name": "旧路径存在", "avatar_path": legacy_path},
                {"name": "PNG", "avatar_image": {"mime": "image/png", "data_base64": "iVBORw0KGgoBAgME"}},
                {"name": "GIF", "avatar_image": {"data_base64": "R0lGODlhAQABAA=="}},
                {"name": "WebP", "avatar_image": {"data_base64": "UklGRhAAAABXRUJQVlA4IA=="}},
                {"name": "恰好2MiB", "avatar_image": {"data_base64": exact_b64}},
            ],
        });
        let (ids, _, skipped) =
            import_backup_value(&mut conn, &backup, "merge", &db).unwrap();
        assert_eq!(ids.len(), 11);
        assert_eq!(skipped.to_json()["avatar_images"], 6, "{}", skipped.to_json());
        assert_eq!(skipped.total(), 6, "{}", skipped.to_json());
        let stored = |id: i64| -> String {
            conn.query_row(
                "SELECT avatar_path FROM characters WHERE id=?1",
                [id],
                |r| r.get(0),
            )
            .unwrap()
        };
        // 无效头像与缺失旧路径：角色照常导入，avatar_path 清空不留假路径。
        for id in &ids[..6] {
            assert_eq!(stored(*id), "", "id={id}");
        }
        assert_eq!(stored(ids[6]), legacy_path);
        // 合法头像落盘到 root/avatars/{new_id}.png 且字节原样。
        assert_eq!(
            std::fs::read(root.join("avatars").join(format!("{}.png", ids[7]))).unwrap(),
            png
        );
        for id in &ids[7..] {
            let path = root.join("avatars").join(format!("{id}.png"));
            assert_eq!(stored(*id), path.to_string_lossy(), "id={id}");
            assert!(path.is_file(), "id={id}");
        }
        assert_eq!(
            std::fs::metadata(root.join("avatars").join(format!("{}.png", ids[10])))
                .unwrap()
                .len(),
            2 * 1024 * 1024
        );
    }

    #[test]
    fn avatar_import_write_failure_skips_avatar_only() {
        let (root, db, mut conn) = avatar_test_db("import-write-fail");
        // avatars 被一个普通文件占住：落盘必然失败，只跳过头像，
        // 角色与原有数据照常，avatar_path 不留假路径。
        std::fs::remove_dir_all(root.join("avatars")).unwrap();
        std::fs::write(root.join("avatars"), b"occupied").unwrap();
        let backup = json!({
            "app": "tazai", "backup_version": 1,
            "characters": [{
                "name": "阿渔",
                "avatar_image": {"mime": "image/png", "data_base64": "iVBORw0KGgoBAgME"},
                "memories": [{"content": "他喜欢茶", "level": "L0"}],
            }],
        });
        let (ids, _, skipped) =
            import_backup_value(&mut conn, &backup, "merge", &db).unwrap();
        assert_eq!(ids.len(), 1);
        assert_eq!(skipped.to_json()["avatar_images"], 1);
        assert_eq!(skipped.total(), 1);
        let (name, avatar_path, memories): (String, String, i64) = conn
            .query_row(
                "SELECT name,avatar_path,(SELECT COUNT(*) FROM memories WHERE character_id=?1) \
                 FROM characters WHERE id=?1",
                [ids[0]],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .unwrap();
        assert_eq!((name.as_str(), avatar_path.as_str(), memories), ("阿渔", "", 1));
    }

    #[test]
    fn backup_export_never_contains_model_secrets() {
        let (root, db, conn) = avatar_test_db("secrets");
        // 主配置、备用配置、settings 镜像三处都设上不同密钥。
        conn.execute(
            "UPDATE model_profiles SET api_key='sk-primary-secret-aaaa'",
            [],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO model_profiles(name,base_url,api_key,model,is_primary,is_fallback,created_at,updated_at) \
             VALUES('备用','https://example.com','sk-fallback-secret-bbbb','m',0,1,'2026-12-29T00:00:00Z','2026-12-29T00:00:00Z')",
            [],
        )
        .unwrap();
        set_setting(&conn, "api_key", "sk-primary-secret-aaaa").unwrap();
        let png: Vec<u8> = vec![0x89, b'P', b'N', b'G', 13, 10, 26, 10, 1, 2, 3, 4];
        let cid = avatar_test_character(&conn, "阿渔", "");
        let avatar_file = root.join("avatars").join(format!("{cid}.png"));
        std::fs::write(&avatar_file, &png).unwrap();
        conn.execute(
            "UPDATE characters SET avatar_path=?1 WHERE id=?2",
            params![avatar_file.to_string_lossy(), cid],
        )
        .unwrap();
        let assert_no_secrets = |text: &str, label: &str| {
            assert!(!text.contains("api_key"), "{label} 不应出现 api_key 字段");
            assert!(
                !text.contains("sk-primary-secret-aaaa"),
                "{label} 不应含主配置密钥"
            );
            assert!(
                !text.contains("sk-fallback-secret-bbbb"),
                "{label} 不应含备用配置密钥"
            );
        };
        // 单角色导出全文。
        let (exported, _) = export_character_json(&conn, &db, cid).unwrap().unwrap();
        assert_no_secrets(&exported.to_string(), "单角色导出");
        drop(conn);
        // 全量备份导出全文（走真实 handler 响应体）。
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        let text = rt.block_on(async {
            let resp = backup_export(State(Arc::new(AppState::new(db.clone()))))
                .await
                .unwrap_or_else(|e| e);
            assert_eq!(resp.status(), StatusCode::OK);
            let bytes = axum::body::to_bytes(resp.into_body(), usize::MAX)
                .await
                .unwrap();
            String::from_utf8(bytes.to_vec()).unwrap()
        });
        assert_no_secrets(&text, "全量备份导出");
        // 头像字节确实随全量备份走（密钥断言不是靠导出为空蒙混）。
        assert!(text.contains("avatar_image"), "全量备份应带头像: {text}");
        assert!(text.contains("iVBORw0KGgoBAgME"));
    }

    #[test]
    fn sha256_and_thinking_body_0110() {
        assert_eq!(
            sha256_hex(b"abc"),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
        let mut profile = ModelProfile {
            id: 1, name: "ds".into(),
            base_url: "https://api.deepseek.com".into(),
            api_key: "k".into(), model: "deepseek-flash".into(),
            is_primary: true, is_fallback: false, is_background: false,
            thinking_mode: "off".into(), temperature: None,
            created_at: String::new(), updated_at: String::new(),
        };
        let body = model_request_body(&profile, vec![]);
        assert_eq!(body["thinking"]["type"], "disabled");
        profile.thinking_mode = "low".into();
        let body = model_request_body(&profile, vec![]);
        assert_eq!(body["thinking"]["type"], "enabled");
        assert_eq!(body["reasoning_effort"], "low");
        // 非 DeepSeek 不发 thinking，未知字段不冒拒收风险。
        profile.base_url = "https://example.com".into();
        profile.model = "other-model".into();
        let body = model_request_body(&profile, vec![]);
        assert!(body.get("thinking").is_none());
    }

    #[test]
    fn problem_batch_0114() {
        // 开场 28 条完整保留（旧上限 20 会整包拒绝/被截断）。
        let openings: Vec<Value> = (0..28)
            .map(|i| json!({"title": format!("开场{i}"), "content": "你好", "level": "L0"}))
            .collect();
        let manifest = json!({
            "format": "tazai-extension", "format_version": 1,
            "package_type": "character", "package_id": "pkg-28",
            "character": {"name": "测试TA", "gender": "女", "age": 24,
                "summary": "活泼开朗", "avatar": null},
            "daily_persona": {"text": "性格活泼开朗", "provenance": "ai"},
            "theater": {"openings": openings},
            "world_book": [],
            "core_anchors": [{"category": "性格", "source_field": "description",
                "text": "活泼"}],
            "source": {"sha256": "abc", "original_creation": false}
        });
        let raw = manifest.to_string();
        let body = json!({"manifest_raw": raw, "checksums": {
            "algorithm": "SHA-256",
            "files": {"manifest.json": sha256_hex(raw.as_bytes())}}});
        let (m, _) = validate_character_extension(&body).unwrap();
        assert_eq!(m["theater"]["openings"].as_array().unwrap().len(), 28);
        // 101 条仍拒绝。
        let mut many = manifest.clone();
        many["theater"]["openings"] = json!((0..101)
            .map(|i| json!({"title": i.to_string(), "content": "x", "level": "L0"}))
            .collect::<Vec<_>>());
        let raw2 = many.to_string();
        let body2 = json!({"manifest_raw": raw2, "checksums": {
            "algorithm": "SHA-256",
            "files": {"manifest.json": sha256_hex(raw2.as_bytes())}}});
        assert!(validate_character_extension(&body2).is_err());
        // 温度：None 不发送，有值进请求体且钳位。
        assert_eq!(normalize_temperature(Some(2.7)), Some(2.0));
        assert_eq!(normalize_temperature(None), None);
        // 安静时段跨夜判定。
        assert!(in_quiet_hours(23, 23, 8));
        assert!(in_quiet_hours(3, 23, 8));
        assert!(!in_quiet_hours(12, 23, 8));
        assert!(in_quiet_hours(13, 12, 14));
        assert!(!in_quiet_hours(12, 12, 12));
        // 安静时段分钟粒度（0.1.18）：23:30–07:45 跨夜，[start,end)。
        assert!(!in_quiet_minutes(23 * 60 + 29, 23 * 60 + 30, 7 * 60 + 45));
        assert!(in_quiet_minutes(23 * 60 + 30, 23 * 60 + 30, 7 * 60 + 45));
        assert!(in_quiet_minutes(7 * 60 + 44, 23 * 60 + 30, 7 * 60 + 45));
        assert!(!in_quiet_minutes(7 * 60 + 45, 23 * 60 + 30, 7 * 60 + 45));
        assert!(!in_quiet_minutes(12 * 60, 23 * 60 + 30, 7 * 60 + 45));
        // 顶层 gender 确认值（含空=未知）覆盖包/卡内值；没带用 fallback。
        assert_eq!(confirmed_gender(&json!({"gender": "男性"}), ""), "男");
        assert_eq!(confirmed_gender(&json!({"gender": ""}), "女"), "");
        assert_eq!(confirmed_gender(&json!({}), "woman"), "女");
        assert_eq!(confirmed_gender(&json!({"gender": null}), "非二元"), "其他");
    }

    #[test]
    fn character_extension_validate_0110() {
        let manifest = json!({
            "format": "tazai-extension", "format_version": 1,
            "package_type": "character", "package_id": "pkg-1",
            "character": {"name": "测试TA", "gender": "女", "age": 24,
                "summary": "简介", "avatar": null},
            "daily_persona": {"text": "性格温和", "provenance": "ai"},
            "daily_life": {"text": "在书店工作", "provenance": "ai"},
            "relationship_start": {"type_suggestion": "朋友"},
            "theater": {"rules": {"text": "规则", "provenance": "ai"},
                "openings": [{"title": "初见", "content": "你好", "level": "L0"}],
                "status_fields": [{"label": "心情", "initial_value": "平静",
                    "enabled": true, "level": "L0"}],
                "regex_rules": []},
            "world_book": [{"title": "书店", "keywords": ["书店"],
                "content": "她在书店工作", "enabled": true, "constant": false,
                "level": "L0", "probability": 100}],
            "core_anchors": [{"category": "性格", "source_field": "description",
                "text": "性格温和"}],
            "source": {"sha256": "abc123", "original_creation": false},
            "conversion_report": {"coverage": {"percent": 100.0,
                "unplaced_segments": 0}}
        });
        let raw = manifest.to_string();
        let body = json!({
            "manifest_raw": raw,
            "checksums": {"algorithm": "SHA-256",
                "files": {"manifest.json": sha256_hex(raw.as_bytes())}}
        });
        let (m, avatar) = validate_character_extension(&body).unwrap();
        assert_eq!(m["character"]["name"], "测试TA");
        assert!(avatar.is_none());
        // 指纹对不上整包拒绝。
        let bad = json!({
            "manifest_raw": raw,
            "checksums": {"algorithm": "SHA-256",
                "files": {"manifest.json": "00"}}
        });
        assert!(validate_character_extension(&bad).is_err());
        // 版本太新拒绝并提示升级。
        let mut newer = manifest.clone();
        newer["format_version"] = json!(2);
        let raw2 = newer.to_string();
        let body2 = json!({
            "manifest_raw": raw2,
            "checksums": {"algorithm": "SHA-256",
                "files": {"manifest.json": sha256_hex(raw2.as_bytes())}}
        });
        let err = validate_character_extension(&body2).unwrap_err();
        assert!(err.contains("升级"), "{err}");
        // 核心层为空拒绝。
        let mut empty = manifest.clone();
        empty["daily_persona"]["text"] = json!("");
        let raw3 = empty.to_string();
        let body3 = json!({
            "manifest_raw": raw3,
            "checksums": {"algorithm": "SHA-256",
                "files": {"manifest.json": sha256_hex(raw3.as_bytes())}}
        });
        assert!(validate_character_extension(&body3).is_err());
    }

    #[test]
    fn extension_examples_validate_0110() {
        // docs/extensions 示例必须与现行校验对得上（功能扩展除外：
        // 本体尚不支持，示例只是预留格式，必须被拒绝）。
        for raw in [
            include_str!("../../docs/extensions/示例-剧情扩展-山间小站.json"),
            include_str!("../../docs/extensions/示例-生活扩展-小镇日常.json"),
        ] {
            let package: Value = serde_json::from_str(raw).unwrap();
            crate::plugins::validate_package(&package).unwrap();
        }
        let manifest_raw = include_str!("../../docs/extensions/示例角色包/manifest.json");
        let checksums: Value = serde_json::from_str(
            include_str!("../../docs/extensions/示例角色包/checksums.json")).unwrap();
        let body = json!({"manifest_raw": manifest_raw, "checksums": checksums});
        let (m, _) = validate_character_extension(&body).unwrap();
        assert_eq!(m["character"]["name"], "小满");
        let func: Value = serde_json::from_str(
            include_str!("../../docs/extensions/示例-功能扩展-预留格式-尚不可用.json")).unwrap();
        assert!(crate::plugins::validate_package(&func).is_err());
    }

    #[test]
    fn extension_preview_gender_prefill_0118() {
        // 角色包预览回 gender 供前端预填：判得出归一、判不出回空。
        let dir = std::env::temp_dir()
            .join(format!("tazai-ext-gender-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let db = dir.join("tazai.db");
        crate::db::init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        let m = json!({"package_id": "pkg-gender",
            "character": {"name": "甲", "gender": "男生"}});
        assert_eq!(character_extension_preview_json(&conn, &m)["gender"], "男");
        let m = json!({"package_id": "pkg-gender-2",
            "character": {"name": "乙", "gender": "未知"}});
        assert_eq!(character_extension_preview_json(&conn, &m)["gender"], "");
        let m = json!({"package_id": "pkg-gender-3",
            "character": {"name": "丙"}});
        assert_eq!(character_extension_preview_json(&conn, &m)["gender"], "");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn persona_binding_and_temporary_not_saved() {
        let dir = std::env::temp_dir()
            .join(format!("tazai-persona-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let db = dir.join("tazai.db");
        crate::db::init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        conn.execute("INSERT INTO characters(name,created_at) VALUES('甲','2026-12-30T00:00:00Z')", []).unwrap();
        let cid = conn.last_insert_rowid();
        conn.execute(
            "INSERT INTO theater_personas(name,description,bound_character_id) VALUES('主管','',?1)",
            [cid],
        ).unwrap();
        let listed = export_personas(&conn).0;
        assert_eq!(listed[0]["bound_character_id"], cid);
        assert_eq!(listed[0]["bound_character_name"], "甲");
        // 临时身份不进列表
        let temp = resolve_persona(&conn, &json!({
            "persona_name": "路人", "persona_temporary": true,
            "persona_gender": "男性", "persona_pronoun": "他"
        }));
        assert_eq!(temp.name, "路人");
        assert_eq!((temp.gender.as_str(), temp.pronoun.as_str()), ("男", "他"));
        assert_eq!(export_personas(&conn).0.len(), 1);
    }

    #[test]
    fn clear_and_reset_keep_character_settings() {
        let dir = std::env::temp_dir()
            .join(format!("tazai-reset-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let db = dir.join("tazai.db");
        crate::db::init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        conn.execute("INSERT INTO characters(name,description,created_at) VALUES('甲','设定','2026-12-30T00:00:00Z')", []).unwrap();
        let cid = conn.last_insert_rowid();
        conn.execute_batch(&format!(
            "INSERT INTO messages(character_id,kind,role,content,created_at) VALUES({cid},'daily','user','你好','2026-12-30T00:00:00Z');\
             INSERT INTO memories(character_id,content,last_touched,created_at) VALUES({cid},'记忆','2026-12-30T00:00:00Z','2026-12-30T00:00:00Z');\
             INSERT INTO world_entries(character_id,keywords,content) VALUES({cid},'','世界书');"
        )).unwrap();
        // 清理只清日常消息，记忆与世界书不动（SQL 口径与 handler 一致）
        conn.execute("DELETE FROM messages WHERE character_id=?1 AND kind='daily'", [cid]).unwrap();
        let mem: i64 = conn.query_row("SELECT COUNT(*) FROM memories WHERE character_id=?1", [cid], |r| r.get(0)).unwrap();
        assert_eq!(mem, 1);
        let world: i64 = conn.query_row("SELECT COUNT(*) FROM world_entries WHERE character_id=?1", [cid], |r| r.get(0)).unwrap();
        assert_eq!(world, 1);
    }


    #[test]
    fn weekly_theme_cooldown_and_wish_0116() {
        // 爱好加权：爱做饭的角色优先 cooking
        let t = pick_weekly_theme("喜欢做饭和美食", None, &[], "1:2026-12-28").unwrap();
        assert_eq!(t.key, "cooking");
        // 近两周冷却：cooking 被排除后换别的
        let t2 = pick_weekly_theme("喜欢做饭和美食", None,
            &["cooking".to_string()], "1:2027-01-04").unwrap();
        assert_ne!(t2.key, "cooking");
        // 心愿加权压过爱好
        let t3 = pick_weekly_theme("喜欢做饭", Some("好想学一首歌"), &[], "1:2026-12-28").unwrap();
        assert_eq!(t3.key, "music");
        // 周键：2026-12-30 是周三，本周一 2026-12-28，day=2
        let (key, dow) = week_key_and_day(Some("2026-12-30 22:00"));
        assert_eq!(key, "2026-12-28");
        assert_eq!(dow, 2);
        // 模式开关：新两项 long 开、light/oneshot 关
        assert!(mode_preset_switches("long").weekly_line);
        assert!(mode_preset_switches("long").shared_moments);
        assert!(!mode_preset_switches("light").weekly_line);
        assert!(!mode_preset_switches("oneshot").shared_moments);
    }

    #[test]
    fn extension_format_legacy_compat_0116() {
        // 旧标识 tazai-plugin 与新标识 chaoshou-plugin 都能过校验
        for format in ["tazai-plugin", "chaoshou-plugin"] {
            let raw = json!({"format": format, "format_version": 1,
                "id": "com.example.compat", "name": "兼容测试", "version": "1.0.0",
                "contents": {"world_entries": [
                    {"id": "e1", "keywords": "茶", "content": "喜欢喝茶。", "level": "L0"}]}});
            assert!(crate::plugins::validate_package(&raw).is_ok(), "{format}");
        }
        let bad = json!({"format": "other", "format_version": 1,
            "id": "com.example.x", "name": "x", "version": "1", "contents": {}});
        assert!(crate::plugins::validate_package(&bad).is_err());
    }

    #[test]
    fn v050_daily_facts_parse_caps_and_fallback() {
        let hard = DailyFacts {
            where_text: "在泉州，在家休息".into(),
            busy_text: "整理阳台花草".into(),
            mood_text: "心情平稳".into(),
            open_items: vec!["想去看海".into()],
            agreements: vec!["约定周末一起散步".into()],
            yesterday_summary: "昨天去了市场".into(),
        };
        // 模型压缩：逐项封顶、列表最多两件。
        let raw = r#"{"where":"在泉州家里","busy":"忙着整理阳台","mood":"平静",            "open_items":["一","二","三"],"agreements":[],"yesterday":""}"#;
        let parsed = parse_daily_facts_json(raw, &hard);
        assert_eq!(parsed.where_text, "在泉州家里");
        assert_eq!(parsed.open_items.len(), 2);
        // 空项回退硬事实，不被模型抹掉。
        assert_eq!(parsed.agreements, hard.agreements);
        assert_eq!(parsed.yesterday_summary, hard.yesterday_summary);
        // 坏 JSON 整份回退硬事实。
        let fallback = parse_daily_facts_json("不是JSON", &hard);
        assert_eq!(fallback.busy_text, hard.busy_text);
        // 注入文本：五项齐、冲突以事实为准、昨日小结在。
        let text = daily_fact_text(&hard, "chat");
        assert!(text.contains("【今日事实】"));
        assert!(text.contains("在哪：在泉州"));
        assert!(text.contains("未完小事：想去看海"));
        assert!(text.contains("约定：约定周末一起散步"));
        assert!(text.contains("昨天：昨天去了市场"));
        assert!(text.contains("以这份事实为准"));
        // 空事实单不注入。
        assert!(daily_fact_text(&DailyFacts::default(), "chat").is_empty());
        // 跨月昨日日期正确。
        assert_eq!(yesterday_key(Some("2027-03-01T08:00:00+08:00")), "2027-02-28");
    }

    #[test]
    fn v050_daily_topic_pick_cooldown_and_drop() {
        let candidates = vec![
            ("阳台花草长势".to_string(), "分享阳台花草的长势".to_string()),
            ("猫又睡了".to_string(), "聊聊猫今天睡哪".to_string()),
            ("新书读后感".to_string(), "聊聊新书的读后感".to_string()),
        ];
        // 冷却词命中跳过：候选含「猫」且猫已冷却时不选它。
        let cooled = vec!["猫".to_string()];
        for seed in ["a", "b", "c", "d", "e"] {
            let picked = pick_daily_topic(&candidates, &cooled, &[], seed).unwrap();
            assert!(!picked.contains("猫"), "{seed}: {picked}");
        }
        // 最近已提过（没接住）放下：全部提过则无话题，不硬聊。
        let recent = vec![
            "阳台花草长势不错".to_string(),
            "猫又睡了".to_string(),
            "新书读后感写完了".to_string(),
        ];
        assert!(pick_daily_topic(&candidates, &[], &recent, "x").is_none());
        // 一次只给一个：返回单句候选。
        let one = pick_daily_topic(&candidates, &[], &[], "seed").unwrap();
        assert!(candidates.iter().any(|(_, t)| t == &one));
    }

    #[test]
    fn heart_candidates_pick_wish_and_complaint() {
        let found = heart_candidates("今天好累。我好想去看海。你都不理我，有点委屈。明天见。");
        assert!(found.iter().any(|(k, c)| *k == "wish" && c.contains("看海")));
        assert!(found.iter().any(|(k, _)| *k == "complaint"));
        assert!(heart_candidates("今天天气不错，我们去散步吧。").is_empty());
    }


    #[test]
    fn v0117_model_promotion_and_list_verdict() {
        // 主无密钥 + 新带密钥 -> 升主；明确备用/明确不要主 -> 尊重
        assert!(should_promote_to_primary(false, true, false, false));
        assert!(!should_promote_to_primary(true, true, false, false));
        assert!(!should_promote_to_primary(false, false, false, false));
        assert!(!should_promote_to_primary(false, true, true, false));
        assert!(!should_promote_to_primary(false, true, false, true));
        // 显式 is_primary=false 绝不自动扶正（第一套也一样，前端引导依赖）；
        // 仅缺失时才自动主用
        assert!(!resolve_create_is_primary(Some(false), true, true));
        assert!(!resolve_create_is_primary(Some(false), false, true));
        assert!(resolve_create_is_primary(Some(true), false, false));
        assert!(resolve_create_is_primary(None, true, false));
        assert!(resolve_create_is_primary(None, false, true));
        assert!(!resolve_create_is_primary(None, false, false));
        // 测连接验模型名：列表里没有明确失败；为空降级成功并说明
        let (ok, kind, msg) = model_list_verdict(
            &["model-a".to_string(), "model-b".to_string()], "model-x");
        assert!(!ok);
        assert_eq!(kind, "model_not_found");
        assert!(msg.contains("没有「model-x」"), "{msg}");
        let (ok, _, msg) = model_list_verdict(&[], "model-x");
        assert!(ok);
        assert!(msg.contains("没法核对模型名"), "{msg}");
        let (ok, _, _) = model_list_verdict(&["model-x".to_string()], "model-x");
        assert!(ok);
    }

    #[test]
    fn v0117_token_and_summary_helpers() {
        assert!(token_matches("abc", "abc"));
        assert!(!token_matches("abd", "abc"));
        assert!(!token_matches("", "abc"));
        assert!(!token_matches("abcd", "abc"));
        assert!(token_matches("anything", ""));
        let q: HashMap<String, String> =
            [("summary".to_string(), "1".to_string())].into_iter().collect();
        assert!(summary_requested(&q));
        assert!(!summary_requested(&HashMap::new()));
        let f = settlement_failure_value(2, "第二章");
        assert_eq!(f["completed"], false);
        assert_eq!(f["unlocked"], false);
        assert_eq!(f["settlement_failed"], true);
        assert!(f["next_scene_id"].is_null());
    }

    #[test]
    fn v0117_idempotent_reply_binding() {
        let dir = std::env::temp_dir()
            .join(format!("tazai-idem-bind-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let db = dir.join("tazai.db");
        crate::db::init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        conn.execute(
            "INSERT INTO characters(name,created_at) VALUES('阿渔','t')", []).unwrap();
        let cid = conn.last_insert_rowid();
        let ins = |kind: &str, role: &str, content: &str, client: &str, reply_to: i64| {
            conn.execute(
                "INSERT INTO messages(character_id,kind,role,content,client_msg_id,reply_to_user_message_id,created_at) \
                 VALUES(?1,?2,?3,?4,?5,?6,'t')",
                params![cid, kind, role, content, client, reply_to]).unwrap();
            conn.last_insert_rowid()
        };
        // 日常：用户1 -> 主动消息插队 -> 绑定用户1的回复；只认绑定那条
        let u1 = ins("daily", "user", "在吗", "key-1", 0);
        ins("daily", "assistant", "主动消息", "", 0);
        let r1 = ins("daily", "assistant", "在的", "", u1);
        let (uid, reply) = find_idempotent(&conn, cid, "daily", "key-1").unwrap();
        assert_eq!(uid, u1);
        assert_eq!(reply.unwrap().0, r1);
        // 绑定别人的回复不认：用户2 后只有绑定用户1的回复（且隔了消息）
        let u2 = ins("daily", "user", "第二句", "key-2", 0);
        ins("daily", "assistant", "回复第一句的", "", u1);
        let (uid, reply) = find_idempotent(&conn, cid, "daily", "key-2").unwrap();
        assert_eq!(uid, u2);
        assert!(reply.is_none(), "不能把回复别人的消息张冠李戴");
        // 旧数据无绑定：紧挨着的下一条助手消息可降级认
        let u3 = ins("daily", "user", "第三句", "key-3", 0);
        let r3 = ins("daily", "assistant", "旧回复", "", 0);
        let (_, reply) = find_idempotent(&conn, cid, "daily", "key-3").unwrap();
        assert_eq!(reply.unwrap().0, r3);
        let _ = u3;
        // 旧数据但中间隔了另一条用户消息：不认
        ins("daily", "user", "第四句", "key-4", 0);
        ins("daily", "user", "第五句", "key-5", 0);
        ins("daily", "assistant", "回复第五句的", "", 0);
        let (_, reply) = find_idempotent(&conn, cid, "daily", "key-4").unwrap();
        assert!(reply.is_none());
        // 剧场同款绑定
        let tu = ins("theater", "user", "台词", "tkey-1", 0);
        ins("theater", "assistant", "插队的旁白", "", 0);
        let tr = ins("theater", "assistant", "剧场回复", "", tu);
        let (_, reply) = find_idempotent(&conn, cid, "theater", "tkey-1").unwrap();
        assert_eq!(reply.unwrap().0, tr);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn v0117_backup_scope_and_replace_personas() {
        // scope 与入口匹配
        let character_file = json!({"export_scope": "character"});
        let full_file = json!({"export_scope": "full"});
        let legacy_file = json!({});
        assert!(check_backup_scope(&character_file, "full").is_err());
        assert!(check_backup_scope(&character_file, "character").is_ok());
        assert!(check_backup_scope(&full_file, "character").is_err());
        assert!(check_backup_scope(&full_file, "full").is_ok());
        assert!(check_backup_scope(&legacy_file, "full").is_ok());
        assert!(check_backup_scope(&legacy_file, "character").is_ok());
        // replace：身份绑定重映射、备份外旧身份删除
        let dir = std::env::temp_dir()
            .join(format!("tazai-replace-persona-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let db = dir.join("tazai.db");
        crate::db::init_db(&db).unwrap();
        let mut conn = open_conn(&db).unwrap();
        conn.execute(
            "INSERT INTO characters(name,created_at) VALUES('旧角色','t')", []).unwrap();
        let old_cid = conn.last_insert_rowid();
        conn.execute(
            "INSERT INTO theater_personas(name,description,bound_character_id) VALUES('主管','',?1)",
            [old_cid]).unwrap();
        conn.execute(
            "INSERT INTO theater_personas(name,description,bound_character_id) VALUES('备份外身份','',?1)",
            [old_cid]).unwrap();
        let backup = json!({"app":"tazai","backup_version":1,"export_scope":"full",
            "characters":[{"id": 77, "name":"新角色"}],
            "theater_personas":[
                {"name":"主管","description":"","bound_character_id":77},
                {"name":"路人","description":"","bound_character_id":999}
            ]});
        let (imported, _, _) =
            import_backup_value(&mut conn, &backup, "replace", &db).unwrap();
        let new_cid = imported[0];
        let personas = export_personas(&conn).0;
        assert_eq!(personas.len(), 2, "备份外旧身份应删除: {personas:?}");
        let boss = personas.iter().find(|p| p["name"] == "主管").unwrap();
        assert_eq!(boss["bound_character_id"], new_cid, "绑定重映射到恢复后角色");
        let passer = personas.iter().find(|p| p["name"] == "路人").unwrap();
        assert_eq!(passer["bound_character_id"], 0, "对不上号解绑不指向已删角色");
        // 旧角色已删
        assert!(load_character(&conn, old_cid).unwrap().is_none());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn v0117_random_events_switch_and_theater_end_previous() {
        // 预设：long 开、light/oneshot 关；旧存量 hearts+life 推导
        assert!(mode_preset_switches("long").random_events);
        assert!(!mode_preset_switches("light").random_events);
        assert!(!mode_preset_switches("oneshot").random_events);
        let stored = switches_from_stored(
            "long", r#"{"hearts":false,"life_events":false}"#);
        assert!(!stored.random_events);
        let stored = switches_from_stored(
            "long", r#"{"random_events":false,"hearts":true,"life_events":true}"#);
        assert!(!stored.random_events && stored.hearts);
        let parsed = parse_mode_switches(
            &json!({"mode_switches":{"random_events":true}}), "oneshot")
            .unwrap().unwrap();
        assert!(parsed.random_events);
        // 注入门控：装概率 1 的随机事件包，开关关不注入、开才注入
        let dir = std::env::temp_dir()
            .join(format!("tazai-random-switch-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let db = dir.join("tazai.db");
        crate::db::init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        conn.execute(
            "INSERT INTO characters(name,mode,created_at) VALUES('阿渔','oneshot','t')",
            []).unwrap();
        let cid = conn.last_insert_rowid();
        let pkg = json!({"format":"tazai-plugin","format_version":1,
            "id":"com.example.random0117","name":"随机","version":"1",
            "contents":{"random_events":[{"id":"rain","text":"窗外下雨了。",
                "probability":1.0,"scope":"both","cooldown_days":0}]}});
        let (manifest, _) = crate::plugins::validate_package(&pkg).unwrap();
        crate::plugins::install_plugin(&conn, &manifest, &[]).unwrap();
        let c = load_character(&conn, cid).unwrap().unwrap();
        assert!(!c.switches.random_events);
        assert!(random_event_context(
            &conn, &c, "chat", None, &|_| true, "seed", "我").is_empty());
        conn.execute(
            "UPDATE characters SET mode_switches=?1 WHERE id=?2",
            params![json!({"random_events": true}).to_string(), cid]).unwrap();
        let c = load_character(&conn, cid).unwrap().unwrap();
        assert!(c.switches.random_events);
        assert!(random_event_context(
            &conn, &c, "chat", None, &|_| true, "seed", "我").contains("窗外下雨了"));
        // 开新场景结束旧 active 场（只动同角色）
        conn.execute(
            "INSERT INTO theater_sessions(character_id,title,level,status,created_at) \
             VALUES(?1,'旧场景','L0','active','t')", [cid]).unwrap();
        let old_session = conn.last_insert_rowid();
        conn.execute(
            "INSERT INTO characters(name,created_at) VALUES('别人','t')", []).unwrap();
        let other = conn.last_insert_rowid();
        conn.execute(
            "INSERT INTO theater_sessions(character_id,title,level,status,created_at) \
             VALUES(?1,'别人的幕','L0','active','t')", [other]).unwrap();
        let ended = end_active_theater_sessions(&conn, cid);
        assert_eq!(ended, vec![old_session]);
        let status: String = conn.query_row(
            "SELECT status FROM theater_sessions WHERE id=?1", [old_session],
            |r| r.get(0)).unwrap();
        assert_eq!(status, "ended");
        let other_active: i64 = conn.query_row(
            "SELECT COUNT(*) FROM theater_sessions WHERE character_id=?1 AND status='active'",
            [other], |r| r.get(0)).unwrap();
        assert_eq!(other_active, 1);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn character_mode_presets_and_switches_0115() {
        // 预设口径：long 全开；light 关日记/心事/生活线；oneshot 全关
        let long = mode_preset_switches("long");
        assert!(long.proactive && long.diary && long.memory_extract
            && long.relationship_growth && long.hearts && long.life_events);
        let light = mode_preset_switches("light");
        assert!(!light.proactive && light.memory_extract && light.relationship_growth);
        assert!(!light.diary && !light.hearts && !light.life_events);
        let one = mode_preset_switches("oneshot");
        assert!(!one.proactive && !one.diary && !one.memory_extract
            && !one.relationship_growth && !one.hearts && !one.life_events);
        // 未知模式回 long；单项开关覆盖预设、未知键忽略、坏类型拒绝
        assert_eq!(normalize_mode("bogus"), "long");
        let merged = parse_mode_switches(
            &json!({"mode_switches":{"diary":true,"bogus":true}}), "light")
            .unwrap().unwrap();
        assert!(merged.diary && !merged.proactive && !merged.hearts);
        assert!(parse_mode_switches(&json!({"mode_switches":{"diary":"maybe"}}), "long").is_err());
        assert!(parse_mode_switches(&json!({}), "long").unwrap().is_none());
        // mode 本身非法拒绝（接口层），缺省不改
        assert!(parse_mode_field(&json!({"mode":"turbo"})).is_err());
        assert_eq!(parse_mode_field(&json!({"mode":"light"})).unwrap(), Some("light".to_string()));
        assert_eq!(parse_mode_field(&json!({})).unwrap(), None);
        // 备份校验：mode 合法/缺失容错，非法拒绝；mode_switches 坏类型拒绝
        let ok = json!({"app":"tazai","backup_version":1,"characters":[
            {"name":"甲","mode":"oneshot","mode_switches":{"diary":true}},
            {"name":"乙"}]});
        assert!(validate_backup_value(&ok, "merge").is_ok());
        for bad in [
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲","mode":"turbo"}]}),
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲","mode_switches":[]}]}),
            json!({"app":"tazai","backup_version":1,"characters":[{"name":"甲","mode_switches":{"diary":"maybe"}}]}),
        ] {
            assert!(validate_backup_value(&bad, "merge").is_err(), "{bad}");
        }
    }
    #[test]
    fn memory_tier_backup_roundtrip_and_compat() {
        // 接口字段：缺省不带、五档/中文认、写错拒绝。
        assert_eq!(parse_memory_tier_field(&json!({})).unwrap(), None);
        assert_eq!(parse_memory_tier_field(&json!({"memory_tier": "sweet"})).unwrap(),
                   Some("sweet".to_string()));
        assert_eq!(parse_memory_tier_field(&json!({"memory_tier": "记仇"})).unwrap(),
                   Some("grudging".to_string()));
        assert!(parse_memory_tier_field(&json!({"memory_tier": "turbo"})).is_err());
        // 角色包 manifest 两字段名 + 顶层/character 子对象都认。
        assert_eq!(manifest_memory_tier(&json!({"memory_tier": "strong"})), "strong");
        assert_eq!(manifest_memory_tier(
            &json!({"memory_personality": "只记甜蜜"})), "sweet");
        assert_eq!(manifest_memory_tier(
            &json!({"character": {"memory_tier": "forgetful"}})), "forgetful");
        assert_eq!(manifest_memory_tier(&json!({"character": {}})), "balanced");
        // 酒馆卡 extensions 声明认，没写均衡默认。
        assert_eq!(card_memory_tier(&json!(
            {"data": {"extensions": {"memory_personality": "grudging"}}})), "grudging");
        assert_eq!(card_memory_tier(&json!({"data": {"name": "甲"}})), "balanced");
        // 备份往返：导出带档位，导入恢复；旧备份无字段默认均衡；
        // 坏档位整份拒绝。
        let dir = std::env::temp_dir()
            .join(format!("tazai-memory-tier-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let db = dir.join("tazai.db");
        crate::db::init_db(&db).unwrap();
        let mut conn = open_conn(&db).unwrap();
        conn.execute(
            "INSERT INTO characters(name,memory_tier,created_at) \
             VALUES('阿渔','grudging','t')", []).unwrap();
        let cid = conn.last_insert_rowid();
        let (exported, _) = export_character_json(&conn, &db, cid).unwrap().unwrap();
        assert_eq!(exported["memory_tier"], "grudging");
        let backup = json!({"app": "tazai", "backup_version": 1,
                            "characters": [exported]});
        let (imported, _, _) =
            import_backup_value(&mut conn, &backup, "merge", &db).unwrap();
        let restored = load_character(&conn, imported[0]).unwrap().unwrap();
        assert_eq!(restored.memory_tier, "grudging");
        assert_eq!(character_detail(&restored)["memory_tier"], "grudging");
        assert_eq!(character_list_item(&conn, &restored)["memory_tier"], "grudging");
        let legacy = json!({"app": "tazai", "backup_version": 1,
                            "characters": [{"name": "旧角色"}]});
        let (imported, _, _) =
            import_backup_value(&mut conn, &legacy, "merge", &db).unwrap();
        assert_eq!(load_character(&conn, imported[0]).unwrap().unwrap().memory_tier,
                   "balanced");
        let bad = json!({"app": "tazai", "backup_version": 1,
                         "characters": [{"name": "甲", "memory_tier": "turbo"}]});
        assert!(validate_backup_value(&bad, "merge").is_err());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn v032_topic_likes_emoji_and_backup_key() {
        // 同服务商：/v1 有无等价，不同家不等。
        assert!(same_provider("https://api.deepseek.com/v1",
                              "https://api.deepseek.com"));
        assert!(!same_provider("https://api.deepseek.com/v1",
                               "https://api.openai.com/v1"));
        let dir = std::env::temp_dir()
            .join(format!("tazai-v032-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let db = dir.join("tazai.db");
        crate::db::init_db(&db).unwrap();
        let mut conn = open_conn(&db).unwrap();
        conn.execute(
            "INSERT INTO characters(name,summary,likes,created_at) \
             VALUES('蒋娜','开朗活泼，爱笑','猫、茶、旧电影、散步','t')",
            []).unwrap();
        let cid = conn.last_insert_rowid();
        let c = load_character(&conn, cid).unwrap().unwrap();
        assert_eq!(c.likes, "猫、茶、旧电影、散步");
        assert_eq!(character_detail(&c)["likes"], "猫、茶、旧电影、散步");
        // emoji：开朗明显多发。
        assert!(emoji_guidance(&c).contains("三四成") || emoji_guidance(&c).contains("两三成"));
        // 话题冷却：猫茶聊透先放一放，旧电影/散步可带。
        let recent: Vec<String> = vec![
            "楼下那只橘猫又蹭我".into(), "猫在窗台睡觉".into(),
            "刚泡了杯茶".into(), "这茶挺香".into(), "猫和茶都齐了".into(),
        ];
        let guide = topic_guidance(&c, &recent);
        assert!(guide.contains("先放一放"), "{guide}");
        assert!(guide.contains("旧电影"), "{guide}");
        assert!(guide.contains("不是剧本"), "{guide}");
        // 喜好备份往返。
        let (exported, _) = export_character_json(&conn, &db, cid).unwrap().unwrap();
        assert_eq!(exported["likes"], "猫、茶、旧电影、散步");
        // 密钥：引导 DeepSeek+/v1 已填，导入旧备份默认配置无 /v1，
        // 合并保留本机配置且备份主用搬到密钥，不再要重填。
        conn.execute("DELETE FROM model_profiles", []).unwrap();
        conn.execute(
            "INSERT INTO model_profiles(name,base_url,api_key,model,is_primary,created_at,updated_at) \
             VALUES('DeepSeek','https://api.deepseek.com/v1','sk-local','deepseek-flash',1,'t','t')",
            []).unwrap();
        let backup = json!({"app":"tazai","backup_version":1,
            "characters":[{"name":"备份角色"}],
            "model_profiles":[{"name":"默认配置",
                "base_url":"https://api.deepseek.com",
                "model":"deepseek-flash","is_primary":true}]});
        import_backup_value(&mut conn, &backup, "merge", &db).unwrap();
        let profiles = load_model_profiles(&conn);
        assert!(profiles.iter().any(|p| p.name == "DeepSeek"
            && p.api_key == "sk-local"), "合并保留本机配置");
        assert!(profiles.iter().filter(|p| p.is_primary)
            .all(|p| !p.api_key.trim().is_empty()), "主用有密钥");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn character_markdown_signature_initial_020() {
        // 角色包混合格式：人设/世界书/初始记忆写 MD，manifest 引用；
        // checksums 覆盖 MD；签名覆盖 MD 指纹，改 MD 检出 mismatch。
        use ed25519_dalek::{Signer, SigningKey};
        let persona_md = "# 日常人设\n\n性格明快，做事利落。\n";
        let memories_md = "# 初始记忆\n\n## 第一次见面\n- importance: 5\n\n她记得对方买了海盐可颂。\n\n## 面团\n\n她养了一只叫面团的猫。\n";
        let mut manifest = json!({
            "format": "chaoshou-extension", "format_version": 1,
            "package_type": "character", "package_id": "pkg-020-md",
            "character": {"name": "小满", "gender": "女", "age": 25,
                "summary": "面包房姑娘", "avatar": null},
            "markdown": [
                {"type": "daily_persona", "file": "persona.md"},
                {"type": "initial_memories", "file": "memories.md"}
            ],
            "theater": {"openings": [{"title": "初见", "content": "你好。",
                                      "level": "L0"}]},
            "world_book": [],
            "core_anchors": [{"category": "性格",
                "source_field": "daily_persona", "text": "性格明快"}],
            "source": {"sha256": "src020", "original_creation": false}
        });
        let fingerprints = vec![
            ("persona.md".to_string(), sha256_hex(persona_md.as_bytes())),
            ("memories.md".to_string(), sha256_hex(memories_md.as_bytes())),
        ];
        let key = SigningKey::from_bytes(&[9u8; 32]);
        let payload = crate::plugins::signature_payload(&manifest, &fingerprints);
        manifest["signature"] = json!({
            "algorithm": "ed25519", "author": "工具作者",
            "public_key": base64_encode(key.verifying_key().as_bytes()),
            "signature": base64_encode(&key.sign(&payload).to_bytes()),
        });
        let raw = manifest.to_string();
        let body = json!({
            "manifest_raw": raw,
            "checksums": {"algorithm": "SHA-256", "files": {
                "manifest.json": sha256_hex(raw.as_bytes()),
                "persona.md": sha256_hex(persona_md.as_bytes()),
                "memories.md": sha256_hex(memories_md.as_bytes()),
            }},
            "markdown_files": [
                {"path": "persona.md", "content": persona_md},
                {"path": "memories.md", "content": memories_md},
            ]
        });
        let (m, _) = validate_character_extension(&body).unwrap();
        assert_eq!(m["daily_persona"]["text"], "性格明快，做事利落。");
        assert_eq!(m["character"]["initial_memories"].as_array().unwrap().len(), 2);
        assert_eq!(m["character"]["initial_memories"][0]["importance"], 5);
        assert_eq!(m["signature_status"], "verified");
        assert_eq!(m["signature_author"], "工具作者");
        // MD 被改且 checksums 跟着改：指纹关过了，签名关检出 mismatch。
        let tampered_md = memories_md.replace("海盐可颂", "白吐司");
        let mut bad = body.clone();
        bad["markdown_files"][1]["content"] = json!(tampered_md);
        bad["checksums"]["files"]["memories.md"] =
            json!(sha256_hex(tampered_md.as_bytes()));
        let (m, _) = validate_character_extension(&bad).unwrap();
        assert_eq!(m["signature_status"], "mismatch");
        // checksums 没覆盖 MD：整包拒绝。
        let mut no_cover = body.clone();
        no_cover["checksums"]["files"].as_object_mut().unwrap()
            .remove("memories.md");
        assert!(validate_character_extension(&no_cover).is_err());
        // 初始记忆超限整包拒绝。
        let mut over = manifest.clone();
        over["markdown"] = json!([{"type": "daily_persona", "file": "persona.md"}]);
        over["character"]["initial_memories"] = json!(
            (0..51).map(|i| json!({"content": format!("记忆{i}")}))
                .collect::<Vec<_>>());
        let raw2 = over.to_string();
        let body2 = json!({
            "manifest_raw": raw2,
            "checksums": {"algorithm": "SHA-256", "files": {
                "manifest.json": sha256_hex(raw2.as_bytes()),
                "persona.md": sha256_hex(persona_md.as_bytes()),
            }},
            "markdown_files": [{"path": "persona.md", "content": persona_md}]
        });
        assert!(validate_character_extension(&body2).is_err());
    }

    #[test]
    fn extension_examples_020_validate() {
        // 0.2.0 新增示例包必须与现行校验对得上。
        for raw in [
            include_str!("../../docs/extensions/示例-规则包.json"),
            include_str!("../../docs/extensions/示例-适用范围-导入时挑人.json"),
        ] {
            let package: Value = serde_json::from_str(raw).unwrap();
            crate::plugins::validate_package(&package).unwrap();
        }
        let package: Value = serde_json::from_str(
            include_str!("../../docs/extensions/示例-MD内容包/plugin.json")).unwrap();
        let files = vec![
            crate::plugins::MarkdownFile {
                path: "world.md".into(),
                content: include_str!("../../docs/extensions/示例-MD内容包/world.md").into(),
            },
            crate::plugins::MarkdownFile {
                path: "rules.md".into(),
                content: include_str!("../../docs/extensions/示例-MD内容包/rules.md").into(),
            },
        ];
        let (manifest, _) =
            crate::plugins::validate_package_with_markdown(&package, &files).unwrap();
        assert_eq!(crate::plugins::content_counts(&manifest)["world_entries"], 2);
        assert_eq!(crate::plugins::content_counts(&manifest)["rules"], 2);
    }

    #[test]
    fn chat_unread_count_seen_and_backup_roundtrip() {
        // 对话未读：只数游标之后 TA 的日常消息；打开聊天推游标清零；
        // 列表项带 unread_count；备份导出/导入游标重映射，未读原样保留。
        let dir = std::env::temp_dir()
            .join(format!("tazai-api-chat-unread-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let db = dir.join("tazai.db");
        crate::db::init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        conn.execute(
            "INSERT INTO characters(name,created_at) VALUES('阿渔','2026-12-28T00:00:00Z')",
            [],
        )
        .unwrap();
        let cid = conn.last_insert_rowid();
        let mut msg_ids = Vec::new();
        for (kind, role, content) in [
            ("daily", "assistant", "第一句"),
            ("daily", "user", "回一句"),
            ("daily", "assistant", "第二句"),
            ("theater", "assistant", "剧场台词不算未读"),
            ("daily", "assistant", "第三句"),
        ] {
            conn.execute(
                "INSERT INTO messages(character_id,kind,msg_type,role,content,level,created_at) \
                 VALUES(?1,?2,'chat',?3,?4,'L0','2026-12-28T00:00:00Z')",
                params![cid, kind, role, content],
            )
            .unwrap();
            msg_ids.push(conn.last_insert_rowid());
        }
        // 无 prefs 行：游标按 0，三条助手日常全未读（剧场/自己不算）。
        assert_eq!(chat_unread_count(&conn, cid), 3);
        // 游标落在第二句：只剩第三句未读，列表项同步输出。
        conn.execute(
            "INSERT INTO character_prefs(character_id,chat_seen_message_id) VALUES(?1,?2)",
            params![cid, msg_ids[2]],
        )
        .unwrap();
        assert_eq!(chat_unread_count(&conn, cid), 1);
        let row = load_character(&conn, cid).unwrap().unwrap();
        assert_eq!(character_list_item(&conn, &row)["unread_count"], 1);
        assert_eq!(prefs_json(&conn, cid)["chat_seen_message_id"], msg_ids[2]);
        // 备份导出带游标；导入新库后按新消息 id 重映射，未读仍为 1。
        let (exported, _) = export_character_json(&conn, &db, cid).unwrap().unwrap();
        assert_eq!(exported["prefs"]["chat_seen_message_id"], msg_ids[2]);
        drop(conn);
        let dir2 = std::env::temp_dir()
            .join(format!("tazai-api-chat-unread-dst-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir2);
        std::fs::create_dir_all(&dir2).unwrap();
        let db2 = dir2.join("tazai.db");
        crate::db::init_db(&db2).unwrap();
        let mut conn2 = open_conn(&db2).unwrap();
        // 先塞一条无关消息让新 id 与旧 id 错开，证明游标真重映射。
        conn2.execute(
            "INSERT INTO characters(name,created_at) VALUES('路人','2026-12-28T00:00:00Z')",
            [],
        )
        .unwrap();
        let other = conn2.last_insert_rowid();
        conn2.execute(
            "INSERT INTO messages(character_id,kind,msg_type,role,content,level,created_at) \
             VALUES(?1,'daily','chat','assistant','占位','L0','2026-12-28T00:00:00Z')",
            [other],
        )
        .unwrap();
        let backup = json!({"app": "tazai", "backup_version": 1, "characters": [exported]});
        let (ids, _, _) = import_backup_value(&mut conn2, &backup, "merge", &db2).unwrap();
        let new_id = ids[0];
        assert_eq!(chat_unread_count(&conn2, new_id), 1);
        let new_cursor: i64 = conn2
            .query_row(
                "SELECT chat_seen_message_id FROM character_prefs WHERE character_id=?1",
                [new_id],
                |r| r.get(0),
            )
            .unwrap();
        let new_second: i64 = conn2
            .query_row(
                "SELECT id FROM messages WHERE character_id=?1 AND content='第二句'",
                [new_id],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(new_cursor, new_second);
        // 打开聊天：游标推到最大 daily，未读清零；再来新消息重新计数。
        let seen = mark_chat_seen(&conn2, new_id).unwrap();
        let max_daily: i64 = conn2
            .query_row(
                "SELECT MAX(id) FROM messages WHERE character_id=?1 AND kind='daily'",
                [new_id],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(seen, max_daily);
        assert_eq!(chat_unread_count(&conn2, new_id), 0);
        conn2.execute(
            "INSERT INTO messages(character_id,kind,msg_type,role,content,level,created_at) \
             VALUES(?1,'daily','chat','assistant','刚主动找你','L0','2026-12-28T01:00:00Z')",
            [new_id],
        )
        .unwrap();
        assert_eq!(chat_unread_count(&conn2, new_id), 1);
        // 备份校验：游标字段类型坏了整份拒绝，数字合法。
        let bad = json!({"app":"tazai","backup_version":1,
            "characters":[{"name":"甲","prefs":{"chat_seen_message_id":"abc"}}]});
        assert!(validate_backup_value(&bad, "merge").is_err());
        let good = json!({"app":"tazai","backup_version":1,
            "characters":[{"name":"甲","prefs":{"chat_seen_message_id":42}}]});
        assert!(validate_backup_value(&good, "merge").is_ok());
    }

    #[test]
    fn v040_tts_providers_backup_and_voice() {
        // 服务商/频率归一与默认口径。
        assert_eq!(normalize_tts_provider("VOLCANO"), "volcano");
        assert_eq!(normalize_tts_provider("unknown"), "volcano");
        assert_eq!(normalize_tts_frequency("many"), "many");
        assert_eq!(normalize_tts_frequency("bad"), "occasional");
        // 地址归一：基址补路径，完整接口原样。
        assert_eq!(tts_endpoint("volcano", ""),
            "https://openspeech.bytedance.com/api/v3/tts/unidirectional");
        assert_eq!(tts_endpoint("fish", "https://api.fish.audio"),
            "https://api.fish.audio/v1/tts");
        assert_eq!(tts_endpoint("minimax", "https://api.minimaxi.com/v1/t2a_v2"),
            "https://api.minimaxi.com/v1/t2a_v2");
        assert_eq!(tts_endpoint("openai", "https://example.com/v1/"),
            "https://example.com/v1/audio/speech");
        // 文本清洗与截断。
        assert_eq!(clean_tts_text("*你好*  #世界\n> 在吗"), "你好 世界 在吗");
        assert_eq!(clean_tts_text(&"字".repeat(1500)).chars().count(), 1000);
        // 火山逐行 base64 拼接与错误 code。
        let ok = "{\"code\":0,\"data\":\"aGk=\"}\n{\"code\":20000000,\"data\":\"IQ==\"}";
        assert_eq!(parse_volcano_tts(ok).unwrap(), b"hi!");
        assert!(parse_volcano_tts("{\"code\":401,\"message\":\"bad key\"}").is_err());
        // MiniMax hex 与错误状态。
        let mm = json!({"data": {"audio": "6869"},
            "base_resp": {"status_code": 0}});
        assert_eq!(parse_minimax_tts(&mm.to_string()).unwrap(), b"hi");
        let mm_bad = json!({"base_resp": {"status_code": 1004,
            "status_msg": "invalid api key"}});
        assert!(parse_minimax_tts(&mm_bad.to_string()).is_err());
        // 错误分类不回显密钥。
        let e = tts_error_message(401, "key sk-secret-123 rejected", "sk-secret-123");
        assert!(e.contains("密钥"), "{e}");
        assert!(!e.contains("sk-secret-123"), "{e}");
        // 设置/备份：密钥只掩码、不进备份；导入不覆盖本机密钥；音色往返。
        let dir = std::env::temp_dir()
            .join(format!("tazai-v040-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let db = dir.join("tazai.db");
        crate::db::init_db(&db).unwrap();
        let mut conn = open_conn(&db).unwrap();
        set_setting(&conn, "tts_provider", "fish").unwrap();
        set_setting(&conn, "tts_api_key", "sk-tts-local").unwrap();
        set_setting(&conn, "tts_frequency", "many").unwrap();
        let sj = settings_json(&conn);
        assert_eq!(sj["tts_provider"], "fish");
        assert_eq!(sj["tts_api_key_set"], true);
        assert!(!sj.to_string().contains("sk-tts-local"));
        conn.execute(
            "INSERT INTO characters(name,voice_id,created_at) \
             VALUES('甲','voice-a','t')", []).unwrap();
        let cid = conn.last_insert_rowid();
        assert_eq!(load_character(&conn, cid).unwrap().unwrap().voice_id,
            "voice-a");
        let (exported, _) = export_character_json(&conn, &db, cid)
            .unwrap().unwrap();
        assert_eq!(exported["voice_id"], "voice-a");
        // 备份导出 settings 白名单在 backup_export 内组装（不含 tts_api_key 键，
        // 由下方导入不覆盖 + settings 掩码共同守住）；此处核对导出角色无密钥。
        assert!(!exported.to_string().contains("sk-tts-local"));
        // 导入混入密钥也不覆盖本机。
        let poisoned = json!({"app": "tazai", "backup_version": 1,
            "characters": [{"name": "乙", "voice_id": "voice-b"}],
            "settings": {"tts_provider": "minimax",
                "tts_api_key": "sk-from-backup"}});
        import_backup_value(&mut conn, &poisoned, "merge", &db).unwrap();
        assert_eq!(get_setting(&conn, "tts_api_key"), "sk-tts-local");
        assert_eq!(get_setting(&conn, "tts_provider"), "minimax");
        let imported_voice: String = conn.query_row(
            "SELECT voice_id FROM characters WHERE name='乙'", [],
            |r| r.get(0)).unwrap();
        assert_eq!(imported_voice, "voice-b");
        let _ = std::fs::remove_dir_all(&dir);
    }

}
