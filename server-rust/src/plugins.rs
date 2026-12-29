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
//!     "scenes": [{"id","title","subtitle","level","min_stage","scene_prompt"}],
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

#[derive(Debug, Clone)]
pub struct PluginScene {
    pub plugin_id: String,
    pub scene_id: String,
    pub title: String,
    pub subtitle: String,
    pub level: Level,
    pub min_stage: i64,
    pub scene_prompt: String,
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
    const KNOWN: [&str; 5] = [
        "scenes",
        "world_entries",
        "prompt_packs",
        "personality_templates",
        "status_field_templates",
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
        scenes.push(json!({
            "id": item_id(item, "scene", i, &mut seen)?,
            "title": title,
            "subtitle": truncate_chars(&s(item, "subtitle"), 120),
            "level": level.as_str(),
            "min_stage": item.get("min_stage").and_then(|v| v.as_i64()).unwrap_or(0).clamp(0, 4),
            "scene_prompt": prompt,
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

    if scenes.is_empty()
        && world.is_empty()
        && packs.is_empty()
        && personality.is_empty()
        && status_templates.is_empty()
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
        }));
    }
    (out, skipped)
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
             PRIMARY KEY(plugin_id,character_id));",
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
    fn scene_full_id_roundtrip() {
        let full = scene_full_id("com.example.pack", "cafe");
        assert_eq!(full, "plugin:com.example.pack:cafe");
        assert_eq!(
            parse_scene_full_id(&full),
            Some(("com.example.pack".to_string(), "cafe".to_string()))
        );
        assert!(parse_scene_full_id("rainy_cafe").is_none());
    }
}
