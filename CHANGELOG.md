# 更新日志

本文件记录 HyperClassic 的所有版本变更。

格式参考 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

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
