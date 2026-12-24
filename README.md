# WxLog — 微信内 AI 群聊日报（LSPosed 模块）

> 仅用于读取**自己账号、自己设备**上的本地微信聊天记录。请勿公开分发或用于他人数据。

## 免责声明

本项目（WxLog）为个人学习与技术研究用途的开源项目，**与腾讯公司及微信官方无任何关联**，也未获得其授权、认可或支持。

1. **仅限个人自用**：本模块仅用于读取**你自己账号、你自己设备**上的本地聊天记录。请勿将其用于读取、收集或处理他人数据，
   也不要将 APK 或源码公开分发、转售或用于任何商业用途。
2. **数据与隐私责任自负**：使用本模块即表示你理解并同意，AI 总结功能会把所选时间段内的聊天记录发送到**你自行配置的第三方 AI 接口**。
   由聊天记录中涉及的他人隐私、敏感信息、商业秘密等引发的一切后果，由使用者自行承担。
3. **账号风险自负**：本模块通过 LSPosed / Xposed 对微信进程进行 hook，属于非官方手段，**违反微信用户协议**，
   可能导致账号被限制、封禁或其他处罚。请先在非主力账号上测试，并自行评估是否使用。
4. **按现状提供，不作任何保证**：本项目按「现状」提供，不保证功能正确、稳定、兼容未来微信版本或满足任何特定用途；
   因使用或无法使用本模块导致的聊天记录损坏、数据丢失、费用产生（如 AI 接口调用费用）、设备故障或其他直接 / 间接损失，
   开发者不承担任何责任。
5. **合规使用**：使用者应自行确保其使用行为符合所在地法律法规及微信用户协议。下载、安装或使用本项目即视为你已阅读并同意本免责声明；
   如不同意，请立即停止使用并删除相关文件。

## 1. 它做什么

通过 LSPosed 注入微信进程，**所有功能都在微信进程内完成**（不再和模块 APP 做跨进程通信）；
不 hook 任何 `com.tencent.mm.*` 业务类，只 hook 腾讯 WCDB 的公开类与 `Activity` 的触摸/生命周期：

- 不抓密钥、不离线解密数据库：hook 旧版 `com.tencent.wcdb.database.SQLiteDatabase.open*`、
  新版 `com.tencent.wcdb.core.Database` / `com.tencent.wcdb.compat.SQLiteDatabase`，
  在 after hook 里拿到微信自己已经打开、已经解密好的数据库对象，用 `rawQuery` 只读查询 `message` 表；
- **手动总结**：在任意聊天 / 群聊里长按输入框右侧的「表情」按钮约 0.4 秒，选择「总结今天」或指定日期；
  调用 OpenAI 兼容接口把当天聊天记录写成《群聊日报》稿件，用 Android `Canvas` 本地渲染成 1080px 宽长图，
  保存到相册 `Pictures/WxLog/`；点「发送」把图片用微信自己的 `SendImgProxyUI` 直接发到当前会话；
- **自动总结（@我 + 关键词）**：群里有人 **@ 本账号** 并且消息里**包含关键词**（默认 `总结`）时，
  自动总结该群**当天**（或消息里指定的时间段）的聊天记录，并把生成的日报图片**直接发回这个群**（无需手动点发送）；
  - 发送者是本账号好友时自动视为**管理员**，可直接使用；非好友只有在**白名单**内才能用，
    否则**不总结**，回一段文本说明「不是该账号好友且不在白名单内，暂不支持 @艾特总结」；
  - 管理员可以在群里 **@本账号** 发文字命令管理白名单，如 `@本账号 将@某某某 设置为白名单`、
    `@本账号 将@某某某 移出白名单`；白名单按 wxid 保存在微信进程自己的 SharedPreferences；
  - 消息里可带时间范围，如「@我 总结一下昨天」「@我 总结 12月20日下午2点到4点」「@我 总结最近两小时」，
    只总结该时间段；不写时间默认今天全天；
  - 参与总结的聊天记录会过滤掉**触发的那条 @ 消息**和**自己发过的总结图片**；
- 自动总结的开关 / 关键词 / 冷却时间 / 白名单（查看与清空）可在「长按表情 → 自动总结设置」或微信「设置」页最下方修改。

## 2. 稳定性 / 低风控设计

| 设计点 | 做法 |
|---|---|
| 只 hook 非混淆类 | WCDB 公开类（`com.tencent.wcdb.*`）与 `android.app.Activity` / `android.app.Application` / `android.app.Instrumentation`；不 hook 任何 `com.tencent.mm.*` 业务类 |
| 只读 | 只执行内部拼接的 `SELECT` / `PRAGMA`，用户输入全部参数绑定，表名/列名来自 `sqlite_master`/`PRAGMA` 探测并转义 |
| 零侵入 | 只在方法返回后观察结果，不改参数、不改返回值，所有异常吞掉 |
| insert 观察点很轻 | `insertWithOnConflict` 的 after hook 里只做字段拷贝 + 提交到单线程队列，不查库、不发请求、不阻塞消息落库 |
| 发送走微信自己的入口 | 发图片 = 用 `SendImgProxyUI`（「相册选图 → 发送」用的同一个内部入口），不 hook 发送接口 |
| 不落日志 | 只输出模块自身状态日志（LSPosed 日志里的 `WxLog:` 行），不打印聊天内容 |
| 冷却 | 同一个群默认 5 分钟内只自动触发一次，避免刷屏 / 重复调用 API |
| 兼容探测 | 数据库路径、表名、列名均运行时探测，不写死；多账号时自动选择最近活跃的消息库 |

## 3. 目录结构

```
app/src/main/
├── AndroidManifest.xml                 模块声明 + 说明页 Activity
├── assets/xposed_init                  Xposed 入口类
└── java/com/huangbh/wxlog/
    ├── Config.java                     常量（包名、SharedPreferences key、默认值、限额）
    ├── XposedEntry.java                IXposedHookLoadPackage 入口（只在微信主进程工作）
    ├── WcdbHook.java                   只 hook WCDB 公开类；观察 message 表插入
    ├── DbRegistry.java                 缓存已打开的 WCDB 数据库实例
    ├── QueryEngine.java                只读 SQL 查询、联系人解析、消息 JSON 化
    ├── RefCursor.java                  WCDB Cursor 反射封装
    ├── MessageParser.java              消息类型渲染、appmsg XML 摘要、群 sender 拆分
    ├── ChatHook.java                   长按表情识别（Activity.dispatchTouchEvent）+ 记录前台 Activity
    ├── SummaryUi.java                  微信内弹窗：日期选择 / 进度 / 结果预览 / AI 设置 / 自动总结设置（含白名单）
    ├── SummaryTask.java                取数 → 提示词 → AI → 稿件解析 → 渲染 → 保存
    ├── AiClient.java                   OpenAI 兼容 /chat/completions 调用（输出截断时自动续写）
    ├── AiSettings.java                 AI 配置（Base URL / Model / API Key）读写
    ├── DailyIssue.java                 《群聊日报》稿件 JSON 解析与规范化
    ├── MentionWatcher.java             识别群聊「@我 + 关键词」并触发自动总结、处理管理员的白名单命令（微信进程）
    ├── TimeRangeParser.java            从 @ 消息正文里识别时间 / 时间段（今天、昨天、12月20日下午2点到4点、最近两小时…）
    ├── SummaryImageStore.java          记录本账号发出的总结图片（msgId / 时间兜底），总结时用它过滤掉这些图片
    ├── AutoSettings.java               自动总结开关 / 关键词 / 冷却时间
    ├── Whitelist.java                  「@艾特总结」白名单读写 + 管理员命令解析
    ├── AutoSummary.java                自动总结流程：SummaryTask → 自动发送图片 → Toast 提示
    ├── WeChatSender.java               拉起微信自己的 SendImgProxyUI 把图片发到指定会话；非好友提示文本走微信自己的文本发送入口
    ├── SettingsEntry.java              微信「设置」页底部的两个设置入口
    ├── InfoActivity.java               模块 APP 内的使用说明
    └── ui/
        └── DailyImageRenderer.java     Canvas 渲染《群聊日报》长图并保存到相册
```

## 4. 构建

需要 JDK 17、Android SDK（platform 35、build-tools 35.0.0）。

```bash
echo "sdk.dir=/path/to/android-sdk" > local.properties
./gradlew :app:assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

仓库带 Gradle Wrapper（Gradle 8.7）和 AGP 8.5.2，Xposed API 82 以 `compileOnly` 引入。

## 5. 安装与使用

1. 设备需要有 Root + LSPosed（或 JingMatrix Vector 等兼容 Xposed API 82 的框架）。
2. 安装 `app-debug.apk`；在 LSPosed 管理器中启用 **WxLog**，作用域勾选 **微信 (`com.tencent.mm`)**。
3. **强制停止并重新启动微信**（让模块在微信进程启动时完成 hook）。
4. 微信 → 我 → 设置 → 最下方：
   - **WxLog AI 设置（Base URL / API Key）**：填 Base URL、模型、API Key；
   - **WxLog 自动总结设置（@我 + 关键词）**：开关、关键词、同一群冷却分钟数、白名单查看/清空。
   （也可以在聊天页长按表情的菜单里进入这两项设置。）
5. **手动总结**：在聊天 / 群聊里长按输入框右侧的「表情」按钮约 0.4 秒 → 弹出「是否总结…」→
   选「总结今天」或「选择日期…」→ 等待 AI 写完 → 结果弹窗里预览图片，点「发送」直接发到当前会话
   （图片同时保存在相册 `Pictures/WxLog/wxlog_daily_<时间>.png`）。
6. **自动总结**：不用任何操作——群里有人 @ 你并带上关键词时，自动生成日报并直接把图片发到该群，
   完成后微信里会 Toast「群聊日报已发送到「群名」」。消息里带时间（如「总结昨天」「总结 12月20日下午2点到4点」
   「总结最近两小时」）就只总结那段时间；好友（管理员）可直接用，非好友需在白名单内，否则只回一条文本说明不支持。
7. **白名单**：管理员（本账号好友）在群里 @ 你并发送 `将@某某某 设置为白名单`（或 `将@某某某 移出白名单`），
   被加入白名单的非好友也能正常使用 @ 艾特总结。

> 查看模块状态日志：LSPosed 日志（`/data/adb/lspd/log/modules_*.log`）里的 `WxLog:` 行，
> 例如 `WCDB insert hook installed`、`WCDB core/compat hooks installed`、`mention check: ...`、
> `mention triggered: ...`、`auto summary image sent: ...`。

## 6. AI 群聊日报（手动：长按表情）

1. 长按表情 → 选日期（默认今天）后，`SummaryTask.execute` 在后台线程：
   - `SummaryTask.queryAll` 分页只读查询该会话 [00:00, 23:59] 的 `message`（单页 1000 条，最多 2000 条）；
   - 拼成「群名 / 日期 / 消息条数 / 时间范围 / 聊天记录」文本，加 `skills/wx-group-daily` 口径的系统提示词；
   - 调 `AiClient.chat`：OpenAI 兼容 `POST {Base URL}/chat/completions`（`Authorization: Bearer <key>`），
     默认 `https://api.deepseek.com` + `deepseek-chat`；输出被 `max_tokens` 截断时自动续写（最多 3 次）；
   - `DailyIssue.parse` 把模型返回的 JSON 裁剪成 `headline / accent / intro / topics(blocks) / summary /
     closing / highlight / motto`；
   - `DailyImageRenderer.render` 用 `Canvas` + `StaticLayout` 画成 1080px 宽的《群聊日报》长图，
     `savePng` 写到微信外部私有目录 `Android/data/com.tencent.mm/files/Pictures/WxLog/`
     并插入系统相册 `Pictures/WxLog/`（Android 10+ 用 MediaStore，无需存储权限）。
2. 结果弹窗显示图片预览 + 「发送」按钮：
   `WeChatSender.sendImage` 以 `com.tencent.mm.ui.chatting.SendImgProxyUI` 启动微信自己的「确认发送图片」入口
   （`GalleryUI_ToUser = talker`、`CropImage_OutputPath_List = [png 路径]`、
   `key_select_multi_pic_item = [GalleryItem$MediaItem(type=1)]`），由微信自己完成压缩、落库、上传。
   注意：`key_select_multi_pic_item` 是必需的——SendImgProxyUI 的发送队列只从这个 extra 里取，
   只给 `CropImage_OutputPath_List` 时列表为空、会静默跳过发送（没有任何报错）。

隐私与成本提示：

- 使用 AI 总结时，**聊天记录会被发送到你配置的 AI 接口**进行分析；敏感会话请不要使用。
- Base URL / Model / API Key 只保存在微信进程自己的 SharedPreferences（`wxlog_prefs`），不写日志。
- 本模块 APK 只声明了 `INTERNET` 权限（无其它权限），微信进程内的网络请求只发往你填写的 Base URL。

## 7. 群聊「@我 + 关键词」自动总结并发送图片

配置（默认值）：开关 **开**、关键词 **总结**、同一群冷却 **5 分钟**。

完整链路：

```
微信群消息落库
  └─ WcdbHook 观察 insertWithOnConflict(table="message") 的 after hook
      └─ MentionWatcher.onMessageRow（只拷贝字段 + 入单线程队列）
          · 预筛：talker 以 @chatroom 结尾、isSend=0、type=1（文本）、content 含 '@'
          └─ process（后台线程）
              · 去掉 "[发送者wxid]:\n" 前缀得到正文
              · @我 判定：正文含 "@本人昵称 / 备注 / alias / wxid"
                           或 msgSource 里含本人 wxid（本人身份来自 userinfo + rcontact，5 分钟缓存）
              · 白名单命令判定：正文含「白名单」且带增删动词（设置/加入/移出/移除…）
                  · 发送者是好友（管理员）→ 解析被 @ 的人（msgSource 的 atuserlist 优先，
                    rcontact 备注/昵称/alias/username 兜底）→ Whitelist.add / remove(wxid) → 回一条文本结果
                    （不占用同群冷却，也不触发总结）
                  · 发送者不是好友 → 回「只有本账号的好友（管理员）可以设置白名单」后结束
              · 关键词判定：正文包含配置的关键词（忽略大小写）
              · 权限校验：QueryEngine.isFriend(sender) 查 rcontact.type / verifyFlag，
                再看 Whitelist.contains(sender)（白名单按 wxid 存在 wxlog_prefs 的 auto_whitelist）
                  · 明确不是好友且不在白名单 → WeChatSender.sendText(talker, NOT_FRIEND_REPLY) 后直接结束（不调 AI）
                  · 是好友（管理员）/ 在白名单内 / 无法判断 → 继续
              · 同群冷却 + 同一条消息去重
              · 时间识别：TimeRangeParser.parse(去掉 @ 后的正文)
                  · 命中 → 用识别出的 [startMs, endMs]；没写 → 默认今天 00:00 ~ 23:59
              ├─ WeChatSender.sendText：先回一条「@提问人 收到，正在总结…，请稍等 1~2 分钟」
              └─ AutoSummary.run(ctx, talker, startMs, endMs, msgId, askerName)
                  └─ SummaryTask.execute(talker, startMs, endMs, excludeMsgId=msgId)
                      · 取数后 filterMessages：剔除触发的那条消息 + 自己发过的总结图片
                      → AI 写稿 → 渲染 PNG
                      └─ WeChatSender.sendImageAuto(talker, png)
                          · 有前台 Activity → 直接用当前 Activity 启动 SendImgProxyUI
                          · 微信在后台 → Application Context + FLAG_ACTIVITY_NEW_TASK 启动
                              └─ 图片直接发到该群（微信自己发送），Toast「群聊日报已发送到「群名」」
```

收到提示文本（`MentionWatcher.ackText`）：开始取数/调 AI 之前先发到群里，
`@提问人\u2005收到，正在总结今天的聊天记录，请稍等 1~2 分钟，完成后直接把日报发到群里。`
（消息里带时间段时把「今天的聊天记录」换成「你指定的时间段」）。

非好友回复文案（`MentionWatcher.NOT_FRIEND_REPLY`）：
`你目前不是该账号的好友，且不在白名单内，暂不支持 @艾特总结 功能，请先添加好友或让管理员把你加入白名单后再试。`

白名单命令（`Whitelist.parseCommand` + `MentionWatcher.handleWhitelistCommand`）：

- 只有**好友（管理员）**可以改白名单；非好友发这类命令只会收到「只有本账号的好友（管理员）可以设置白名单」；
- 格式：在群里 @本账号 并写「将@某人 设置为白名单」（也支持 `设为` / `加入` / `添加` / `列为` 等动词），
  或「将@某人 移出白名单」（也支持 `移除` / `删除` / `取消` / `去掉`）；一次可以点名多个人；
- 被点名的人优先用 `msgSource` 的 `atuserlist`（微信「@」选人时写入的 wxid 列表，
  去掉本账号和发送者后只剩一个即命中）；否则按 `rcontact` 的 `conRemark` → `nickname` → `alias` → `username`
  精确匹配，某个字段唯一命中才算解析成功；还查不到时再从 `chatroom` 表的 RoomData（protobuf 里的
  成员 wxID / displayName 群昵称）按群昵称反查 wxid；直接写 `wxid_xxx` 也可以；
- 命令消息不占用同群冷却、不触发总结流程；白名单成员只要 @ 本账号并带关键词就能正常总结；
- 白名单可在「长按表情 → 自动总结设置」或微信「设置」页最下方查看 / 清空。

好友判定规则：`rcontact.type` 带好友标志位（`type & 1`）且未带删除标志位（`type & 8 == 0`）、
`verifyFlag == 0`、username 不以 `gh_` 开头 → 好友；库里查不到该联系人 → 非好友；
拿不到数据库 / rcontact / type 字段 → 返回「无法判断」，此时按原逻辑继续总结（不误伤好友）。

时间识别（`TimeRangeParser`）支持的写法（可组合，不区分大小写）：

- 相对日：今天、昨天、前天、大前天、昨晚、今晚、今早；
- 绝对日：`12月20日` / `12月20号`、`2026-12-20`、`2026年12月20日`、单独 `20日`（本月）；
- 时段词：凌晨、早上、上午、中午、下午、傍晚、晚上、夜里、深夜、半夜（如「昨天下午」）；
- 时间点：`2点`、`14:00`、`3点半`、`9点30分`；
- 时间段：`下午2点到4点`、`9:30-11:45`、`晚上10点到凌晨2点`、`9点到11点`（跨零点自动算到次日）；
- 相对区间：`最近两小时`、`过去30分钟`、`近3天`、`最近半小时`、`上周`、`本周`、`上个月`、`本月`；
- 只写日期 = 该日整天；只写时段 = 该时段；都没写 = 今天全天。

过滤规则（`SummaryTask.filterMessages`）：`msgId` 等于触发消息的直接丢弃；`SummaryImageStore.isSummaryImage`
为真的消息（`isSend=1` 且 type=3 图片）丢弃。图片识别优先用发送时记录的 msgId / msgSvrId（`wxlog_prefs` 的
`summary_image_ids`），记录缺失时用相册 `Pictures/WxLog/wxlog_daily_*.png` 的创建时间与消息时间做兜底匹配。

失败时（没填 API Key、AI 报错、时间段内没有消息、图片发送失败等）会 Toast「自动总结失败：…」、
把原因写到 `WxLog:` 日志，并用文本回群里 `@提问人 自动总结失败：<原因>`
（`AutoSummary.replyError`；原因会压成一行，剥掉 HTML、截断到 160 字以内）。

已知限制：

- `@我` 识别依赖本人昵称 / 备注 / alias / wxid 与 `msgSource`；若你在该群设置了**群内专属昵称**且消息里
  只出现该昵称、`msgSource` 里也没有你的 wxid，可能识别不到；
- 自动流程只处理文本消息（type=1），图片 / 文件 / 语音等不触发；
- 非好友分支同样受「同群冷却」限制；非好友那句文本失败（找不到微信文本发送入口等）时只会记日志；
- 时间只识别上面列出的常见中文写法，识别不出时静默回落到「今天」；识别出的时间段会同时用于
  取数范围和 AI 提示词；
- 需要微信进程保持运行、模块已启用；每次触发都会真实调用 AI 接口（产生费用）并把该群当天聊天记录发给该接口；
- 自动发送依赖微信 `SendImgProxyUI` 的 extra 名字（来自微信 8.0.79 字节码），微信升级后若失效需要重新确认；
  微信在后台时还要看系统是否允许其后台启动 Activity（本机实测微信的「显示在其他应用上层」为允许）；
- 自动往群里发图片属于自动化行为，风控风险高于只读查询，不想用可在「自动总结设置」里关掉；
- `@所有人`（`notify@all`）不会触发。

## 8. 已知限制

- 只能读取**本机数据库现存**的消息；已删除、过期清理、未下载到本机的消息不存在。
- 媒体只返回占位符（`[图片]` 等），不解密 `.dat`/`.silk` 文件。
- 群里 @ 我的消息里若只写「@所有人」不会匹配。
- 单次总结最多 2000 条消息，文本超过约 30 万字符会直接报错提示换日期，不会静默截断。
- 微信升级版本后若 WCDB 类名或表结构变化，需要重新验证（先看 `WxLog:` 日志里
  `WCDB open hooks installed` / `WCDB core/compat hooks installed` 的计数与 `loaderNames`）。
- 本模块属于非官方 hook 手段，违反微信用户协议，存在账号风控与合规风险，请自行评估并在小号上先行验证。
