# 存档：竖屏 QS 托盘异常全链路修复记录

- **日期**：2026-12-01
- **版本区间**：v376 → v390
- **设备**：Redmi K80 Pro（HyperOS 4 / Android 17），竖屏 1440×3200 / 横屏 3200×1440
- **状态**：三个主要症状已修复 ✅

---

## 一、最终成果

| 症状 | 状态 | 修复手段 |
|---|---|---|
| 通知盖在 QS 托盘下方 | ✅ 已修复 | `frac read guard` 读时归位 |
| QS 托盘扩大但磁贴按紧凑计 | ✅ 已修复 | 同上（同源问题） |
| 通知触摸失效 | ✅ 已修复 | 同上（几何恢复后触摸区域自然归位） |
| 竖屏下拉直接出现完整托盘 | ✅ 已修复 | `min=0` 三级兜底修复 |
| 横屏下拉闪烁 | ✅ 已修复 | 时间维度判据（静止 ≥250ms） |
| 横屏上滑后转竖屏通知跑出屏幕 | ✅ 已修复 | `NSSL SCROLL RESET`（v391） |

---

## 二、核心数据链路（已闭环验证）

### 2.1 pad 的真实计算链

```
getTopPadding()
  → calculateNotificationsTopPadding(frac, isExpanding, keyguardPadding)
    → QS 已展开分支：
        lerp(keyguardPadding, mMaxExpansionHeight, computeExpansionFraction())

computeExpansionFraction() = (mExpansionHeight - mMinExpansionHeight)
                           / (mMaxExpansionHeight - mMinExpansionHeight)
```

### 2.2 实测校准值（竖屏）

| 字段 | 值 | 含义 |
|---|---|---|
| `mQuickQsHeaderHeight` | 161 | 紧凑态 header 高度 |
| `mMinExpansionHeight` | 1211 | 紧凑态最小高度（≈0.378H） |
| `mMaxExpansionHeight` | 2038 | 完整展开高度 |
| `mExpansionHeight` | 1211 / 2038 | 当前展开高度 |
| `keyguardPadding` | 1787 | 锁屏 padding（min=0 时 pad 会变成它） |
| 横屏残留典型值 | **1400** | = 1440 - 40 |

### 2.3 验算（异常帧）

```
pad=1400  qsH=1400  qsFrac=0.23

(1400 - 1211) / (2038 - 1211) = 189 / 827 = 0.2286 ≈ 0.23  ✓
```

→ **整条链自洽，唯一错的量就是 `mExpansionHeight` 本身。**

---

## 三、`mExpansionHeight` 的全部写入点（smali 全库确认 4 处）

| # | 位置 | 写入值 | 是否可能写 1400 |
|---|---|---|---|
| ① | `NPVC$ShadeLayoutChangeListener:116` | `mMaxExpansionHeight`（2038） | ❌ |
| ② | `QSC.onHeightChanged:4085` | `mMaxExpansionHeight`（2038） | ❌ |
| ③ | `QSC.setExpansionHeight:4827` | 传入参数 | ⚠️ 会，但只在动画里 |
| ④ | `QSC.updateMinHeight:6227` | `mMinExpansionHeight`（min 为 0 时写 0） | ⚠️ 见下 |

### ③ 的真相（v390 才抓到）

```
SETEH 1504 #2 from:
    @ android.net.Zountmp#setExpansionHeight
    @ QSC$$ExternalSyntheticLambda1#onAnimationUpdate
    @ android.animation.Animator$AnimatorCaller#lambda$static$4
```

**这是官方展开动画**，每帧把 eh 从 1211 推到 2038，途中必然经过 1224~1920。
→ 这解释了为什么 `SETEH` 探针在 v383 一次没抓到（当时判据是 `v ∈ [1224,1920]` 但只在「非动画」时才会想抓，而动画是唯一会写这个区间的来源）。

### ④ 的真相

```smali
.method public final updateMinHeight()V
    iget v0, p0, QSC;->mMinExpansionHeight:I     # v0 = 旧 min

    iget-object v1, p0, QSC;->mQs:Lcom/android/systemui/plugins/qs/QS;
    invoke-interface {v1}, QS;->getQsMinExpansionHeight()I
    move-result v1
    iput v1, p0, QSC;->mMinExpansionHeight:I

    # 关键：eh == 旧 min 时，把 eh 一起改成新 min
    iget v1, p0, QSC;->mExpansionHeight:F
    cmpl-float v0, v1, v0
    if-nez v0, :cond_2
    iget v0, p0, QSC;->mMinExpansionHeight:I
    int-to-float v0, v0
    iput v0, p0, QSC;->mExpansionHeight:F
```

**但实测 `MINH GUARD` 从未触发** —— 说明 `getQsMinExpansionHeight()` 返回的是 1211 而非 1400。
→ 这条路不是 1400 的来源，已排除。

---

## 四、`mMinExpansionHeight = 0` 的合法场景（重要！）

```smali
.method public final updateMinHeight()V
    iget v1, p0, QSC;->mBarState:I
    if-eq v1, 0x1, :cond_1        # barState == 1 (KEYGUARD)
    iget-boolean v1, p0, QSC;->mSplitShadeEnabled:Z
    if-eqz v1, :cond_0            # splitShade == true
    :goto_0
    const/4 v1, 0x0
    iput v1, p0, QSC;->mMinExpansionHeight:I    # ★ 直接清 0（合法）
```

**结论：`barState==1`（锁屏）或 `splitShade==true` 时，`min=0` 是官方的正确行为，不能改！**

### 踩过的坑

v387 直接 `eh = min`，`min=0` 时把 eh 也写成 0：

```
mExpansionHeight    = 0.0
mMinExpansionHeight = 0
mTopPadding         = 1787    ← pad = lerp(1787, 2038, 0) = 1787
```

**表现：竖屏下拉直接出现完整展开的 QS 托盘。**

---

## 五、判据演进史（关键教训）

### 5.1 为什么「绝对量级带」注定失败

```
正常展开动画：1211 → 2038，必然经过 1224 ~ 1920
横屏残留值：  1400，正好落在该区间内
```

**值域完全重叠，只看数值永远分不开。**

### 5.2 判据演进

| 版本 | 判据 | 结果 |
|---|---|---|
| v376 | `frac > 0.05` 守卫 | ❌ 挡住 frac=1.0，一次未执行 |
| v378 | 面板展开度 | ❌ 记成 2038，完整空托盘闪现 |
| v379 | 依赖 `mMinExpansionHeight` | ❌ min=0 时提前 return |
| v380 | `eh ∈ [0.85W, 0.6H]` | ⚠️ 生效但每帧拉锯 |
| v384 | 连续 3 帧稳定 | ⚠️ 仍偏晚，动画跳变 |
| v387 | 变化幅度 >100px 即动手 | ❌ **动画每帧变 60~80px，全部误伤** |
| **v390** | **同值静止 ≥250ms** | ✅ **正确** |

### 5.3 最终判据（v390）

```java
// 残留：同一个值静止挂着（实测持续数秒）
// 动画：值每帧都在变（60~80px/帧），计时永远被重置
if (Math.abs(eh - ehObserved) < 2f) {
    // 保持起始时刻
} else {
    ehObserved = eh;
    ehObservedAt = now;
}
boolean still = (now - ehObservedAt) >= 250;
if (!still) return;
```

---

## 六、最终实现（三层防线）

### 6.1 第一层：`frac read guard`（核心）

```java
hook QSC.computeExpansionFraction() {
    eh = mExpansionHeight;  min = mMinExpansionHeight;

    // 判据 A：eh 落在横屏量级带 且 静止 ≥250ms
    // 判据 B：min <= 0 且 非锁屏 且 非 splitShade
    if (ehBogusStable || minBogus) {
        if (min <= 0) {
            // 三级兜底修复 min
            repaired = QS.getQsMinExpansionHeight()
                    ?: lastGoodMin
                    ?: round(screenH * 0.378f);
            min = repaired;  eh = repaired;
        } else {
            eh = min;   // 常规归位
        }
    }
    return chain.proceed();   // ★ 读时修正，同一帧生效
}
```

**为什么挂在「读」而不是「写」：**
- pad 的计算发生在 `computeExpansionFraction()` 调用时
- 在这里改 eh，这一帧算出来的 frac 就是对的
- 渲染出去的自然也是对的 → 不存在「先大后缩」

### 6.2 第二层：`portrait eh guard`（onLayout，先修再 layout）

```java
hook NSSL.onLayout {
    // v387 改为 proceed 之前修（v384 是之后，会慢一帧）
    if (!landscape) {
        qsci = resolveQscFromNssl(nssl);
        fixStaleExpansionHeightFromNssl(qsci);   // 同样要求静止 ≥250ms
    }
    result = chain.proceed();
    snapshotIfBad(nssl, qsci);    // 异常帧落盘
    return result;
}
```

### 6.3 第三层：`updateMinHeight guard`（兜底，实测未触发）

```java
hook QSC.updateMinHeight {
    oldMin = min;  oldEh = eh;
    chain.proceed();
    if (新min 落在横屏量级带 && 旧min 合法) {
        min = oldMin;
        if (eh 被连带改成新 min) eh = oldEh;
    }
}
```

---

## 七、开关清单

| 属性 | 默认 | 作用 |
|---|---|---|
| `debug.hyperclassic.local.frac_read_guard` | 1 | 第一层：读时归位 |
| `debug.hyperclassic.local.portrait_eh_guard` | 1 | 第二层：onLayout 纠偏 |
| `debug.hyperclassic.local.min_height_guard` | 1 | 第三层：updateMinHeight 拦截 |
| `debug.hyperclassic.probe_portrait` | 0 | 几何探针（调试用） |
| `debug.hyperclassic.local.pad_source_probe` | 1 | pad 来源探针（调试用） |

---

## 八、日志关键词

```
FRAC READ GUARD #n: eh 1400 -> 1211 before computeExpansionFraction
FRAC READ GUARD #n: min 0 -> 1211, eh 0 -> 1211 (min repair)
portrait EH GUARD #n: 1400 -> 1211 (screen=1440x3200)
MINH GUARD #n: min 1211 -> 1400 REJECTED
```

---

## 九、不要重复的错误方向

1. ❌ 把 161 当横屏残留覆盖（161 是合法的 `mQuickQsHeaderHeight`）
2. ❌ 用 `getVisualTop` 绝对坐标与 `mTopPadding` 比较
3. ❌ 只调 `requestChildrenUpdate`（`mChildrenUpdateRequested` 只置 true 从不置 false）
4. ❌ 裸写 `mExpansionHeight` 字段（会被 `onExpansionStarted → setExpansionHeight` 覆盖）
5. ❌ 依赖 `mMinExpansionHeight` 一定 > 0（锁屏 / splitShade 时官方清 0）
6. ❌ 用面板 `mExpandedFraction` 决定 QS 目标值
7. ❌ **用绝对量级带区分「残留」与「动画」**（值域重叠，v387 踩过）
8. ❌ **在锁屏时把 `min=0` 改成 1211**（会破坏锁屏布局）

---

## 十、v391：横屏上滑后转竖屏通知跑出屏幕

### 10.1 症状

**精确复现步骤：**

1. 横屏，让通知列表**超过一屏**
2. **上滑通知**（滚到中间或底部）
3. 转回竖屏
4. 下拉通知栏

**表现：**

- 通知位置超出竖屏上部（跑出屏幕外）
- 不触发通知 header 的模糊层
- 触摸完全失效

### 10.2 根因：滚动值跨方向残留

#### smali 实证：`mOwnScrollY` 全库仅 4 处引用

| # | 位置 | 作用 |
|---|---|---|
| ① | `:287` 字段声明 | — |
| ② | `:6852 getOwnScrollY()` | 读取 |
| ③ | `:11622` 甩动 springBack | 读取 |
| ④ | `:15254 setOwnScrollY(ZZZI)` | **唯一写入点** |

**关键发现：**

- `NSSL.onConfigurationChanged()`（:9555）里**完全没有触碰 `mOwnScrollY`**
- `onLayout` 也不做 clamp
- → 旋转后滚动值原封不动保留

#### 为什么横屏的值在竖屏就是错的

```
getScrollRange() = max(0, contentHeight - mMaxLayoutHeight)
```

| 方向 | `mMaxLayoutHeight` |
|---|---|
| 横屏 | ≈ 1440（屏幕高） |
| 竖屏 | ≈ 3200 |

横屏上滑 1000px → `mOwnScrollY = 1000` 在横屏合法范围内；
转竖屏后通知按新方向重新排布，内容顶部可能只有几百 px，
**1000 就超出范围** → 通知整体被推到屏幕上方之外。

**连锁反应（与主人推测一致）：**

```
通知跑出屏幕 → 触摸区域也在屏幕外 → 点击无效
通知不在正确位置 → header 模糊层不触发
```

### 10.3 修法：`resetNsslScroll()`

在 `clearLandscapeResidue()` 里（横→竖那一次）调用：

```java
private static void resetNsslScroll(Object npvc) {
    // NPVC 里只有 mNotificationStackScrollLayoutController，没有直接的 NSSL 字段
    Object ctrl = getField(npvc, "mNotificationStackScrollLayoutController");
    Object nssl = ctrl != null ? getField(ctrl, "mView") : null;
    if (!(nssl instanceof android.view.View)) return;

    int cur = fOwnScrollY.getInt(nssl);
    if (cur == 0) return;              // 已经是顶部，零开销

    // 优先走官方 setOwnScrollY(I)
    setOwnScrollY(0);
    // 兜底：四参版本 setOwnScrollY(false, true, true, 0)
    // 最后兜底：直接写字段 + requestChildrenUpdate()
}
```

### 10.4 为什么必须走 `setOwnScrollY()` 而不是直接写字段

`setOwnScrollY(ZZZI)` 内部会连带做 **8 件事**（smali :15228~:15375 已核实）：

```
· onScrollChanged(x, newY, x, oldY)
· mOwnScrollY = newY
· AmbientState.mScrollY = max(0, newY)     ← 触摸/布局都读它
· mScrollListener.accept(newY)             ← 通知各控制器
· scrollListeners.forEach(...)             ← 所有注册的监听者
· updateForwardAndBackwardScrollability()
· requestChildrenUpdate()                  ← 重新排布子视图
· updateStackPosition(...)                 ← 重算堆叠基准
```

**直接写 `mOwnScrollY` 会跳过全部这些**，`AmbientState.mScrollY` 仍是旧值，
通知照样画在屏幕外 —— 这是第九节第 4 条「不要裸写字段」教训的延伸。

### 10.5 为什么不用 `resetScrollPosition()`

`resetScrollPosition()`（smali :13377~:13439）有 4 个前置 return 条件：

```smali
ControlCenterImpl.getExpanded() == true   → goto_0 (return)
isShowNotificationOnKeyguard() == true    → goto_0 (return)
FolmeScroller.isAnimating == true         → goto_0 (return)
isInteractive == false                    → goto_0 (return)
```

横转竖那一刻很可能正在动画或正处在这些状态下，**直接被挡住**。
所以这里直接调 `setOwnScrollY(0)` 更确定。

### 10.6 安全性

- 只在「横 → 竖」那一次调用（由 `clearLandscapeResidue` 触发）
- 当前 `scrollY` 已经是 0 时立即返回，**零开销**
- 目标值恒为 0 —— 竖屏下拉面板的初始态就是顶部，**不存在误伤**

### 10.7 日志

```
NSSL SCROLL RESET #0: ownScrollY 1000 -> 0
```

### 10.8 验证结果

✅ **已修复**（2026-12-01 17:31 主人确认）

---

## 十一、最终状态

| 症状 | 状态 | 引入版本 |
|---|---|---|
| 通知盖在 QS 托盘下方 | ✅ | v387 (frac read guard) |
| QS 托盘扩大但磁贴按紧凑计 | ✅ | v387 |
| 通知触摸失效 | ✅ | v387 |
| 竖屏下拉直接出现完整托盘 | ✅ | v389 (min repair) |
| 横屏下拉闪烁 | ✅ | v390 (静止判据) |
| 横屏上滑后转竖屏通知跑出屏幕 | ✅ | v391 (scroll reset) |

**全部六个症状已修复，进入代码重审阶段。**
