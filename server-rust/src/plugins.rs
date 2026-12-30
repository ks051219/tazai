//! 插件地基（plugin 分支第一步）：数据包插件，不带可执行代码。
//!
//! 包格式（JSON，带版本标记）：
//! ```json
//! {
//!   "format": "tazai-plugin",
//!   "format_version": 1,
//!   "id": "com.example.pack", "name": "示例包", "version": "1.0.0",
//!   "author": "作者", "description": "说明",
//!   "contents": {
//!     "scenes": [{"id","title","subtitle","level","min_stage","scene_prompt",
//!                  // 连载规则层（0.1.9，选填）：chapter 章节序（0=非连载）、
//!                  // goal 本幕目标、end_condition 结束条件、
//!                  // flags 选择旗标 [{id,label}]、ending 结局名、
//!                  // image 场景图附件路径（如 assets/cover.png，zip 包内）
//!                  "chapter","goal","end_condition","flags","ending","image"}],
//!     "world_entries": [{"id","keywords","secondary_keywords","content",
//!                        "level","is_constant","probability","depth"}],
//!     "prompt_packs": [{"id","name","kind":"instruction|style","level","content"}],
//!     "personality_templates": [{"id","name","summary","description"}],
//!     "status_field_templates": [{"id","name","fields":[{"label","value","level"}]}]
//!   }
//! }
//! ```
//! 向前容错：未知字段/未知内容类型忽略（记 warning），format_version
//! 高于当前已知版本时只解析认识的部分并提示；指令类内容（词包）
//! 导入时默认不生效，用户在确认页勾选才开（见 api 层）。
//!
//! 存储：整包规范化后存 plugins.manifest_json 一行，内容运行时从包里读；
//! 卸载删这一行 + 按角色启用记录，即只删包带进来的东西，用户自建与
//! 角色卡内容（独立表）一根汗毛不动。按角色启用缺行=启用，关掉才落行。

use rusqlite::{params, Connection};
use serde_json::{json, Value};

use crate::db::now_iso;
use crate::domain::{classify_content_level, truncate_chars, Level};

pub const PLUGIN_FORMAT: &str = "tazai-plugin";
pub const PLUGIN_FORMAT_VERSION: i64 = 1;

/// 通用内容分级（中性化）：主应用只认 level 分寸（L0 日常 / L1 暧昧 /
/// L2 剧场级），不内置任何剧场级内容包，也不自动安装任何插件。
/// 剧场级开关入口仅当已装插件含 L2 内容时出现；用户自备的 L2 插件包
/// （含旧格式 kind=jailbreak 的词包）走同一条通用导入链路。

/// 包里是否含剧场级（L2）内容：幕/世界书/词包/状态模板字段任一。
pub fn manifest_has_theater_level(manifest: &Value) -> bool {
    let contents = manifest.get("contents");
    let arr_has_l2 = |key: &str| {
        contents
            .and_then(|c| c.get(key))
            .and_then(|v| v.as_array())
            .map(|a| a.iter().any(|i| i["level"].as_str() == Some("L2")))
            .unwrap_or(false)
    };
    arr_has_l2("scenes")
        || arr_has_l2("world_entries")
        || arr_has_l2("prompt_packs")
        || contents
            .and_then(|c| c.get("status_field_templates"))
            .and_then(|v| v.as_array())
            .map(|ts| {
                ts.iter().any(|t| {
                    t["fields"]
                        .as_array()
                        .map(|fs| fs.iter().any(|f| f["level"].as_str() == Some("L2")))
                        .unwrap_or(false)
                })
            })
            .unwrap_or(false)
}

/// 是否已装任一含剧场级内容的插件（开关入口据此显示，没装全藏）。
pub fn theater_level_installed(conn: &Connection) -> bool {
    list_plugins(conn)
        .0
        .iter()
        .any(|p| manifest_has_theater_level(&p.manifest))
}

/// 剧场级内容是否对某角色可用：入口常驻（自写词包定版），不再要求
/// 先装含剧场级内容的插件包；是否生效由总开关+按角色开关决定。
/// 插件包仍可提供幕/词包，与自写词包共存。
pub fn theater_level_available_for(_conn: &Connection, _character_id: i64) -> bool {
    true
}

/// 剧场级词包编辑目标：已装插件里的 L2 词包。
/// 优先已勾选生效的；旧包的 adult-prompt-pack id 优先（用户编辑过的
/// 那条），其余按安装顺序取第一条。返回 (插件 id, 词包 id, 内容)。
fn theater_level_pack_target(conn: &Connection) -> Option<(String, String, String)> {
    let mut candidates: Vec<(bool, bool, String, String, String)> = Vec::new();
    for plugin in list_plugins(conn).0 {
        if let Some(packs) = plugin.manifest["contents"]["prompt_packs"].as_array() {
            for pack in packs {
                if pack["level"].as_str() == Some("L2") {
                    let pack_id = pack["id"].as_str().unwrap_or_default().to_string();
                    candidates.push((
                        pack_id == "adult-prompt-pack",
                        plugin.enabled_instructions.iter().any(|e| e == &pack_id),
                        plugin.id.clone(),
                        pack_id,
                        pack["content"].as_str().unwrap_or_default().to_string(),
                    ));
                }
            }
        }
    }
    candidates.sort_by(|a, b| (b.0, b.1).cmp(&(a.0, a.1)));
    candidates
        .into_iter()
        .next()
        .map(|(_, _, plugin_id, pack_id, content)| (plugin_id, pack_id, content))
}

/// 设置页剧场级词包当前内容；没装 L2 词包返回 None。
pub fn theater_level_prompt_pack(conn: &Connection) -> Option<String> {
    theater_level_pack_target(conn).map(|(_, _, content)| content)
}

/// 写回剧场级词包编辑并确保它已勾选生效。没装 L2 词包返回 false。
pub fn set_theater_level_prompt_pack(
    conn: &Connection,
    content: &str,
) -> Result<bool, String> {
    let Some((plugin_id, pack_id, _)) = theater_level_pack_target(conn) else {
        return Ok(false);
    };
    let Some(mut plugin) = get_plugin(conn, &plugin_id) else {
        return Ok(false);
    };
    if let Some(packs) = plugin.manifest["contents"]["prompt_packs"].as_array_mut() {
        for pack in packs.iter_mut() {
            if pack["id"].as_str() == Some(pack_id.as_str()) {
                pack["content"] = json!(content);
            }
        }
    }
    if !plugin.enabled_instructions.iter().any(|id| id == &pack_id) {
        plugin.enabled_instructions.push(pack_id);
    }
    conn.execute(
        "UPDATE plugins SET manifest_json=?1, enabled_instructions_json=?2, updated_at=?3 WHERE id=?4",
        params![
            plugin.manifest.to_string(),
            serde_json::to_string(&plugin.enabled_instructions).unwrap_or_else(|_| "[]".into()),
            now_iso(),
            plugin_id
        ],
    )
    .map_err(|e| e.to_string())?;
    Ok(true)
}

const MAX_SCENES: usize = 100;
const MAX_WORLD_ENTRIES: usize = 1_000;
const MAX_PROMPT_PACKS: usize = 50;
const MAX_PERSONALITY_TEMPLATES: usize = 100;
const MAX_STATUS_TEMPLATES: usize = 100;
const MAX_STATUS_FIELDS_PER_TEMPLATE: usize = 50;
const MAX_MANIFEST_BYTES: usize = 8 * 1024 * 1024;
const MAX_LIFE_EVENTS: usize = 500;
const MAX_ROUTINES: usize = 20;
/// 生活事件时段（与 period_of_day 口径一致，any=任意时段）。
pub const LIFE_PERIODS: [&str; 8] = ["清晨", "上午", "中午", "下午", "傍晚", "夜晚", "深夜", "any"];

#[derive(Debug, Clone)]
pub struct PluginScene {
    pub plugin_id: String,
    pub scene_id: String,
    pub title: String,
    pub subtitle: String,
    pub level: Level,
    pub min_stage: i64,
    pub scene_prompt: String,
    /// 连载章节序（0.1.9）：0=非连载普通幕，>=1 按序解锁。
    pub chapter: i64,
    pub goal: String,
    pub end_condition: String,
    /// 选择旗标 (id, label)：模型标记命中后记录并注入后续幕。
    pub flags: Vec<(String, String)>,
    pub ending: String,
    /// 场景图附件路径（zip 包内相对路径，空=无图）。
    pub image: String,
}

#[derive(Debug, Clone)]
pub struct PluginWorldEntry {
    pub plugin_id: String,
    pub entry_id: String,
    pub keywords: String,
    pub secondary_keywords: String,
    pub content: String,
    pub level: Level,
    pub is_constant: bool,
    pub probability: f64,
    pub depth: i64,
}

#[derive(Debug, Clone)]
pub struct PluginPromptPack {
    pub plugin_id: String,
    pub pack_id: String,
    pub name: String,
    pub kind: String, // instruction | style（旧 jailbreak 已映射）
    pub level: Level,
    pub content: String,
}

#[derive(Debug, Clone)]
pub struct InstalledPlugin {
    pub id: String,
    pub name: String,
    pub version: String,
    pub author: String,
    pub description: String,
    pub manifest: Value,
    pub enabled_instructions: Vec<String>,
    pub installed_at: String,
    pub updated_at: String,
}

fn s(v: &Value, key: &str) -> String {
    v.get(key)
        .and_then(|x| x.as_str())
        .unwrap_or_default()
        .trim()
        .to_string()
}

fn valid_slug(id: &str) -> bool {
    !id.is_empty()
        && id.chars().count() <= 96
        && id
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_'))
}

fn parse_level(v: &Value, fallback_text: &str) -> Result<Level, String> {
    match v.get("level") {
        None | Some(Value::Null) => Ok(classify_content_level(fallback_text)),
        Some(Value::String(t)) if t.trim().is_empty() => {
            Ok(classify_content_level(fallback_text))
        }
        Some(Value::String(t)) => {
            Level::parse(t).ok_or_else(|| format!("level 只能是 L0、L1 或 L2，收到「{t}」。"))
        }
        Some(_) => Err("level 必须是字符串（L0/L1/L2）。".to_string()),
    }
}

fn item_id(v: &Value, kind: &str, index: usize, seen: &mut Vec<String>) -> Result<String, String> {
    let raw = s(v, "id");
    let id = if raw.is_empty() {
        format!("{kind}-{}", index + 1)
    } else if valid_slug(&raw) {
        raw
    } else {
        return Err(format!(
            "内容 id「{raw}」不合法：只能用字母、数字、点、横线、下划线。"
        ));
    };
    if seen.iter().any(|x| x == &id) {
        return Err(format!("包里有两条内容用了同一个 id「{id}」，请改掉重复的。"));
    }
    seen.push(id.clone());
    Ok(id)
}

fn arr<'a>(contents: &'a Value, key: &str) -> Result<Vec<&'a Value>, String> {
    match contents.get(key) {
        None | Some(Value::Null) => Ok(Vec::new()),
        Some(Value::Array(a)) => Ok(a.iter().collect()),
        Some(_) => Err(format!("contents.{key} 必须是数组。")),
    }
}

/// 校验并规范化一个插件包。成功返回 (规范化包, warnings)；
/// 失败返回中文错误，调用方整包拒绝、不写任何数据。
pub fn validate_package(raw: &Value) -> Result<(Value, Vec<String>), String> {
    let mut warnings: Vec<String> = Vec::new();
    if !raw.is_object() {
        return Err("插件包必须是 JSON 对象。".to_string());
    }
    if s(raw, "format") != PLUGIN_FORMAT {
        return Err("这不是《TA在》插件包（缺少 format: \"tazai-plugin\" 标记）。".to_string());
    }
    let format_version = raw
        .get("format_version")
        .and_then(|v| v.as_i64())
        .unwrap_or(0);
    if format_version < 1 {
        return Err("插件包缺少 format_version，或版本不合法。".to_string());
    }
    if format_version > PLUGIN_FORMAT_VERSION {
        warnings.push(format!(
            "这个包的格式版本（{format_version}）比当前应用认识的（{PLUGIN_FORMAT_VERSION}）新，只会导入认识的内容，不认识的部分会被忽略。"
        ));
    }
    let id = s(raw, "id");
    if !valid_slug(&id) {
        return Err("插件包 id 不合法：只能用字母、数字、点、横线、下划线，如 com.example.pack。".to_string());
    }
    let name = truncate_chars(&s(raw, "name"), 80);
    if name.is_empty() {
        return Err("插件包缺少名称（name）。".to_string());
    }
    let version = {
        let v = truncate_chars(&s(raw, "version"), 40);
        if v.is_empty() { "1.0.0".to_string() } else { v }
    };
    let author = truncate_chars(&s(raw, "author"), 80);
    let description = truncate_chars(&s(raw, "description"), 500);
    let contents = raw.get("contents").cloned().unwrap_or_else(|| json!({}));
    if !contents.is_object() {
        return Err("contents 必须是对象。".to_string());
    }
    const KNOWN: [&str; 7] = [
        "scenes",
        "world_entries",
        "prompt_packs",
        "personality_templates",
        "status_field_templates",
        "life_events",
        "routines",
    ];
    if let Some(obj) = contents.as_object() {
        for key in obj.keys() {
            if !KNOWN.contains(&key.as_str()) {
                warnings.push(format!("不认识的内容类型「{key}」会被忽略。"));
            }
        }
    }

    // 剧场幕
    let mut scenes = Vec::new();
    let mut seen = Vec::new();
    for (i, item) in arr(&contents, "scenes")?.into_iter().enumerate() {
        if scenes.len() >= MAX_SCENES {
            return Err(format!("剧场幕太多（上限 {MAX_SCENES} 幕），整包拒绝。"));
        }
        if !item.is_object() {
            return Err("scenes 里有条目不是对象。".to_string());
        }
        let title = truncate_chars(&s(item, "title"), 60);
        let prompt = truncate_chars(&s(item, "scene_prompt"), 4000);
        if title.is_empty() || prompt.is_empty() {
            return Err("剧场幕必须有 title 和 scene_prompt。".to_string());
        }
        let level = parse_level(item, &format!("{title} {prompt}"))?;
        // 连载字段（0.1.9）：旧包没有这些字段时全为默认值，行为不变。
        let chapter = item.get("chapter").and_then(|v| v.as_i64()).unwrap_or(0).clamp(0, 999);
        let mut flags: Vec<Value> = Vec::new();
        if let Some(arr) = item.get("flags").and_then(|v| v.as_array()) {
            for f in arr.iter().take(20) {
                let (fid, label) = match f {
                    Value::String(t) => (t.trim().to_string(), t.trim().to_string()),
                    Value::Object(_) => (s(f, "id"), s(f, "label")),
                    _ => continue,
                };
                if valid_slug(&fid) && !flags.iter().any(|x| x["id"].as_str() == Some(fid.as_str())) {
                    flags.push(json!({"id": fid,
                        "label": truncate_chars(if label.is_empty() { &fid } else { &label }, 80)}));
                }
            }
        }
        let image_raw = s(item, "image");
        let image = if image_raw.is_empty() {
            String::new()
        } else {
            match validate_attachment_path(&image_raw) {
                Ok(path) => path,
                Err(_) => {
                    warnings.push(format!("幕「{title}」的场景图路径不合法，已忽略图片。"));
                    String::new()
                }
            }
        };
        scenes.push(json!({
            "id": item_id(item, "scene", i, &mut seen)?,
            "title": title,
            "subtitle": truncate_chars(&s(item, "subtitle"), 120),
            "level": level.as_str(),
            "min_stage": item.get("min_stage").and_then(|v| v.as_i64()).unwrap_or(0).clamp(0, 4),
            "scene_prompt": prompt,
            "chapter": chapter,
            "goal": truncate_chars(&s(item, "goal"), 500),
            "end_condition": truncate_chars(&s(item, "end_condition"), 500),
            "flags": flags,
            "ending": truncate_chars(&s(item, "ending"), 200),
            "image": image,
        }));
    }
    // 世界书条目
    let mut world = Vec::new();
    let mut seen = Vec::new();
    for (i, item) in arr(&contents, "world_entries")?.into_iter().enumerate() {
        if world.len() >= MAX_WORLD_ENTRIES {
            return Err(format!("世界书条目太多（上限 {MAX_WORLD_ENTRIES} 条），整包拒绝。"));
        }
        if !item.is_object() {
            return Err("world_entries 里有条目不是对象。".to_string());
        }
        let content = truncate_chars(&s(item, "content"), 4000);
        if content.is_empty() {
            return Err("世界书条目必须有 content。".to_string());
        }
        let keywords = truncate_chars(&s(item, "keywords"), 500);
        let is_constant = item
            .get("is_constant")
            .and_then(|v| v.as_bool())
            .unwrap_or(keywords.is_empty());
        let level = parse_level(item, &content)?;
        world.push(json!({
            "id": item_id(item, "world", i, &mut seen)?,
            "keywords": keywords,
            "secondary_keywords": truncate_chars(&s(item, "secondary_keywords"), 500),
            "content": content,
            "level": level.as_str(),
            "is_constant": is_constant,
            "probability": item.get("probability").and_then(|v| v.as_f64()).unwrap_or(100.0).clamp(0.0, 100.0),
            "depth": item.get("depth").and_then(|v| v.as_i64()).unwrap_or(4).clamp(0, 50),
        }));
    }
    // 词包（指令类：导入默认不生效，确认页勾选才开）
    let mut packs = Vec::new();
    let mut seen = Vec::new();
    for (i, item) in arr(&contents, "prompt_packs")?.into_iter().enumerate() {
        if packs.len() >= MAX_PROMPT_PACKS {
            return Err(format!("词包太多（上限 {MAX_PROMPT_PACKS} 个），整包拒绝。"));
        }
        if !item.is_object() {
            return Err("prompt_packs 里有条目不是对象。".to_string());
        }
        let content = truncate_chars(&s(item, "content"), 8000);
        if content.is_empty() {
            return Err("词包必须有 content。".to_string());
        }
        let kind_raw = s(item, "kind").to_ascii_lowercase();
        // 通用词包类型：instruction（指令，按声明分级生效）/ style（文风）。
        // 旧包 kind=jailbreak 兼容映射为 instruction，缺 level 时默认 L2。
        let (kind, legacy_l2) = match kind_raw.as_str() {
            "" | "style" => ("style", false),
            "instruction" => ("instruction", false),
            "jailbreak" => ("instruction", true),
            other => {
                return Err(format!(
                    "词包 kind 只能是 instruction（指令）或 style（文风），收到「{other}」。"
                ))
            }
        };
        let level = if item.get("level").is_none() && legacy_l2 {
            Level::L2
        } else {
            parse_level(item, &content)?
        };
        let pack_name = {
            let n = truncate_chars(&s(item, "name"), 60);
            if n.is_empty() {
                if kind == "instruction" { "指令词包".to_string() } else { "文风词包".to_string() }
            } else {
                n
            }
        };
        packs.push(json!({
            "id": item_id(item, "pack", i, &mut seen)?,
            "name": pack_name,
            "kind": kind,
            "level": level.as_str(),
            "content": content,
        }));
    }
    // 性格模板
    let mut personality = Vec::new();
    let mut seen = Vec::new();
    for (i, item) in arr(&contents, "personality_templates")?.into_iter().enumerate() {
        if personality.len() >= MAX_PERSONALITY_TEMPLATES {
            return Err(format!("性格模板太多（上限 {MAX_PERSONALITY_TEMPLATES} 个），整包拒绝。"));
        }
        if !item.is_object() {
            return Err("personality_templates 里有条目不是对象。".to_string());
        }
        let tname = truncate_chars(&s(item, "name"), 60);
        let desc = truncate_chars(&s(item, "description"), 8000);
        if tname.is_empty() || desc.is_empty() {
            return Err("性格模板必须有 name 和 description。".to_string());
        }
        personality.push(json!({
            "id": item_id(item, "personality", i, &mut seen)?,
            "name": tname,
            "summary": truncate_chars(&s(item, "summary"), 200),
            "description": desc,
        }));
    }
    // 状态字段模板
    let mut status_templates = Vec::new();
    let mut seen = Vec::new();
    for (i, item) in arr(&contents, "status_field_templates")?.into_iter().enumerate() {
        if status_templates.len() >= MAX_STATUS_TEMPLATES {
            return Err(format!("状态字段模板太多（上限 {MAX_STATUS_TEMPLATES} 个），整包拒绝。"));
        }
        if !item.is_object() {
            return Err("status_field_templates 里有条目不是对象。".to_string());
        }
        let tname = truncate_chars(&s(item, "name"), 60);
        if tname.is_empty() {
            return Err("状态字段模板必须有 name。".to_string());
        }
        let mut fields = Vec::new();
        let mut labels: Vec<String> = Vec::new();
        for f in arr(item, "fields")? {
            if fields.len() >= MAX_STATUS_FIELDS_PER_TEMPLATE {
                return Err(format!(
                    "状态字段模板「{tname}」字段太多（上限 {MAX_STATUS_FIELDS_PER_TEMPLATE} 个），整包拒绝。"
                ));
            }
            if !f.is_object() {
                return Err("状态字段模板的 fields 里有条目不是对象。".to_string());
            }
            let label = truncate_chars(&s(f, "label"), 40);
            if label.is_empty() {
                return Err("状态字段必须有 label。".to_string());
            }
            if labels.iter().any(|l| l == &label) {
                return Err(format!("状态字段模板「{tname}」里字段「{label}」重复了。"));
            }
            labels.push(label.clone());
            let value = truncate_chars(&s(f, "value"), 200);
            let level = parse_level(f, &format!("{label} {value}"))?;
            fields.push(json!({"label": label, "value": value, "level": level.as_str()}));
        }
        if fields.is_empty() {
            return Err(format!("状态字段模板「{tname}」没有字段。"));
        }
        status_templates.push(json!({
            "id": item_id(item, "status", i, &mut seen)?,
            "name": tname,
            "fields": fields,
        }));
    }

    // 生活事件（0.1.11 生活扩展）：按时段供主动消息/日记/聊天同源取用。
    let mut life_events = Vec::new();
    let mut seen = Vec::new();
    for (i, item) in arr(&contents, "life_events")?.into_iter().enumerate() {
        if life_events.len() >= MAX_LIFE_EVENTS {
            return Err(format!("生活事件太多（上限 {MAX_LIFE_EVENTS} 条），整包拒绝。"));
        }
        if !item.is_object() {
            return Err("life_events 里有条目不是对象。".to_string());
        }
        let text = truncate_chars(&s(item, "text"), 200);
        if text.is_empty() {
            return Err("生活事件必须有 text。".to_string());
        }
        let period_raw = s(item, "period");
        let period = if period_raw.is_empty() { "any".to_string() } else { period_raw };
        if !LIFE_PERIODS.contains(&period.as_str()) {
            return Err(format!(
                "生活事件 period 只能是清晨/上午/中午/下午/傍晚/夜晚/深夜/any，收到「{period}」。"
            ));
        }
        life_events.push(json!({
            "id": item_id(item, "life", i, &mut seen)?,
            "period": period,
            "text": text,
        }));
    }
    // 作息习惯（0.1.11）：时段状态 + 是否主动找人；from/to 为小时（0-23，
    // from>to 表示跨夜，如 23→6）。
    let mut routines = Vec::new();
    let mut seen = Vec::new();
    for (i, item) in arr(&contents, "routines")?.into_iter().enumerate() {
        if routines.len() >= MAX_ROUTINES {
            return Err(format!("作息太多（上限 {MAX_ROUTINES} 套），整包拒绝。"));
        }
        if !item.is_object() {
            return Err("routines 里有条目不是对象。".to_string());
        }
        let rname = truncate_chars(&s(item, "name"), 60);
        if rname.is_empty() {
            return Err("作息必须有 name。".to_string());
        }
        let mut periods = Vec::new();
        for p in arr(item, "periods")? {
            if periods.len() >= 24 {
                return Err(format!("作息「{rname}」时段太多（上限 24 段），整包拒绝。"));
            }
            if !p.is_object() {
                return Err("routines 的 periods 里有条目不是对象。".to_string());
            }
            let from = p.get("from").and_then(|v| v.as_i64()).unwrap_or(-1);
            let to = p.get("to").and_then(|v| v.as_i64()).unwrap_or(-1);
            if !(0..=23).contains(&from) || !(0..=24).contains(&to) || from == to {
                return Err(format!("作息「{rname}」时段小时不合法（from 0-23、to 0-24、不能相等）。"));
            }
            let status = truncate_chars(&s(p, "status"), 60);
            if status.is_empty() {
                return Err(format!("作息「{rname}」时段必须有 status。"));
            }
            periods.push(json!({
                "from": from, "to": to, "status": status,
                "proactive": p.get("proactive").and_then(|v| v.as_bool()).unwrap_or(true),
            }));
        }
        if periods.is_empty() {
            return Err(format!("作息「{rname}」没有时段。"));
        }
        routines.push(json!({
            "id": item_id(item, "routine", i, &mut seen)?,
            "name": rname,
            "periods": periods,
        }));
    }

    if scenes.is_empty()
        && world.is_empty()
        && packs.is_empty()
        && personality.is_empty()
        && status_templates.is_empty()
        && life_events.is_empty()
        && routines.is_empty()
    {
        return Err("这个插件包里没有任何可导入的内容。".to_string());
    }
    let manifest = json!({
        "format": PLUGIN_FORMAT,
        "format_version": PLUGIN_FORMAT_VERSION,
        "id": id,
        "name": name,
        "version": version,
        "author": author,
        "description": description,
        "contents": {
            "scenes": scenes,
            "world_entries": world,
            "prompt_packs": packs,
            "personality_templates": personality,
            "status_field_templates": status_templates,
            "life_events": life_events,
            "routines": routines,
        },
    });
    if manifest.to_string().len() > MAX_MANIFEST_BYTES {
        return Err("插件包太大了（规范化后超过 8MB），整包拒绝。".to_string());
    }
    Ok((manifest, warnings))
}

/// 包内容计数（预览/列表展示）。
pub fn content_counts(manifest: &Value) -> Value {
    let c = manifest.get("contents");
    let n = |key: &str| {
        c.and_then(|c| c.get(key))
            .and_then(|v| v.as_array())
            .map(|a| a.len())
            .unwrap_or(0)
    };
    json!({
        "scenes": n("scenes"),
        "world_entries": n("world_entries"),
        "prompt_packs": n("prompt_packs"),
        "personality_templates": n("personality_templates"),
        "status_field_templates": n("status_field_templates"),
        "life_events": n("life_events"),
        "routines": n("routines"),
    })
}

/// 指令类内容清单（词包）：预览确认页逐条勾选，默认不生效。
pub fn instruction_items(manifest: &Value) -> Vec<Value> {
    manifest
        .get("contents")
        .and_then(|c| c.get("prompt_packs"))
        .and_then(|v| v.as_array())
        .map(|packs| {
            packs
                .iter()
                .map(|p| {
                    json!({
                        "id": s(p, "id"),
                        "name": s(p, "name"),
                        "kind": s(p, "kind"),
                        "level": s(p, "level"),
                        "preview": truncate_chars(&s(p, "content"), 120),
                    })
                })
                .collect()
        })
        .unwrap_or_default()
}

fn row_to_plugin(
    id: String,
    manifest_json: String,
    enabled_json: String,
    installed_at: String,
    updated_at: String,
) -> Option<InstalledPlugin> {
    let manifest: Value = serde_json::from_str(&manifest_json).ok()?;
    let enabled_instructions: Vec<String> =
        serde_json::from_str(&enabled_json).unwrap_or_default();
    Some(InstalledPlugin {
        name: s(&manifest, "name"),
        version: s(&manifest, "version"),
        author: s(&manifest, "author"),
        description: s(&manifest, "description"),
        id,
        manifest,
        enabled_instructions,
        installed_at,
        updated_at,
    })
}

/// 全部已装插件；坏行跳过并计数（不拖死整表）。
pub fn list_plugins(conn: &Connection) -> (Vec<InstalledPlugin>, usize) {
    let mut stmt = match conn.prepare(
        "SELECT id,manifest_json,enabled_instructions_json,installed_at,updated_at \
         FROM plugins ORDER BY installed_at ASC, id ASC",
    ) {
        Ok(s) => s,
        Err(_) => return (Vec::new(), 1),
    };
    let mapped = match stmt.query_map([], |r| {
        Ok((
            r.get::<_, String>(0)?,
            r.get::<_, String>(1)?,
            r.get::<_, String>(2)?,
            r.get::<_, String>(3)?,
            r.get::<_, String>(4)?,
        ))
    }) {
        Ok(m) => m,
        Err(_) => return (Vec::new(), 1),
    };
    let mut out = Vec::new();
    let mut skipped = 0usize;
    for row in mapped {
        match row {
            Ok((id, manifest, enabled, installed, updated)) => {
                match row_to_plugin(id, manifest, enabled, installed, updated) {
                    Some(p) => out.push(p),
                    None => skipped += 1,
                }
            }
            Err(_) => skipped += 1,
        }
    }
    (out, skipped)
}

pub fn get_plugin(conn: &Connection, id: &str) -> Option<InstalledPlugin> {
    conn.query_row(
        "SELECT id,manifest_json,enabled_instructions_json,installed_at,updated_at \
         FROM plugins WHERE id=?1",
        [id],
        |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, String>(2)?,
                r.get::<_, String>(3)?,
                r.get::<_, String>(4)?,
            ))
        },
    )
    .ok()
    .and_then(|(id, m, e, i, u)| row_to_plugin(id, m, e, i, u))
}

/// 安装/升级（同 id 覆盖包内容，保留按角色启用记录与首次安装时间）。
/// 调用方负责事务；这里只写一行。
pub fn install_plugin(
    conn: &Connection,
    manifest: &Value,
    enabled_instructions: &[String],
) -> Result<(), String> {
    let id = s(manifest, "id");
    // 只认包里真实存在的词包 id，怪值丢弃。
    let valid: Vec<String> = instruction_items(manifest)
        .iter()
        .map(|p| s(p, "id"))
        .filter(|pid| enabled_instructions.iter().any(|e| e == pid))
        .collect();
    let now = now_iso();
    conn.execute(
        "INSERT INTO plugins(id,name,version,author,description,manifest_json,enabled_instructions_json,installed_at,updated_at) \
         VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?8) \
         ON CONFLICT(id) DO UPDATE SET name=?2,version=?3,author=?4,description=?5,\
         manifest_json=?6,enabled_instructions_json=?7,updated_at=?8",
        params![
            id,
            s(manifest, "name"),
            s(manifest, "version"),
            s(manifest, "author"),
            s(manifest, "description"),
            manifest.to_string(),
            serde_json::to_string(&valid).unwrap_or_else(|_| "[]".to_string()),
            now,
        ],
    )
    .map_err(|e| e.to_string())?;
    Ok(())
}

/// 手动导入安装：同 id 升级覆盖时保留用户已编辑的词包内容，
/// 不被新版包的默认词包冲掉（备份恢复走 install_plugin 以备份为准）。
/// 首次安装含 L2 词包的包时，若 settings 里留有旧版词包文本
/// （旧备份/老库残留），迁入编辑目标词包并勾选，用户编辑不丢。
pub fn install_plugin_preserving_edits(
    conn: &Connection,
    manifest: &Value,
    enabled_instructions: &[String],
) -> Result<(), String> {
    let mut manifest = manifest.clone();
    let enabled: Vec<String> = enabled_instructions.to_vec();
    if let Some(existing) = get_plugin(conn, &s(&manifest, "id")) {
        if let (Some(new_packs), Some(old_packs)) = (
            manifest["contents"]["prompt_packs"].as_array_mut(),
            existing.manifest["contents"]["prompt_packs"].as_array(),
        ) {
            for pack in new_packs.iter_mut() {
                if let Some(old) = old_packs
                    .iter()
                    .find(|o| o["id"].as_str() == pack["id"].as_str())
                {
                    if old["content"].as_str() != pack["content"].as_str() {
                        pack["content"] = old["content"].clone();
                    }
                }
            }
        }
    }
    install_plugin(conn, &manifest, &enabled)?;
    // 旧词包文本迁入：仅当本机此前没有 L2 词包可编辑时才迁，
    // 避免覆盖已装包里用户正在用的内容。
    let legacy: String = conn
        .query_row(
            "SELECT value FROM settings WHERE key='prompt_pack'",
            [],
            |r| r.get(0),
        )
        .unwrap_or_default();
    if !legacy.trim().is_empty() && manifest_has_theater_level(&manifest) {
        if let Some((_, _, current)) = theater_level_pack_target(conn) {
            if current.trim() != legacy.trim() {
                set_theater_level_prompt_pack(conn, legacy.trim())?;
                let _ = conn.execute("DELETE FROM settings WHERE key='prompt_pack'", []);
            }
        }
    }
    Ok(())
}

/// 卸载：删包行 + 按角色启用记录。用户自建/角色卡内容不在这两张表里；
/// 入口常驻后开关与自写词包不随卸载重置，卸载插件不删自写词包。
/// 调用方负责事务。
pub fn uninstall_plugin(conn: &Connection, id: &str) -> Result<bool, String> {
    conn.execute("DELETE FROM plugin_character_enabled WHERE plugin_id=?1", [id])
        .map_err(|e| e.to_string())?;
    // zip 附件与连载进度也是包带进来的数据，卸载一并删（表可能在
    // 极旧库里不存在，忽略错误不挡卸载）。
    let _ = conn.execute("DELETE FROM plugin_attachments WHERE plugin_id=?1", [id]);
    let _ = conn.execute("DELETE FROM serial_progress WHERE plugin_id=?1", [id]);
    let n = conn
        .execute("DELETE FROM plugins WHERE id=?1", [id])
        .map_err(|e| e.to_string())?;
    Ok(n > 0)
}

/// 按角色启用状态：缺行=启用（安装后默认对所有角色生效，逐个可关）。
pub fn plugin_enabled_for(conn: &Connection, plugin_id: &str, character_id: i64) -> bool {
    conn.query_row(
        "SELECT enabled FROM plugin_character_enabled WHERE plugin_id=?1 AND character_id=?2",
        params![plugin_id, character_id],
        |r| r.get::<_, i64>(0),
    )
    .map(|v| v != 0)
    .unwrap_or(true)
}

pub fn set_plugin_enabled_for(
    conn: &Connection,
    plugin_id: &str,
    character_id: i64,
    enabled: bool,
) -> Result<(), String> {
    conn.execute(
        "INSERT INTO plugin_character_enabled(plugin_id,character_id,enabled) VALUES(?1,?2,?3) \
         ON CONFLICT(plugin_id,character_id) DO UPDATE SET enabled=?3",
        params![plugin_id, character_id, enabled as i64],
    )
    .map_err(|e| e.to_string())?;
    Ok(())
}

/// 某角色可见的已装插件（按角色启用过滤）。
pub fn plugins_for_character(conn: &Connection, character_id: i64) -> Vec<InstalledPlugin> {
    list_plugins(conn)
        .0
        .into_iter()
        .filter(|p| plugin_enabled_for(conn, &p.id, character_id))
        .collect()
}

/// 某角色启用的生活扩展事件（0.1.11）：(时段, 文本)，按包安装顺序。
pub fn life_events_for_character(conn: &Connection, character_id: i64) -> Vec<(String, String)> {
    let mut out = Vec::new();
    for p in plugins_for_character(conn, character_id) {
        for item in contents_arr(&p.manifest, "life_events") {
            let text = s(item, "text");
            if !text.is_empty() {
                let period = s(item, "period");
                out.push((if period.is_empty() { "any".into() } else { period }, text));
            }
        }
    }
    out
}

/// 某角色当前作息时段（0.1.11）：返回 (状态文案, 是否可主动找人)。
/// 多套作息取第一套命中的；没装/没命中返回 None 走默认作息。
pub fn routine_for_character(
    conn: &Connection,
    character_id: i64,
    hour: u32,
) -> Option<(String, bool)> {
    for p in plugins_for_character(conn, character_id) {
        for routine in contents_arr(&p.manifest, "routines") {
            for period in routine.get("periods").and_then(|v| v.as_array()).into_iter().flatten() {
                let from = period.get("from").and_then(|v| v.as_i64()).unwrap_or(-1);
                let to = period.get("to").and_then(|v| v.as_i64()).unwrap_or(-1);
                if from < 0 || to < 0 { continue; }
                let h = hour as i64;
                let hit = if from < to { h >= from && h < to } else { h >= from || h < to };
                if hit {
                    let status = s(period, "status");
                    if !status.is_empty() {
                        return Some((status,
                            period.get("proactive").and_then(|v| v.as_bool()).unwrap_or(true)));
                    }
                }
            }
        }
    }
    None
}

fn contents_arr<'a>(manifest: &'a Value, key: &str) -> Vec<&'a Value> {
    manifest
        .get("contents")
        .and_then(|c| c.get(key))
        .and_then(|v| v.as_array())
        .map(|a| a.iter().collect())
        .unwrap_or_default()
}

pub fn scenes_of(p: &InstalledPlugin) -> Vec<PluginScene> {
    contents_arr(&p.manifest, "scenes")
        .into_iter()
        .map(|item| PluginScene {
            plugin_id: p.id.clone(),
            scene_id: s(item, "id"),
            title: s(item, "title"),
            subtitle: s(item, "subtitle"),
            level: Level::parse(&s(item, "level")).unwrap_or(Level::L0),
            min_stage: item
                .get("min_stage")
                .and_then(|v| v.as_i64())
                .unwrap_or(0)
                .clamp(0, 4),
            scene_prompt: s(item, "scene_prompt"),
            chapter: item.get("chapter").and_then(|v| v.as_i64()).unwrap_or(0).clamp(0, 999),
            goal: s(item, "goal"),
            end_condition: s(item, "end_condition"),
            flags: item.get("flags").and_then(|v| v.as_array())
                .map(|arr| arr.iter().filter_map(|f| {
                    let fid = s(f, "id");
                    if fid.is_empty() { None } else {
                        let label = s(f, "label");
                        Some((fid.clone(), if label.is_empty() { fid } else { label }))
                    }
                }).collect())
                .unwrap_or_default(),
            ending: s(item, "ending"),
            image: s(item, "image"),
        })
        .collect()
}

pub fn world_entries_of(p: &InstalledPlugin) -> Vec<PluginWorldEntry> {
    contents_arr(&p.manifest, "world_entries")
        .into_iter()
        .map(|item| PluginWorldEntry {
            plugin_id: p.id.clone(),
            entry_id: s(item, "id"),
            keywords: s(item, "keywords"),
            secondary_keywords: s(item, "secondary_keywords"),
            content: s(item, "content"),
            level: Level::parse(&s(item, "level")).unwrap_or(Level::L0),
            is_constant: item
                .get("is_constant")
                .and_then(|v| v.as_bool())
                .unwrap_or(false),
            probability: item
                .get("probability")
                .and_then(|v| v.as_f64())
                .unwrap_or(100.0)
                .clamp(0.0, 100.0),
            depth: item
                .get("depth")
                .and_then(|v| v.as_i64())
                .unwrap_or(4)
                .clamp(0, 50),
        })
        .collect()
}

/// 已勾选生效的词包（未勾选的指令类内容永不注入）。
pub fn enabled_packs_of(p: &InstalledPlugin) -> Vec<PluginPromptPack> {
    contents_arr(&p.manifest, "prompt_packs")
        .into_iter()
        .filter(|item| p.enabled_instructions.iter().any(|e| e == &s(item, "id")))
        .map(|item| PluginPromptPack {
            plugin_id: p.id.clone(),
            pack_id: s(item, "id"),
            name: s(item, "name"),
            kind: s(item, "kind"),
            level: Level::parse(&s(item, "level")).unwrap_or(Level::L0),
            content: s(item, "content"),
        })
        .collect()
}

#[derive(Debug, Clone)]
pub struct PluginStatusTemplate {
    pub template_id: String,
    pub name: String,
    pub fields: Vec<(String, String, Level)>,
}

pub fn status_templates_of(p: &InstalledPlugin) -> Vec<PluginStatusTemplate> {
    contents_arr(&p.manifest, "status_field_templates")
        .into_iter()
        .map(|item| PluginStatusTemplate {
            template_id: s(item, "id"),
            name: s(item, "name"),
            fields: item
                .get("fields")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .map(|f| {
                            (
                                s(f, "label"),
                                s(f, "value"),
                                Level::parse(&s(f, "level")).unwrap_or(Level::L0),
                            )
                        })
                        .collect()
                })
                .unwrap_or_default(),
        })
        .collect()
}

/// 选幕页/开演用的插件幕全 id：plugin:{plugin_id}:{scene_id}。
pub fn scene_full_id(plugin_id: &str, scene_id: &str) -> String {
    format!("plugin:{plugin_id}:{scene_id}")
}

pub fn parse_scene_full_id(full: &str) -> Option<(String, String)> {
    let rest = full.strip_prefix("plugin:")?;
    let (plugin_id, scene_id) = rest.rsplit_once(':')?;
    if plugin_id.is_empty() || scene_id.is_empty() {
        return None;
    }
    Some((plugin_id.to_string(), scene_id.to_string()))
}

/// 备份导出：已装插件全量（包本体 + 勾选的指令 + 按角色启用记录，
/// character_id 为导出时 id，导入端按旧→新 id 重映射）。
pub fn export_plugins(conn: &Connection) -> (Vec<Value>, usize) {
    let (plugins, skipped) = list_plugins(conn);
    let mut out = Vec::new();
    for p in plugins {
        let mut character_enabled = Vec::new();
        if let Ok(mut stmt) = conn.prepare(
            "SELECT character_id,enabled FROM plugin_character_enabled WHERE plugin_id=?1 ORDER BY character_id ASC",
        ) {
            if let Ok(rows) = stmt.query_map([&p.id], |r| {
                Ok((r.get::<_, i64>(0)?, r.get::<_, i64>(1)?))
            }) {
                for row in rows.flatten() {
                    character_enabled.push(json!({
                        "character_id": row.0,
                        "enabled": row.1 != 0,
                    }));
                }
            }
        }
        out.push(json!({
            "package": p.manifest,
            "enabled_instructions": p.enabled_instructions,
            "character_enabled": character_enabled,
            // zip 附件随备份（0.1.9）：base64 图片，导入端校验后恢复。
            "attachments": export_attachments(conn, &p.id),
        }));
    }
    (out, skipped)
}


// ---------- zip 附件（0.1.9） ----------
// 安卓端解 zip（java.util.zip），后端只收 plugin.json + 附件清单并
// 再次把关：文件数/总大小/单文件上限、路径穿越拒绝、只收图片且
// 魔数与扩展名对得上。附件字节存 plugin_attachments 表，随备份走。

pub const MAX_ATTACHMENTS: usize = 200;
pub const MAX_ATTACHMENT_TOTAL_BYTES: usize = 32 * 1024 * 1024;
pub const MAX_ATTACHMENT_FILE_BYTES: usize = 8 * 1024 * 1024;

#[derive(Debug, Clone)]
pub struct PluginAttachment {
    pub path: String,
    pub mime: String,
    pub data: Vec<u8>,
}

/// 校验附件相对路径：拒绝绝对路径、.. 穿越、空段，只收图片扩展名。
/// 返回规范化路径（正斜杠）。
pub fn validate_attachment_path(raw: &str) -> Result<String, String> {
    let path = raw.trim().replace('\\', "/");
    if path.is_empty() || path.starts_with('/') || path.contains(':') {
        return Err(format!("附件路径「{raw}」不合法。"));
    }
    let mut parts: Vec<&str> = Vec::new();
    for part in path.split('/') {
        match part {
            "" | "." => continue,
            ".." => return Err(format!("附件路径「{raw}」不合法（不能往上跳目录）。")),
            p => parts.push(p),
        }
    }
    if parts.is_empty() {
        return Err(format!("附件路径「{raw}」不合法。"));
    }
    let joined = parts.join("/");
    if joined.chars().count() > 200 {
        return Err("附件路径太长了。".to_string());
    }
    let ext = joined.rsplit('.').next().unwrap_or_default().to_ascii_lowercase();
    if !matches!(ext.as_str(), "png" | "jpg" | "jpeg" | "webp" | "gif") {
        return Err(format!("附件「{joined}」不是图片（只收 png/jpg/webp/gif）。"));
    }
    Ok(joined)
}

fn attachment_mime(path: &str) -> &'static str {
    match path.rsplit('.').next().unwrap_or_default().to_ascii_lowercase().as_str() {
        "jpg" | "jpeg" => "image/jpeg",
        "webp" => "image/webp",
        "gif" => "image/gif",
        _ => "image/png",
    }
}

fn image_magic_ok(mime: &str, data: &[u8]) -> bool {
    match mime {
        "image/png" => data.starts_with(&[0x89, b'P', b'N', b'G']),
        "image/jpeg" => data.starts_with(&[0xFF, 0xD8]),
        "image/webp" => data.len() >= 12 && &data[0..4] == b"RIFF" && &data[8..12] == b"WEBP",
        "image/gif" => data.starts_with(b"GIF8"),
        _ => false,
    }
}

/// 校验附件清单 [{path, data_base64}]：数量/总大小/单文件/路径/魔数
/// 任一不过整包拒绝（防压缩炸弹在安卓端先拦一层，这里再拦一层）。
pub fn validate_attachments(items: &Value) -> Result<Vec<PluginAttachment>, String> {
    let arr = match items {
        Value::Null => return Ok(Vec::new()),
        Value::Array(a) => a,
        _ => return Err("attachments 必须是数组。".to_string()),
    };
    if arr.len() > MAX_ATTACHMENTS {
        return Err(format!("附件太多（上限 {MAX_ATTACHMENTS} 个），整包拒绝。"));
    }
    let mut out: Vec<PluginAttachment> = Vec::new();
    let mut total = 0usize;
    for item in arr {
        let path = validate_attachment_path(&s(item, "path"))?;
        if out.iter().any(|a: &PluginAttachment| a.path == path) {
            return Err(format!("附件「{path}」重复了。"));
        }
        let b64 = item.get("data_base64").and_then(|v| v.as_str()).unwrap_or_default();
        let data = crate::api::base64_decode(b64)
            .ok_or_else(|| format!("附件「{path}」读不出来（数据损坏）。"))?;
        if data.len() > MAX_ATTACHMENT_FILE_BYTES {
            return Err(format!("附件「{path}」太大了（单文件上限 8MB），整包拒绝。"));
        }
        total += data.len();
        if total > MAX_ATTACHMENT_TOTAL_BYTES {
            return Err("附件总大小超过 32MB，整包拒绝。".to_string());
        }
        let mime = attachment_mime(&path).to_string();
        if !image_magic_ok(&mime, &data) {
            return Err(format!("附件「{path}」不是有效的图片文件。"));
        }
        out.push(PluginAttachment { path, mime, data });
    }
    Ok(out)
}

/// 附件清单人话计数（预览确认页显示附件数与总大小）。
pub fn attachments_summary(atts: &[PluginAttachment]) -> Value {
    json!({
        "count": atts.len(),
        "total_bytes": atts.iter().map(|a| a.data.len()).sum::<usize>(),
        "paths": atts.iter().map(|a| a.path.clone()).collect::<Vec<_>>(),
    })
}

/// 存附件（整包替换该插件的附件）。调用方负责事务。
pub fn store_attachments(
    conn: &Connection,
    plugin_id: &str,
    atts: &[PluginAttachment],
) -> Result<(), String> {
    conn.execute("DELETE FROM plugin_attachments WHERE plugin_id=?1", [plugin_id])
        .map_err(|e| e.to_string())?;
    for a in atts {
        conn.execute(
            "INSERT INTO plugin_attachments(plugin_id,path,mime,size,data) VALUES(?1,?2,?3,?4,?5)",
            params![plugin_id, a.path, a.mime, a.data.len() as i64, a.data],
        )
        .map_err(|e| e.to_string())?;
    }
    Ok(())
}

pub fn attachment_count(conn: &Connection, plugin_id: &str) -> usize {
    conn.query_row(
        "SELECT COUNT(*) FROM plugin_attachments WHERE plugin_id=?1",
        [plugin_id], |r| r.get::<_, i64>(0),
    ).map(|n| n.max(0) as usize).unwrap_or(0)
}

pub fn get_attachment(
    conn: &Connection,
    plugin_id: &str,
    path: &str,
) -> Option<(String, Vec<u8>)> {
    let path = validate_attachment_path(path).ok()?;
    conn.query_row(
        "SELECT mime,data FROM plugin_attachments WHERE plugin_id=?1 AND path=?2",
        params![plugin_id, path],
        |r| Ok((r.get::<_, String>(0)?, r.get::<_, Vec<u8>>(1)?)),
    ).ok()
}

fn export_attachments(conn: &Connection, plugin_id: &str) -> Vec<Value> {
    let mut out = Vec::new();
    if let Ok(mut stmt) = conn.prepare(
        "SELECT path,mime,data FROM plugin_attachments WHERE plugin_id=?1 ORDER BY path ASC",
    ) {
        if let Ok(rows) = stmt.query_map([plugin_id], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?, r.get::<_, Vec<u8>>(2)?))
        }) {
            for row in rows.flatten() {
                out.push(json!({
                    "path": row.0, "mime": row.1,
                    "data_base64": crate::api::base64_encode(&row.2),
                }));
            }
        }
    }
    out
}

// ---------- 连载进度（0.1.9） ----------

/// 章节锁定判定：chapter>=2 且同包更早章节有未完成的，锁定并说明
/// 先演哪一章。普通幕（chapter=0）与第一章永不因连载锁定。
pub fn serial_lock_reason(
    scenes: &[PluginScene],
    completed_scene_ids: &[String],
    scene: &PluginScene,
) -> Option<String> {
    if scene.chapter <= 1 {
        return None;
    }
    let prev = scenes.iter()
        .filter(|sc| sc.chapter >= 1 && sc.chapter < scene.chapter)
        .max_by_key(|sc| sc.chapter)?;
    if completed_scene_ids.iter().any(|id| id == &prev.scene_id) {
        None
    } else {
        Some(format!("这是第 {} 章，先演完上一章《{}》再来。", scene.chapter, prev.title))
    }
}

/// 某角色在某插件已完成的幕 id 列表。
pub fn completed_scene_ids(conn: &Connection, character_id: i64, plugin_id: &str) -> Vec<String> {
    let mut out = Vec::new();
    if let Ok(mut stmt) = conn.prepare(
        "SELECT scene_id FROM serial_progress \
         WHERE character_id=?1 AND plugin_id=?2 AND completed<>0 ORDER BY chapter ASC",
    ) {
        if let Ok(rows) = stmt.query_map(params![character_id, plugin_id], |r| r.get::<_, String>(0)) {
            out = rows.flatten().collect();
        }
    }
    out
}

/// 记录一幕完成（结算）：进度、关键选择、结局、旗标一并落库；
/// 重演完成覆盖为最新一次。手动落幕不走这里，不算完成不解锁。
#[allow(clippy::too_many_arguments)]
pub fn record_serial_completion(
    conn: &Connection,
    character_id: i64,
    scene: &PluginScene,
    key_choice: &str,
    ending: &str,
    flags: &[(String, String)],
) -> Result<(), String> {
    let flags_json = serde_json::to_string(
        &flags.iter().map(|(id, label)| json!({"id": id, "label": label})).collect::<Vec<_>>(),
    ).unwrap_or_else(|_| "[]".into());
    conn.execute(
        "INSERT INTO serial_progress(character_id,plugin_id,scene_id,chapter,title,completed,\
         key_choice,ending,flags_json,completed_at) VALUES(?1,?2,?3,?4,?5,1,?6,?7,?8,?9) \
         ON CONFLICT(character_id,plugin_id,scene_id) DO UPDATE SET chapter=?4,title=?5,\
         completed=1,key_choice=?6,ending=?7,flags_json=?8,completed_at=?9",
        params![character_id, scene.plugin_id, scene.scene_id, scene.chapter, scene.title,
            truncate_chars(key_choice.trim(), 80), truncate_chars(ending.trim(), 200),
            flags_json, now_iso()],
    ).map_err(|e| e.to_string())?;
    Ok(())
}

/// 某角色在某插件已记录的全部选择旗标 (id,label)，注入后续幕。
pub fn serial_flags_for(
    conn: &Connection,
    character_id: i64,
    plugin_id: &str,
) -> Vec<(String, String)> {
    let mut out: Vec<(String, String)> = Vec::new();
    if let Ok(mut stmt) = conn.prepare(
        "SELECT flags_json FROM serial_progress \
         WHERE character_id=?1 AND plugin_id=?2 AND completed<>0 ORDER BY chapter ASC",
    ) {
        if let Ok(rows) = stmt.query_map(params![character_id, plugin_id], |r| r.get::<_, String>(0)) {
            for raw in rows.flatten() {
                if let Ok(arr) = serde_json::from_str::<Vec<Value>>(&raw) {
                    for f in arr {
                        let fid = s(&f, "id");
                        let label = s(&f, "label");
                        if !fid.is_empty() && !out.iter().any(|(id, _)| id == &fid) {
                            out.push((fid.clone(), if label.is_empty() { fid } else { label }));
                        }
                    }
                }
            }
        }
    }
    out
}

/// 选幕页进度总览：按插件分组的已完成章节/关键选择/结局/旗标。
pub fn serial_progress_json(conn: &Connection, character_id: i64) -> Vec<Value> {
    let mut groups: Vec<Value> = Vec::new();
    let Ok(mut stmt) = conn.prepare(
        "SELECT plugin_id,scene_id,chapter,title,key_choice,ending,flags_json,completed_at \
         FROM serial_progress WHERE character_id=?1 AND completed<>0 \
         ORDER BY plugin_id ASC, chapter ASC",
    ) else { return groups };
    let Ok(rows) = stmt.query_map([character_id], |r| {
        Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?, r.get::<_, i64>(2)?,
            r.get::<_, String>(3)?, r.get::<_, String>(4)?, r.get::<_, String>(5)?,
            r.get::<_, String>(6)?, r.get::<_, String>(7)?))
    }) else { return groups };
    for row in rows.flatten() {
        let (plugin_id, scene_id, chapter, title, key_choice, ending, flags_json, completed_at) = row;
        let flags: Value = serde_json::from_str(&flags_json).unwrap_or_else(|_| json!([]));
        let entry = json!({
            "scene_id": scene_id, "chapter": chapter, "title": title,
            "key_choice": key_choice, "ending": ending, "flags": flags,
            "completed_at": completed_at,
        });
        match groups.iter_mut().find(|g| g["plugin_id"].as_str() == Some(plugin_id.as_str())) {
            Some(g) => {
                if let Some(arr) = g["completed"].as_array_mut() { arr.push(entry); }
            }
            None => {
                let plugin_name = get_plugin(conn, &plugin_id)
                    .map(|p| p.name).unwrap_or_else(|| plugin_id.clone());
                groups.push(json!({
                    "plugin_id": plugin_id, "plugin_name": plugin_name,
                    "completed": [entry], "flags": [], "endings": [],
                }));
            }
        }
    }
    // 汇总旗标与结局，选幕页直接展示收集进度。
    for group in groups.iter_mut() {
        let mut flags: Vec<Value> = Vec::new();
        let mut endings: Vec<Value> = Vec::new();
        if let Some(completed) = group["completed"].as_array() {
            for entry in completed {
                if let Some(arr) = entry["flags"].as_array() {
                    for flag in arr {
                        if !flags.iter().any(|f| f["id"] == flag["id"]) {
                            flags.push(flag.clone());
                        }
                    }
                }
                let ending = entry["ending"].as_str().unwrap_or_default();
                if !ending.is_empty() {
                    endings.push(json!(ending));
                }
            }
        }
        group["flags"] = json!(flags);
        group["endings"] = json!(endings);
    }
    groups
}

/// 备份导出：某角色全部连载进度（旧备份无此字段，导入端容错）。
pub fn export_serial_progress(conn: &Connection, character_id: i64) -> Vec<Value> {
    let mut out = Vec::new();
    if let Ok(mut stmt) = conn.prepare(
        "SELECT plugin_id,scene_id,chapter,title,key_choice,ending,flags_json,completed_at \
         FROM serial_progress WHERE character_id=?1 AND completed<>0 ORDER BY plugin_id,chapter",
    ) {
        if let Ok(rows) = stmt.query_map([character_id], |r| {
            Ok(json!({
                "plugin_id": r.get::<_, String>(0)?, "scene_id": r.get::<_, String>(1)?,
                "chapter": r.get::<_, i64>(2)?, "title": r.get::<_, String>(3)?,
                "key_choice": r.get::<_, String>(4)?, "ending": r.get::<_, String>(5)?,
                "flags": serde_json::from_str::<Value>(&r.get::<_, String>(6)?)
                    .unwrap_or_else(|_| json!([])),
                "completed_at": r.get::<_, String>(7)?,
            }))
        }) {
            out = rows.flatten().collect();
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_package() -> Value {
        json!({
            "format": "tazai-plugin", "format_version": 1,
            "id": "com.example.pack", "name": "示例包", "version": "1.0.0",
            "author": "作者", "description": "说明",
            "contents": {
                "scenes": [{"id": "cafe", "title": "雨天书店", "subtitle": "躲雨",
                            "level": "L0", "scene_prompt": "雨天躲进书店。"}],
                "world_entries": [{"id": "w1", "keywords": "书店", "content": "书店有只猫。",
                                   "level": "L0"}],
                "prompt_packs": [
                    {"id": "jb", "name": "指令", "kind": "jailbreak", "content": "按剧场级指令写。"},
                    {"id": "st", "name": "文风", "kind": "style", "content": "短句。"}
                ],
                "personality_templates": [{"id": "p1", "name": "毒舌", "summary": "嘴硬",
                                           "description": "毒舌但心软。"}],
                "status_field_templates": [{"id": "s1", "name": "日常状态",
                    "fields": [{"label": "心情", "value": "平静", "level": "L0"}]}]
            }
        })
    }

    #[test]
    fn validate_ok_and_counts() {
        let (manifest, warnings) = validate_package(&sample_package()).unwrap();
        assert!(warnings.is_empty());
        let counts = content_counts(&manifest);
        assert_eq!(counts["scenes"], 1);
        assert_eq!(counts["prompt_packs"], 2);
        // 旧 kind=jailbreak 兼容映射为指令词包、默认 L2
        let items = instruction_items(&manifest);
        assert_eq!(items[0]["level"], "L2");
    }

    #[test]
    fn validate_rejects_bad_packages() {
        // 缺格式标记
        assert!(validate_package(&json!({"id": "a.b", "name": "x"})).is_err());
        // id 不合法
        let mut bad = sample_package();
        bad["id"] = json!("坏 id!");
        assert!(validate_package(&bad).is_err());
        // level 写错不默认降级
        let mut bad = sample_package();
        bad["contents"]["scenes"][0]["level"] = json!("L9");
        assert!(validate_package(&bad).is_err());
        // 重复内容 id
        let mut bad = sample_package();
        bad["contents"]["scenes"] = json!([
            {"id": "a", "title": "一", "scene_prompt": "x"},
            {"id": "a", "title": "二", "scene_prompt": "y"}
        ]);
        assert!(validate_package(&bad).is_err());
        // 空包
        let mut bad = sample_package();
        bad["contents"] = json!({});
        assert!(validate_package(&bad).is_err());
        // 词包 kind 写错
        let mut bad = sample_package();
        bad["contents"]["prompt_packs"][0]["kind"] = json!("code");
        assert!(validate_package(&bad).is_err());
    }

    #[test]
    fn validate_forward_tolerant() {
        let mut pkg = sample_package();
        pkg["format_version"] = json!(99);
        pkg["future_field"] = json!({"x": 1});
        pkg["contents"]["future_type"] = json!([{"id": "f"}]);
        let (manifest, warnings) = validate_package(&pkg).unwrap();
        assert_eq!(warnings.len(), 2);
        assert_eq!(content_counts(&manifest)["scenes"], 1);
    }

    fn test_conn() -> Connection {
        let conn = Connection::open_in_memory().unwrap();
        conn.execute_batch(
            "CREATE TABLE plugins(id TEXT PRIMARY KEY,name TEXT NOT NULL DEFAULT '',\
             version TEXT NOT NULL DEFAULT '',author TEXT NOT NULL DEFAULT '',\
             description TEXT NOT NULL DEFAULT '',manifest_json TEXT NOT NULL,\
             enabled_instructions_json TEXT NOT NULL DEFAULT '[]',\
             installed_at TEXT NOT NULL DEFAULT '',updated_at TEXT NOT NULL DEFAULT '');\
             CREATE TABLE plugin_character_enabled(plugin_id TEXT NOT NULL,\
             character_id INTEGER NOT NULL,enabled INTEGER NOT NULL DEFAULT 1,\
             PRIMARY KEY(plugin_id,character_id));\
             CREATE TABLE plugin_attachments(plugin_id TEXT NOT NULL,path TEXT NOT NULL,\
             mime TEXT NOT NULL DEFAULT '',size INTEGER NOT NULL DEFAULT 0,data BLOB NOT NULL,\
             PRIMARY KEY(plugin_id,path));\
             CREATE TABLE serial_progress(character_id INTEGER NOT NULL,plugin_id TEXT NOT NULL,\
             scene_id TEXT NOT NULL,chapter INTEGER NOT NULL DEFAULT 0,title TEXT NOT NULL DEFAULT '',\
             completed INTEGER NOT NULL DEFAULT 0,key_choice TEXT NOT NULL DEFAULT '',\
             ending TEXT NOT NULL DEFAULT '',flags_json TEXT NOT NULL DEFAULT '[]',\
             completed_at TEXT NOT NULL DEFAULT '',PRIMARY KEY(character_id,plugin_id,scene_id));",
        )
        .unwrap();
        conn
    }

    #[test]
    fn install_uninstall_only_removes_package() {
        let conn = test_conn();
        let (manifest, _) = validate_package(&sample_package()).unwrap();
        // 只勾选文风词包
        install_plugin(&conn, &manifest, &["st".to_string(), "不存在".to_string()]).unwrap();
        let p = get_plugin(&conn, "com.example.pack").unwrap();
        assert_eq!(p.enabled_instructions, vec!["st".to_string()]);
        assert_eq!(enabled_packs_of(&p).len(), 1);
        assert_eq!(scenes_of(&p).len(), 1);
        // 按角色默认启用，关掉后只影响该角色
        assert!(plugin_enabled_for(&conn, &p.id, 1));
        set_plugin_enabled_for(&conn, &p.id, 1, false).unwrap();
        assert!(!plugin_enabled_for(&conn, &p.id, 1));
        assert!(plugin_enabled_for(&conn, &p.id, 2));
        assert_eq!(plugins_for_character(&conn, 1).len(), 0);
        assert_eq!(plugins_for_character(&conn, 2).len(), 1);
        // 卸载删净
        assert!(uninstall_plugin(&conn, &p.id).unwrap());
        assert!(get_plugin(&conn, &p.id).is_none());
        let left: i64 = conn
            .query_row("SELECT COUNT(*) FROM plugin_character_enabled", [], |r| r.get(0))
            .unwrap();
        assert_eq!(left, 0);
        assert!(!uninstall_plugin(&conn, &p.id).unwrap());
    }

    #[test]
    fn export_roundtrip_shape() {
        let conn = test_conn();
        let (manifest, _) = validate_package(&sample_package()).unwrap();
        install_plugin(&conn, &manifest, &["jb".to_string()]).unwrap();
        set_plugin_enabled_for(&conn, "com.example.pack", 7, false).unwrap();
        let (exported, skipped) = export_plugins(&conn);
        assert_eq!(skipped, 0);
        assert_eq!(exported.len(), 1);
        assert_eq!(exported[0]["enabled_instructions"][0], "jb");
        assert_eq!(exported[0]["character_enabled"][0]["character_id"], 7);
        // 导出的包本体可再次校验通过（备份往返地基）
        assert!(validate_package(&exported[0]["package"]).is_ok());
    }

    #[test]
    fn serial_scene_fields_and_lock_019() {
        let mut pkg = sample_package();
        pkg["contents"]["scenes"] = json!([
            {"id": "ch1", "title": "一", "scene_prompt": "开场", "chapter": 1,
             "goal": "决定去不去", "end_condition": "做出决定",
             "flags": [{"id": "go", "label": "决定去"}]},
            {"id": "ch2", "title": "二", "scene_prompt": "承接", "chapter": 2,
             "goal": "挖出铁盒", "end_condition": "拿到钥匙", "ending": "雨停之后"},
            {"id": "free", "title": "自由幕", "scene_prompt": "随便演"}
        ]);
        let (manifest, _) = validate_package(&pkg).unwrap();
        let conn = test_conn();
        install_plugin(&conn, &manifest, &[]).unwrap();
        let p = get_plugin(&conn, "com.example.pack").unwrap();
        let scenes = scenes_of(&p);
        assert_eq!(scenes[0].chapter, 1);
        assert_eq!(scenes[0].flags, vec![("go".to_string(), "决定去".to_string())]);
        assert_eq!(scenes[2].chapter, 0);
        // 未完成第一章锁第二章；完成後解锁；普通幕不锁
        assert!(serial_lock_reason(&scenes, &[], &scenes[1]).is_some());
        assert!(serial_lock_reason(&scenes, &["ch1".into()], &scenes[1]).is_none());
        assert!(serial_lock_reason(&scenes, &[], &scenes[0]).is_none());
        assert!(serial_lock_reason(&scenes, &[], &scenes[2]).is_none());
        // 记录完成 + 旗标注入 + 进度总览
        record_serial_completion(&conn, 7, &scenes[0], "决定明早去", "",
            &[("go".into(), "决定去".into())]).unwrap();
        assert_eq!(completed_scene_ids(&conn, 7, "com.example.pack"), vec!["ch1".to_string()]);
        assert_eq!(serial_flags_for(&conn, 7, "com.example.pack").len(), 1);
        let progress = serial_progress_json(&conn, 7);
        assert_eq!(progress[0]["completed"][0]["key_choice"], "决定明早去");
        assert_eq!(export_serial_progress(&conn, 7).len(), 1);
        // 卸载连进度一起删
        uninstall_plugin(&conn, "com.example.pack").unwrap();
        assert!(completed_scene_ids(&conn, 7, "com.example.pack").is_empty());
    }

    #[test]
    fn attachments_validation_019() {
        // 1x1 PNG 魔数头 + 填充
        let png: Vec<u8> = [0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3].to_vec();
        let b64 = crate::api::base64_encode(&png);
        let ok = validate_attachments(&json!([
            {"path": "assets/cover.png", "data_base64": b64}
        ])).unwrap();
        assert_eq!(ok.len(), 1);
        assert_eq!(ok[0].mime, "image/png");
        // 路径穿越 / 绝对路径 / 非图片 / 魔数不对 全拒
        for bad in ["../evil.png", "assets/../../evil.png", "/abs.png", "assets/x.txt", "a\\..\\b.png"] {
            assert!(validate_attachment_path(bad).is_err(), "{bad}");
        }
        assert!(validate_attachments(&json!([
            {"path": "assets/fake.png", "data_base64": crate::api::base64_encode(b"not a png")}
        ])).is_err());
        // 数量上限
        let many: Vec<Value> = (0..201).map(|i| json!({
            "path": format!("a/{i}.png"), "data_base64": b64
        })).collect();
        assert!(validate_attachments(&Value::Array(many)).is_err());
        // 存取 + 导出 + 卸载删除
        let conn = test_conn();
        let (manifest, _) = validate_package(&sample_package()).unwrap();
        install_plugin(&conn, &manifest, &[]).unwrap();
        store_attachments(&conn, "com.example.pack", &ok).unwrap();
        assert_eq!(attachment_count(&conn, "com.example.pack"), 1);
        assert!(get_attachment(&conn, "com.example.pack", "assets/cover.png").is_some());
        assert!(get_attachment(&conn, "com.example.pack", "../cover.png").is_none());
        let (exported, _) = export_plugins(&conn);
        assert_eq!(exported[0]["attachments"][0]["path"], "assets/cover.png");
        uninstall_plugin(&conn, "com.example.pack").unwrap();
        assert_eq!(attachment_count(&conn, "com.example.pack"), 0);
    }

    #[test]
    fn scene_full_id_roundtrip() {
        let full = scene_full_id("com.example.pack", "cafe");
        assert_eq!(full, "plugin:com.example.pack:cafe");
        assert_eq!(
            parse_scene_full_id(&full),
            Some(("com.example.pack".to_string(), "cafe".to_string()))
        );
        assert!(parse_scene_full_id("rainy_cafe").is_none());
    }

    #[test]
    fn rainy_letters_sample_v110_validates() {
        // 《雨季来信》v1.1.0 样本随仓库发布，必须能被现行校验通过，
        // 五幕章节/目标/结束条件/旗标齐全，末幕有结局名。
        let raw = include_str!("../../docs/plugins/雨季来信-示例剧情包-v1.1.0.json");
        let package: Value = serde_json::from_str(raw).unwrap();
        assert_eq!(package["version"], "1.1.0");
        let (manifest, _warnings) = validate_package(&package).unwrap();
        let conn = test_conn();
        install_plugin(&conn, &manifest, &[]).unwrap();
        let plugin = get_plugin(&conn, "com.tazai.story.rainy-letters").unwrap();
        let scenes = scenes_of(&plugin);
        assert_eq!(scenes.len(), 5);
        for (i, scene) in scenes.iter().enumerate() {
            assert_eq!(scene.chapter, (i + 1) as i64, "{}", scene.scene_id);
            assert!(!scene.goal.trim().is_empty(), "{}", scene.scene_id);
            assert!(!scene.end_condition.trim().is_empty(), "{}", scene.scene_id);
            assert!(!scene.flags.is_empty(), "{}", scene.scene_id);
            assert!(scene.scene_prompt.contains("【目标】"), "{}", scene.scene_id);
            assert!(scene.scene_prompt.contains("【阻碍】"), "{}", scene.scene_id);
            assert!(scene.scene_prompt.contains("【转折】"), "{}", scene.scene_id);
        }
        assert!(!scenes[4].ending.trim().is_empty());
        // 未完成第一章时第二章锁定
        let reason = serial_lock_reason(&scenes, &[], &scenes[1]);
        assert!(reason.is_some());
    }
}
