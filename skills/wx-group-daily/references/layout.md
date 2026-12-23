# 漫画杂志版

同目录 example.json 是可运行的虚构示例。使用 UTF-8 JSON，所有图片放在当期稿件所在目录或子目录下，填相对路径。日期用 YYYY-MM-DD。日期章、中英文星期、文章序号、总篇数和长图高度自动计算。

## 版式

- 1080 px 宽，暖白纸色，朱红强调，宋体标题、44 px 黑体正文。保留竖向单栏、留白、穿插漫画和一处重点报道。只交付一张完整长图。
- headline 是头版黑字，accent 是朱红字。有封面图时每行约 7 至 8 个汉字，合计约 4 行。用 JSON 的 \n 控制换行。正文支持 **加粗** 和 [[短语不换行]]。不要把长段落锁成一行。
- intro、summary 都是段落数组。topics 至少一篇，每篇填 title 和 blocks。最值得突出的那篇可填 "feature": true，把引语排成气泡。closing、highlight 为结尾两行，motto 为底部短句。
- blocks 可混用普通字符串、图文、原话、人民币价格对比和短讯。例如
  ```json
  [
    "一段简短的报道。",
    {"text":"配图段落。","art":2,"side":"right"},
    {"by":"小麦","quote":"开场再买爆米花。"},
    {"prices":[{"label":"单人票","value":35},{"label":"团购票","value":28,"highlight":true}]},
    {"list":[{"name":"阿橘","text":"周四发投票。"}]}
  ]
  ```

## 插图

从当天选一幅封面和三幅内文场景。把四个场景填入提示词，各有动作、表情和具体道具。稿件素材不足时宁可少画，别凑故事。

> 一张正方形日系独立杂志漫画素材，精确 2×2 等大四格，纯白背景。四幅独立构图，中心十字留白，四周留 6% 安全边距，无边框、分隔线、文字、字母、数字或气泡。黑色钢笔轮廓，大块墨黑，细网点，朱橙专色和少量奶黄色，人物神情有趣。左上……，右上……，左下……，右下……。

将生成的原图复制到稿件旁。顶层设 "sheet": "manga.png", "cover": 1。art 的 1、2、3、4 分别对应左上、右上、左下、右下，side 可用 left 或 right。若为单张独立图，直接设 "cover": "cover.png" 或 "art": "scene.jpg"。不配图时省略对应键。支持 PNG、JPEG、WebP。

## 渲染环境

需 Node.js 20+、playwright-core 和 Chrome 或 Chromium。安装包不含依赖。若缺少 playwright-core，可把 scripts 和 assets 复制到工作区的 work/renderer/ 下，执行 `npm ci --prefix work/renderer/scripts --ignore-scripts --no-audit --no-fund --cache work/npm-cache`，再用该副本运行渲染。浏览器支持以 CHROME_PATH 指定路径。macOS 使用苹方和宋体，换系统字体后检查换行。脚本拒绝覆盖已有成品，遇到同日期自动追加版本号。预览可用 `sips --resampleWidth 390 "日报.png" --out work/preview.png`，只把缩小的副本用于检查。
