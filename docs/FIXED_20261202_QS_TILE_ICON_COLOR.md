# QS 磁贴图标染色与蓝底残留修复实录（v400 → v415）

- 日期：2026-12-02
- 版本：HyperClassic v2.1.2-debug（v415 终版）
- 设备：Redmi K80 Pro / HyperOS 4 / Android 16
- 主文件：`src/main/java/io/github/mersand/hyperclassic/CcHooks.java`
- 结论：**全部问题已修复，功能验证通过，功耗达标**

---

## 一、问题清单与最终状态

| # | 现象 | 状态 | 修复版本 |
|---|---|---|---|
| 1 | 磁贴图标「有些暗淡、无规律」 | ✅ 已修 | v404 |
| 2 | 关闭磁贴后蓝底残留（收起态） | ✅ 已修 | v413 |
| 3 | 关闭磁贴后背景变亮白 | ✅ 已修 | v406 / v411 |
| 4 | 关闭磁贴后透出壁纸橙 | ✅ 已修 | v409 |
| 5 | 唯独振动磁贴图标发黑 | ✅ 已修 | v410 |
| 6 | 冷启动首帧图标未染白且不重试 | ✅ 已修 | v408 |
| 7 | draw guard 自激重绘（功耗） | ✅ 已修 | v414 / v415 |

---

## 二、核心机制：磁贴图标的真实结构

### 2.1 官方构造顺序（smali 铁证）

文件：`smali_classes2/com/android/systemui/qs/tileimpl/MiuiQSIconViewImpl.smali` 636-648

```smali
aput-object v5, v11, p4    ; idx 0 = qs_tile_icon_bg_disabled  (#1a000000)
aput-object v9, v11, v13   ; idx 1 = qs_tile_icon_bg_enabled   (#ff0099ff 蓝)
aput-object v3, v11, v12   ; idx 2 = 图标本体  ← 永远是最后一层
setLayerSize(v12, mIconSizePx, mIconSizePx)
```

**关键结论：层序固定为「背景层在前，图标在最后」，与图标自身尺寸无关。**

### 2.2 Frida 实测的 7 种结构

| 编号 | state | n | 层结构 |
|---|---|---|---|
| S1 | 1 | 2 | `0:BG Vector 173x173 · 1:ICON Vector 80x80` |
| S2 | 1 | 2 | `0:BG Vector 173x173 · 1:ICON AnimatedVector 80x80` |
| **S3** | **2** | **2** | `0:BG Gradient 173x173 · 1:ICON AnimatedVector 173x173` ← **振动！** |
| S4 | 2 | 2 | `0:BG Gradient 173x173 · 1:ICON Vector 80x80` |
| S5 | 1 | 2 | `0:BG Vector 173x173 · 1:ICON Bitmap 80x80` |
| S6 | 2 | 2 | `0:BG Gradient 173x173 · 1:ICON AnimatedVector 80x80` |
| S7 | 1 | **3** | `0:BG Vector 173x173 · 1:BG Gradient 173x173 · 2:ICON AnimatedVector 80x80` |

### 2.3 关键官方资源值

`hyperos4_sysui_decode/res/values/colors.xml`：

```xml
qs_tile_icon_disabled_color    = #ff5c5d5e   (92,93,94)
qs_tile_icon_enabled_color     = #ffffff
qs_tile_icon_restricted_color  = #ff5c5d5e
qs_tile_icon_unavailable_color = #40000000
qs_tile_icon_bg_disabled_color = #1a000000   (10% 黑)
qs_tile_icon_bg_enabled_color  = #ff0099ff   (纯蓝)
qs_tile_icon_bg_restricted_color = #ffffff
```

---

## 三、五个已修复 Bug 的完整诊断

### Bug 1：图标「暗淡」（v404）

**现象**：移动数据 / 蓝牙 / 方向锁定图标偏暗，WiFi 正常，看起来「无规律」。

**诊断过程**：
1. 主人否定肉眼判断，要求像素取样 → 建立量化验证范式
2. 像素实测：WiFi `(255,255,255)`、MobileData `(204,235,255)`、BT `(204,235,255)`
3. 204/255 = **0.8，正好是 `0xCC`**
4. 官方 smali 672-700 有 `ObjectAnimator.ofInt(v9, "alpha", 255-v2, v2)`，终点 204

**但 0.8 不是主因**。做了分色实验（背景染绿 + 图标染红），通过连通域自动定位磁贴，得到 6 个启用态磁贴背景 `(0,255,0)` 纯绿、图标 `(255,0,0)` 纯红，**两层均 100% 饱和** —— 推翻了「80% 透明度」假设。

**真因**：v403 同时对同一层做三件事：
```java
setAlpha(255);
setTint(-1);                          // ← 元凶
setColorFilter(白, SRC_IN);
```
`setTint` 与 `setColorFilter` 是**两套独立着色管线**，同时开时 Android 会把 tint 结果再喂给 colorFilter，白色被 SRC_IN 混合两次，抗锯齿边缘与细笔画被压到 0.8。

WiFi 之所以正常，是因为其矢量带 `scaleX=0.5` 的三层 group、笔画足够粗，中心像素本就全覆盖，二次混合仍是 255。

**修法（v404）**：图标层只保留
```java
layer.setAlpha(255);
layer.setColorFilter(0xFFFFFFFF, PorterDuff.Mode.SRC_IN);   // 绝不叠加 setTint
```

---

### Bug 2：关闭后蓝底残留（v413）

**现象**：移动数据已关闭，收起 QS 时仍显示蓝底；展开后恢复正常。

**主人提供的关键线索**：
> 「收起态出问题不影响展开态，反过来也是，开关磁贴的问题会在控制中心被绘制的周期内存在，重新打开后消失并在下一次开关时出现。二者其实不是同一个实例」

**Frida 实证**（同一时刻抓到的两种结构）：
```
[IV1] st=2 n=2  0:Gradient/173(官方蓝底)  1:图标
[IV2] st=1 n=3  0:Vector/173(官方灰底)  1:Gradient/173(蓝!)  2:图标
```

**根因**：`n=3` 时官方把**灰底和蓝底同时放进同一个 LayerDrawable**（这是它做状态切换渐变的手法）。当 `state=1`（已关闭）时，index 1 那个**蓝色 Gradient 依然以不透明状态画在 index 0 的灰底之上** → 视觉上就是「关闭了却还是蓝底」。

收起态紧凑托盘和展开面板各自持有独立的 ImageView，层结构（n=2 / n=3）和重建时机都不同，所以两边表现出不同行为。

**修法（v413）**：禁用/不可用态下，中间那些背景层（既不是 index 0 首层，也不是最后一层图标）全部 `setAlpha(0)`，只留官方该显示的那一层。

---

### Bug 3：关闭后背景变亮白（v406 / v411）

**现象**：关闭磁贴后背景是亮色（实测 `(251,246,249)` ≈ 98% 白）。

**主人关键提问**：
> 「理论上整个背景层都是由我们设置成玻璃的，那这个亮色从哪来？」

这个问题促使从「背景层被我们控制」的假设，转向「官方 updateIcon 对整层 setTint」的新认知。

**根因**：官方 `MiuiQSIconViewImpl.updateIcon` 会对**整个 LayerDrawable** 调 `setTint(选中颜色)`，tint 传播到所有层包括背景圆。而我们把 `mIconColorDisabled` 硬编码成 `-1`（纯白），于是禁用态背景圆被官方刷成纯白。

启用态没事，是因为 `mIconColorEnabled` 官方资源本来就是 `#ffffff`，且官方另外把蓝色底画在下面，纯白 tint 正好正确。

**修法（v406）**：`mIconColorDisabled` 与 `mIconColorRestricted` 改为官方灰 `0xFF5C5D5E`。

**v411 补强**：`forceIconWhite` 给每一层都设了 `setColorFilter(0x33FFFFFF, SRC_IN)`，而 `setTintList(null)` **只能清 tint、清不掉 colorFilter**。残留 colorFilter 把官方蓝底蒙上一层白。v411 在启用态和禁用态背景层都加了 `setColorFilter(null)`。

---

### Bug 4：关闭后透出壁纸橙（v409）

**现象**：禁用态背景透出壁纸的暖色。

**诊断**：
- v405 染 `0x33FFFFFF`（20% 白）→ 收起态无模糊时透出壁纸橙
- v407 染 `0x1A000000`（10% 黑）→ 10% 黑叠在橙色壁纸上仍会透出橙

**根因**：两者都是「我们替官方决定禁用底色」，必然和官方打架。

**正确的官方机制**（`ic_qs_bg_disabled.xml`）：
```xml
<vector android:fillColor="@color/qs_tile_icon_bg_disabled_color">
```
背景层颜色**写在资源里**，官方 `updateIcon` 换整张 drawable 来实现，不需要我们按 state 去 tint。

**修法（v409）**：禁用态背景层不做任何主动染色，只清残留状态。

---

### Bug 5：唯独振动磁贴发黑（v410）

**现象**：振动磁贴图标黑色，调节静音后恢复且不再复现，SystemUI 重启时才复现。

**像素实测**：振动图标 `(92,93,95)`，官方 `mIconColorDisabled = #ff5c5d5e = (92,93,94)` —— **完全一致**，证明它的图标层从未被染白。

**根因**：v400~v409 用「宽度 < ivW*3/4」判断图标层。但 `[S3]` 是振动的结构：
```
0:BG:Gradient:173x173   1:BG:AnimatedVector:173x173   ← 图标层也是满尺寸 173！
```
图标层没被 `setLayerSize` 缩到 80，于是被判成背景层，**永远不染白** → 官方灰色 tint 留在上面。

**修法（v410）**：恢复官方构造语义 **「最后一层 = 图标」**，对 7 种结构全部正确，包括振动的 173x173 特例。

```java
boolean isIcon = (i == n2 - 1);   // 官方构造顺序决定的，与尺寸无关
```

---

### Bug 6：冷启动首帧不重试（v408）

**现象**：冷启动首帧个别磁贴图标不染白，之后永不修复（需手动触发一次更新）。

**根因**：`installIconGuard` 里 `findFieldView(tile,"mIcon")` 返回 null 时直接 `return` 放弃。冷启动时 SystemUI 并行 inflate 所有磁贴，谁的 `mIcon` 还没挂好就永远错过。

**修法（v408）**：新增 `retryIconGuard` / `installIconGuardForce`，用 `tile.postDelayed(..., 60L)` 最多重试 8 次（约 480ms），装好后立即刷一次不等下一帧。

---

### Bug 7：draw guard 自激重绘（v414 / v415）

**这是性能审查中发现的严重隐患，不是功能 bug。**

**问题链条**：
```
View.draw 被调用（每帧）
  → guard.accept()
    → applyIconLayers()
      → imageView.invalidate()    ← 又请求下一次重绘
  → 永远有下一帧
```
形成**无限自激循环**，SystemUI 静止时也满帧重绘，持续耗电。同样问题存在于页码点 guard（`tintImageView` 内部也调 `invalidate`）。

**修法（v414）**：加入「状态指纹」短路——指纹与上次相同就整帧 `return`，零 invalidate。
- `applyIconLayers`：指纹 = `state + 层数 + 每层 identityHashCode + alpha 状态`
- 页码点 guard：指纹 = 子 View 数量 + 每个子 View 的 tint tag
- 托盘 guard：用 drawable 对象身份比对（避免每帧跑 `getDeclaredField("mFillPaint")` 反射）
- 滑块 guard：用 `progressDrawable` 对象身份比对

**v415 修正 v414 的回归**：

v414 的指纹只含 `state + 层数`，导致新问题：
> 主人反馈「有些图标被染黑了，开关后恢复并在系统界面重启前不再复现」

时序还原：
```
① installIconGuardForce 装好 guard 后立刻刷一次
   → 染色成功，写入指纹 tag (state=1, n=2)
② 官方 updateIcon 紧接着调 setImageDrawable(全新 drawable)
   → 新对象身上【没有】我们打的白色 colorFilter
③ guard 每帧检查：state 一样、层数一样、alpha=255
   → 指纹命中 → 短路 return
⇒ 新 drawable 永远得不到染色 → 官方灰 tint 留在上面
```

v415 把 **drawable 自身 + 每一层的 identityHashCode** 混入指纹，并额外存一份 drawable 引用做双重验证（防 hash 碰撞）：
- 官方换整张 drawable → 层对象全变 → 指纹变 → 重新染色
- 官方只换某一层 → 该层 hash 变 → 指纹变 → 重新染色
- 什么都没变 → 指纹命中 → 短路（省电）

**这里不用每帧反射**：`getDrawable()` + `identityHashCode()` 都是轻量操作，满足主人「避免每帧开销」的要求。

---

## 四、验证数据

### 4.1 图标样式一致性（禁用态）

主人明确的标准：**同一状态下各图标样式统一即可，禁用态不必是亮白**。

像素亮度分布（排除背景灰 `140±14`）：

| 磁贴 | p50 | p75 | p90 | p99 | maxL |
|---|---|---|---|---|---|
| 移动数据 | 98 | 100 | 103 | 155 | 179 |
| 锁屏 | 99 | 100 | 103 | 156 | 180 |
| 手电筒 | 105 | 111 | 117 | 122 | 123 |

移动数据与锁屏几乎完全一致（98/99、100/100、103/103、155/156），手电筒略高是矢量笔画粗细导致的差异，视觉统一 ✅

### 4.2 启用态图标

| 磁贴 | 背景 | 图标峰值 |
|---|---|---|
| WiFi | `(0,153,255)` 纯蓝 | **255** 纯白 |
| 蓝牙 | `(0,153,255)` 纯蓝 | **255** 纯白 |
| 振动 | 蓝底 | **255** 纯白 ✅ |

### 4.3 功耗实测

**静止态（45 秒，桌面）**

| 指标 | 数值 |
|---|---|
| 总渲染帧数 | **58 帧**（≈1.3 fps） |
| Janky frames | 1 (1.72%) |
| 50th percentile | 5ms |
| 90th percentile | **11ms** |
| 95th percentile | 11ms |

**交互态（QS 开合 4 次，2420 帧）**

| 指标 | 数值 |
|---|---|
| Janky frames | **10 (0.41%)** |
| 50th percentile | 17ms |
| 90th percentile | 19ms |
| 95th percentile | 21ms |

**对比解例**（v393 时代记录，模块关闭 → 开启）：
- 90th percentile：13ms → **22ms**（旧版）
- 掉帧率：1.7% → **15.7%**（旧版）
- 当前版本：90th **11ms** / 掉帧 **1.72%** —— 已优于当年修完的版本

`58 帧 / 45 秒` 确证指纹短路生效，自激循环已消除。

---

## 五、代码修改清单

文件：`src/main/java/io/github/mersand/hyperclassic/CcHooks.java`

| 方法 | 修改内容 |
|---|---|
| `applyIconLayers` | v404 图标层只 `setColorFilter`；v409/v411 背景层清 colorFilter+tint；v413 中间层 `setAlpha(0)`；v414/v415 指纹短路 |
| `setIconColorsWhite` | v406 `mIconColorDisabled`/`mIconColorRestricted` → `0xFF5C5D5E` |
| `installIconGuard` | v408 null 时 `retryIconGuard` 而非直接 return |
| `retryIconGuard` / `installIconGuardForce` | v408 新增，60ms × 8 次重试 |
| `updateIcon` hook | v412 同步 state 到 guard 读取的 tag |
| 页码点 guard | v414 指纹短路 |
| 托盘背景 guard | v414 drawable 身份比对 |
| 滑块 guard | v414 progressDrawable 身份比对 |

**所有 guard 通篇使用 `ICON_GUARDED` / `PAGEDOT_GUARDED` / `TRAY_GUARDED` / `SLIDER_GUARDED` / `INDICATOR_GUARDED` / `TEXT_GUARDED` 防止重复挂载。**

**Tag key 分配**：
```java
DRAW_GUARD_TAG_KEY = 0x48434C31  // "HCL1" guard 列表
0x48434C32                        // "HCL2" 图标指纹
0x48434C33                        // "HCL3" 页码点指纹
0x48434C34                        // "HCL4" 托盘 drawable
0x48434C35                        // "HCL5" 滑块 progressDrawable
0x48434C36                        // "HCL6" 图标 drawable 引用
2131689473                        // 官方 state tag（借用）
2131689488                        // tint tag
2131689489                        // indicator drawable tag
```

---

## 六、方法论沉淀

### 6.1 像素取样优于肉眼判断

主人明确纠正过两次：
> 「刚才不是亮白，你的识别不够准确，建议像素取样」

建立的做法：
- 用 PIL 统计 RGB 直方图，取 peak / pure_white_px
- 用蓝色连通域自动定位磁贴圆心，避免手算坐标偏移
- **注意截图缩放**：截图在 UI 显示为 900x2000，实际 PNG 1440x3200，比例 1.6

### 6.2 分色归属实验

当怀疑「某层透明度有问题」时，给不同层染**不同颜色**（背景绿、图标红），再用连通域定位 + 像素取样判断。这能一次性分辨出问题层，避免反复猜测。

### 6.3 Frida 层结构探针

关键脚本模式（v70/v80）：
```javascript
Hooks.applyIconLayers.overloads.forEach(function(ov){
  ov.implementation = function(iv, state){
    var r = this.applyIconLayers(iv, state);
    // 读取 iv.getDrawable() → Java.cast 成 LayerDrawable
    // 遍历层：getBounds().width() / getTintList() / getColorFilter()
    // 同时读 iv.hashCode() 区分实例
    return r;
  };
});
```

**踩坑**：`getNumberOfLayers` 不能直接调用，必须先 `Java.cast(dr, LayerDrawable)`。

### 6.4 官方 smali 优先于猜测

多次误判（80% 透明度、按尺寸识别层、禁用底色）都是因为凭现象推测机制。回到 `MiuiQSIconViewImpl.smali` 读构造顺序后，7 种结构一次性全部解释通。

### 6.5 优化必带「身份」维度

v414 → v415 的教训：**缓存短路条件必须包含被缓存对象的身份**。只缓存「逻辑状态」（state/层数）而忽略「对象身份」（drawable 引用），会在官方替换对象时漏检。

---

## 七、构建与验证流程

```bash
# 编译
cd /data/user/0/com.ai.assistance.operit/files/workspace/\
0dda7a81-56bd-4bfe-b6e4-716ad13d56d5/hyperclassic
./gradlew assembleDebug -q 2>&1 | grep -Ei 'error:'

# 安装（proot 对 /data/local/tmp 无写权限，必须走 super_admin:shell）
cp -f build/outputs/apk/debug/HyperClassic-debug.apk /data/local/tmp/hc.apk
pm install -r /data/local/tmp/hc.apk

# 重启 SystemUI
pkill -f com.android.systemui
sleep 14

# 找主用户 SystemUI pid（有两个：uid=1000 与 uid=99901000）
for d in /proc/[0-9]*; do
  p=${d#/proc/}
  c=$(tr '\0' '\n' < $d/cmdline 2>/dev/null | head -1)
  [ "$c" = "com.android.systemui" ] && grep '^Uid:' $d/status
done
```

**Frida 注入前提**：`run2.py` 从 `/proc` 看不到 uid，需先 `echo <pid> > pid.txt`。

---

## 八、遗留观察

1. **手电筒图标 p50 略高**（105 vs 98/99）：矢量笔画粗细差异，视觉统一，无需处理
2. **禁用态非亮白是正确行为**：主人的判定标准是「同状态样式一致」，而非绝对亮度
3. **`mIconColorRestricted` 当前也用 `0xFF5C5D5E`**：若后续发现受限态（如定位被禁用）需要区分，可改回官方 `#ff5c5d5e` 或独立配色
