# 复制直达本地规则库

编辑 [`rules/copy-direct.json`](../rules/copy-direct.json)，然后在项目目录运行 `python3 tools/build-copy-direct-db.py`。将生成的 `app/src/main/resources/copy_direct/rules.db` 和 JSON 一起提交。模块只读 APK 内置 SQLite；不联网拉取规则。

- `schemaVersion` 当前为 `1`。`sections` 的数组顺序就是二级页顺序，包含标题、说明、开关键与 `presentation`。`page` 是二级入口，进入三级页显示分类总开关和应用开关。`switch` 直接显示在二级页，其中「打开网址」使用宿主浏览器下拉菜单，选择「关闭」时停用该分类。
- 每条规则由 `category` 引用分类的 `key`，并声明应用名称、包名、开关 `key`、匹配顺序（数组顺序）和跳转方式。`placement: section` 把应用开关放在所属三级页；`placement: secondary` 直接放二级页。空应用开关键不生成应用开关。规则仍受所属分类的总开关控制。相同应用的多条规则可共用开关键，不重复出设置项。
- 开关键继续读写 `Settings.Secure`，改变标题、排序或页面位置不会重置用户选择。设置页不按已安装应用过滤；识别时只有 Android 能解析的目标才出气泡。
- `triggers` 匹配输入；`extract` 提取捕获组。`template` 为空时打开应用首页；非空时构造跳转。模板支持 `${input}`、`${url:input}`、`${match}`、`${r1}`、`${r1_2}`、`${p1}` 及 `raw:` 前缀。`extras` 声明字符串 Intent 参数，`optional` 声明允许缺省的模板字段。菜鸟单号和 123 网盘可选提取码都在规则库里，不依赖应用特判。

## 来源

- [HyperCopy_Rules](https://github.com/1812z/HyperCopy_Rules) / [公开规则索引](https://hypercopy.1812z.top/rules/index.json)：原离线规则，以及本版的小米社区、小红书和抖音极速版。小米社区、小红书只匹配已经带帖子 ID 的长链接；没有移植 WebView 或短链重定向解析。抖音极速版交给对应应用处理原始分享链接，不保证应用版本支持。
- 工作区 `ref/aicr-copydirect` 的 `regexModel_os3.json` 和 `defpackage/p79.java`：百度地图、抖音、快手、WPS 补充规则。菜鸟继续传单号，快递100仍只开首页。
- 官方 App Link 清单（assetlinks.json）与真机 resolve 实测：B站 b23.tv、bili2233.cn 链接与 Telegram X 安装包、Steam（含 `s.team`）、ChatGPT、Discord、1688、Gmail、QQ 邮箱、酷狗音乐、酷安。均整链交给应用自行解析；不能验证的目标（微信、支付宝、贴吧、Apple Music 等）没有收录。B站 b23.tv、bili2233.cn、酷安 `www.coolapk.com` 直接走应用内 App Link 页面，无需提取参数。Telegram 补充了 X 安装包包名（真机 resolve 确认）。
- 从 `dumpsys package` 挖掘已安装应用的私有 scheme，并真机逐条 resolve 验证后收录：小黑盒 `heybox://`、网易BUFF `buff://`、小米商城 `mishop://`、慢慢买 `manmanbuy://`、中国联通 `chinaunicom://`、工商银行 `com.icbc.androidclient://`、小米运动健康 `mihealth://`、中国移动云盘 `mcloud://`、百度网盘 `bdnetdisk://`、美团 `imeituan://`、迅雷 `thunder://` 与 `ed2k://`。这些 scheme 把匹配到的原文原样传给应用自行路由；没有可验证深链参数格式的应用（TapTap、顺丰、Apple Music 等）不猜模板，未收录。
- 星海助手（`com.stars.app`）与云析（`com.yunx.app`）原为内置规则，已迁移到云端规则仓库 `peacegm365/TaplusEnhance-modules`，在「复制直达 → 规则仓库」安装使用；其触发域名与 `yunx://` 兜底协议逐条经 `cmd package resolve-activity` 在真机验证。`www.alipan.com` 因官方 Authority 是精确裸域 `alipan.com`（www 前缀解析不到）改用裸域匹配；`fangcloud`、`ecpan` 两域名真机解析失败，未收录。

## 自定义规则

规则的字段、占位符、开发步骤及可直接导入的搜索模板见[自定义规则编写指南](custom-rules.md)。