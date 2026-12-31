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
//!                  // goal 本场景目标、end_condition 结束条件、
//!                  // flags 选择旗标 [{id,label}]、ending 结局名、
//!                  // image 场景图附件路径（如 assets/cover.png，zip 包内）
//!                  "chapter","goal","end_condition","flags","ending","image"}],
//!     "world_entries": [{"id","keywords","secondary_keywords","content",
//!                        "level","is_constant","probability","depth"}],
//!     "prompt_packs": [{"id","name","kind":"instruction|style","level","content"}],
//!     "personality_templates": [{"id","name","summary","description"}],
//!     "status_field_templates": [{"id","name","fields":[{"label","value","level"}]}],
//!     // 生活扩展第一批（0.1.11）：
//!     "life_events": [{"id","period","text"}],
//!     "routines": [{"id","name","periods":[{"from","to","status","proactive"}]}],
//!     // 生活扩展第二批：
//!     "festivals": [{"id","name","date":"MM-DD","advance_days","text"}],
//!     "growth_routes": [{"id","name","stages":[{"name","condition","min_stage",
//!                        "min_closeness","address_term","change"}]}],
//!     "tone_packs": [{"id","name","address_terms":[阶段0..4称呼],"tone"}],
//!     "memory_traits": [{"id","name","description","importance_weight",
//!                        "decay_rate","positive_weight","negative_weight"}],
//!     // 0.1.15 功能扩展（主题包）/ 剧情扩展（随机事件包）：
//!     "themes": [{"id","name","description",
//!                 "colors":{"primary","background","surface","text","muted",
//!                           "accent","bubble_self","bubble_other"},
//!                 "font","corner_radius","bubble_style",
//!                 "background":{"type":"color|image","value|path"},
//!                 "auto_switch":{"dates":["MM-DD"],"advance_days"}}],
//!     "random_events": [{"id","name","text","probability","scope",
//!                        "cooldown_days","level"}]
//!   }
//! }
//! ```
//! 向前容错：未知字段/未知内容类型忽略（记 warning），format_version
//! 高于当前已知版本时只解析认识的部分并提示；指令类内容（词包）
//! 导入时默认不生效，用户在确认页勾选才开（见 api 层）。
//!
//! 存储：整包规范化后存 plugins.manifest_json 一行，内容运行时从包里读；
//! 卸载删这一行 + 按角色启用记录，即只删包带进来的东西，用户自建与
//! 角色卡内容（独立表）一根汗毛不动。按角色启用见 applies_to 声明（0.2.0）：无声明/all 缺行=启用；
//! selected 只认显式启用行；character_packages 只对指定角色包入住的 TA。

use rusqlite::{params, Connection};
use serde_json::{json, Value};

use crate::db::now_iso;
use crate::domain::{classify_content_level, truncate_chars, Level};

/// 0.1.16 改名：导出写新标识，导入新旧都认（旧包兼容）。
pub const PLUGIN_FORMAT: &str = "chaoshou-plugin";
pub const PLUGIN_FORMAT_LEGACY: &str = "tazai-plugin";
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
/// 这是用户在设置页主动编辑的路径，勾选生效是用户本意。
pub fn set_theater_level_prompt_pack(
    conn: &Connection,
    content: &str,
) -> Result<bool, String> {
    write_theater_level_prompt_pack(conn, content, true)
}

/// 写剧场级词包内容；enable=false 时只写内容、不勾选启用
/// （旧词包迁移用：不擅自启用）。没装 L2 词包返回 false。
fn write_theater_level_prompt_pack(
    conn: &Connection,
    content: &str,
    enable: bool,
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
    if enable && !plugin.enabled_instructions.iter().any(|id| id == &pack_id) {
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
// 生活扩展第二批上限。
const MAX_FESTIVALS: usize = 100;
const MAX_GROWTH_ROUTES: usize = 20;
const MAX_GROWTH_STAGES: usize = 20;
const MAX_TONE_PACKS: usize = 20;
const MAX_MEMORY_TRAITS: usize = 20;
// 0.1.15：主题包（功能扩展）/ 随机事件包（剧情扩展）上限。
const MAX_THEMES: usize = 50;
const MAX_RANDOM_EVENTS: usize = 500;
/// 气泡样式枚举：圆角 / 直角 / 带尾巴 / 极简（无气泡底）。
pub const BUBBLE_STYLES: [&str; 4] = ["rounded", "square", "tail", "minimal"];
/// 主题配色键（写错键名整包拒绝，免得作者以为生效了其实被吞）。
pub const THEME_COLOR_KEYS: [&str; 8] = [
    "primary", "background", "surface", "text",
    "muted", "accent", "bubble_self", "bubble_other",
];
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
    /// 连载章节序（0.1.9）：0=非连载普通场景，>=1 按序解锁。
    pub chapter: i64,
    pub goal: String,
    pub end_condition: String,
    /// 选择旗标 (id, label)：模型标记命中后记录并注入后续场景。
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
    /// 0.2.0 适用范围声明（None=无声明的存量包，现状缺行启用）。
    pub applies_to: Option<Value>,
    /// 0.2.0 作者签名验章结果：verified/unsigned/mismatch。
    pub signature_status: String,
    /// 签名里的作者名（无签名为空串；与 manifest author 分开存）。
    pub signature_author: String,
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

/// 可选整数范围校验（生活扩展第二批）：缺省/为 null 返回 None；
/// 写了但不是整数或越界整包拒绝（与作息小时口径一致，不悄悄夹值）。
fn opt_i64_range(
    item: &Value,
    key: &str,
    min: i64,
    max: i64,
    label: &str,
) -> Result<Option<i64>, String> {
    match item.get(key) {
        None | Some(Value::Null) => Ok(None),
        Some(v) => {
            let n = v
                .as_i64()
                .ok_or_else(|| format!("{label} 必须是整数（{min}-{max}）。"))?;
            if !(min..=max).contains(&n) {
                return Err(format!("{label} 超出范围（{min}-{max}），收到 {n}，整包拒绝。"));
            }
            Ok(Some(n))
        }
    }
}

/// 可选小数范围校验：口径同 opt_i64_range。
fn opt_f64_range(
    item: &Value,
    key: &str,
    min: f64,
    max: f64,
    label: &str,
) -> Result<Option<f64>, String> {
    match item.get(key) {
        None | Some(Value::Null) => Ok(None),
        Some(v) => {
            let n = v
                .as_f64()
                .ok_or_else(|| format!("{label} 必须是数字（{min}-{max}）。"))?;
            if !n.is_finite() || n < min || n > max {
                return Err(format!("{label} 超出范围（{min}-{max}），收到 {n}，整包拒绝。"));
            }
            Ok(Some(n))
        }
    }
}

/// 解析每年固定日期 MM-DD（严格两位数；2 月允许 29 日，闰年才有当天）。
/// 农历/相对规则暂不支持，写了会在校验时整包拒绝并说明。
fn parse_month_day(raw: &str) -> Option<(u32, u32)> {
    let b = raw.as_bytes();
    if b.len() != 5 || b[2] != b'-' {
        return None;
    }
    if !b.iter().enumerate().all(|(i, c)| i == 2 || c.is_ascii_digit()) {
        return None;
    }
    let month: u32 = raw[0..2].parse().ok()?;
    let day: u32 = raw[3..5].parse().ok()?;
    let max_day = match month {
        1 | 3 | 5 | 7 | 8 | 10 | 12 => 31,
        4 | 6 | 9 | 11 => 30,
        2 => 29,
        _ => return None,
    };
    if day == 0 || day > max_day {
        return None;
    }
    Some((month, day))
}

/// 月日在闰年模板中的序数（1 月 1 日=1，12 月 31 日=366），
/// 供节日「还有几天」跨年计算；2 月 29 日序数 60。
fn month_day_ordinal(month: u32, day: u32) -> i64 {
    const BEFORE: [i64; 12] = [0, 31, 60, 91, 121, 152, 182, 213, 244, 274, 305, 335];
    BEFORE[(month - 1) as usize] + day as i64
}


/// 规范化 hex 色值：只收 #RGB / #RRGGBB / #RRGGBBAA，统一小写、
/// #RGB 展开为 #RRGGBB。非法返回 None（调用方整包拒绝）。
fn normalize_hex(raw: &str) -> Option<String> {
    let hex = raw.trim().strip_prefix('#')?;
    if !matches!(hex.len(), 3 | 6 | 8) || !hex.chars().all(|c| c.is_ascii_hexdigit()) {
        return None;
    }
    let lower = hex.to_ascii_lowercase();
    if lower.len() == 3 {
        Some(format!("#{}", lower.chars().flat_map(|c| [c, c]).collect::<String>()))
    } else {
        Some(format!("#{lower}"))
    }
}

/// 可选字符串严格校验：缺省/null 返回 None；写了但不是字符串整包拒绝
/// （不像 s() 那样悄悄变空，免得作者写错类型还以为生效）。
fn opt_strict_str(item: &Value, key: &str, label: &str) -> Result<Option<String>, String> {
    match item.get(key) {
        None | Some(Value::Null) => Ok(None),
        Some(Value::String(v)) => Ok(Some(v.trim().to_string())),
        Some(_) => Err(format!("{label} 必须是字符串。")),
    }
}

/// 字体名校验：只收字体名本身（字母/数字/空格/横线/下划线/中文等），
/// 路径、网址、注入字符一律拒绝——主题包不带字体文件，前端按名匹配
/// 系统/已装字体，匹配不到回退默认字体。
fn validate_font_name(raw: &str, theme_name: &str) -> Result<String, String> {
    let font = truncate_chars(raw.trim(), 60);
    if font.chars().any(|c| c.is_control()
        || matches!(c, '/' | '\\' | ':' | ';' | '<' | '>' | '"' | '\'' | '`'
                        | '(' | ')' | '[' | ']' | '{' | '}' | '.' | '|' | '&'))
    {
        return Err(format!(
            "主题「{theme_name}」font 只能写字体名（如 Noto Serif SC），不能写路径或网址，收到「{raw}」。"
        ));
    }
    Ok(font)
}

// ---------- 0.2.0 扩展包定版：适用范围 / 作者签名 / MD 内容 / 规则包 ----------
// 默认原则：没声明的，不猜、不全开、不写死。

/// 规则包上限（0.2.0）。
const MAX_RULES: usize = 200;
/// MD 内容文件上限：单个 1MB、总数 50 个、合计 4MB，超限整包拒绝。
pub const MAX_MARKDOWN_FILES: usize = 50;
pub const MAX_MARKDOWN_FILE_BYTES: usize = 1024 * 1024;
pub const MAX_MARKDOWN_TOTAL_BYTES: usize = 4 * 1024 * 1024;

/// 规范化 applies_to 声明。无声明返回 None（存量包现状：缺行启用）；
/// 声明了就严格校验，写错整包拒绝，不猜作者本意。
pub fn normalize_applies_to(raw: &Value) -> Result<Option<Value>, String> {
    match raw.get("applies_to") {
        None | Some(Value::Null) => Ok(None),
        Some(v) => {
            let obj = v.as_object().ok_or_else(|| {
                "applies_to 必须是对象，如 {\"mode\":\"all\"}、{\"mode\":\"selected\"} \
                 或 {\"mode\":\"character_packages\",\"package_ids\":[\"角色包id\"]}。"
                    .to_string()
            })?;
            let mode = obj
                .get("mode")
                .and_then(|m| m.as_str())
                .unwrap_or("")
                .trim();
            if !matches!(mode, "all" | "selected" | "character_packages") {
                return Err(format!(
                    "applies_to.mode 只能是 all（全部 TA）/selected（导入时挑）/\
                     character_packages（指定角色包），收到「{mode}」。"
                ));
            }
            let mut package_ids: Vec<String> = Vec::new();
            if let Some(ids) = obj.get("package_ids") {
                let arr = ids.as_array().ok_or_else(|| {
                    "applies_to.package_ids 必须是角色包 id 字符串数组。".to_string()
                })?;
                if arr.len() > 100 {
                    return Err("applies_to.package_ids 太多（上限 100 个），整包拒绝。".into());
                }
                for id in arr {
                    let id = id.as_str().unwrap_or("").trim().to_string();
                    if !valid_slug(&id) {
                        return Err(format!(
                            "applies_to.package_ids 里有不合法的角色包 id「{id}」。"
                        ));
                    }
                    if !package_ids.contains(&id) {
                        package_ids.push(id);
                    }
                }
            }
            if mode == "character_packages" && package_ids.is_empty() {
                return Err(
                    "applies_to.mode=character_packages 必须写 package_ids（指定哪些角色包入住的 TA），不能空着猜。"
                        .into(),
                );
            }
            if mode != "character_packages" && !package_ids.is_empty() {
                return Err(
                    "applies_to.package_ids 只在 mode=character_packages 时有意义，其它模式请删掉它。"
                        .into(),
                );
            }
            Ok(Some(if mode == "character_packages" {
                json!({"mode": mode, "package_ids": package_ids})
            } else {
                json!({"mode": mode})
            }))
        }
    }
}

/// manifest 里的 applies_to（规范化后或原始均可读；读不出当无声明，
/// 但导入校验已把写错的整包拒绝，这里只服务存量数据）。
pub fn applies_to_of(manifest: &Value) -> Option<Value> {
    normalize_applies_to(manifest).ok().flatten()
}

pub fn applies_to_mode(manifest: &Value) -> String {
    applies_to_of(manifest)
        .and_then(|a| a["mode"].as_str().map(|s| s.to_string()))
        .unwrap_or_default()
}

/// SHA-256 hex（手写实现，与角色包 checksums 同口径，不引新依赖）。
pub fn sha256_hex(data: &[u8]) -> String {
    const K: [u32; 64] = [
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
        0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
        0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
        0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
    ];
    let mut h: [u32; 8] = [
        0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
        0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
    ];
    let bit_len = (data.len() as u64).wrapping_mul(8);
    let mut msg = data.to_vec();
    msg.push(0x80);
    while msg.len() % 64 != 56 {
        msg.push(0);
    }
    msg.extend_from_slice(&bit_len.to_be_bytes());
    for chunk in msg.chunks_exact(64) {
        let mut w = [0u32; 64];
        for i in 0..16 {
            w[i] = u32::from_be_bytes([chunk[i * 4], chunk[i * 4 + 1], chunk[i * 4 + 2], chunk[i * 4 + 3]]);
        }
        for i in 16..64 {
            let s0 = w[i - 15].rotate_right(7) ^ w[i - 15].rotate_right(18) ^ (w[i - 15] >> 3);
            let s1 = w[i - 2].rotate_right(17) ^ w[i - 2].rotate_right(19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16].wrapping_add(s0).wrapping_add(w[i - 7]).wrapping_add(s1);
        }
        let (mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut hh) =
            (h[0], h[1], h[2], h[3], h[4], h[5], h[6], h[7]);
        for i in 0..64 {
            let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
            let ch = (e & f) ^ ((!e) & g);
            let t1 = hh.wrapping_add(s1).wrapping_add(ch).wrapping_add(K[i]).wrapping_add(w[i]);
            let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
            let maj = (a & b) ^ (a & c) ^ (b & c);
            let t2 = s0.wrapping_add(maj);
            hh = g; g = f; f = e; e = d.wrapping_add(t1);
            d = c; c = b; b = a; a = t1.wrapping_add(t2);
        }
        h[0] = h[0].wrapping_add(a); h[1] = h[1].wrapping_add(b);
        h[2] = h[2].wrapping_add(c); h[3] = h[3].wrapping_add(d);
        h[4] = h[4].wrapping_add(e); h[5] = h[5].wrapping_add(f);
        h[6] = h[6].wrapping_add(g); h[7] = h[7].wrapping_add(hh);
    }
    h.iter().map(|v| format!("{v:08x}")).collect()
}

/// 规范化 JSON 序列化（签名对象）：对象键按字典序（Unicode 码点序，
/// 即 Rust String 序）递归排序、无空白；数组保序；字符串按 JSON
/// 转义（serde_json 口径：只转义引号/反斜杠/控制字符，非 ASCII
/// 原样 UTF-8）；数字用最短十进制（整数无小数点）。工具侧必须
/// 按同一算法复算，细节见开发手册 0.2.0 签名章节。
pub fn canonical_json(v: &Value) -> String {
    let mut out = String::new();
    write_canonical(v, &mut out);
    out
}

fn write_canonical(v: &Value, out: &mut String) {
    match v {
        Value::Null => out.push_str("null"),
        Value::Bool(b) => out.push_str(if *b { "true" } else { "false" }),
        Value::Number(n) => out.push_str(&n.to_string()),
        Value::String(s) => {
            out.push_str(&serde_json::to_string(s).unwrap_or_else(|_| "\"\"".into()))
        }
        Value::Array(a) => {
            out.push('[');
            for (i, item) in a.iter().enumerate() {
                if i > 0 {
                    out.push(',');
                }
                write_canonical(item, out);
            }
            out.push(']');
        }
        Value::Object(obj) => {
            let mut keys: Vec<&String> = obj.keys().collect();
            keys.sort();
            out.push('{');
            for (i, key) in keys.iter().enumerate() {
                if i > 0 {
                    out.push(',');
                }
                out.push_str(&serde_json::to_string(key).unwrap_or_else(|_| "\"\"".into()));
                out.push(':');
                write_canonical(&obj[*key], out);
            }
            out.push('}');
        }
    }
}

/// 手写 base64 解码（标准字母表，容忍缺省填充与空白），减依赖。
pub fn base64_decode(input: &str) -> Option<Vec<u8>> {
    fn val(c: u8) -> Option<u32> {
        match c {
            b'A'..=b'Z' => Some((c - b'A') as u32),
            b'a'..=b'z' => Some((c - b'a' + 26) as u32),
            b'0'..=b'9' => Some((c - b'0' + 52) as u32),
            b'+' => Some(62),
            b'/' => Some(63),
            _ => None,
        }
    }
    let clean: Vec<u8> = input
        .bytes()
        .filter(|c| !c.is_ascii_whitespace() && *c != b'=')
        .collect();
    if clean.len() % 4 == 1 {
        return None;
    }
    let mut out = Vec::with_capacity(clean.len() * 3 / 4 + 3);
    for chunk in clean.chunks(4) {
        let mut acc: u32 = 0;
        for (i, c) in chunk.iter().enumerate() {
            acc |= val(*c)? << (18 - 6 * i);
        }
        out.push((acc >> 16) as u8);
        if chunk.len() > 2 {
            out.push((acc >> 8) as u8);
        }
        if chunk.len() > 3 {
            out.push(acc as u8);
        }
    }
    Some(out)
}

#[derive(Debug, Clone)]
pub struct SignatureInfo {
    /// verified / unsigned / mismatch（mismatch 不强拦，只提示）。
    pub status: String,
    /// signature.author（无签名为空串）。
    pub author: String,
}

/// 签名对象字节：manifest 去掉 signature 字段后的规范化序列化；
/// 有 MD 内容文件时再注入保留字段 _markdown_sha256
/// （{相对路径: 文件 UTF-8 字节的 SHA-256 hex}），MD 改一个字
/// 签名就对不上。fingerprints 为 (路径, hex) 列表。
pub fn signature_payload(manifest: &Value, fingerprints: &[(String, String)]) -> Vec<u8> {
    let mut obj = manifest.as_object().cloned().unwrap_or_default();
    obj.remove("signature");
    // 后端写入的验章结果不进签名对象（导出再导入不自相矛盾）。
    obj.remove("signature_status");
    if !fingerprints.is_empty() {
        let mut map = serde_json::Map::new();
        for (path, hex) in fingerprints {
            map.insert(path.clone(), json!(hex));
        }
        obj.insert("_markdown_sha256".to_string(), Value::Object(map));
    }
    canonical_json(&Value::Object(obj)).into_bytes()
}

/// 验章：无 signature 字段 = unsigned；字段畸形/公钥或签名长度不对/
/// 验不过 = mismatch（不整包拒绝，预览与列表明示，由用户决定）。
pub fn verify_signature(manifest: &Value, fingerprints: &[(String, String)]) -> SignatureInfo {
    let Some(sig) = manifest.get("signature").filter(|v| !v.is_null()) else {
        return SignatureInfo { status: "unsigned".into(), author: String::new() };
    };
    let author = truncate_chars(&s(sig, "author"), 80);
    let mismatch = SignatureInfo { status: "mismatch".into(), author: author.clone() };
    if s(sig, "algorithm") != "ed25519" {
        return mismatch;
    }
    let Some(pubkey) = base64_decode(&s(sig, "public_key")).filter(|b| b.len() == 32) else {
        return mismatch;
    };
    let Some(signature) = base64_decode(&s(sig, "signature")).filter(|b| b.len() == 64) else {
        return mismatch;
    };
    let mut pubkey_arr = [0u8; 32];
    pubkey_arr.copy_from_slice(&pubkey);
    let mut sig_arr = [0u8; 64];
    sig_arr.copy_from_slice(&signature);
    let Ok(key) = ed25519_dalek::VerifyingKey::from_bytes(&pubkey_arr) else {
        return mismatch;
    };
    let sig_obj = ed25519_dalek::Signature::from_bytes(&sig_arr);
    let payload = signature_payload(manifest, fingerprints);
    if key.verify_strict(&payload, &sig_obj).is_ok() {
        SignatureInfo { status: "verified".into(), author }
    } else {
        mismatch
    }
}

/// 一个 MD 内容文件（前端解 zip 后以文本送来，UTF-8 原样）。
#[derive(Debug, Clone)]
pub struct MarkdownFile {
    pub path: String,
    pub content: String,
}

/// MD 相对路径校验：只收包内相对 .md 路径，拒绝绝对路径/穿越/反斜杠。
pub fn validate_markdown_path(raw: &str) -> Result<String, String> {
    let path = raw.trim();
    if path.is_empty() || path.chars().count() > 200 {
        return Err(format!("MD 文件路径不合法「{raw}」。"));
    }
    if path.starts_with('/') || path.contains('\\') || path.contains(':') {
        return Err(format!(
            "MD 文件路径只收包内相对路径（如 world.md、docs/rules.md），收到「{raw}」。"
        ));
    }
    if !path.to_ascii_lowercase().ends_with(".md") {
        return Err(format!("MD 内容文件必须以 .md 结尾，收到「{raw}」。"));
    }
    if path.split('/').any(|seg| seg.is_empty() || seg == "." || seg == "..") {
        return Err(format!("MD 文件路径不合法「{raw}」（不能有空段或 ..）。"));
    }
    Ok(path.to_string())
}

/// 从请求体解析 markdown_files：数组 [{path, content}] 或对象
/// {路径: 文本} 两种都认；没带返回空。超限/重复路径整包拒绝。
pub fn parse_markdown_files(body: &Value) -> Result<Vec<MarkdownFile>, String> {
    let mut out: Vec<MarkdownFile> = Vec::new();
    let mut push = |path_raw: &str, content: &str, out: &mut Vec<MarkdownFile>| {
        let path = validate_markdown_path(path_raw)?;
        if content.len() > MAX_MARKDOWN_FILE_BYTES {
            return Err(format!("MD 文件「{path}」太大了（上限 1MB），整包拒绝。"));
        }
        if out.iter().any(|f| f.path == path) {
            return Err(format!("MD 文件「{path}」重复了，整包拒绝。"));
        }
        out.push(MarkdownFile { path, content: content.to_string() });
        Ok::<(), String>(())
    };
    match body.get("markdown_files") {
        None | Some(Value::Null) => {}
        Some(Value::Array(items)) => {
            for item in items {
                let path = item.get("path").and_then(|v| v.as_str()).unwrap_or("");
                let content = item.get("content").and_then(|v| v.as_str()).ok_or_else(|| {
                    format!("markdown_files 里「{path}」缺少 content 文本。")
                })?;
                push(path, content, &mut out)?;
            }
        }
        Some(Value::Object(map)) => {
            for (path, content) in map {
                let content = content.as_str().ok_or_else(|| {
                    format!("markdown_files 里「{path}」必须是文本。")
                })?;
                push(path, content, &mut out)?;
            }
        }
        Some(_) => {
            return Err("markdown_files 必须是数组 [{path,content}] 或对象 {路径:文本}。".into())
        }
    }
    if out.len() > MAX_MARKDOWN_FILES {
        return Err(format!("MD 文件太多（上限 {MAX_MARKDOWN_FILES} 个），整包拒绝。"));
    }
    if out.iter().map(|f| f.content.len()).sum::<usize>() > MAX_MARKDOWN_TOTAL_BYTES {
        return Err("MD 文件合计太大了（上限 4MB），整包拒绝。".into());
    }
    Ok(out)
}

/// MD 分节解析：`# 一级标题` 是文档名（忽略）；`## 二级标题` 开一条，
/// 标题即条目标题；正文开头的 `- key: value` 行是元信息（到第一行
/// 非元信息为止），其余是正文。没有二级标题时整篇是一条（标题取
/// 一级标题，没有则空）。返回 (标题, 元信息, 正文)。
pub fn parse_markdown_sections(
    content: &str,
) -> Vec<(String, Vec<(String, String)>, String)> {
    let mut doc_title = String::new();
    let mut sections: Vec<(String, Vec<String>)> = Vec::new();
    let mut preamble: Vec<String> = Vec::new();
    for line in content.lines() {
        let trimmed = line.trim_end();
        if let Some(rest) = trimmed.strip_prefix("## ") {
            sections.push((rest.trim().to_string(), Vec::new()));
        } else if let Some(rest) = trimmed.strip_prefix("# ") {
            if doc_title.is_empty() && sections.is_empty() {
                doc_title = rest.trim().to_string();
            } else if let Some((_, lines)) = sections.last_mut() {
                lines.push(trimmed.to_string());
            }
        } else if let Some((_, lines)) = sections.last_mut() {
            lines.push(trimmed.to_string());
        } else {
            preamble.push(trimmed.to_string());
        }
    }
    let raw_sections: Vec<(String, Vec<String>)> = if sections.is_empty() {
        vec![(doc_title, preamble)]
    } else {
        sections
    };
    raw_sections
        .into_iter()
        .map(|(title, lines)| {
            let mut meta: Vec<(String, String)> = Vec::new();
            let mut idx = 0;
            while idx < lines.len() {
                let line = lines[idx].trim();
                if line.is_empty() && meta.is_empty() {
                    idx += 1;
                    continue;
                }
                let Some(rest) = line.strip_prefix("- ") else { break };
                let Some((key, value)) = rest
                    .split_once(':')
                    .or_else(|| rest.split_once('：'))
                else {
                    break;
                };
                let key = key.trim().to_ascii_lowercase();
                if key.is_empty()
                    || !key.chars().all(|c| c.is_ascii_lowercase() || c == '_')
                {
                    break;
                }
                meta.push((key, value.trim().to_string()));
                idx += 1;
            }
            let body = lines[idx..].join("\n").trim().to_string();
            (title, meta, body)
        })
        .collect()
}

fn meta_get<'a>(meta: &'a [(String, String)], key: &str) -> Option<&'a str> {
    meta.iter().rev().find(|(k, _)| k == key).map(|(_, v)| v.as_str())
}

fn meta_i64(meta: &[(String, String)], key: &str) -> Option<i64> {
    meta_get(meta, key).and_then(|v| v.trim().parse::<i64>().ok())
}

fn meta_f64(meta: &[(String, String)], key: &str) -> Option<f64> {
    meta_get(meta, key).and_then(|v| v.trim().parse::<f64>().ok())
}

fn meta_bool(meta: &[(String, String)], key: &str) -> Option<bool> {
    match meta_get(meta, key).map(|v| v.trim().to_ascii_lowercase()).as_deref() {
        Some("true" | "1" | "yes") => Some(true),
        Some("false" | "0" | "no") => Some(false),
        _ => None,
    }
}

/// manifest 顶层 markdown 引用表：[{type, file, ...默认值}]。
/// 返回 (type, 规范化路径, 引用对象)。没声明返回空。
fn markdown_refs(manifest: &Value) -> Result<Vec<(String, String, Value)>, String> {
    match manifest.get("markdown") {
        None | Some(Value::Null) => Ok(Vec::new()),
        Some(Value::Array(items)) => {
            if items.len() > MAX_MARKDOWN_FILES {
                return Err(format!(
                    "markdown 引用太多（上限 {MAX_MARKDOWN_FILES} 个），整包拒绝。"
                ));
            }
            let mut out = Vec::new();
            for item in items {
                if !item.is_object() {
                    return Err("markdown 引用必须是对象，如 {\"type\":\"world_entries\",\"file\":\"world.md\"}。".into());
                }
                let ty = s(item, "type");
                if ty.is_empty() {
                    return Err("markdown 引用缺少 type（这个 MD 文件装什么内容）。".into());
                }
                let file = validate_markdown_path(&s(item, "file"))?;
                out.push((ty, file, item.clone()));
            }
            Ok(out)
        }
        Some(_) => Err("markdown 必须是引用数组 [{type,file}]。".into()),
    }
}

/// 按引用表取 MD 文件并算指纹；引用了却没送来整包拒绝（不猜、不跳过）。
/// 返回 (指纹表, 未被引用的文件路径)。
fn collect_markdown(
    manifest: &Value,
    files: &[MarkdownFile],
) -> Result<(Vec<(String, String, Value)>, Vec<(String, String)>, Vec<String>), String> {
    let refs = markdown_refs(manifest)?;
    let mut fingerprints: Vec<(String, String)> = Vec::new();
    for (_, file, _) in &refs {
        let Some(found) = files.iter().find(|f| &f.path == file) else {
            return Err(format!(
                "这个包引用了 MD 文件「{file}」但包里没找到，已整包拒绝（请确认 zip 里有这个文件）。"
            ));
        };
        if !fingerprints.iter().any(|(p, _)| p == file) {
            fingerprints.push((file.clone(), sha256_hex(found.content.as_bytes())));
        }
    }
    let unused: Vec<String> = files
        .iter()
        .filter(|f| !refs.iter().any(|(_, file, _)| file == &f.path))
        .map(|f| f.path.clone())
        .collect();
    Ok((refs, fingerprints, unused))
}

fn md_file_content<'a>(files: &'a [MarkdownFile], path: &str) -> &'a str {
    files
        .iter()
        .find(|f| f.path == path)
        .map(|f| f.content.as_str())
        .unwrap_or("")
}

/// 引用对象里的默认值（kind/level/priority/period 等标量），
/// 条目元信息没写时用它；元信息写了以元信息为准。
fn ref_default<'a>(reference: &'a Value, key: &str) -> Option<&'a Value> {
    reference.get(key).filter(|v| !v.is_null())
}

fn ref_default_str(reference: &Value, key: &str) -> Option<String> {
    ref_default(reference, key).and_then(|v| match v {
        Value::String(t) => Some(t.trim().to_string()),
        Value::Number(n) => Some(n.to_string()),
        Value::Bool(b) => Some(b.to_string()),
        _ => None,
    })
}

/// 把插件包 manifest 的 MD 引用展开进 contents（与 JSON 内容合并，
/// MD 条目追加在后），展开后删掉 markdown 引用表——规范化包是
/// 自包含 JSON，备份/导出再导入不需要 MD 文件。返回指纹表与警告。
fn expand_plugin_markdown(
    manifest: &mut Value,
    files: &[MarkdownFile],
) -> Result<(Vec<(String, String)>, Vec<String>), String> {
    let (refs, fingerprints, unused) = collect_markdown(manifest, files)?;
    let mut warnings: Vec<String> = unused
        .iter()
        .map(|p| format!("MD 文件「{p}」没有被 manifest 引用，已忽略。"))
        .collect();
    if refs.is_empty() {
        return Ok((fingerprints, warnings));
    }
    if !manifest.get("contents").map(|c| c.is_object()).unwrap_or(false) {
        if manifest.get("contents").is_some() && !manifest["contents"].is_null() {
            return Err("contents 必须是对象。".into());
        }
        manifest["contents"] = json!({});
    }
    for (ty, file, reference) in &refs {
        let content = md_file_content(files, file);
        let sections = parse_markdown_sections(content);
        let kind_default = ref_default_str(reference, "kind");
        let level_default = ref_default_str(reference, "level");
        let period_default = ref_default_str(reference, "period");
        let priority_default = ref_default(reference, "priority")
            .and_then(|v| v.as_i64());
        let mut entries: Vec<Value> = Vec::new();
        for (title, meta, body) in &sections {
            let id = meta_get(meta, "id").map(|v| v.to_string());
            let level = meta_get(meta, "level")
                .map(|v| v.to_string())
                .or_else(|| level_default.clone());
            let mut entry = serde_json::Map::new();
            if let Some(id) = id {
                entry.insert("id".into(), json!(id));
            }
            match ty.as_str() {
                "world_entries" | "world_book" => {
                    let keywords = meta_get(meta, "keywords")
                        .map(|v| v.to_string())
                        .unwrap_or_else(|| title.clone());
                    entry.insert("keywords".into(), json!(keywords));
                    if let Some(v) = meta_get(meta, "secondary_keywords") {
                        entry.insert("secondary_keywords".into(), json!(v));
                    }
                    entry.insert("content".into(), json!(body));
                    if let Some(v) = meta_bool(meta, "is_constant") {
                        entry.insert("is_constant".into(), json!(v));
                    }
                    if let Some(v) = meta_f64(meta, "probability") {
                        entry.insert("probability".into(), json!(v));
                    }
                    if let Some(v) = meta_i64(meta, "depth") {
                        entry.insert("depth".into(), json!(v));
                    }
                }
                "scenes" => {
                    entry.insert("title".into(), json!(title));
                    if let Some(v) = meta_get(meta, "subtitle") {
                        entry.insert("subtitle".into(), json!(v));
                    }
                    if let Some(v) = meta_i64(meta, "min_stage") {
                        entry.insert("min_stage".into(), json!(v));
                    }
                    entry.insert("scene_prompt".into(), json!(body));
                }
                "prompt_packs" => {
                    entry.insert("name".into(), json!(title));
                    let kind = meta_get(meta, "kind")
                        .map(|v| v.to_string())
                        .or_else(|| kind_default.clone());
                    if let Some(kind) = kind {
                        entry.insert("kind".into(), json!(kind));
                    }
                    entry.insert("content".into(), json!(body));
                }
                "life_events" => {
                    let period = meta_get(meta, "period")
                        .map(|v| v.to_string())
                        .or_else(|| period_default.clone());
                    if let Some(period) = period {
                        entry.insert("period".into(), json!(period));
                    }
                    entry.insert(
                        "text".into(),
                        json!(if body.is_empty() { title.clone() } else { body.clone() }),
                    );
                }
                "personality_templates" => {
                    entry.insert("name".into(), json!(title));
                    if let Some(v) = meta_get(meta, "summary") {
                        entry.insert("summary".into(), json!(v));
                    }
                    entry.insert("description".into(), json!(body));
                }
                "rule_pack" | "rules" => {
                    entry.insert("title".into(), json!(title));
                    let kind = meta_get(meta, "kind")
                        .map(|v| v.to_string())
                        .or_else(|| kind_default.clone());
                    match kind {
                        Some(kind) => {
                            entry.insert("kind".into(), json!(kind));
                        }
                        None => {
                            return Err(format!(
                                "MD 规则「{title}」（{file}）没声明 kind：元信息写 - kind: theater/status/regex，或在 manifest 引用里给默认 kind。不声明不猜，整包拒绝。"
                            ))
                        }
                    }
                    entry.insert("content".into(), json!(body));
                    if let Some(v) = meta_get(meta, "replacement") {
                        entry.insert("replacement".into(), json!(v));
                    }
                    let priority = meta_i64(meta, "priority").or(priority_default);
                    if let Some(v) = priority {
                        entry.insert("priority".into(), json!(v));
                    }
                }
                other => {
                    return Err(format!(
                        "markdown 引用 type「{other}」不认识（可用：world_entries/scenes/prompt_packs/life_events/personality_templates/rule_pack），整包拒绝，不悄悄丢内容。"
                    ))
                }
            }
            if let Some(level) = level {
                entry.insert("level".into(), json!(level));
            }
            entries.push(Value::Object(entry));
        }
        let key = match ty.as_str() {
            "world_book" => "world_entries",
            "rules" => "rule_pack",
            other => other,
        };
        if key == "rule_pack" {
            // rule_pack 是对象 {rules:[...]}，MD 规则追加进 rules。
            let existing = manifest["contents"].get("rule_pack").cloned();
            let mut rules: Vec<Value> = match existing {
                None | Some(Value::Null) => Vec::new(),
                Some(Value::Array(a)) => a,
                Some(Value::Object(o)) => o
                    .get("rules")
                    .and_then(|r| r.as_array())
                    .cloned()
                    .unwrap_or_default(),
                Some(_) => return Err("contents.rule_pack 必须是对象 {\"rules\":[...]}。".into()),
            };
            rules.extend(entries);
            manifest["contents"]["rule_pack"] = json!({"rules": rules});
        } else {
            let existing = manifest["contents"].get(key).cloned();
            let mut arr: Vec<Value> = match existing {
                None | Some(Value::Null) => Vec::new(),
                Some(Value::Array(a)) => a,
                Some(_) => return Err(format!("contents.{key} 必须是数组。")),
            };
            arr.extend(entries);
            manifest["contents"][key] = json!(arr);
        }
    }
    if let Some(obj) = manifest.as_object_mut() {
        obj.remove("markdown");
    }
    let _ = &mut warnings;
    Ok((fingerprints, warnings))
}

/// 把角色包 manifest 的 MD 引用展开进角色字段。文本型
/// （daily_persona/daily_life/theater_rules）整篇是正文，与 JSON
/// 里已有非空文本冲突时整包拒绝（两个来源不猜哪个算数）；
/// 列表型（world_book/openings/initial_memories）按二级标题分节
/// 追加。返回指纹表与警告。
pub fn expand_character_markdown(
    manifest: &mut Value,
    files: &[MarkdownFile],
) -> Result<(Vec<(String, String)>, Vec<String>), String> {
    let (refs, fingerprints, unused) = collect_markdown(manifest, files)?;
    let warnings: Vec<String> = unused
        .iter()
        .map(|p| format!("MD 文件「{p}」没有被 manifest 引用，已忽略。"))
        .collect();
    if refs.is_empty() {
        return Ok((fingerprints, warnings));
    }
    for (ty, file, reference) in &refs {
        let content = md_file_content(files, file);
        match ty.as_str() {
            "daily_persona" | "daily_life" => {
                let text = markdown_whole_text(content);
                let existing = manifest
                    .get(ty.as_str())
                    .map(|v| s(v, "text"))
                    .unwrap_or_default();
                if !existing.trim().is_empty() {
                    return Err(format!(
                        "角色包 {ty} 在 JSON 和 MD 文件「{file}」里都有内容，两个来源冲突，整包拒绝（只留一个）。"
                    ));
                }
                let provenance = ref_default_str(reference, "provenance")
                    .unwrap_or_else(|| "original".to_string());
                manifest[ty.as_str()] = json!({"text": text, "provenance": provenance});
            }
            "theater_rules" => {
                let text = markdown_whole_text(content);
                let existing = manifest
                    .get("theater")
                    .and_then(|t| t.get("rules"))
                    .map(|v| s(v, "text"))
                    .unwrap_or_default();
                if !existing.trim().is_empty() {
                    return Err(format!(
                        "角色包 theater.rules 在 JSON 和 MD 文件「{file}」里都有内容，两个来源冲突，整包拒绝（只留一个）。"
                    ));
                }
                if !manifest.get("theater").map(|t| t.is_object()).unwrap_or(false) {
                    manifest["theater"] = json!({});
                }
                let provenance = ref_default_str(reference, "provenance")
                    .unwrap_or_else(|| "original".to_string());
                manifest["theater"]["rules"] =
                    json!({"text": text, "provenance": provenance});
            }
            "world_book" | "world_entries" => {
                let mut entries: Vec<Value> = manifest
                    .get("world_book")
                    .and_then(|v| v.as_array())
                    .cloned()
                    .unwrap_or_default();
                for (title, meta, body) in parse_markdown_sections(content) {
                    let keywords: Vec<Value> = meta_get(&meta, "keywords")
                        .map(|v| {
                            v.split([',', '，'])
                                .map(|k| json!(k.trim()))
                                .filter(|k| k.as_str().map(|t| !t.is_empty()).unwrap_or(false))
                                .collect()
                        })
                        .unwrap_or_else(|| vec![json!(title.clone())]);
                    entries.push(json!({
                        "title": title,
                        "keywords": keywords,
                        "secondary_keywords": [],
                        "content": body,
                        "enabled": meta_bool(&meta, "enabled").unwrap_or(true),
                        "constant": meta_bool(&meta, "constant").unwrap_or(false),
                        "level": meta_get(&meta, "level").unwrap_or("L0"),
                        "probability": meta_f64(&meta, "probability").unwrap_or(100.0),
                    }));
                }
                manifest["world_book"] = json!(entries);
            }
            "openings" => {
                if !manifest.get("theater").map(|t| t.is_object()).unwrap_or(false) {
                    manifest["theater"] = json!({});
                }
                let mut entries: Vec<Value> = manifest["theater"]
                    .get("openings")
                    .and_then(|v| v.as_array())
                    .cloned()
                    .unwrap_or_default();
                for (title, meta, body) in parse_markdown_sections(content) {
                    entries.push(json!({
                        "title": title,
                        "content": body,
                        "level": meta_get(&meta, "level").unwrap_or("L0"),
                    }));
                }
                manifest["theater"]["openings"] = json!(entries);
            }
            "initial_memories" => {
                let mut entries: Vec<Value> = manifest
                    .get("character")
                    .and_then(|c| c.get("initial_memories"))
                    .and_then(|v| v.as_array())
                    .cloned()
                    .unwrap_or_default();
                for (title, meta, body) in parse_markdown_sections(content) {
                    let mut entry = serde_json::Map::new();
                    entry.insert(
                        "content".into(),
                        json!(if body.is_empty() { title } else { body }),
                    );
                    if let Some(v) = meta_i64(&meta, "importance") {
                        entry.insert("importance".into(), json!(v));
                    }
                    entries.push(Value::Object(entry));
                }
                if !manifest.get("character").map(|c| c.is_object()).unwrap_or(false) {
                    manifest["character"] = json!({});
                }
                manifest["character"]["initial_memories"] = json!(entries);
            }
            other => {
                return Err(format!(
                    "markdown 引用 type「{other}」不认识（角色包可用：daily_persona/daily_life/theater_rules/world_book/openings/initial_memories），整包拒绝，不悄悄丢内容。"
                ))
            }
        }
    }
    if let Some(obj) = manifest.as_object_mut() {
        obj.remove("markdown");
    }
    Ok((fingerprints, warnings))
}

/// 文本型 MD：去掉首行一级标题，其余原样（首尾空白裁掉）。
fn markdown_whole_text(content: &str) -> String {
    let mut lines: Vec<&str> = content.lines().collect();
    if let Some(first) = lines.iter().position(|l| !l.trim().is_empty()) {
        if lines[first].trim_start().starts_with("# ") {
            lines.drain(..=first);
        }
    }
    lines.join("\n").trim().to_string()
}

/// 初始记忆上限（0.2.0）：最多 50 条、每条 500 字，超限整包拒绝。
pub const MAX_INITIAL_MEMORIES: usize = 50;
pub const MAX_INITIAL_MEMORY_CHARS: usize = 500;

/// 校验角色包 character.initial_memories，返回规范化
/// [{content, importance}]（importance 缺省 3，范围 1-5）。
/// 没声明返回空；写错/超限整包拒绝并明示，不截断不丢条。
pub fn validate_initial_memories(manifest: &Value) -> Result<Vec<Value>, String> {
    let raw = manifest
        .get("character")
        .and_then(|c| c.get("initial_memories"));
    let items = match raw {
        None | Some(Value::Null) => return Ok(Vec::new()),
        Some(Value::Array(a)) => a,
        Some(_) => {
            return Err("character.initial_memories 必须是数组 [{content,importance}]。".into())
        }
    };
    if items.len() > MAX_INITIAL_MEMORIES {
        return Err(format!(
            "初始记忆太多（{} 条，上限 {MAX_INITIAL_MEMORIES} 条），整包拒绝。",
            items.len()
        ));
    }
    let mut out = Vec::new();
    for (i, item) in items.iter().enumerate() {
        if !item.is_object() {
            return Err(format!("初始记忆第 {} 条必须是对象 {{content,importance}}。", i + 1));
        }
        let content = s(item, "content");
        if content.is_empty() {
            return Err(format!("初始记忆第 {} 条 content 是空的，整包拒绝。", i + 1));
        }
        if content.chars().count() > MAX_INITIAL_MEMORY_CHARS {
            return Err(format!(
                "初始记忆第 {} 条太长（{} 字，上限 {MAX_INITIAL_MEMORY_CHARS} 字），整包拒绝。",
                i + 1,
                content.chars().count()
            ));
        }
        let importance = match item.get("importance") {
            None | Some(Value::Null) => 3,
            Some(v) => {
                let n = v.as_i64().ok_or_else(|| {
                    format!("初始记忆第 {} 条 importance 必须是整数 1-5。", i + 1)
                })?;
                if !(1..=5).contains(&n) {
                    return Err(format!(
                        "初始记忆第 {} 条 importance 超出范围（1-5），收到 {n}，整包拒绝。",
                        i + 1
                    ));
                }
                n
            }
        };
        out.push(json!({"content": content, "importance": importance}));
    }
    Ok(out)
}

/// 包类别推导（列表/预览 category）：作者声明 package_type 时以
/// 声明为准（校验在 validate_package）；否则按内容推导，规则包
/// 独立成类 category=rule，混装带 categories 数组逐类列明。
pub fn package_categories(manifest: &Value) -> Vec<String> {
    let c = manifest.get("contents");
    let has = |key: &str| {
        c.and_then(|c| c.get(key))
            .and_then(|v| v.as_array())
            .map(|a| !a.is_empty())
            .unwrap_or(false)
    };
    let has_rules = c
        .and_then(|c| c.get("rule_pack"))
        .map(|rp| match rp {
            Value::Array(a) => !a.is_empty(),
            Value::Object(o) => o
                .get("rules")
                .and_then(|r| r.as_array())
                .map(|a| !a.is_empty())
                .unwrap_or(false),
            _ => false,
        })
        .unwrap_or(false);
    let mut out: Vec<String> = Vec::new();
    if has("scenes") || has("random_events") {
        out.push("story".into());
    }
    if has("world_entries")
        || has("personality_templates")
        || has("status_field_templates")
        || has("prompt_packs")
        || has("life_events")
        || has("routines")
        || has("festivals")
        || has("growth_routes")
        || has("tone_packs")
        || has("memory_traits")
    {
        out.push("life".into());
    }
    if has("themes") {
        out.push("function".into());
    }
    if has_rules {
        out.push("rule".into());
    }
    out
}

pub fn package_category(manifest: &Value) -> String {
    let declared = s(manifest, "package_type");
    if matches!(declared.as_str(), "story" | "life" | "function" | "rule") {
        return declared;
    }
    let cats = package_categories(manifest);
    match cats.len() {
        0 => "life".to_string(),
        1 => cats[0].clone(),
        _ => "mixed".to_string(),
    }
}

#[derive(Debug, Clone)]
pub struct PluginRule {
    pub plugin_id: String,
    pub rule_id: String,
    pub title: String,
    pub kind: String, // theater | status | regex
    pub content: String,
    pub replacement: String,
    pub priority: i64,
}

/// 某角色生效的规则（0.2.0 规则包）：只收对该角色启用的包，
/// 同 rule id 多包冲突取 priority 最高者、同级取后装的包；
/// 结果按 priority 降序（同级按包安装顺序、包内顺序）。
pub fn rules_for_character(
    conn: &Connection,
    character_id: i64,
    kind: &str,
) -> Vec<PluginRule> {
    // (priority, 包序, 包内序, rule)；冲突比较 (priority, 包序) 大者胜。
    let mut best: Vec<(i64, usize, usize, PluginRule)> = Vec::new();
    for (pack_idx, plugin) in plugins_for_character(conn, character_id).iter().enumerate() {
        let rules = plugin
            .manifest
            .get("contents")
            .and_then(|c| c.get("rule_pack"))
            .and_then(|rp| rp.get("rules"))
            .and_then(|r| r.as_array())
            .cloned()
            .unwrap_or_default();
        for (rule_idx, item) in rules.iter().enumerate() {
            if s(item, "kind") != kind {
                continue;
            }
            let rule = PluginRule {
                plugin_id: plugin.id.clone(),
                rule_id: s(item, "id"),
                title: s(item, "title"),
                kind: kind.to_string(),
                content: s(item, "content"),
                replacement: s(item, "replacement"),
                priority: item.get("priority").and_then(|v| v.as_i64()).unwrap_or(0),
            };
            if rule.content.is_empty() {
                continue;
            }
            match best.iter_mut().find(|(_, _, _, r)| r.rule_id == rule.rule_id) {
                Some(slot) => {
                    if (rule.priority, pack_idx) >= (slot.0, slot.1) {
                        *slot = (rule.priority, pack_idx, rule_idx, rule);
                    }
                }
                None => best.push((rule.priority, pack_idx, rule_idx, rule)),
            }
        }
    }
    best.sort_by(|a, b| {
        b.0.cmp(&a.0).then(a.1.cmp(&b.1)).then(a.2.cmp(&b.2))
    });
    best.into_iter().map(|(_, _, _, r)| r).collect()
}

/// 校验并规范化一个插件包。成功返回 (规范化包, warnings)；
/// 失败返回中文错误，调用方整包拒绝、不写任何数据。
pub fn validate_package(raw: &Value) -> Result<(Value, Vec<String>), String> {
    validate_package_with_markdown(raw, &[])
}

/// 校验并规范化（带 MD 内容文件，0.2.0 混合格式）：先按 manifest
/// 顶层 markdown 引用把 MD 展开进 contents 再走同一套校验；验章
/// 对象是原始 manifest（去 signature）+ MD 文件指纹。旧 JSON 包
/// 不带 markdown 引用时行为与从前完全一致。
pub fn validate_package_with_markdown(
    raw: &Value,
    markdown_files: &[MarkdownFile],
) -> Result<(Value, Vec<String>), String> {
    if !raw.is_object() {
        return Err("插件包必须是 JSON 对象。".to_string());
    }
    // 验章在展开前对原始包做；展开后规范化包带 signature_status。
    let mut expanded = raw.clone();
    let (fingerprints, md_warnings) =
        expand_plugin_markdown(&mut expanded, markdown_files)?;
    let signature_info = verify_signature(raw, &fingerprints);
    let raw = &expanded;
    let mut warnings: Vec<String> = md_warnings;
    if ![PLUGIN_FORMAT, PLUGIN_FORMAT_LEGACY].contains(&s(raw, "format").as_str()) {
        return Err("这不是《朝守暮候》扩展包（缺少 format 标记）。".to_string());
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
    // 0.2.0 适用范围声明：写了严格校验，没写=None（存量现状）。
    let applies_to = normalize_applies_to(raw)?;
    // 0.2.0 类别声明（可选）：写了必须是已知类别，列表以声明为准。
    let package_type = s(raw, "package_type");
    if !package_type.is_empty()
        && !matches!(package_type.as_str(), "story" | "life" | "function" | "rule")
    {
        return Err(format!(
            "package_type 只能是 story（剧情）/life（生活）/function（功能）/rule（规则），收到「{package_type}」。"
        ));
    }
    let contents = raw.get("contents").cloned().unwrap_or_else(|| json!({}));
    if !contents.is_object() {
        return Err("contents 必须是对象。".to_string());
    }
    const KNOWN: [&str; 14] = [
        "scenes",
        "world_entries",
        "prompt_packs",
        "personality_templates",
        "status_field_templates",
        "life_events",
        "routines",
        "festivals",
        "growth_routes",
        "tone_packs",
        "memory_traits",
        "themes",
        "random_events",
        "rule_pack",
    ];
    if let Some(obj) = contents.as_object() {
        for key in obj.keys() {
            if !KNOWN.contains(&key.as_str()) {
                warnings.push(format!("不认识的内容类型「{key}」会被忽略。"));
            }
        }
    }

    // 剧场场景
    let mut scenes = Vec::new();
    let mut seen = Vec::new();
    for (i, item) in arr(&contents, "scenes")?.into_iter().enumerate() {
        if scenes.len() >= MAX_SCENES {
            return Err(format!("剧场场景太多（上限 {MAX_SCENES} 场景），整包拒绝。"));
        }
        if !item.is_object() {
            return Err("scenes 里有条目不是对象。".to_string());
        }
        let title = truncate_chars(&s(item, "title"), 60);
        let prompt = truncate_chars(&s(item, "scene_prompt"), 4000);
        if title.is_empty() || prompt.is_empty() {
            return Err("剧场场景必须有 title 和 scene_prompt。".to_string());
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
                    warnings.push(format!("场景「{title}」的场景图路径不合法，已忽略图片。"));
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

    // 节日仪式（生活扩展第二批）：每年固定日期 MM-DD，临近/当天注入。
    let mut festivals = Vec::new();
    let mut seen = Vec::new();
    for (i, item) in arr(&contents, "festivals")?.into_iter().enumerate() {
        if festivals.len() >= MAX_FESTIVALS {
            return Err(format!("节日太多（上限 {MAX_FESTIVALS} 个），整包拒绝。"));
        }
        if !item.is_object() {
            return Err("festivals 里有条目不是对象。".to_string());
        }
        let fname = truncate_chars(&s(item, "name"), 60);
        let text = truncate_chars(&s(item, "text"), 500);
        if fname.is_empty() || text.is_empty() {
            return Err("节日必须有 name 和 text（仪式/氛围文本）。".to_string());
        }
        let date_raw = s(item, "date");
        if parse_month_day(&date_raw).is_none() {
            return Err(format!(
                "节日「{fname}」date 必须是每年固定日期 MM-DD（如 01-01、12-25；农历/相对规则暂不支持），收到「{date_raw}」。"
            ));
        }
        let advance_days = opt_i64_range(
            item, "advance_days", 0, 30,
            &format!("节日「{fname}」advance_days（提前天数）"),
        )?
        .unwrap_or(3);
        festivals.push(json!({
            "id": item_id(item, "festival", i, &mut seen)?,
            "name": fname,
            "date": date_raw,
            "advance_days": advance_days,
            "text": text,
        }));
    }
    // 成长路线（生活扩展第二批）：阶段列表，门槛（关系阶段/亲近值）
    // 须从低到高排，解锁后称呼/互动按该阶段变化。
    let mut growth_routes = Vec::new();
    let mut seen = Vec::new();
    for (i, item) in arr(&contents, "growth_routes")?.into_iter().enumerate() {
        if growth_routes.len() >= MAX_GROWTH_ROUTES {
            return Err(format!("成长路线太多（上限 {MAX_GROWTH_ROUTES} 条），整包拒绝。"));
        }
        if !item.is_object() {
            return Err("growth_routes 里有条目不是对象。".to_string());
        }
        let rname = truncate_chars(&s(item, "name"), 60);
        if rname.is_empty() {
            return Err("成长路线必须有 name。".to_string());
        }
        let stage_items = match item.get("stages") {
            None | Some(Value::Null) => Vec::new(),
            Some(Value::Array(a)) => a.iter().collect::<Vec<_>>(),
            Some(_) => return Err(format!("成长路线「{rname}」stages 必须是数组。")),
        };
        let mut stages = Vec::new();
        let mut prev_stage = 0i64;
        let mut prev_closeness = 0.0f64;
        for st in stage_items {
            if stages.len() >= MAX_GROWTH_STAGES {
                return Err(format!(
                    "成长路线「{rname}」阶段太多（上限 {MAX_GROWTH_STAGES} 个），整包拒绝。"
                ));
            }
            if !st.is_object() {
                return Err("growth_routes 的 stages 里有条目不是对象。".to_string());
            }
            let st_name = truncate_chars(&s(st, "name"), 60);
            let change = truncate_chars(&s(st, "change"), 500);
            if st_name.is_empty() || change.is_empty() {
                return Err(format!(
                    "成长路线「{rname}」每个阶段必须有 name 和 change（称呼/互动变化文本）。"
                ));
            }
            let min_stage = opt_i64_range(
                st, "min_stage", 0, 4,
                &format!("成长路线「{rname}」阶段「{st_name}」min_stage（关系阶段）"),
            )?
            .unwrap_or(0);
            let min_closeness = opt_f64_range(
                st, "min_closeness", 0.0, 1.0,
                &format!("成长路线「{rname}」阶段「{st_name}」min_closeness（亲近阈值）"),
            )?
            .unwrap_or(0.0);
            if min_stage < prev_stage || min_closeness < prev_closeness {
                return Err(format!(
                    "成长路线「{rname}」阶段门槛要从低到高排（min_stage/min_closeness 不能倒退）。"
                ));
            }
            prev_stage = min_stage;
            prev_closeness = min_closeness;
            stages.push(json!({
                "name": st_name,
                "condition": truncate_chars(&s(st, "condition"), 200),
                "min_stage": min_stage,
                "min_closeness": min_closeness,
                "address_term": truncate_chars(&s(st, "address_term"), 40),
                "change": change,
            }));
        }
        if stages.is_empty() {
            return Err(format!("成长路线「{rname}」没有阶段。"));
        }
        growth_routes.push(json!({
            "id": item_id(item, "route", i, &mut seen)?,
            "name": rname,
            "stages": stages,
        }));
    }
    // 称呼语气（生活扩展第二批）：按关系阶段 0-4 的称呼表 + 语气说明。
    // 称呼表可只写前几阶，规范化补齐 5 格；空位查询时沿用更早阶段。
    let mut tone_packs = Vec::new();
    let mut seen = Vec::new();
    for (i, item) in arr(&contents, "tone_packs")?.into_iter().enumerate() {
        if tone_packs.len() >= MAX_TONE_PACKS {
            return Err(format!("称呼语气包太多（上限 {MAX_TONE_PACKS} 个），整包拒绝。"));
        }
        if !item.is_object() {
            return Err("tone_packs 里有条目不是对象。".to_string());
        }
        let tname = truncate_chars(&s(item, "name"), 60);
        let tone = truncate_chars(&s(item, "tone"), 1000);
        if tname.is_empty() || tone.is_empty() {
            return Err("称呼语气包必须有 name 和 tone（语气说明文本）。".to_string());
        }
        let terms_raw = match item.get("address_terms") {
            Some(Value::Array(a)) => a,
            _ => {
                return Err(format!(
                    "称呼语气包「{tname}」必须有 address_terms 称呼表（按关系阶段 0-4 排列的数组）。"
                ))
            }
        };
        if terms_raw.is_empty() || terms_raw.len() > 5 {
            return Err(format!(
                "称呼语气包「{tname}」address_terms 须为 1-5 个（对应关系阶段 0-4）。"
            ));
        }
        let mut terms: Vec<String> = Vec::new();
        for t in terms_raw {
            let Some(t) = t.as_str() else {
                return Err(format!("称呼语气包「{tname}」称呼必须是字符串。"));
            };
            terms.push(truncate_chars(t.trim(), 40));
        }
        if terms.iter().all(|t| t.is_empty()) {
            return Err(format!("称呼语气包「{tname}」称呼表不能全空。"));
        }
        terms.resize(5, String::new());
        tone_packs.push(json!({
            "id": item_id(item, "tone", i, &mut seen)?,
            "name": tname,
            "address_terms": terms,
            "tone": tone,
        }));
    }
    // 记忆性格（生活扩展第二批）：记忆偏好参数（倍率，1=默认）+ 说明。
    // 记仇=negative_weight 高，只记甜蜜=positive 高/negative 低，
    // 健忘=decay_rate 高、importance_weight 低。
    let mut memory_traits = Vec::new();
    let mut seen = Vec::new();
    for (i, item) in arr(&contents, "memory_traits")?.into_iter().enumerate() {
        if memory_traits.len() >= MAX_MEMORY_TRAITS {
            return Err(format!("记忆性格太多（上限 {MAX_MEMORY_TRAITS} 个），整包拒绝。"));
        }
        if !item.is_object() {
            return Err("memory_traits 里有条目不是对象。".to_string());
        }
        let mname = truncate_chars(&s(item, "name"), 60);
        if mname.is_empty() {
            return Err("记忆性格必须有 name。".to_string());
        }
        let weight = |key: &str, label: &str| -> Result<f64, String> {
            Ok(opt_f64_range(item, key, 0.0, 3.0,
                &format!("记忆性格「{mname}」{key}（{label}）"))?
                .unwrap_or(1.0))
        };
        memory_traits.push(json!({
            "id": item_id(item, "memory", i, &mut seen)?,
            "name": mname,
            "description": truncate_chars(&s(item, "description"), 500),
            "importance_weight": weight("importance_weight", "重要性权重")?,
            "decay_rate": weight("decay_rate", "衰减速度")?,
            "positive_weight": weight("positive_weight", "甜蜜记忆权重")?,
            "negative_weight": weight("negative_weight", "负面记忆权重")?,
        }));
    }


    // 主题包（0.1.15 功能扩展）：纯外观数据，不带代码/字体文件。
    // 配色 hex、字体名、圆角、气泡样式、背景（色值或 zip 附件图引用）、
    // 节日日期自动换（auto_switch）逐项严格校验，写错整包拒绝。
    let mut themes = Vec::new();
    let mut seen = Vec::new();
    for (i, item) in arr(&contents, "themes")?.into_iter().enumerate() {
        if themes.len() >= MAX_THEMES {
            return Err(format!("主题太多（上限 {MAX_THEMES} 套），整包拒绝。"));
        }
        if !item.is_object() {
            return Err("themes 里有条目不是对象。".to_string());
        }
        let tname = truncate_chars(&s(item, "name"), 60);
        if tname.is_empty() {
            return Err("主题必须有 name。".to_string());
        }
        // 配色：必须是对象、至少一个键、键名在白名单内、值是合法 hex。
        let colors_raw = match item.get("colors") {
            Some(Value::Object(obj)) if !obj.is_empty() => obj,
            _ => return Err(format!(
                "主题「{tname}」必须有 colors 配色对象（至少一个色值，如 {{\"primary\":\"#C96F4A\"}}）。"
            )),
        };
        let mut colors = serde_json::Map::new();
        for (key, value) in colors_raw {
            if !THEME_COLOR_KEYS.contains(&key.as_str()) {
                return Err(format!(
                    "主题「{tname}」colors 里有不认识的配色键「{key}」（可用：{}）。",
                    THEME_COLOR_KEYS.join("/")
                ));
            }
            let raw = value.as_str().unwrap_or_default();
            let hex = normalize_hex(raw).ok_or_else(|| format!(
                "主题「{tname}」colors.{key} 必须是 hex 色值（#RGB/#RRGGBB/#RRGGBBAA），收到「{raw}」。"
            ))?;
            colors.insert(key.clone(), json!(hex));
        }
        let font = validate_font_name(
            &opt_strict_str(item, "font", &format!("主题「{tname}」font"))?.unwrap_or_default(),
            &tname,
        )?;
        let corner_radius = opt_i64_range(
            item, "corner_radius", 0, 48,
            &format!("主题「{tname}」corner_radius（圆角 dp）"),
        )?.unwrap_or(16);
        let bubble_style = opt_strict_str(item, "bubble_style", &format!("主题「{tname}」bubble_style"))?
            .filter(|v| !v.is_empty())
            .unwrap_or_else(|| "rounded".to_string());
        if !BUBBLE_STYLES.contains(&bubble_style.as_str()) {
            return Err(format!(
                "主题「{tname}」bubble_style 只能是 {}，收到「{bubble_style}」。",
                BUBBLE_STYLES.join("/")
            ));
        }
        // 背景：对象 {type:color,value:#hex} / {type:image,path:assets/x.png}，
        // 也收简写字符串（#hex=纯色、其余=附件图路径）与 {color}/{image} 别名，
        // 以及顶层 background_image 相对路径（0.1.17 与前端约定字段，
        // 写了就以它为准）。没写背景时用 colors.background 兜底。
        let background_image_raw = opt_strict_str(
            item, "background_image", &format!("主题「{tname}」background_image"),
        )?.unwrap_or_default();
        let background = if !background_image_raw.trim().is_empty() {
            let path = validate_attachment_path(&background_image_raw).map_err(|_| format!(
                "主题「{tname}」background_image 背景图路径不合法（只收 zip 包内图片相对路径，如 assets/bg.png），收到「{background_image_raw}」。"))?;
            json!({"type": "image", "path": path})
        } else { match item.get("background") {
            None | Some(Value::Null) => json!({
                "type": "color",
                "value": colors.get("background").cloned().unwrap_or_else(|| json!("")),
            }),
            Some(Value::String(v)) if v.trim().starts_with('#') => {
                let hex = normalize_hex(v).ok_or_else(|| format!(
                    "主题「{tname}」background 色值不合法，收到「{v}」。"))?;
                json!({"type": "color", "value": hex})
            }
            Some(Value::String(v)) => {
                let path = validate_attachment_path(v).map_err(|_| format!(
                    "主题「{tname}」background 背景图路径不合法（只收 zip 包内图片相对路径，如 assets/bg.png），收到「{v}」。"))?;
                json!({"type": "image", "path": path})
            }
            Some(Value::Object(obj)) => {
                let bg = Value::Object(obj.clone());
                let kind = opt_strict_str(&bg, "type", &format!("主题「{tname}」background.type"))?
                    .filter(|v| !v.is_empty());
                match kind.as_deref() {
                    Some("color") | None if bg.get("value").is_some() || bg.get("color").is_some() => {
                        let raw = s(&bg, "value");
                        let raw = if raw.is_empty() { s(&bg, "color") } else { raw };
                        let hex = normalize_hex(&raw).ok_or_else(|| format!(
                            "主题「{tname}」background 色值不合法，收到「{raw}」。"))?;
                        json!({"type": "color", "value": hex})
                    }
                    Some("image") | None if bg.get("path").is_some() || bg.get("image").is_some() => {
                        let raw = s(&bg, "path");
                        let raw = if raw.is_empty() { s(&bg, "image") } else { raw };
                        let path = validate_attachment_path(&raw).map_err(|_| format!(
                            "主题「{tname}」background 背景图路径不合法（只收 zip 包内图片相对路径，如 assets/bg.png），收到「{raw}」。"))?;
                        json!({"type": "image", "path": path})
                    }
                    _ => return Err(format!(
                        "主题「{tname}」background.type 只能是 color 或 image。"
                    )),
                }
            }
            Some(_) => return Err(format!("主题「{tname}」background 必须是对象或字符串。")),
        } };
        // 节日自动换：auto_switch{dates:[MM-DD],advance_days}，
        // 也收 festival_dates / auto_dates 数组简写。日期严格 MM-DD。
        let (auto_dates_raw, advance_days) = match item.get("auto_switch") {
            None | Some(Value::Null) => {
                let dates = item.get("festival_dates").or_else(|| item.get("auto_dates"));
                (dates.cloned(), 0i64)
            }
            Some(Value::Object(_)) => {
                let auto = item.get("auto_switch").unwrap();
                let advance = opt_i64_range(
                    auto, "advance_days", 0, 30,
                    &format!("主题「{tname}」auto_switch.advance_days（提前天数）"),
                )?.unwrap_or(0);
                (auto.get("dates").cloned(), advance)
            }
            Some(_) => return Err(format!(
                "主题「{tname}」auto_switch 必须是对象（如 {{\"dates\":[\"12-25\"],\"advance_days\":2}}）。"
            )),
        };
        let mut auto_dates: Vec<String> = Vec::new();
        if let Some(dates) = auto_dates_raw {
            let arr = dates.as_array().ok_or_else(|| format!(
                "主题「{tname}」auto_switch.dates 必须是 MM-DD 日期数组。"))?;
            if arr.len() > 60 {
                return Err(format!("主题「{tname}」自动换日期太多（上限 60 个），整包拒绝。"));
            }
            for d in arr {
                let raw = d.as_str().unwrap_or_default().trim();
                if parse_month_day(raw).is_none() {
                    return Err(format!(
                        "主题「{tname}」自动换日期必须是每年固定日期 MM-DD（如 12-25；农历/相对规则暂不支持），收到「{raw}」。"
                    ));
                }
                if !auto_dates.iter().any(|x| x == raw) {
                    auto_dates.push(raw.to_string());
                }
            }
        }
        themes.push(json!({
            "id": item_id(item, "theme", i, &mut seen)?,
            "name": tname,
            "description": truncate_chars(&s(item, "description"), 200),
            "colors": Value::Object(colors),
            "font": font,
            "corner_radius": corner_radius,
            "bubble_style": bubble_style,
            // background_image 与 background.path 同值下发（相对路径原样），
            // 前端按插件附件目录/附件接口解析；纯色背景为空串。
            "background_image": if background["type"] == "image" {
                background["path"].clone()
            } else { json!("") },
            "background": background,
            "auto_switch": {"dates": auto_dates, "advance_days": advance_days},
        }));
    }
    // 随机事件包（0.1.15 剧情扩展）：事件池按概率在日常/剧场随机触发，
    // 冷却天数内同一事件对同一角色不重复。level 与幕/世界书同口径，
    // 日常只注入日常分寸内、剧场只注入本场 level 内，不串账。
    let mut random_events = Vec::new();
    let mut seen = Vec::new();
    for (i, item) in arr(&contents, "random_events")?.into_iter().enumerate() {
        if random_events.len() >= MAX_RANDOM_EVENTS {
            return Err(format!("随机事件太多（上限 {MAX_RANDOM_EVENTS} 条），整包拒绝。"));
        }
        if !item.is_object() {
            return Err("random_events 里有条目不是对象。".to_string());
        }
        let text = truncate_chars(&s(item, "text"), 500);
        if text.is_empty() {
            return Err("随机事件必须有 text（事件文本）。".to_string());
        }
        let probability = opt_f64_range(
            item, "probability", 0.0, 1.0,
            "随机事件 probability（触发概率 0-1）",
        )?.unwrap_or(0.1);
        let scope = opt_strict_str(item, "scope", "随机事件 scope")?
            .filter(|v| !v.is_empty())
            .unwrap_or_else(|| "both".to_string());
        if !matches!(scope.as_str(), "chat" | "theater" | "both") {
            return Err(format!(
                "随机事件 scope 只能是 chat（日常）/theater（剧场）/both（都可），收到「{scope}」。"
            ));
        }
        let cooldown_days = opt_i64_range(
            item, "cooldown_days", 0, 365,
            "随机事件 cooldown_days（冷却天数）",
        )?.unwrap_or(7);
        let level = parse_level(item, &text)?;
        random_events.push(json!({
            "id": item_id(item, "random", i, &mut seen)?,
            "name": truncate_chars(&s(item, "name"), 60),
            "text": text,
            "probability": probability,
            "scope": scope,
            "cooldown_days": cooldown_days,
            "level": level.as_str(),
        }));
    }

    // 规则包（0.2.0）：contents.rule_pack={"rules":[...]}（也认数组简写）。
    // kind=theater 进剧场提示、status 进日常状态提示、regex 接入正则
    // 替换链；同 rule id 多包冲突取 priority 最高、同级后装（运行时
    // rules_for_character）。kind 没声明不猜，整包拒绝。
    let mut rules = Vec::new();
    {
        let rule_items: Vec<Value> = match contents.get("rule_pack") {
            None | Some(Value::Null) => Vec::new(),
            Some(Value::Array(a)) => a.clone(),
            Some(Value::Object(o)) => match o.get("rules") {
                None | Some(Value::Null) => Vec::new(),
                Some(Value::Array(a)) => a.clone(),
                Some(_) => {
                    return Err("contents.rule_pack.rules 必须是数组。".to_string())
                }
            },
            Some(_) => {
                return Err(
                    "contents.rule_pack 必须是对象 {\"rules\":[...]}。".to_string()
                )
            }
        };
        let mut seen = Vec::new();
        for (i, item) in rule_items.iter().enumerate() {
            if rules.len() >= MAX_RULES {
                return Err(format!("规则太多（上限 {MAX_RULES} 条），整包拒绝。"));
            }
            if !item.is_object() {
                return Err("rule_pack.rules 里有条目不是对象。".to_string());
            }
            let title = truncate_chars(&s(item, "title"), 60);
            let kind = s(item, "kind").to_ascii_lowercase();
            if !matches!(kind.as_str(), "theater" | "status" | "regex") {
                return Err(format!(
                    "规则「{}」kind 只能是 theater（剧场）/status（状态）/regex（正则），收到「{kind}」。没声明不猜，整包拒绝。",
                    if title.is_empty() { "未命名" } else { &title }
                ));
            }
            let content = truncate_chars(&s(item, "content"), 4000);
            if content.is_empty() {
                return Err(format!(
                    "规则「{}」必须有 content（规则文本/正则）。",
                    if title.is_empty() { "未命名" } else { &title }
                ));
            }
            let replacement = truncate_chars(&s(item, "replacement"), 2000);
            if kind != "regex" && !replacement.is_empty() {
                return Err(format!(
                    "规则「{title}」replacement 只对 kind=regex 有意义，其它规则请删掉它。"
                ));
            }
            if kind == "regex"
                && crate::domain::compile_tavern_regex(&content).is_none()
            {
                warnings.push(format!(
                    "正则规则「{title}」的正则语法不受支持，导入后会被跳过、不会生效。"
                ));
            }
            let priority = opt_i64_range(
                item, "priority", -1000, 1000,
                &format!("规则「{title}」priority（优先级）"),
            )?
            .unwrap_or(0);
            let rule_id = item_id(item, "rule", i, &mut seen)?;
            rules.push(json!({
                "id": rule_id,
                "title": if title.is_empty() { rule_id.clone() } else { title },
                "kind": kind,
                "content": content,
                "replacement": replacement,
                "priority": priority,
            }));
        }
    }
    if package_type == "rule" && rules.is_empty() {
        return Err("package_type 声明为 rule（规则包）但 contents.rule_pack 里没有规则，整包拒绝。".into());
    }

    if scenes.is_empty()
        && world.is_empty()
        && packs.is_empty()
        && personality.is_empty()
        && status_templates.is_empty()
        && life_events.is_empty()
        && routines.is_empty()
        && festivals.is_empty()
        && growth_routes.is_empty()
        && tone_packs.is_empty()
        && memory_traits.is_empty()
        && themes.is_empty()
        && random_events.is_empty()
        && rules.is_empty()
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
            "festivals": festivals,
            "growth_routes": growth_routes,
            "tone_packs": tone_packs,
            "memory_traits": memory_traits,
            "themes": themes,
            "random_events": random_events,
            "rule_pack": {"rules": rules},
        },
    });
    let mut manifest = manifest;
    if let Some(applies_to) = applies_to {
        manifest["applies_to"] = applies_to;
    }
    if !package_type.is_empty() {
        manifest["package_type"] = json!(package_type);
    }
    // 作者签名原样保留（导出/备份可见）；signature_status 是后端
    // 验章结果，导入时一律重算、不信任包里自带的这个字段。
    if let Some(sig) = raw.get("signature").filter(|v| !v.is_null()) {
        manifest["signature"] = sig.clone();
    }
    manifest["signature_status"] = json!(signature_info.status);
    if !signature_info.author.is_empty() {
        manifest["signature_author"] = json!(signature_info.author);
    }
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
        "festivals": n("festivals"),
        "growth_routes": n("growth_routes"),
        "tone_packs": n("tone_packs"),
        "memory_traits": n("memory_traits"),
        "themes": n("themes"),
        "random_events": n("random_events"),
        "rules": c
            .and_then(|c| c.get("rule_pack"))
            .and_then(|rp| rp.get("rules"))
            .and_then(|r| r.as_array())
            .map(|a| a.len())
            .unwrap_or(0),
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
    applies_to_json: String,
    signature_status: String,
    signature_author: String,
) -> Option<InstalledPlugin> {
    let manifest: Value = serde_json::from_str(&manifest_json).ok()?;
    let enabled_instructions: Vec<String> =
        serde_json::from_str(&enabled_json).unwrap_or_default();
    // 列为空时回退读 manifest 内字段（迁移前装的包 manifest 里已有
    // applies_to/signature_status 的也认，不丢声明）。
    let applies_to = if applies_to_json.trim().is_empty() {
        applies_to_of(&manifest)
    } else {
        serde_json::from_str::<Value>(&applies_to_json)
            .ok()
            .and_then(|v| normalize_applies_to(&json!({"applies_to": v})).ok().flatten())
            .or_else(|| applies_to_of(&manifest))
    };
    let signature_status = if signature_status.trim().is_empty() {
        s(&manifest, "signature_status")
    } else {
        signature_status
    };
    let signature_status = if matches!(
        signature_status.as_str(),
        "verified" | "unsigned" | "mismatch"
    ) {
        signature_status
    } else {
        "unsigned".to_string()
    };
    let signature_author = if signature_author.trim().is_empty() {
        s(&manifest, "signature_author")
    } else {
        signature_author
    };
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
        applies_to,
        signature_status,
        signature_author,
    })
}

/// plugins 表读取列（0.2.0 新列 COALESCE 兜底，极旧库缺列时由迁移补齐）。
const PLUGIN_COLUMNS: &str = "id,manifest_json,enabled_instructions_json,installed_at,updated_at,    COALESCE(applies_to_json,''),COALESCE(signature_status,'unsigned'),    COALESCE(signature_author,'')";

/// 全部已装插件；坏行跳过并计数（不拖死整表）。
pub fn list_plugins(conn: &Connection) -> (Vec<InstalledPlugin>, usize) {
    let mut stmt = match conn.prepare(&format!(
        "SELECT {PLUGIN_COLUMNS} FROM plugins ORDER BY installed_at ASC, id ASC"
    )) {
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
            r.get::<_, String>(5)?,
            r.get::<_, String>(6)?,
            r.get::<_, String>(7)?,
        ))
    }) {
        Ok(m) => m,
        Err(_) => return (Vec::new(), 1),
    };
    let mut out = Vec::new();
    let mut skipped = 0usize;
    for row in mapped {
        match row {
            Ok((id, manifest, enabled, installed, updated, applies, sig_status, sig_author)) => {
                match row_to_plugin(
                    id, manifest, enabled, installed, updated, applies, sig_status, sig_author,
                ) {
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
        &format!("SELECT {PLUGIN_COLUMNS} FROM plugins WHERE id=?1"),
        [id],
        |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, String>(2)?,
                r.get::<_, String>(3)?,
                r.get::<_, String>(4)?,
                r.get::<_, String>(5)?,
                r.get::<_, String>(6)?,
                r.get::<_, String>(7)?,
            ))
        },
    )
    .ok()
    .and_then(|(id, m, e, i, u, a, ss, sa)| row_to_plugin(id, m, e, i, u, a, ss, sa))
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
    // 0.2.0：适用范围与验章结果随包落列（manifest 为规范化包，
    // signature_status 已由 validate 重算；内部重装存量包时原样保留）。
    let applies_to_json = applies_to_of(manifest)
        .map(|a| a.to_string())
        .unwrap_or_default();
    let signature_status = {
        let st = s(manifest, "signature_status");
        if matches!(st.as_str(), "verified" | "unsigned" | "mismatch") {
            st
        } else if manifest.get("signature").map(|v| !v.is_null()).unwrap_or(false) {
            verify_signature(manifest, &[]).status
        } else {
            "unsigned".to_string()
        }
    };
    let signature_author = {
        let a = s(manifest, "signature_author");
        if a.is_empty() {
            manifest
                .get("signature")
                .map(|sig| truncate_chars(&s(sig, "author"), 80))
                .unwrap_or_default()
        } else {
            a
        }
    };
    conn.execute(
        "INSERT INTO plugins(id,name,version,author,description,manifest_json,enabled_instructions_json,installed_at,updated_at,applies_to_json,signature_status,signature_author) \
         VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?8,?9,?10,?11) \
         ON CONFLICT(id) DO UPDATE SET name=?2,version=?3,author=?4,description=?5,\
         manifest_json=?6,enabled_instructions_json=?7,updated_at=?8,\
         applies_to_json=?9,signature_status=?10,signature_author=?11",
        params![
            id,
            s(manifest, "name"),
            s(manifest, "version"),
            s(manifest, "author"),
            s(manifest, "description"),
            manifest.to_string(),
            serde_json::to_string(&valid).unwrap_or_else(|_| "[]".to_string()),
            now,
            applies_to_json,
            signature_status,
            signature_author,
        ],
    )
    .map_err(|e| e.to_string())?;
    Ok(())
}

/// 手动导入安装：同 id 升级覆盖时保留用户已编辑的词包内容，
/// 不被新版包的默认词包冲掉（备份恢复走 install_plugin 以备份为准）。
/// 旧版词包文本（settings.prompt_pack 残留）迁移口径（0.1.17）：
/// 仅当装包前本机没有同类 L2 词包时才迁移，且不自动勾选启用；
/// 新包自带内容绝不覆盖——新包词包为空时填入，非空时把旧文本
/// 追加为一条独立的未启用词包（用户在词包列表里看得见、可勾选），
/// 已有同类词包时不动，旧文本留在 settings 里不丢。
pub fn install_plugin_preserving_edits(
    conn: &Connection,
    manifest: &Value,
    enabled_instructions: &[String],
) -> Result<(), String> {
    // 装包前先记下本机是否已有同类 L2 词包（装完再查永远为真，
    // 旧实现因此把旧文本覆盖进新包并擅自勾选启用）。
    let had_l2_pack_before = theater_level_pack_target(conn).is_some();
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
    // 旧词包文本迁入：装包前无同类词包才迁，不覆盖新包内容、
    // 不自动勾选启用；迁走才删 settings 残留。
    let legacy: String = conn
        .query_row(
            "SELECT value FROM settings WHERE key='prompt_pack'",
            [],
            |r| r.get(0),
        )
        .unwrap_or_default();
    if !had_l2_pack_before
        && !legacy.trim().is_empty()
        && manifest_has_theater_level(&manifest)
    {
        if let Some((plugin_id, _, current)) = theater_level_pack_target(conn) {
            if current.trim().is_empty() {
                write_theater_level_prompt_pack(conn, legacy.trim(), false)?;
                let _ = conn.execute("DELETE FROM settings WHERE key='prompt_pack'", []);
            } else if current.trim() == legacy.trim() {
                let _ = conn.execute("DELETE FROM settings WHERE key='prompt_pack'", []);
            } else if let Some(mut plugin) = get_plugin(conn, &plugin_id) {
                // 新包自带内容：旧文本追加为独立未启用词包，不覆盖、不启用。
                let packs = plugin.manifest["contents"]["prompt_packs"]
                    .as_array_mut();
                if let Some(packs) = packs {
                    if !packs.iter().any(|p| {
                        p["content"].as_str().map(|c| c.trim()) == Some(legacy.trim())
                    }) {
                        let mut legacy_id = "legacy-prompt-pack".to_string();
                        let mut n = 2;
                        while packs.iter().any(|p| p["id"].as_str() == Some(&legacy_id)) {
                            legacy_id = format!("legacy-prompt-pack-{n}");
                            n += 1;
                        }
                        packs.push(json!({
                            "id": legacy_id,
                            "name": "旧词包（迁移）",
                            "kind": "instruction",
                            "level": "L2",
                            "content": legacy.trim(),
                        }));
                        conn.execute(
                            "UPDATE plugins SET manifest_json=?1, updated_at=?2 WHERE id=?3",
                            params![plugin.manifest.to_string(), now_iso(), plugin_id],
                        )
                        .map_err(|e| e.to_string())?;
                    }
                    let _ = conn.execute(
                        "DELETE FROM settings WHERE key='prompt_pack'", []);
                }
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
    let _ = conn.execute("DELETE FROM random_event_triggers WHERE plugin_id=?1", [id]);
    let n = conn
        .execute("DELETE FROM plugins WHERE id=?1", [id])
        .map_err(|e| e.to_string())?;
    Ok(n > 0)
}

/// 该角色是否在包的适用范围内（0.2.0）：无声明/all/selected 时
/// 任何 TA 都在范围内（selected 靠显式行挑人）；character_packages
/// 只认 character_extensions.package_id 在声明名单内的 TA。
pub fn plugin_in_scope(
    conn: &Connection,
    plugin: &InstalledPlugin,
    character_id: i64,
) -> bool {
    let Some(applies) = &plugin.applies_to else {
        return true;
    };
    match applies["mode"].as_str() {
        Some("character_packages") => {
            let package_id: String = conn
                .query_row(
                    "SELECT COALESCE(package_id,'') FROM character_extensions \
                     WHERE character_id=?1",
                    [character_id],
                    |r| r.get(0),
                )
                .unwrap_or_default();
            !package_id.is_empty()
                && applies["package_ids"]
                    .as_array()
                    .map(|ids| ids.iter().any(|id| id.as_str() == Some(&package_id)))
                    .unwrap_or(false)
        }
        _ => true,
    }
}

fn enabled_row(conn: &Connection, plugin_id: &str, character_id: i64) -> Option<bool> {
    conn.query_row(
        "SELECT enabled FROM plugin_character_enabled WHERE plugin_id=?1 AND character_id=?2",
        params![plugin_id, character_id],
        |r| r.get::<_, i64>(0),
    )
    .ok()
    .map(|v| v != 0)
}

/// 按角色启用状态（0.2.0 按 applies_to 声明判定）：
/// - 无声明（存量包）/ mode=all：现状，缺行=启用，关掉才落行；
///   新建 TA 自动跟上（mode=all 的本意）。
/// - mode=selected：只认显式 enabled=1 行，缺行=关；
///   新建 TA 不自动纳入。
/// - mode=character_packages：角色包匹配且无 enabled=0 行才启用；
///   范围外永远不启用。
pub fn plugin_enabled_for(conn: &Connection, plugin_id: &str, character_id: i64) -> bool {
    let Some(plugin) = get_plugin(conn, plugin_id) else {
        return false;
    };
    plugin_enabled_for_plugin(conn, &plugin, character_id)
}

pub fn plugin_enabled_for_plugin(
    conn: &Connection,
    plugin: &InstalledPlugin,
    character_id: i64,
) -> bool {
    let row = enabled_row(conn, &plugin.id, character_id);
    match plugin
        .applies_to
        .as_ref()
        .and_then(|a| a["mode"].as_str())
    {
        Some("selected") => row == Some(true),
        Some("character_packages") => {
            plugin_in_scope(conn, plugin, character_id) && row != Some(false)
        }
        _ => row != Some(false),
    }
}

/// 写按角色启用行。范围外角色启用直接拒绝（定版：后端拒绝，
/// 界面不列）；关掉（enabled=false）永远允许落行，备份恢复的
/// 显式 0 行不因此失败。
pub fn set_plugin_enabled_for(
    conn: &Connection,
    plugin_id: &str,
    character_id: i64,
    enabled: bool,
) -> Result<(), String> {
    if enabled {
        if let Some(plugin) = get_plugin(conn, plugin_id) {
            if !plugin_in_scope(conn, &plugin, character_id) {
                return Err(format!(
                    "这个扩展包声明只给指定角色包入住的 TA 用，这位 TA 不在适用范围内，不能启用。"
                ));
            }
        }
    }
    conn.execute(
        "INSERT INTO plugin_character_enabled(plugin_id,character_id,enabled) VALUES(?1,?2,?3) \
         ON CONFLICT(plugin_id,character_id) DO UPDATE SET enabled=?3",
        params![plugin_id, character_id, enabled as i64],
    )
    .map_err(|e| e.to_string())?;
    Ok(())
}

/// 安装时按导入确认落显式行（0.2.0）：为全部现有角色写行，
/// 选中的 1、未选的 0。选中范围外/不存在的角色整单拒绝。
pub fn apply_install_character_selection(
    conn: &Connection,
    plugin_id: &str,
    enabled_character_ids: &[i64],
) -> Result<(), String> {
    let plugin = get_plugin(conn, plugin_id)
        .ok_or_else(|| "插件安装后读不出来。".to_string())?;
    let mut stmt = conn
        .prepare("SELECT CAST(id AS INTEGER) FROM characters ORDER BY CAST(id AS INTEGER) ASC")
        .map_err(|e| e.to_string())?;
    let character_ids: Vec<i64> = stmt
        .query_map([], |r| r.get::<_, i64>(0))
        .map_err(|e| e.to_string())?
        .filter_map(|r| r.ok())
        .collect();
    drop(stmt);
    for cid in enabled_character_ids {
        if !character_ids.contains(cid) {
            return Err(format!("选中的角色 id={cid} 不存在，安装已取消。"));
        }
        if !plugin_in_scope(conn, &plugin, *cid) {
            return Err(
                "选中的 TA 里有不在这个扩展包适用范围内的（包声明只给指定角色包入住的 TA），安装已取消。"
                    .to_string(),
            );
        }
    }
    for cid in &character_ids {
        let on = enabled_character_ids.contains(cid);
        conn.execute(
            "INSERT INTO plugin_character_enabled(plugin_id,character_id,enabled) VALUES(?1,?2,?3) \
             ON CONFLICT(plugin_id,character_id) DO UPDATE SET enabled=?3",
            params![plugin_id, cid, on as i64],
        )
        .map_err(|e| e.to_string())?;
    }
    Ok(())
}

/// 预览预选（0.2.0）：all/无声明=全部现有角色（明示可取消，
/// 不无声全开）；selected=空，待用户挑；character_packages=
/// 角色包匹配的现有角色。
pub fn preselected_character_ids(
    conn: &Connection,
    manifest: &Value,
) -> Vec<i64> {
    let mode = applies_to_mode(manifest);
    if mode == "selected" {
        return Vec::new();
    }
    let mut stmt = match conn
        .prepare("SELECT CAST(id AS INTEGER) FROM characters ORDER BY CAST(id AS INTEGER) ASC")
    {
        Ok(s) => s,
        Err(_) => return Vec::new(),
    };
    let ids: Vec<i64> = match stmt.query_map([], |r| r.get::<_, i64>(0)) {
        Ok(rows) => rows.filter_map(|r| r.ok()).collect(),
        Err(_) => Vec::new(),
    };
    drop(stmt);
    if mode != "character_packages" {
        return ids;
    }
    let package_ids: Vec<String> = applies_to_of(manifest)
        .and_then(|a| a["package_ids"].as_array().cloned())
        .unwrap_or_default()
        .iter()
        .filter_map(|v| v.as_str().map(|s| s.to_string()))
        .collect();
    ids.into_iter()
        .filter(|cid| {
            let package_id: String = conn
                .query_row(
                    "SELECT COALESCE(package_id,'') FROM character_extensions \
                     WHERE character_id=?1",
                    [cid],
                    |r| r.get(0),
                )
                .unwrap_or_default();
            package_ids.iter().any(|p| p == &package_id)
        })
        .collect()
}

/// 某角色可见的已装插件（按角色启用过滤）。
pub fn plugins_for_character(conn: &Connection, character_id: i64) -> Vec<InstalledPlugin> {
    list_plugins(conn)
        .0
        .into_iter()
        .filter(|p| plugin_enabled_for_plugin(conn, p, character_id))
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

// ---------- 生活扩展第二批生效查询 ----------
// 全部按角色启用过滤（plugins_for_character 口径：缺行=启用）。
// 成长路线/称呼语气/记忆性格多包多条时取第一条生效（与作息
// 「取第一套命中」同口径），想换效果把想要的放前面或拆包、
// 或对该角色关掉排在前面的包。

/// 一条临近/当天的节日提醒（供日常注入）。
#[derive(Debug, Clone, PartialEq)]
pub struct FestivalNotice {
    pub plugin_id: String,
    pub festival_id: String,
    pub name: String,
    /// 每年固定日期 MM-DD。
    pub date: String,
    /// 还有几天（0=今天）。
    pub days_until: i64,
    /// 仪式/氛围文本。
    pub text: String,
}

/// 某角色临近的节日：今天起 advance_days 天内（含今天）的全部节日，
/// 按还有几天升序（同天数按包安装顺序）。month/day 不合法返回空。
/// 跨年按每年循环算（如 12 月 30 日看 01-01 还有 2 天）；
/// 02-29 的节日只在闰年当天命中，提前提醒照常。
pub fn festivals_for_character(
    conn: &Connection,
    character_id: i64,
    month: u32,
    day: u32,
) -> Vec<FestivalNotice> {
    if parse_month_day(&format!("{month:02}-{day:02}")).is_none() {
        return Vec::new();
    }
    let today = month_day_ordinal(month, day);
    let mut out = Vec::new();
    for p in plugins_for_character(conn, character_id) {
        for item in contents_arr(&p.manifest, "festivals") {
            let Some((m, d)) = parse_month_day(&s(item, "date")) else {
                continue;
            };
            let text = s(item, "text");
            if text.is_empty() {
                continue;
            }
            let days_until = (month_day_ordinal(m, d) - today).rem_euclid(366);
            let advance = item
                .get("advance_days")
                .and_then(|v| v.as_i64())
                .unwrap_or(3)
                .clamp(0, 30);
            if days_until <= advance {
                out.push(FestivalNotice {
                    plugin_id: p.id.clone(),
                    festival_id: s(item, "id"),
                    name: s(item, "name"),
                    date: s(item, "date"),
                    days_until,
                    text,
                });
            }
        }
    }
    out.sort_by_key(|f| f.days_until);
    out
}

/// 成长路线的一个阶段。
#[derive(Debug, Clone, PartialEq)]
pub struct GrowthStage {
    pub name: String,
    /// 解锁条件描述（给人看的，可空）。
    pub condition: String,
    /// 解锁所需关系阶段 0-4。
    pub min_stage: i64,
    /// 解锁所需亲近值 0-1。
    pub min_closeness: f64,
    /// 本阶段称呼（可空=不改称呼）。
    pub address_term: String,
    /// 称呼/互动变化文本。
    pub change: String,
}

/// 某角色在成长路线上的当前位置。
#[derive(Debug, Clone, PartialEq)]
pub struct GrowthRouteState {
    pub plugin_id: String,
    pub route_id: String,
    pub route_name: String,
    /// 已解锁的最高阶段；一个都没解锁为 None。
    pub current: Option<GrowthStage>,
    /// 下一个待解锁阶段；全部解锁为 None。
    pub next: Option<GrowthStage>,
    pub unlocked_count: usize,
    pub total_stages: usize,
}

/// 某角色的成长路线状态：取第一条启用的路线，按当前关系阶段
/// stage（0-4）与亲近值 closeness（0-1）算已解锁到哪一阶。
/// 没装/没启用返回 None。
pub fn growth_route_for_character(
    conn: &Connection,
    character_id: i64,
    stage: i64,
    closeness: f64,
) -> Option<GrowthRouteState> {
    let stage = stage.clamp(0, 4);
    let closeness = if closeness.is_finite() {
        closeness.clamp(0.0, 1.0)
    } else {
        0.0
    };
    for p in plugins_for_character(conn, character_id) {
        for item in contents_arr(&p.manifest, "growth_routes") {
            let stages: Vec<GrowthStage> = item
                .get("stages")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .map(|st| GrowthStage {
                            name: s(st, "name"),
                            condition: s(st, "condition"),
                            min_stage: st
                                .get("min_stage")
                                .and_then(|v| v.as_i64())
                                .unwrap_or(0)
                                .clamp(0, 4),
                            min_closeness: st
                                .get("min_closeness")
                                .and_then(|v| v.as_f64())
                                .unwrap_or(0.0)
                                .clamp(0.0, 1.0),
                            address_term: s(st, "address_term"),
                            change: s(st, "change"),
                        })
                        .filter(|st| !st.name.is_empty() && !st.change.is_empty())
                        .collect()
                })
                .unwrap_or_default();
            if stages.is_empty() {
                continue;
            }
            // 校验已保证门槛从低到高，解锁必然是连续的一段前缀。
            let unlocked = stages
                .iter()
                .take_while(|st| st.min_stage <= stage && st.min_closeness <= closeness)
                .count();
            return Some(GrowthRouteState {
                plugin_id: p.id.clone(),
                route_id: s(item, "id"),
                route_name: s(item, "name"),
                current: unlocked.checked_sub(1).map(|i| stages[i].clone()),
                next: stages.get(unlocked).cloned(),
                unlocked_count: unlocked,
                total_stages: stages.len(),
            });
        }
    }
    None
}

/// 某角色当前生效的称呼语气。
#[derive(Debug, Clone, PartialEq)]
pub struct TonePackState {
    pub plugin_id: String,
    pub pack_id: String,
    pub name: String,
    /// 当前关系阶段的称呼（该阶为空时沿用更早阶段的；都没有为空串）。
    pub address_term: String,
    /// 语气说明文本。
    pub tone: String,
    /// 完整称呼表（阶段 0-4，空位为空串）。
    pub address_terms: Vec<String>,
}

/// 某角色的称呼语气：取第一条启用的语气包，按关系阶段 stage
/// （0-4）取称呼。没装/没启用返回 None。
pub fn tone_pack_for_character(
    conn: &Connection,
    character_id: i64,
    stage: i64,
) -> Option<TonePackState> {
    let stage = stage.clamp(0, 4) as usize;
    for p in plugins_for_character(conn, character_id) {
        for item in contents_arr(&p.manifest, "tone_packs") {
            let mut terms: Vec<String> = item
                .get("address_terms")
                .and_then(|v| v.as_array())
                .map(|arr| {
                    arr.iter()
                        .take(5)
                        .map(|t| t.as_str().unwrap_or_default().trim().to_string())
                        .collect()
                })
                .unwrap_or_default();
            terms.resize(5, String::new());
            let tone = s(item, "tone");
            if tone.is_empty() && terms.iter().all(|t| t.is_empty()) {
                continue;
            }
            let address_term = (0..=stage)
                .rev()
                .find_map(|i| terms.get(i).filter(|t| !t.is_empty()).cloned())
                .unwrap_or_default();
            return Some(TonePackState {
                plugin_id: p.id.clone(),
                pack_id: s(item, "id"),
                name: s(item, "name"),
                address_term,
                tone,
                address_terms: terms,
            });
        }
    }
    None
}

/// 某角色当前生效的记忆性格参数（倍率，1=默认，范围 0-3）。
#[derive(Debug, Clone, PartialEq)]
pub struct MemoryTraits {
    pub plugin_id: String,
    pub trait_id: String,
    pub name: String,
    pub description: String,
    /// 重要性权重：重要事记得多牢。
    pub importance_weight: f64,
    /// 衰减速度：越大忘得越快。
    pub decay_rate: f64,
    /// 甜蜜（正面）记忆权重。
    pub positive_weight: f64,
    /// 负面记忆权重（记仇程度）。
    pub negative_weight: f64,
}

/// 某角色的记忆性格参数：取第一条启用的。没装/没启用返回 None
/// （调用方走默认参数，即各权重均为 1）。
pub fn memory_traits_for_character(
    conn: &Connection,
    character_id: i64,
) -> Option<MemoryTraits> {
    for p in plugins_for_character(conn, character_id) {
        for item in contents_arr(&p.manifest, "memory_traits") {
            let name = s(item, "name");
            if name.is_empty() {
                continue;
            }
            let weight = |key: &str| {
                item.get(key)
                    .and_then(|v| v.as_f64())
                    .filter(|n| n.is_finite())
                    .unwrap_or(1.0)
                    .clamp(0.0, 3.0)
            };
            return Some(MemoryTraits {
                plugin_id: p.id.clone(),
                trait_id: s(item, "id"),
                name,
                description: s(item, "description"),
                importance_weight: weight("importance_weight"),
                decay_rate: weight("decay_rate"),
                positive_weight: weight("positive_weight"),
                negative_weight: weight("negative_weight"),
            });
        }
    }
    None
}


// ---------- 0.1.15 主题包 / 随机事件包生效查询 ----------
// 同样按角色启用过滤（plugins_for_character 口径：缺行=启用）。

/// 一套主题（功能扩展）：纯外观数据，前端经插件列表读 themes 明细
/// 即可渲染，不需要新路由；本查询供后端/测试按角色取。
#[derive(Debug, Clone, PartialEq)]
pub struct PluginTheme {
    pub plugin_id: String,
    pub theme_id: String,
    pub name: String,
    pub description: String,
    /// 配色对象（键见 THEME_COLOR_KEYS，值规范化 hex）。
    pub colors: Value,
    /// 字体名（空=默认字体；包不带字体文件，按名匹配）。
    pub font: String,
    /// 圆角 dp（0-48）。
    pub corner_radius: i64,
    /// 气泡样式：rounded/square/tail/minimal。
    pub bubble_style: String,
    /// 背景：{"type":"color","value":"#hex"} 或
    /// {"type":"image","path":"assets/bg.png"}（zip 附件图）。
    pub background: Value,
    /// 背景图附件相对路径（纯色背景为空串），与 background.path 同值。
    pub background_image: String,
    /// 节日自动换：{"dates":["MM-DD"],"advance_days":n}。
    pub auto_switch: Value,
}

fn theme_of(plugin_id: &str, item: &Value) -> Option<PluginTheme> {
    let name = s(item, "name");
    if name.is_empty() {
        return None;
    }
    Some(PluginTheme {
        plugin_id: plugin_id.to_string(),
        theme_id: s(item, "id"),
        name,
        description: s(item, "description"),
        colors: item.get("colors").cloned().unwrap_or_else(|| json!({})),
        font: s(item, "font"),
        corner_radius: item.get("corner_radius").and_then(|v| v.as_i64())
            .unwrap_or(16).clamp(0, 48),
        bubble_style: {
            let style = s(item, "bubble_style");
            if BUBBLE_STYLES.contains(&style.as_str()) { style } else { "rounded".into() }
        },
        background: item.get("background").cloned()
            .unwrap_or_else(|| json!({"type": "color", "value": ""})),
        background_image: {
            let direct = s(item, "background_image");
            if !direct.trim().is_empty() {
                direct.trim().to_string()
            } else if item["background"]["type"] == "image" {
                s(&item["background"], "path")
            } else {
                String::new()
            }
        },
        auto_switch: item.get("auto_switch").cloned()
            .unwrap_or_else(|| json!({"dates": [], "advance_days": 0})),
    })
}

/// 某角色启用的全部主题（按包安装顺序、包内顺序）。
pub fn themes_for_character(conn: &Connection, character_id: i64) -> Vec<PluginTheme> {
    let mut out = Vec::new();
    for p in plugins_for_character(conn, character_id) {
        for item in contents_arr(&p.manifest, "themes") {
            if let Some(theme) = theme_of(&p.id, item) {
                out.push(theme);
            }
        }
    }
    out
}

/// 某角色当前应生效的主题：节日自动换命中（今天在某主题 auto_switch
/// 日期当天或提前 advance_days 天内）优先取命中的第一套；
/// 没命中取启用的第一套；一套都没有返回 None（前端用默认外观）。
/// 用户手动选的主题由前端保存并优先于本结果，本函数只管自动口径。
// 前端经插件列表读 themes 明细自行选主题；本查询是后端自动口径，
// 供后续接口/测试用，暂无生产调用方。
#[allow(dead_code)]
pub fn active_theme_for_character(
    conn: &Connection,
    character_id: i64,
    month: u32,
    day: u32,
) -> Option<PluginTheme> {
    let themes = themes_for_character(conn, character_id);
    if parse_month_day(&format!("{month:02}-{day:02}")).is_some() {
        let today = month_day_ordinal(month, day);
        for theme in &themes {
            let advance = theme.auto_switch.get("advance_days")
                .and_then(|v| v.as_i64()).unwrap_or(0).clamp(0, 30);
            let hit = theme.auto_switch.get("dates")
                .and_then(|v| v.as_array())
                .map(|dates| dates.iter().any(|d| {
                    d.as_str().and_then(parse_month_day)
                        .map(|(m, dd)| (month_day_ordinal(m, dd) - today).rem_euclid(366) <= advance)
                        .unwrap_or(false)
                }))
                .unwrap_or(false);
            if hit {
                return Some(theme.clone());
            }
        }
    }
    themes.into_iter().next()
}

/// 一条随机事件（剧情扩展）。
#[derive(Debug, Clone, PartialEq)]
pub struct PluginRandomEvent {
    pub plugin_id: String,
    pub event_id: String,
    pub name: String,
    pub text: String,
    /// 每轮触发概率 0-1。
    pub probability: f64,
    /// chat（日常）/ theater（剧场）/ both。
    pub scope: String,
    /// 冷却天数：触发后这么多天内同一角色不再触发同一事件。
    pub cooldown_days: i64,
    pub level: Level,
}

/// 某角色启用的全部随机事件（按包安装顺序、包内顺序）。
pub fn random_events_for_character(
    conn: &Connection,
    character_id: i64,
) -> Vec<PluginRandomEvent> {
    let mut out = Vec::new();
    for p in plugins_for_character(conn, character_id) {
        for item in contents_arr(&p.manifest, "random_events") {
            let text = s(item, "text");
            if text.is_empty() {
                continue;
            }
            out.push(PluginRandomEvent {
                plugin_id: p.id.clone(),
                event_id: s(item, "id"),
                name: s(item, "name"),
                text,
                probability: item.get("probability").and_then(|v| v.as_f64())
                    .filter(|n| n.is_finite()).unwrap_or(0.1).clamp(0.0, 1.0),
                scope: {
                    let scope = s(item, "scope");
                    if matches!(scope.as_str(), "chat" | "theater" | "both") {
                        scope
                    } else { "both".into() }
                },
                cooldown_days: item.get("cooldown_days").and_then(|v| v.as_i64())
                    .unwrap_or(7).clamp(0, 365),
                level: Level::parse(&s(item, "level")).unwrap_or(Level::L0),
            });
        }
    }
    out
}

fn parse_iso_date(raw: &str) -> Option<i64> {
    let (year, rest) = raw.trim().split_once('-')?;
    let year: i64 = year.parse().ok()?;
    let (month, day) = parse_month_day(rest)?;
    Some(crate::domain::days_from_civil(year, month, day))
}

/// 掷一次随机事件：按 scope 过滤、逐条用种子哈希掷概率（同一
/// seed+日期结果稳定可复现，概率 1 必中、0 必不中），冷却内跳过，
/// 第一件命中的记录触发日期/次数后返回；都没命中返回 None。
/// 一轮最多触发一件，防提示词被事件淹没。today 为本地日期
/// YYYY-MM-DD；日期不合法直接 None 不触发。
#[allow(dead_code)] // 无 level 过滤版，供测试/后续调用；生产走 _level 版。
pub fn roll_random_event(
    conn: &Connection,
    character_id: i64,
    scope: &str,
    today: &str,
    seed: &str,
) -> Option<PluginRandomEvent> {
    roll_random_event_level(conn, character_id, scope, today, seed, &|_| true)
}

/// 同 roll_random_event，另按 level 过滤（日常/剧场防串账）；
/// level 不允许的事件不掷、不记冷却。
pub fn roll_random_event_level(
    conn: &Connection,
    character_id: i64,
    scope: &str,
    today: &str,
    seed: &str,
    allowed: &dyn Fn(Level) -> bool,
) -> Option<PluginRandomEvent> {
    let today_days = parse_iso_date(today)?;
    // 冷却表只加法建（旧库 init_db 已建，这里兜底防极旧库直开）。
    let _ = conn.execute_batch(
        "CREATE TABLE IF NOT EXISTS random_event_triggers(\
         character_id INTEGER NOT NULL,plugin_id TEXT NOT NULL,\
         event_id TEXT NOT NULL,last_triggered_date TEXT NOT NULL DEFAULT '',\
         trigger_count INTEGER NOT NULL DEFAULT 0,\
         PRIMARY KEY(character_id,plugin_id,event_id));",
    );
    for event in random_events_for_character(conn, character_id) {
        if event.scope != "both" && event.scope != scope {
            continue;
        }
        if !allowed(event.level) || event.probability <= 0.0 {
            continue;
        }
        let last: Option<String> = conn.query_row(
            "SELECT last_triggered_date FROM random_event_triggers \
             WHERE character_id=?1 AND plugin_id=?2 AND event_id=?3",
            params![character_id, event.plugin_id, event.event_id],
            |r| r.get(0),
        ).ok();
        if let Some(last_days) = last.as_deref().and_then(parse_iso_date) {
            if today_days - last_days < event.cooldown_days {
                continue;
            }
        }
        let mut hash: u64 = 1469598103934665603;
        for b in format!("{}:{}:{scope}:{today}:{seed}",
                         event.plugin_id, event.event_id).bytes() {
            hash ^= b as u64;
            hash = hash.wrapping_mul(1099511628211);
        }
        let roll = (hash % 10_000) as f64 / 10_000.0;
        if roll >= event.probability {
            continue;
        }
        let _ = conn.execute(
            "INSERT INTO random_event_triggers(character_id,plugin_id,event_id,\
             last_triggered_date,trigger_count) VALUES(?1,?2,?3,?4,1) \
             ON CONFLICT(character_id,plugin_id,event_id) DO UPDATE SET \
             last_triggered_date=?4,trigger_count=trigger_count+1",
            params![character_id, event.plugin_id, event.event_id, today.trim()],
        );
        return Some(event);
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

/// 选场景页/开演用的扩展包场景全 id：plugin:{plugin_id}:{scene_id}。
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
            // 0.2.0：验章结果随备份走（恢复时不因规范化包重算而降级）。
            "signature_status": p.signature_status,
            "signature_author": p.signature_author,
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

/// 已存附件清单（相对路径原样 + mime + 大小，不带字节）：
/// /plugins 下发给前端，前端按相对路径经
/// GET /plugins/:id/attachment?path=<相对路径> 取图（主题背景图等）。
pub fn attachment_paths(conn: &Connection, plugin_id: &str) -> Vec<Value> {
    let mut out = Vec::new();
    if let Ok(mut stmt) = conn.prepare(
        "SELECT path,mime,size FROM plugin_attachments WHERE plugin_id=?1 ORDER BY path ASC",
    ) {
        if let Ok(rows) = stmt.query_map([plugin_id], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?, r.get::<_, i64>(2)?))
        }) {
            for row in rows.flatten() {
                out.push(json!({"path": row.0, "mime": row.1, "size": row.2}));
            }
        }
    }
    out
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
/// 先演哪一章。普通场景（chapter=0）与第一章永不因连载锁定。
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

/// 记录一个场景完成（结算）：进度、关键选择、结局、旗标一并落库；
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

/// 某角色在某插件已记录的全部选择旗标 (id,label)，注入后续场景。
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

/// 选场景页进度总览：按插件分组的已完成章节/关键选择/结局/旗标。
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
    // 汇总旗标与结局，选场景页直接展示收集进度。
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
             installed_at TEXT NOT NULL DEFAULT '',updated_at TEXT NOT NULL DEFAULT '',\
             applies_to_json TEXT NOT NULL DEFAULT '',\
             signature_status TEXT NOT NULL DEFAULT 'unsigned',\
             signature_author TEXT NOT NULL DEFAULT '');\
             CREATE TABLE characters(id INTEGER PRIMARY KEY,name TEXT NOT NULL DEFAULT '');\
             CREATE TABLE character_extensions(character_id INTEGER PRIMARY KEY,\
             package_id TEXT NOT NULL DEFAULT '',source_sha256 TEXT NOT NULL DEFAULT '',\
             manifest_json TEXT NOT NULL DEFAULT '',created_at TEXT NOT NULL DEFAULT '',\
             signature_status TEXT NOT NULL DEFAULT 'unsigned',\
             signature_author TEXT NOT NULL DEFAULT '');\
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
        // 未完成第一章锁第二章；完成後解锁；普通场景不锁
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

    fn life_batch2_package() -> Value {
        json!({
            "format": "tazai-plugin", "format_version": 1,
            "id": "com.example.life.batch2", "name": "生活扩展第二批示例",
            "version": "1.0.0", "author": "作者", "description": "说明",
            "contents": {
                "festivals": [
                    {"id": "new-year", "name": "元旦", "date": "01-01",
                     "advance_days": 3, "text": "新年第一天，互道新年好。"},
                    {"id": "year-end", "name": "跨年夜", "date": "12-31",
                     "text": "一起数倒计时。"},
                    {"id": "far", "name": "植树节", "date": "03-12",
                     "advance_days": 0, "text": "给绿植浇水。"}
                ],
                "growth_routes": [{
                    "id": "slowly", "name": "慢慢熟悉",
                    "stages": [
                        {"name": "初识", "condition": "刚认识", "min_stage": 0,
                         "min_closeness": 0.0, "address_term": "你",
                         "change": "客气有分寸。"},
                        {"name": "亲近", "min_stage": 2, "min_closeness": 0.45,
                         "address_term": "你呀", "change": "称呼变亲昵。"},
                        {"name": "专属", "min_stage": 4, "min_closeness": 0.9,
                         "change": "只属于彼此的默契。"}
                    ]
                }],
                "tone_packs": [{
                    "id": "gentle", "name": "温和日常",
                    "address_terms": ["你", "", "你呀"],
                    "tone": "说话温和，多用短句。"
                }],
                "memory_traits": [{
                    "id": "sweet", "name": "只记甜蜜",
                    "description": "开心的事记得牢。",
                    "positive_weight": 2.0, "negative_weight": 0.3
                }]
            }
        })
    }

    #[test]
    fn life_batch2_validate_and_counts() {
        let (manifest, warnings) = validate_package(&life_batch2_package()).unwrap();
        assert!(warnings.is_empty());
        let counts = content_counts(&manifest);
        assert_eq!(counts["festivals"], 3);
        assert_eq!(counts["growth_routes"], 1);
        assert_eq!(counts["tone_packs"], 1);
        assert_eq!(counts["memory_traits"], 1);
        // 默认值：advance_days 缺省 3；称呼表补齐 5 格；记忆权重缺省 1
        let c = &manifest["contents"];
        assert_eq!(c["festivals"][1]["advance_days"], 3);
        assert_eq!(c["tone_packs"][0]["address_terms"].as_array().unwrap().len(), 5);
        assert_eq!(c["memory_traits"][0]["importance_weight"], 1.0);
        assert_eq!(c["memory_traits"][0]["decay_rate"], 1.0);
        // 未知类型仍警告不拒绝（保持现有口径）
        let mut pkg = life_batch2_package();
        pkg["contents"]["future_type"] = json!([{"id": "f"}]);
        let (_, warnings) = validate_package(&pkg).unwrap();
        assert_eq!(warnings.len(), 1);
        // 只有新四类之一也算有内容（不判空包）
        let mut pkg = life_batch2_package();
        pkg["contents"] = json!({"festivals": [
            {"name": "元旦", "date": "01-01", "text": "新年好。"}]});
        assert!(validate_package(&pkg).is_ok());
    }

    #[test]
    fn life_batch2_rejects_bad_packages() {
        let bad = |mutate: &dyn Fn(&mut Value)| {
            let mut pkg = life_batch2_package();
            mutate(&mut pkg);
            assert!(validate_package(&pkg).is_err());
        };
        // 坏日期：月份越界/2 月 30 日/带年份/没补零/农历写法/缺日期
        for date in ["13-01", "02-30", "04-31", "2026-01-01", "1-1", "农历正月初一", ""] {
            bad(&|pkg| pkg["contents"]["festivals"][0]["date"] = json!(date));
        }
        // 02-29 合法（闰年）
        let mut pkg = life_batch2_package();
        pkg["contents"]["festivals"][0]["date"] = json!("02-29");
        assert!(validate_package(&pkg).is_ok());
        // advance_days 越界/非整数
        for v in [json!(31), json!(-1), json!(1.5), json!("3")] {
            bad(&|pkg| pkg["contents"]["festivals"][0]["advance_days"] = v.clone());
        }
        // 节日缺 name/text、条数超限、id 重复
        bad(&|pkg| pkg["contents"]["festivals"][0]["text"] = json!(""));
        bad(&|pkg| {
            pkg["contents"]["festivals"] = Value::Array(
                (0..101).map(|i| json!({"id": format!("f{i}"), "name": "节",
                    "date": "01-01", "text": "x"})).collect());
        });
        bad(&|pkg| pkg["contents"]["festivals"][1]["id"] = json!("new-year"));
        // 成长路线：没阶段/阶段太多/缺 change/门槛越界/门槛倒退
        bad(&|pkg| pkg["contents"]["growth_routes"][0]["stages"] = json!([]));
        bad(&|pkg| {
            pkg["contents"]["growth_routes"][0]["stages"] = Value::Array(
                (0..21).map(|i| json!({"name": format!("阶{i}"), "change": "x"})).collect());
        });
        bad(&|pkg| pkg["contents"]["growth_routes"][0]["stages"][0]["change"] = json!(""));
        bad(&|pkg| pkg["contents"]["growth_routes"][0]["stages"][0]["min_stage"] = json!(5));
        bad(&|pkg| pkg["contents"]["growth_routes"][0]["stages"][0]["min_closeness"] = json!(1.5));
        bad(&|pkg| pkg["contents"]["growth_routes"][0]["stages"][0]["min_closeness"] = json!(-0.1));
        bad(&|pkg| {
            pkg["contents"]["growth_routes"][0]["stages"][2]["min_closeness"] = json!(0.1);
        });
        // 称呼语气：缺称呼表/全空/超过 5 个/非字符串/缺 tone
        bad(&|pkg| { pkg["contents"]["tone_packs"][0].as_object_mut()
            .unwrap().remove("address_terms"); });
        bad(&|pkg| pkg["contents"]["tone_packs"][0]["address_terms"] = json!(["", ""]));
        bad(&|pkg| pkg["contents"]["tone_packs"][0]["address_terms"] =
            json!(["a", "b", "c", "d", "e", "f"]));
        bad(&|pkg| pkg["contents"]["tone_packs"][0]["address_terms"] = json!([1]));
        bad(&|pkg| pkg["contents"]["tone_packs"][0]["tone"] = json!(""));
        // 记忆性格：权重越界/非数字/缺 name
        for v in [json!(3.1), json!(-0.1), json!("2")] {
            bad(&|pkg| pkg["contents"]["memory_traits"][0]["decay_rate"] = v.clone());
        }
        bad(&|pkg| pkg["contents"]["memory_traits"][0]["name"] = json!(""));
        // 路线/语气/记忆条数超限
        bad(&|pkg| {
            pkg["contents"]["tone_packs"] = Value::Array(
                (0..21).map(|i| json!({"id": format!("t{i}"), "name": "语气",
                    "address_terms": ["你"], "tone": "x"})).collect());
        });
    }

    #[test]
    fn life_batch2_query_and_character_filter() {
        let conn = test_conn();
        let (manifest, _) = validate_package(&life_batch2_package()).unwrap();
        install_plugin(&conn, &manifest, &[]).unwrap();
        // 节日：12-30 时跨年夜还有 1 天、元旦还有 2 天（跨年算），
        // 植树节 advance_days=0 不提前；按天数升序
        let hits = festivals_for_character(&conn, 1, 12, 30);
        assert_eq!(hits.len(), 2);
        assert_eq!(hits[0].name, "跨年夜");
        assert_eq!(hits[0].days_until, 1);
        assert_eq!(hits[1].name, "元旦");
        assert_eq!(hits[1].days_until, 2);
        // 当天命中 days_until=0；远日子无命中；坏日期输入返回空
        let hits = festivals_for_character(&conn, 1, 1, 1);
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].days_until, 0);
        assert!(festivals_for_character(&conn, 1, 6, 15).is_empty());
        assert!(festivals_for_character(&conn, 1, 13, 1).is_empty());
        // 成长路线：阶段/亲近双门槛
        let state = growth_route_for_character(&conn, 1, 0, 0.0).unwrap();
        assert_eq!(state.current.as_ref().unwrap().name, "初识");
        assert_eq!(state.next.as_ref().unwrap().name, "亲近");
        assert_eq!(state.unlocked_count, 1);
        // 阶段够但亲近不够，不解锁
        let state = growth_route_for_character(&conn, 1, 2, 0.3).unwrap();
        assert_eq!(state.current.as_ref().unwrap().name, "初识");
        let state = growth_route_for_character(&conn, 1, 4, 0.95).unwrap();
        assert_eq!(state.current.as_ref().unwrap().name, "专属");
        assert!(state.next.is_none());
        assert_eq!(state.unlocked_count, 3);
        // 称呼语气：空位沿用更早阶段
        assert_eq!(tone_pack_for_character(&conn, 1, 0).unwrap().address_term, "你");
        assert_eq!(tone_pack_for_character(&conn, 1, 1).unwrap().address_term, "你");
        assert_eq!(tone_pack_for_character(&conn, 1, 4).unwrap().address_term, "你呀");
        // 记忆性格：显式值 + 默认值
        let traits = memory_traits_for_character(&conn, 1).unwrap();
        assert_eq!(traits.name, "只记甜蜜");
        assert_eq!(traits.positive_weight, 2.0);
        assert_eq!(traits.negative_weight, 0.3);
        assert_eq!(traits.importance_weight, 1.0);
        assert_eq!(traits.decay_rate, 1.0);
        // 按角色关掉后四类全不生效，其他角色不受影响
        set_plugin_enabled_for(&conn, "com.example.life.batch2", 2, false).unwrap();
        assert!(festivals_for_character(&conn, 2, 1, 1).is_empty());
        assert!(growth_route_for_character(&conn, 2, 4, 0.95).is_none());
        assert!(tone_pack_for_character(&conn, 2, 4).is_none());
        assert!(memory_traits_for_character(&conn, 2).is_none());
        assert!(memory_traits_for_character(&conn, 1).is_some());
    }

    #[test]
    fn life_batch2_examples_validate() {
        // 四个示例包随仓库发布，必须能被现行校验通过且对应计数非零。
        for (raw, key) in [
            (include_str!("../../docs/extensions/示例-生活扩展-节日仪式.json"), "festivals"),
            (include_str!("../../docs/extensions/示例-生活扩展-成长路线.json"), "growth_routes"),
            (include_str!("../../docs/extensions/示例-生活扩展-称呼语气.json"), "tone_packs"),
            (include_str!("../../docs/extensions/示例-生活扩展-记忆性格.json"), "memory_traits"),
        ] {
            let package: Value = serde_json::from_str(raw).unwrap();
            let (manifest, warnings) = validate_package(&package).unwrap();
            assert!(warnings.is_empty(), "{key}");
            assert!(content_counts(&manifest)[key].as_u64().unwrap() > 0, "{key}");
            // 导出往返地基：规范化包可再次校验
            assert!(validate_package(&manifest).is_ok(), "{key}");
        }
    }

    #[test]
    fn rainy_letters_sample_v110_validates() {
        // 《雨季来信》v1.1.0 样本随仓库发布，必须能被现行校验通过，
        // 五章章节/目标/结束条件/旗标齐全，末幕有结局名。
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


    #[test]
    fn v0117_legacy_prompt_pack_migration_safe() {
        let l2_pkg = |id: &str, content: &str| {
            let pkg = json!({"format":"tazai-plugin","format_version":1,
                "id":id,"name":"词包","version":"1",
                "contents":{"prompt_packs":[
                    {"id":"jb","name":"指令","kind":"instruction",
                     "level":"L2","content":content}]}});
            validate_package(&pkg).unwrap().0
        };
        let setup = |legacy: &str| {
            let conn = test_conn();
            conn.execute_batch(
                "CREATE TABLE settings(key TEXT PRIMARY KEY,value TEXT NOT NULL DEFAULT '');",
            ).unwrap();
            conn.execute(
                "INSERT INTO settings(key,value) VALUES('prompt_pack',?1)",
                [legacy]).unwrap();
            conn
        };
        let legacy_left = |conn: &Connection| -> String {
            conn.query_row(
                "SELECT value FROM settings WHERE key='prompt_pack'", [],
                |r| r.get::<_, String>(0)).unwrap_or_default()
        };
        // 1) 无同类词包 + 新包内容非空：不覆盖新包、不自动启用；
        //    旧文本追加为独立未启用词包，用户看得见可勾选
        let conn = setup("旧词包文本");
        install_plugin_preserving_edits(
            &conn, &l2_pkg("com.example.new", "新包自带内容"), &[]).unwrap();
        let p = get_plugin(&conn, "com.example.new").unwrap();
        let packs = p.manifest["contents"]["prompt_packs"].as_array().unwrap();
        assert_eq!(packs[0]["content"], "新包自带内容");
        assert_eq!(packs.len(), 2);
        assert_eq!(packs[1]["id"], "legacy-prompt-pack");
        assert_eq!(packs[1]["content"], "旧词包文本");
        assert!(p.enabled_instructions.is_empty(), "不擅自启用词包");
        assert_eq!(legacy_left(&conn), "");
        // 2) 无同类词包 + 新包内容为空：填入旧文本，但仍不自动启用
        // （空 content 过不了包校验，这里直接构造 manifest 模拟
        // 备份/旧形状进来的包，迁移守卫仍要成立）
        let conn = setup("旧词包文本");
        let empty_manifest = json!({"format":"tazai-plugin","format_version":1,
            "id":"com.example.empty","name":"词包","version":"1",
            "contents":{"prompt_packs":[
                {"id":"jb","name":"指令","kind":"instruction",
                 "level":"L2","content":""}]}});
        install_plugin_preserving_edits(
            &conn, &empty_manifest, &[]).unwrap();
        let p = get_plugin(&conn, "com.example.empty").unwrap();
        assert_eq!(p.manifest["contents"]["prompt_packs"][0]["content"], "旧词包文本");
        assert!(p.enabled_instructions.is_empty(), "迁移不自动勾选启用");
        assert_eq!(legacy_left(&conn), "");
        // 3) 已有同类词包：再装新包不动旧文本、不覆盖任何包
        let conn = setup("旧词包文本");
        install_plugin(&conn, &l2_pkg("com.example.old", "已装内容"), &[]).unwrap();
        let another_manifest = json!({"format":"tazai-plugin","format_version":1,
            "id":"com.example.another","name":"词包","version":"1",
            "contents":{"prompt_packs":[
                {"id":"jb","name":"指令","kind":"instruction",
                 "level":"L2","content":""}]}});
        install_plugin_preserving_edits(
            &conn, &another_manifest, &[]).unwrap();
        let p = get_plugin(&conn, "com.example.another").unwrap();
        assert_eq!(p.manifest["contents"]["prompt_packs"][0]["content"], "");
        assert_eq!(legacy_left(&conn), "旧词包文本");
    }

    #[test]
    fn v0117_theme_background_image_and_attachment_paths() {
        // background_image 顶层相对路径输入 -> background 对象 + 同值下发
        let pkg = json!({"format":"tazai-plugin","format_version":1,
            "id":"com.example.theme0117","name":"主题","version":"1",
            "contents":{"themes":[
                {"id":"sea","name":"海盐","colors":{"primary":"#2E7FA8"},
                 "background_image":"assets/sea.png"},
                {"id":"warm","name":"暖纸","colors":{"primary":"#C96F4A"},
                 "background":{"type":"image","path":"assets/warm.jpg"}}
            ]}});
        let (manifest, _) = validate_package(&pkg).unwrap();
        let themes = &manifest["contents"]["themes"];
        assert_eq!(themes[0]["background"]["type"], "image");
        assert_eq!(themes[0]["background"]["path"], "assets/sea.png");
        assert_eq!(themes[0]["background_image"], "assets/sea.png");
        assert_eq!(themes[1]["background_image"], "assets/warm.jpg");
        // 路径穿越拒绝
        let mut bad = pkg.clone();
        bad["contents"]["themes"][0]["background_image"] = json!("../evil.png");
        assert!(validate_package(&bad).is_err());
        // 附件路径清单原样下发（不带字节）；按角色 enabled 过滤主题
        let conn = test_conn();
        install_plugin(&conn, &manifest, &[]).unwrap();
        let png: Vec<u8> = [0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A, 1].to_vec();
        let atts = validate_attachments(&json!([
            {"path":"assets/sea.png","data_base64":crate::api::base64_encode(&png)}
        ])).unwrap();
        store_attachments(&conn, "com.example.theme0117", &atts).unwrap();
        let paths = attachment_paths(&conn, "com.example.theme0117");
        assert_eq!(paths.len(), 1);
        assert_eq!(paths[0]["path"], "assets/sea.png");
        assert!(paths[0].get("data_base64").is_none());
        let themes = themes_for_character(&conn, 1);
        assert_eq!(themes[0].background_image, "assets/sea.png");
        set_plugin_enabled_for(&conn, "com.example.theme0117", 1, false).unwrap();
        assert!(themes_for_character(&conn, 1).is_empty());
        assert_eq!(themes_for_character(&conn, 2).len(), 2);
    }

    #[test]
    fn themes_validate_counts_and_query_0115() {
        let pkg = json!({
            "format":"tazai-plugin","format_version":1,"id":"com.example.theme",
            "name":"主题包","version":"1.0.0",
            "contents":{"themes":[
                {"id":"warm","name":"暖纸","description":"暖色",
                 "colors":{"primary":"#c96","background":"#FFF8EC","surface":"#ffffff",
                           "text":"#333333","bubble_self":"#F3D9B8","bubble_other":"#FFFFFF"},
                 "font":"Noto Serif SC","corner_radius":18,"bubble_style":"tail",
                 "background":{"type":"color","value":"#FFF8EC"},
                 "auto_switch":{"dates":["12-25"],"advance_days":2}},
                {"id":"sea","name":"海盐","colors":{"primary":"#2E7FA8","background":"#EEF6F9","text":"#1F333D"},
                 "background":{"type":"image","path":"assets/sea.png"}}
            ]}
        });
        let (manifest, warnings) = validate_package(&pkg).unwrap();
        assert!(warnings.is_empty(), "{warnings:?}");
        assert_eq!(content_counts(&manifest)["themes"], 2);
        // hex 规范化：#RGB 展开、统一小写
        assert_eq!(manifest["contents"]["themes"][0]["colors"]["primary"], "#cc9966");
        assert_eq!(manifest["contents"]["themes"][0]["background"]["value"], "#fff8ec");
        let conn = test_conn();
        install_plugin(&conn, &manifest, &[]).unwrap();
        let themes = themes_for_character(&conn, 1);
        assert_eq!(themes.len(), 2);
        assert_eq!(themes[0].theme_id, "warm");
        assert_eq!(themes[0].corner_radius, 18);
        assert_eq!(themes[1].background["path"], "assets/sea.png");
        // 节日自动换：12-24 在 advance 2 天内命中 warm；平时取第一套
        assert_eq!(active_theme_for_character(&conn, 1, 12, 24).unwrap().theme_id, "warm");
        assert_eq!(active_theme_for_character(&conn, 1, 6, 1).unwrap().theme_id, "warm");
        // 按角色关闭后查不到
        set_plugin_enabled_for(&conn, "com.example.theme", 1, false).unwrap();
        assert!(themes_for_character(&conn, 1).is_empty());
        assert!(active_theme_for_character(&conn, 1, 12, 25).is_none());
        assert_eq!(themes_for_character(&conn, 2).len(), 2);
        // 非法整包拒绝：坏 hex / 坏气泡样式 / 圆角越界 / 背景图穿越 / 坏节日日期 / 字体带路径
        for bad_theme in [
            json!({"name":"x","colors":{"primary":"red"}}),
            json!({"name":"x","colors":{"primary":"#12345"}}),
            json!({"name":"x","colors":{"primary":"#112233"},"bubble_style":"spiky"}),
            json!({"name":"x","colors":{"primary":"#112233"},"corner_radius":99}),
            json!({"name":"x","colors":{"primary":"#112233"},"background":{"type":"image","path":"../evil.png"}}),
            json!({"name":"x","colors":{"primary":"#112233"},"auto_switch":{"dates":["13-40"]}}),
            json!({"name":"x","colors":{"primary":"#112233"},"font":"../../etc/passwd"}),
            json!({"name":"","colors":{"primary":"#112233"}}),
            json!({"name":"x","colors":{}}),
        ] {
            let mut bad = pkg.clone();
            bad["contents"]["themes"] = json!([bad_theme]);
            assert!(validate_package(&bad).is_err(), "{bad}");
        }
    }

    #[test]
    fn random_events_validate_roll_cooldown_scope_0115() {
        let pkg = json!({
            "format":"tazai-plugin","format_version":1,"id":"com.example.random",
            "name":"随机事件包","version":"1.0.0",
            "contents":{"random_events":[
                {"id":"rain","name":"下雨","text":"窗外忽然下起雨。","probability":1.0,
                 "scope":"chat","cooldown_days":3},
                {"id":"cat","text":"一只猫跳上窗台。","probability":1.0,"scope":"theater"},
                {"id":"never","text":"不会发生。","probability":0.0,"scope":"both"}
            ]}
        });
        let (manifest, _) = validate_package(&pkg).unwrap();
        assert_eq!(content_counts(&manifest)["random_events"], 3);
        // 默认值规范化
        assert_eq!(manifest["contents"]["random_events"][1]["cooldown_days"], 7);
        assert_eq!(manifest["contents"]["random_events"][1]["level"], "L0");
        let conn = test_conn();
        conn.execute_batch(
            "CREATE TABLE random_event_triggers(character_id INTEGER NOT NULL,\
             plugin_id TEXT NOT NULL,event_id TEXT NOT NULL,\
             last_triggered_date TEXT NOT NULL DEFAULT '',\
             trigger_count INTEGER NOT NULL DEFAULT 0,\
             PRIMARY KEY(character_id,plugin_id,event_id));").unwrap();
        install_plugin(&conn, &manifest, &[]).unwrap();
        // chat scope：概率 1 必中 rain；冷却内（同日、+2 天）不再中；+3 天可再中
        let hit = roll_random_event(&conn, 1, "chat", "2026-12-30", "seed-a").unwrap();
        assert_eq!(hit.event_id, "rain");
        assert!(roll_random_event(&conn, 1, "chat", "2026-12-30", "seed-b").is_none());
        assert!(roll_random_event(&conn, 1, "chat", "2027-01-01", "seed-c").is_none());
        assert_eq!(roll_random_event(&conn, 1, "chat", "2027-01-02", "seed-d").unwrap().event_id, "rain");
        // theater scope 只中 theater/both；概率 0 永不中
        assert_eq!(roll_random_event(&conn, 1, "theater", "2026-12-30", "seed-e").unwrap().event_id, "cat");
        // 按角色关闭不触发；另一角色不受冷却影响
        set_plugin_enabled_for(&conn, "com.example.random", 2, false).unwrap();
        assert!(roll_random_event(&conn, 2, "chat", "2026-12-30", "seed-f").is_none());
        assert!(roll_random_event(&conn, 3, "chat", "2026-12-30", "seed-g").is_some());
        // 非法整包拒绝
        for bad_event in [
            json!({"text":"","probability":0.5}),
            json!({"text":"x","probability":1.5}),
            json!({"text":"x","probability":-0.1}),
            json!({"text":"x","scope":"everywhere"}),
            json!({"text":"x","cooldown_days":-1}),
            json!({"text":"x","cooldown_days":9999}),
            json!({"text":"x","level":"L9"}),
        ] {
            let mut bad = pkg.clone();
            bad["contents"]["random_events"] = json!([bad_event]);
            assert!(validate_package(&bad).is_err(), "{bad}");
        }
        // 卸载清冷却记录
        uninstall_plugin(&conn, "com.example.random").unwrap();
        let left: i64 = conn.query_row("SELECT COUNT(*) FROM random_event_triggers", [], |r| r.get(0)).unwrap();
        assert_eq!(left, 0);
    }

    #[test]
    fn example_theme_and_random_packs_validate_0115() {
        // docs/extensions 示例包随仓库发布，必须能被现行校验通过。
        let theme_pkg: Value = serde_json::from_str(
            include_str!("../../docs/extensions/示例-功能扩展-主题包.json")).unwrap();
        let (manifest, warnings) = validate_package(&theme_pkg).unwrap();
        assert!(warnings.is_empty(), "{warnings:?}");
        assert_eq!(content_counts(&manifest)["themes"], 2);
        let random_pkg: Value = serde_json::from_str(
            include_str!("../../docs/extensions/示例-剧情扩展-随机事件包.json")).unwrap();
        let (manifest, warnings) = validate_package(&random_pkg).unwrap();
        assert!(warnings.is_empty(), "{warnings:?}");
        assert_eq!(content_counts(&manifest)["random_events"], 4);
    }
    // ---------- 0.2.0 回归测试 ----------

    fn signed(mut pkg: Value, fingerprints: &[(String, String)]) -> Value {
        use ed25519_dalek::{Signer, SigningKey};
        let key = SigningKey::from_bytes(&[7u8; 32]);
        let payload = signature_payload(&pkg, fingerprints);
        let sig = key.sign(&payload);
        pkg["signature"] = json!({
            "algorithm": "ed25519",
            "author": "签名作者",
            "public_key": crate::api::base64_encode(key.verifying_key().as_bytes()),
            "signature": crate::api::base64_encode(&sig.to_bytes()),
        });
        pkg
    }

    #[test]
    fn applies_to_modes_020() {
        let conn = test_conn();
        conn.execute_batch(
            "INSERT INTO characters(id,name) VALUES(1,'甲'),(2,'乙');\
             INSERT INTO character_extensions(character_id,package_id) VALUES(1,'pkg-xiaoman');",
        )
        .unwrap();
        // selected：预选为空；安装落显式行；新建 TA 不自动纳入。
        let mut pkg = sample_package();
        pkg["id"] = json!("com.example.selected");
        pkg["applies_to"] = json!({"mode": "selected"});
        let (manifest, _) = validate_package(&pkg).unwrap();
        assert_eq!(manifest["applies_to"]["mode"], "selected");
        assert!(preselected_character_ids(&conn, &manifest).is_empty());
        install_plugin(&conn, &manifest, &[]).unwrap();
        // 没落行前谁都不启用（缺行=关，不全开）。
        assert!(!plugin_enabled_for(&conn, "com.example.selected", 1));
        apply_install_character_selection(&conn, "com.example.selected", &[1]).unwrap();
        assert!(plugin_enabled_for(&conn, "com.example.selected", 1));
        assert!(!plugin_enabled_for(&conn, "com.example.selected", 2));
        conn.execute("INSERT INTO characters(id,name) VALUES(3,'丙')", []).unwrap();
        assert!(!plugin_enabled_for(&conn, "com.example.selected", 3));
        // 选中不存在的角色整单拒绝。
        assert!(apply_install_character_selection(&conn, "com.example.selected", &[99]).is_err());

        // character_packages：只给 pkg-xiaoman 入住的 TA，范围外拒绝启用。
        let mut pkg = sample_package();
        pkg["id"] = json!("com.example.for-xiaoman");
        pkg["applies_to"] = json!({"mode": "character_packages",
                                   "package_ids": ["pkg-xiaoman"]});
        let (manifest, _) = validate_package(&pkg).unwrap();
        assert_eq!(preselected_character_ids(&conn, &manifest), vec![1]);
        install_plugin(&conn, &manifest, &[]).unwrap();
        assert!(plugin_enabled_for(&conn, "com.example.for-xiaoman", 1));
        assert!(!plugin_enabled_for(&conn, "com.example.for-xiaoman", 2));
        assert!(set_plugin_enabled_for(&conn, "com.example.for-xiaoman", 2, true).is_err());
        // 关掉范围内 TA 生效；关掉范围外允许落行（备份恢复不失败）。
        set_plugin_enabled_for(&conn, "com.example.for-xiaoman", 1, false).unwrap();
        assert!(!plugin_enabled_for(&conn, "com.example.for-xiaoman", 1));
        set_plugin_enabled_for(&conn, "com.example.for-xiaoman", 2, false).unwrap();
        // 安装选中范围外角色整单拒绝。
        assert!(apply_install_character_selection(&conn, "com.example.for-xiaoman", &[2]).is_err());

        // all 与无声明：现状缺行启用，新建 TA 自动跟上；预选全部。
        for (id, applies) in [
            ("com.example.all", Some(json!({"mode": "all"}))),
            ("com.example.legacy", None),
        ] {
            let mut pkg = sample_package();
            pkg["id"] = json!(id);
            if let Some(a) = applies {
                pkg["applies_to"] = a;
            }
            let (manifest, _) = validate_package(&pkg).unwrap();
            assert_eq!(preselected_character_ids(&conn, &manifest), vec![1, 2, 3]);
            install_plugin(&conn, &manifest, &[]).unwrap();
            assert!(plugin_enabled_for(&conn, id, 3));
        }
        // 写错声明整包拒绝，不猜。
        let mut bad = sample_package();
        bad["applies_to"] = json!({"mode": "some"});
        assert!(validate_package(&bad).is_err());
        let mut bad = sample_package();
        bad["applies_to"] = json!({"mode": "character_packages"});
        assert!(validate_package(&bad).is_err());
        let mut bad = sample_package();
        bad["applies_to"] = json!({"mode": "all", "package_ids": ["pkg-x"]});
        assert!(validate_package(&bad).is_err());
    }

    #[test]
    fn signature_verify_020() {
        // 无签名 = unsigned。
        let (manifest, _) = validate_package(&sample_package()).unwrap();
        assert_eq!(manifest["signature_status"], "unsigned");
        // 签名正确 = verified，作者随包保留；键序打乱不影响规范化。
        let pkg = signed(sample_package(), &[]);
        let (manifest, _) = validate_package(&pkg).unwrap();
        assert_eq!(manifest["signature_status"], "verified");
        assert_eq!(manifest["signature_author"], "签名作者");
        assert_eq!(
            canonical_json(&json!({"b": 1, "a": {"d": [2, 1], "c": "x"}})),
            "{\"a\":{\"c\":\"x\",\"d\":[2,1]},\"b\":1}"
        );
        // 内容被改 = mismatch，但不整包拒绝。
        let mut tampered = pkg.clone();
        tampered["name"] = json!("被改过的包名");
        let (manifest, _) = validate_package(&tampered).unwrap();
        assert_eq!(manifest["signature_status"], "mismatch");
        // 畸形签名 = mismatch。
        let mut bad = sample_package();
        bad["signature"] = json!({"algorithm": "ed25519", "author": "x",
            "public_key": "AAAA", "signature": "AAAA"});
        let (manifest, _) = validate_package(&bad).unwrap();
        assert_eq!(manifest["signature_status"], "mismatch");
        // 包里自带 signature_status 不被信任，导入重算。
        let mut forged = sample_package();
        forged["signature_status"] = json!("verified");
        let (manifest, _) = validate_package(&forged).unwrap();
        assert_eq!(manifest["signature_status"], "unsigned");
        // 落库列与列表读取一致。
        let conn = test_conn();
        let (manifest, _) = validate_package(&pkg).unwrap();
        install_plugin(&conn, &manifest, &[]).unwrap();
        let p = get_plugin(&conn, "com.example.pack").unwrap();
        assert_eq!(p.signature_status, "verified");
        assert_eq!(p.signature_author, "签名作者");
    }

    #[test]
    fn rule_pack_priority_conflict_020() {
        let conn = test_conn();
        conn.execute_batch("INSERT INTO characters(id,name) VALUES(1,'甲')").unwrap();
        let mk = |id: &str, rules: Value| {
            let (manifest, _) = validate_package(&json!({
                "format": "chaoshou-plugin", "format_version": 1,
                "id": id, "name": id, "version": "1.0.0",
                "package_type": "rule",
                "contents": {"rule_pack": {"rules": rules}}
            }))
            .unwrap();
            assert_eq!(package_category(&manifest), "rule");
            assert_eq!(content_counts(&manifest)["rules"],
                       manifest["contents"]["rule_pack"]["rules"].as_array().unwrap().len());
            install_plugin(&conn, &manifest, &[]).unwrap();
        };
        mk("com.example.rules.a", json!([
            {"id": "pacing", "title": "节奏A", "kind": "theater",
             "content": "A 的节奏", "priority": 5},
            {"id": "calm", "title": "安静", "kind": "status",
             "content": "状态自然带过", "priority": 1},
            {"id": "trim", "title": "去星号", "kind": "regex",
             "content": "\\*\\*([^*]+)\\*\\*", "replacement": "$1"}
        ]));
        mk("com.example.rules.b", json!([
            {"id": "pacing", "title": "节奏B", "kind": "theater",
             "content": "B 的节奏（同级后装胜）", "priority": 5},
            {"id": "hook", "title": "钩子", "kind": "theater",
             "content": "结尾留钩子", "priority": 9}
        ]));
        let theater = rules_for_character(&conn, 1, "theater");
        // priority 降序：hook(9) 在前；pacing 同级取后装的 B。
        assert_eq!(theater.len(), 2);
        assert_eq!(theater[0].rule_id, "hook");
        assert_eq!(theater[1].content, "B 的节奏（同级后装胜）");
        // 更高 priority 覆盖后装。
        mk("com.example.rules.c", json!([
            {"id": "pacing", "title": "节奏C", "kind": "theater",
             "content": "C 的节奏（高优先）", "priority": 7}
        ]));
        let theater = rules_for_character(&conn, 1, "theater");
        assert_eq!(theater[1].content, "C 的节奏（高优先）");
        assert_eq!(rules_for_character(&conn, 1, "status").len(), 1);
        let regex = rules_for_character(&conn, 1, "regex");
        assert_eq!(regex.len(), 1);
        assert_eq!(regex[0].replacement, "$1");
        // kind 没声明/写错整包拒绝；package_type=rule 无规则拒绝。
        assert!(validate_package(&json!({
            "format": "chaoshou-plugin", "format_version": 1,
            "id": "com.example.rules.bad", "name": "x",
            "contents": {"rule_pack": {"rules": [
                {"id": "r", "title": "r", "content": "x"}]}}
        })).is_err());
        assert!(validate_package(&json!({
            "format": "chaoshou-plugin", "format_version": 1,
            "id": "com.example.rules.empty", "name": "x",
            "package_type": "rule", "contents": {}
        })).is_err());
        // 正则语法不受支持：警告不拒绝。
        let (_, warnings) = validate_package(&json!({
            "format": "chaoshou-plugin", "format_version": 1,
            "id": "com.example.rules.look", "name": "x",
            "contents": {"rule_pack": {"rules": [
                {"id": "r", "title": "环视", "kind": "regex",
                 "content": "(?=x)y"}]}}
        })).unwrap();
        assert!(warnings.iter().any(|w| w.contains("正则")), "{warnings:?}");
    }

    #[test]
    fn markdown_package_020() {
        let world_md = "# 世界书\n\n## 面包房\n- keywords: 面包房,可颂\n- level: L0\n\n天没亮就开炉。\n\n## 灯塔\n\n傍晚有人坐着看海。\n";
        let rules_md = "# 规则\n\n## 气味细节\n- priority: 10\n\n多写气味与声音。\n";
        let pkg = json!({
            "format": "chaoshou-plugin", "format_version": 1,
            "id": "com.example.md", "name": "MD 包", "version": "1.0.0",
            "applies_to": {"mode": "selected"},
            "markdown": [
                {"type": "world_entries", "file": "world.md"},
                {"type": "rule_pack", "file": "rules.md", "kind": "theater"}
            ],
            "contents": {}
        });
        let files = vec![
            MarkdownFile { path: "world.md".into(), content: world_md.into() },
            MarkdownFile { path: "rules.md".into(), content: rules_md.into() },
        ];
        let (manifest, warnings) =
            validate_package_with_markdown(&pkg, &files).unwrap();
        assert!(warnings.is_empty(), "{warnings:?}");
        let counts = content_counts(&manifest);
        assert_eq!(counts["world_entries"], 2);
        assert_eq!(counts["rules"], 1);
        let world = &manifest["contents"]["world_entries"];
        assert_eq!(world[0]["keywords"], "面包房,可颂");
        assert_eq!(world[0]["content"], "天没亮就开炉。");
        // 没写 keywords 时用标题。
        assert_eq!(world[1]["keywords"], "灯塔");
        let rule = &manifest["contents"]["rule_pack"]["rules"][0];
        assert_eq!(rule["kind"], "theater");
        assert_eq!(rule["priority"], 10);
        // 规范化包自包含：不再带 markdown 引用，旧 JSON 路径可再校验。
        assert!(manifest.get("markdown").is_none());
        assert!(validate_package(&manifest).is_ok());
        // 引用了却没送文件：整包拒绝。
        assert!(validate_package_with_markdown(&pkg, &files[..1]).is_err());
        assert!(validate_package(&pkg).is_err());
        // 不认识的 MD type：整包拒绝，不悄悄丢。
        let mut bad = pkg.clone();
        bad["markdown"] = json!([{"type": "stickers", "file": "world.md"}]);
        assert!(validate_package_with_markdown(&bad, &files).is_err());
        // 旧 JSON 包完全兼容（无 markdown 引用）。
        assert!(validate_package(&sample_package()).is_ok());

        // 签名覆盖 MD 指纹：签好后改 MD 一个字 -> mismatch。
        let fingerprints = vec![
            ("world.md".to_string(), sha256_hex(world_md.as_bytes())),
            ("rules.md".to_string(), sha256_hex(rules_md.as_bytes())),
        ];
        let signed_pkg = signed(pkg.clone(), &fingerprints);
        let (manifest, _) =
            validate_package_with_markdown(&signed_pkg, &files).unwrap();
        assert_eq!(manifest["signature_status"], "verified");
        let mut tampered_files = files.clone();
        tampered_files[0].content = world_md.replace("开炉", "关门");
        let (manifest, _) =
            validate_package_with_markdown(&signed_pkg, &tampered_files).unwrap();
        assert_eq!(manifest["signature_status"], "mismatch");
    }

    #[test]
    fn initial_memories_validate_020() {
        let m = json!({"character": {"initial_memories": [
            {"content": "她记得第一次见面在面包房。", "importance": 5},
            {"content": "她养了一只叫面团的猫。"}
        ]}});
        let out = validate_initial_memories(&m).unwrap();
        assert_eq!(out.len(), 2);
        assert_eq!(out[0]["importance"], 5);
        assert_eq!(out[1]["importance"], 3);
        // 没声明 = 空。
        assert!(validate_initial_memories(&json!({})).unwrap().is_empty());
        // 超条数/超长/importance 越界：整包拒绝明示。
        let many = json!({"character": {"initial_memories":
            (0..51).map(|i| json!({"content": format!("记忆{i}")})).collect::<Vec<_>>()}});
        assert!(validate_initial_memories(&many).unwrap_err().contains("上限"));
        let long = json!({"character": {"initial_memories": [
            {"content": "长".repeat(501)}]}});
        assert!(validate_initial_memories(&long).is_err());
        let bad = json!({"character": {"initial_memories": [
            {"content": "x", "importance": 9}]}});
        assert!(validate_initial_memories(&bad).is_err());
        let empty = json!({"character": {"initial_memories": [{"content": "  "}]}});
        assert!(validate_initial_memories(&empty).is_err());
    }

}
