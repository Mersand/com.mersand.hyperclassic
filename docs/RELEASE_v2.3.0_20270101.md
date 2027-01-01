# HyperClassic v2.3.0

**发布日期**：2027-01-01
**适用系统**：HyperOS 4 / Android 17（minSdk 33，targetSdk 36）
**框架要求**：LSPosed（libxposed API 102）

---

## 本次重点：跨机型兼容（资源名解析）

v2.2.0 把 SystemUI 的 View id / drawable id 和像素标定值全部写死了，
这些数值是在 **Redmi K80 Pro（3200×1440 / density 600）** 上标定的。
换到 **Redmi K20 Pro（1080×2340 / density 440）** 上实测，资源表整体偏移，
同一个数字指向了完全不同的控件 —— 于是亮度条没玻璃、横屏元素错位。

本版新增 `ResCompat`：**按资源名解析，失败回退旧硬编码值**。
标定机型行为与 v2.2.0 完全一致，其它机型也能拿到正确的 View。

### 已修复

| 现象 | 根因 | 修复 |
|---|---|---|
| 亮度条没有玻璃材质 | 写死的 `brightness_slider` 编号在本机指向 `id/snap`；改按名解析后又踩 `findViewById` 返回 `this` 的短路坑 | `findSliderProgress` 三级回退（名 → `slider` → 递归 ProgressBar），并跳过 self |
| 横屏元素错位 / 通知顶到状态栏 / 清除按钮位置错误 | `qs_frame` / `nssl` / `qs_header` / `notif_header` / `dismiss` / `shade_header` / `shared_notification_container` / `quick_settings_background` 全部编号失配 | 全部改按名解析，解析失败回退旧值 |
| 清除按钮没有玻璃 | 旧亮度条配方 `ur_dismiss` 号称「默认关闭」但默认值是 1，在官方玻璃之后又抹一层灰片 | 改为显式置 1 才执行；drawable 也改按名解析 |
| 横屏时钟显示重叠 | 本机官方 `@id/horizontal_date_time` 本来就可见，我们仍再注入一个 | 先探官方状态，`VISIBLE` 就主动让位不注入（K80 Pro 是 GONE，行为不变） |
| 注入时钟显示日期而非时间 | `MiuiClock.setClockMode(2)` 未 attach 时抛 NPE，mode 停在 date | attach 后 `post()` 再设，并把异常 cause 打进日志 |

### 关键证据（本机实测）

```
L19 slider glass applied mode=2 size=1002x110
L19 brightness track tinted cls=BrightnessSliderView
Dismiss glass applied 143x143 blur=80 blend=ff818181/107
official horizontal_date_time = vis=0 0x0 cls=MiuiClock
official horizontal clock is VISIBLE -> skip injection, yield to official
```

### 一键回滚

`setprop debug.hyperclassic.res_compat 0` → 全部退回旧硬编码编号。

---

## 详细技术记录

见 `docs/FIXED_20270101_RESOURCES_CROSS_DEVICE.md`（含完整资源编号对照表）。

## 产物

`HyperClassic-release.apk`（24 MB，arsc / manifest 完整，entries 139）。
