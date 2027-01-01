# 更新日志

本文件记录 HyperClassic 的所有版本变更。

格式参考 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

---

## [2.3.1] - 2027-01-01

本版重点：**媒体通知卡片材质（资源值失配）**。

### 修复 · 媒体通知卡片仍是纯色

主人实测：媒体通知卡片未被玻璃覆盖，仍是纯色卡片。

根因与 v2.3.0 同源 —— 又一处写死的 SystemUI 资源编号在 K20 Pro 上错位：

| 写死值 | 本意 | K20 Pro 上实际指向 |
|---|---|---|
| `0x7f08184c` (2131236940) | `notification_heads_up_transparent_bg` | `notification_media_fullaod_item_bg`（**带 solid 色 0x1c1a1a 的实心圆角 shape**）|
| `0x7f071522` (2131170594) | 媒体圆角半径 dimen | `notification_main_column_padding_top`（0dp → 圆角被抹成直角）|
| `0x7f081ccd` (2131238093) | `toast_frame_new` | 本机该资源不存在（正确为 `0x7f081cc3`）|
| `0x7f060bc6/bc7`、`0x7f0c011c/011d` | `notification_element_blend_shade_color_1/2`、`mode_1/2` | `shade_color_2` / `expand_button_pill_color` 等 |

`applyMediaGlassMaterialFull85` 第一步「透明背景打底」用了写死的 `0x7f08184c`，
本机取到的是带实心色的 shape → 玻璃层下方被涂成深色纯色，观感就是「纯色卡片」。

**修法**（兼容式，解析失败回退旧值）：

- 新增 `ResCompat.transparentRoundBg(...)` / `ResCompat.toastFrameNew(...)`
  （按名解析 drawable，失败回退旧硬编码值）。
- `applyMediaGlassMaterialFull85` 的透明背景改按名解析 `notification_heads_up_transparent_bg`。
- 媒体圆角半径改按名解析 `miui_media_notification_radius`，取不到或值不合理（<=0 / >=400）用 24dp。
- `toast_frame_new`、`notification_glass_params_normal`（array）、
  `notification_element_blend_*`（color/integer）全部改按名解析。
- 所有 `getDrawable(2131236940)` 的调用点（含 `setCustomBackground` 路径）一并改为按名解析。

### 验证（本机，debug）

```
L16 media glass(material) #6 w=0 h=0
L37 media glass(material) #1 w=1002 h=509
L94 blend set (no outline override)
```

主人实机确认：**玻璃已生效**。

---

## [2.3.0] - 2027-01-01

本版重点：**跨机型兼容（资源名解析）** + **亮度条玻璃修复** + **清除按钮材质** + **横屏时钟让位**。

### 新增 · 跨机型资源兼容层（ResCompat）

v2.2.0 及更早版本把 SystemUI 的 View id / drawable id 全部**写死为整数**，
这些数值是在 Redmi K80 Pro（3200×1440 / density 600）的 MiuiSystemUI.apk 上标定的。
换机型（例如 Redmi K20 Pro，1080×2340 / density 440）时资源表整体偏移，
同一个数字会指向完全不同的控件：

| 写死值 | K80 Pro 含义 | K20 Pro 上实际指向 |
|---|---|---|
| `0x7f0b0b02` | `id/brightness_slider` | `id/snap` |
| `0x7f0b0987` | `id/qs_content` | `id/qs_expand_indicator` |
| `0x7f0b0999` | `id/qs_frame` | `id/quadInOut` |
| `0x7f0b0877` | `id/notification_stack_scroller` | `id/notification_text` |
| `0x7f0b0866` | `id/notification_dismiss_view` | `id/notification_focus_overlay` |
| `0x7f0b0ad3` | `id/shared_notification_container` | `id/showHome` |
| `0x7f08184c`（drawable）| `notification_heads_up_transparent_bg` | `notification_media_fullaod_item_bg` |

新增 `ResCompat`：以**资源名**为准，`Resources.getIdentifier(name, type, "com.android.systemui")`
解析成功就用解析值，解析失败**回退到原硬编码值**（结果按 `type|name` 缓存）。

- 兼容式改法：标定机型行为与 v2.2.0 完全一致，其它机型也能拿到正确的 View。
- 一键回滚：`debug.hyperclassic.res_compat=0` → 全部退回旧硬编码值。

涉及的调用点：`CcHooks`（亮度条 / qs_content / qs_footer）、`SplitLayoutBridge`
（qs_frame / notification_stack_scroller / qs_header_view / normal_notification_header_view /
notification_dismiss_view / shade_header_container）、`SplitTopAlignBridge`、
`SplitStackRefreshBridge`、`SplitRotationReset`、`PortraitShadeProbe`。

### 修复 · 亮度条未盖玻璃

- `findSliderProgress` 三级回退：按名 `brightness_slider` → 按名 `slider`
  （本机为 `RelativeToggleSeekBar`）→ 递归找第一个 `ProgressBar` 后代。
- **关键坑**：本机上 `BrightnessSliderView` **自己**的 id 就是 `brightness_slider`，
  `View.findViewById` 会返回 `this` → 直接短路、拿不到内层 SeekBar，
  导致界面日志一直是 `brightness track NOT FOUND cls=BrightnessSliderView`。
  现在查找时会跳过 self，取到真正的滑块后再挂材质。

### 修复 · 清除按钮没有玻璃材质

- 旧的「亮度条配方」(`ur_dismiss`) 注释写着「默认关闭」，但 `urOn()` 默认值是 `1`，
  于是它在 `applyDismissGlass` 之后无条件执行，把刚挂好的官方玻璃又抹成
  `bg=#0DFFFFFF / blur=0` 的灰片（与当年 Toast 三套配方互相覆盖是同一类病）。
  改为**显式置 1 才跑**，默认关闭。
- `applyDismissGlass` 里的 `getDrawable(2131236940)` 改为按名解析
  `notification_heads_up_transparent_bg`，失败才回退旧值。

### 修复 · 横屏时钟（注入让位官方）

- **主人定调**：官方横屏本来就有自己的时钟时，我们的注入**不安装**。
  K80 Pro 的横屏官方 `@id/horizontal_date_time` 是 `GONE` → 才需要注入补位；
  而其它机型官方横屏时钟可见，再注入一个 → 两个时钟叠在一起（显示重叠）。
- 先按名解析 `@id/horizontal_date_time` 探官方状态：`VISIBLE` → 主动 `detach()`
  我们注入的实例并让位，日志打 `official horizontal clock is VISIBLE -> skip injection,
  yield to official`；拿不到官方实例时才走原注入逻辑。
- 顺带修掉注入路径上的一个真因：`MiuiClock.setClockMode(2)` 必须在 attach 之后调用，
  否则抛 `NullPointerException: ViewParent.getParent() on a null object`，
  mode 停在默认的 `1(date)` → 屏幕上显示「11月1日 周五」而不是时间。
  现在改为 attach 后 `post()` 再设一次，并把异常 cause 打进日志。

### 修复 · 像素标定不再写死

- `SplitClockInject`：`topMargin` 默认值由 `78px`（K80 Pro @3.75）改为
  `20.8dp × density`；`padStart` 由 `15px` 改为 `4dp`。有 prop 时仍优先用 prop 的 px。
- `SplitClipBoundsFix`：`sidePadding` 兜底由固定 `53` 改为按 density 推算（上限仍为宽度 1/4）。

### 说明

- 上述修改均为**兼容式**：新增按名解析，失败回退旧值，不删除原有逻辑。

---

## [2.2.0] - 2026-12-02

本版重点：**QS 磁贴图标染色链路全面修复** + **draw guard 功耗优化** + **前端精简**。

### 修复 · QS 磁贴图标染色

这一版把控制中心磁贴的图标染色问题从「看起来不太对」一路查到根因，
修掉了 7 个相互纠缠的 Bug。

| 现象 | 根因 | 修复 |
|---|---|---|
| 部分图标「暗淡、无规律」 | `setTint` 与 `setColorFilter` 是两套独立着色管线，同时开启时白色被二次混合压到 0.8 | 图标层只保留 `setColorFilter(白, SRC_IN)` |
| 关闭磁贴后背景变亮白 | 官方 `updateIcon` 对整层 `setTint`，而 `mIconColorDisabled` 被硬编码成纯白 `-1` | 改回官方灰 `#ff5c5d5e` |
| 关闭磁贴后蓝底残留 | 官方 `n=3` 结构里灰底与蓝底共存，蓝底不透明地盖住灰底 | 禁用态把多余中间层 `setAlpha(0)` |
| 关闭磁贴后透出壁纸橙 | 我们自己按 state 染色，与官方资源机制打架 | 背景层交还官方资源，只清残留状态 |
| **唯独振动磁贴图标发黑** | 振动图标层是满尺寸 `173x173`，按宽度判定被误判成背景层 | 层识别回归官方语义「最后一层 = 图标」 |
| 冷启动首帧个别图标不染白 | `mIcon` 未 inflate 好时直接放弃，之后永不重试 | 延迟重试（60ms × 8 次） |

**关键证据**：

- 官方 smali `MiuiQSIconViewImpl.smali` 636-648 确认层序：背景在前，图标永远在最后一层
- Frida 实测 7 种 LayerDrawable 结构，其中振动磁贴是唯一的「图标层满尺寸」特例
- 像素取样验证：启用态图标峰值 255 纯白，禁用态三图标亮度分布一致（p50 98/99/105）

### 修复 · 功耗

审查中发现并修复了一个**自激重绘循环**：

```
View.draw → guard → applyIconLayers → invalidate() → View.draw → ...
```

这会让 SystemUI 静止时也满帧重绘，持续耗电。

修法是加入「状态指纹」短路——指纹与上次相同就整帧跳过，零 `invalidate`。
指纹包含层对象 `identityHashCode` 与 drawable 引用，确保官方换对象时能感知。

**实测数据**：

| 场景 | 指标 | 数值 |
|---|---|---|
| 静止 45 秒 | 总渲染帧数 | 58 帧（≈1.3 fps） |
| 静止 45 秒 | 90th percentile | 11ms |
| QS 开合 4 次 | Janky frames | 0.41% |
| QS 开合 4 次 | 50th / 90th | 17ms / 19ms |

### 变更 · 前端

- **HUN 区块精简**：只保留通知权限检测
- **调试工具精简**：只保留「发送测试 HUN」与「发送测试 Toast」
- **HUN 修复常驻化**：横滑玻璃跟随、顶部留白两项改为常驻修复，
  不再受 `debug.*` 属性控制，避免「设成 0 后忘记改回」导致修复悄悄失效
- **Split Shade 标注**：「经典二合一」补上实验性功能说明
- **页面切换动画**：首页 / 调整页之间加淡入淡出 + 轻微横向位移
- **点按反馈对齐**：卡片补 `clip`，修复点击波纹溢出圆角

### 修复 · 前端

- **页面切换迟滞**：首页→调整方向明显卡顿（反方向正常）。
  原因是 `AnimatedContent` 默认 `SizeTransform` 逐帧重新测量整页，
  而调整页比首页高约 3 倍。将 `sizeAnimationSpec` 压成 `tween(0)` 后，
  90th percentile 降到 8ms。

### 修复 · 竖屏托盘

- `PortraitShadeProbe` v368/v385：通知行位置纠正、探针门控放宽
- `SplitRotationReset` v374~v387：竖屏 `mExpansionHeight` 残留纠偏系列

### 文档

新增 5 篇技术存档：

- `docs/FIXED_20261202_QS_TILE_ICON_COLOR.md` —— QS 磁贴染色完整实录
- `docs/FIXED_20261201_QS_TRAY_AND_PAD.md` —— 托盘与 pad 修复
- `docs/RESEARCH_20261201_VOLUME_SLIDER_GLASS.md` —— 音量滑块玻璃研究
- `docs/INVESTIGATION_20261129_EXPANSION_HEIGHT_AND_PAD.md` —— 展开高度调查
- `docs/CODE_REVIEW_20261201_REMADE.md` —— 代码复审

---

## [2.1.2] - 2026-11-25

### 修复

- 竖屏清除按钮消失
- 新增竖屏通知几何探针

---

## [2.1.1] - 2026-11-25

### 变更

- 包名迁移至 `io.github.mersand.hyperclassic`
- 补充 LSPosed 上架文档

> **升级注意**：包名变更后需要卸载旧版再安装，LSPosed 作用域需重新勾选。

---

## [2.1.0] - 2026-11-25

### 变更

- 界面重构：双页导航（首页 / 调整），改用 Compose + Miuix
- 新增模块图标（真实玻璃合成）
- HUN 双修复：玻璃跟随 + 顶部留白

### 修复

- AGP 9.1.0 的 `optimizeReleaseResources` 产不出资源的问题
  （在 `gradle.properties` 关闭该管线）

---

## [2.0] - 2026-11-24

### 新增

- 玻璃材质恢复：通知卡片、HUN、媒体卡片、通知内按钮、QS 磁贴、亮度条、Toast
- 横屏双列布局（split shade）移植
- 各区域独立开关

---

## 更早版本

v2.0 之前的迭代记录见 `docs/` 下的技术文档与 git 历史。
