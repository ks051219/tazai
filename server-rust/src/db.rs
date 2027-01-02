//! SQLite 数据层：建表与连接。所有内容表带 level（L0/L1/L2）标签。

use std::io::Write;
use std::path::Path;

use rusqlite::Connection;

pub const DEFAULT_BASE_URL: &str = "https://api.deepseek.com";
pub const DEFAULT_MODEL: &str = "deepseek-flash";
/// 已停用的旧默认模型名：旧库/旧备份里出现时迁移为 DEFAULT_MODEL，
/// 用户改过的其它模型名不覆盖。
pub const LEGACY_MODEL: &str = "deepseek-chat";

/// 模型名归一：空 -> 默认；旧默认 deepseek-chat -> deepseek-flash；其它原样。
pub fn normalize_model(model: &str) -> String {
    let m = model.trim();
    if m.is_empty() || m == LEGACY_MODEL {
        DEFAULT_MODEL.to_string()
    } else {
        m.to_string()
    }
}

/// 接口地址归一：空 -> 默认；去尾部斜杠。
pub fn normalize_base_url(base_url: &str) -> String {
    let b = base_url.trim().trim_end_matches('/');
    if b.is_empty() {
        DEFAULT_BASE_URL.to_string()
    } else {
        b.to_string()
    }
}

pub fn now_iso() -> String {
    chrono::Utc::now().to_rfc3339_opts(chrono::SecondsFormat::Millis, true)
}


// ---------- 运行日志（0.0.15）：应用内可查看/导出 ----------
//
// 落盘到库同目录 logs/tazai.log，单文件 512KB 轮转（保留一份 .log.1）。
// 写入前统一脱敏：密钥类字段/令牌一律抹掉，content/message/text/prompt
// 等疑似聊天内容字段的值也不落盘；level/event 做白名单清洗防日志注入。
// 调用方同样只记事件、计数、id 与错误类别，不记聊天原文与密钥。

const LOG_MAX_BYTES: u64 = 512 * 1024;
static LOG_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

pub fn log_path(db_path: &Path) -> std::path::PathBuf {
    db_path
        .parent()
        .map(|p| p.join("logs").join("tazai.log"))
        .unwrap_or_else(|| std::path::PathBuf::from("tazai.log"))
}

fn rotated_log_path(db_path: &Path) -> std::path::PathBuf {
    log_path(db_path).with_extension("log.1")
}

/// 日志脱敏：密钥/令牌/聊天内容字段的值替换为 [已脱敏]。
fn redact_log_text(text: &str) -> String {
    use std::sync::OnceLock;
    static PATTERNS: OnceLock<Vec<(regex::Regex, &'static str)>> = OnceLock::new();
    let patterns = PATTERNS.get_or_init(|| {
        [
            // Bearer 令牌先处理，免得 Authorization: Bearer xxx 只抹掉 Bearer
            (r"(?i)\bbearer\s+[^\s,;]+", "Bearer [已脱敏]"),
            // api_key=xxx / "token": "xxx" / password: xxx 等键值对
            (
                r#"(?i)\b(api[_-]?key|access[_-]?token|auth[_-]?token|token|secret|password|passwd|authorization)\b(\s*[:=]\s*|\s+)("[^"]*"|'[^']*'|[^\s,;]+)"#,
                "$1=[已脱敏]",
            ),
            // sk- 开头的常见密钥形态
            (r"\bsk-[A-Za-z0-9][A-Za-z0-9_-]{7,}", "[已脱敏]"),
            // URL 查询串里的密钥参数
            (
                r"(?i)([?&](?:api[_-]?key|access[_-]?token|token|key)=)[^&\s]+",
                "${1}[已脱敏]",
            ),
            // 疑似聊天内容字段：content/message/text/prompt/reply 的值不落盘
            (
                r#"(?i)\b(content|message|text|prompt|reply)\b(\s*[:=]\s*)("[^"]*"|'[^']*'|[^\s,;]+)"#,
                "$1=[已脱敏]",
            ),
        ]
        .into_iter()
        .filter_map(|(pat, rep)| regex::Regex::new(pat).ok().map(|re| (re, rep)))
        .collect()
    });
    let mut out = text.to_string();
    for (re, rep) in patterns {
        out = re.replace_all(&out, *rep).into_owned();
    }
    out
}

fn sanitize_log_level(level: &str) -> &'static str {
    match level.trim().to_ascii_uppercase().as_str() {
        "DEBUG" => "DEBUG",
        "WARN" | "WARNING" => "WARN",
        "ERROR" => "ERROR",
        _ => "INFO",
    }
}

fn sanitize_log_event(event: &str) -> String {
    let clean: String = event
        .chars()
        .take_while(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-'))
        .take(64)
        .collect();
    if clean.is_empty() {
        "app".to_string()
    } else {
        clean
    }
}

/// 持锁状态下写一行日志（app_log/clear_logs 共用，避免轮转竞态）。
fn write_log_line(db_path: &Path, level: &str, event: &str, message: &str) {
    let path = log_path(db_path);
    if let Some(parent) = path.parent() {
        if let Err(e) = std::fs::create_dir_all(parent) {
            eprintln!("tazai-db: create log dir failed: {e}");
            return;
        }
    }
    let clean: String = redact_log_text(message)
        .replace(['\n', '\r'], " ")
        .chars()
        .take(1000)
        .collect();
    let line = format!(
        "{} [{}] {} {}\n",
        now_iso(),
        sanitize_log_level(level),
        sanitize_log_event(event),
        clean
    );
    // 512KB 轮转：写这一行会超限就先把当前文件挪成 .log.1（覆盖更旧一份）。
    let current_len = std::fs::metadata(&path).map(|m| m.len()).unwrap_or(0);
    if current_len > 0 && current_len + line.len() as u64 > LOG_MAX_BYTES {
        if let Err(e) = std::fs::rename(&path, rotated_log_path(db_path)) {
            eprintln!("tazai-db: log rotation failed: {e}");
        }
    }
    match std::fs::OpenOptions::new().create(true).append(true).open(&path) {
        Ok(mut f) => {
            if let Err(e) = f.write_all(line.as_bytes()) {
                eprintln!("tazai-db: log write failed: {e}");
            }
        }
        Err(e) => eprintln!("tazai-db: log open failed: {e}"),
    }
}

pub fn app_log(db_path: &Path, level: &str, event: &str, message: &str) {
    // 日志降噪：同事件同内容 60 秒内只记一条（高频 INFO 刷屏去重）；
    // ERROR 不去重，错误一条不丢。
    if sanitize_log_level(level) != "ERROR" {
        use std::collections::HashMap;
        use std::sync::OnceLock;
        static RECENT: OnceLock<std::sync::Mutex<HashMap<String, std::time::Instant>>> =
            OnceLock::new();
        let key = format!("{event}\u{1}{message}");
        let now = std::time::Instant::now();
        let mut recent = RECENT
            .get_or_init(|| std::sync::Mutex::new(HashMap::new()))
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        recent.retain(|_, t| now.duration_since(*t).as_secs() < 60);
        if recent.contains_key(&key) {
            return;
        }
        recent.insert(key, now);
    }
    let _guard = LOG_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    write_log_line(db_path, level, event, message);
}

pub fn read_logs(db_path: &Path) -> String {
    let mut out = String::new();
    for p in [rotated_log_path(db_path), log_path(db_path)] {
        // 容错读：文件尾部半截/坏字节不让整份日志读不出来。
        if let Ok(bytes) = std::fs::read(p) {
            out.push_str(&String::from_utf8_lossy(&bytes));
        }
    }
    if out.is_empty() {
        "暂无日志。\n".into()
    } else {
        out
    }
}

pub fn clear_logs(db_path: &Path) {
    let _guard = LOG_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let _ = std::fs::remove_file(log_path(db_path));
    let _ = std::fs::remove_file(rotated_log_path(db_path));
    write_log_line(db_path, "INFO", "logs", "日志已清空");
}

pub fn open_conn(db_path: &Path) -> Result<Connection, String> {
    let conn = Connection::open(db_path).map_err(|e| e.to_string())?;
    // busy_timeout：每请求新建连接，聊天落库与后台提取/日记/主动消息
    // 并发写时等锁最多 5 秒，而不是立刻 SQLITE_BUSY 丢消息（M3）。
    conn.execute_batch(
        "PRAGMA journal_mode=WAL; PRAGMA foreign_keys=ON; PRAGMA busy_timeout=5000;",
    )
    .map_err(|e| e.to_string())?;
    Ok(conn)
}

// ---------- 0.0.13 数据安全：启动备份 + 空库自动恢复 ----------
//
// 背景：0.0.12 覆盖安装后出现旧角色全没（迁移代码无 DELETE characters，
// 原因未明，可能是数据被清/库被替换）。从本版起每次启动、跑任何迁移之前：
// 1) WAL checkpoint 成功后才把当前库复制到同目录 backups/，保留最近 5 份；
//    checkpoint 失败只记日志，绝不继续快照/恢复（复制出来的会缺 WAL 数据）；
// 2) 若当前库确切读出角色数为 0 而某份备份里有角色，自动用最新一份
//    有角色的备份恢复，空库先另存副本不直接丢弃；角色数读不出（None，
//    表不存在/损坏/打不开）绝不当成 0 去覆盖，恢复也不删 -wal/-shm；
// 3) 用户自己删光全部角色时 delete 接口会置 settings.intentionally_emptied=1，
//    此时不自动恢复，免得删掉的角色重启后又回来；库里重新有角色后该标记清除。
// 全程 best-effort：备份/恢复失败只打日志，绝不挡住应用启动。

/// 自动备份保留份数。
const BACKUP_KEEP: usize = 5;
const BACKUP_PREFIX: &str = "tazai-backup-";
const EMPTY_PRESERVED_PREFIX: &str = "tazai-empty-preserved-";
pub const INTENTIONALLY_EMPTIED_KEY: &str = "intentionally_emptied";

fn backup_dir(db_path: &Path) -> std::path::PathBuf {
    db_path
        .parent()
        .map(|p| p.join("backups"))
        .unwrap_or_else(|| std::path::PathBuf::from("backups"))
}

fn backup_stamp() -> String {
    let now = chrono::Utc::now();
    format!(
        "{}-{:03}",
        now.format("%Y%m%d-%H%M%S"),
        now.timestamp_subsec_millis()
    )
}

/// 在 dir 里找一个不重名的目标路径：<prefix><stamp>.db，撞名加 -1、-2……
fn unique_backup_path(dir: &Path, prefix: &str, stamp: &str) -> std::path::PathBuf {
    let first = dir.join(format!("{prefix}{stamp}.db"));
    if !first.exists() {
        return first;
    }
    for n in 1.. {
        let candidate = dir.join(format!("{prefix}{stamp}-{n}.db"));
        if !candidate.exists() {
            return candidate;
        }
    }
    unreachable!()
}

/// 先复制到同目录 .tmp、fsync 后再 rename，避免半截文件被当成
/// 可用备份/正式库，也避免断电后 rename 已生效但数据还没落盘。
/// rename 后再尽力 fsync 目录（部分文件系统不支持，失败忽略）。
fn copy_atomic(src: &Path, dst: &Path) -> std::io::Result<()> {
    let tmp = dst.with_file_name(format!(
        "{}.tmp",
        dst.file_name().unwrap_or_default().to_string_lossy()
    ));
    let result = (|| -> std::io::Result<()> {
        let mut input = std::fs::File::open(src)?;
        let mut output = std::fs::OpenOptions::new()
            .write(true)
            .create(true)
            .truncate(true)
            .open(&tmp)?;
        std::io::copy(&mut input, &mut output)?;
        // 保留源文件权限（原 fs::copy 的行为），再刷盘后才 rename。
        output.set_permissions(input.metadata()?.permissions())?;
        output.sync_all()?;
        drop(output);
        std::fs::rename(&tmp, dst)?;
        if let Some(parent) = dst.parent() {
            if let Ok(dir) = std::fs::File::open(parent) {
                let _ = dir.sync_all();
            }
        }
        Ok(())
    })();
    if result.is_err() {
        let _ = std::fs::remove_file(&tmp);
    }
    result
}

fn wal_sidecar_path(db_path: &Path) -> std::path::PathBuf {
    db_path.with_file_name(format!(
        "{}-wal",
        db_path.file_name().unwrap_or_default().to_string_lossy()
    ))
}

/// 把 WAL 里的已提交数据刷回主库文件，复制出来的才是完整一份。
/// 成功才返回 Ok：busy（有连接占用没刷完）、执行出错、或刷完后 -wal
/// 仍有数据，都算失败，调用方不得继续快照/恢复。
fn checkpoint_wal(db_path: &Path) -> Result<(), String> {
    let conn = Connection::open(db_path).map_err(|e| format!("打开库失败：{e}"))?;
    let (busy, _log_frames, _checkpointed): (i64, i64, i64) = conn
        .query_row("PRAGMA wal_checkpoint(TRUNCATE)", [], |r| {
            Ok((r.get(0)?, r.get(1)?, r.get(2)?))
        })
        .map_err(|e| format!("wal_checkpoint 执行失败：{e}"))?;
    drop(conn);
    if busy != 0 {
        return Err("wal_checkpoint 被占用（busy），WAL 未刷完".to_string());
    }
    let wal_len = std::fs::metadata(wal_sidecar_path(db_path))
        .map(|m| m.len())
        .unwrap_or(0);
    if wal_len > 0 {
        return Err(format!("checkpoint 后 -wal 仍有 {wal_len} 字节未刷回"));
    }
    Ok(())
}

/// 只读数角色数；表不存在/文件损坏/打不开都返回 None（区别于确切的 0）。
fn character_count(path: &Path) -> Option<i64> {
    let conn = Connection::open_with_flags(
        path,
        rusqlite::OpenFlags::SQLITE_OPEN_READ_ONLY,
    )
    .ok()?;
    let has_table: bool = conn
        .prepare("SELECT 1 FROM sqlite_master WHERE type='table' AND name='characters'")
        .and_then(|mut s| s.exists([]))
        .unwrap_or(false);
    if !has_table {
        return None;
    }
    conn.query_row("SELECT COUNT(*) FROM characters", [], |r| r.get(0))
        .ok()
}

/// 「用户主动删光」标记：Some(true/false)=确切读出，None=读不出
/// （settings 表不存在/损坏等），读不出时不自动恢复，免得把用户
/// 主动删掉的角色带回来。
fn intentionally_emptied(db_path: &Path) -> Option<bool> {
    let conn = Connection::open_with_flags(
        db_path,
        rusqlite::OpenFlags::SQLITE_OPEN_READ_ONLY,
    )
    .ok()?;
    let has_table: bool = conn
        .prepare("SELECT 1 FROM sqlite_master WHERE type='table' AND name='settings'")
        .and_then(|mut s| s.exists([]))
        .ok()?;
    if !has_table {
        return None;
    }
    let value: Option<Option<String>> = conn
        .query_row(
            "SELECT CAST(value AS TEXT) FROM settings WHERE key=?1",
            [INTENTIONALLY_EMPTIED_KEY],
            |r| r.get(0),
        )
        .map(Some)
        .or_else(|e| match e {
            rusqlite::Error::QueryReturnedNoRows => Ok(None),
            other => Err(other),
        })
        .ok()?;
    Some(value.flatten().as_deref() == Some("1"))
}

/// backups/ 里的自动备份，最新在前（按修改时间，名字兜底排序）。
fn list_backups(dir: &Path) -> Vec<std::path::PathBuf> {
    let mut files: Vec<(std::time::SystemTime, String, std::path::PathBuf)> =
        match std::fs::read_dir(dir) {
            Ok(entries) => entries
                .filter_map(|e| e.ok())
                .map(|e| e.path())
                .filter(|p| {
                    p.file_name()
                        .map(|n| {
                            let n = n.to_string_lossy();
                            n.starts_with(BACKUP_PREFIX) && n.ends_with(".db")
                        })
                        .unwrap_or(false)
                })
                .map(|p| {
                    let mtime = p
                        .metadata()
                        .and_then(|m| m.modified())
                        .unwrap_or(std::time::SystemTime::UNIX_EPOCH);
                    let name = p
                        .file_name()
                        .map(|n| n.to_string_lossy().into_owned())
                        .unwrap_or_default();
                    (mtime, name, p)
                })
                .collect(),
            Err(_) => Vec::new(),
        };
    files.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| b.1.cmp(&a.1)));
    files.into_iter().map(|(_, _, p)| p).collect()
}

/// 只留最近 BACKUP_KEEP 份；若留下的全是确切空库，再额外保住最新一份
/// 有角色的，免得空库备份把最后一份有数据的轮换掉。
/// 角色数读不出（None）的备份绝不删——读不出不等于没数据。
fn prune_backups(db_path: &Path, dir: &Path) {
    let backups = list_backups(dir);
    if backups.len() <= BACKUP_KEEP {
        return;
    }
    let kept_may_have_characters = backups[..BACKUP_KEEP]
        .iter()
        .any(|p| character_count(p) != Some(0));
    let mut spared_one = kept_may_have_characters;
    for old in &backups[BACKUP_KEEP..] {
        match character_count(old) {
            None => {
                app_log(
                    db_path,
                    "WARN",
                    "backup.prune",
                    &format!(
                        "备份 {} 角色数读不出，保留不删",
                        old.file_name().unwrap_or_default().to_string_lossy()
                    ),
                );
                continue;
            }
            Some(n) if n > 0 && !spared_one => {
                spared_one = true;
                continue;
            }
            _ => {}
        }
        if let Err(e) = std::fs::remove_file(old) {
            app_log(
                db_path,
                "ERROR",
                "backup.prune",
                &format!(
                    "删除旧备份 {} 失败：{e}",
                    old.file_name().unwrap_or_default().to_string_lossy()
                ),
            );
        }
    }
}

/// init_db 迁移前调用：备份当前库，必要时从备份恢复。失败只打日志。
fn safeguard_db(db_path: &Path) {
    let Ok(meta) = std::fs::metadata(db_path) else {
        return; // 全新安装，还没有库文件
    };
    if meta.len() == 0 {
        return;
    }
    // checkpoint 失败：主库文件可能缺 WAL 里的数据，快照/恢复都不能做，
    // 只记日志就走，绝不拿不完整的副本覆盖或轮换掉旧备份。
    if let Err(e) = checkpoint_wal(db_path) {
        app_log(
            db_path,
            "ERROR",
            "db.checkpoint",
            &format!("WAL checkpoint 失败（{e}），本次启动不做快照也不自动恢复"),
        );
        return;
    }
    let dir = backup_dir(db_path);
    if let Err(e) = std::fs::create_dir_all(&dir) {
        app_log(
            db_path,
            "ERROR",
            "backup.snapshot",
            &format!("创建备份目录失败：{e}，本次启动不做快照也不自动恢复"),
        );
        return;
    }
    let stamp = backup_stamp();
    let snapshot = unique_backup_path(&dir, BACKUP_PREFIX, &stamp);
    let snapshot_ok = match copy_atomic(db_path, &snapshot) {
        Ok(()) => true,
        Err(e) => {
            app_log(
                db_path,
                "ERROR",
                "backup.snapshot",
                &format!("迁移前快照失败：{e}"),
            );
            false
        }
    };
    // 只有确切读出当前库为 0 个角色、且确切不是用户主动删光时，
    // 才从最新一份有角色的备份自动恢复。读不出（None）绝不覆盖。
    let current = character_count(db_path);
    match current {
        None => {
            app_log(
                db_path,
                "ERROR",
                "backup.restore",
                "当前库角色数读不出（表不存在或库损坏），不自动恢复以免覆盖现有数据",
            );
        }
        Some(0) => match intentionally_emptied(db_path) {
            Some(true) => {
                app_log(
                    db_path,
                    "INFO",
                    "backup.restore",
                    "当前库为空且是用户主动删光，不自动恢复",
                );
            }
            None => {
                app_log(
                    db_path,
                    "ERROR",
                    "backup.restore",
                    "当前库为空但删光标记读不出，不自动恢复以免把已删角色带回来",
                );
            }
            Some(false) => {
                if let Some(source) = list_backups(&dir)
                    .into_iter()
                    .find(|p| matches!(character_count(p), Some(n) if n > 0))
                {
                    restore_from_backup(db_path, &dir, &stamp, &source);
                }
            }
        },
        Some(_) => {}
    }
    // 快照没成功或当前库读不出时不轮换旧备份，免得把能救命的副本删掉。
    if snapshot_ok && current.is_some() {
        prune_backups(db_path, &dir);
    }
}

/// 从自动备份恢复当前库。调用前已确认：checkpoint 成功、当前库确切
/// 为 0 个角色、不是用户主动删光。空库先另存副本，另存失败就不恢复；
/// 不删除 -wal/-shm（checkpoint 已确认 WAL 刷空，删它们只会抹数据）。
fn restore_from_backup(db_path: &Path, dir: &Path, stamp: &str, source: &Path) {
    let source_name = source
        .file_name()
        .unwrap_or_default()
        .to_string_lossy()
        .into_owned();
    let preserved = unique_backup_path(dir, EMPTY_PRESERVED_PREFIX, stamp);
    if let Err(e) = copy_atomic(db_path, &preserved) {
        app_log(
            db_path,
            "ERROR",
            "backup.restore",
            &format!("空库副本另存失败（{e}），取消自动恢复"),
        );
        return;
    }
    let wal_len = std::fs::metadata(wal_sidecar_path(db_path))
        .map(|m| m.len())
        .unwrap_or(0);
    if wal_len > 0 {
        app_log(
            db_path,
            "ERROR",
            "backup.restore",
            &format!("-wal 仍有 {wal_len} 字节未刷回，取消自动恢复且不删除 WAL"),
        );
        return;
    }
    match copy_atomic(source, db_path) {
        Ok(()) => match character_count(db_path) {
            Some(n) if n > 0 => app_log(
                db_path,
                "WARN",
                "backup.restore",
                &format!("当前库确切为空，已从自动备份 {source_name} 恢复 {n} 位角色，空库副本已另存"),
            ),
            other => app_log(
                db_path,
                "ERROR",
                "backup.restore",
                &format!(
                    "已从自动备份 {source_name} 复制恢复，但恢复后角色数校验异常：{other:?}"
                ),
            ),
        },
        Err(e) => app_log(
            db_path,
            "ERROR",
            "backup.restore",
            &format!("从自动备份 {source_name} 恢复失败：{e}"),
        ),
    }
}

const SCHEMA: &str = "
CREATE TABLE IF NOT EXISTS characters (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    name TEXT NOT NULL,
    age INTEGER,
    summary TEXT NOT NULL DEFAULT '',
    description TEXT NOT NULL DEFAULT '',
    avatar_path TEXT NOT NULL DEFAULT '',
    relationship TEXT NOT NULL DEFAULT '陌生人',
    gender TEXT NOT NULL DEFAULT '',
    source TEXT NOT NULL DEFAULT 'manual',
    theater_opening TEXT NOT NULL DEFAULT '',
    alternate_greetings TEXT NOT NULL DEFAULT '[]',
    card_system_prompt TEXT NOT NULL DEFAULT '',
    card_post_history TEXT NOT NULL DEFAULT '',
    card_system_prompt_original TEXT NOT NULL DEFAULT '',
    card_post_history_original TEXT NOT NULL DEFAULT '',
    theater_prompt TEXT NOT NULL DEFAULT '',
    met_date TEXT NOT NULL DEFAULT '',
    use_card_system_prompt INTEGER NOT NULL DEFAULT 0,
    use_card_post_history INTEGER NOT NULL DEFAULT 0,
    city TEXT NOT NULL DEFAULT '',
    mode TEXT NOT NULL DEFAULT 'long',
    mode_switches TEXT NOT NULL DEFAULT '',
    memory_tier TEXT NOT NULL DEFAULT 'balanced',
    likes TEXT NOT NULL DEFAULT '',
    voice_id TEXT NOT NULL DEFAULT '',
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS relationships (
    character_id INTEGER PRIMARY KEY REFERENCES characters(id) ON DELETE CASCADE,
    closeness REAL NOT NULL DEFAULT 0.05,
    trust REAL NOT NULL DEFAULT 0.05,
    initiative REAL NOT NULL DEFAULT 0.10,
    address_term TEXT NOT NULL DEFAULT '你',
    address_term_manual INTEGER NOT NULL DEFAULT 0,
    address_terms_by_stage TEXT NOT NULL DEFAULT '[]',
    level TEXT NOT NULL DEFAULT 'L0' CHECK (level IN ('L0','L1','L2')),
    last_extract_msg_id INTEGER NOT NULL DEFAULT 0,
    turns_since_extract INTEGER NOT NULL DEFAULT 0,
    unlocked_stage INTEGER NOT NULL DEFAULT -1,
    emotion_value REAL NOT NULL DEFAULT 0,
    emotion_reason TEXT NOT NULL DEFAULT '',
    emotion_updated_at TEXT NOT NULL DEFAULT ''
);
CREATE TABLE IF NOT EXISTS theater_sessions (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    character_id INTEGER NOT NULL REFERENCES characters(id) ON DELETE CASCADE,
    title TEXT NOT NULL DEFAULT '',
    scene_prompt TEXT NOT NULL DEFAULT '',
    level TEXT NOT NULL DEFAULT 'L0' CHECK (level IN ('L0','L1','L2')),
    status TEXT NOT NULL DEFAULT 'active' CHECK (status IN ('active','ended')),
    persona_name TEXT NOT NULL DEFAULT '',
    persona_desc TEXT NOT NULL DEFAULT '',
    persona_gender TEXT NOT NULL DEFAULT '',
    persona_pronoun TEXT NOT NULL DEFAULT '',
    summary TEXT NOT NULL DEFAULT '',
    summary_upto_id INTEGER NOT NULL DEFAULT 0,
    scene_id TEXT NOT NULL DEFAULT '',
    plugin_id TEXT NOT NULL DEFAULT '',
    chapter INTEGER NOT NULL DEFAULT 0,
    goal TEXT NOT NULL DEFAULT '',
    end_condition TEXT NOT NULL DEFAULT '',
    flags_json TEXT NOT NULL DEFAULT '[]',
    completed INTEGER NOT NULL DEFAULT 0,
    settlement_json TEXT NOT NULL DEFAULT '',
    image_path TEXT NOT NULL DEFAULT '',
    created_at TEXT NOT NULL,
    ended_at TEXT
);
CREATE TABLE IF NOT EXISTS theater_personas (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    name TEXT NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    gender TEXT NOT NULL DEFAULT '',
    pronoun TEXT NOT NULL DEFAULT '',
    created_at TEXT NOT NULL DEFAULT '',
    last_used_at TEXT NOT NULL DEFAULT '',
    bound_character_id INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS memories (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    character_id INTEGER NOT NULL REFERENCES characters(id) ON DELETE CASCADE,
    content TEXT NOT NULL,
    importance REAL NOT NULL DEFAULT 0.5,
    strength REAL NOT NULL DEFAULT 0.8,
    level TEXT NOT NULL DEFAULT 'L0' CHECK (level IN ('L0','L1','L2')),
    last_touched TEXT NOT NULL,
    created_at TEXT NOT NULL,
    source TEXT NOT NULL DEFAULT ''
);
CREATE TABLE IF NOT EXISTS messages (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    character_id INTEGER NOT NULL REFERENCES characters(id) ON DELETE CASCADE,
    kind TEXT NOT NULL DEFAULT 'daily' CHECK (kind IN ('daily','theater')),
    msg_type TEXT NOT NULL DEFAULT 'chat' CHECK (msg_type IN ('chat','opening')),
    role TEXT NOT NULL CHECK (role IN ('user','assistant','system')),
    content TEXT NOT NULL,
    level TEXT NOT NULL DEFAULT 'L0' CHECK (level IN ('L0','L1','L2')),
    session_id INTEGER REFERENCES theater_sessions(id) ON DELETE SET NULL,
    status_json TEXT,
    quote_content TEXT NOT NULL DEFAULT '',
    quote_role TEXT NOT NULL DEFAULT '',
    choices_json TEXT NOT NULL DEFAULT '',
    client_msg_id TEXT NOT NULL DEFAULT '',
    reply_to_user_message_id INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS diaries (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    character_id INTEGER NOT NULL REFERENCES characters(id) ON DELETE CASCADE,
    content TEXT NOT NULL,
    level TEXT NOT NULL DEFAULT 'L0' CHECK (level IN ('L0','L1','L2')),
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS world_entries (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    character_id INTEGER NOT NULL REFERENCES characters(id) ON DELETE CASCADE,
    keywords TEXT NOT NULL DEFAULT '',
    content TEXT NOT NULL,
    level TEXT NOT NULL DEFAULT 'L0' CHECK (level IN ('L0','L1','L2')),
    enabled INTEGER NOT NULL DEFAULT 1,
    secondary_keywords TEXT NOT NULL DEFAULT '',
    is_constant INTEGER NOT NULL DEFAULT 0,
    probability REAL NOT NULL DEFAULT 100,
    depth INTEGER NOT NULL DEFAULT 4
);
CREATE TABLE IF NOT EXISTS settings (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL DEFAULT ''
);
CREATE TABLE IF NOT EXISTS model_profiles (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    name TEXT NOT NULL DEFAULT '',
    base_url TEXT NOT NULL DEFAULT '',
    api_key TEXT NOT NULL DEFAULT '',
    model TEXT NOT NULL DEFAULT '',
    is_primary INTEGER NOT NULL DEFAULT 0,
    is_fallback INTEGER NOT NULL DEFAULT 0,
    is_background INTEGER NOT NULL DEFAULT 0,
    thinking_mode TEXT NOT NULL DEFAULT 'off',
    temperature REAL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS theater_user_scenes (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    override_key TEXT NOT NULL DEFAULT '',
    title TEXT NOT NULL DEFAULT '',
    subtitle TEXT NOT NULL DEFAULT '',
    scene_prompt TEXT NOT NULL DEFAULT '',
    level TEXT NOT NULL DEFAULT 'L0' CHECK (level IN ('L0','L1','L2')),
    min_stage INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL DEFAULT '',
    updated_at TEXT NOT NULL DEFAULT ''
);
CREATE TABLE IF NOT EXISTS character_prefs (
    character_id INTEGER PRIMARY KEY REFERENCES characters(id) ON DELETE CASCADE,
    theater_level_enabled INTEGER NOT NULL DEFAULT 0,
    proactive_freq TEXT NOT NULL DEFAULT 'normal',
    last_proactive_at TEXT,
    journal_seen_diary_id INTEGER NOT NULL DEFAULT 0,
    journal_seen_memory_id INTEGER NOT NULL DEFAULT 0,
    chat_seen_message_id INTEGER NOT NULL DEFAULT 0,
    diary_auto_attempt_date TEXT NOT NULL DEFAULT '',
    life_event_attempt_date TEXT NOT NULL DEFAULT '',
    level TEXT NOT NULL DEFAULT 'L0' CHECK (level IN ('L0','L1','L2'))
);
CREATE TABLE IF NOT EXISTS regex_rules (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    character_id INTEGER NOT NULL REFERENCES characters(id) ON DELETE CASCADE,
    name TEXT NOT NULL DEFAULT '',
    find_regex TEXT NOT NULL DEFAULT '',
    replace_string TEXT NOT NULL DEFAULT '',
    placement TEXT NOT NULL DEFAULT '2',
    enabled INTEGER NOT NULL DEFAULT 1,
    level TEXT NOT NULL DEFAULT 'L0' CHECK (level IN ('L0','L1','L2'))
);
CREATE TABLE IF NOT EXISTS status_fields (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    character_id INTEGER NOT NULL REFERENCES characters(id) ON DELETE CASCADE,
    label TEXT NOT NULL,
    value TEXT NOT NULL DEFAULT '',
    enabled INTEGER NOT NULL DEFAULT 1,
    level TEXT NOT NULL DEFAULT 'L0' CHECK (level IN ('L0','L1','L2')),
    sort_order INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS anniversaries (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    character_id INTEGER NOT NULL REFERENCES characters(id) ON DELETE CASCADE,
    title TEXT NOT NULL DEFAULT '',
    month INTEGER NOT NULL DEFAULT 1,
    day INTEGER NOT NULL DEFAULT 1,
    created_at TEXT NOT NULL DEFAULT ''
);
CREATE INDEX IF NOT EXISTS idx_anniversaries_char ON anniversaries(character_id, month, day);
CREATE TABLE IF NOT EXISTS relationship_events (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    character_id INTEGER NOT NULL REFERENCES characters(id) ON DELETE CASCADE,
    from_stage INTEGER NOT NULL DEFAULT 0,
    to_stage INTEGER NOT NULL DEFAULT 0,
    note TEXT NOT NULL DEFAULT '',
    created_at TEXT NOT NULL DEFAULT ''
);
CREATE INDEX IF NOT EXISTS idx_rel_events_char ON relationship_events(character_id, id);
CREATE INDEX IF NOT EXISTS idx_messages_char_kind ON messages(character_id, kind, id);
CREATE INDEX IF NOT EXISTS idx_status_fields_char ON status_fields(character_id, sort_order, id);
CREATE INDEX IF NOT EXISTS idx_theater_char ON theater_sessions(character_id, id);
CREATE INDEX IF NOT EXISTS idx_memories_char ON memories(character_id, strength DESC);
CREATE INDEX IF NOT EXISTS idx_world_char ON world_entries(character_id, enabled);
CREATE INDEX IF NOT EXISTS idx_regex_char ON regex_rules(character_id, id);
CREATE TABLE IF NOT EXISTS life_events (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    character_id INTEGER NOT NULL REFERENCES characters(id) ON DELETE CASCADE,
    event_date TEXT NOT NULL DEFAULT '',
    content TEXT NOT NULL DEFAULT '',
    used_in TEXT NOT NULL DEFAULT '',
    created_at TEXT NOT NULL DEFAULT ''
);
CREATE INDEX IF NOT EXISTS idx_life_events_char_date ON life_events(character_id, event_date, id);
CREATE TABLE IF NOT EXISTS plugins (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL DEFAULT '',
    version TEXT NOT NULL DEFAULT '',
    author TEXT NOT NULL DEFAULT '',
    description TEXT NOT NULL DEFAULT '',
    manifest_json TEXT NOT NULL,
    enabled_instructions_json TEXT NOT NULL DEFAULT '[]',
    installed_at TEXT NOT NULL DEFAULT '',
    updated_at TEXT NOT NULL DEFAULT '',
    applies_to_json TEXT NOT NULL DEFAULT '',
    signature_status TEXT NOT NULL DEFAULT 'unsigned',
    signature_author TEXT NOT NULL DEFAULT ''
);
CREATE TABLE IF NOT EXISTS plugin_character_enabled (
    plugin_id TEXT NOT NULL,
    character_id INTEGER NOT NULL,
    enabled INTEGER NOT NULL DEFAULT 1,
    PRIMARY KEY (plugin_id, character_id)
);
CREATE TABLE IF NOT EXISTS plugin_attachments (
    plugin_id TEXT NOT NULL,
    path TEXT NOT NULL,
    mime TEXT NOT NULL DEFAULT '',
    size INTEGER NOT NULL DEFAULT 0,
    data BLOB NOT NULL,
    PRIMARY KEY (plugin_id, path)
);
CREATE TABLE IF NOT EXISTS serial_progress (
    character_id INTEGER NOT NULL REFERENCES characters(id) ON DELETE CASCADE,
    plugin_id TEXT NOT NULL,
    scene_id TEXT NOT NULL,
    chapter INTEGER NOT NULL DEFAULT 0,
    title TEXT NOT NULL DEFAULT '',
    completed INTEGER NOT NULL DEFAULT 0,
    key_choice TEXT NOT NULL DEFAULT '',
    ending TEXT NOT NULL DEFAULT '',
    flags_json TEXT NOT NULL DEFAULT '[]',
    completed_at TEXT NOT NULL DEFAULT '',
    PRIMARY KEY (character_id, plugin_id, scene_id)
);
CREATE INDEX IF NOT EXISTS idx_serial_progress_char ON serial_progress(character_id, plugin_id, chapter);
CREATE TABLE IF NOT EXISTS random_event_triggers (
    character_id INTEGER NOT NULL REFERENCES characters(id) ON DELETE CASCADE,
    plugin_id TEXT NOT NULL,
    event_id TEXT NOT NULL,
    last_triggered_date TEXT NOT NULL DEFAULT '',
    trigger_count INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (character_id, plugin_id, event_id)
);
";

/// 建表并写入设置默认值（已存在的不覆盖）。迁移成败都进运行日志。
pub fn init_db(db_path: &Path) -> Result<(), String> {
    match init_db_inner(db_path) {
        Ok(()) => {
            app_log(db_path, "INFO", "migration", "启动迁移完成");
            Ok(())
        }
        Err(e) => {
            app_log(
                db_path,
                "ERROR",
                "migration",
                &format!("启动迁移失败：{e}"),
            );
            Err(e)
        }
    }
}

fn init_db_inner(db_path: &Path) -> Result<(), String> {
    if let Some(parent) = db_path.parent() {
        std::fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    }
    // 任何迁移之前先备份现有库；当前库确切为空而备份有角色时自动恢复（见上）。
    safeguard_db(db_path);
    app_log(db_path, "INFO", "migration", "启动迁移开始");
    let conn = open_conn(db_path)?;
    conn.execute_batch(SCHEMA).map_err(|e| e.to_string())?;
    // 旧库补列迁移（新库 SCHEMA 已含，ensure_column 幂等跳过）。
    // 0.0.2：messages.msg_type；0.0.3：messages.session_id（剧场场次）、
    // relationships 记忆提取游标与轮次计数。
    // 0.0.4：messages.status_json（剧场状态栏）、character_prefs.last_proactive_at、
    // regex_rules 新表（SCHEMA 的 CREATE TABLE IF NOT EXISTS 已补建）。
    // 0.0.6：characters.theater_opening（导入开场白只进小剧场）、
    // status_fields 新表（SCHEMA 已补建）；旧 daily opening 消息迁移见下。
    let msg_type_added = ensure_column(
        &conn,
        "messages",
        "msg_type",
        "ALTER TABLE messages ADD COLUMN msg_type TEXT NOT NULL DEFAULT 'chat' \
         CHECK (msg_type IN ('chat','opening'))",
    )?;
    ensure_column(
        &conn,
        "messages",
        "session_id",
        "ALTER TABLE messages ADD COLUMN session_id INTEGER \
         REFERENCES theater_sessions(id) ON DELETE SET NULL",
    )?;
    ensure_column(
        &conn,
        "relationships",
        "last_extract_msg_id",
        "ALTER TABLE relationships ADD COLUMN last_extract_msg_id INTEGER NOT NULL DEFAULT 0",
    )?;
    ensure_column(
        &conn,
        "relationships",
        "turns_since_extract",
        "ALTER TABLE relationships ADD COLUMN turns_since_extract INTEGER NOT NULL DEFAULT 0",
    )?;
    ensure_column(
        &conn,
        "messages",
        "status_json",
        "ALTER TABLE messages ADD COLUMN status_json TEXT",
    )?;
    ensure_column(
        &conn,
        "character_prefs",
        "last_proactive_at",
        "ALTER TABLE character_prefs ADD COLUMN last_proactive_at TEXT",
    )?;
    // 0.0.14：旧表补齐 characters/relationships 全部基础列。
    // CREATE TABLE IF NOT EXISTS 对已存在的旧表不补列，缺列会让
    // GET /characters 整表 500、全部角色一起看不见。
    for (table, column, ddl) in [
        ("characters", "age", "ALTER TABLE characters ADD COLUMN age INTEGER"),
        ("characters", "summary", "ALTER TABLE characters ADD COLUMN summary TEXT NOT NULL DEFAULT ''"),
        ("characters", "description", "ALTER TABLE characters ADD COLUMN description TEXT NOT NULL DEFAULT ''"),
        ("characters", "avatar_path", "ALTER TABLE characters ADD COLUMN avatar_path TEXT NOT NULL DEFAULT ''"),
        ("characters", "relationship", "ALTER TABLE characters ADD COLUMN relationship TEXT NOT NULL DEFAULT '陌生人'"),
        ("characters", "source", "ALTER TABLE characters ADD COLUMN source TEXT NOT NULL DEFAULT 'manual'"),
        ("characters", "created_at", "ALTER TABLE characters ADD COLUMN created_at TEXT NOT NULL DEFAULT ''"),
        ("relationships", "closeness", "ALTER TABLE relationships ADD COLUMN closeness REAL NOT NULL DEFAULT 0.05"),
        ("relationships", "trust", "ALTER TABLE relationships ADD COLUMN trust REAL NOT NULL DEFAULT 0.05"),
        ("relationships", "initiative", "ALTER TABLE relationships ADD COLUMN initiative REAL NOT NULL DEFAULT 0.10"),
        ("relationships", "address_term", "ALTER TABLE relationships ADD COLUMN address_term TEXT NOT NULL DEFAULT '你'"),
        ("relationships", "level", "ALTER TABLE relationships ADD COLUMN level TEXT NOT NULL DEFAULT 'L0'"),
    ] {
        ensure_column(&conn, table, column, ddl)?;
    }
    // 0.0.18：已解锁阶段（-1=尚未初始化，首次读取按当前三维静默落基线，
    // 不伪造关系变化记录）；relationship_events 新表 SCHEMA 已补建。
    ensure_column(
        &conn,
        "relationships",
        "unlocked_stage",
        "ALTER TABLE relationships ADD COLUMN unlocked_stage INTEGER NOT NULL DEFAULT -1",
    )?;
    // 0.0.20：引用回复（messages.quote_*）+ 手账更新已读游标。
    // 已读列刚补上时把存量日记/记忆设为已读基线，升级后不全员亮红点。
    ensure_column(
        &conn,
        "messages",
        "quote_content",
        "ALTER TABLE messages ADD COLUMN quote_content TEXT NOT NULL DEFAULT ''",
    )?;
    ensure_column(
        &conn,
        "messages",
        "quote_role",
        "ALTER TABLE messages ADD COLUMN quote_role TEXT NOT NULL DEFAULT ''",
    )?;
    let seen_diary_added = ensure_column(
        &conn,
        "character_prefs",
        "journal_seen_diary_id",
        "ALTER TABLE character_prefs ADD COLUMN journal_seen_diary_id INTEGER NOT NULL DEFAULT 0",
    )?;
    let seen_memory_added = ensure_column(
        &conn,
        "character_prefs",
        "journal_seen_memory_id",
        "ALTER TABLE character_prefs ADD COLUMN journal_seen_memory_id INTEGER NOT NULL DEFAULT 0",
    )?;
    if seen_diary_added || seen_memory_added {
        let _ = conn.execute_batch(
            "INSERT OR IGNORE INTO character_prefs(character_id) SELECT id FROM characters;\
             UPDATE character_prefs SET journal_seen_diary_id=COALESCE((SELECT MAX(id) FROM diaries WHERE character_id=character_prefs.character_id),0),\
             journal_seen_memory_id=COALESCE((SELECT MAX(id) FROM memories WHERE character_id=character_prefs.character_id),0);",
        );
    }
    // 对话未读游标（只加法）：列刚补上时把存量日常消息设为已读基线
    // （每角色当前最大 daily 消息 id），升级后不全员亮未读红点；
    // 之后的新助手日常消息 id 更大，自然计入未读。
    let chat_seen_added = ensure_column(
        &conn,
        "character_prefs",
        "chat_seen_message_id",
        "ALTER TABLE character_prefs ADD COLUMN chat_seen_message_id INTEGER NOT NULL DEFAULT 0",
    )?;
    if chat_seen_added {
        let _ = conn.execute_batch(
            "INSERT OR IGNORE INTO character_prefs(character_id) SELECT id FROM characters;\
             UPDATE character_prefs SET chat_seen_message_id=COALESCE((SELECT MAX(id) FROM messages \
             WHERE character_id=character_prefs.character_id AND kind='daily'),0);",
        );
    }
    ensure_column(
        &conn,
        "character_prefs",
        "diary_auto_attempt_date",
        "ALTER TABLE character_prefs ADD COLUMN diary_auto_attempt_date TEXT NOT NULL DEFAULT ''",
    )?;
    // 0.0.20：角色性别（女/男/其他）；0.1.18 起补列默认空串=未知，
    // 不再静默默认「女」（已落库的存量值原样保留）。
    ensure_column(
        &conn,
        "characters",
        "gender",
        "ALTER TABLE characters ADD COLUMN gender TEXT NOT NULL DEFAULT ''",
    )?;
    ensure_column(
        &conn,
        "characters",
        "theater_opening",
        "ALTER TABLE characters ADD COLUMN theater_opening TEXT NOT NULL DEFAULT ''",
    )?;
    // 0.0.23 小剧场批：只加法补列（多开场白/身份/摘要/世界书深触发）。
    for (table, column, ddl) in [
        ("characters", "alternate_greetings", "ALTER TABLE characters ADD COLUMN alternate_greetings TEXT NOT NULL DEFAULT '[]'"),
        ("theater_sessions", "persona_name", "ALTER TABLE theater_sessions ADD COLUMN persona_name TEXT NOT NULL DEFAULT ''"),
        ("theater_sessions", "persona_desc", "ALTER TABLE theater_sessions ADD COLUMN persona_desc TEXT NOT NULL DEFAULT ''"),
        ("theater_sessions", "summary", "ALTER TABLE theater_sessions ADD COLUMN summary TEXT NOT NULL DEFAULT ''"),
        ("theater_sessions", "summary_upto_id", "ALTER TABLE theater_sessions ADD COLUMN summary_upto_id INTEGER NOT NULL DEFAULT 0"),
        ("world_entries", "secondary_keywords", "ALTER TABLE world_entries ADD COLUMN secondary_keywords TEXT NOT NULL DEFAULT ''"),
        ("world_entries", "is_constant", "ALTER TABLE world_entries ADD COLUMN is_constant INTEGER NOT NULL DEFAULT 0"),
        ("world_entries", "probability", "ALTER TABLE world_entries ADD COLUMN probability REAL NOT NULL DEFAULT 100"),
        ("world_entries", "depth", "ALTER TABLE world_entries ADD COLUMN depth INTEGER NOT NULL DEFAULT 4"),
    ] {
        ensure_column(&conn, table, column, ddl)?;
    }
    // 0.1.0：导入确认页（卡内指令+勾选）、双城市、情绪持久化、生活事件池。只加法。
    for (table, column, ddl) in [
        ("characters", "card_system_prompt", "ALTER TABLE characters ADD COLUMN card_system_prompt TEXT NOT NULL DEFAULT ''"),
        ("characters", "card_post_history", "ALTER TABLE characters ADD COLUMN card_post_history TEXT NOT NULL DEFAULT ''"),
        ("characters", "use_card_system_prompt", "ALTER TABLE characters ADD COLUMN use_card_system_prompt INTEGER NOT NULL DEFAULT 0"),
        ("characters", "use_card_post_history", "ALTER TABLE characters ADD COLUMN use_card_post_history INTEGER NOT NULL DEFAULT 0"),
        ("characters", "city", "ALTER TABLE characters ADD COLUMN city TEXT NOT NULL DEFAULT ''"),
        ("relationships", "emotion_value", "ALTER TABLE relationships ADD COLUMN emotion_value REAL NOT NULL DEFAULT 0"),
        ("relationships", "emotion_reason", "ALTER TABLE relationships ADD COLUMN emotion_reason TEXT NOT NULL DEFAULT ''"),
        ("relationships", "emotion_updated_at", "ALTER TABLE relationships ADD COLUMN emotion_updated_at TEXT NOT NULL DEFAULT ''"),
        ("character_prefs", "life_event_attempt_date", "ALTER TABLE character_prefs ADD COLUMN life_event_attempt_date TEXT NOT NULL DEFAULT ''"),
    ] {
        ensure_column(&conn, table, column, ddl)?;
    }
    // 0.1.1：卡内指令原版副本（可编辑/可恢复）+ 用户设定的相识日期。只加法。
    for (table, column, ddl) in [
        ("characters", "card_system_prompt_original", "ALTER TABLE characters ADD COLUMN card_system_prompt_original TEXT NOT NULL DEFAULT ''"),
        ("characters", "card_post_history_original", "ALTER TABLE characters ADD COLUMN card_post_history_original TEXT NOT NULL DEFAULT ''"),
        ("characters", "theater_prompt", "ALTER TABLE characters ADD COLUMN theater_prompt TEXT NOT NULL DEFAULT ''"),
        ("characters", "met_date", "ALTER TABLE characters ADD COLUMN met_date TEXT NOT NULL DEFAULT ''"),
    ] {
        ensure_column(&conn, table, column, ddl)?;
    }
    // 标注诚实批：世界书分级手动标记，只加法补列，存量默认 0=自动；
    // 手动改过的条目存量重定级不再覆盖。
    ensure_column(
        &conn,
        "world_entries",
        "level_manual",
        "ALTER TABLE world_entries ADD COLUMN level_manual INTEGER NOT NULL DEFAULT 0",
    )?;
    // C 批（S3 称呼手动优先）：手动标记只加法补列，存量默认 0=自动，
    // 现有称呼原样保留，之后按自动规则演化。
    // 0.1.7：五阶段称呼各一栏（JSON 数组），只加法补列。
    ensure_column(
        &conn,
        "relationships",
        "address_terms_by_stage",
        "ALTER TABLE relationships ADD COLUMN address_terms_by_stage TEXT NOT NULL DEFAULT '[]'",
    )?;
    ensure_column(
        &conn,
        "relationships",
        "address_term_manual",
        "ALTER TABLE relationships ADD COLUMN address_term_manual INTEGER NOT NULL DEFAULT 0",
    )?;
    // 残留清理批：剧场级开关字段改中性名。只加法补新列，旧列存在时
    // 一次性拷贝旧值（新列刚补上那次）；旧列保留不读、不删数据。
    // settings 旧键迁到新键后删除旧键，重复启动幂等。
    let tl_col_added = ensure_column(
        &conn,
        "character_prefs",
        "theater_level_enabled",
        "ALTER TABLE character_prefs ADD COLUMN theater_level_enabled INTEGER NOT NULL DEFAULT 0",
    )?;
    if tl_col_added {
        let has_legacy: bool = conn
            .prepare(
                "SELECT 1 FROM pragma_table_info('character_prefs') WHERE name='nsfw_enabled'",
            )
            .and_then(|mut s| s.exists([]))
            .map_err(|e| e.to_string())?;
        if has_legacy {
            conn.execute_batch(
                "UPDATE character_prefs SET theater_level_enabled=COALESCE(CAST(nsfw_enabled AS INTEGER),0)",
            )
            .map_err(|e| e.to_string())?;
        }
    }
    conn.execute_batch(
        "INSERT OR IGNORE INTO settings(key,value) \
         SELECT 'theater_level_global',value FROM settings WHERE key='nsfw_global';\
         DELETE FROM settings WHERE key='nsfw_global';",
    )
    .map_err(|e| e.to_string())?;
    // 存量角色：原版为空时以当前卡指令为原版（此前不可编辑，当前即卡内原版）。
    let _ = conn.execute_batch(
        "UPDATE characters SET card_system_prompt_original=card_system_prompt \
         WHERE COALESCE(card_system_prompt_original,'')='' AND COALESCE(card_system_prompt,'')<>'';\
         UPDATE characters SET card_post_history_original=card_post_history \
         WHERE COALESCE(card_post_history_original,'')='' AND COALESCE(card_post_history,'')<>'';",
    );
    conn.execute_batch(
        "CREATE TABLE IF NOT EXISTS life_events (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL REFERENCES characters(id) ON DELETE CASCADE, event_date TEXT NOT NULL DEFAULT '', content TEXT NOT NULL DEFAULT '', used_in TEXT NOT NULL DEFAULT '', created_at TEXT NOT NULL DEFAULT '');\
         CREATE INDEX IF NOT EXISTS idx_life_events_char_date ON life_events(character_id, event_date, id);",
    ).map_err(|e| e.to_string())?;
    // 0.1.8：后台模型标记只加法补列；自建/编辑场景新表 SCHEMA 已补建，
    // 旧库再显式建一次防 SCHEMA 顺序问题。
    ensure_column(
        &conn,
        "model_profiles",
        "is_background",
        "ALTER TABLE model_profiles ADD COLUMN is_background INTEGER NOT NULL DEFAULT 0",
    )?;
    conn.execute_batch(
        "CREATE TABLE IF NOT EXISTS theater_user_scenes (id INTEGER PRIMARY KEY AUTOINCREMENT, override_key TEXT NOT NULL DEFAULT '', title TEXT NOT NULL DEFAULT '', subtitle TEXT NOT NULL DEFAULT '', scene_prompt TEXT NOT NULL DEFAULT '', level TEXT NOT NULL DEFAULT 'L0', min_stage INTEGER NOT NULL DEFAULT 0, created_at TEXT NOT NULL DEFAULT '', updated_at TEXT NOT NULL DEFAULT '');",
    ).map_err(|e| e.to_string())?;
    // 0.1.10：角色扩展来源记录（包编号/原卡指纹/manifest 原文），
    // 重复导入识别与核心锚点回查用；删 TA 随角色级联删除。
    // 0.1.10：深度思考档位只加法补列，默认关。
    ensure_column(
        &conn,
        "model_profiles",
        "thinking_mode",
        "ALTER TABLE model_profiles ADD COLUMN thinking_mode TEXT NOT NULL DEFAULT 'off'",
    )?;
    // 0.1.14：回复温度只加法补列，NULL=不发送、用服务商默认。
    ensure_column(
        &conn,
        "model_profiles",
        "temperature",
        "ALTER TABLE model_profiles ADD COLUMN temperature REAL",
    )?;
    // 0.1.15：角色模式预设（long/light/oneshot，默认 long）+ 单项开关
    // JSON（空=跟预设走），只加法补列，存量角色行为不变；
    // 随机事件冷却表新表只加法建。
    for (table, column, ddl) in [
        ("characters", "mode", "ALTER TABLE characters ADD COLUMN mode TEXT NOT NULL DEFAULT 'long'"),
        ("characters", "mode_switches", "ALTER TABLE characters ADD COLUMN mode_switches TEXT NOT NULL DEFAULT ''"),
    ] {
        ensure_column(&conn, table, column, ddl)?;
    }
    conn.execute_batch(
        "CREATE TABLE IF NOT EXISTS random_event_triggers (character_id INTEGER NOT NULL REFERENCES characters(id) ON DELETE CASCADE, plugin_id TEXT NOT NULL, event_id TEXT NOT NULL, last_triggered_date TEXT NOT NULL DEFAULT '', trigger_count INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (character_id, plugin_id, event_id));",
    ).map_err(|e| e.to_string())?;
    conn.execute_batch(
        "CREATE TABLE IF NOT EXISTS character_extensions (character_id INTEGER PRIMARY KEY REFERENCES characters(id) ON DELETE CASCADE, package_id TEXT NOT NULL DEFAULT '', source_sha256 TEXT NOT NULL DEFAULT '', manifest_json TEXT NOT NULL DEFAULT '', created_at TEXT NOT NULL DEFAULT '');\
         CREATE INDEX IF NOT EXISTS idx_character_extensions_pkg ON character_extensions(package_id);",
    ).map_err(|e| e.to_string())?;
    // 0.1.11：角色分层存放（日常人设/TA日常/剧场规则），来源标注
    // 原文/AI提炼/手改；删 TA 随角色级联删除。旧角色无行=走旧合并设定。
    conn.execute_batch(
        "CREATE TABLE IF NOT EXISTS character_layers (character_id INTEGER NOT NULL REFERENCES characters(id) ON DELETE CASCADE, layer_key TEXT NOT NULL, text TEXT NOT NULL DEFAULT '', source_kind TEXT NOT NULL DEFAULT '', enabled INTEGER NOT NULL DEFAULT 1, updated_at TEXT NOT NULL DEFAULT '', PRIMARY KEY (character_id, layer_key));",
    ).map_err(|e| e.to_string())?;
    conn.execute_batch(
        "CREATE TABLE IF NOT EXISTS theater_personas (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, description TEXT NOT NULL DEFAULT '', gender TEXT NOT NULL DEFAULT '', pronoun TEXT NOT NULL DEFAULT '', created_at TEXT NOT NULL DEFAULT '', last_used_at TEXT NOT NULL DEFAULT '', bound_character_id INTEGER NOT NULL DEFAULT 0);",
    ).map_err(|e| e.to_string())?;
    // 0.1.13 界面批：身份可绑定角色（0=未绑定），只加法补列。
    ensure_column(
        &conn,
        "theater_personas",
        "bound_character_id",
        "ALTER TABLE theater_personas ADD COLUMN bound_character_id INTEGER NOT NULL DEFAULT 0",
    )?;
    // 0.1.18 性别全套：身份性别/代词 + 场次所选身份快照，只加法补列，
    // 存量默认空串=未填（提示词明说不要推断，不默认任何性别）。
    // 主身份 user_gender/user_pronoun/user_intro 存 settings 键，无需建列。
    for (table, column, ddl) in [
        ("theater_personas", "gender", "ALTER TABLE theater_personas ADD COLUMN gender TEXT NOT NULL DEFAULT ''"),
        ("theater_personas", "pronoun", "ALTER TABLE theater_personas ADD COLUMN pronoun TEXT NOT NULL DEFAULT ''"),
        ("theater_sessions", "persona_gender", "ALTER TABLE theater_sessions ADD COLUMN persona_gender TEXT NOT NULL DEFAULT ''"),
        ("theater_sessions", "persona_pronoun", "ALTER TABLE theater_sessions ADD COLUMN persona_pronoun TEXT NOT NULL DEFAULT ''"),
    ] {
        ensure_column(&conn, table, column, ddl)?;
    }
    // 0.1.13 界面批：TA 的心事（心愿/抱怨），删 TA 随角色级联。
    conn.execute_batch(
        "CREATE TABLE IF NOT EXISTS character_hearts (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL REFERENCES characters(id) ON DELETE CASCADE, kind TEXT NOT NULL DEFAULT 'wish', content TEXT NOT NULL DEFAULT '', source TEXT NOT NULL DEFAULT '', status TEXT NOT NULL DEFAULT 'open', created_at TEXT NOT NULL DEFAULT '', resolved_at TEXT NOT NULL DEFAULT '');\
         CREATE INDEX IF NOT EXISTS idx_hearts_char ON character_hearts(character_id, status, id);",
    ).map_err(|e| e.to_string())?;
    // 0.1.16：一周生活线 / 心愿纪念物 / 共同小事，三张新表只加法建，
    // 删 TA 随角色级联；旧库升级不丢任何已有数据。
    conn.execute_batch(
        "CREATE TABLE IF NOT EXISTS weekly_lines (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL REFERENCES characters(id) ON DELETE CASCADE, week_key TEXT NOT NULL DEFAULT '', theme TEXT NOT NULL DEFAULT '', title TEXT NOT NULL DEFAULT '', detail TEXT NOT NULL DEFAULT '', beats_json TEXT NOT NULL DEFAULT '[]', status TEXT NOT NULL DEFAULT 'active', last_mentioned_date TEXT NOT NULL DEFAULT '', mention_count INTEGER NOT NULL DEFAULT 0, created_at TEXT NOT NULL DEFAULT '', updated_at TEXT NOT NULL DEFAULT '', UNIQUE(character_id, week_key));\
         CREATE TABLE IF NOT EXISTS keepsakes (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL REFERENCES characters(id) ON DELETE CASCADE, heart_id INTEGER NOT NULL DEFAULT 0, title TEXT NOT NULL DEFAULT '', quote TEXT NOT NULL DEFAULT '', kept_date TEXT NOT NULL DEFAULT '', created_at TEXT NOT NULL DEFAULT '');\
         CREATE UNIQUE INDEX IF NOT EXISTS idx_keepsakes_heart ON keepsakes(character_id, heart_id) WHERE heart_id>0;\
         CREATE TABLE IF NOT EXISTS shared_moments (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL REFERENCES characters(id) ON DELETE CASCADE, kind TEXT NOT NULL DEFAULT '', title TEXT NOT NULL DEFAULT '', status TEXT NOT NULL DEFAULT 'invited', invited_date TEXT NOT NULL DEFAULT '', done_at TEXT NOT NULL DEFAULT '', note TEXT NOT NULL DEFAULT '', created_at TEXT NOT NULL DEFAULT '');\
         CREATE INDEX IF NOT EXISTS idx_shared_moments_char ON shared_moments(character_id, status, id);",
    ).map_err(|e| e.to_string())?;
    conn.execute_batch(
        "CREATE INDEX IF NOT EXISTS idx_messages_session ON messages(session_id, id);",
    )
    .map_err(|e| e.to_string())?;
    // 0.1.17：助手消息绑定所回复的用户消息 id（幂等回复防张冠李戴），
    // 只加法补列，存量默认 0=未绑定（旧数据走安全降级，见 find_idempotent）。
    ensure_column(
        &conn,
        "messages",
        "reply_to_user_message_id",
        "ALTER TABLE messages ADD COLUMN reply_to_user_message_id INTEGER NOT NULL DEFAULT 0",
    )?;
    conn.execute_batch(
        "CREATE INDEX IF NOT EXISTS idx_messages_reply_to ON messages(reply_to_user_message_id);",
    )
    .map_err(|e| e.to_string())?;
    // 0.2.0 扩展包定版：适用范围/作者签名/初始记忆来源，只加法补列。
    // 存量包 applies_to_json 空=无声明（现状：缺行启用）；signature_status
    // 存量默认 unsigned；memories.source 空=日常提取，initial_memory=
    // 角色包初始记忆。覆盖安装不丢任何已有数据。
    for (table, column, ddl) in [
        ("plugins", "applies_to_json", "ALTER TABLE plugins ADD COLUMN applies_to_json TEXT NOT NULL DEFAULT ''"),
        ("plugins", "signature_status", "ALTER TABLE plugins ADD COLUMN signature_status TEXT NOT NULL DEFAULT 'unsigned'"),
        ("plugins", "signature_author", "ALTER TABLE plugins ADD COLUMN signature_author TEXT NOT NULL DEFAULT ''"),
        ("character_extensions", "signature_status", "ALTER TABLE character_extensions ADD COLUMN signature_status TEXT NOT NULL DEFAULT 'unsigned'"),
        ("character_extensions", "signature_author", "ALTER TABLE character_extensions ADD COLUMN signature_author TEXT NOT NULL DEFAULT ''"),
        ("memories", "source", "ALTER TABLE memories ADD COLUMN source TEXT NOT NULL DEFAULT ''"),
    ] {
        ensure_column(&conn, table, column, ddl)?;
    }
    // 0.1.9：选项落库/发送幂等键/连载会话字段，只加法补列；
    // 附件与连载进度新表 SCHEMA 已补建，旧库再显式建一次。
    for (table, column, ddl) in [
        ("messages", "choices_json", "ALTER TABLE messages ADD COLUMN choices_json TEXT NOT NULL DEFAULT ''"),
        ("messages", "client_msg_id", "ALTER TABLE messages ADD COLUMN client_msg_id TEXT NOT NULL DEFAULT ''"),
        ("theater_sessions", "scene_id", "ALTER TABLE theater_sessions ADD COLUMN scene_id TEXT NOT NULL DEFAULT ''"),
        ("theater_sessions", "plugin_id", "ALTER TABLE theater_sessions ADD COLUMN plugin_id TEXT NOT NULL DEFAULT ''"),
        ("theater_sessions", "chapter", "ALTER TABLE theater_sessions ADD COLUMN chapter INTEGER NOT NULL DEFAULT 0"),
        ("theater_sessions", "goal", "ALTER TABLE theater_sessions ADD COLUMN goal TEXT NOT NULL DEFAULT ''"),
        ("theater_sessions", "end_condition", "ALTER TABLE theater_sessions ADD COLUMN end_condition TEXT NOT NULL DEFAULT ''"),
        ("theater_sessions", "flags_json", "ALTER TABLE theater_sessions ADD COLUMN flags_json TEXT NOT NULL DEFAULT '[]'"),
        ("theater_sessions", "completed", "ALTER TABLE theater_sessions ADD COLUMN completed INTEGER NOT NULL DEFAULT 0"),
        ("theater_sessions", "settlement_json", "ALTER TABLE theater_sessions ADD COLUMN settlement_json TEXT NOT NULL DEFAULT ''"),
        ("theater_sessions", "image_path", "ALTER TABLE theater_sessions ADD COLUMN image_path TEXT NOT NULL DEFAULT ''"),
    ] {
        ensure_column(&conn, table, column, ddl)?;
    }
    // 记性性格档位：只加法补列，存量角色默认 balanced（均衡），
    // 行为与升级前一致；新角色创建/入住时可选五档。
    // 喜好锚点（0.3.2）：只加法补列，存量为空=没设置，行为不变。
    ensure_column(
        &conn,
        "characters",
        "likes",
        "ALTER TABLE characters ADD COLUMN likes TEXT NOT NULL DEFAULT ''",
    )?;
    // TA 的音色 ID（0.4.0 TTS）：只加法补列，存量为空=用全局默认音色。
    ensure_column(
        &conn,
        "characters",
        "voice_id",
        "ALTER TABLE characters ADD COLUMN voice_id TEXT NOT NULL DEFAULT ''",
    )?;
    // 今日事实单（0.5.0 功能批①）：内部每日一致性单，只加法建表，
    // 删 TA 随角色级联；尝试标记列防同日同时段重复调模型压缩。
    conn.execute_batch(
        "CREATE TABLE IF NOT EXISTS daily_facts (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL REFERENCES characters(id) ON DELETE CASCADE, fact_date TEXT NOT NULL DEFAULT '', where_text TEXT NOT NULL DEFAULT '', busy_text TEXT NOT NULL DEFAULT '', mood_text TEXT NOT NULL DEFAULT '', open_items_json TEXT NOT NULL DEFAULT '[]', agreements_json TEXT NOT NULL DEFAULT '[]', yesterday_summary TEXT NOT NULL DEFAULT '', updated_at TEXT NOT NULL DEFAULT '', UNIQUE(character_id, fact_date));\
         CREATE INDEX IF NOT EXISTS idx_daily_facts_char ON daily_facts(character_id, fact_date);",
    ).map_err(|e| e.to_string())?;
    ensure_column(
        &conn,
        "character_prefs",
        "daily_fact_attempt_date",
        "ALTER TABLE character_prefs ADD COLUMN daily_fact_attempt_date TEXT NOT NULL DEFAULT ''",
    )?;
    ensure_column(
        &conn,
        "characters",
        "memory_tier",
        "ALTER TABLE characters ADD COLUMN memory_tier TEXT NOT NULL DEFAULT 'balanced'",
    )?;
    conn.execute_batch(
        "CREATE TABLE IF NOT EXISTS plugin_attachments (plugin_id TEXT NOT NULL, path TEXT NOT NULL, mime TEXT NOT NULL DEFAULT '', size INTEGER NOT NULL DEFAULT 0, data BLOB NOT NULL, PRIMARY KEY (plugin_id, path));\
         CREATE TABLE IF NOT EXISTS serial_progress (character_id INTEGER NOT NULL, plugin_id TEXT NOT NULL, scene_id TEXT NOT NULL, chapter INTEGER NOT NULL DEFAULT 0, title TEXT NOT NULL DEFAULT '', completed INTEGER NOT NULL DEFAULT 0, key_choice TEXT NOT NULL DEFAULT '', ending TEXT NOT NULL DEFAULT '', flags_json TEXT NOT NULL DEFAULT '[]', completed_at TEXT NOT NULL DEFAULT '', PRIMARY KEY (character_id, plugin_id, scene_id));\
         CREATE INDEX IF NOT EXISTS idx_serial_progress_char ON serial_progress(character_id, plugin_id, chapter);\
         CREATE UNIQUE INDEX IF NOT EXISTS idx_messages_client_msg ON messages(character_id, kind, client_msg_id) WHERE client_msg_id<>'';",
    ).map_err(|e| e.to_string())?;
    // 启发式标记只在 msg_type 列刚补上的那一次跑（更老的库没有开场白标记）；
    // 之后每次启动都跑会把正常的第一条长回复误迁走。
    if msg_type_added {
        conn.execute_batch(
            "UPDATE messages SET msg_type='opening' WHERE id IN (\
               SELECT MIN(id) FROM messages WHERE kind='daily' GROUP BY character_id) \
             AND role='assistant' AND length(content) >= 120;",
        )
        .map_err(|e| e.to_string())?;
    }
    migrate_daily_openings(&conn, db_path)?;
    // 去开关改每角色剧场提示词：旧全局自写词包文本迁入每位角色
    // （只填空的，不覆盖已写；标记防重复，旧键保留兼容备份）。
    {
        let done: i64 = conn.query_row(
            "SELECT COUNT(*) FROM settings WHERE key='theater_prompt_migrated'",
            [], |r| r.get(0)).unwrap_or(0);
        if done == 0 {
            let custom: String = conn.query_row(
                "SELECT COALESCE(CAST(value AS TEXT),'') FROM settings WHERE key='custom_prompt_pack'",
                [], |r| r.get(0)).unwrap_or_default();
            if !custom.trim().is_empty() {
                let _ = conn.execute(
                    "UPDATE characters SET theater_prompt=?1 WHERE COALESCE(CAST(theater_prompt AS TEXT),'')=''",
                    rusqlite::params![custom]);
            }
            let _ = conn.execute(
                "INSERT OR IGNORE INTO settings(key,value) VALUES('theater_prompt_migrated','1')", []);
        }
    }
    migrate_world_entry_levels(&conn, db_path)?;
    for (k, v) in [
        ("base_url", DEFAULT_BASE_URL),
        ("api_key", ""),
        ("model", DEFAULT_MODEL),
        // 剧场级开关/词包不种子进主应用：插件由用户自备导入，
        // 升级不自动安装任何包，已装包与开关原样保留。
        ("user_name", ""),
        ("user_city", ""),
    ] {
        conn.execute(
            "INSERT OR IGNORE INTO settings(key, value) VALUES(?1, ?2)",
            rusqlite::params![k, v],
        )
        .map_err(|e| e.to_string())?;
    }
    migrate_model_profiles(&conn)?;
    // 库里重新有角色了（新建/导入/自动恢复）：清掉「主动删光」标记，
    // 之后若再出现空库，照常走自动恢复。
    let characters: i64 = match conn.query_row("SELECT COUNT(*) FROM characters", [], |r| {
        r.get::<_, i64>(0)
    }) {
        Ok(n) => n,
        Err(e) => {
            // 读不出就不清「主动删光」标记，免得误删保护。
            app_log(
                db_path,
                "ERROR",
                "migration",
                &format!("迁移后角色数读不出，保留删光标记：{e}"),
            );
            0
        }
    };
    if characters > 0 && get_setting(&conn, INTENTIONALLY_EMPTIED_KEY) == "1" {
        set_setting(&conn, INTENTIONALLY_EMPTIED_KEY, "0")?;
    }
    Ok(())
}


/// 模型多配置迁移（幂等）：
/// - settings.model 仍是旧默认 deepseek-chat 时改 deepseek-flash，
///   用户改过的其它模型名不覆盖；model_profiles 里同理。
/// - model_profiles 为空（旧库单配置）：把 settings 的 base_url/api_key/model
///   迁为一条主配置，密钥不丢。
/// - 已有配置时只做不变量修复：恰好一条主配置、至多一条备用、
///   主配置不能同时是备用。
/// - 最后把主配置同步回 settings 三键（旧接口/旧备份兼容镜像）。
pub(crate) fn migrate_model_profiles(conn: &Connection) -> Result<(), String> {
    conn.execute(
        "UPDATE settings SET value=?1 WHERE key='model' AND trim(CAST(value AS TEXT))=?2",
        rusqlite::params![DEFAULT_MODEL, LEGACY_MODEL],
    )
    .map_err(|e| e.to_string())?;
    conn.execute(
        "UPDATE model_profiles SET model=?1 WHERE trim(CAST(model AS TEXT))=?2",
        rusqlite::params![DEFAULT_MODEL, LEGACY_MODEL],
    )
    .map_err(|e| e.to_string())?;
    let count: i64 = conn
        .query_row("SELECT COUNT(*) FROM model_profiles", [], |r| r.get(0))
        .map_err(|e| e.to_string())?;
    if count == 0 {
        let now = now_iso();
        conn.execute(
            "INSERT INTO model_profiles(name,base_url,api_key,model,is_primary,is_fallback,created_at,updated_at) \
             VALUES('默认配置',?1,?2,?3,1,0,?4,?4)",
            rusqlite::params![
                normalize_base_url(&get_setting(conn, "base_url")),
                get_setting(conn, "api_key"),
                normalize_model(&get_setting(conn, "model")),
                now
            ],
        )
        .map_err(|e| e.to_string())?;
    } else {
        // 主配置：无则提升最早一条；多条只留最早一条。
        // 读不出（区别于确切无主配置）就报错停下，不猜着改标记。
        let query_id = |sql: &str| -> Result<Option<i64>, String> {
            match conn.query_row(sql, [], |r| r.get::<_, i64>(0)) {
                Ok(id) => Ok(Some(id)),
                Err(rusqlite::Error::QueryReturnedNoRows) => Ok(None),
                Err(e) => Err(e.to_string()),
            }
        };
        let primary_id = match query_id(
            "SELECT CAST(id AS INTEGER) FROM model_profiles              WHERE CAST(is_primary AS INTEGER)<>0 ORDER BY CAST(id AS INTEGER) ASC LIMIT 1",
        )? {
            Some(id) => Some(id),
            None => query_id(
                "SELECT CAST(id AS INTEGER) FROM model_profiles                  ORDER BY CAST(id AS INTEGER) ASC LIMIT 1",
            )?,
        };
        if let Some(pid) = primary_id {
            conn.execute(
                "UPDATE model_profiles SET is_primary=CASE WHEN CAST(id AS INTEGER)=?1 THEN 1 ELSE 0 END",
                [pid],
            )
            .map_err(|e| e.to_string())?;
        }
        // 备用：主配置不能兼任；多条只留最早一条。
        conn.execute(
            "UPDATE model_profiles SET is_fallback=0 WHERE CAST(is_primary AS INTEGER)<>0",
            [],
        )
        .map_err(|e| e.to_string())?;
        conn.execute(
            "UPDATE model_profiles SET is_fallback=0 WHERE CAST(is_fallback AS INTEGER)<>0 \
             AND CAST(id AS INTEGER)<>COALESCE((SELECT MIN(CAST(id AS INTEGER)) FROM model_profiles \
             WHERE CAST(is_fallback AS INTEGER)<>0), -1)",
            [],
        )
        .map_err(|e| e.to_string())?;
    }
    sync_settings_from_primary(conn)
}

/// 把主配置的 base_url/api_key/model 同步回 settings 三键（兼容镜像）。
/// 无主配置时不动。
pub fn sync_settings_from_primary(conn: &Connection) -> Result<(), String> {
    // 严格类型容错：NULL/数字/BLOB 都 CAST 成文本；真读不出就报错，
    // 绝不拿空值覆盖 settings 镜像里的密钥。
    let row: Option<(String, String, String)> = match conn.query_row(
        "SELECT COALESCE(CAST(base_url AS TEXT),''),COALESCE(CAST(api_key AS TEXT),''),\
         COALESCE(CAST(model AS TEXT),'') FROM model_profiles \
         WHERE CAST(is_primary AS INTEGER)<>0 ORDER BY CAST(id AS INTEGER) ASC LIMIT 1",
        [],
        |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
    ) {
        Ok(row) => Some(row),
        Err(rusqlite::Error::QueryReturnedNoRows) => None,
        Err(e) => return Err(format!("主配置读不出，未同步 settings 镜像：{e}")),
    };
    if let Some((base_url, api_key, model)) = row {
        set_setting(conn, "base_url", &normalize_base_url(&base_url))?;
        set_setting(conn, "api_key", &api_key)?;
        set_setting(conn, "model", &normalize_model(&model))?;
    }
    Ok(())
}

/// 缺列才 ALTER 的幂等迁移。返回本次是否真的补了列。
fn ensure_column(conn: &Connection, table: &str, column: &str, ddl: &str) -> Result<bool, String> {
    // 读不出表结构就报错停下，不盲目 ALTER。
    let has: bool = conn
        .prepare(&format!(
            "SELECT 1 FROM pragma_table_info('{table}') WHERE name='{column}'"
        ))
        .and_then(|mut s| s.exists([]))
        .map_err(|e| e.to_string())?;
    if !has {
        conn.execute_batch(ddl).map_err(|e| e.to_string())?;
        return Ok(true);
    }
    Ok(false)
}

/// 0.0.6 迁移：旧库 daily 线上的 opening 消息（导入卡 first_mes）搬到
/// characters.theater_opening 后删除，日常线不再显示开场白，内容不丢：
/// - theater_opening 为空：全部 opening 内容按序以空行连接存入；
/// - 已有 theater_opening：未包含的 opening 内容追加到末尾；
/// - 只删除确切读出且确切写入角色的那几行；读不出的行、角色不存在/
///   角色开场白读不出的组，一律保留原行并记日志，下次启动再试。
///   绝不整表 DELETE 把没读出来的内容一起抹掉。无此类消息时无操作。
fn migrate_daily_openings(conn: &Connection, db_path: &Path) -> Result<(), String> {
    let mut stmt = conn
        .prepare(
            "SELECT CAST(id AS INTEGER),CAST(character_id AS INTEGER),\
             COALESCE(CAST(content AS TEXT),'') FROM messages \
             WHERE CAST(kind AS TEXT)='daily' AND CAST(msg_type AS TEXT)='opening' \
             ORDER BY CAST(character_id AS INTEGER) ASC, CAST(id AS INTEGER) ASC",
        )
        .map_err(|e| e.to_string())?;
    let mapped = stmt
        .query_map([], |r| {
            Ok((
                r.get::<_, i64>(0)?,
                r.get::<_, i64>(1)?,
                r.get::<_, String>(2)?,
            ))
        })
        .map_err(|e| e.to_string())?;
    let mut rows: Vec<(i64, i64, String)> = Vec::new();
    let mut unreadable = 0usize;
    for row in mapped {
        match row {
            Ok(row) => rows.push(row),
            Err(_) => unreadable += 1,
        }
    }
    drop(stmt);
    if unreadable > 0 {
        app_log(
            db_path,
            "ERROR",
            "migration.openings",
            &format!("有 {unreadable} 条 daily opening 读不出，保留原行不删除"),
        );
    }
    // 按角色分组（rows 已按 character_id、id 排序）。
    let mut groups: Vec<(i64, Vec<(i64, String)>)> = Vec::new();
    for (id, character_id, content) in rows {
        match groups.last_mut() {
            Some((cid, items)) if *cid == character_id => items.push((id, content)),
            _ => groups.push((character_id, vec![(id, content)])),
        }
    }
    for (character_id, items) in groups {
        let existing: Option<String> = match conn.query_row(
            "SELECT COALESCE(CAST(theater_opening AS TEXT),'') FROM characters \
             WHERE CAST(id AS INTEGER)=?1",
            [character_id],
            |r| r.get::<_, String>(0),
        ) {
            Ok(opening) => Some(opening),
            Err(rusqlite::Error::QueryReturnedNoRows) => None,
            Err(e) => {
                app_log(
                    db_path,
                    "ERROR",
                    "migration.openings",
                    &format!(
                        "角色 id={character_id} 的 theater_opening 读不出（{e}），其 {} 条 opening 保留不删",
                        items.len()
                    ),
                );
                continue;
            }
        };
        let Some(mut opening) = existing else {
            app_log(
                db_path,
                "ERROR",
                "migration.openings",
                &format!(
                    "opening 指向不存在的角色 id={character_id}，{} 条保留不删",
                    items.len()
                ),
            );
            continue;
        };
        let original = opening.clone();
        for (_, content) in &items {
            let content = content.trim();
            if !content.is_empty() && !opening.contains(content) {
                if !opening.trim().is_empty() {
                    opening.push_str("\n\n");
                }
                opening.push_str(content);
            }
        }
        if opening != original {
            match conn.execute(
                "UPDATE characters SET theater_opening=?1 WHERE CAST(id AS INTEGER)=?2",
                rusqlite::params![opening, character_id],
            ) {
                Ok(1) => {}
                Ok(n) => {
                    app_log(
                        db_path,
                        "ERROR",
                        "migration.openings",
                        &format!(
                            "角色 id={character_id} 开场白写入影响 {n} 行，{} 条 opening 保留不删",
                            items.len()
                        ),
                    );
                    continue;
                }
                Err(e) => {
                    app_log(
                        db_path,
                        "ERROR",
                        "migration.openings",
                        &format!(
                            "角色 id={character_id} 开场白写入失败（{e}），{} 条 opening 保留不删",
                            items.len()
                        ),
                    );
                    continue;
                }
            }
        }
        // 内容已确切在 theater_opening 里，才逐行删这几条。
        for (id, _) in &items {
            if let Err(e) = conn.execute(
                "DELETE FROM messages WHERE CAST(id AS INTEGER)=?1 \
                 AND CAST(kind AS TEXT)='daily' AND CAST(msg_type AS TEXT)='opening'",
                [id],
            ) {
                app_log(
                    db_path,
                    "ERROR",
                    "migration.openings",
                    &format!("已迁移的 opening id={id} 删除失败，下次启动重试：{e}"),
                );
            }
        }
    }
    Ok(())
}

/// 存量世界书自动重标（每次启动幂等跑）：旧版本导入的世界书全是 L0，
/// 剧场级/暧昧档条目会漏进日常。逐条按内容分级，只升不降——
/// 手动标高的不降回，标低的升到应有分级（L2 只进剧场）。
/// 严格类型容错（NULL/数字/BLOB 先 CAST）；单行读不出/写失败只跳过
/// 那一行并记日志，不让整表迁移失败、更不挡启动。
fn migrate_world_entry_levels(conn: &Connection, db_path: &Path) -> Result<(), String> {
    // 角色文本（整卡判定段落）：列可能不存在于极旧库，查不到就只按条目聚合。
    let mut char_sections: std::collections::HashMap<i64, Vec<String>> =
        std::collections::HashMap::new();
    if let Ok(mut stmt) = conn.prepare(
        "SELECT CAST(id AS INTEGER),COALESCE(CAST(description AS TEXT),''),\
         COALESCE(CAST(summary AS TEXT),''),COALESCE(CAST(theater_opening AS TEXT),''),\
         COALESCE(CAST(card_system_prompt AS TEXT),''),\
         COALESCE(CAST(card_post_history AS TEXT),'') FROM characters",
    ) {
        if let Ok(mapped) = stmt.query_map([], |r| {
            Ok((
                r.get::<_, i64>(0)?,
                vec![
                    r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?,
                    r.get::<_, String>(3)?,
                    r.get::<_, String>(4)?,
                    r.get::<_, String>(5)?,
                ],
            ))
        }) {
            for row in mapped.flatten() {
                char_sections.insert(row.0, row.1);
            }
        }
    }
    let mut stmt = conn
        .prepare(
            "SELECT CAST(id AS INTEGER),CAST(character_id AS INTEGER),\
             COALESCE(CAST(keywords AS TEXT),''),\
             COALESCE(CAST(content AS TEXT),''),COALESCE(CAST(level AS TEXT),'L0'),\
             COALESCE(CAST(level_manual AS INTEGER),0) \
             FROM world_entries ORDER BY CAST(character_id AS INTEGER),CAST(id AS INTEGER)",
        )
        .map_err(|e| e.to_string())?;
    let mapped = stmt
        .query_map([], |r| {
            Ok((
                r.get::<_, i64>(0)?,
                r.get::<_, i64>(1)?,
                r.get::<_, String>(2)?,
                r.get::<_, String>(3)?,
                r.get::<_, String>(4)?,
                r.get::<_, i64>(5)?,
            ))
        })
        .map_err(|e| e.to_string())?;
    let mut rows: Vec<(i64, i64, String, String, String, i64)> = Vec::new();
    let mut unreadable = 0usize;
    for row in mapped {
        match row {
            Ok(row) => rows.push(row),
            Err(_) => unreadable += 1,
        }
    }
    drop(stmt);
    if unreadable > 0 {
        app_log(
            db_path,
            "ERROR",
            "migration.world_levels",
            &format!("有 {unreadable} 条世界书读不出，跳过重标保留原样"),
        );
    }
    // 按角色分组整卡判定（标注诚实批）：含蓄设定跨条聚合抬升，
    // 明显日常保留，手动改过的不覆盖，只升不降。
    let mut i = 0usize;
    while i < rows.len() {
        let cid = rows[i].1;
        let mut j = i;
        while j < rows.len() && rows[j].1 == cid {
            j += 1;
        }
        let group = &rows[i..j];
        let sections_owned = char_sections.get(&cid).cloned().unwrap_or_default();
        let section_refs: Vec<&str> = sections_owned.iter().map(|t| t.as_str()).collect();
        let entries: Vec<(String, String, crate::domain::Level)> = group
            .iter()
            .map(|(_, _, k, c, l, _)| {
                (k.clone(), c.clone(),
                 crate::domain::Level::parse(l).unwrap_or(crate::domain::Level::L0))
            })
            .collect();
        let assessment = crate::domain::assess_card_level(&section_refs, &entries);
        for (idx, (id, _, keywords, content, level, manual)) in group.iter().enumerate() {
            if *manual != 0 {
                continue;
            }
            let current = crate::domain::Level::parse(level)
                .unwrap_or(crate::domain::Level::L0);
            let next = current
                .max(crate::domain::classify_world_entry_level(keywords, content))
                .max(assessment.entry_levels[idx]);
            if next != current {
                if let Err(e) = conn.execute(
                    "UPDATE world_entries SET level=?1 WHERE CAST(id AS INTEGER)=?2",
                    rusqlite::params![next.as_str(), id],
                ) {
                    app_log(
                        db_path,
                        "ERROR",
                        "migration.world_levels",
                        &format!("世界书 id={id} 重标写入失败，保留原分级：{e}"),
                    );
                }
            }
        }
        i = j;
    }
    Ok(())
}

pub fn get_setting(conn: &Connection, key: &str) -> String {
    // 严格类型容错：旧库 value 可能是 NULL/数字/BLOB，CAST 后再读，
    // 不因类型怪异就当成空值（尤其 api_key）。
    conn.query_row(
        "SELECT COALESCE(CAST(value AS TEXT),'') FROM settings WHERE CAST(key AS TEXT)=?1",
        [key],
        |r| r.get::<_, String>(0),
    )
    .unwrap_or_default()
}

pub fn set_setting(conn: &Connection, key: &str, value: &str) -> Result<(), String> {
    conn.execute(
        "INSERT INTO settings(key, value) VALUES(?1, ?2) \
         ON CONFLICT(key) DO UPDATE SET value=excluded.value",
        rusqlite::params![key, value],
    )
    .map_err(|e| e.to_string())?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_db(tag: &str) -> std::path::PathBuf {
        let dir = std::env::temp_dir().join(format!("tazai-db-test-{}-{tag}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir.join("tazai.db")
    }

    #[test]
    fn persona_gender_columns_additive_migration_0118() {
        // 旧库身份/场次无性别列：只加法补列，存量行保留且默认未填。
        let db = temp_db("persona-gender-0118");
        {
            let conn = open_conn(&db).unwrap();
            conn.execute_batch(
                "CREATE TABLE theater_personas(id INTEGER PRIMARY KEY AUTOINCREMENT, \
                   name TEXT NOT NULL, description TEXT NOT NULL DEFAULT '', \
                   created_at TEXT NOT NULL DEFAULT '', last_used_at TEXT NOT NULL DEFAULT '');\
                 INSERT INTO theater_personas(name,description) VALUES('主管','部门主管');\
                 CREATE TABLE theater_sessions(id INTEGER PRIMARY KEY AUTOINCREMENT, \
                   character_id INTEGER NOT NULL, title TEXT NOT NULL DEFAULT '', \
                   scene_prompt TEXT NOT NULL DEFAULT '', level TEXT NOT NULL DEFAULT 'L0', \
                   status TEXT NOT NULL DEFAULT 'active', persona_name TEXT NOT NULL DEFAULT '', \
                   persona_desc TEXT NOT NULL DEFAULT '', created_at TEXT NOT NULL DEFAULT '');\
                 INSERT INTO theater_sessions(character_id,persona_name) VALUES(1,'主管');",
            )
            .unwrap();
        }
        init_db(&db).unwrap();
        init_db(&db).unwrap(); // 重复启动幂等
        let conn = open_conn(&db).unwrap();
        let (name, gender, pronoun): (String, String, String) = conn
            .query_row(
                "SELECT name,gender,pronoun FROM theater_personas",
                [],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .unwrap();
        assert_eq!((name.as_str(), gender.as_str(), pronoun.as_str()), ("主管", "", ""));
        let (pg, pp): (String, String) = conn
            .query_row(
                "SELECT persona_gender,persona_pronoun FROM theater_sessions",
                [],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .unwrap();
        assert_eq!((pg.as_str(), pp.as_str()), ("", ""));
    }

    #[test]
    fn copy_atomic_copies_overwrites_and_leaves_no_tmp() {
        // D 批 fsync 后行为不变：内容原样、覆盖旧目标、不留 .tmp。
        let db = temp_db("copy-atomic");
        let dir = db.parent().unwrap().to_path_buf();
        let src = dir.join("src.db");
        let dst = dir.join("dst.db");
        std::fs::write(&src, b"snapshot-bytes").unwrap();
        std::fs::write(&dst, b"old").unwrap();
        copy_atomic(&src, &dst).unwrap();
        assert_eq!(std::fs::read(&dst).unwrap(), b"snapshot-bytes");
        assert!(!dir.join("dst.db.tmp").exists());
        // 源不存在：报错且不留 .tmp、不动已有目标。
        assert!(copy_atomic(&dir.join("gone.db"), &dst).is_err());
        assert_eq!(std::fs::read(&dst).unwrap(), b"snapshot-bytes");
        assert!(!dir.join("dst.db.tmp").exists());
    }

    #[test]
    fn open_conn_sets_busy_timeout() {
        // M3：并发写等锁 5 秒，不立刻 SQLITE_BUSY 丢消息。
        let db = temp_db("busy-timeout");
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        let timeout: i64 = conn
            .query_row("PRAGMA busy_timeout", [], |r| r.get(0))
            .unwrap();
        assert_eq!(timeout, 5000);
    }

    #[test]
    fn address_term_manual_column_migrates_additively() {
        // C 批 S3：旧库没有 address_term_manual 列时只加法补列，
        // 存量称呼原样保留、标记默认 0（自动）；重复 init 幂等不重置。
        let db = temp_db("address-manual");
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        conn.execute(
            "INSERT INTO characters(name,created_at) VALUES('阿渔','2026-12-28T00:00:00Z')",
            [],
        )
        .unwrap();
        let cid = conn.last_insert_rowid();
        conn.execute(
            "INSERT INTO relationships(character_id,address_term) VALUES(?1,'队长')",
            [cid],
        )
        .unwrap();
        // 模拟旧库：去掉新列再启动迁移
        conn.execute_batch("ALTER TABLE relationships DROP COLUMN address_term_manual;")
            .unwrap();
        drop(conn);
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        let (term, manual): (String, i64) = conn
            .query_row(
                "SELECT address_term,address_term_manual FROM relationships WHERE character_id=?1",
                [cid],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .unwrap();
        assert_eq!((term.as_str(), manual), ("队长", 0));
        conn.execute(
            "UPDATE relationships SET address_term_manual=1 WHERE character_id=?1",
            [cid],
        )
        .unwrap();
        drop(conn);
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        let manual: i64 = conn
            .query_row(
                "SELECT address_term_manual FROM relationships WHERE character_id=?1",
                [cid],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(manual, 1, "重复迁移不得重置手动标记");
    }

    #[test]
    fn migrate_daily_opening_to_theater_opening() {
        let db = temp_db("opening");
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        conn.execute(
            "INSERT INTO characters(name,created_at) VALUES('阿渔','2026-12-28T00:00:00Z')",
            [],
        )
        .unwrap();
        let cid = conn.last_insert_rowid();
        // 旧库形态：daily opening 消息 + 一条正常日常消息
        conn.execute(
            "INSERT INTO messages(character_id,kind,msg_type,role,content,level,created_at) \
             VALUES(?1,'daily','opening','assistant','（推开门）你来啦。','L0','2026-12-28T00:00:00Z')",
            [cid],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO messages(character_id,kind,msg_type,role,content,level,created_at) \
             VALUES(?1,'daily','chat','user','在吗','L0','2026-12-28T00:01:00Z')",
            [cid],
        )
        .unwrap();
        drop(conn);
        // 重新 init 触发迁移：opening 搬到 theater_opening 并删除，日常消息保留
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        let opening: String = conn
            .query_row(
                "SELECT theater_opening FROM characters WHERE id=?1",
                [cid],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(opening, "（推开门）你来啦。");
        let daily_openings: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM messages WHERE kind='daily' AND msg_type='opening'",
                [],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(daily_openings, 0);
        let daily_chats: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM messages WHERE kind='daily' AND msg_type='chat'",
                [],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(daily_chats, 1);
        drop(conn);
        // 幂等：再 init 不丢、不重复追加
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        let opening: String = conn
            .query_row(
                "SELECT theater_opening FROM characters WHERE id=?1",
                [cid],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(opening, "（推开门）你来啦。");
    }

    #[test]
    fn world_entry_levels_migrated_upgrade_only() {
        let db = temp_db("world-levels");
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        conn.execute(
            "INSERT INTO characters(name,created_at) VALUES('阿渔','2026-12-28T00:00:00Z')",
            [],
        )
        .unwrap();
        let cid = conn.last_insert_rowid();
        // 旧库形态：导入条目全 L0；另有一条手动标 L2 的日常条目
        for (kw, content, level) in [
            ("码头", "码头清晨最热闹。", "L0"),
            ("约会", "她约会时总爱撒娇。", "L0"),
            ("秘密", "涉及裸体与性爱的设定。", "L0"),
            ("手动", "普通日常设定。", "L2"),
        ] {
            conn.execute(
                "INSERT INTO world_entries(character_id,keywords,content,level,enabled) \
                 VALUES(?1,?2,?3,?4,1)",
                rusqlite::params![cid, kw, content, level],
            )
            .unwrap();
        }
        drop(conn);
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        let levels: Vec<String> = conn
            .prepare("SELECT level FROM world_entries ORDER BY id ASC")
            .unwrap()
            .query_map([], |r| r.get(0))
            .unwrap()
            .filter_map(|r| r.ok())
            .collect();
        // 剧场级升 L2、暧昧档升 L1、日常留 L0、手动 L2 不降
        assert_eq!(levels, vec!["L0", "L1", "L2", "L2"]);
    }

    #[test]
    fn prompt_pack_not_seeded_in_fresh_db() {
        // 全新库不种子 prompt_pack、不自动装任何剧场级插件。
        let db = temp_db("pack");
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        assert_eq!(get_setting(&conn, "prompt_pack"), "");
        assert!(!crate::plugins::theater_level_installed(&conn));
    }

    #[test]
    fn legacy_settings_migrate_to_primary_profile() {
        // 旧库形态：settings 单配置，model=deepseek-chat，带密钥。
        let db = temp_db("profiles-legacy");
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        conn.execute("DELETE FROM model_profiles", []).unwrap();
        set_setting(&conn, "base_url", "https://api.deepseek.com").unwrap();
        set_setting(&conn, "api_key", "sk-legacy-1234").unwrap();
        set_setting(&conn, "model", "deepseek-chat").unwrap();
        drop(conn);
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        // settings 旧默认迁移为 flash，密钥不丢，迁成一条主配置
        assert_eq!(get_setting(&conn, "model"), "deepseek-flash");
        assert_eq!(get_setting(&conn, "api_key"), "sk-legacy-1234");
        let (name, base, key, model, primary, fallback): (String, String, String, String, i64, i64) =
            conn.query_row(
                "SELECT name,base_url,api_key,model,is_primary,is_fallback FROM model_profiles",
                [],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?, r.get(5)?)),
            )
            .unwrap();
        assert_eq!(name, "默认配置");
        assert_eq!(base, "https://api.deepseek.com");
        assert_eq!(key, "sk-legacy-1234");
        assert_eq!(model, "deepseek-flash");
        assert_eq!((primary, fallback), (1, 0));
        drop(conn);
        // 幂等：再 init 不重复建配置、不覆盖
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        let count: i64 = conn
            .query_row("SELECT COUNT(*) FROM model_profiles", [], |r| r.get(0))
            .unwrap();
        assert_eq!(count, 1);
    }

    #[test]
    fn custom_model_not_overwritten_by_migration() {
        let db = temp_db("profiles-custom");
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        conn.execute("DELETE FROM model_profiles", []).unwrap();
        set_setting(&conn, "base_url", "https://example.com/v1/").unwrap();
        set_setting(&conn, "api_key", "sk-custom-9999").unwrap();
        set_setting(&conn, "model", "my-own-model").unwrap();
        drop(conn);
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        assert_eq!(get_setting(&conn, "model"), "my-own-model");
        let (base, key, model): (String, String, String) = conn
            .query_row("SELECT base_url,api_key,model FROM model_profiles", [], |r| {
                Ok((r.get(0)?, r.get(1)?, r.get(2)?))
            })
            .unwrap();
        assert_eq!(base, "https://example.com/v1");
        assert_eq!(key, "sk-custom-9999");
        assert_eq!(model, "my-own-model");
        // 全新库默认模型是 deepseek-flash
        let db2 = temp_db("profiles-fresh");
        init_db(&db2).unwrap();
        let conn2 = open_conn(&db2).unwrap();
        assert_eq!(get_setting(&conn2, "model"), "deepseek-flash");
    }

    fn insert_character(db: &Path, name: &str) {
        let conn = open_conn(db).unwrap();
        conn.execute(
            "INSERT INTO characters(name,created_at) VALUES(?1,'2026-12-28T00:00:00Z')",
            [name],
        )
        .unwrap();
    }

    #[test]
    fn fresh_db_has_no_backup_and_starts_empty() {
        let db = temp_db("safeguard-fresh");
        init_db(&db).unwrap();
        assert_eq!(character_count(&db), Some(0));
        assert!(list_backups(&backup_dir(&db)).is_empty());
    }

    #[test]
    fn startup_backup_created_and_pruned_to_keep() {
        let db = temp_db("safeguard-prune");
        init_db(&db).unwrap();
        insert_character(&db, "阿渔");
        // 连开 7 次：每次迁移前备份一份，最终只留最近 5 份
        for _ in 0..7 {
            init_db(&db).unwrap();
        }
        let backups = list_backups(&backup_dir(&db));
        assert_eq!(backups.len(), BACKUP_KEEP);
        // 留下的备份里有角色（checkpoint 后复制，不是空壳）
        assert!(backups.iter().all(|p| character_count(p) == Some(1)));
        assert_eq!(character_count(&db), Some(1));
    }

    #[test]
    fn empty_current_db_restored_from_backup_and_empty_preserved() {
        let db = temp_db("safeguard-restore");
        init_db(&db).unwrap();
        insert_character(&db, "阿渔");
        init_db(&db).unwrap(); // 备份里已有角色
        // 模拟覆盖安装后库被换成空库：删光角色（不置主动删光标记）
        let conn = open_conn(&db).unwrap();
        conn.execute("DELETE FROM characters", []).unwrap();
        drop(conn);
        init_db(&db).unwrap();
        // 角色自动恢复
        assert_eq!(character_count(&db), Some(1));
        let conn = open_conn(&db).unwrap();
        let name: String = conn
            .query_row("SELECT name FROM characters", [], |r| r.get(0))
            .unwrap();
        assert_eq!(name, "阿渔");
        drop(conn);
        // 空库副本被保留
        let preserved: Vec<_> = std::fs::read_dir(backup_dir(&db))
            .unwrap()
            .filter_map(|e| e.ok())
            .filter(|e| {
                e.file_name()
                    .to_string_lossy()
                    .starts_with(EMPTY_PRESERVED_PREFIX)
            })
            .collect();
        assert_eq!(preserved.len(), 1);
        assert_eq!(character_count(&preserved[0].path()), Some(0));
    }

    #[test]
    fn intentionally_emptied_db_is_not_restored() {
        let db = temp_db("safeguard-intentional");
        init_db(&db).unwrap();
        insert_character(&db, "阿渔");
        init_db(&db).unwrap(); // 备份里已有角色
        // 用户自己删光全部角色（delete 接口置标记）
        let conn = open_conn(&db).unwrap();
        conn.execute("DELETE FROM characters", []).unwrap();
        set_setting(&conn, INTENTIONALLY_EMPTIED_KEY, "1").unwrap();
        drop(conn);
        init_db(&db).unwrap();
        assert_eq!(character_count(&db), Some(0));
        // 重新有角色后标记清除
        insert_character(&db, "新角色");
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        assert_eq!(get_setting(&conn, INTENTIONALLY_EMPTIED_KEY), "0");
    }

    #[test]
    fn old_db_missing_columns_and_nulls_migrates() {
        // 0.0.14 回归：旧表缺基础列 + NULL 行，init 后列补齐可读。
        let db = temp_db("old-missing-cols");
        let conn = Connection::open(&db).unwrap();
        conn.execute_batch(
            "CREATE TABLE characters(id INTEGER PRIMARY KEY, name TEXT, summary TEXT);
             INSERT INTO characters VALUES(1,'阿渔',NULL);
             CREATE TABLE relationships(character_id INTEGER PRIMARY KEY);
             INSERT INTO relationships VALUES(1);",
        ).unwrap();
        drop(conn);
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        let summary: Option<String> = conn.query_row(
            "SELECT summary FROM characters WHERE id=1", [], |r| r.get(0)).unwrap();
        assert_eq!(summary, None); // NULL 由 load_character 的 COALESCE 兜底
        let closeness: f64 = conn.query_row(
            "SELECT closeness FROM relationships WHERE character_id=1", [], |r| r.get(0)).unwrap();
        assert!((closeness - 0.05).abs() < 1e-9);
        // 记性档位只加法补列：存量角色默认均衡，重复启动不改。
        let tier: String = conn.query_row(
            "SELECT memory_tier FROM characters WHERE id=1", [], |r| r.get(0)).unwrap();
        assert_eq!(tier, "balanced");
        drop(conn);
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        let tier: String = conn.query_row(
            "SELECT memory_tier FROM characters WHERE id=1", [], |r| r.get(0)).unwrap();
        assert_eq!(tier, "balanced");
    }

    #[test]
    fn unreadable_current_db_is_not_overwritten_by_restore() {
        // 当前库角色数读不出（characters 表不存在）时绝不当 0 覆盖恢复。
        let db = temp_db("safeguard-unreadable");
        init_db(&db).unwrap();
        insert_character(&db, "阿渔");
        init_db(&db).unwrap(); // 备份里已有角色
        assert!(list_backups(&backup_dir(&db))
            .iter()
            .any(|p| character_count(p) == Some(1)));
        // 把当前库换成一个没有 characters 表的合法库（带自己的 settings）
        let _ = std::fs::remove_file(wal_sidecar_path(&db));
        std::fs::remove_file(&db).unwrap();
        let conn = Connection::open(&db).unwrap();
        conn.execute_batch(
            "CREATE TABLE settings(key TEXT PRIMARY KEY, value TEXT NOT NULL DEFAULT '');
             INSERT INTO settings VALUES('user_name','别覆盖我');",
        )
        .unwrap();
        drop(conn);
        init_db(&db).unwrap();
        // 没有被备份覆盖：角色仍为 0（表是迁移新建的），原 settings 还在
        assert_eq!(character_count(&db), Some(0));
        let conn = open_conn(&db).unwrap();
        assert_eq!(get_setting(&conn, "user_name"), "别覆盖我");
        drop(conn);
        assert!(read_logs(&db).contains("角色数读不出"));
    }

    #[test]
    fn checkpoint_failure_skips_snapshot_and_restore() {
        // 库文件损坏 -> checkpoint 失败：不快照、不恢复、不覆盖原文件。
        let db = temp_db("safeguard-checkpoint-fail");
        init_db(&db).unwrap();
        insert_character(&db, "阿渔");
        init_db(&db).unwrap();
        let backups_before = list_backups(&backup_dir(&db)).len();
        let garbage = b"not a sqlite database at all, just garbage bytes".to_vec();
        std::fs::write(&db, &garbage).unwrap();
        let _ = std::fs::remove_file(wal_sidecar_path(&db));
        assert!(init_db(&db).is_err());
        assert_eq!(std::fs::read(&db).unwrap(), garbage);
        assert_eq!(list_backups(&backup_dir(&db)).len(), backups_before);
        let logs = read_logs(&db);
        assert!(logs.contains("db.checkpoint"), "{logs}");
        assert!(logs.contains("migration"), "{logs}");
    }

    #[test]
    fn prune_never_deletes_unreadable_backup() {
        let db = temp_db("prune-unreadable");
        init_db(&db).unwrap();
        insert_character(&db, "阿渔");
        let dir = backup_dir(&db);
        std::fs::create_dir_all(&dir).unwrap();
        // 最旧一份是读不出的垃圾文件，其余是可读的空库副本
        let garbage = dir.join("tazai-backup-00000000-000000-000.db");
        std::fs::write(&garbage, b"garbage").unwrap();
        for n in 1..=6 {
            std::fs::copy(&db, dir.join(format!("tazai-backup-20260101-00000{n}-000.db"))).unwrap();
        }
        prune_backups(&db, &dir);
        assert!(garbage.exists(), "读不出的备份绝不能删");
    }

    #[test]
    fn daily_opening_unreadable_and_orphan_rows_are_kept() {
        let db = temp_db("opening-unreadable");
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        conn.execute(
            "INSERT INTO characters(name,created_at) VALUES('阿渔','2026-12-28T00:00:00Z')",
            [],
        )
        .unwrap();
        let cid = conn.last_insert_rowid();
        conn.execute_batch("PRAGMA foreign_keys=OFF;").unwrap();
        // 一条正常 opening、一条内容为非法 UTF-8 BLOB 的 opening、
        // 一条指向不存在角色的 opening
        conn.execute(
            "INSERT INTO messages(character_id,kind,msg_type,role,content,level,created_at) \
             VALUES(?1,'daily','opening','assistant','正常开场白','L0','2026-12-28T00:00:00Z')",
            [cid],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO messages(character_id,kind,msg_type,role,content,level,created_at) \
             VALUES(?1,'daily','opening','assistant',x'fffe','L0','2026-12-28T00:00:00Z')",
            [cid],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO messages(character_id,kind,msg_type,role,content,level,created_at) \
             VALUES(9999,'daily','opening','assistant','孤儿开场白','L0','2026-12-28T00:00:00Z')",
            [],
        )
        .unwrap();
        drop(conn);
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        let opening: String = conn
            .query_row("SELECT theater_opening FROM characters WHERE id=?1", [cid], |r| r.get(0))
            .unwrap();
        assert_eq!(opening, "正常开场白");
        // 读不出的 BLOB 行与孤儿行都还在，没被整表删除抹掉
        let remaining: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM messages WHERE kind='daily' AND msg_type='opening'",
                [],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(remaining, 2);
        drop(conn);
        assert!(read_logs(&db).contains("migration.openings"));
    }

    #[test]
    fn world_level_migration_tolerates_blob_types() {
        let db = temp_db("world-blob");
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        conn.execute(
            "INSERT INTO characters(name,created_at) VALUES('阿渔','2026-12-28T00:00:00Z')",
            [],
        )
        .unwrap();
        let cid = conn.last_insert_rowid();
        // keywords/content 以 BLOB 形态存（严格 String 读取会整行失败）
        conn.execute(
            "INSERT INTO world_entries(character_id,keywords,content,level,enabled) \
             VALUES(?1,CAST('秘密' AS BLOB),CAST('涉及裸体与性爱的设定。' AS BLOB),'L0',1)",
            [cid],
        )
        .unwrap();
        drop(conn);
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        let level: String = conn
            .query_row("SELECT level FROM world_entries", [], |r| r.get(0))
            .unwrap();
        assert_eq!(level, "L2");
    }

    #[test]
    fn logs_redact_secrets_and_chat_and_rotate() {
        let db = temp_db("logs");
        app_log(
            &db,
            "INFO",
            "test.event",
            "api_key=sk-1234567890abcdef Authorization: Bearer abcdefghij content=这是聊天原文不要落盘",
        );
        app_log(&db, "bogus\nlevel", "bad event\ninjected", "第二行");
        let logs = read_logs(&db);
        assert!(!logs.contains("sk-1234567890abcdef"), "{logs}");
        assert!(!logs.contains("abcdefghij"), "{logs}");
        assert!(!logs.contains("这是聊天原文不要落盘"), "{logs}");
        assert!(logs.contains("[已脱敏]"), "{logs}");
        assert!(!logs.contains("injected"), "{logs}");
        // 512KB 轮转：先把当前日志填满，再写一条应轮转到 .log.1
        let path = log_path(&db);
        std::fs::write(&path, vec![b'x'; (LOG_MAX_BYTES + 1) as usize]).unwrap();
        app_log(&db, "INFO", "test.rotate", "轮转后的一行");
        assert!(rotated_log_path(&db).exists());
        assert!(std::fs::metadata(&path).unwrap().len() < LOG_MAX_BYTES);
        assert!(read_logs(&db).contains("轮转后的一行"));
        // 清空后只剩清空记录
        clear_logs(&db);
        let logs = read_logs(&db);
        assert!(logs.contains("日志已清空"), "{logs}");
        assert!(!logs.contains("轮转后的一行"), "{logs}");
        // 坏字节不让整份日志读不出来
        std::fs::write(&path, [0xff, 0xfe, b'\n']).unwrap();
        assert!(!read_logs(&db).is_empty());
    }

    #[test]
    fn wal_data_is_checkpointed_into_snapshot() {
        // 写入连接还开着、数据可能还在 -wal 里时启动，快照也必须含角色。
        let db = temp_db("safeguard-wal");
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        conn.execute(
            "INSERT INTO characters(name,created_at) VALUES('阿渔','2026-12-28T00:00:00Z')",
            [],
        )
        .unwrap();
        init_db(&db).unwrap();
        drop(conn);
        let backups = list_backups(&backup_dir(&db));
        assert!(!backups.is_empty());
        assert_eq!(character_count(&backups[0]), Some(1));
        assert_eq!(character_count(&db), Some(1));
    }

    #[test]
    fn fresh_db_installs_no_theater_level_plugin() {
        // 全新安装：不自动装任何插件、不种子剧场级开关/词包，重启不复活。
        let db = temp_db("theater-fresh");
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        assert!(!crate::plugins::theater_level_installed(&conn));
        let seeded: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM settings WHERE key IN ('theater_level_global','prompt_pack')",
                [],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(seeded, 0);
        drop(conn);
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        assert!(!crate::plugins::theater_level_installed(&conn));
    }

    #[test]
    fn legacy_db_does_not_auto_install_but_keeps_switches() {
        // 老库（旧字段名 nsfw_global/nsfw_enabled、旧词包文本）：升级不
        // 自动装包，开关值迁到中性名保留，旧 settings 键删除，词包文本
        // 原样保留，用户手动装包时词包迁入。重复 init 幂等不回滚新值。
        let db = temp_db("theater-legacy");
        {
            let conn = open_conn(&db).unwrap();
            conn.execute_batch(
                "CREATE TABLE settings(key TEXT PRIMARY KEY, value TEXT NOT NULL DEFAULT '');\
                 CREATE TABLE character_prefs(character_id INTEGER PRIMARY KEY,\
                   nsfw_enabled INTEGER NOT NULL DEFAULT 0,\
                   proactive_freq TEXT NOT NULL DEFAULT 'normal',\
                   level TEXT NOT NULL DEFAULT 'L0');\
                 INSERT INTO settings(key,value) VALUES('nsfw_global','1'),('prompt_pack','我的旧词包');\
                 INSERT INTO character_prefs(character_id,nsfw_enabled) VALUES(1,1);",
            )
            .unwrap();
        }
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        assert!(!crate::plugins::theater_level_installed(&conn));
        assert_eq!(get_setting(&conn, "theater_level_global"), "1");
        assert_eq!(get_setting(&conn, "nsfw_global"), "");
        assert_eq!(get_setting(&conn, "prompt_pack"), "我的旧词包");
        let enabled: i64 = conn
            .query_row(
                "SELECT theater_level_enabled FROM character_prefs WHERE character_id=1",
                [],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(enabled, 1);
        // 新值改掉后重复 init 不被旧列残值覆盖。
        conn.execute(
            "UPDATE character_prefs SET theater_level_enabled=0 WHERE character_id=1",
            [],
        )
        .unwrap();
        drop(conn);
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        assert!(!crate::plugins::theater_level_installed(&conn));
        let enabled: i64 = conn
            .query_row(
                "SELECT theater_level_enabled FROM character_prefs WHERE character_id=1",
                [],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(enabled, 0);
    }

    #[test]
    fn extension_columns_additive_migration_020() {
        // 旧库 plugins/character_extensions/memories 无 0.2.0 新列：
        // 只加法补列，存量行保留、默认无声明/未签名/无来源。
        let db = temp_db("extension-020");
        {
            let conn = open_conn(&db).unwrap();
            conn.execute_batch(
                "CREATE TABLE characters(id INTEGER PRIMARY KEY, name TEXT NOT NULL);\
                 INSERT INTO characters(id,name) VALUES(1,'小满');\
                 CREATE TABLE plugins(id TEXT PRIMARY KEY, name TEXT NOT NULL DEFAULT '',\
                   version TEXT NOT NULL DEFAULT '', author TEXT NOT NULL DEFAULT '',\
                   description TEXT NOT NULL DEFAULT '', manifest_json TEXT NOT NULL,\
                   enabled_instructions_json TEXT NOT NULL DEFAULT '[]',\
                   installed_at TEXT NOT NULL DEFAULT '', updated_at TEXT NOT NULL DEFAULT '');\
                 INSERT INTO plugins(id,name,manifest_json) \
                   VALUES('com.example.old','旧包','{\"id\":\"com.example.old\"}');\
                 CREATE TABLE character_extensions(character_id INTEGER PRIMARY KEY,\
                   package_id TEXT NOT NULL DEFAULT '', source_sha256 TEXT NOT NULL DEFAULT '',\
                   manifest_json TEXT NOT NULL DEFAULT '', created_at TEXT NOT NULL DEFAULT '');\
                 INSERT INTO character_extensions(character_id,package_id) VALUES(1,'pkg-old');\
                 CREATE TABLE memories(id INTEGER PRIMARY KEY AUTOINCREMENT,\
                   character_id INTEGER NOT NULL, content TEXT NOT NULL,\
                   importance REAL NOT NULL DEFAULT 0.5, strength REAL NOT NULL DEFAULT 0.8,\
                   level TEXT NOT NULL DEFAULT 'L0', last_touched TEXT NOT NULL,\
                   created_at TEXT NOT NULL);\
                 INSERT INTO memories(character_id,content,last_touched,created_at) \
                   VALUES(1,'旧记忆','2026-12-30T00:00:00Z','2026-12-30T00:00:00Z');",
            )
            .unwrap();
        }
        init_db(&db).unwrap();
        // 重复启动幂等。
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        let (applies, sig, name): (String, String, String) = conn
            .query_row(
                "SELECT applies_to_json,signature_status,name FROM plugins \
                 WHERE id='com.example.old'",
                [],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .unwrap();
        assert_eq!(applies, "");
        assert_eq!(sig, "unsigned");
        assert_eq!(name, "旧包");
        let (pkg, sig): (String, String) = conn
            .query_row(
                "SELECT package_id,signature_status FROM character_extensions \
                 WHERE character_id=1",
                [],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .unwrap();
        assert_eq!(pkg, "pkg-old");
        assert_eq!(sig, "unsigned");
        let (content, source): (String, String) = conn
            .query_row("SELECT content,source FROM memories", [], |r| {
                Ok((r.get(0)?, r.get(1)?))
            })
            .unwrap();
        assert_eq!(content, "旧记忆");
        assert_eq!(source, "");
    }

    #[test]
    fn daily_facts_table_additive_migration_050() {
        // 0.5.0 今日事实单：新表+尝试标记列只加法，重复 init 幂等，
        // 同角色同日唯一（upsert 覆盖不重复行）。
        let db = temp_db("daily-facts-050");
        init_db(&db).unwrap();
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        conn.execute(
            "INSERT INTO characters(name,created_at) VALUES('小满','2027-01-02T00:00:00Z')",
            [],
        ).unwrap();
        let cid = conn.last_insert_rowid();
        conn.execute(
            "INSERT INTO daily_facts(character_id,fact_date,where_text) VALUES(?1,'2027-01-02','在家')",
            [cid],
        ).unwrap();
        let dup = conn.execute(
            "INSERT INTO daily_facts(character_id,fact_date,where_text) VALUES(?1,'2027-01-02','在外')",
            [cid],
        );
        assert!(dup.is_err(), "同角色同日事实单应唯一");
        let attempt: String = conn.query_row(
            "SELECT COALESCE(daily_fact_attempt_date,'x') FROM character_prefs WHERE character_id=?1",
            [cid], |r| r.get(0)).unwrap_or_else(|_| "no-row".to_string());
        assert!(attempt == "" || attempt == "no-row");
    }

    #[test]
    fn chat_seen_column_migration_sets_baseline() {
        // 旧库无 chat_seen_message_id：只加法补列，存量日常消息设为
        // 已读基线（每角色最大 daily id），升级不全员亮未读；
        // 重复 init 幂等，不把之后的新未读重置掉。
        let db = temp_db("chat-seen-baseline");
        init_db(&db).unwrap();
        let (cid, other, max_daily, other_max) = {
            let conn = open_conn(&db).unwrap();
            let mut ids = Vec::new();
            for name in ["阿渔", "阿禾"] {
                conn.execute(
                    "INSERT INTO characters(name,created_at) \
                     VALUES(?1,'2026-12-28T00:00:00Z')",
                    [name],
                )
                .unwrap();
                ids.push(conn.last_insert_rowid());
            }
            let mut maxes = Vec::new();
            for cid in &ids {
                for (kind, role) in [("daily", "assistant"), ("daily", "user"), ("theater", "assistant")] {
                    conn.execute(
                        "INSERT INTO messages(character_id,kind,msg_type,role,content,level,created_at) \
                         VALUES(?1,?2,'chat',?3,'一句','L0','2026-12-28T00:00:00Z')",
                        rusqlite::params![cid, kind, role],
                    )
                    .unwrap();
                    if kind == "daily" {
                        maxes.push(conn.last_insert_rowid());
                    }
                }
            }
            // 模拟旧库：去掉新列（存量 prefs 行保留）。
            conn.execute(
                "INSERT OR IGNORE INTO character_prefs(character_id) VALUES(?1)",
                [ids[0]],
            )
            .unwrap();
            conn.execute_batch("ALTER TABLE character_prefs DROP COLUMN chat_seen_message_id")
                .unwrap();
            (ids[0], ids[1], maxes[1], maxes[3])
        };
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        for (id, expected) in [(cid, max_daily), (other, other_max)] {
            let seen: i64 = conn
                .query_row(
                    "SELECT chat_seen_message_id FROM character_prefs WHERE character_id=?1",
                    [id],
                    |r| r.get(0),
                )
                .unwrap();
            assert_eq!(seen, expected);
        }
        // 基线之后的新助手日常消息不被重复 init 吞掉。
        conn.execute(
            "INSERT INTO messages(character_id,kind,msg_type,role,content,level,created_at) \
             VALUES(?1,'daily','chat','assistant','新消息','L0','2026-12-28T01:00:00Z')",
            [cid],
        )
        .unwrap();
        drop(conn);
        init_db(&db).unwrap();
        let conn = open_conn(&db).unwrap();
        let seen: i64 = conn
            .query_row(
                "SELECT chat_seen_message_id FROM character_prefs WHERE character_id=?1",
                [cid],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(seen, max_daily);
    }

}
