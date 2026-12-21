# WxLog — 最小可编译的 LSPosed 微信聊天记录查询模块（骨架）

> 仅用于读取**自己账号、自己设备**上的本地微信聊天记录。请勿公开分发或用于他人数据。

## 1. 它做什么

在微信进程内通过 LSPosed 注入一个极小的只读模块：

- 不抓密钥、不离线解密数据库；
- 只 hook 腾讯 WCDB 的非混淆类：旧版 `com.tencent.wcdb.database.SQLiteDatabase` 的 `open*` 静态方法，
  以及新版（WCDB 2.x）`com.tencent.wcdb.core.Database` 构造 / `com.tencent.wcdb.compat.SQLiteDatabase`
  （`wrap`、构造、`insertWithOnConflict`），在 after hook 里拿到**微信自己已经打开、已经解密好的数据库对象**；
  微信 8.0.79 的 `EnMicroMsg.db` 走的是新版 core/compat API，只 hook 旧版 `open*` 拿不到消息库；
  另外 8.x 用 Tinker 补丁 dex 加载业务类，`handleLoadPackage` 拿到的 `lpparam.classLoader` 和运行时真正
  加载 WCDB 类的 `TinkerClassLoader`（`Context.getClassLoader()`）不是同一个，所以要在 `Application.onCreate`
  时再用应用自己的 ClassLoader 装一次 hook（见 `WcdbHook.install` / `pong.loaderNames`）；
- 收到模块 APP 发来的查询广播后，用 `rawQuery` 只读查询 `message` 表；
- 支持按「某个人 / 某个群 + 当前最近 N 条 / 某个时间段」查询，返回 JSON；
- APP 侧可调用 Claude（`claude-opus-5-5`）对最近一次查询结果做结构化总结，并在本地用 Canvas 渲染成一张 1080px 宽的总结卡片 PNG（写入相册 `Pictures/WxLog/`）；
- 支持「群聊里有人 @我 并发送关键词」自动触发：自动抓取触发前 N 分钟的群聊 → AI 总结 → 生成图片 → 发系统通知，点击通知拉起微信分享面板选择目标群发送（不 hook 微信发送接口，见第 7 节）；
- 支持**留痕式防撤回**：微信里消息被撤回时，把撤回前原文归档到模块 APP 本地（不改变微信聊天窗口的撤回显示，见第 8 节）。

## 2. 稳定性 / 低风控设计

| 设计点 | 做法 |
|---|---|
| 只 hook 非混淆类 | 仅 hook WCDB 公开类（`com.tencent.wcdb.database.SQLiteDatabase` / `com.tencent.wcdb.core.Database` / `com.tencent.wcdb.compat.SQLiteDatabase`），不 hook 任何 `com.tencent.mm.*` 业务类，不 hook 应用生命周期 |
| 零侵入 | 只在方法返回后观察结果，不改参数、不改返回值，所有异常吞掉 |
| 只读 | 只执行内部拼接的 `SELECT` / `PRAGMA`，用户输入全部参数绑定，表名/列名来自 `sqlite_master`/`PRAGMA` 探测并做转义 |
| 无轮询、无常驻线程 | 只有收到查询广播时才启动一次单线程任务；无后台循环 |
| 限定开销 | 每次查询强制 `LIMIT`（默认 200，最大 1000），结果文本按消息类型截断，不返回大段原始 XML |
| 不落日志 | 不向 logcat 输出聊天内容，仅输出模块自身状态日志（tag: `WxLog`） |
| 兼容探测 | 数据库路径、表名、列名均运行时探测，不写死；多账号时自动选择最近活跃的消息库 |
| WCDB Cursor 反射 | WCDB 的 `Cursor` 不是 `android.database.Cursor`，统一通过反射调用，失败可降级 |

## 3. 目录结构

```
app/src/main/
├── AndroidManifest.xml                 模块声明、Activity、ResultReceiver
├── assets/xposed_init                  Xposed 入口类
└── java/com/huangbh/wxlog/
    ├── Config.java                     常量（包名、Action、token、限额）
    ├── XposedEntry.java                IXposedHookLoadPackage 入口
    ├── WcdbHook.java                   仅 hook WCDB 公开类（旧版 open* / 新版 core+compat Database）
    ├── DbRegistry.java                 缓存已打开的 SQLiteDatabase 实例
    ├── ReceiverRegistrar.java          在微信进程动态注册查询广播接收器
    ├── QueryReceiver.java              查询广播接收器（单线程执行）
    ├── QueryEngine.java                只读 SQL 查询、联系人解析、消息 JSON 化
    ├── RefCursor.java                  WCDB Cursor 反射封装
    ├── MessageParser.java              消息类型渲染、appmsg XML 摘要、群 sender 拆分
    ├── ResultSender.java               结果分片广播回模块 APP
    ├── MentionWatcher.java             观察 message 插入，识别群聊 @我 并上报事件（微信进程）
    ├── RevokeWatcher.java              观察 message 插入，捕获被撤回消息原文并上报（微信进程）
    └── ui/
        ├── MainActivity.java           查询界面 + API Key + AI 总结按钮 + 自动触发设置 + 图片预览
        ├── ResultReceiver.java         分片拼装 + 写文件 + 通知界面
        ├── AiSummaryEngine.java        调用 Claude 做结构化总结（官方 Anthropic Java SDK）
        ├── SummaryImageRenderer.java   本地 Canvas 渲染总结卡片 PNG 并保存
        ├── MentionReceiver.java        接收 @我 事件，按关键词/白名单/冷却触发自动查询
        ├── AutoFlowReceiver.java       查询落盘后自动 AI 总结、生成图片、发通知
        ├── ShareActivity.java          点击通知后携带图片 URI 拉起微信分享界面
        ├── RevokedReceiver.java        接收撤回留痕事件、渲染文本并归档
        └── RevokedStore.java           撤回留痕 JSONL 存储（files/revoked/revoked.jsonl）
```

## 4. 构建

需要 JDK 17、Android SDK（platform 35、build-tools 35.0.0）。

```bash
# 配置 SDK 路径（或设置 ANDROID_HOME）
echo "sdk.dir=/path/to/android-sdk" > local.properties

./gradlew :app:assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

本仓库已带 Gradle Wrapper（Gradle 8.7）和 AGP 8.5.2，Xposed API 82 以 `compileOnly` 方式引入。

## 5. 安装与使用

1. 设备需要有 Root + LSPosed（或 JingMatrix Vector 等兼容 Xposed API 82 的框架）。
2. 安装 `app-debug.apk`。
3. 在 LSPosed 管理器中启用 **WxLog**，作用域勾选 **微信 (`com.tencent.mm`)**。
4. **强制停止并重新启动微信**（让模块在微信进程启动时完成 hook）。
5. 打开 WxLog APP：
   - **目标**：联系人备注名 / 昵称 / 微信号 / 群名称（也支持直接填 `wxid_xxx`、`xxx@chatroom`、`filehelper`）
   - **开始 / 结束时间**：可选，格式 `yyyy-MM-dd` 或 `yyyy-MM-dd HH:mm`；两项都留空 = 获取最近 N 条
   - **条数上限**：1–1000
6. 点击「查询聊天记录」，结果会显示在界面下方固定高度的结果卡片里（一行一条消息，超高只在卡片内滚动，不会把整页撑长），同时保存到 APP 私有目录 `files/results/<requestId>.json`。卡片右上角可以切换「原始 JSON / 简洁列表」，「↑ 顶部」按钮一键回到页面顶部。

> 若提示等待超时：先点击 APP 内的「连接诊断（检查模块是否生效）」按钮，微信进程会回传 `pong` 状态（hookInstalled / openHooked / coreHooked / compatHooked / insertHooked / dbCount / 微信版本）。
> 再确认模块作用域包含微信并已强制停止、重启微信；也可用 `adb logcat -s WxLog` 查看模块日志（`Application.onCreate hook installed` / `WCDB open hooks installed` / `query receiver registered`）。

## 6. AI 分析与生成总结图片

流程：

1. 先按第 5 节查询出聊天记录（结果保存在 APP 内存与 `files/results/`）。
2. 在 APP 中填写 **AI 配置**（仅保存在本机 `SharedPreferences`，不会写入日志，也不会传给微信进程）：
   - **接口协议**：`Anthropic 协议` 或 `OpenAI 兼容（DeepSeek 等）`
   - **Base URL**：可自由填写。Anthropic 默认 `https://api.anthropic.com`；DeepSeek 默认 `https://api.deepseek.com`（也兼容 `.../v1`、`.../v1/chat/completions` 写法）
   - **Model**：可自由填写。Anthropic 默认 `claude-opus-5-5`；DeepSeek 默认 `deepseek-chat`，接入 DeepSeek 4.1 时直接改成对应模型 ID 即可
   - **API Key**：用户自己的密钥
3. 点击「AI 分析总结并生成图片」：
   - APP 进程（不是微信进程）把聊天记录整理成文本：
     - Anthropic 协议走官方 Java SDK（默认 `claude-opus-5-5`，已开启服务端拒答回退 `server-side-fallback-2026-07-01`）；
     - OpenAI 兼容协议走标准 `POST {Base URL}/chat/completions`（`Authorization: Bearer <key>`），适配 DeepSeek 等接口；
   - 模型返回结构化 JSON：`title / subtitle / overview / topics / key_points / quotes / action_items / sentiment`；
   - APP 在本地用 Android `Canvas` + `StaticLayout` 把 JSON 渲染成一张「总结卡片」长图（不调用额外的图片生成 API）；
   - Android 10+ 保存到系统相册 `Pictures/WxLog/wxlog_summary_<时间>.png`（无需存储权限）；Android 8/9 保存到 APP 外部私有目录。界面中同时显示图片预览。
4. 记录超过约 30 万字符时会直接报错提示缩小范围，不会静默截断聊天记录。

隐私与成本提示：

- 使用 AI 总结时，**聊天记录会被发送到 Anthropic API** 进行分析；敏感会话请不要点击 AI 总结。
- Base URL / Model / API Key 均由用户在 APP 内填写并保存在本机；APK 只声明了 `INTERNET` 权限，没有其他网络行为。
- 总结由 Claude 生成，可能存在遗漏或误读，请以原始记录为准。
- AI 调用在模块 APP 进程完成，微信进程内不会加载或执行任何网络相关代码。

## 7. 群聊「@我 + 关键词」自动总结流程

在 APP 界面「自动触发」区域配置并保存：

- **启用自动总结**：开关（默认关闭；开启后需授予通知权限，否则只会生成图片但看不到通知）
- **触发关键词**：默认 `总结`，消息正文需包含该关键词
- **统计时间范围（分钟）**：默认 60，统计触发消息之前该时间段的群聊（单次查询最多 500 条）
- **群白名单**：群名称 / 群备注 / `xxx@chatroom`，逗号或换行分隔；留空表示所有群聊（建议填写，避免误触发）

完整链路：

```
微信群消息落库
  └─ WcdbHook 观察 SQLiteDatabase.insertWithOnConflict(table="message")
      └─ MentionWatcher（微信进程，后台单线程）
          · 仅处理：群聊、文本、isSend=0、内容含 '@'
          · 判断 @我：@本人昵称 / wxid / 备注 / alias，或 msgSource 含本人 wxid
          └─ 广播 ACTION_MENTION 到模块 APP（含 talker、群名、发送者、正文、时间）
              └─ MentionReceiver（APP 进程）
                  · 校验开关、关键词、群白名单、消息新鲜度(180s)、同群冷却(5 分钟)
                  · 写 job 文件，向微信进程发起 talker 时间段查询(limit 500)
                      └─ 结果落盘 → ACTION_RESULT_SAVED
                          └─ AutoFlowReceiver
                              · 读取 API Key（APP 本机）
                              · Claude 总结 → 本地渲染 PNG → 保存相册 Pictures/WxLog
                              · 发送高优先级通知「群聊总结已生成，点击发送到「群名」」
                                  └─ 用户点击通知 → ShareActivity
                                      └─ ACTION_SEND 图片 URI 拉起微信分享面板，选择目标群发送
```

**为什么不直接自动发送消息？**

- 在微信进程内 hook 发送接口（`SendMsgEvent`/netscene/sendmgr 等）需要匹配每个版本的混淆类与调用形状，8.0.74/8.0.78 之间就已发生签名变化，稳定性差且维护成本高；
- 自动在群里发消息/图片属于典型的自动化行为，账号风控风险显著高于只读查询；
- 当前实现选择「自动检测 + 自动总结 + 自动生成图片 + 通知一键发送」，发送动作由用户在微信分享面板中确认，稳定且风险低。
- 如果确实需要**完全自动发送**，可选方案是 hook 微信发送链路（版本适配+风控风险高）或使用无障碍服务模拟点击（系统权限+同样有风控风险），不建议在本稳定骨架中默认开启。

已知限制：

- `@我` 识别依赖本人昵称/wxid/备注/alias 与 `msgSource`；若你在该群设置了**群内专属昵称**且消息里只出现该昵称，可能识别不到（后续可在 `MentionWatcher` 补充群昵称来源）；
- 需要微信进程保持运行、模块已启用；WCDB 插入观察点基于 `insertWithOnConflict`，若某版本改变写入路径需重新验证；
- 自动流程只处理文本消息（type=1），图片/文件等消息不触发；
- 每次触发都会真实调用 Anthropic API 产生费用，且会把该时间段群聊发送给 Anthropic API。

## 8. 留痕式防撤回

目标：在不拦截、不修改微信撤回逻辑的前提下，把被撤回消息的原文保存到模块自己的存档。

实现链路（只复用现有的 WCDB `insertWithOnConflict` after hook，没有新增混淆 hook）：

```
message 表插入
 ├─ 普通消息：RevokeWatcher 同步拷贝字段进入有界内存缓存
 │   （LRU 最多 800 条，单条内容最多 20000 字符；仅存在于微信进程内存）
 └─ 撤回系统消息（type=10000 且 content 含 revokemsg）
     └─ 后台线程解析 XML：newmsgid（原消息 msgSvrId）、msgid、session、replacemsg
         ├─ 优先从内存缓存按 msgSvrId / msgId 找原消息
         └─ 缓存未命中时回退查数据库 message 表
             └─ 解析群聊发送者前缀、查询 rcontact 备注/昵称
                 └─ 广播 ACTION_REVOKED 到模块 APP
                     └─ RevokedReceiver：渲染文本 → 写入 files/revoked/revoked.jsonl（按 msgSvrId/msgId 去重）
                         └─ 界面「查看已留痕的撤回消息」显示 JSON（最新在前）
```

归档字段：`talker / talkerName / sender / senderName / type / typeName / ts / time / content / raw / msgSvrId / msgId / revokedAt / revokedTime / replaceMsg`。

限制与说明：

- **只留痕、不改微信界面**：微信聊天窗口仍会显示「xx 撤回了一条消息」，原文只在模块 APP 里可查；
- 能捕获到原文的前提：原消息是模块启用后收到的（命中内存缓存），或撤回发生时原消息仍在本地数据库中（数据库回退）；微信重启会清空内存缓存；
- 只保存文本化内容，图片/语音等媒体仍是占位符（`[图片]` 等）；
- 撤回消息（type=10000 系统消息）不进入普通消息缓存；`revokemsg` XML 字段解析失败时静默跳过；
- 该功能不会向微信发送任何内容，也不阻止撤回，风控风险与现有只读模块基本一致。

### 与 AI 总结的联动

调用 AI 总结时（手动总结与自动触发流程都一样），会把留痕存储中**同一会话、同一时间段**的已撤回消息自动合并进聊天记录参与总结，并做几层特殊标注：

1. **提示词 / 输入**：已撤回消息以 `[已撤回留痕] [时间] 发送者: 内容` 的形式插入到原时间线中；系统提示词要求模型把这类内容纳入分析但必须显式区分，涉及处标注「（含已撤回消息）」，引用原话时在 `text` 开头加 `[已撤回] `，并单独输出 `revoked_notes`。
2. **总结 JSON**：新增 `revokedCount / revokedMessages`（本地留痕原文，不依赖模型输出，保证准确）和 `revoked_notes`（模型给出的已撤回要点）。
3. **总结图片**：头部信息追加「含 N 条已撤回留痕」；新增琥珀色「已撤回消息（留痕）」卡片，逐条显示 `[已撤回] 时间 · 发送者` + 内容，并展示 `AI 特别标注`；图片最多展示 6 条，其余在卡片内提示还有多少条。
4. 按会话 `talker` 精确匹配、按查询时间范围过滤，并用 `msgSvrId` 去重，避免与普通消息重复。

## 9. 请求 / 响应协议

模块 APP 通过广播向微信进程发请求：

```
action  = com.huangbh.wxlog.ACTION_QUERY
package = com.tencent.mm
extras:
  token     = Config.TOKEN
  requestId = 任意唯一字符串
  request   = JSON 字符串
```

请求 JSON：

```json
{
  "target": "张三",
  "start": 1766016000000,
  "end": 1766102399000,
  "limit": 200,
  "offset": 0,
  "includeRaw": false
}
```

- `target`：备注名/昵称/微信号/群名；也可用 `"talker": "wxid_xxx"` 直接指定会话
- `start` / `end`：可选，毫秒时间戳（自动兼容 10 位秒级时间戳）
- `limit` / `offset`：可选
- `includeRaw`：是否附带截断后的原始 `content`（默认 false）

响应 JSON（成功）：

```json
{
  "ok": true,
  "db": "/data/user/0/com.tencent.mm/MicroMsg/<hash>/EnMicroMsg.db",
  "talker": {"username": "wxid_xxx", "name": "张三", "isGroup": false},
  "query": {"target": "张三", "latest": true, "limit": 200, "offset": 0},
  "count": 12,
  "messages": [
    {
      "msgId": 123456,
      "msgSvrId": 987654321,
      "ts": 1766016000000,
      "time": "2025-12-18 10:00:00",
      "type": 1,
      "typeName": "文本",
      "isSend": 0,
      "sender": "wxid_xxx",
      "senderName": "张三",
      "content": "你好"
    }
  ]
}
```

失败时 `{"ok": false, "error": "..."}`；联系人重名时附带 `"candidates": [...]`。
结果较大时由 `ResultSender` 按 48K 字符分片广播回模块 APP 再拼装，避免 Binder 1MB 限制。

## 10. 已知限制

- 只能读取**本机数据库现存**的消息；已删除、过期清理、未下载到本机的消息不存在。
- 媒体只返回占位符（`[图片]` 等），不解密 `.dat`/`.silk` 文件。
- `type=49` 的 appmsg 只提取 title/des/引用摘要，不返回完整 XML（需要时可设 `includeRaw=true`）。
- 群聊发送者通过 `content` 前缀 `<wxid>:\n` 解析；若某版本格式变化需调整 `QueryEngine.toMessageJson`。
- 查询历史区间依赖 `createTime` / `talker` 索引；超大数据库的大范围查询会较慢，建议分时间段 + `limit/offset`。
- `Config.TOKEN` 是骨架级固定令牌；Android 14+ 另有调用包校验（仅模块包和 shell），低版本上仅靠 token。
  **正式使用前请改成自己的随机值，并保持模块本地自用、不公开分发。**
- 微信升级版本后若 WCDB 类名或表结构变化，需要重新验证；先看连接诊断 `pong` 里 `coreHooked` / `compatHooked` 是否大于 0，`loaderNames` 是否包含 Tinker 的 ClassLoader，以及 `dbPaths` 是否包含 `EnMicroMsg.db`。
- 本模块属于非官方 hook 手段，违反微信用户协议，存在账号风控与合规风险，请自行评估并在小号上先行验证。
- AI 总结与图片渲染功能未在真机验证；Anthropic Java SDK 依赖 OkHttp/Jackson，已在 Android 编译链路下打包通过，如运行期出现 SDK 兼容问题可在 `AiSummaryEngine` 中替换为直接 HTTP 调用。
