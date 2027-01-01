# HyperClassic v2.3.1

**发布日期**：2027-01-01
**适用系统**：HyperOS 4 / Android 17（minSdk 33，targetSdk 36）
**框架要求**：LSPosed（libxposed API 102）

---

## 本次重点：媒体通知卡片材质修复

v2.3.0 修完亮度条 / 清除按钮 / 横屏时钟之后，媒体通知卡片仍是**纯色**。
追下去发现是同一类病：又一批写死的 SystemUI 资源编号在非标定机型上错位。

### 已修复

| 现象 | 根因 | 修复 |
|---|---|---|
| 媒体通知卡片是纯色，没有玻璃 | 透明打底用了写死的 `0x7f08184c`，在 K20 Pro 上指向 `notification_media_fullaod_item_bg`（带 solid 色的实心 shape） | 改按名解析 `notification_heads_up_transparent_bg` |
| 媒体卡片圆角变成直角 | 圆角 dimen 写死 `0x7f071522`，本机是 `notification_main_column_padding_top`（0dp），把 24dp 兜底值覆盖成 0 | 按名解析 `miui_media_notification_radius`，取不到或值不合理用 24dp |
| Toast 背景取不到官方 drawable | `toast_frame_new` 写死 `0x7f081ccd`，本机无此资源（正确 `0x7f081cc3`） | 按名解析 `toast_frame_new` |
| 通知/Tile 混合色偏色 | `notification_element_blend_*` 的 color/integer 编号整体错位 | 全部按名解析 |
| 玻璃参数数组 | `notification_glass_params_normal` 写死编号 | 按名解析（失败回退旧值） |

### 兼容性

所有改动沿用「**按名解析 → 失败回退旧硬编码值**」，标定机型行为不变。
一键回滚：`setprop debug.hyperclassic.res_compat 0`。

### 验证（本机实测）

```
L16 media glass(material) #6 w=1002 h=509
L37 media glass(material) #1 w=1002 h=509
L94 blend set (no outline override)
```

主人实机确认：**玻璃已生效**。

---

## 详细技术记录

见 `docs/FIXED_20270101_MEDIA_CARD_RESOURCE_MISMATCH.md`。

## 产物

`HyperClassic-2.3.1.apk`（24 MB，arsc / manifest 完整，entries 139）。