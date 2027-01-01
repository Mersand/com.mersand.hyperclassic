# FIXED_20270101_RESOURCES_CROSS_DEVICE.md

> **版本**：v2.3.0（2027-01-01）
> **测试机**：Redmi K20 Pro（1080×2340，density 440 / scale 2.75，HyperOS 4 / Android 17，
> SystemUI 17.03.260226.r）
> **标定机**：Redmi K80 Pro（3200×1440，density 600 / scale 3.75）

## 一句话

v2.2.0 把 SystemUI 的资源 ID 和像素标定值写死了，换机型就整体错位。
本版加了一层**按资源名解析、失败回退旧值**的兼容层（`ResCompat`），
并修掉亮度条 / 清除按钮 / 横屏时钟三处实机问题。

## 一、根因：资源 ID 全量硬编码失配

两个 SystemUI 构建的资源表编号是**整体偏移**的，同一个数字指向完全不同的控件。
本次从本机 `MiuiSystemUI.apk` 用 `aapt2 dump resources` 拿到完整资源表
（122008 行）逐条核对：

| 写死值 | K80 Pro 含义 | K20 Pro 上实际指向 | 本机正确值 |
|---|---|---|---|
| `0x7f0b0b02` | `id/brightness_slider` | `id/snap` | `0x7f0b01dd` |
| `0x7f0b0987` | `id/qs_content` | `id/qs_expand_indicator` | `0x7f0b097b` |
| `0x7f0b0994` | `id/qs_footer` | `id/qs_icon_tag` | `0x7f0b0988` |
| `0x7f0b0999` | `id/qs_frame` | `id/quadInOut` | `0x7f0b098d` |
| `0x7f0b0877` | `id/notification_stack_scroller` | `id/notification_text` | `0x7f0b0876` |
| `0x7f0b099d` | `id/qs_header_view` | `id/quartOut` | `0x7f0b0991` |
| `0x7f0b0858` | `id/normal_notification_header_view` | `id/normal_privacy_container` | `0x7f0b0857` |
| `0x7f0b0866` | `id/notification_dismiss_view` | `id/notification_focus_overlay` | `0x7f0b0865` |
| `0x7f0b0ac8` | `id/shade_header_container` | `id/shortcut` | `0x7f0b0abc` |
| `0x7f0b0ad3` | `id/shared_notification_container` | `id/showHome` | `0x7f0b0ac7` |
| `0x7f0b09a6` | `id/quick_settings_background` | `id/radio` | `0x7f0b09a0` |
| `0x7f08184c` (drawable) | `notification_heads_up_transparent_bg` | `notification_media_fullaod_item_bg` | `0x7f081848` |

## 二、ResCompat：兼容式改法

```java
static int resolve(Resources res, String type, String name, int fallback)
```

- 用 `Resources.getIdentifier(name, type, "com.android.systemui")` **按名解析**。
- 解析成功 → 用解析值；解析失败 → **回退原硬编码值**（K80 Pro 行为不变）。
- 结果按 `type|name` 缓存进 `ConcurrentHashMap`，热路径就是一次 map get。
- 一键回滚：`debug.hyperclassic.res_compat=0` → 全部退回旧硬编码值。

调用点全部改为「按名解析 + 旧值兜底」，并且 `findViewById` 两者都试：

- `CcHooks`：亮度条 / `qs_content` / `qs_footer`
- `SplitLayoutBridge`：6 个 id（qs_frame / nssl / qs_header / notif_header / dismiss / shade_header）
- `SplitTopAlignBridge`、`SplitStackRefreshBridge`、`SplitRotationReset`、`PortraitShadeProbe`

## 三、亮度条未盖玻璃

级联定位到 THREE 层 fallback：

1. 按名 `brightness_slider`
2. 按名 `slider`（本机 = `RelativeToggleSeekBar`，继承链
   `RelativeToggleSeekBar → ToggleSeekBar → SeekBar`（ProgressBar 子类））
3. 递归找第一个 `ProgressBar` 后代

**关键坑**：本机上 `BrightnessSliderView` **自己**的 id 就是 `brightness_slider`，
`View.findViewById` 会返回 `this` → 直接短路，永远拿不到内层 SeekBar。
实机日志一直是：

```
L19 brightness track NOT FOUND cls=BrightnessSliderView
```

加上 `f != slider` 的 self 跳过之后，日志变为：

```
L19 slider glass applied mode=2 size=1002x110
L19 brightness track tinted cls=BrightnessSliderView
```

## 四、清除按钮没有玻璃材质

日志实证（同一次 inflate 内，紧挨着的两行）：

```
Dismiss glass applied 143x143 blur=80 blend=ff818181/107
L5 dismiss UR UR applied size=143x143 bg=#0DFFFFFF blend=#40FFFFFF blur=0 radius=72
```

`applyDismissGlass` 刚挂好官方玻璃，紧接着「旧的亮度条配方」`ur_dismiss`
又把它抹成了 `bg=#0DFFFFFF / blur=0` 的灰片。

**根因**：`ur_dismiss` 的注释写着「默认关闭」，但 `urOn()` 的默认值是 `"1"`，
所以它**无条件执行**。（这与 v143 修过的 Toast 三套配方互相覆盖是同一类病。）

**修法**：改成 `"1".equals(getProp("debug.hyperclassic.ur_dismiss", "0"))` —— 显式置 1 才跑。
同时 `applyDismissGlass` 里的 `getDrawable(2131236940)` 改为按名解析
`notification_heads_up_transparent_bg`，失败才回退旧值。

## 五、横屏时钟：注入让位官方

**主人定调**：「比起去改官方的，应该做成确认官方在横屏有时钟时我们的注入就不安装。
在 K80 Pro 上注入是因为横屏缺元素。」

- K80 Pro：官方 `@id/horizontal_date_time` 是 `GONE` → 需要注入补位。
- 本机：官方 `@id/horizontal_date_time` 是 `VISIBLE`（`MiuiClock`）→ 再注入一个就是重叠。

实现：在 `ensureClock` 开头按名解析 `@id/horizontal_date_time` 探官方状态，
`VISIBLE` 就 `detach()` 我们的实例并直接返回：

```
official horizontal_date_time = vis=0 0x0 cls=MiuiClock
official horizontal clock is VISIBLE -> skip injection, yield to official
```

顺带修掉注入路径上的一个真因（对 K80 Pro 也有意义）：
`MiuiClock.setClockMode(2)` 必须在 **attach 之后** 调用，否则抛

```
NullPointerException: Attempt to invoke interface method
'android.view.ViewParent android.view.ViewParent.getParent()' on a null object reference
```

于是 mode 停在默认的 `1(date)` → 屏幕上显示「11月1日 周五」而不是时间。
现在改成 attach 后 `post()` 再设一次，并把异常 cause 打进日志。

## 六、像素标定不再写死

| 位置 | 原值（K80 Pro @3.75） | 现默认值 |
|---|---|---|
| `SplitClockInject.topMarginPx` | `78` px | `20.8dp × density` |
| `SplitClockInject.padStartPx` | `15` px | `4dp` |
| `SplitClipBoundsFix` sidePadding 兜底 | `53` | 按 density 推算（上限宽 1/4） |

有对应 prop 时仍优先用 prop 的 px 值，热调能力不变。

## 七、验证记录（release 2.3.0，本机）

```
install result: L1(isGlass)=true ... L35(dismiss)=true ...
L19 slider glass applied mode=2 size=1157x110
L19 slider glass applied mode=2 size=1002x110
L19 brightness track tinted cls=BrightnessSliderView
Dismiss glass applied 143x143 blur=80 blend=ff818181/107
official horizontal_date_time = vis=0 0x0 cls=MiuiClock
official horizontal clock is VISIBLE -> skip injection, yield to official
```

产物自检：`arsc: True | manifest: True | entries: 139`。

## 八、调试开关（新增/相关）

| prop | 默认 | 作用 |
|---|---|---|
| `debug.hyperclassic.res_compat` | 1 | 0 = 全部退回旧硬编码 id |
| `debug.hyperclassic.ur_dismiss` | 0 | 1 = 启用旧亮度条配方覆盖清除按钮（不推荐） |
| `debug.hyperclassic.log` | 0（release） | 1 = 打开 INFO 级日志 |
| `debug.hyperclassic.qs_dump` | 0 | 1 = dump 视图树（会令 L19 只 dump 不应用，测完记得置回 0） |
