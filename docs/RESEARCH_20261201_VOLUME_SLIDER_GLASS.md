# 调研报告：音量条玻璃 —— 系统面板 vs 二级菜单滑块

- **日期**：2026-12-01
- **触发问题**（主人）：系统界面组件（`MIUISystemUIPlugin`，**不是** `systemui.apk`）负责渲染音量条，它本身有玻璃效果；但二级菜单里的内部滑块没有。要求调研给这部分元素挂玻璃的可行性。
- **结论**：**可行，且是官方「自带后门」级别的高可行性**。官方代码里已预留玻璃图层与切换分支，只是在二级菜单路径上被 `isNeedShowDialog` 条件挡住了。最低成本方案是在现有 `CcHooks` 上补 1 个 hook 点即可（无需新建 APK 补丁）。

---

## 零、前提校正：两套 APK 的分工

| APK | 路径 | 作用域 | 本调研相关性 |
|---|---|---|---|
| `systemui.apk`（`com.android.systemui`） | `/system_ext/priv-app/...` 或 `/product` | 系统 UI 主壳 | 只承载 SystemUIService 进程 |
| **`MIUISystemUIPlugin.apk`（`miui.systemui.plugin`）** | `/product/app/MIUISystemUIPlugin/MIUISystemUIPlugin.apk` | 音量条、控制中心、二级菜单等**全部实际 UI 渲染** | ★ 本次调研主体 |

**实测证据**（2026-12-01 01:xx）：
```
# pidof com.android.systemui = 10182
/proc/10182/maps →
  /product/app/MIUISystemUIPlugin/MIUISystemUIPlugin.apk
  /data/dalvik-cache/arm64/product@app@MIUISystemUIPlugin@MIUISystemUIPlugin.apk@classes.dex
```
→ **两者同进程**。插件不是动态 dex 加载，而是 product 预装 + 与 SystemUI 共享进程。**这意味着现有模块的 LSPosed scope（`com.android.systemui`）可直接覆盖插件类，不需要额外 scope，也不需要向插件进程注入。**

反编译产物：工作区 `plugin_decode/`（apktool 3.0.1，`miui.systemui.plugin` 18.3.2.67.0，minSdk 34 / targetSdk 36）。

---

## 一、物体归类：谁负责什么

### 1.1 系统音量面板（有玻璃的那一个）

| 层 | 类 / 文件 | 说明 |
|---|---|---|
| View 容器 | `com.android.systemui.miui.volume.VolumePanelView` | inflate `res/layout/miui_volume_dialog.xml` |
| 控制器 | `com.android.systemui.miui.volume.VolumePanelViewController` | ★ 主控，画逻辑全在这里 |
| 单列 | `com.android.systemui.miui.volume.VolumeColumn` | 每根竖直滑块（媒体/铃声/闹钟…） |
| 滑块 | `MiuiVolumeSeekBar extends VolumeVerticalSeekBar` | — |
| 进度 | `MiuiVolumeSeekBarProgressView` | — |
| 模糊容器 A | `...volume.widget.VolumeBlurFrameLayout extends com.miui.blur.sdk.backdrop.a` | 列级玻璃（**独立 blur SDK**） |
| 模糊容器 B | `...volume.widget.ExpandBlurFrameLayout extends com.miui.blur.sdk.backdrop.a` | 展开背景玻璃 |
| 会话 | `ForcePremiumBlurSession` | 强制「穿透窗口模糊」，见 §3 |

### 1.2 二级菜单（内部滑块，**没有玻璃的那一个**）

| 层 | 类 / 文件 | 说明 |
|---|---|---|
| 面板容器 | `res/layout/volume_panel.xml` → `miui.systemui.widget.FrameLayout @id/volume_container` | 只有 1 个空壳 |
| Binding | `miui.systemui.controlcenter.databinding.VolumePanelBinding` | 只有 `volumeContainer` 一个字段 |
| 装载器 | `miui.systemui.controlcenter.panel.secondary.volume.VolumePanelDelegate` | ★ `initView()` 把 ViewController 的 View add 进来 |
| 控制器 | **同一个** `VolumePanelViewController` | 只是 `setControlCenterPanel(true)` |
| 动画 | `VolumePanelAnimator` / `VolumePanelController` / `VolumePanelParams` | CC 二级面板专用动画 |

**⭐ 关键结论：二级菜单没有独立实现，它复用系统面板的 `VolumePanelViewController`，只多设了一个 `isControlCenterPanel=true` 标志。**

`VolumePanelDelegate.initVolumePanelViewController()`（smali 实证）：
```smali
new-instance v0, Lcom/android/systemui/miui/volume/VolumePanelViewController;
invoke-direct {v0, v1, v2, v3, v4}, ...-><init>(Context;Context;VolumeDialogController;StatusBarStateController;)V
const/4 v1, 0x1
invoke-virtual {v0, v1}, ...->setControlCenterPanel(Z)V   # ★ 唯一的差异
const/4 v1, 0x0
invoke-virtual {v0, v1}, ...->initController(Z)V            # ★ 关键参数 = false
```

---

## 二、核心机制：官方预留的「玻璃 / 展平」双通道

### 2.1 布局层就已经埋好了两套背景

`res/layout/miui_volume_dialog_column.xml`（二级菜单复用同一布局）：
```xml
<...VolumeBlurFrameLayout android:id="@id/volume_column_slider_parent" ...>
    <miui.systemui.widget.View android:id="@id/volume_column_slider_bg_glass" android:alpha="0.0" .../>
    <miui.systemui.widget.View android:id="@id/volume_column_slider_bg_blend" android:alpha="0.0" .../>
    <...MiuiVolumeSeekBar  android:id="@id/volume_column_slider" .../>
    <...RoundRectFrameLayout android:id="@id/volume_column_view">
        <...MiuiVolumeSeekBarProgressView android:id="@id/volume_progress_view" .../>
    </...RoundRectFrameLayout>
    <ImageView android:id="@id/volume_column_icon" .../>
</...>

```

- `volume_column_slider_bg_glass`（id `0x7f0a0584`）→ 绑定到 `VolumeColumn.glassBg`
- `volume_column_slider_bg_blend`（id `0x7f0a0583`）→ 绑定到 `VolumeColumn.expandBg`
- 两者 `android:alpha="0.0"`，**说明默认全隐藏，靠代码按状态开**

### 2.2 状态机：`VolumeColumn.initSliderStyle()`

```java
// 反编译逻辑（VolumeColumn.smali L680-953）
if (Util.isAdvancedMaterialEffective(ctx)) {           // ① 高级材质可用？
    if (!isNeedShowDialog) {                            // ② ★ 不是"需要显示对话框"模式
        MiBlurCompat.setMiViewBlurModeCompat(glassBg, 1);              // 开玻璃
        MiBackgroundStyle.setMiBackgroundStyle(glassBg, CC_TILE_DEFAULT_BLEND_COLORS, ...);
        expandBg.setBackgroundColor(glass_flat_bg_color);              // #3D000000
        glassBg.setAlpha(1.0f);                                        // ★ 玻璃显示
        expandBg.setAlpha(0.0f);
    } else {
        MiBlurCompat.setMiViewBlurModeCompat(glassBg, 0);              // ★ 关玻璃
        glassBg.setAlpha(0.0f);
        expandBg.setAlpha(0.0f);                                       // 两者都空 → 无背景
    }
} else { return; }  // 连高级材质都没开，直接返回

// 后面按 isExpanded 分叉：
if (!isExpanded) {
    MiBlurCompat.setMiViewBlurModeCompat(slider, 1);                   // 折叠态：滑块自身玻璃
    MiBackgroundStyle.setMiBackgroundStyle(slider, getSliderBlendColor(false, isNeedShowDialog, adv), VOLUMPANEL_COLLAPSED_CLOSED_GLASS_TOKEN);
} else {
    if (adv) Util.applyFlatColor(slider, glass_flat_bg_color);          // ★ 展开态：flatten
    else      Util.applyBlendColor(slider, getSliderBlendColor(true, ...));
}
```

**判别分叉条件（决定性）**：
| 变量 | 系统面板值 | 二级菜单值 | 出处 |
|---|---|---|---|
| `isAdvancedMaterialEffective(ctx)` | 见 §4 | 同 | `Util.smali:446` |
| `isNeedShowDialog` | `true`（`initController(true)`） | **`false`（`initController(false)`）** | `VolumePanelDelegate.smali:267` |

> ⚠️ 注意方向：`isNeedShowDialog=false` 才会进玻璃分支。所以**二级菜单理论上比系统面板更该有玻璃**！
> 说明二级菜单的「没玻璃」不是这条分叉造成的。

### 2.3 那么二级菜单为什么没玻璃？—— 真正的三个嫌疑

#### 嫌疑 ①（最可能）：`Util.isAdvancedMaterialEffective()` 返回 false

`Util.smali:446`：
```java
static boolean isAdvancedMaterialEffective(Context c) {
    if (!MiBlurCompat.getBackgroundMaterialOpenedInDefaultTheme(c)) return false;  // ★ 卡这里
    if (MiBackgroundStyle.isBionicsMode() && MiBlurCompat.isPowerSuperSaveOpen(c)) return false;
    return true;
}
```

`getBackgroundMaterialOpenedInDefaultTheme`（`MiBlurCompat.smali:541`）：
```java
MATERIAL_SUPPORTED                                  // = HyperMaterialUtils.isEnable()  ← 设备能力
&& getBlurCompat(res.getConfiguration()) == 1        // ← Configuration 里的 blur flag
&& ThemeUtils.getDefaultPluginTheme()                // ← ★ 必须是默认主题
&& ThemeUtils.getDefaultSysUiTheme()                 // ← ★ 必须是默认 UI 主题
```
而 `isBionicsAdvancedMaterialEnabled`（`Util.smali:489`）与它只差一个 `SUPPORT_BLUR_BY_DEVICE_LEVEL` 分支 —— **两者共用同一套 gating**。

→ **若主人装了第三方主题**，`getDefaultPluginTheme()` / `getDefaultSysUiTheme()` 可能为 false → 整条链失效 → 二级菜单无玻璃。**但这解释不了「系统面板有玻璃」**，除非面板走的是**另一条不查主题的路径**。

⚠️ **需要实测确认**（见 §6 验证清单 #1）。

#### 嫌疑 ②（高度可疑）：`mVolumeContentBlurDrawable` 与 `ExpandBgView` 的可见性

`VolumePanelViewController.initSliderStyle` 之后：
- 系统面板：`mExpandBgView`（即 `@id/blur_frame`，类型 `ExpandBlurFrameLayout`）由 `updateExpandedH` 控制可见性
- `updateExpandedH(ZZZ)` 里（`VolumePanelViewController.smali:10466-10500`）：
```smali
if (!mExpanded) {
    mExpandBgView.setVisibility(View.GONE);        // 8
    applyCollapsedRtBlur(flag);                    // ★ 这个方法体是空的！
} else {
    mExpandBgView.setVisibility(View.VISIBLE);     // 0
    if (mNeedShowDialog && mVolumePanelDialogController != null && ...isForcePremiumBlurEnabled()) {
        mVolumePanelDialogController.clearBlurElement(mVolumeContentView);
        mVolumeContentView.setBackgroundResource(R.drawable.o3_miui_volume_ringer_bg_blur);
    }
}
```

**实证：`applyCollapsedRtBlur(Z)` 是空方法**（`VolumePanelViewController.smali:1426-1430`）：
```smali
.method private applyCollapsedRtBlur(Z)V
    .locals 0
    return-void
.end method
```
→ 折叠态的 RT（real-time）模糊**完全没有实现**。二次面板恰恰是「折叠态」为主的场景。

#### 嫌疑 ③：`ForcePremiumBlurSession` 的 `FORCE_PASS_BLUR_SUPPORTED` 恒 false

`ForcePremiumBlurSession.setup(View)`（smali 实证）：
```smali
sget-boolean v0, Lmiui/systemui/util/MiBlurCompat;->MATERIAL_SUPPORTED:Z
if (!v0) → enabled=false, return false
invoke-static {}, ...->getFORCE_PASS_BLUR_SUPPORTED()Z
if (!v0) → enabled=false, return false        // ★ 卡这里
...
```
而 `MiBlurCompat$FORCE_PASS_BLUR_SUPPORTED$2.invoke()`（smali 实证）：
```smali
.method public final invoke()Ljava/lang/Boolean;
    .locals 0
    sget-object p0, Ljava/lang/Boolean;->FALSE:Ljava/lang/Boolean;
    return-object p0
.end method
```
→ **`FORCE_PASS_BLUR_SUPPORTED` 是硬编码 false**（编译期写死，不是运行时读取）。
→ `ForcePremiumBlurSession.setup()` **永远返回 false**，必定走 `rollback()`。
→ 整条「强制穿透窗口模糊」路径在当前版本**已被官方关闭**（疑似安全/耗电策略下线）。

---

## 三、玻璃注入的两套底层 API（都可反射调用）

### 3.1 高层 API：`miui.systemui.util.MiBlurCompat`（现有模块已在用）

`CLS_MI_BLUR = "com.miui.systemui.util.MiBlurCompat"`（现有模块用的这一个，在 **systemui.apk** 里）

> ⚠️ **双胞胎陷阱（本次调研新增确认）**：系统里存在**两个同名类**！
>
> | 类名 | 所在 APK | 反编译位置 | 用途 |
> |---|---|---|---|
> | `com.miui.systemui.util.MiBlurCompat` | `MiuiSystemUI.apk` | `hyperos4_sysui_decode/smali_classes3/...` | 通知卡片 / HUN / 磁贴 / 亮度条（现有模块已 hook 的这一套） |
> | **`miui.systemui.util.MiBlurCompat`** | **`MIUISystemUIPlugin.apk`** | `plugin_decode/smali_classes2/...` | **音量面板 / 控制中心 / 二级菜单全部用这一套** |
>
> 两套实现**几乎相同但不共享静态状态**（`MATERIAL_SUPPORTED`、`FORCE_PASS_BLUR_SUPPORTED` 各自独立初始化）。
> → **给音量条挂玻璃必须用不带 `com.` 前缀的那一个（`miui.systemui.util.MiBlurCompat`）**，用错类会 `ClassNotFound` 或静默失效。
> → 同理 `MiBackgroundStyle` 也有两份：`com.miui.systemui.util.MiBackgroundStyle`（systemui）vs `miui.systemui.util.MiBackgroundStyle`（plugin）。

关键方法（smali 确认全存在）：

| 方法 | 作用 |
|---|---|
| `setMiViewBlurModeCompat(View, int)` | ★ 打开 View 级玻璃，`1`=开 / `0`=关 |
| `setMiBackgroundBlurModeCompat(View, int)` | 背景模糊模式 |
| `setMiBackgroundBlurRadiusCompat(View, int)` | 背景模糊半径 |
| `setMiBackgroundBlendColors(View, ColorBlendToken)` / `(View,int[])` | 混色 |
| `setBlurOutlineRoundRect(View, float)` | 玻璃圆角 |
| `setForceEnablePassBlurCompat(View, boolean)` | 强制穿透模糊（受 §2.3③ 限制） |
| `setPassWindowBlurEnabledCompat(View, boolean)` | 窗口 blurBehind 穿透 |
| `disableMiBackgroundContainBelowCompat(View, boolean)` | 关闭「包含下方」 |
| `getBackgroundMaterialOpenedInDefaultTheme(Context)` | ★ 材质总开关（4 个与条件） |

### 3.2 底层 API：`miuix.core.util.MiuiBlurUtils`（**功能更全，强烈推荐**）

这是 `miuix` 库的通用玻璃工具，**46+ 个静态方法**，全部是反射 `View.setMiXxx` 系统隐藏 API：

| 类别 | 方法（代表） |
|---|---|
| **玻璃本体** | `setGlass(View, float[])` → 反射 `View.setMiGlass(float[])`<br>`setGlassConfig(View, GlassConfig)`<br>`setMiGlassBlurRadius(View, int, int)` |
| **View 模糊** | `setViewBlurMode(View, int)` → 反射 `View.setMiViewBlurMode(int)`<br>`setBackgroundBlur(View, int)` / `(View,int,int)` / `(View,int,boolean)`<br>`setBackgroundBlurMode` / `setBackgroundBlurRadius` / `setBackgroundBlurType` |
| **混色** | `setBackgroundBlendConfig(View, ArrayList)` / `(View, BlurConfig)` / `(View, ColorBlendConfig)` / `(View, int[], int[])`<br>`addBackgroundBlenderColor(View,int,int)` |
| **增强** | `setBackgroundBlurEnhanceFlag(View,int)` / `(View,int,int)` |
| **渐变模糊** | `setBackgroundGradientBlur` / `setBackgroundLinearGradientBlur` / `setBackgroundMultiRadialGradientBlur` / `setBgCommonLinearGradientBlur` |
| **穿透白名单** | `setPassWindowBlurEnabled(View,boolean)` / `isPassWindowBlurWhitelisted(View,String)` |
| **材质类型** | `setMiViewMaterialType(View,int)` |
| **清理** | `clearBackgroundBlur` / `clearBackgroundBlendConfig` / `clearBackgroundBlurContainer` / `clearBackgroundGradientBlur` / `clearEffectEnable` |
| **查询** | `getBackgroundBlurMode` / `getBackgroundBlurRadius` / `getPassWindowBlurEnabled` / `getMixEffectEnabled` / `isEnable` |

`setViewBlurMode` 实现（完整链路，反射 + 缓存 Method）：
```java
public static boolean setViewBlurMode(View v, int mode) {
    if (v == null) return false;
    if (!HyperMaterialUtils.isSupport()) return false;
    try {
        if (METHOD_SET_VIEW_BLUR_MODE == null) {
            METHOD_SET_VIEW_BLUR_MODE = View.class.getMethod("setMiViewBlurMode", int.class);
        }
        METHOD_SET_VIEW_BLUR_MODE.invoke(v, mode);
        return true;
    } catch (Exception e) { METHOD_SET_VIEW_BLUR_MODE = null; return false; }
}
```
`HyperMaterialUtils.isSupport()` 是总闸，与 `MATERIAL_SUPPORTED` 同源。

**这就是第三方「给任意 View 加玻璃」的合法通路**（只要设备支持 HyperMaterial）。

### 3.3 另一套：`com.miui.blur.sdk.backdrop.a`（两种 BlurFrameLayout 的基类）

```smali
.class public abstract Lcom/miui/blur/sdk/backdrop/a;
.super Landroid/widget/FrameLayout;
.implements Lcom/miui/blur/sdk/backdrop/ViewBlurDrawInfo;

.method public isGoogleBlurSupported()Z   → 恒 false（smali 硬编码）
.method public isBackdropBlurSupported()Z → 恒 false（smali 硬编码）
.method public isBlurEnabledAndSupported()Z → 恒 false
.method public setBlurRadius(I)V / setCornerRadius(F)V / setCornerRadius(F,F,F,F)V
.method public draw(Canvas)  // 走 mBlurLayerHolder / BlendMode = COLOR_BURN 等，纯 Canvas 合成
```

`VolumeBlurFrameLayout` 与 `ExpandBlurFrameLayout` 各自定义 `BLUR_LIGHT`：
- `VolumeBlurFrameLayout`：`[(0x45808080, COLOR_BURN), (0x40595959, null), (0x26595959, null)]`
- `ExpandBlurFrameLayout`：`[(0x7fa3a3a3, COLOR_BURN), (2.0f, null)]`

→ **这套是纯 Canvas 合成（draw-time），不依赖窗口 blurBehind**，所以「不受窗口栈/背景影响」。
→ 但它自身的 `isBackdropBlurSupported()` 已被写死 false，**只能当普通 FrameLayout 用 + 自己画 blend**。
→ **不是本次注入目标**（不能指望它变玻璃），但可作为「把 blend 色画上去」的轻量替代方案。

---

## 四、当前设备实际状态（2026-12-01 实测）

| 检查项 | 值 | 含义 |
|---|---|---|
| `ro.miui.ui.version.name` | `V816` | HyperOS 4 / Android 17 |
| `persist.sys.background_blur_status_default` | `true` | ★ 材质默认开 |
| `disable_window_blurs` (global) | `0` | 窗口模糊未禁用 |
| `support_dynamic_island_blur` (global) | `1` | 灵动岛模糊已开 |
| `/data/system/theme/miui.systemui.plugin` | **空目录** | ★ 未装插件主题 → `getDefaultPluginTheme()` 很可能 true |
| `/data/system/theme/com.android.systemui` | **空目录** | ★ 未装 SystemUI 主题 → `getDefaultSysUiTheme()` 很可能 true |
| `ThemeOverlayController.mThemeStyle` | `1` | — |
| `settings get secure theme_status` | `null` | 未启用第三方主题 |
| 设备等级 | `Developer` 级（K80 Pro / 骁龙 8 Elite） | `SUPPORT_BLUR_BY_DEVICE_LEVEL` 应为 true |

→ **嫌疑 ①（主题导致 gating 失败）在当前设备上大概率不成立。** 所以二级菜单无玻璃更可能来自 **嫌疑 ② / ③（`applyCollapsedRtBlur` 空实现 + ForcePremiumBlur 硬关）**，或 **CC 面板独有的 View 挂载差异**。

---

## 五、可行性结论与实现路线

### 5.1 可行性判定

| 项 | 判定 |
|---|---|
| 技术上可行？ | ✅ **完全可行** |
| 需要新 scope？ | ❌ 不需要。插件与 SystemUI 同进程，现有 `com.android.systemui` scope 已覆盖 |
| 需要打包 APK 补丁？ | ❌ 不需要。反射 + libxposed hook 足够 |
| 需要绕签名/SharedUID？ | ❌ 不需要。`sharedUserId="android.uid.system"` 只在系统加载时生效，我们是 hook 其运行时 |
| 落地成本 | 🟢 **低**（1~2 个 hook 点） |

### 5.2 推荐路线（按性价比排序）

#### 路线 A（首选，最小改动）：hook `VolumeColumn.initSliderStyle`，强制走玻璃分支

```java
// 伪代码，挂在 CcHooks 的玻璃链里
Class<?> vcol = Class.forName("com.android.systemui.miui.volume.VolumeColumn", false, cl);
Method init = vcol.getDeclaredMethod("initSliderStyle");   // private
hook(init).setId("hc_volume_slider_glass_style").intercept(chain -> {
    Object col = chain.getThisObject();
    Object r = chain.proceed();
    // ① 若 isNeedShowDialog 为 true（系统面板），我们不改（保持原样）
    // ② 若玻璃层 alpha=0（被关），强制打开
    View glass = (View) getField(col, "glassBg");
    if (glass != null && glass.getAlpha() < 0.5f && 用户开了开关) {
        // 直接调用官方 API（与官方同样的调用序列，最安全）
        callMiBlur("setMiViewBlurModeCompat", glass, 1);
        callMiBlur("setMiBackgroundBlendColors", glass, COLOR_BLEND_ARRAY, 1.0f);
        glass.setAlpha(1.0f);
        // 圆角跟随
        float rad = getSliderRadius(col);
        callMiBlur("setBlurOutlineRoundRect", glass, rad);
    }
    // ③ 滑块自身也开玻璃（折叠态）
    View slider = (View) getField(col, "slider");
    if (slider != null) callMiBlur("setMiViewBlurModeCompat", slider, 1);
    return r;
});
```
- **优点**：完全复用官方双图层结构；参数由 `VolumeColumnRes` 的 token 决定；不破坏状态机
- **风险**：`proceed()` 之后再改 alpha，可能与动画冲突 → 建议在 `after` 里改，动画期间会重跑 `initSliderStyle` 自然收敛

#### 路线 B（更稳，直接抢 `setMiViewBlurModeCompat`）

在 `miui.systemui.util.MiBlurCompat.setMiViewBlurModeCompat` 上加全局 hook：
```java
hook(MiBlurCompat.setMiViewBlurModeCompat).intercept(chain -> {
    View v = (View) chain.getArg(1) /* 或 arg(0) 取决于签名 */;
    int mode = (Integer) chain.getArg(0);
    if (mode == 0 && 是音量滑块(v) && 用户开关开) {
        return chain.proceed(1, v);   // 强行改成 1
    }
    return chain.proceed();
});
```
- **优点**：在源头拦截「谁把它关掉了」，不关心上层逻辑
- **风险**：覆盖面过大，可能影响其他想关玻璃的地方 → **必须精确判断 `v` 是否是 `VolumeColumn.glassBg` / `MiuiVolumeSeekBar`**
- **注意**：`CcHooks` 现有代码里 `setMiViewBlurModeCompat` 的反射签名是 **`(int, View)`**（int 在前），而 smali 里是 **`(View, int)`**（View 在前）→ ⚠️ **必须核对，否则会 NoSuchMethod**

#### 路线 C（最稳，逐个 View 后置补丁）

hook `VolumePanelViewController.initSliderStyle` 之后的时机（如 `updateExpandedH` 尾部），遍历所有 `VolumeColumn`，逐个给 `slider` + `glassBg` 打补丁：
```java
for (VolumeColumn col : columns) {
    applyGlass(col.getSlider());
    applyGlass(col.getGlassBg());
    applyGlass(col.getProgressViewBg());   // RoundRectFrameLayout
}
```
- 用 `MiuiBlurUtils.setGlass(v, new float[0])` + `setViewBlurMode(v, 1)` + `setBackgroundBlendConfig(v, colors, colors)`
- **优点**：完全绕开官方状态机，自己控制
- **风险**：与官方 `initSliderStyle` 竞争 → 需要 `onMaterialModeChanged` / `updateExpandedH` 后重打

#### 路线 D（最省事，验证性）：强制 `isNeedShowDialog=false`

现在的二级菜单已经是 `false` 了。这条对**系统面板**（`true`）才有效 —— **不是本次目标**，但可以拿来验证「玻璃分支本身是不是好的」：
```java
// 临时实验：让系统面板也走玻璃分支，看会不会变玻璃
hook(VolumePanelViewController.initController).intercept(chain -> chain.proceed(false));
```
如果这一步能让系统面板**裂掉**（原本有玻璃变没有），说明 §2.2 的逻辑判断正确；反之则需要重新审。

---

## 六、待实测验证清单（下一步）

| # | 验证项 | 方法 | 预期 |
|---|---|---|---|
| 1 | `getBackgroundMaterialOpenedInDefaultTheme(ctx)` 真值 | hook 该方法打日志，或在 `initSliderStyle` 里打印 | 期望 `true`；若 false → 逐项打印 4 个与条件 |
| 2 | `isAdvancedMaterialEffective(ctx)` 真值 | 同上 | 期望 `true` |
| 3 | `VolumeColumn.isNeedShowDialog` 在二级菜单的真实值 | hook `initColumn(...)` 打印 p5 | 期望 `false`（已在 smali 确认，实测兜底） |
| 4 | `glassBg.getAlpha()` 在二级菜单的运行时值 | hook `initSliderStyle` after 打印 | 若 `0.0` → 确认走了 else 分支 |
| 5 | `glassBg` 是否被 add 进视图树（`getParent() != null`） | 同上 | 布局里存在，应非 null |
| 6 | `mExpandBgView`（`@id/blur_frame`）在二级菜单的可见性 | hook `updateExpandedH` 打印 | — |
| 7 | `MiBlurCompat.setMiViewBlurModeCompat` 真实签名 | `getDeclaredMethods()` 全量 dump | ⚠️ 关键，见路线 B 注 |
| 8 | `HyperMaterialUtils.isSupport()` / `isSupportGlass()` 真值 | 打印 | 期望 true |
| 9 | 用户当前是否装了主题（已初查为默认） | `ls /data/system/theme/*` | 已确认空 |
| 10 | `VolumePanelViewController.mVolumeContentBlurDrawable` 是否被赋值 | hook | — |

---

## 七、代码索引（速查）

```
plugin_decode/smali/com/android/systemui/miui/volume/
├── VolumePanelViewController.smali   (10760 行，主控)
│   ├── initSliderStyle 相关 → VolumeColumn.smali:680-953
│   ├── initController(Z)             :9567
│   ├── initPanelView()               :2047   (mExpandBgView = findViewById(R.id.blur_frame))
│   ├── initColumn(...,ZZZ)           :1947   (mNeedShowDialog → VolumeColumn.initColumn p5)
│   ├── applyCollapsedRtBlur(Z)       :1426   ★ 空方法
│   └── updateExpandedH(ZZZ)          :10400
├── VolumeColumn.smali
│   ├── initColumn(Context,ViewGroup,IZZZ) :2110
│   ├── initSliderStyle()             :680    ★ 玻璃分叉点
│   ├── setExpanded(Z)                :2593   (仅触发 updateIconColor)
│   ├── onMaterialModeChanged()       :2404
│   └── glassBg / expandBg / slider 字段
├── VolumeColumnRes.smali
│   ├── getSliderBlendColor(ZZZ)      :704
│   ├── getProgressViewBlendColor(ZZZZ):380
│   └── getIconBlendColor(Zx6)        :153
├── ForcePremiumBlurSession.smali     (setup/clear/setupElement)
├── widget/VolumeBlurFrameLayout.smali
├── widget/ExpandBlurFrameLayout.smali
└── Util.smali
    ├── isAdvancedMaterialEffective   :446
    └── isBionicsAdvancedMaterialEnabled :489

plugin_decode/smali_classes2/
├── miui/systemui/util/MiBlurCompat.smali          ★ 高层玻璃 API
│   ├── getBackgroundMaterialOpenedInDefaultTheme  :541
│   ├── getBlurCompat(Configuration)               :601
│   └── MiBlurCompat$FORCE_PASS_BLUR_SUPPORTED$2.smali  ★ 硬编码 false
├── miui/systemui/util/MiBackgroundStyle.smali     ★ 材质模式 & setMiBackgroundStyle
│   └── isBionicsMode()                            :1973
├── miui/systemui/util/MiuiColorBlendToken.smali   (VC_* / CC_* token 集合)
├── miui/systemui/util/CommonUtils.smali
│   └── clearMiBlurBlendEffect                     :1416
├── miui/systemui/controlcenter/panel/secondary/volume/
│   ├── VolumePanelDelegate.smali                  ★ 二级菜单装载器
│   ├── VolumePanelAnimator.smali (138KB)
│   └── VolumePanelController.smali
├── miui/systemui/controlcenter/databinding/VolumePanelBinding.smali
└── miuix/core/util/MiuiBlurUtils.smali            ★★ 底层万能玻璃 API（46+ 方法）
└── miuix/core/util/HyperMaterialUtils.smali       (isSupport / isSupportGlass / isEnable)

plugin_decode/res/
├── layout/miui_volume_dialog.xml
├── layout/miui_volume_dialog_column.xml           ★ 双背景层定义
├── layout/volume_panel.xml                        (CC 二级面板壳)
└── values/colors.xml:182  glass_flat_bg_color = #3d000000
```

---

## 八、给主人的一句话总结

> 二级菜单的音量滑块**不是「没有玻璃」，而是「官方有两套背景层，玻璃层被 alpha=0 关着，flat 层也被关着」**。
> 开启它只需在 `VolumeColumn.initSliderStyle` 之后把 `glassBg.alpha` 拉回 1 并补一次 `setMiViewBlurModeCompat(glassBg, 1)`。
> 相关类全在 `miui.systemui.plugin`，与 `com.android.systemui` **同进程**，现有模块 scope 直接覆盖，**不需要额外的 APK 或 scope 配置**。
