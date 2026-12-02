# 调查报告：竖屏「QS 托盘扩大但磁贴按紧凑排布」全链路归因

- **日期**：2026-11-29
- **状态**：根因已定位到 `ShadeHeaderHeightAnimator`，`mExpansionHeight` 链路已修复但非充分条件
- **关联文档**：`CODE_REVIEW_POWER_AND_HOOK_CONFLICTS_20261129.md`（代码重审），`SPLIT_SHADE_TRUTH_20261122.md`（split 语义）

---

## 一、现象清单（主人实测）

| # | 现象 | 触发条件 | 备注 |
|---|---|---|---|
| A | QS 托盘撑开较大，但磁贴只排一行（紧凑） | 横屏 → 竖屏后拉 QS | 中间出现大片空白 |
| B | 通知盖在 QS 托盘下方 | 同上 | 通知排到托盘里面 |
| C | 通知已超出顶部，但不触发时钟区下方的压暗模糊 | 横转竖瞬间（QS 隐藏态） | 对比正常时应有模糊层 |
| D | 通知触摸失效，点一次卡片展开箭头后恢复 | 同上，与 A/B 强相关 | 主人判断「触摸和 QS bug 相关」，smali 已证实 |

**主人关键判断**：C 和 D 与 A/B 同源。本文档第四节证实该判断正确。

---

## 二、pad（通知顶部 padding）的真实计算链路

### 2.1 三个候选来源（smali 实证）

`NotificationTopPaddingControllerImpl.getTopPadding()F`：

```smali
v0 = controlCenterSettingsController.isUseControlCenter()

if (v0) {                                   # HyperOS 走这里（=true）
    if (barState != 1 && !notifUnoccluded) {
        # cond_0
        return shadeHeaderHeightAnimator.height.getValue()   ← ★ 来源①
    }
    # cond_1
    return getKeyguardNotificationStaticPadding()            ← ★ 来源②
}
# cond_2
return calculateNotificationsTopPadding(...)                  ← ★ 来源③
```

**结论：HyperOS 4 使用控制中心时，pad 走来源①（`ShadeHeaderHeightAnimator.height`），完全不读 `mExpansionHeight`。**

这是 v376~v380 一系列修复无效的根本原因——修的是来源③的输入，而实际生效的是来源①。

### 2.2 来源①的内部结构

```smali
# ShadeHeaderHeightAnimator.updateAnimateHeight(ZZ)V
v0 = shadeHeaderController.getCurrent().getHeight()    # ShadeHeader 自己给的高度
_height.setValue(v0)                                   # StateFlowImpl
animator.update(v0, null, p1)                          # FloatFlowAnimator（muiix 动画）
```

- `_height`：`StateFlowImpl`（可写）
- `height`：`ReadonlyStateFlow`（对外只读，getTopPadding 读它）
- 动画由 `FloatFlowAnimator` 驱动，所以数值会**平滑过渡**，这正是「卡在过渡动画不完整」的观感来源。

**已知调用点**：
- `ShadeHeaderHeightAnimator.start$...()` → `updateAnimateHeight(false, false)`
- `configCallback`（配置变化）
- `updateAnimateHeight$1.run()` → `updateAnimateHeight(false, true)`（**异步 Runnable，p2=true 强制**）

### 2.3 来源③（未被使用，但被误修）

```smali
# QuickSettingsControllerImpl.calculateNotificationsTopPadding(FZI)F
:cond_a
lerp(p1, mMaxExpansionHeight, computeExpansionFraction())
      ↑p1 = keyguardNotificationStaticPadding（或 469）
```

且 `computeExpansionFraction()` 定义：

```smali
frac = (mExpansionHeight - mMinExpansionHeight) / (mMaxExpansionHeight - mMinExpansionHeight)
```

**该分支在 HyperOS 控制中心模式下不生效**，v376~v380 全部修在此处，属于修错目标。

---

## 三、mExpansionHeight 链路的实际修复成果（v380）

### 3.1 官方自身为何修不回来（重要实证）

```smali
# QuickSettingsControllerImpl.updateMinHeight()V  line 6180
mMinExpansionHeight = (barState != 1 && !mSplitShadeEnabled)
                        ? mQs.getQsMinExpansionHeight()   # 1211
                        : 0                               # ★ 直接清 0

v0 = (float) mMinExpansionHeight
v1 = mExpansionHeight

if (v1 == v0) {                          # ★ 只有「恰好相等」才归位
    mExpansionHeight = (float) mMinExpansionHeight
}
```

- 卡在中间值（1400）时，`if` 永不成立 → 官方永远修不回来
- `barState==1` 或 `splitShade=true` 时 `mMinExpansionHeight` 被清 0 → 依赖 min 的判据全部失效（v379 踩过这个坑）

### 3.2 v380 实测结果（已生效）

```
11:59:48.562  staleEh probe: eh=1400 min=1211 max=2038 frac=1.0 screen=1440x3200 band=[1224,1920]
11:59:48.563  fix #0: 1400 -> 1211
11:59:50      pad=1211  qsH=2038  qsFrac=1.00   ← pad 一度正确
12:01:14      pad=1400  qsH=2038  qsFrac=1.00   ← 又变回 1400
```

**说明**：`mExpansionHeight` 修复确实执行且有效，但 `pad` 的最终值由来源①覆盖 → **必须同时处理来源①**。

### 3.3 v380 的判据（保留，供重构参考）

```java
// 竖屏 + eh 落在横屏量级带 [0.85W, 0.6H]
boolean landSized = eh >= screenW * 0.85f && eh < screenH * 0.6f;
// 竖屏 1440x3200 → [1224, 1920]，对 469/1211/2038 均不命中，只命中残留值
```

目标值按 QS 自身展开度决定（不是面板展开度）：
```java
target = (mQsExpansionFraction >= 0.5f) ? mMaxExpansionHeight : 紧凑高度
```
写入走官方 `setExpansionHeight(F)`，**不可裸写字段**（否则被 `onExpansionStarted` 覆盖）。

---

## 四、为什么现象 C/D 与 A/B 同源（证实主人判断）

通知「是否被 QS 遮挡 / 是否命中模糊层 / 触摸区域」三者都依赖同一个几何量：

| 消费者 | 依赖量 |
|---|---|
| 通知行定位 | `AmbientState.mTopPadding` = pad |
| 时钟区下方模糊层（Chrome/Scrim） | `ShadeHeader` 高度 + pad 的相对关系 |
| 触摸 viewport / 拦截区域 | `NSSL` 内子 View 的实际矩形（由 pad 决定） |
| QS `mInterceptsTouches` | 托盘实际 y 范围 |

所以 pad 错误会**同时**造成：通知压到托盘下（B）、模糊层不出现（C）、触摸点不到（D）。
这解释了为什么「点一次卡片展开箭头就恢复」——展开动作会强制重算一次完整几何。

---

## 五、必须常驻运行的模块清单（重构边界）

> 判定标准：**该逻辑是否需要在「无用户交互」时也保持生效**。
> 关掉就必然回归的，标 **MUST**；只在特定交互窗口需要的，标 **EVENT**。

### 5.1 MUST —— 必须常驻（不可改为事件门控）

| 层 | 文件 / Hook | 为什么必须常驻 |
|---|---|---|
| **L0** | `SplitForceFlag`（`Resources.getBoolean`） | 强制 `mSplitShadeEnabled` 语义。系统随时可能读取该类资源，必须**每次读**都返回正确值；改成事件门控会导致系统读到未拦截的真值 |
| **L1** | `SplitShadeActivation` | split 常驻层的**总开关仲裁**，负责按方向激活/停用其他层。它本身必须一直在线才能感知方向变化 |
| **L4** | `SplitTopAlignBridge`（`calculateNotificationsTopPadding`） | 横屏 split 下每次 pad 计算都要补 161/额外偏移。系统在滚动、通知增删、动画中都会重算 pad，**不能只在旋转时跑一次** |
| **L5** | `ShadeQsHeightFix` | QS 高度修正需要每次 `getDesiredHeight` 时生效 |
| **L6** | `SplitLayoutBridge`（`OnPreDrawListener`） | **每帧**维持 header/NSSL/QS 的 LayoutParams 归属。一旦停一帧，布局会被官方覆盖回去 |
| **L6c** | `SplitRotationReset`（`NSSL.onConfigurationChanged`） | 官方旋转时不重算每行 ViewState，必须每次旋转都补。**注意：其内部的延迟任务可以合并/去重，但 hook 本身必须常驻** |
| **L2** | `SplitScrollBridge`（`NSSL.onScrollTouch`） | 每次触摸都要判断是否走 split 滚动逻辑 |
| **L3** | `StackViewGuard`（`NSSL.dispatchDraw`） | 每帧绘制都要控制栈视图可见性 |
| **L2c** | `SplitClipBoundsFix` | 每次 clip bounds 计算都要修正 |
| **—** | `CcHooks` 的玻璃参数应用链（L17 / L47 / L4） | 通知/媒体卡片随时创建，每个新 View 都要应用玻璃参数，无法预知 |
| **—** | `ClockGlassP1` / `PortraitClockStyle`（`TextView.onDraw`） | 时钟每秒重绘，必须每次 onDraw 都接管（**但两者应互斥，见 C1**） |
| **—** | `SNS` / split 层的 `diagnosticLandscapeNow()` | 所有常驻层的方向闸门，必须随时可答（**应加缓存，但不能改为事件推送**） |

### 5.2 EVENT —— 可改为事件门控 / 按需安装

| 层 | 文件 / Hook | 可优化方式 |
|---|---|---|
| **L7** | `SplitClockInject` | 只在 QS 展开且横屏时需要，可由 `SplitShadeActivation` 激活时安装 |
| **L7b** | `SplitStackRefreshBridge` | 只在横屏 + 面板展开时重算堆叠，可门控 |
| **L8** | `HunProbe` | **纯探针**，默认关闭即不应安装（P6） |
| **L9** | `PortraitShadeProbe` | 探针 + `refreshPortraitStack`。探针部分应安装时门控；`refreshPortraitStack` 见 5.3 |
| **—** | `SplitSncTransitionAlpha` 的 `hc_probe_panel_alpha` | 纯探针，安装时门控 |
| **—** | `SplitRotationReset` 的 `hc_header_height_probe` | 纯探针（v381 新加），确认结论后应移除或门控 |
| **—** | `ClockGlassP0` | 默认 0，应做到「默认不安装」而非「装了再判断」 |
| **—** | `CcHooks` L18/L20/L23/L30/L31/L33/L39 探针 | 安装时门控（P6） |
| **—** | 控制器轮询（`startParamWatcher` / `startMediaLivePoll`） | 改为事件驱动或附着状态门控（P1/P2） |

### 5.3 灰色地带 —— 需要主人决策

| 项 | 现状 | 问题 |
|---|---|---|
| `PortraitShadeProbe.refreshPortraitStack` | 默认 **1（开）** | 它在 `NSSL.onLayout` 里主动调 `updateStackPosition` + `applyCurrentState`，**与 `SplitRotationReset` 的延迟任务时序交叉**（正好是审查报告 C2）。若 pad 链路修对，这个「下游补救」可能反而变成抖动源 |
| `diagnosticLandscapeNow()` | 13 处调用，含每帧路径 | 必须保留双源 fail-closed 语义（旋转窗口内单源不可靠），但 10+ 次反射可全部静态缓存（P3）。**缓存 Method/Field 对象不影响语义**，可放心做 |
| `SplitRotationReset` 的 5 段 `postDelayed` | {100,250,500,1000,1800} + {32,120,60,160,320} | 必须常驻 hook，但**延迟任务应可取消**（`removeCallbacks`）避免连续旋转雪崩（P7） |
| `mExpansionHeight` 修复（v380） | 默认 1 | 如果来源①修好后 pad 正常，这个修复是否还需要？建议**保留**（它是 eh 语义自洽的必要条件，且幂等无副作用），但可降级为兜底 |

---

## 六、下一步重构建议（按收益排序）

### 6.1 第一优先：修来源①（`ShadeHeaderHeightAnimator`）

这是 A/B/C/D 四个现象的共同出口。

**方案 A（推荐，最小侵入）**：hook `updateAnimateHeight`，在竖屏时把 `_height` 的目标值纠正到合理值。

```java
// 伪代码
hook updateAnimateHeight(ZZ)
  after:
    if (竖屏 && _height.value 落在 [0.85W, 0.6H]) {
        // 用 ShadeHeader 在竖屏下的真实高度重算
        _height.setValue(正确值)
    }
```

**风险**：`FloatFlowAnimator` 已在跑动画，直接写 StateFlow 可能被动画帧覆盖。需先观察一轮（v381 的 `headerHeight` 探针就是为此加的）。

**方案 B**：hook `getTopPadding()` 返回值，在竖屏且返回横屏量级时替换。更直接但绕过官方动画，可能造成跳变。

### 6.2 第二优先：厘清 `refreshPortraitStack` 与 `SplitRotationReset` 的职责

按 5.3，两者现在都在修同一件事（堆叠重排）。建议：
- 若 pad 修对后堆叠自然正确 → **关闭 `refreshPortraitStack`**（默认改 0）
- 若仍需 → 把它并入 `SplitRotationReset`，统一在一处调度，消除异步交叉

### 6.3 第三优先：`diagnosticLandscapeNow()` 反射缓存（P3）

13 处调用，其中 4 处在每帧路径。缓存 `Method`/`Field` 对象是**纯性能优化，不改语义**，风险最低、收益最高。

### 6.4 第四优先：C1 三方抢夺 `@id/big_time`

`ClockGlassP1` 与 `PortraitClockStyle` 默认同时开，同优先级 hook 同一方法，执行顺序不确定。建议加显式互斥：P1 启用时 `PortraitClockStyle` 直接跳过 onDraw 拦截。

---

## 七、v376~v381 迭代记录（避免重复走弯路）

| 版本 | 假设 | 结论 |
|---|---|---|
| v367 | 161 是横屏残留，覆盖成 qsH | ❌ 161 是 QS 隐藏时合法值 |
| v368-371 | 堆叠没重排，手动触发 | ❌ 源变量错，重排也白排 |
| v372 | `handler.post` 异步赛跑 | ❌ 加入方向复检，仍复现 |
| v373 | `QSCI.getExpanded()` 残留 true | ❌ 日志 `qsWasExpanded=false`，从未触发 |
| v374 | NSSL `setSplitShade` 粘性 true | ❌ guard 装上了但一次没拦到 |
| v375 | 加 `qsFrac` 采样 | ✅ 拿到 `qsFrac=0.23` vs `pad=1400` 矛盾铁证 |
| v376 | 修 `mExpansionHeight` | ❌ `mContext` 字段不存在，一次没执行 |
| v377 | 改用 `mView` 拿尺寸 | ❌ `frac>0.05` 守卫写错，`frac=1.0` 被挡住 |
| v378 | 按面板展开度定目标 | ⚠️ 修成 2038，导致「完整空托盘闪现」 |
| v379 | 改按 QS 展开度定目标 + 走官方 setter | ❌ `mMinExpansionHeight=0` 时提前 return |
| v380 | 判据改绝对量级带 + min 兜底 | ✅ **确实生效**（`1400→1211`），但 pad 由来源①覆盖 |
| v381 | 观察 `ShadeHeaderHeightAnimator._height` | 🔄 待验证 |

### 已确认的错误方向（不要重复）

1. ❌ 把 161 当残留覆盖
2. ❌ 用 `getVisualTop` 绝对坐标与 `mTopPadding` 比较
3. ❌ 只调 `requestChildrenUpdate`（`mChildrenUpdateRequested` 只置 true 从不置 false，第二次起空操作）
4. ❌ 裸写 `mExpansionHeight` 字段（会被 `onExpansionStarted` → `setExpansionHeight` 覆盖）
5. ❌ 依赖 `mMinExpansionHeight`（可能为 0）
6. ❌ 用面板 `mExpandedFraction` 决定 QS 目标值（fsrac=1.0 时磁贴可能未展开）

---

## 八、当前可复现的探针数据（供后续比对）

### 异常态
```
portraitGeom pad=1400 stackY=1400 qsH=2038 qsFrac=1.00 row1=1400 rows=6
staleEh probe: eh=1400 min=1211 max=2038 frac=1.0 screen=1440x3200 band=[1224,1920]
```

### 正常态（完整展开）
```
portraitGeom pad=1211 stackY=1211 qsH=2038 qsFrac=1.00 row1=1211 rows=6
```

### 正常态（紧凑）
```
portraitGeom pad=469 stackY=469 qsH=1211 qsFrac=0.00 row1=486 rows=8
```

### 关键设备常量
- 竖屏：1440 × 3200
- 横屏：3200 × 1440
- `mQuickQsHeaderHeight` = 161
- QS 紧凑高度 ≈ 469 / 1211（视状态）
- QS 完整高度 = 2038
- 横屏残留典型值 = 1400（= 1440 - 40）

---

## 九、诊断开关索引（重构时保留）

```bash
# 探针总控
debug.hyperclassic.probe_portrait=1            # PortraitShadeProbe 采样
debug.hyperclassic.probe_hun=0                 # HunProbe

# split 层
debug.hyperclassic.split_rotation_reset=1      # SplitRotationReset 总闸
debug.hyperclassic.split_chrome=1              # chrome 总闸
debug.hyperclassic.local.panel_state=1         # NPVC.updateResources 恢复
debug.hyperclassic.local.qscontent=1           # QSContent emit 改写
debug.hyperclassic.local.nsscover=1            # nssCoverQsFraction 复位
debug.hyperclassic.local.config=1              # NSSL.onConfigurationChanged
debug.hyperclassic.local.stack_refresh=1       # 堆叠重算
debug.hyperclassic.local.snc_restore=1         # SNC 属性恢复
debug.hyperclassic.local.qs_expanded=1         # QSCI.setExpanded 恢复

# 本轮新增
debug.hyperclassic.local.portrait_split_shade_fix=1        # v374 setSplitShade guard
debug.hyperclassic.local.portrait_expansion_height_fix=1   # v380 mExpansionHeight 修复
debug.hyperclassic.local.header_height_fix=1               # v381 ShadeHeaderHeightAnimator 观察
debug.hyperclassic.local.portrait_stack_refresh=1          # PortraitShadeProbe 堆叠刷新（默认开，见 5.3）
```

---

## 十、结论摘要

1. **A/B/C/D 四个现象同源**：都是 pad 错误导致，主人判断正确。
2. **pad 的真实来源是 `ShadeHeaderHeightAnimator.height`**，不是 `mExpansionHeight`。v376~v380 修的是未被使用的分支。
3. **`mExpansionHeight` 的修复（v380）是必要但不充分的**，应保留作为语义自洽保障。
4. **重构边界**：第五节 MUST 清单里的 11 层必须常驻，不能改事件门控；EVENT 清单可以按需安装；灰色地带（`refreshPortraitStack`）需要实验确认。
5. **下一步应先修来源①**，再考虑关闭 `refreshPortraitStack` 以减少时序交叉。
