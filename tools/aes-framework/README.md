# 传送门增强附加模块

本模块为 HyperOS 原生传送门加载 AES 增强客户端，扩展系统选中媒体的提取能力。无论哪种挂载方式，框架都从 `/dev/taplus/client.jar` 加载客户端，避免部分 ROM 的应用进程看不到管理器的 `/system` 叠加。管理器挂载模式仍由 Magisk 或 KernelSU 提供框架叠加；KernelSU 需要支持系统文件叠加的 metamodule，例如 meta-overlayfs。

## 安装与更新

在 Magisk 或 KernelSU 管理器中安装模块 ZIP。安装器会校验系统框架，并在本机准备增强组件。模块 ID 已改为 `taplus_modules`；从旧模块迁移时，请先卸载旧模块并重启，再安装新版并重启。首次安装或框架版本变更后也需要重启。

首次安装时，按音量加选择附加模块自行挂载，按音量减选择管理器挂载。8 秒内未按键时默认由附加模块自行挂载。更新时沿用已保存的选择，旧版没有有效记录时默认自行挂载。自行挂载模式的安装与更新均需重启。

如果当前系统已挂载同一版增强框架，管理器挂载模式下会尝试热安装。**从仍使用 `/system/etc/taplus/client.jar` 的旧版升级时，框架加载入口有变更，需要重启一次。** 之后框架不变的更新可热重载；请关闭并重新打开需要使用新版客户端的应用。结果记录在 `log/install.log`。

「模块设置 → 附加模块 → 屏蔽手势」随下一次双指手势生效，无需执行热重载。

安装过程和失败详情会输出到 Magisk／KernelSU 的安装界面及管理器安装日志，同时保存在模块目录的 `log/install.log`，不再向 Download 或 `/tmp` 导出安装报告。停用或卸载模块后重启设备即可撤销叠加。

若 KernelSU 在 `Extracting module files` 后报告 `Invalid checksum`（issue #3），说明安装 ZIP 的内容校验失败，此时尚未运行本模块的 `customize.sh`，也尚未生成增强组件。请重新下载对应版本 ZIP，按同目录的 `.zip.sha256` 核对文件；不要解压后重新压缩。构建脚本会在产物落地前逐项核对 ZIP 的 CRC，并生成 SHA-256 校验文件。软重启或更换挂载方式不能修复损坏的 ZIP。如果文件大小及 SHA-256 与发布文件一致仍然报错，请保留原 ZIP 和管理器完整安装日志，进一步核对解压器或存储读取问题。

旧模块显示“未挂载”需要另行查看 `/data/adb/modules/taplus_modules/log/patch.log`，不能据此认定与 ZIP 校验失败同因。首次安装和自行挂载模式的更新需要完整重启设备；仅重启 Android 框架不能重新执行开机挂载。管理器挂载模式还需检查是否安装并启用了提供系统叠加的 metamodule。

## 安装目录

模块目录为 `/data/adb/modules/taplus_modules`。根目录存放管理器入口、系统叠加层以及管理器生成的挂载文件。

| 路径 | 内容 |
| --- | --- |
| `log/install.log` | 安装与补丁生成记录 |
| `log/patch.log` | 开机与热更新诊断：挂载方式、框架路径、init／Zygote／传送门进程视图、文件权限与 SELinux 标签 |
| `log/media.log` | 客户端加载、握手及媒体提取日志，按 1 MiB 轮转 |
| `files/` | 离线运行环境、辅助脚本、校验信息和运行状态文件 |
| `system/` | 框架与客户端叠加文件 |

模块详情保留功能介绍，并通过安装到 `/data/adb/service.d/taplus-aes-status.sh` 的开机脚本检查生效状态；检测只比较框架和客户端文件，不为显示状态挂载 `module.prop`。卸载模块时会移除该检查脚本。开发构建在项目 Android SDK chroot 内执行 `bash tools/aes-framework/build.sh <对应的传送门 APK>`，附加模块版本与该 APK 的版本名一致。

模块通过 `module.prop` 中的 `updateJson=https://raw.githubusercontent.com/peacegm365/TaplusEnhance/main/update.json` 接入管理器的检查更新功能。检测信息来自 GitHub Raw，ZIP 从同一仓库的 GitHub Releases 下载。打包正式版时会在仓库根目录生成 `update.json`，其中 `versionCode` 为整数。发布时先将同版本 `Taplus-AES-v<版本>.zip` 上传到最新 Release，再把生成的 `update.json` 提交到 GitHub 的 `main` 分支；仅在本地构建不会让线上检测信息生效。
