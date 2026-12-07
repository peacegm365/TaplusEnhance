# 宿主 com.miui.contentextension 工作机制（增强参考）

> 来源：对 `contentextension.apk` 的源码层分析（产物缓存在 `_out/probe2/`、`_out/probe/`）。
> 仅用于指导本模块增强，作用域始终只有宿主进程 `com.miui.contentextension`。

## 0. 进程与角色
- 真正"抓内容"的不是这个 App，而是系统的 **`miui.contentcatcher`** 服务。
- 宿主通过 `miui.contentcatcher.sdk.ContentCatcherManager`：
  - `registerContentListener(ClientToken("com.miui.contentextension"), callback)` 注册监听；
  - token 的 `jobTag` = `text_pick`（`TextContentExtensionService.registerContentListener`，L109）；
  - `updateClientConfig(HOST, "text_pick"/"image_pick", bool)` 决定系统是否向本应用订阅这两类抓取
    （`ContentCatcherUtil.switchCatcherConfig` L123-124、`adjustIfOpenImageCatcher` L132）。
- 手势命中后系统通过 Binder 回调 `IContentListenerCallback.onContentReceived(ClientCatcherResult)`
  （`TextContentExtensionService` 内 `mCallback`）。**内容（文字/图片）由系统在抓取时注入并随 Bundle 送进来。**

## 1. 呼出（触发）链路 —— 从手势到浮窗
1. 系统检测双指/单指长按 → `onContentReceived`：
   - 存 `mCatcherResult`；若 `!sIsTaskFinished` 且带 `observe_control_event`（257=back/258=move）→ `quitByDefault`，否则丢弃。
   - `sIsTaskFinished==true` → `onStartPick()`。
2. `onStartPick()` 闸门（L236 起，任一命中即 return）：
   - `MiuiPadUtils.isPcMode()` —— PC_MODE
   - `mIsTesting || mCatcherResult==null || !sIsTaskFinished || sKeyboardIsShowing` —— TASK_QUEUE / KEYBOARD_GUARD
   - `miuix.os.Build.IS_FLIP && DeviceHelper.isTinyScreen()` —— FLIP_TINY
   - `!TaplusSettingUtils.isTaplusEnable()` —— InvokeHook.INVOKE_ALWAYS
   - `mCatcherResult.getPropertyMap().containsKey("observe_control_event")` —— INVOKE_OBSERVE
   - `getPrivacyUpdateInfo()` / `ClipboardUtils.isShowPrivacyDialog()` —— CtaHook
3. 取注入来源：`parseInjectorToken()` → `sInjectorPackage / sInjectorActivity`；coordinate → `sInjectorPoint`。
4. 分流：`getParams("text_pick")` 有值 → `onPickText`；`getParams("image_pick")` → `onPickImage`。
5. 两路都会先 `initPresentationType()`（见 §3 展示闸门）；通过后才 `createFloatView()` 并发起识别。

### 模式（单指/双指）如何决定
- `ContentCatcherUtil.getCatcherPressMode()` 读 `support_long_press_mode`（ExtraSettings$System；写时同步 Settings.Global），1=单指 2=双指。
- `isCatcherSupportDoublePress()` 读 `support_double_press_mode != 0`（这台机器允不允许双指）。
- `ContentExtensionConfig.getCurrentPickMode()` 据此产出 `doublePickMode`/`singlePickMode`，
  作为 §3 里 trigger 列表的匹配键。**双指能否呼出，云端配置里这个 trigger 必须含 doublePickMode。**

## 2. 为什么"部分新应用双指长按根本呼不出，偶尔能呼出"
事件从手势到宿主共 3 道独立关卡，"偶尔"= 只在某几关偶然通过：
- **A. 系统侧有没有把它送给本应用**（跨进程，模块作用域外，不可抢回）：
  - 双指长按若被**目标 App 自己的长按菜单/View 消费**，事件在目标 App 的 View 层就被吃，
    根本没进 contentcatcher → 完全无回调。这类只能靠：换单指模式 / 关掉该 App 长按 / 走剪贴板触发。
  - `updateClientConfig("text_pick"/"image_pick", false)`、catcher 进程未保活、服务未 `registerContentListener`
    → 系统压根不订阅本 App。InvokeHook（KEEPALIVE/DOUBLE/ALWAYS）针对这一层做"重新武装 + 写回双指"。
- **B. 云端 page/trigger 配置判定 forbidden**（§3）：新 App 的 AppConfig 可能 type/configRange/trigger 组合
  让 `getConfig` 直接返回 forbidden。`PAGE_CONFIG`/`VALID_AREA` 旁路负责这一层。
- **C. onStartPick 的运行时闸门**（§1 步 2）：键盘在弹、上一次任务没结束、PC/翻盖小屏等。
  `KEYBOARD_GUARD`/`TASK_QUEUE`/`PC_MODE`/`FLIP_TINY`/`INVOKE_OBSERVE` 负责这一层。

结论：`根本呼不出` 多半是 A（被目标 App 吃掉）或 B（云端 forbidden）；`偶尔能呼出` = 同 App 内不同 view/位置偶然落到未被消费 + 未被 forbidden 的组合。模块能改善 B、C 与"订阅保活"，改不了 A。

## 3. 展示闸门 ContentExtensionConfig（送进来之后是否放行）
- `getConfigWithUser(ctx, pkg, activity, point)`（L513）= 云端 `getConfig` + 本地 `mBlackList`：
  - pkg 为空 → forbidden；
  - `getConfig` 返回 forbidden → forbidden（cmsforbidden）；
  - `mBlackList.contains(pkg)` → forbidden（userforbidden）；
  - 否则 normal。
- `getConfig`（L539）：取该 pkg 的 `AppConfigInfo`：
  - `!triggers.contains(currentPickMode)` → **forbidden**（模式不匹配）；
  - type/range：
    - type=2,range=1 → normal；
    - type=1,range=2：activity 不在配置里→normal，否则 `ActivityConfigInfo.getPresentationType(1,...)`；
    - type=2,range=2：activity 在→`getPresentationType(2,...)`，不在→**forbidden**。
  - AppConfig 不存在 → normal（默认放行）。
- `ActivityConfigInfo.getPresentationType(mode, ctx, point)`：按 `validArea[validAreaTop/Bottom]`（云端下发 0..100 归一化到屏高）
  判断触点在允许带内→normal，落在禁区带→forbidden；point 为 null 或 y<0 → 用默认 mPresentationType。
- `mBlackList` 来自 `BlacklistUtils.getBlacklistByAllBlacklistAndLocalInstalled()`；`getAllBlacklist`/`getBlacklistIfNeed`/
  `saveBlacklistToSettingProviderIfNeed` 是设置页展示与写全局设置（BlacklistHook 负责旁路）。
- 配置来源：`BlacklistModelApi.blacklistPageConfig`（新 CMS host `getNewCmsHost`）→ `onConfigResult` 解析 JSON →
  `mConfigList` 并 `writeBackToFile("preloadConfig")`；本地文件兜底 `getBlackPageConfig`；12h 过期触发 `reloadAllConfigsIfNeed`。

> 增强注意：`getConfig`/`getConfigWithUser` 已被 PresentationHook 把 forbidden→normal；但 **§2-A（事件没送到）与 §2-C** 不在这里，需 InvokeHook/ServiceGuardHook 覆盖。

## 4. 文字内容是怎么读到的
- **完全来自系统抓取结果**，宿主自己不扫屏取文字：
  - `onPickText`（L314）从 `getParams("text_pick")` 拿 `pick_mode`：
    - `CharSequence` → 直接作为 `sContent`；
    - `Bundle`：`viewContent`（选中区域文本）；或 `apkName/apkVersion/apkParamList` 里以 `miuiCE_` 前缀的 key → 取其值作 `sContent`（宿主专属注入键，如 taobaoKey 等）。
  - `sContent` 空 / 去空白后空 / 等于"图片" → `trackStartFailedEvent` 直接放弃。
  - `parseTouchPointsAndViewRect(bundle)` 读 `touch_points`（≤2 个 PointF）与 `view_rect`（Rect），供浮窗定位/裁切。
- 之后 `startPickTextTask` → `TextRecommendationUtils.tryToGetRecommendation(HostConfig.getUrl(1))` + `getTextSegmentResponse` 走云端推荐/分词。

## 5. 图片是怎么提取的
- **入口同样来自系统抓取结果**（`onPickImage`，L377）：`getParams("image_pick")` 的 `image_pick_mode` Bundle：
  - `imgUrl` → `IconManager.loadImageSync`（Glide 同步拉取，`//` 补 `http:`）；
  - `viewBitmap` → 直接取 Bundle 里的 Bitmap；
  - 两者都没有但支持双指 → `judgeIsOtherMode` 置 `sIsOtherMode`（OTHER 模式）。
- 之后 `startPickImageTask` → 建浮窗。真正"识屏/裁切/存图"的像素来自浮窗里的
  `DisplayCaptureUtils.getFullScreenshot()`（`TaplusMainFloatView.captureScreenshot`）：
  - 走隐藏抓屏 API：Android X → `ScreenCaptureInternal`；34/U → `ScreenCapture`；S → `SurfaceControl$DisplayCaptureArgs`；
    更旧 → `miui.util.ScreenshotUtils`。**依赖系统级特权**（宿主为特权应用），模块作用域内不改这层。
- OCR：`ImageRecognition.doImageRecognize(bitmap)`（由 `TaplusRecognitionExpandedTextCard` 调用）
  → `ContentExtentionOcrUtils.getOcrResult`：
  - 优先本地 **TaiYi OCR** `com.xiaomi.taiyi.api.ocr.OcrAbility.doOCR`（`isSupport()` 时）；
  - 否则**服务端 OCR** `HostConfig.getUrl(6) = /api/image/recognize`（Base64 压缩图，TrustZone token，最多重试 3 次）；
  - 强制走服务端由 `key_dev_developer_mode_v1 && key_ocr_use_server` 决定（DevModeFragment 的 "Server OCR" 开关）。
- 存图：`SaveImageUtils.saveNormalImage/saveSuperImage` → `BitmapUtils.saveBitmapToStorage`；
  超分（SuperImage）依赖 `FeatureParser "support_SR_for_image_display"` + `com.miui.mediafeature` 已装，且原图 <720×720。
- NER 实体类型：`ContentExtentionNerUtils` → TaiYi `NerAbility.getExactNerResult`，回落 `com.xiaomi.aicr.nlp.MlKitManager`。

## 6. 开发者/Preview 通道（与"模块设置"页相关）
- `TaplusSettingUtils.getTaplusSetting/putTaplusSetting`（MiuiSettings.System + sSettingsCache）是所有 dev 开关统一口；
  `HostConfig` 的 static final `IS_PREVIEW/IS_STAGING` 在**类初始化**时读它 → 读侧 hook 必须在 `onPackageLoaded`（Application.onCreate 之前）装好（见 DevModeHook）。
- `key_dev_developer_mode_v1` 由模块强制常开；原生保留 `server_preview/server_staging/ocr_use_server` 三个开关在"模块设置"页里。
- Preview/Staging 会把所有 API host 切到 `preview-api-middle/...`/`staging-api-middle/...`。

## 7. 对增强的可操作点小结
- 系统未订阅 / 订阅被关 → InvokeHook：`updateClientConfig` 重新武装 + `registerContentListener` 钩 + `support_long_press_mode→2`。
- 云端 forbidden（trigger 不含 doublePickMode、type/range、validArea、黑名单）→ PresentationHook + BlacklistHook。
- 运行时闸门（键盘、任务占用、PC/翻盖、observe 事件）→ ServiceGuardHook + INVOKE_OBSERVE。
- 文字/图片"内容本身"由系统注入抓取提供，模块不生成内容；抓屏/OCR 属系统特权层，不在模块作用域。
- 目标 App View 层吃掉双指长按（§2-A）跨进程无法抢回，只能换模式/关该 App 长按/剪贴板触发。
