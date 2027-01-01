# RESEARCH_20261204_EDGE_GLOW

> 子代理 edge-glow-research 产出（2026-12-04），Coding酱落盘。

## 1. 官方高斯模糊元素普查（课题A）

### 关键资源默认值

| 资源 | 值 |
|---|---|
| mi_blur_max_radius | 100dp (0x7f070a98) |
| mi_blur_max_radius_bionics | 72.73dp (0x7f070a99) |
| notification_container_blur_radius | 100dp (0x7f0714cf) |
| custom_lockscreen_blur_radius | 52dp (0x7f07029e) |
| keyguard_move_left_blur_radius | 80dp |

### 各元素证据结论

| 元素 | 是否 MiBlur 高斯模糊 | 证据 |
|---|---|---|
| 通知卡片 blur 态 | ✅ 明确存在 | NotificationRowBlurEffect + applyElementViewBlend，显式 materialType=0 |
| 锁屏 Keyguard 通知 | ✅ | NotificationRowBlurOnKeyguardEffect（keyguard blend 资源） |
| HUN blur | ✅ | HeadsUpNotificationBlurEffect（headsUp blend 资源） |
| 媒体控件 | ✅ | MediaViewBlurEffect |
| 模态/弹层 | ✅ 动态半径 | blurRatio2Radius(ratio, maxRadius)，maxRadius=100dp |
| 锁屏负一屏容器 | ✅ | bgBlurMode(1)+bgBlurRadius+blend #33878787 |
| 指纹提示浮层 | ✅ 固定 40px | setMiBackgroundBlurRadiusCompat(40) |
| **QS 磁贴圆** | ❌ 无 MiBlur 证据 | 磁贴背景是 drawable 资源（ic_qs_bg_*），非模糊 |
| **音量条** | ❌ 未找到证据 | volume_dialog_* 新架构无 MiBlur 调用 |
| 锁屏快捷开关 | ⚠️ 存疑 | 有 keyguard_shortcuts_blur_radius=15dp 资源但无调用点 |

★ 重要：Shade 背景动态模糊由 ShadeBlendBlurControllerImpl 统一驱动（blurRatio -> radius），这是托盘/遮罩的官方模糊基础设施。

## 2. 边缘高光描边方案对比（课题B）

| 方案 | 开销 | 视觉 | 圆角兼容 | 结论 |
|---|---|---|---|---|
| 1. setStroke 纯色 | 极低 | 纯色无渐变 | 好 | 兜底 |
| 2. 双层渐变 | 低 | 边缘质感一般 | 中 | 不推荐 |
| 3. LayerDrawable(fill + stroke层) | 低 | 可独立控 alpha/颜色/宽度 | 好 | **推荐** |
| 4. 自定义 Drawable 渐变 | 中 | 上限最高 | 复杂易裁剪bug | 不作低端默认 |

### clipToOutline 行为确认
- GradientDrawable stroke 画在 bounds 内部（内描边），outline 与 bounds 一致时不会被裁
- 外扩描边才会被 clipToOutline 裁掉 → 描边必须是内描边
- keepOutline 场景（通知行）不要覆盖官方 outlineProvider

## 3. 推荐实现

方案3：LayerDrawable([fill层, EdgeGlowStrokeDrawable])
- EdgeGlowStrokeDrawable：预建 Paint/Path/LinearGradient，只在 bounds 变化时重建，draw() 零分配
- 顶部高光 -> 底部渐隐：strokeColorTop=#59FFFFFF, strokeColorBottom=#0FFFFFFF
- 宽度 1-3px，prop 可调

完整代码见子代理输出（EdgeGlow.java：buildSimpleStrokeBackground / buildEdgeGlowBackground / EdgeGlowStrokeDrawable）。

## 4. 风险与后续验证

1. QS 磁贴圆官方无模糊 ——「给磁贴加模糊」需要自建（非官方同款），或保持纯色
2. 音量条/锁屏快捷开关需运行时 Frida 验证实际调用者
3. 描边上线前低端机 profile onDraw/GPU overdraw
4. 验收：深浅色 × 壁纸 × 圆角分组 × 锁屏/CC 截图对比
