# TaplusEnhance 自定义规则仓库

传送门增强（TaplusEnhance）自定义规则的云端仓库。应用内打开「复制直达 → 自定义规则」，点右上角下载图标进入「规则仓库」，即可搜索并安装这里的规则。

## 仓库结构

- v1 规则文件放在 `v1/` 目录，一个 `.json` 文件恰好包含一条规则，文件名使用规则名。
- 不维护 `index.json`。客户端使用 GitHub Git Trees API 递归列出文件，每次进入「规则仓库」逐个拉取 `v1/` 下的 `.json`，能通过自定义规则校验且恰好包含一条规则的文件才会展示。
- `README.md` 与 `自定义规则.md` 不是规则文件，客户端会忽略。

## 规则文件格式

与 App 内「导出为本地 JSON」一致，字段说明见 [自定义规则.md](自定义规则.md)：

```json
{
  "format": "taplus-custom-rules",
  "schemaVersion": 1,
  "rules": [
    {
      "id": "固定 UUID，同 id 视为同一条规则",
      "name": "规则名称",
      "package": "目标应用包名，可空",
      "author": "作者",
      "version": 1,
      "versionName": "1.0",
      "description": "简介",
      "trigger": "匹配正则",
      "extract": "提取正则（可空）",
      "template": "${url:input}",
      "pageId": "访问网盘",
      "switchTitle": "设置页开关标题",
      "enabled": true
    }
  ]
}
```

## 发布与更新

1. App 内写好规则，导出 JSON，把文件放进 `v1/`，文件名用规则名。
2. 更新已有规则时保持 `id` 不变，把 `version` 加一（整数，必须递增）。
3. 提交 Pull Request；检查会拦截无效文件、重复 UUID 和未提高版本号的更新。

## 缓存与安装

每次进入仓库先显示缓存，再逐条拉取。只有同一 UUID 的整数 `version` 提高才替换缓存；同版本、低版本或无效文件不会覆盖好缓存。改名或移动文件时保留原 UUID；纯移动不用提高版本。只有完整拉取确认删除后才清理仓库缓存，不会卸载本机规则。安装或更新仍需手动确认，更新保留本地启停状态。
