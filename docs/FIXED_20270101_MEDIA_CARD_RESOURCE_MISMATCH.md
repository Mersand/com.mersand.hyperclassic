# FIXED_20270101_MEDIA_CARD_RESOURCE_MISMATCH.md

> **版本**：v2.3.1（2027-01-01）
> **测试机**：Redmi K20 Pro（1080×2340，density 440 / scale 2.75）
> **标定机**：Redmi K80 Pro（3200×1440，density 600 / scale 3.75）

## 现象

主人实测：**媒体通知卡片没有被玻璃覆盖，仍是纯色卡片**。

## 根因

与 v2.3.0 同源 —— 又一处写死的 SystemUI 资源编号在 K20 Pro 上错位。

| 写死值 | 本意（K80 Pro） | K20 Pro 上实际指向 |
|---|---|---|
| `0x7f08184c` (2131236940) | `notification_heads_up_transparent_bg` | `notification_media_fullaod_item_bg` |
| `0x7f071522` (2131170594) | 媒体圆角半径 dimen | `notification_main_column_padding_top`（0dp）|
| `0x7f081ccd` (2131238093) | `toast_frame_new` | 本机无此资源（正确为 `0x7f081cc3`）|
| `0x7f060bc6` / `0x7f060bc7` | `notification_element_blend_shade_color_1/2` | `shade_color_2` / `expand_button_pill_color` |
| `0x7f0c011c` / `0x7f0c011d` | `notification_element_blend_shade_mode_1/2` | 同族错位 |

### 关键证据

`applyMediaGlassMaterialFull85` 第一步「透明背景打底」：

```java
Drawable tb = ctx.getDrawable(0x7f08184c);   // 以为拿到透明 shape
```

`aapt2 dump resources` 显示 K20 Pro 上 `0x7f08184c` =
`drawable/notification_media_fullaod_item_bg`，其 XML 内含 `solid` 色
（0x1c1a1a 量级）→ 玻璃层下方被涂成深色实底，观感即「纯色卡片」。

媒体圆角那一处更隐蔽：`getDimension(2131170594)` 在本机拿到 0dp，
会把 24dp 兜底值覆盖成 0 → 圆角被抹成直角。

## 修法（兼容式）

全部遵循「按名解析 → 失败回退旧硬编码值」，新增开关沿用 `debug.hyperclassic.res_compat`。

- `ResCompat` 新增：
  - `transparentRoundBg(Resources/View/Context)` → `notification_heads_up_transparent_bg`
  - `toastFrameNew(Resources/View/Context)` → `toast_frame_new`
- `applyMediaGlassMaterialFull85`：透明背景改按名解析。
- 媒体圆角半径：按名解析 `miui_media_notification_radius`，
  取不到或值不合理（`<=0` / `>=400`）就用 `24dp`。
- `loadGlassParamsFromRes` / `lightGlassOverlay` / `blurOnly` 里的
  `notification_glass_params_normal`（array）改按名解析。
- `notification_element_blend_*`（color/integer）改按名解析。
- 所有 `getDrawable(2131236940)` 调用点（含 `NotificationBackgroundView.setCustomBackground` 路径）统一按名解析。

## 验证（本机 debug）

```
L16 media glass(material) #6 w=0 h=0
L37 media glass(material) #1 w=1002 h=509
L94 blend set (no outline override)
```

主人实机确认：**玻璃已生效**。

## 调试开关

| prop | 默认 | 作用 |
|---|---|---|
| `debug.hyperclassic.res_compat` | 1 | 0 = 全部退回旧硬编码编号（回滚手段）|
| `debug.hyperclassic.log` | 0（release） | 1 = 打开 INFO 级日志 |
