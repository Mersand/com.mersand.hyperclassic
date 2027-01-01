# RESEARCH_20261204_BLUR_VS_GLASS

> 子代理 blur-style-research 产出（2026-12-04），Coding酱落盘。
> 证据来源：hyperos4_sysui_decode smali/res 全量对照 + CcHooks.java。

## 1. BlurEffect 与 GlassEffect 逐 API 对照

### 1.1 NotificationRowBlurEffect.apply(row, context) —— 官方磨砂的完整序列

| 顺序 | API/操作 | 参数/资源 |
|---|---|---|
| 1 | `NotificationUtil.updateRowBackgroundForEffect(row)` | 行背景状态机前置 |
| 2 | `context.getDrawable(0x7f08184c)` | `notification_heads_up_transparent_bg`（全圆角透明 shape） |
| 3-6 | 取 blend 资源 | `0x7f060bc6`(shade_color_1) / `0x7f0c011c`(mode_1=107) / `0x7f060bc7`(shade_color_2) / `0x7f0c011d`(mode_2=106) |
| 7 | `injector.getBackgroundNormal()` | 目标 = NotificationBackgroundView |
| 8 | `MiGlassCompat.setMiViewMaterialTypeCompat(0, bg)` | **显式关玻璃** |
| 9 | `bg.setCustomBackground(drawable)` | 透明底板 |
| 10 | 计算 animFlag | expandedParamsUpdating/animatingMiniWindowEnter/isGroupExpansionChanging |
| 11 | `NotificationUtil.applyElementViewBlend(ctx, bg, animFlag, c1, m1, c2, m2, false)` | 核心 |

**未调用**：setMiGlassCompat、setMiBackgroundBlurRadiusCompat、setMiBackgroundBlurModeCompat、setPassWindowBlurEnabledCompat、setMiGlassBlurRadius。

### 1.2 NotificationRowGlassEffect.apply —— 玻璃 = 磨砂基底 + 两步

| 顺序 | API |
|---|---|
| 1 | `NotificationRowBlurEffect.INSTANCE.apply(row, ctx)` ← **玻璃建立在磨砂之上** |
| 2 | 读 `notification_glass_params_normal`(0x7f0300ce) → float[42] |
| 3 | `setMiGlassCompat(bg, 42项)` |
| 4 | `setMiViewMaterialTypeCompat(1, bg)` |

**关键差异**：玻璃只是磨砂 + 42项配方 + materialType=1，无其他额外步骤。

### 1.3 clear() 对照

| 类 | clear |
|---|---|
| BlurEffect | `setMiViewBlurModeCompat(0)` + `clearMiBackgroundBlendColorCompat` |
| GlassEffect | 同上 + `setMiGlassCompat(bg, 42个0)` + `setMiViewMaterialTypeCompat(0)` |

### 1.4 各场景 BlurEffect 共性

- Keyguard/HeadsUp/Focus/MediaView：同构，资源各不相同（keyguard_*/headsUp_*/focus_*/media）
- DismissView：不走 applyElementViewBlend，直接 viewBlurMode(1) + blend
- ModalDialog：viewBlurMode + applyElementViewBlend

## 2. applyElementViewBlend 语义

```
8-arg: (Context, View, animFlag, color1, mode1, color2, mode2, lastBool)
5-arg 核心: (Context, View, animFlag, int[] colors, lastBool)
```

5-arg 核心行为：
1. null 检查
2. `MiBlurCompat.getBackgroundBlurOpened(ctx)` ← **全局模糊开关门控**，关了直接 return
3. `setRoundRect(view, animFlag, lastBool)`（NotificationBackgroundView 走专用 Injector.updateBackgroundOutline，其他 View new NotificationUtil$1）
4. `setMiViewBlurModeCompat(1, view)`
5. `clearMiBackgroundBlendColorCompat(view)`
6. `setMiBackgroundBlendColors$default(view, int[])`

**没有** bgBlurRadius/bgBlurMode/passWindowBlur/glass。

## 3. 深浅色资源值（shade 场景）

| 资源 | values | values-night |
|---|---|---|
| shade_color_1 | `#ff818181` | `#ff737373` |
| shade_color_2 | `#ffb3ff00` | `#ff128f00` |
| mode_1 / mode_2 | 107 / 106 | 同 |

keyguard: `#ff919191/#ff777777`、`#ffbdfa00/#ff155900`
headsUp: `#ff919191/#ff777777`、`#ffccfa00/#ff1a7300`

## 4. 官方模糊的视觉构成

| 层 | API | BlurEffect 设 | GlassEffect 设 |
|---|---|---|---|
| 全局门控 | getBackgroundBlurOpened | ✓ | 间接 |
| view blur | setMiViewBlurModeCompat(1) | ✓ | 继承 |
| blend 色 | setMiBackgroundBlendColors | ✓ | 继承 |
| 形状 | setRoundRect/Injector.updateBackgroundOutline | ✓ | 继承 |
| 底板 | setCustomBackground(透明圆角) | ✓ | 继承 |
| 玻璃 | setMiGlassCompat(42) + materialType(1) | ✗ | ✓ |
| 磨砂链 | bgBlurRadius/bgBlurMode/passWindowBlur | ✗ | ✗ |

## 5. 模块现状 vs 官方（关键差距）

- `applyUnifiedGlass` / `applyQSTray` / `applyBlurScaleOnly` 大量使用 **bgBlurRadius/bgBlurMode/passWindowBlur** —— 这是「磨砂窗口模糊」链路，**官方通知行根本不用**
- 官方模糊 = view blur mode + blend + roundRect 三件套，全部由 `applyElementViewBlend` 一次完成
- 模块混用两套链路 → 这是「QS 与通知不一致」的官方机制根源

## 6. 第一版失败原因（官方机制解释）

1. **场景资源分裂**：shade/keyguard/headsUp/focus/media 各有独立 blend 资源，硬编码一套必然深浅色错
2. **链路混淆**：官方 blur 无 bgBlurRadius/passWindowBlur；模块托盘用了 → 出来的是窗口磨砂不是元素模糊
3. **托盘与通知行不是同一渲染对象**：托盘无官方 BlurEffect 对应物
4. **玻璃残留**：materialType 冲突导致半玻璃半模糊
5. **深浅色缓存**：资源必须运行时取值，不能缓存静态字段

## 7. 「官方磨砂 + 描边」正确实现清单

S1 定位目标 View → S2 updateRowBackgroundForEffect（通知行）→ S3 透明圆角底板 → S4 **按场景选 blend 资源** → S5 animFlag → S6 `applyElementViewBlend`（一次完成全部模糊基底）→ S7 不碰玻璃 → S8 描边作为独立层叠加（圆角跟 outline）→ S9 深浅色重取资源重套 → S10 clear 干净回退

**禁止**：setMiGlassCompat / materialType 1 / bgBlurRadius / bgBlurMode / passWindowBlur / 硬编码颜色 / 缓存资源值。

## 8. 对当前「材质跟随」bug 的直接解释

- **通知文字白**：L24/L25 等文字强制 hook 不受 enableGlass 门控
- **QS/亮度条不跟随**：L19/L21/L26 走 prop 独立控制，完全没接 material_style 判定
- **修复方向**：所有视觉 hook 的入口统一查 `readSecureInt("material_style", -1)`，磨砂(0)时 QS/亮度条也回归官方；描边叠加层在官方磨砂基底上实现（S8）
