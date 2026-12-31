# 《朝守暮候》Rust 后端（server-rust）

axum + tokio + rusqlite(bundled) 本地服务，SQLite 单库 `rootDir/tazai.db`，只绑 `127.0.0.1`。

- **Android 内嵌**：Cargo lib 名 `tazai_server`（cdylib+rlib），Kotlin 侧 `System.loadLibrary("tazai_server")`，
  JNI 入口 `com.tazai.app.core.LocalServer.nativeStart(port: Int, rootDir: String): Int`
  （0 成功，-1 rootDir 读取失败，-2 端口不合法，-3 建库/绑定失败；重复调用幂等）。
  同步完成建库与端口绑定后在后台线程跑 axum。
- **独立运行**：`cargo run -- [port] [rootDir]`（默认 18080 / `./tazai-data`），
  与 JNI 入口共用 lib 同一套路由，不存在两份实现漂移。
- **测试**：`source ~/workspace/toolchain/env.sh && cargo test`

## API（JSON，错误统一 `{"error":{"code","message","retryable"}}`，message 中文）

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | /health | `{ok:true}` |
| GET | /characters | `[{id,name,age,summary,avatar_path,relationship,address_term,status_line}]` |
| POST | /characters | `{name,age,summary,description,relationship}` → 201 详情 |
| POST | /characters/import | `{card:{酒馆V1/V2},age,relationship}` → 201 详情（含 `imported_world_entries`/`imported_regex_rules`） |
| GET | /characters/:id | 详情含 description 与 closeness_text/trust_text/initiative_text |
| PUT | /characters/:id | 部分更新 name/summary/description/relationship/age/avatar_path |
| DELETE | /characters/:id | 级联删关联数据 |
| GET | /characters/:id/messages?kind=daily&limit=200 | 时间正序，含 `status:[{label,value}]`（日常恒 `[]` 且展示剥状态栏） |
| POST | /characters/:id/chat | `{text}` → `{reply,address_term}`；无密钥 400 `no_api_key`，模型失败见 0.0.6 |
| GET/PUT | /settings | `{base_url,api_key(掩码),api_key_set,model,theater_level_global,prompt_pack,custom_prompt_pack,user_name,user_city}`；base/model/key 为主配置兼容视图 |
| GET/POST | /model-profiles | 模型多配置列表（主在前）/新建；条目 `{id,name,base_url,api_key(掩码),api_key_set,model,is_primary,is_fallback,created_at,updated_at}` |
| GET/PUT/DELETE | /model-profiles/:id | 单条/部分更新/删除（删主自动提升最早剩余，至少保留一条） |
| POST | /model-profiles/:id/test | 测试连接 → 200 `{ok,message,profile_id,model}`，message 中文 |
| GET | /model-profiles/:id/models | 拉上游模型列表 → `{models:[id...]}`；失败 502 `model_error` 中文 |
| GET/PUT | /characters/:id/prefs | `{theater_level_enabled,theater_level_available,proactive_freq,last_proactive_at,theater_level_global}`；单角色开剧场级自动开总开关（旧字段名只读兼容） |
| GET/POST | /characters/:id/regex-rules | 正则规则（仅剧场生效）`{name,find_regex,replace_string,placement,enabled,level}` |
| POST | /characters/:id/regex-rules/import | `{rules:数组\|含regex_scripts对象\|整卡}` → `{imported,skipped,total}` |
| PUT/DELETE | /regex-rules/:id | 部分更新 / 删除 |
| POST | /characters/:id/proactive | `{local_time?,force?}` → `{sent,message,address_term}` 或 `{sent:false,reason:off\|not_due\|no_api_key,next_at?}` |
| GET | /characters/:id/diaries | `[{id,content,level,created_at}]` 倒序 |
| POST | /characters/:id/diaries/generate | `{local_time?,force?}` → `{diary,created}`；今日已有返回已有，素材<2 条 400 |
| GET/POST | /characters/:id/world-entries | `{keywords,content,level,enabled}`，keywords 可传数组 |
| PUT/DELETE | /world-entries/:id | 部分更新 / 删除 |
| GET | /characters/:id/memories | 四层 `{quick,long_term,fading,archived,strong,forgotten,counts}`，条目含 layer/layer_label/group/group_label |
| GET/POST | /characters/:id/status-fields | 自定义状态字段 `[{id,character_id,label,value,enabled,level,sort_order,created_at,updated_at}]` |
| PUT/DELETE | /status-fields/:id | 部分更新 / 删除 |

## 约定

- 内容分级 L0 日常 / L1 暧昧 / L2 剧场级（只进剧场）。去开关定版：
  分级即门控，不再有全局/按角色开关与年龄门槛；日常注入只放 L0/L1，
  L2 永不进日常（历史消息、世界书、记忆、状态字段同口径过滤）；
  剧场级场景选了即可开演（阶段锁定保留）。每角色「剧场提示词」
  （`characters.theater_prompt`，自写或导入卡 PHI 填入）只在该角色
  剧场演出时历史后注入，日常不读；插件包词包勾选后按分级叠加注入。
  `theater_level_global`/`theater_level_enabled` 为兼容保留字段，
  界面与注入逻辑不再读；旧备份旧字段名只读兼容、落库写新名。
- `prompt_pack`（剧场级词包旧文本）只作迁入暂存：装含 L2 词包的插件时迁入，日常永不注入。
- 聊天上下文硬预算 12000 字符：system 上限 8000，单条消息 2000，超限先丢最旧历史、保当前输入。
- settings 中 api_key 读时掩码（`sk-****1234`）；PUT 回传掩码视为不修改，传空字符串清除。
- 关系初始三维按 relationship 写入 relationships（陌生人/朋友/暧昧/恋人/伴侣/家人，未知按陌生人）；
  PUT 改 relationship 不重置三维。
- 酒馆卡：V2 取 `data`，V1 扁平；description/personality/scenario 分段合并为长设定，
  summary 取 description 首句截断 60 字，first_mes 存 `characters.theater_opening` 只进小剧场（0.0.6），
  character_book.entries → world_entries（L0，保留 enabled/disable）。

## 0.0.3 新增

- 小剧场：`GET /characters/:id/theater/scenes`、`POST .../theater/start|chat|end`。
  共同演出，选项为用户台词/动作；分级即门控（L2 只进剧场、日常不带入），
  每角色剧场提示词只在剧场注入；结束余韵以模糊日常消息+模糊记忆回日常，细节不串账。
- 记忆提取：日常攒满 6 轮后台用同一模型提取（`POST /characters/:id/extract` 可手动触发），
  证据驱动更新亲近/信任/主动三维与称呼；记忆按重要度衰减遗忘，重要记忆不忘。
- 时间感知：chat/theater 可带 `local_time`（缺省 UTC+8），注入真实日期星期时段。
- 备份：`GET /backup/export`、`POST /backup/import {backup,mode:merge|replace}`，
  密钥永不进备份，导入忽略 api_key。
- 关系可自定义（如青梅竹马/师徒/同事），按关键词启发给三维起点，未知自定义中等起点。

## 0.0.4 新增

- **宏展开**：settings 新增 `user_name`（默认空）。`{{user}}`/`{{char}}` 大小写不敏感、
  容忍空格，`user_name` 空时 `{{user}}` 用「你」。应用点：导入卡
  description/summary/first_mes/世界书、system 组装、历史注入、世界书/记忆注入、
  日常与剧场回复落库前、主动/日记生成文本。用户输入原文落库，注入模型时才展开。
- **正则规则**：新表 `regex_rules`（character_id 级联删，placement 默认 `'2'`）。
  placement 酒馆语义 1=用户输入、2=AI 输出，可逗号多值。导入酒馆卡解析
  `data.extensions.regex_scripts` 与顶层 `regex_scripts`，详情含 `imported_regex_rules`。
  规则**仅剧场生效**（placement 含 1 作用于剧场用户输入注入、含 2 作用于剧场 AI
  回复展示文本），日常永不应用。`find_regex` 支持 `/pattern/flags`（i/m/s），
  `replace_string` 支持 `$1`/`$&` 引用与宏展开；无效正则跳过不崩。
  注：Rust regex 不支持环视等 JS 特性，此类规则会被跳过。
- **状态栏**：`strip_status_bar` 识别 `===` 分隔行包围块与连续 `**...**` 字段行
  （性欲/调教/服装/道具/身体/情绪/行为/时间戳『』等，至少 2 个字段行），
  解析 label/value（去 `**`、emoji，中英文冒号）。日常回复/开场白落库前剥离、
  旧消息展示与历史注入剥离；剧场回复剥正文后状态存 `messages.status_json`，
  theater start/chat 响应与 list_messages 带 `status:[{label,value}]`，无状态 `[]`。
- **主动消息**：`character_prefs.last_proactive_at`。间隔 rare 24h / normal 8h /
  often 3h；off 不发（force 也不发），未到返回 `not_due`+`next_at`，无密钥返回
  `no_api_key`（均 `sent:false` 不报错），force 绕间隔。生成带人设/关系三维/称呼/
  时间/日常分级过滤的记忆与世界书（L0/L1 可进日常，L2 永不），分寸按关系
  （陌生/朋友克制、暧昧可撩、亲密可亲昵），宏展开+状态剥离后落 daily。
- **日记**：今日已有且非 force 返回已有（`created:false`）；今日日常素材 <2 条
  400 中文提示；第一人称写今日日记（分级过滤素材、宏展开、状态剥离），
  level=日常上限。
- **剧场级兼容字段**：PUT prefs `theater_level_enabled=true` 时自动
  `theater_level_global=1`，prefs 响应含 `theater_level_global`；
  开关已取消，分级即门控，此二字段仅兼容保留。
- **备份**：导出含 `regex_rules`、`settings.user_name`、`prefs.last_proactive_at`
  与消息 `status`；导入对应恢复，旧备份无这些字段兼容；api_key 仍不进备份。
- **迁移**：旧库幂等补表补列（regex_rules / messages.status_json /
  character_prefs.last_proactive_at / settings.user_name 默认值），不丢数据。

## 0.0.6 新增

- **开场白只进小剧场**：`characters.theater_opening` 新列。导入卡 `first_mes`
  宏展开后原样存入（保留状态栏），不写 daily opening 消息；旧库已有 daily
  opening 消息在 `init_db` 时迁移到 `theater_opening` 并删除（不丢、幂等），
  旧备份导入同样迁移。角色详情返回 `theater_opening`/`has_theater_opening`，
  列表含 `has_theater_opening`。`GET .../theater/scenes` 有开场白时首幕为
  `{id:"card_opening",title:"卡片开场",level:"L0",locked:false}`；
  `POST .../theater/start {scene_id:"card_opening"}` 不调模型（无密钥可开场），
  开场白剥状态栏为 `opening`、状态入 `status`，`choices` 为默认三项。
  日常 messages 不返回 opening，日常/主动/提取 prompt 不注入开场白。
- **自定义状态字段**：新表 `status_fields(id,character_id,label,value,enabled,
  level,sort_order,created_at,updated_at)`。CRUD 见上表；label 非空 ≤32 字、
  value ≤200 字、同角色同名拒绝、level 只能 L0/L1/L2。备份导出/导入含
  `status_fields` 与 `theater_opening`，旧备份缺字段兼容。剧场 prompt 注入
  enabled 且 level≤本场 level 的字段当前值，要求模型以 `**label: 新值**`
  状态栏更新；theater start/chat 返回 `status` 为自定义字段打底合并模型解析
  结果（同 label 更新落库并覆盖，模型独有字段追加；禁用/超分级同名字段丢弃）。
  日常 prompt 按分级模糊注入（L0/L1 可、L2 永不）。
- **记忆四层**：`GET .../memories` 返回 `quick` 快忘 / `long_term` 长期 /
  `fading` 淡忘 / `archived` 归档，`strong`=long_term、`forgotten`=archived
  为兼容别名，另含 `counts`；每条带 `layer/layer_label/group/group_label`
  （group 与 layer 同值）及 `legacy_group*`/`age_days`。分类为确定性函数
  `memory_layer(importance,strength,age_days,idle_days)`：重要≥0.70 且强度
  ≥0.55 为长期；重要<0.40、强度<0.33 且旧（≥30 天）为归档；新近（<7 天）
  且重要<0.55 为快忘；其余淡忘。prompt 只注入长期+淡忘。
- **模型失败兜底**：超时 504 `model_timeout`；连不上/非 2xx/响应解析失败
  502 `model_error`；空回复（含只回状态栏）502 `model_empty`；均为中文
  可重试信息且 `error.retryable=true`，不落空助手消息。主动消息失败返回
  200 `{sent:false,reason:<code>,error:{code,message,retryable}}` 不崩；
  剧场/日记/提取走同一错误信封。
- **入口防护**：导入卡字段缺失/类型怪异容错（数字名、数组 first_mes、
  对象 description、JSON 字符串卡、别名字段、超长截断），仅缺名字报中文 400；
  `card` 缺失时 body 本身像卡也可导入；整卡导入一个事务。
- **无内置词包**：主应用不内置任何剧场级内容包，词包来自用户导入的插件。
- 默认模型 `deepseek-flash`（`deepseek-chat` 已停用）：旧库 `settings.model`
  仍是 `deepseek-chat` 时迁移为 `deepseek-flash`，用户改过的其它模型名不覆盖；
  接口/备份导入传旧名同样归一。
- 新表 `model_profiles(id,name,base_url,api_key,model,is_primary,is_fallback,
  created_at,updated_at)`。旧库单配置（settings 三键）迁移为一条主配置
  「默认配置」，密钥不丢；恰好一条主配置、至多一条备用、主不能兼任备用。
  主配置同步镜像回 settings 三键，`GET/PUT /settings` 兼容旧前端
  （PUT 的 base_url/model/api_key 写主配置）。
- CRUD 见上表：api_key 只回掩码+`api_key_set`，掩码回传不改、空串清除；
  base_url 须 http(s):// 开头，空回默认 `https://api.deepseek.com`，
  model 空/旧名回 `deepseek-flash`。设 `is_primary=true` 顶替原主、
  `is_fallback=true` 顶替原备用；主配置不能直接取消或兼任备用（400 中文）。
- 测试连接：先 `GET {base}/models`，不通再发最小对话；始终 200
  `{ok,message}`（无密钥 ok=false 中文提示，配置不存在 404），不泄露密钥。
  拉模型列表解析上游 `data[].id` 去重保序；无密钥 400 `no_api_key`，
  上游失败 502 `model_error` 中文原因。
- 备用自动切换：日常/剧场/提取/主动/日记统一走主配置，失败
  （超时/非 2xx/空回复等）自动切备用配置重试一次；主无密钥、备有密钥时
  直接用备；双失败返回友好中文错误（点名主备配置与原因，不含密钥）。
- 备份：导出新增 `model_profiles`（name/base_url/model/主备标记/时间戳），
  绝不含任何密钥（连 `api_key` 字段名都不出现）；导入含 `model_profiles`
  时整表替换（备份混入的密钥字段忽略；与本机同名同址同模型的配置保留本机密钥，
  其余密钥为空需重填），响应含
  `imported_model_profiles`；旧备份无此字段时按 settings 更新主配置、密钥保留。
