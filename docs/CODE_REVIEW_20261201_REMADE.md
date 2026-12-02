# 代码重审：功耗与 Hook 冲突（2026-12-01 重制版）

- **日期**：2026-12-01（基于 v391 当前代码）
- **说明**：原 `CODE_REVIEW_POWER_AND_HOOK_CONFLICTS_20261129.md` 已在工作区丢失，
  本文件基于**当前代码实际状态**重新审查，取代旧报告。
- **代码规模**：29,629 行 / 26 个 .java（`CcHooks.java` 独占 16,019 行）

---

## 零、先看结论

| 分类 | 项数 | 必须立即处理 |
|---|---|---|
| **P 功耗/性能** | 6 | 3 项 |
| **C Hook 冲突** | 5 | 2 项 |
| **R 可维护性** | 3 | 建议排期 |

**最高优先级三件事：**

1. **P1 `startParamWatcher` 300ms 永动线程**（无退出条件，常驻整个 SystemUI 生命周期）
2. **P2 `startRotationWatch` 200ms 永动线程**（同上）
3. **C1 `@id/big_time` 三方抢夺**（`ClockGlassP0` / `ClockGlassP1` / `PortraitClockStyle`）

---

## 一、P 系列：功耗 / 性能

### P1 【严重】`startParamWatcher` —— 300ms 永动线程

**位置**：`CcHooks.java` `startParamWatcher()`

```java
Thread th = new Thread(() -> {
    int lastVer = -1;
    while (true) {
        try {
            while (true) {
                Thread.sleep(300L);                      // ← 每 300ms 醒一次
                int cur = CcHooks.currentParamVersion();
                if (cur == lastVer) continue;            // 无变化也白醒
                ...
            }
        } catch (...) { }
    }
});
```

**问题：**

| 项 | 说明 |
|---|---|
| 唤醒频率 | 每 300ms，即 **200 次/分钟、12,000 次/小时** |
| 退出条件 | **无**。线程活到 SystemUI 进程结束 |
| 双重 while | 外层 `while(true)` 无任何作用，纯冗余 |
| 空转成本 | `currentParamVersion()` 每次要读 volatile 字段 + 比较 |
| 实际触发率 | 参数变化是低频事件（用户改设置时），99.9% 的唤醒都是白费 |

**修复方案（按优先级）：**

**方案 A（推荐）：改为事件驱动，彻底删掉轮询**

参数变更来自 `setprop`，可用 `OnSharedPreferenceChangeListener`
或直接在写参数的地方主动调用 `notifyParamChanged()`。

```java
// 删除整个 startParamWatcher
// 在参数写入路径（setProp 包装处）改为：
private static void onParamChanged(String key, String val) {
    PARAM_VERSION.incrementAndGet();
    MAIN_HANDLER.post(() -> applyParamToTargets(key, val));
}
```

**方案 B（折中）：保留线程但自适应退避**

```java
int sleepMs = 300;
while (!Thread.currentThread().isInterrupted()) {
    Thread.sleep(sleepMs);
    int cur = currentParamVersion();
    if (cur == lastVer) {
        // 连续 10 次无变化 → 退避到 2000ms
        sleepMs = Math.min(2000, sleepMs + 100);
        continue;
    }
    sleepMs = 300;   // 有变化 → 立刻恢复灵敏
    lastVer = cur;
    ...
}
```

**方案 C（最小改动）：只在有 target 时才轮询**

```java
while (true) {
    Thread.sleep(300L);
    if (PARAM_TARGETS.isEmpty()) continue;    // 无目标直接跳过
    ...
}
```

---

### P2 【严重】`startRotationWatch` —— 200ms 永动线程

**位置**：`SplitStateMigration.java` `startRotationWatch()`

```java
Thread th = new Thread(() -> {
    while (true) {
        try {
            Thread.sleep(200L);        // ← 每 200ms
            maybeMigrate();
        } catch (InterruptedException ie) {
            return;
        } catch (Throwable ignored) { }
    }
}, "HCSplitStateWatch");
th.setDaemon(true);
```

**问题：**

- 每 200ms 醒一次 = **18,000 次/小时**
- `maybeMigrate()` 内部第一件事就是 `CcHooks.diagnosticLandscapeNow()`，
  而它要读 `ActivityThread.getSystemContext().getResources().getConfiguration()`
  —— **一次反射 + 一次跨进程状态读**
- 方向变化是极低频事件（用户手动转屏），99.99% 唤醒都是白费

**修复方案：改为 hook `Configuration.onChanged` 或复用已有 hook**

代码注释里说「SystemUI 里配置变更分发路径有多条，逐个 hook 更难覆盖」——
但项目**已经** hook 了 `NSSL.onConfigurationChanged`（`SplitStackRefreshBridge`），
可以在那里顺带触发 `maybeMigrate()`，完全不需要独立线程。

```java
// 在 SplitStackRefreshBridge 已有的 onConfigurationChanged hook 里追加：
SplitStateMigration.onConfigurationChanged();
```

如果担心覆盖不全，退一步用 `DisplayListener`（系统级回调，零轮询）：

```java
DisplayManager dm = ctx.getSystemService(DisplayManager.class);
dm.registerDisplayListener(new DisplayManager.DisplayListener() {
    @Override public void onDisplayChanged(int displayId) {
        maybeMigrate();
    }
    // 其余方法空实现
}, handler);
```

---

### P3 【中】`startMediaLivePoll` —— 1000ms 主线程轮询

**位置**：`CcHooks.java` `startMediaLivePoll()`

```java
h.postDelayed(this, 1000L);
```

**当前状态**：已有 v78/v79/v80 优化——
- 无媒体视图时整轮跳过（`MEDIA_BG_GUARDED.isEmpty()` → 直接 return）
- 跳过正在动画的视图

**剩余问题：**

- 即使列表为空，**仍然每 1000ms 投递一次 Runnable 到主线程**
- 主线程投递本身有成本（消息队列操作 + Runnable 对象复用）
- 媒体卡片存在期间，每轮要做 `MEDIA_BG_GUARDED.keySet()` 拷贝 + 遍历 + `isAttachedToWindow` / `getWidth` / `getHeight` / `isViewAnimating` 多次调用

**修复方案：改为「有媒体时才启动，无媒体时停止」**

```java
// 媒体视图出现时
void onMediaViewAdded(View v) {
    MEDIA_BG_GUARDED.put(v, ...);
    startPollIfNeeded();
}

// 媒体视图移除时
void onMediaViewRemoved(View v) {
    MEDIA_BG_GUARDED.remove(v);
    if (MEDIA_BG_GUARDED.isEmpty()) {
        stopPoll();     // ★ 完全停止，不再投递
    }
}
```

---

### P4 【中】`SplitRotationReset` 多段延迟回调

**位置**：`SplitRotationReset.java`

```java
final long[] delays = {100L, 250L, 500L, 1000L, 1800L};   // 5 次
handler.postDelayed(() -> enforcePortraitConsistency(...), d);

handler.postDelayed(() -> refreshStack(..., "t1"), 32L);   // 2 次
handler.postDelayed(() -> refreshStack(..., "t2"), 120L);

handler.postDelayed(() -> restoreSnc(..., "t60"), 60L);    // 3 次
handler.postDelayed(() -> restoreSnc(..., "t160"), 160L);
handler.postDelayed(() -> restoreSnc(..., "t320"), 320L);
```

**问题：** 单次旋转触发 **10 次**延迟回调，每次都要走反射读字段。
这些是「覆盖官方多轮回写」的暴力做法，逻辑上合理但成本偏高。

**优化方向：**

- 把 `enforcePortraitConsistency` 的 5 次延迟合并为「2 次 + 自终止检查」：
  第 2 次执行后若状态已正确，后续不再执行
- `restoreSnc` 的 3 次可改为「在 `refreshStack` 内部串联」

**注意：不要盲目删除**。这些延迟是经过 v310/v377 实测校准的，
删多了会退回「官方回写覆盖」的老问题。建议**先加计数日志**确认哪几次是无效的。

---

### P5 【低】`diagnosticLandscapeNow()` 每帧 10+ 反射

**位置**：`CcHooks.diagnosticLandscapeNow()` → `isLandscapeStrict()`

被 13 个文件调用，其中 `NSSL.onLayout`（我的 v384 guard）、
`SplitLayoutBridge.onTouch` 都是**高频路径**。

**当前实现**：双源一致判定（`Display.getRotation` + `Resources.getConfiguration`）

**问题：** 每次调用要：
1. `ActivityThread.getSystemContext()` 反射
2. `.getResources()` 调用
3. `.getConfiguration()` 调用
4. `.orientation` 读字段
5. 再加 `Display.getRotation()` 一次

**修复方案：加 100ms 结果缓存**

```java
private static volatile boolean cachedLandscape;
private static volatile long cachedAt;

static boolean diagnosticLandscapeNow() {
    long now = SystemClock.uptimeMillis();
    if (now - cachedAt < 100L) return cachedLandscape;   // ★ 缓存命中
    cachedLandscape = isLandscapeStrict();
    cachedAt = now;
    return cachedLandscape;
}
```

**为什么 100ms 安全**：转屏本身有几百 ms 的过渡期，
100ms 的判定延迟不会导致状态错乱（而且现有代码已经用「双源一致」
把中间态一律判为竖屏，本来就是保守策略）。

---

### P6 【低】探针日志无上限

**位置**：多处 `L.always(...)` 带计数上限（大多 `n < 10/12/16/20`），
但 `PortraitShadeProbe` 是 `n < 20 || n % 20 == 0` —— **长跑会持续输出**。

**修复：** 生产版统一把探针默认关掉（`probe_portrait` 默认已经是 0 ✅），
但 `pad_source_probe` 默认是 **1**，建议改为 0。

---

## 二、C 系列：Hook 冲突

### C1 【严重】`@id/big_time` 三方抢夺

**三个模块都要动同一个 View：**

| 模块 | 手段 | 开关 |
|---|---|---|
| `PortraitClockStyle` | hook `applyStatusBarTypeface`，改 Typeface | `clock_style`（默认 1） |
| `ClockGlassP0` | **FrameLayout 原地包装** + 官方时钟设 INVISIBLE | `clock_p0`（默认 0） |
| `ClockGlassP1` | hook `TextView.onDraw`，在官方 View 上设玻璃参数 | `clock_p1_mode`（默认 0） |

**当前互斥机制：**

```java
// ClockGlassP0.maybeReplace()
int styleOn = propInt("debug.hyperclassic.local.clock_style", 0);
if (styleOn != 0) {
    L.always(TAG, "skip: clock_style=" + styleOn + " (请先 setprop clock_style 0)");
    return;
}
```

**问题：**

1. **只做了 P0 → PortraitClockStyle 的单向检查**
   P0 会检查 `clock_style`，但 `PortraitClockStyle` **不知道** P0 是否接管了 View。
   如果用户先开 P0 再开 `clock_style=1`，PortraitClockStyle 会去改一个
   **INVISIBLE 的官方时钟**的字体 —— 白费功夫，且 P0 的 GlassPaintView 不会跟着变。

2. **P0 与 P1 完全没有互斥检查**
   两者可以同时装。P1 hook `TextView.onDraw`，P0 把 View 包进 FrameLayout 并设 INVISIBLE
   → P1 的 onDraw hook 在 INVISIBLE 的 View 上仍会触发，重复消耗。

3. **P1 的 `isTarget()` 只按 id + parent 类名判断**
   ```java
   if (p.getClass().getName().contains("MiuiNotificationHeaderView")) return false;
   ```
   但 P0 包装后，parent 变成了 `GlassHost`（自定义 FrameLayout）
   → P1 会认为它是目标，继续处理被 P0 隐藏的 View。

**修复方案：建立统一的「时钟所有权」仲裁**

```java
// 新增 ClockOwnership.java
final class ClockOwnership {
    // 0 = 无主  1 = PortraitClockStyle  2 = ClockGlassP0  3 = ClockGlassP1
    private static volatile int owner = 0;

    static synchronized boolean claim(int who) {
        if (owner != 0 && owner != who) {
            L.always("HCClock", "claim denied: owner=" + owner + " requester=" + who);
            return false;
        }
        owner = who;
        return true;
    }

    static synchronized void release(int who) {
        if (owner == who) owner = 0;
    }

    static int owner() { return owner; }
}
```

三个模块安装时先 `claim()`，失败就跳过并记日志。

**优先级建议：**
- `PortraitClockStyle`（字体，已验收）→ 优先级 1
- `ClockGlassP1`（在官方 View 上设玻璃）→ 优先级 2
- `ClockGlassP0`（包装 View）→ 优先级 3（最激进，最后才允许）

---

### C2 【中】`PortraitShadeProbe.refreshPortraitStack` 与 `SplitRotationReset` 时序交叉

**问题：**

- `refreshPortraitStack` **默认开启**（`refreshRuntime()` 返回 true）
- 它会在 `NSSL.onLayout` 里调 `requestChildrenUpdate`
- 而 `SplitRotationReset` 的 onLayout guard（我的 v384/v387）也在同一 hook 里改 `eh`
- 两者都触发重新布局 → 可能互相干扰

**具体风险：**

```
SplitRotationReset.onLayout（proceed 前）
  → 改 eh = 1211
  → chain.proceed()  ← 官方布局开始

PortraitShadeProbe.onLayout（另一个 hook，优先级相同）
  → refreshPortraitStack()
    → requestChildrenUpdate()
    → 官方布局被打断，重新排布
```

**修复方案：明确执行顺序 + 互斥**

```java
// 1. 把 PortraitShadeProbe 的优先级明确设为 LOWEST（在 SplitRotationReset 之后）
// 2. refreshPortraitStack 增加「eh 修复刚发生过」的跳过条件

private static long lastEhFixAt;   // SplitRotationReset 修复时更新

// refreshPortraitStack 里
if (SystemClock.uptimeMillis() - lastEhFixAt < 200L) {
    return;   // 刚修过 eh，让这一帧走完
}
```

---

### C3 【中】`SplitForceFlag` hook `Resources.getBoolean` 的全局影响

**位置**：`SplitForceFlag.java`

```java
// 强制 shouldUseSplitNotificationShade 返回 true
```

**问题：** `Resources.getBoolean(int)` 是**极其底层**的方法，
SystemUI 里任何地方读任何 boolean 资源都会经过它。

**当前已有保护：**

```java
int id;
try {
    Object a0 = chain.getArg(0);
    if (!(a0 instanceof Number)) return chain.proceed();
    ...
}
```

**风险点：**

- 资源 ID 过滤是否覆盖了 `shouldUseSplitNotificationShade` 的**所有**引用方式？
- `mSplitShadeEnabled` 在竖屏下也被强制为 true → 需要靠各模块自己加竖屏门控

**建议：** 保留现状（已有快路径过滤），但要**审计所有读 `mSplitShadeEnabled` 的地方**，
确保每处都有 `diagnosticLandscapeNow()` 门控。

---

### C4 【低】`StackViewGuard` 与 `SplitRotationReset` 都动 `setStackY`

**位置：** `StackViewGuard` hook `setStackY/setStackScale`

**风险：** 两者可能对同一行做不同的 translation 调整。

**建议：** 加一个 `ThreadLocal` 标记区分调用来源，避免同一帧重复调整。

---

### C5 【低】探针类之间互相读取彼此写入的状态

`PortraitShadeProbe` / `SplitStackRefreshBridge` / `HunProbe` 都读
`AmbientState.mTopPadding` / `mStackY` / `mScrollY`。

**风险：** 如果其中一个模块修改了这些值，探针会记录到「修改后」的值，
导致日志误导（历史上已经踩过：`pad=1400` 一度被认为是官方写的，
实际是自己的 guard 改的）。

**建议：** 探针只读，且在被其他模块修改时打印标记。

---

## 三、R 系列：可维护性

### R1 【严重】`CcHooks.java` 16,019 行

单文件占全项目 **54%**。里面至少有 17 个独立职责（L0~L17 各层）。

**建议拆分：**

```
CcHooks.java（只保留 install 编排 + 共享工具，目标 < 800 行）
├── hooks/GlassHooks.java          玻璃参数链（L17/L47/L4）
├── hooks/MediaHooks.java          媒体卡片（L37/L44/L79）
├── hooks/ToastHooks.java          Toast 玻璃（L44）
├── hooks/ParamWatcher.java        参数监视（P1 的修复目标）
└── hooks/Diagnostics.java         探针统一管理
```

### R2 【中】探针代码混在生产代码里

`PortraitShadeProbe` 905 行、`HunProbe` 712 行、`ViewGlassProbe` 42 行 ——
全部是调试用，但编译进 release。

**建议：** 用 `BuildConfig.DEBUG` 或独立 flavor 隔离。

### R3 【中】大量「魔法数字」

```java
if (eh >= sw * 0.85f && eh < sh * 0.6f)     // 0.85 / 0.6 从哪来？
if (Math.round(sh * 0.378f))                 // 0.378 是 1211/3200
if (n < 10 || n % 20 == 0)
```

**建议：** 提取到 `Geometry.java` 常量类，每个都带注释说明来源。

---

## 四、执行顺序建议

### 第一阶段（低风险、立竿见影）

1. **P5** `diagnosticLandscapeNow` 加 100ms 缓存 —— 改动小、收益大（13 处调用点全受益）
2. **P1 方案 C** `startParamWatcher` 加 `PARAM_TARGETS.isEmpty()` 短路
3. **P6** `pad_source_probe` 默认改 0

### 第二阶段（需要测试验证）

4. **P2** `startRotationWatch` 改为 `DisplayListener`（或复用已有 hook）
5. **P3** `startMediaLivePoll` 改为按需启停
6. **C2** `refreshPortraitStack` 加 eh 修复跳过窗口

### 第三阶段（结构调整）

7. **C1** 建立 `ClockOwnership` 仲裁
8. **R1** 拆分 `CcHooks.java`
9. **R2/R3** 探针隔离 + 常量提取

### 不要碰

- `SplitRotationReset` 的多段延迟（P4）—— 除非先加日志确认无效
- `SplitForceFlag`（C3）—— 工作正常，改错风险高
- 任何 `diagnosticLandscapeNow` 的**判定逻辑**（双源一致是血泪教训）

---

## 五、与已修复问题的关系

本次重审**不涉及**刚刚修好的六个症状（见 `FIXED_20261201_QS_TRAY_AND_PAD.md`）：

| 已修症状 | 相关代码 | 重审建议 |
|---|---|---|
| 通知盖在 QS 下方 | `frac read guard` | 保持不动 |
| 托盘大磁贴小 | 同上 | 保持不动 |
| 触摸失效 | 同上 | 保持不动 |
| 下拉直接完整托盘 | `min repair` | 保持不动 |
| 横屏下拉闪烁 | 静止 250ms 判据 | 保持不动 |
| 横屏上滑后转竖屏 | `NSSL SCROLL RESET` | 保持不动 |

**重审时严禁改动这六个修复点。**