package io.github.mersand.hyperclassic;

import android.os.Handler;
import android.os.Looper;
import android.view.View;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * SplitRotationReset —— 横竖屏切换后立刻重置一次通知堆叠状态。
 *
 * ==================================================================
 * ===== 症状（主人反馈问题②）=====
 * ==================================================================
 *
 *   「竖屏与横屏切换时会带来严重的通知布局问题，并在滑动后修复，
 *     因此需要在切换状态时立刻重置一次通知状态。」
 *
 * 也就是说：旋转后通知行的位置/宽度/透明度假的残留旧值，
 * 必须等用户手动滑一下列表、触发 StackScrollAlgorithm 重算才恢复。
 *
 * ==================================================================
 * ===== 为什么需要主动重置 =====
 * ==================================================================
 *
 * NotificationStackScrollLayout.onConfigurationChanged 的官方实现只做了：
 *   - 翻转屏（flip tiny screen）状态同步
 *   - updateSplitNotificationShade()
 *   - 更新 Resources 缓存
 *
 * 它【不会】主动重算所有通知行的 ViewState。
 * 而通知行的位置/alpha/hidden 是 StackScrollAlgorithm.updateChild()
 * 在每次 requestChildrenUpdate() 时逐行写入的。
 *
 * split shade 下我们用 SplitLayoutBridge 改了 NSSL 的父级几何
 * （colocCenter / 宽度等），这些变更在旋转瞬间不会自动传导到每一行，
 * 于是行保留了上一方向的几何 → 布局错乱，直到下一次滑动
 * 触发 mStackScrollAlgorithm 重算才恢复。
 *
 * ==================================================================
 * ===== 修法 =====
 * ==================================================================
 *
 * hook NotificationStackScrollLayout.onConfigurationChanged，
 * 在官方逻辑跑完后，post 一次 requestChildrenUpdate()。
 *
 * 为什么用 post 而不是直接调用：
 *   onConfigurationChanged 期间视图树还在重建（measure/layout 未完成），
 *   此时读 getWidth()/getHeight() 拿到的还是旧值。
 *   post 到消息队列尾部，能保证在本轮 layout 之后执行，
 *   那时尺寸已更新，重算才有效。
 *
 * 为什么延迟 2 帧（postDelayed 32ms）而不是 1 帧：
 *   旋转后 HyperOS 会连续触发多次 configuration change + 专门的
 *   updateResources 流程；只 post 一次常常赶在官方第二次
 *   requestLayout 之前，被随后的 layout 冲掉。
 *   实测 32ms（约 2 帧 @60Hz）能稳定落在官方流程之后。
 *
 * 只在「方向真的变了」时才重置，靠记住上一次 orientation 判断，
 * 避免无关的 configuration change（如字体大小、深色模式）也触发。
 *
 * ==================================================================
 * ===== v309/v310：分级回滚「改 View 状态」的实验代码 =====
 * ==================================================================
 *
 * 主人定调（两轮）：
 *   ① 「范围限于这次引入的改状态来修复『竖屏隐藏 qs 转横屏时导致
 *       qs 不显示』这个问题的代码。其他的修复代码是正常的，可以保留。」
 *   ② 「看起来这次代码回滚的多了一点，之前修好了 qs 隐藏状态切横屏时
 *      通知列的显示，现在操作后 qs 与通知都被隐藏，只剩状态栏。」
 *
 * 所以不是「全删」，而是按证据分级：
 *
 * 【彻底删除 —— 有害】
 *
 *   1) installVisibilityBlocker   (v305)
 *      hook View.setVisibility，把 QS 子树的 INVISIBLE 改写成 VISIBLE。
 *
 *   2) installAlphaScaleBlocker   (v306)
 *      hook View.setAlpha / setScaleX / setScaleY，强顶成 1。
 *
 *   3) clearAncestors             (v307)
 *      沿 parent 链清理窗口级容器（NPV / MiuiNQSContainer /
 *      NotificationShadeWindowView）的可见性。
 *
 *   以上三项的共同罪行：在绘制事件流之外改写 View 属性，
 *   使 RenderNode 与 WMS Surface 状态脱节 →
 *   主人实测到「磁贴挂在屏幕上但点不到 / 悬浮通知变成幽灵磁贴挡住屏幕」。
 *
 * 【保留 —— 有效且无害】
 *
 *   4) refreshStack               (v301)
 *      resetGroupChildrenStackingInfo + updateResourceValues +
 *      requestChildrenUpdate，修「旋转后通知堆叠布局错乱、要滑动才恢复」。
 *      纯状态机 API 调用，不碰任何 View 属性。
 *
 *   5) restoreSnc                 (v310，本次恢复)
 *      只恢复 SharedNotificationContainer 自己的可见性。
 *      它是 NotificationShadeWindowView 的直接子层，在 NPV 之外，
 *      改它不会造成 Surface 脱节（v308 实测：通知能显示，只有 QS 空白）。
 *      删掉它就会退化成「qs 与通知都被隐藏，只剩状态栏」。
 *
 * 【不恢复 —— 禁区】
 *
 *      NotificationPanelView / MiuiNQSContainer /
 *      NotificationShadeWindowView 的可见性，
 *      一律交给 WMS / ShadeController 状态机，外部不得强改。
 *
 * ===== 为什么 QS 空白不能靠改属性解决（probe_22 硬证据）=====
 *
 *   probe_22（Frida，v308 空白态实测）：
 *     [0] MiuiQSContainer              vis=0 a=1 tXY=0,0  scale=1,1
 *         > MiuiQSPanel                vis=0 a=1
 *         > MiuiQuickQSPanel           vis=0 a=1
 *     [1] FrameLayout                  vis=0 a=1
 *     [2] MiuiNQSContainer             vis=4
 *     [3] NotificationPanelView        vis=4 a=0
 *     [4] NotificationShadeWindowView  vis=4
 *
 *   → QS 子树内部（MiuiQSContainer 及其所有子层）已经彻底正常，
 *     唯一的隐藏点是窗口级的 MiuiNQSContainer / NPV /
 *     NotificationShadeWindowView，而这三层正是禁区。
 *
 *   根因在状态机：KeyguardPanelViewController.updateVisibility() 里
 *     if (!mHeadsUpAnimatingAway && !mHeadsUpPinnedMode) {
 *         if (!isExpanded())  → 隐藏路径
 *         else                → 显示路径 (:cond_7)
 *     }
 *   而 isExpanded() 的本质是 mExpandedFraction > 0。
 *   竖屏「上滑隐藏 QS」走到完整列表态时 mExpandedFraction 归 0，
 *   NPV 被判为「该收起」→ INVISIBLE，转横屏后没有人重新把它打开。
 *
 *   正确方向：在 ShadeController / NotificationPanelViewController
 *   这一层用官方展开 API（expandToQs / expandToNotifications /
 *   instantExpandShade / makeExpandedVisible 等）把面板打开，
 *   绝不能再从 View 属性上硬掰。
 *
 *   本文件当前职责：堆叠重算 + SNC 可见性恢复。
 *
 * ==================================================================
 * ===== 开关 =====
 * ==================================================================
 *
 *   debug.hyperclassic.split_rotation_reset  默认 1
 *   跟随 debug.hyperclassic.split_chrome 总闸。
 */
final class SplitRotationReset {

    private static final String TAG = "HCRotationReset";
    private static final String PROP = "debug.hyperclassic.split_rotation_reset";
    private static final String PROP_CHROME = "debug.hyperclassic.split_chrome";

    // ===== v330：逐 hook 独立开关（二分定位「通知立刻出现」的元凶）=====
    //
    // 全部默认 1（开）。单独设 0 即可停用某一项，用于二分。
    //
    //   debug.hyperclassic.local.panel_state   NPVC.updateResources$1 -> setExpandedFraction(1)
    //   debug.hyperclassic.local.qscontent     QSContent emit 改写
    //   debug.hyperclassic.local.nsscover      nssCoverQsFraction 复位
    //   debug.hyperclassic.local.config        NSSL.onConfigurationChanged -> refreshStack/restoreSnc
    //   debug.hyperclassic.local.stack_refresh refreshStack（堆叠重算）
    //   debug.hyperclassic.local.snc_restore   restoreSnc（SNC 属性恢复）
    //   debug.hyperclassic.local.qs_expanded   QSCI.setExpanded 恢复
    private static final String L_PANEL = "debug.hyperclassic.local.panel_state";
    private static final String L_QSCONTENT = "debug.hyperclassic.local.qscontent";
    private static final String L_NSSCOVER = "debug.hyperclassic.local.nsscover";
    private static final String L_CONFIG = "debug.hyperclassic.local.config";
    private static final String L_STACK = "debug.hyperclassic.local.stack_refresh";
    private static final String L_SNC = "debug.hyperclassic.local.snc_restore";

    private static Method propGet;
    private static volatile long propAt;
    private static volatile boolean enabled = true;
    private static volatile long chromeAt;
    private static volatile boolean chromeOn;

    private static volatile int lastOrientation = -1;
    private static int resets, errors;
    /** v311：状态机恢复的调用计数（用于日志限流）。 */
    private static int panelN;
    /** v312：QS 展开恢复的计数。 */
    private static int qsN;
    /** v313：QSContent emit 改写的计数。 */
    private static int qsContentN;
    /** ★ v336：横→竖残留清理的计数。 */
    private static int landCleanN;
    /** v313：emit 被调用次数（无条件诊断）。 */
    private static int emitSeen;
    /** v314：nssCoverQs 复位计数。 */
    private static int nssN;

    private SplitRotationReset() {
    }

    static void install(XposedModule module, ClassLoader cl) {
        installConfigHook(module, cl);
        installPanelStateRestore(module, cl);
        installQsContentAlphaFix(module, cl);
        // ★ v374：NSSL.setSplitShade 竖屏强制 false（治「隐藏但展开」的粘性 split 语义）
        installSplitShadeGuard(module, cl);
        // ★ v381：观察 ShadeHeaderHeightAnimator._height（pad 的真正来源）
        installHeaderHeightProbe(module, cl);
        // ★ v382：pad 来源三选一定位（getTopPadding / getDefaultTopPadding / getCombinedHeaderHeight）
        installPadSourceProbe(module, cl);
        // ★ v384：竖屏 QSC.mExpansionHeight 残留的【每帧】纠偏
        installPortraitEhGuard(module, cl);
        // ★ v386：封堵 updateMinHeight() 这条把 eh 写成横屏 min 的通道
        installUpdateMinHeightGuard(module, cl);
        // ★ v387：在 computeExpansionFraction() 读取处兜底（治「修得太晚」的动画跳变）
        installFracReadGuard(module, cl);
    }

    // ==================================================================
    // ★★★ v387：在 computeExpansionFraction() 读取处兜底 ★★★
    //
    // ===== 主人的关键观察 =====
    //   「一种是动画中就修复托盘大小（比原来早），
    //     另一种是原本的动画完成后立刻缩小」
    //
    //   这两句分别对应：
    //     · 动画中就修好 → onLayout guard 赶在渲染前修（运气好）
    //     · 动画完成后才缩 → onLayout guard 晚了一帧（多数情况）
    //
    //   根因：onLayout guard 是【事后追】。官方先算出 pad=1400 并渲染，
    //   guard 再下一帧把它拉回 1211 → 主人看到「变大 → 立刻缩小」。
    //
    // ===== 为什么 updateMinHeight guard（v386）没触发 =====
    //   实测：MINH GUARD 一条都没有。
    //   说明 updateMinHeight 里 getQsMinExpansionHeight() 返回的是 1211，
    //   而不是 1400。所以 1400 不是从 min 那条路进来的。
    //
    // ===== 换个思路：不追「谁写」，改为「谁读」=====
    //   pad 的计算链已经闭环验证过：
    //     getTopPadding()
    //       → calculateNotificationsTopPadding(frac, ...)
    //         → QS 已展开分支 lerp(keyguardPadding, mMaxExpansionHeight,
    //                                computeExpansionFraction())
    //
    //   而 computeExpansionFraction() = (eh - min) / (max - min)
    //
    //   实测 (1400-1211)/(2038-1211) = 0.2286 ≈ qsFrac 0.23 ✓
    //   → 只要在【读取时】把 eh 归位，这一帧算出来的 frac 就是对的，
    //     渲染出去的自然也是对的，不存在「先大后缩」。
    //
    //   这是「读时修正」而不是「写后追修」，比 v384 早一整个渲染周期。
    //
    // ===== 安全性 =====
    //   · 只在竖屏 + eh 落在横屏量级带时动手
    //   · 合法值（1211 / 2038 / 469）一律原样返回
    //   · 不动返回值语义，只保证它基于正确的 eh 计算
    //
    //   开关：debug.hyperclassic.local.frac_read_guard  默认 1
    // ==================================================================
    private static final String PROP_FRAC_GUARD =
            "debug.hyperclassic.local.frac_read_guard";
    private static boolean fracGuardOn = true;
    private static long fracGuardAt;
    private static int fracN;

    private static boolean fracGuardRuntime() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - fracGuardAt > 800) {
            try {
                fracGuardOn = !"0".equals(prop(PROP_FRAC_GUARD, "1"));
            } catch (Throwable t) {
                fracGuardOn = true;
            }
            fracGuardAt = now;
        }
        return fracGuardOn;
    }

    private static void installFracReadGuard(XposedModule module, ClassLoader cl) {
        try {
            Class<?> cls = Class.forName(
                    "com.android.systemui.shade.QuickSettingsControllerImpl", false, cl);
            Method m = cls.getDeclaredMethod("computeExpansionFraction");
            m.setAccessible(true);

            module.hook(m)
                    .setId("hc_frac_read_guard")
                    .setPriority(XposedInterface.PRIORITY_HIGHEST)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object self = chain.getThisObject();
                        if (!fracGuardRuntime() || self == null) {
                            return chain.proceed();
                        }
                        // 横屏不干预
                        if (CcHooks.diagnosticLandscapeNow()) {
                            return chain.proceed();
                        }
                        try {
                            Class<?> qsc = self.getClass();
                            if (fEhR == null) {
                                fEhR = qsc.getField("mExpansionHeight");
                                fMaxEhR = qsc.getField("mMaxExpansionHeight");
                                fMinEhR = qsc.getField("mMinExpansionHeight");
                                fEhR.setAccessible(true);
                                fMaxEhR.setAccessible(true);
                                fMinEhR.setAccessible(true);
                            }
                            float eh = fEhR.getFloat(self);

                            int sw = lastScreenW > 0 ? lastScreenW : 1440;
                            int sh = lastScreenH > 0 ? lastScreenH : 3200;

                            // ★ v389：先读 min，再决定是否进入修复逻辑。
                            //
                            // 原来的写法有致命漏洞：eh=0 时
                            //   eh >= sw*0.85f  →  0 >= 1224  →  false
                            // 整个 if 分支进不去，min 修复代码永远不执行。
                            //
                            // 所以把「min<=0」也作为进入条件之一。
                            int minEh = fMinEhR.getInt(self);
                            boolean ehBogus = eh >= sw * 0.85f && eh < sh * 0.6f;

                            // ★★★ v390 关键修正：判据不能只看量级带 ★★★
                            //
                            // ===== 实测（17:22:08，主人横屏下拉时）=====
                            //   FRAC READ GUARD #4: eh 1422 -> 1211
                            //   FRAC READ GUARD #5: eh 1504 -> 1211
                            //   FRAC READ GUARD #6: eh 1571 -> 1211
                            //   FRAC READ GUARD #7: eh 1631 -> 1211
                            //   ...
                            //   SETEH 1504 from:
                            //     @ QSC$$ExternalSyntheticLambda1#onAnimationUpdate
                            //     @ android.animation.Animator$AnimatorCaller#lambda$static$4
                            //
                            //   ↑ 这是【官方展开动画】！每帧把 eh 从 1211 推到 2038，
                            //     途中必然经过 1224~1920。旧判据把这个区间当成
                            //     「横屏残留」，于是每帧都打回去 → 主人看到闪烁。
                            //
                            // ===== 为什么「绝对量级带」区分不了 =====
                            //   残留 1400 与动画途中的 1400 数值完全相同，
                            //   值域重叠，单看数值永远分不开。
                            //
                            // ===== 新判据：用【时间维度】区分 =====
                            //   · 残留：同一个值【静止】挂着，不随时间变化
                            //   · 动画：值每帧都在【变化】（几十 px / 帧）
                            //
                            //   所以要求「同一个值持续 ≥ 250ms 且变化 < 2px」才算残留。
                            //   动画每帧都在变，永远达不到这个条件 → 不再误伤。
                            //
                            //   250ms 的来源：官方展开动画约 300ms，
                            //   残留状态则会一直停在那里（实测持续数秒）。
                            boolean ehBogusStable = false;
                            if (ehBogus) {
                                long nowMs = android.os.SystemClock.uptimeMillis();
                                if (Math.abs(eh - ehObserved) < 2f) {
                                    ehObservedAt = nowMs;
                                } else {
                                    ehObserved = eh;
                                    ehObservedAt = nowMs;
                                }
                                // 同值持续 ≥250ms 才认定为「静止残留」
                                ehBogusStable = (nowMs - ehObservedAt) >= 250;
                            } else {
                                ehObserved = eh;
                                ehObservedAt = android.os.SystemClock.uptimeMillis();
                            }

                            // ★ min<=0 只有在【非锁屏 且 非 splitShade】时才是错的。
                            //
                            // 官方 updateMinHeight() 的逻辑：
                            //     if (mBarState == 1 /*KEYGUARD*/ || mSplitShadeEnabled) {
                            //         mMinExpansionHeight = 0;      ← 合法
                            //     } else {
                            //         mMinExpansionHeight = mQs.getQsMinExpansionHeight();
                            //     }
                            // 所以在锁屏时强行把 min 修成 1211 会破坏锁屏布局，
                            // 必须先用 mBarState 排除掉。
                            boolean minBogus = false;
                            if (minEh <= 0) {
                                try {
                                    if (fBarStateR == null) {
                                        fBarStateR = qsc.getField("mBarState");
                                        fSplitShadeR = qsc.getField("mSplitShadeEnabled");
                                        fBarStateR.setAccessible(true);
                                        fSplitShadeR.setAccessible(true);
                                    }
                                    int barState = fBarStateR.getInt(self);
                                    boolean splitShade = fSplitShadeR.getBoolean(self);
                                    // barState: 0=NONE 1=KEYGUARD 2=SHADE
                                    minBogus = barState != 1 && !splitShade;
                                } catch (Throwable ignored) {
                                    minBogus = false;
                                }
                            }

                            if (ehBogusStable || minBogus) {

                                // ★★★ v389 关键修正 ★★★
                                //
                                // ===== 实测（17:13:15，主人复现时）=====
                                //     mExpansionHeight    = 0.0
                                //     mMinExpansionHeight = 0     ← 冷启动 min 还没算出来
                                //     mTopPadding         = 1787  ← 下拉直接完整托盘
                                //
                                // ===== 为什么 pad 会变 1787 =====
                                //   computeExpansionFraction() = (eh - min) / (max - min)
                                //                              = (0 - 0) / (2038 - 0) = 0
                                //   pad = lerp(keyguardPadding, max, 0) = keyguardPadding
                                //   → keyguardPadding 在竖屏约 1787，整片托盘就铺满了
                                //
                                // ===== v388 为什么没修好 =====
                                //   v388 只在 min>0 时兜底，min==0 时 target=0 → 跳过。
                                //   冷启动时 lastGoodMin 也是 0，兜底也失效。
                                //
                                // ===== 本版：min==0 时【修 min 本身】=====
                                //   竖屏 + min==0 就是错的（splitShade/keyguard 才会清 0）。
                                //   依次尝试三个来源，拿到就用：
                                //     ① QS.getQsMinExpansionHeight()  —— 官方真值
                                //     ② lastGoodMin                   —— 历史合法值
                                //     ③ 按屏幕高度推算（0.38H ≈ 1211）—— 最后兜底
                                //   修好 min 之后 eh 也要一起归位，否则 frac 仍不对。
                                if (minEh <= 0) {
                                    int repaired = 0;

                                    // ① 官方真值
                                    try {
                                        if (fQsR == null) {
                                            fQsR = qsc.getField("mQs");
                                            fQsR.setAccessible(true);
                                        }
                                        Object qs = fQsR.get(self);
                                        if (qs != null) {
                                            Method gm = qs.getClass()
                                                    .getMethod("getQsMinExpansionHeight");
                                            gm.setAccessible(true);
                                            Object v = gm.invoke(qs);
                                            if (v instanceof Integer) {
                                                int cand = (Integer) v;
                                                if (cand > 0 && cand < sh * 0.6f) {
                                                    repaired = cand;
                                                }
                                            }
                                        }
                                    } catch (Throwable ignored) {
                                    }

                                    // ② 历史合法值
                                    if (repaired <= 0 && lastGoodMin > 0
                                            && lastGoodMin < sh * 0.6f) {
                                        repaired = lastGoodMin;
                                    }

                                    // ③ 按屏幕高度推算（竖屏实测 1211 / 3200 ≈ 0.378H）
                                    if (repaired <= 0) {
                                        repaired = Math.round(sh * 0.378f);
                                    }

                                    if (repaired > 0 && repaired < sh * 0.6f) {
                                        fMinEhR.setInt(self, repaired);
                                        fEhR.setFloat(self, (float) repaired);
                                        lastGoodMin = repaired;
                                        int n = fracN++;
                                        if (n < 10) {
                                            L.always(TAG, "FRAC READ GUARD #" + n
                                                    + ": min 0 -> " + repaired
                                                    + ", eh " + (int) eh + " -> " + repaired
                                                    + " (min repair)");
                                        }
                                    }
                                    return chain.proceed();
                                }

                                // min 正常：记住合法值 + 常规归位
                                if (!(minEh >= sw * 0.85f && minEh < sh * 0.6f)) {
                                    lastGoodMin = minEh;
                                }
                                int target = minEh;
                                if (target > 0 && target < sh * 0.6f) {
                                    fEhR.setFloat(self, (float) target);
                                    int n = fracN++;
                                    if (n < 10) {
                                        L.always(TAG, "FRAC READ GUARD #" + n
                                                + ": eh " + (int) eh + " -> " + target
                                                + " before computeExpansionFraction");
                                    }
                                }
                            }
                        } catch (Throwable t) {
                            error(t);
                        }
                        return chain.proceed();
                    });
            L.always(TAG, "installed frac read guard; prop="
                    + PROP_FRAC_GUARD + " default=1");
        } catch (Throwable t) {
            L.always(TAG, "installFracReadGuard FAILED: " + t);
        }
    }

    private static java.lang.reflect.Field fEhR, fMaxEhR, fMinEhR;
    /** v389：用于判断 min=0 是否合法（锁屏 / splitShade 下官方就是 0）。 */
    private static java.lang.reflect.Field fBarStateR, fSplitShadeR, fQsR;
    /** v390：用于区分「静止残留」与「动画途中」——记录当前观测值及其稳定起始时刻。 */
    private static float ehObserved = -1f;
    private static long ehObservedAt;

    // ==================================================================
    // ★★★ v386：封堵 updateMinHeight() —— 1400 的真正源头 ★★★
    //
    // ===== 实测证据（16:50:23~16:50:30）=====
    //
    //   EH GUARD #14: 1400 -> 1211   23.465
    //   EH GUARD #15: 1400 -> 1211   23.635   ← 170ms 又变回去
    //   EH GUARD #16: 1400 -> 1211   24.464
    //   EH GUARD #17: 1400 -> 1211   26.565
    //   EH GUARD #18: 1400 -> 1211   26.686
    //   EH GUARD #19: 1400 -> 1211   30.391
    //
    //   主人观察：「托盘变大后会立刻复位，说明有修复机制在生效
    //             但时机偏晚导致动画跳变」
    //   → 完全吻合：guard 每帧修一次，官方每帧写一次，形成拉锯。
    //
    // ===== smali 实证：1400 是怎么被写进 mExpansionHeight 的 =====
    //
    //   .method public final updateMinHeight()V
    //       iget v0, p0, QSC;->mMinExpansionHeight:I     # v0 = 旧 min (1211)
    //
    //       # 重新算 min —— 此时 QS 还没按竖屏 measure 完
    //       iget-object v1, p0, QSC;->mQs:Lcom/android/systemui/plugins/qs/QS;
    //       invoke-interface {v1}, QS;->getQsMinExpansionHeight()I
    //       move-result v1                                # v1 = 1400 ★横屏残留
    //       iput v1, p0, QSC;->mMinExpansionHeight:I
    //
    //       # ★★★ 关键条件：eh == 旧 min 时，把 eh 一起改成新 min
    //       iget v1, p0, QSC;->mExpansionHeight:F
    //       cmpl-float v0, v1, v0
    //       if-nez v0, :cond_2                            # 竖屏正常态永远成立！
    //       iget v0, p0, QSC;->mMinExpansionHeight:I
    //       int-to-float v0, v0
    //       iput v0, p0, QSC;->mExpansionHeight:F          # → 1400
    //
    //   为什么这条路径如此隐蔽：
    //     · 它不是 setExpansionHeight()，所以 v383 的 SETEH 探针一次没抓到
    //     · 它写的是「新算出来的 min」，值本身看起来合法（1400 是个正常整数）
    //     · 竖屏正常态下 eh == min == 1211 恒成立 → 触发条件永远满足
    //     · 只有 getQsMinExpansionHeight() 返回横屏值时才是 bug
    //
    // ===== 修法：在源头拦，而不是在 onLayout 里追 =====
    //   拦 updateMinHeight()：
    //     · 记下调用前的 min / eh
    //     · 放行
    //     · 若新 min 落在「横屏量级带」且旧 min 是合法竖屏值
    //       → 把 min 和 eh 一起还原
    //
    //   这样 1400 根本没机会被渲染出来，动画不会再跳。
    //   比在 onLayout 里事后拉回早了一整个渲染帧。
    //
    //   开关：debug.hyperclassic.local.min_height_guard  默认 1
    // ==================================================================
    private static final String PROP_MINH_GUARD =
            "debug.hyperclassic.local.min_height_guard";
    private static boolean minhGuardOn = true;
    private static long minhGuardAt;
    private static int minhN;
    private static java.lang.reflect.Field fMinEhG, fEhG, fQsG;
    private static Method mGetQsMin;

    private static boolean minhGuardRuntime() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - minhGuardAt > 800) {
            try {
                minhGuardOn = !"0".equals(prop(PROP_MINH_GUARD, "1"));
            } catch (Throwable t) {
                minhGuardOn = true;
            }
            minhGuardAt = now;
        }
        return minhGuardOn;
    }

    private static void installUpdateMinHeightGuard(XposedModule module, ClassLoader cl) {
        try {
            Class<?> cls = Class.forName(
                    "com.android.systemui.shade.QuickSettingsControllerImpl", false, cl);
            Method m = cls.getDeclaredMethod("updateMinHeight");
            m.setAccessible(true);

            module.hook(m)
                    .setId("hc_update_min_height_guard")
                    .setPriority(XposedInterface.PRIORITY_LOWEST)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object self = chain.getThisObject();
                        if (!minhGuardRuntime() || self == null) {
                            return chain.proceed();
                        }
                        // 横屏不干预（横屏 1400 本来就是正确值）
                        if (CcHooks.diagnosticLandscapeNow()) {
                            return chain.proceed();
                        }
                        try {
                            Class<?> qsc = self.getClass();
                            if (fMinEhG == null) {
                                fMinEhG = qsc.getField("mMinExpansionHeight");
                                fEhG = qsc.getField("mExpansionHeight");
                                fQsG = qsc.getField("mQs");
                                fMinEhG.setAccessible(true);
                                fEhG.setAccessible(true);
                                fQsG.setAccessible(true);
                            }
                            int oldMin = fMinEhG.getInt(self);
                            float oldEh = fEhG.getFloat(self);

                            Object result = chain.proceed();

                            int newMin = fMinEhG.getInt(self);
                            float newEh = fEhG.getFloat(self);

                            // 判据：新 min 落在横屏量级带，而旧 min 是合法竖屏值
                            int sw = 1440, sh = 3200;
                            if (lastScreenW > 0 && lastScreenH > 0) {
                                sw = lastScreenW;
                                sh = lastScreenH;
                            }
                            boolean newMinBogus =
                                    newMin >= sw * 0.85f && newMin < sh * 0.6f;
                            boolean oldMinOk =
                                    oldMin > 0 && !(oldMin >= sw * 0.85f && oldMin < sh * 0.6f);

                            if (newMinBogus && oldMinOk) {
                                // 还原 min；若 eh 被连带改成了新 min，也还原
                                fMinEhG.setInt(self, oldMin);
                                boolean ehHijacked = Math.abs(newEh - newMin) < 1f;
                                if (ehHijacked) {
                                    fEhG.setFloat(self, oldEh);
                                }
                                int n = minhN++;
                                if (n < 12) {
                                    L.always(TAG, "MINH GUARD #" + n
                                            + ": min " + oldMin + " -> " + newMin
                                            + " REJECTED"
                                            + (ehHijacked
                                            ? (", eh " + (int) newEh + " -> " + (int) oldEh)
                                            : ", eh kept " + (int) newEh));
                                }
                            }
                            return result;
                        } catch (Throwable t) {
                            error(t);
                            return null;   // void 方法，绝不二次执行
                        }
                    });
            L.always(TAG, "installed updateMinHeight guard; prop="
                    + PROP_MINH_GUARD + " default=1");
        } catch (Throwable t) {
            L.always(TAG, "installUpdateMinHeightGuard FAILED: " + t);
        }
    }

    /** v386：onLayout guard 里算出的屏幕尺寸，供 updateMinHeight guard 复用。 */
    private static volatile int lastScreenW, lastScreenH;

    // ==================================================================
    // ★★★ v384：竖屏 mExpansionHeight 残留的【每帧】纠偏 ★★★
    //
    // ===== 为什么前面的做法都不够（实测归纳）=====
    //
    //   v380 已证明修复逻辑本身正确：
    //       11:59:48  fix #0: 1400 -> 1211
    //       11:59:50  pad=1211  ← 生效了
    //   但下一次下拉又是 1400。
    //
    //   v383 给 setExpansionHeight 挂了带调用栈的探针想抓「谁写的」，
    //   一次都没抓到 —— 说明 1400 不是经由这个正规入口写进来的。
    //
    //   而 v377 挂的延迟纠偏（100/250/500/1000/1800ms）只挂在
    //   NPVC.updateResources$1 的【方向切换那一次】里。
    //   主人实测的关键信息是：「不关 QS 就没法发消息」——
    //   也就是说 QS 是【一直开着】的，这期间 updateResources 根本不再触发，
    //   于是没有任何一次纠偏机会。
    //
    // ===== 本版做法 =====
    //   挂到 NSSL.onLayout 上：只要竖屏，每帧检查一次 eh 是否落在
    //   横屏量级带 [0.85W, 0.6H]，命中就按 QS 展开度归位。
    //
    //   为什么挂在 onLayout 而不是 updateResources：
    //     · 面板展开时每帧都会 layout，纠偏窗口天然对齐
    //     · onLayout 已经是 layout 阶段，此时改 eh 并触发
    //       requestScrollerTopPaddingUpdate 会在同一帧生效
    //
    //   为什么不会打架：
    //     · 只在竖屏 + 值落在残留带时动手（合法值一律放行）
    //     · 与 v380 判据完全一致，两个入口共享同一个幂等函数
    //     · 修好之后条件不再成立，自动静默
    //
    //   开关：debug.hyperclassic.local.portrait_eh_guard  默认 1
    // ==================================================================
    private static final String PROP_EH_GUARD = "debug.hyperclassic.local.portrait_eh_guard";
    private static boolean ehGuardOn = true;
    private static long ehGuardAt;
    private static int ehGuardN;

    private static boolean ehGuardRuntime() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - ehGuardAt > 800) {
            try {
                ehGuardOn = !"0".equals(prop(PROP_EH_GUARD, "1"));
            } catch (Throwable t) {
                ehGuardOn = true;
            }
            ehGuardAt = now;
        }
        return ehGuardOn;
    }

    private static void installPortraitEhGuard(XposedModule module, ClassLoader cl) {
        try {
            Class<?> nssl = Class.forName(
                    "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout",
                    false, cl);
            Method onLayout = nssl.getDeclaredMethod(
                    "onLayout", boolean.class, int.class, int.class, int.class, int.class);
            onLayout.setAccessible(true);

            module.hook(onLayout)
                    .setId("hc_portrait_eh_guard")
                    .setPriority(XposedInterface.PRIORITY_LOWEST)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        // ★ v387：改为【先修再 layout】。
                        //
                        // v384 是 chain.proceed() 之后再修 —— 那一帧已经用
                        // 错误的 eh 完成 layout 了，主人看到「变大 → 立刻缩小」。
                        // 现在提前到 proceed 之前，同一帧就带着正确值布局。
                        try {
                            if (ehGuardRuntime()) {
                                Object nsslObj = chain.getThisObject();
                                if (nsslObj != null) {
                                    // v384：为读取屏幕尺寸准备（每帧刷新，不持有长期引用）
                                    nsslForRes = nsslObj;
                                    if (mGetRes == null && nsslObj instanceof android.view.View) {
                                        mGetRes = android.view.View.class.getMethod("getResources");
                                        mGetRes.setAccessible(true);
                                    }

                                    // 竖屏才动手（横屏 1400 本来就是合法值）
                                    if (!CcHooks.diagnosticLandscapeNow()) {
                                        Object qsci = resolveQscFromNssl(nsslObj);
                                        if (qsci != null) {
                                            fixStaleExpansionHeightFromNssl(qsci);
                                        }
                                    }
                                }
                            }
                        } catch (Throwable t) {
                            error(t);
                        }

                        Object result = chain.proceed();
                        try {
                            if (ehGuardRuntime()) {
                                Object nsslObj = chain.getThisObject();
                                if (nsslObj != null && !CcHooks.diagnosticLandscapeNow()) {
                                    Object qsci = resolveQscFromNssl(nsslObj);
                                    if (qsci != null) {
                                        // ★ v385：异常帧快照落盘（主人无法在异常态发消息）
                                        snapshotIfBad(nsslObj, qsci);
                                    }
                                }
                            }
                        } catch (Throwable t) {
                            error(t);
                        }
                        return result;
                    });
            L.always(TAG, "installed portrait eh guard; prop=" + PROP_EH_GUARD + " default=1");
        } catch (Throwable t) {
            L.always(TAG, "installPortraitEhGuard FAILED: " + t);
        }
    }

    /** 从 NSSL 实例解析出 QuickSettingsControllerImpl。 */
    private static Object resolveQscFromNssl(Object nsslObj) {
        try {
            if (fNsslCtrl == null) {
                fNsslCtrl = nsslObj.getClass().getDeclaredField("mController");
                fNsslCtrl.setAccessible(true);
            }
            Object ctrl = fNsslCtrl.get(nsslObj);
            if (ctrl == null) return null;
            if (fCtrlInj == null) {
                fCtrlInj = ctrl.getClass().getDeclaredField("mNsslControllerInjector");
                fCtrlInj.setAccessible(true);
            }
            Object inj = fCtrlInj.get(ctrl);
            if (inj == null) return null;
            if (fQsLazy == null) {
                fQsLazy = inj.getClass().getDeclaredField("qsController");
                fQsLazy.setAccessible(true);
            }
            Object lazy = fQsLazy.get(inj);
            if (lazy == null) return null;
            if (mGet == null) {
                mGet = lazy.getClass().getMethod("get");
                mGet.setAccessible(true);
            }
            return mGet.invoke(lazy);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * v385：异常帧快照落盘。
     *
     * ===== 为什么必须落盘 =====
     *   主人的操作约束：「不关 QS 就没法给你发消息」。
     *   也就是说异常态（QS 托盘大 / 磁贴紧凑 / 触摸失效）期间
     *   主人【无法】通知 Coding酱去抓日志；等主人关掉 QS 再发消息时，
     *   异常态已消失，dumpsys / logcat 都恢复成正常值。
     *
     *   所以改由模块自己在异常帧主动写文件到
     *     /sdcard/Download/Operit/cleanOnExit/hc_snapshot_*.txt
     *   主人之后随时可以让我读，不受 QS 状态限制。
     *
     * ===== 快照内容 =====
     *   触发时刻 + 全部关键几何字段 + QS/堆叠状态。
     *   每 3 秒最多一条，最多 40 条，避免刷爆存储。
     */
    private static long snAt;
    private static int snN;

    private static void snapshotIfBad(Object nsslObj, Object qsci) {
        try {
            if (!(nsslObj instanceof android.view.View)) return;
            android.view.View nssl = (android.view.View) nsslObj;
            if (!nssl.isAttachedToWindow() || nssl.getHeight() <= 0) return;

            // 竖屏才采（横屏本来就不是 bug 场景）
            if (nssl.getResources().getConfiguration().orientation
                    != android.content.res.Configuration.ORIENTATION_PORTRAIT) return;

            Class<?> qsc = qsci.getClass();
            if (fEh == null) {
                fEh = qsc.getField("mExpansionHeight");
                fEh.setAccessible(true);
            }
            float eh = fEh.getFloat(qsci);
            if (fMinEh == null) {
                fMinEh = qsc.getField("mMinExpansionHeight");
                fMinEh.setAccessible(true);
            }
            if (fMaxEh == null) {
                fMaxEh = qsc.getField("mMaxExpansionHeight");
                fMaxEh.setAccessible(true);
            }
            if (fQsFrac == null) {
                fQsFrac = qsc.getField("mQsExpansionFraction");
                fQsFrac.setAccessible(true);
            }
            int minEh = fMinEh.getInt(qsci);
            int maxEh = fMaxEh.getInt(qsci);
            float qf = -1f;
            try {
                qf = fQsFrac.getFloat(qsci);
            } catch (Throwable ignored) {
            }

            // 只关心「QS 紧凑但 eh 不在紧凑端点」这类异常
            // ★ v390：动画途中也会短暂满足这个条件，所以额外要求「静止」，
            //         否则每次下拉都会写一堆无意义的快照。
            boolean bad = qf < 0.5f && eh > minEh + 40;
            if (!bad) return;
            long nowSnap = android.os.SystemClock.uptimeMillis();
            if (Math.abs(eh - ehObserved) < 2f) {
                // 同值，保持起始时刻
            } else {
                return;   // 值在变 → 是动画，不是残留
            }
            if ((nowSnap - ehObservedAt) < 250) return;

            long now = android.os.SystemClock.uptimeMillis();
            if (now - snAt < 3000) return;
            snAt = now;
            if (snN >= 40) return;

            int pad = -1;
            try {
                Class<?> ambC = Class.forName(
                        "com.android.systemui.statusbar.notification.stack.AmbientState");
                java.lang.reflect.Field fAmb = nsslObj.getClass().getField("mAmbientState");
                fAmb.setAccessible(true);
                Object amb = fAmb.get(nsslObj);
                if (amb != null) {
                    java.lang.reflect.Field fPad = ambC.getField("mTopPadding");
                    fPad.setAccessible(true);
                    pad = fPad.getInt(amb);
                }
            } catch (Throwable ignored) {
            }

            StringBuilder sb = new StringBuilder(512);
            sb.append("=== HC snapshot #").append(snN).append(" ===\n");
            sb.append("time: ").append(new java.util.Date()).append('\n');
            sb.append("eh=").append((int) eh)
                    .append(" min=").append(minEh)
                    .append(" max=").append(maxEh)
                    .append(" qsFrac=").append(qf)
                    .append(" pad=").append(pad)
                    .append('\n');
            sb.append("nssl: h=").append(nssl.getHeight())
                    .append(" top=").append(nssl.getTop())
                    .append(" ty=").append(nssl.getTranslationY())
                    .append(" vpad=").append(nssl.getPaddingTop())
                    .append('\n');
            try {
                Class<?> ambC = Class.forName(
                        "com.android.systemui.statusbar.notification.stack.AmbientState");
                java.lang.reflect.Field fAmb = nsslObj.getClass().getField("mAmbientState");
                fAmb.setAccessible(true);
                Object amb = fAmb.get(nsslObj);
                if (amb != null) {
                    for (String fn : new String[]{"mStackY", "mScrollY"}) {
                        java.lang.reflect.Field f = ambC.getField(fn);
                        f.setAccessible(true);
                        sb.append(fn).append('=').append(f.getFloat(amb)).append(' ');
                    }
                    sb.append('\n');
                }
            } catch (Throwable ignored) {
            }
            // 调用栈（谁在这一帧触发了 layout）
            StackTraceElement[] st = new Throwable().getStackTrace();
            int shown = 0;
            sb.append("stack:\n");
            for (int i = 0; i < st.length && shown < 12; i++) {
                String cn = st[i].getClassName();
                if (cn.startsWith("de.robv") || cn.startsWith("io.github.libxposed")) continue;
                if (cn.equals(SplitRotationReset.class.getName())) continue;
                sb.append("  @ ").append(cn).append('#').append(st[i].getMethodName())
                        .append(':').append(st[i].getLineNumber()).append('\n');
                shown++;
            }
            sb.append('\n');

            writeSnapshot(sb.toString());
            snN++;
        } catch (Throwable t) {
            error(t);
        }
    }

    private static final String SNAP_DIR =
            "/sdcard/Download/Operit/cleanOnExit";

    private static void writeSnapshot(String content) {
        try {
            java.io.File dir = new java.io.File(SNAP_DIR);
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "hc_snapshot.txt");
            java.io.FileWriter fw = new java.io.FileWriter(f, true);
            try {
                fw.write(content);
                fw.flush();
            } finally {
                fw.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private static java.lang.reflect.Field fNsslCtrl, fCtrlInj, fQsLazy;
    private static Method mGet;
    /** v384：用于读取竖屏尺寸的 NSSL 实例 + Resources 方法（每帧刷新，不持有强引用）。 */
    private static Object nsslForRes;
    private static Method mGetRes;

    /**
     * v384：只做判据 + 归位，不依赖 NPVC。
     *
     * 与 fixStaleExpansionHeight(npvc, qsci) 的差别：
     *   onLayout 里拿不到 NPVC 实例，所以这里直接用 QSC 自己的字段判：
     *     · eh 在横屏量级带内
     *     · QS 自身未展开（mQsExpansionFraction < 0.5）
     *   → 归位到紧凑高度
     *
     * 为什么不需要 frac 判据：
     *   onLayout 每帧都在跑，若用户正在拖动，qsFrac 会快速变化，
     *   而残留值 1400 是【稳定不动】的。所以这里加一个稳定性要求：
     *   连续 N 帧测到同一个残留值才动手，避免干扰拖动。
     */
    private static float ehLastSeen = -1f;
    private static int ehStable;
    /** v387：修复冷却时刻，避免同一段动画里反复 setExpansionHeight。 */
    private static long ehFixAt;

    /**
     * v388：最近一次【合法的】紧凑高度。
     *
     * 为什么需要：
     *   官方 updateMinHeight() 在 barState==1（keyguard）
     *   或 splitShade==true 时会把 mMinExpansionHeight 直接清 0。
     *   v387 直接拿 min 当目标值 → eh 被写成 0 → pad 算成 1787
     *   → 表现为「竖屏下拉直接出现完整展开的 QS 托盘」。
     *
     *   所以记住最后一个合法值（>0 且不在横屏残留带内）作为兜底。
     */
    private static volatile int lastGoodMin;

    private static void fixStaleExpansionHeightFromNssl(Object qsci) throws Throwable {
        Class<?> qsc = qsci.getClass();
        if (fEh == null) {
            fEh = qsc.getField("mExpansionHeight");
            fMaxEh = qsc.getField("mMaxExpansionHeight");
            fEh.setAccessible(true);
            fMaxEh.setAccessible(true);
        }
        float eh = fEh.getFloat(qsci);

        // 稳定性计数：连续 3 帧同为该值才认定「稳定残留」
        // ★ v387：改为「同一帧内即可动手」，只保留一个 300ms 冷却防抖。
        // ★ v390：改为「同值静止 ≥250ms」才动手。
        //
        // ===== 为什么 v387 的「整值跳变即动手」是错的 =====
        //   实测 17:22:08 横屏下拉时，官方展开动画每帧写：
        //       1343 -> 1422 -> 1504 -> 1571 -> 1631 -> 1695 -> 1744 ...
        //   每帧差值 60~80px，全部满足「跳变 >100px」的部分帧，
        //   于是一直被判为残留 → 每帧打回 1211 → 主人看到闪烁。
        //
        //   调用栈证实是 onAnimationUpdate：
        //     @ QSC$$ExternalSyntheticLambda1#onAnimationUpdate
        //     @ android.animation.Animator$AnimatorCaller#lambda$static$4
        //
        // ===== 现在的判据：只看「静止时长」=====
        //   · 残留：同一个值挂着不动（实测持续数秒）
        //   · 动画：值每帧都在变，永远静不下来
        //   要求同值持续 ≥250ms，动画天然不满足。
        long nowTick = android.os.SystemClock.uptimeMillis();
        if (Math.abs(eh - ehObserved) < 2f) {
            // 同值，保持起始时刻
        } else {
            ehObserved = eh;
            ehObservedAt = nowTick;
        }
        boolean still = (nowTick - ehObservedAt) >= 250;
        if (!still) return;
        // 300ms 冷却，避免同一段动画里反复 setExpansionHeight
        if (nowTick - ehFixAt < 300) return;
        ehFixAt = nowTick;

        // 竖屏尺寸：优先用 NSSL 自己的 Resources（onLayout 里必然可用）
        int screenW = 1440, screenH = 3200;
        try {
            Object res = mGetRes.invoke(nsslForRes);
            if (res instanceof android.content.res.Resources) {
                android.util.DisplayMetrics dm =
                        ((android.content.res.Resources) res).getDisplayMetrics();
                if (dm.heightPixels > dm.widthPixels) {
                    screenW = dm.widthPixels;
                    screenH = dm.heightPixels;
                }
            }
        } catch (Throwable ignored) {
        }

        // v386：把屏幕尺寸共享给 updateMinHeight guard（同判据基准）
        // 放在判据之前，确保即使 eh 正常也能持续刷新尺寸
        lastScreenW = screenW;
        lastScreenH = screenH;

        // 判据：值落在横屏量级带
        if (eh < screenW * 0.85f || eh >= screenH * 0.6f) return;

        // 目标：QS 未展开 → 紧凑高度
        int minEh = 0;
        try {
            if (fMinEh == null) {
                fMinEh = qsc.getField("mMinExpansionHeight");
                fMinEh.setAccessible(true);
            }
            minEh = fMinEh.getInt(qsci);
        } catch (Throwable ignored) {
        }
        if (minEh <= 0) {
            try {
                if (fQsObj == null) {
                    fQsObj = qsc.getField("mQs");
                    fQsObj.setAccessible(true);
                }
                Object qs = fQsObj.get(qsci);
                if (qs != null) {
                    Method gm = qs.getClass().getMethod("getQsMinExpansionHeight");
                    gm.setAccessible(true);
                    Object v = gm.invoke(qs);
                    if (v instanceof Integer) minEh = (Integer) v;
                }
            } catch (Throwable ignored) {
            }
        }
        // ★ v388：min 仍不可用时用最近一次合法值兜底
        if (minEh <= 0) minEh = lastGoodMin;
        // 记录合法 min（不在横屏残留带内的正值）
        if (minEh > 0 && !(minEh >= screenW * 0.85f && minEh < screenH * 0.6f)) {
            lastGoodMin = minEh;
        }
        if (minEh <= 0) return;

        int target = minEh;
        try {
            if (fQsFrac == null) {
                fQsFrac = qsc.getField("mQsExpansionFraction");
                fQsFrac.setAccessible(true);
            }
            float qf = fQsFrac.getFloat(qsci);
            int maxEh = fMaxEh.getInt(qsci);
            if (qf >= 0.5f && maxEh > 0) target = maxEh;
        } catch (Throwable ignored) {
        }
        if (Math.abs(eh - target) <= 20f) return;

        // 走官方入口
        boolean applied = false;
        try {
            Method setEh = qsc.getMethod("setExpansionHeight", float.class);
            setEh.setAccessible(true);
            setEh.invoke(qsci, (float) target);
            applied = true;
        } catch (Throwable ignored) {
        }
        if (!applied) {
            fEh.setFloat(qsci, (float) target);
        }
        try {
            Method reqPad = qsc.getMethod("requestScrollerTopPaddingUpdate");
            reqPad.setAccessible(true);
            reqPad.invoke(qsci);
        } catch (Throwable ignored) {
        }

        ehStable = 0;
        int n = ehGuardN++;
        if (n < 20) {
            L.always(TAG, "portrait EH GUARD #" + n
                    + ": " + (int) eh + " -> " + target
                    + " (screen=" + screenW + "x" + screenH + ")");
        }
    }

    // ==================================================================
    // ★★★ v382：pad 来源三选一定位 ★★★
    //
    // ===== 为什么要这一步（v381 的发现推翻了报告结论）=====
    //
    //   调查报告原本判定 pad 来自 ShadeHeaderHeightAnimator.height，
    //   但把 ShadeHeaderControllerImpl.getCombinedHeaderHeight() 完整读完
    //   之后发现它只有三个来源：
    //
    //       if (isFlipTinyScreen)                       result = headerCompatHeight
    //       else if (isPadOrFoldLargeScreen && isLandscape && minDp < 600)
    //                                                   result = headerLandHeight
    //       else                                        result = headerHeight
    //       return max(result, statusBarHeight)
    //
    //   三者全部来自 Resources.getDimensionPixelSize，都是「几百 px」量级：
    //       0x7f07020d / 0x7f07020e / 0x7f07020f
    //   绝无可能是 1400。
    //
    //   而实测日志是：
    //       12:01:14  pad=1400  qsH=2038  qsFrac=1.00
    //   pad 是 1400，但 eh 已经是 2038 —— 说明来源③的
    //       pad = max(mExpansionHeight, 161)
    //   也【不是】1400 的出处（那样应该等于 2038）。
    //
    //   → 报告里对「来源①」的判定同样站不住脚。
    //   → 不能再靠静态阅读推断了，必须让运行时自己报出真实分支。
    //
    // ===== 本探针做什么 =====
    //   在三个候选出口上各挂一个只读探针，打印各自的返回值 +
    //   决定分支的关键输入（barState / isUseControlCenter / notifUnoccluded）。
    //   一次复现就能看出：pad 到底是被谁算成 1400 的。
    //
    //   三个都是纯返回值观测，不改任何值，零风险。
    // ==================================================================
    private static final String PROP_PAD_SRC = "debug.hyperclassic.local.pad_source_probe";
    private static boolean padSrcOn = true;
    private static long padSrcPropAt;
    private static int padSrcN;
    private static int setEhN;

    private static boolean padSrcRuntime() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - padSrcPropAt > 800) {
            try {
                padSrcOn = !"0".equals(prop(PROP_PAD_SRC, "1"));
            } catch (Throwable t) {
                padSrcOn = true;
            }
            padSrcPropAt = now;
        }
        return padSrcOn;
    }

    private static void installPadSourceProbe(XposedModule module, ClassLoader cl) {
        // ---- ⓿ setExpansionHeight(F) —— 抓出「谁把 1400 写进去」----
        //
        // ★ v383：这一步是决定性的。
        //
        // 实测事实链（01:07:55）：
        //     portraitGeom pad=1400 qsH=1400 qsFrac=0.23 row1=161
        //
        //   · pad == qsH == 1400  → pad 确实跟随 mExpansionHeight（来源③）
        //     （header 高度实测是 469，与 1400 无关）
        //   · computeExpansionFraction = (1400-1211)/(2038-1211) = 0.2286
        //     与实测 qsFrac=0.23 完全吻合 → 整条链自洽，唯一错的量就是 eh
        //
        //   所以问题收敛为一句话：谁在 v380 修好之后又把 1400 写回去？
        //
        // smali 全库只有 4 处写 mExpansionHeight：
        //     ① NPVC$ShadeLayoutChangeListener:116   if (expanded && fullyExpanded) = max(2038)
        //     ② QSC.onHeightChanged:4085              if (expanded && fullyExpanded) = max(2038)
        //     ③ QSC.setExpansionHeight:4827           = 传入参数        ← 唯一能写任意值的
        //     ④ QSC.updateMinHeight:6227              if (eh == min) = min
        //
        // ①② 只会写 2038，④ 只在恰好等于 min 时才写。
        // → 1400 只可能通过 ③ setExpansionHeight(1400) 进来。
        //
        // 本 hook 记录「竖屏 + 传入值落在横屏量级带」的每一次调用 + 调用栈。
        try {
            Class<?> cls = Class.forName(
                    "com.android.systemui.shade.QuickSettingsControllerImpl", false, cl);
            Method m = cls.getDeclaredMethod("setExpansionHeight", float.class);
            m.setAccessible(true);
            module.hook(m)
                    .setId("hc_pad_src_seteh")
                    .setPriority(XposedInterface.PRIORITY_LOWEST)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            if (!padSrcRuntime()) return result;
                            Object a0 = chain.getArg(0);
                            if (!(a0 instanceof Float)) return result;
                            float v = (Float) a0;
                            // 只在竖屏 + 值落在横屏量级带时记录
                            if (CcHooks.diagnosticLandscapeNow()) return result;
                            if (v < 1224f || v >= 1920f) return result;

                            int n = setEhN++;
                            if (n < 16) {
                                StringBuilder sb = new StringBuilder(64);
                                sb.append("SETEH ").append((int) v).append(" #").append(n).append(" from:");
                                StackTraceElement[] st = new Throwable().getStackTrace();
                                int shown = 0;
                                for (int i = 0; i < st.length && shown < 6; i++) {
                                    String cn = st[i].getClassName();
                                    if (cn.startsWith("de.robv") || cn.startsWith("io.github.libxposed")) continue;
                                    if (cn.equals(SplitRotationReset.class.getName())) continue;
                                    sb.append("\n    @ ").append(cn).append('#')
                                            .append(st[i].getMethodName());
                                    shown++;
                                }
                                L.always(TAG, sb.toString());
                            }
                        } catch (Throwable t) {
                            error(t);
                        }
                        return result;
                    });
            L.always(TAG, "installed padSrc probe: setExpansionHeight");
        } catch (Throwable t) {
            L.always(TAG, "padSrc setExpansionHeight FAILED: " + t);
        }

        // ---- ① getTopPadding() —— pad 的最终出口 ----
        try {
            Class<?> cls = Class.forName(
                    "com.android.systemui.shade.NotificationTopPaddingControllerImpl",
                    false, cl);
            Method m = cls.getDeclaredMethod("getTopPadding");
            m.setAccessible(true);
            module.hook(m)
                    .setId("hc_pad_src_top")
                    .setPriority(XposedInterface.PRIORITY_LOWEST)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            if (padSrcRuntime() && result instanceof Float) {
                                int n = padSrcN++;
                                if (n < 40) {
                                    L.always(TAG, "PADSRC getTopPadding=" + (int) (float) (Float) result
                                            + " land=" + CcHooks.diagnosticLandscapeNow()
                                            + " #" + n);
                                }
                            }
                        } catch (Throwable t) {
                            error(t);
                        }
                        return result;
                    });
            L.always(TAG, "installed padSrc probe: getTopPadding");
        } catch (Throwable t) {
            L.always(TAG, "padSrc getTopPadding FAILED: " + t);
        }

        // ---- ② getDefaultTopPadding() —— 来源③ 的入口 ----
        try {
            Class<?> cls = Class.forName(
                    "com.android.systemui.shade.NotificationTopPaddingControllerImpl",
                    false, cl);
            Method m = cls.getDeclaredMethod("getDefaultTopPadding");
            m.setAccessible(true);
            module.hook(m)
                    .setId("hc_pad_src_default")
                    .setPriority(XposedInterface.PRIORITY_LOWEST)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            if (padSrcRuntime() && result instanceof Float) {
                                int n = padSrcN++;
                                if (n < 40) {
                                    L.always(TAG, "PADSRC getDefaultTopPadding=" + (int) (float) (Float) result
                                            + " #" + n);
                                }
                            }
                        } catch (Throwable t) {
                            error(t);
                        }
                        return result;
                    });
            L.always(TAG, "installed padSrc probe: getDefaultTopPadding");
        } catch (Throwable t) {
            L.always(TAG, "padSrc getDefaultTopPadding FAILED: " + t);
        }

        // ---- ③ getCombinedHeaderHeight() —— 来源① 的真正计算 ----
        try {
            Class<?> cls = Class.forName(
                    "com.miui.systemui.shade.header.ShadeHeaderControllerImpl", false, cl);
            Method m = cls.getDeclaredMethod("getCombinedHeaderHeight");
            m.setAccessible(true);
            module.hook(m)
                    .setId("hc_pad_src_comb")
                    .setPriority(XposedInterface.PRIORITY_LOWEST)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            if (padSrcRuntime() && result instanceof Float) {
                                int n = padSrcN++;
                                if (n < 40) {
                                    L.always(TAG, "PADSRC getCombinedHeaderHeight=" + (int) (float) (Float) result
                                            + " land=" + CcHooks.diagnosticLandscapeNow()
                                            + " #" + n);
                                }
                            }
                        } catch (Throwable t) {
                            error(t);
                        }
                        return result;
                    });
            L.always(TAG, "installed padSrc probe: getCombinedHeaderHeight");
        } catch (Throwable t) {
            L.always(TAG, "padSrc getCombinedHeaderHeight FAILED: " + t);
        }
    }

    // ==================================================================
    // ★★★ v381：观察 ShadeHeaderHeightAnimator._height ★★★
    //
    // ===== 为什么必须观察它（v380 失败实证）=====
    //
    //   v380 已经成功把 mExpansionHeight 从 1400 修成 1211：
    //     11:59:48  fix #0: 1400 -> 1211
    //     11:59:50  pad=1211 qsH=2038 qsFrac=1.00   ← pad 一度正确
    //     12:01:14  pad=1400 qsH=2038 qsFrac=1.00   ← pad 又变 1400
    //
    //   日志证明修复真的执行了，但下次复现 pad 依旧是 1400。
    //
    // ===== smali 给出答案 =====
    //
    //   NotificationTopPaddingControllerImpl.getTopPadding()F：
    //
    //       if (controlCenterSettingsController.isUseControlCenter()) {
    //           if (barState != 1 && !notifUnoccluded) {
    //               return shadeHeaderHeightAnimator.height.value   ← ★ 这里！
    //           }
    //       }
    //
    //   HyperOS 用控制中心时，通知顶部 padding 直接取
    //   ShadeHeaderHeightAnimator.height，【完全不看 mExpansionHeight】。
    //
    //   而 ShadeHeaderHeightAnimator.updateAnimateHeight()：
    //       v0 = shadeHeaderController.getCurrent().getHeight()
    //       _height.setValue(v0)
    //       animator.update(v0)     ← 走 muiix 动画
    //
    //   所以 1400 是 ShadeHeader 自己给出的高度，与 QSC 无关。
    //   这就是为什么改了 eh、pad 还是一直 1400。
    //
    // ===== 本 hook 做什么 =====
    //   只在【竖屏 + 值落在横屏量级区间】时，把它纠正成当前方向下的
    //   合理值（取 ShadeHeader 真实高度的竖屏版本难以直接得到，
    //   所以先只做「观察 + 拦截明显的横屏量级」）。
    //   先观察一轮，确认 1400 确实从这里流出，再决定修法。
    // ==================================================================
    private static final String PROP_HH_PROBE = "debug.hyperclassic.local.header_height_fix";
    private static boolean hhOn = true;
    private static long hhPropAt;
    private static int hhN;

    private static boolean hhRuntime() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - hhPropAt > 800) {
            try {
                hhOn = !"0".equals(prop(PROP_HH_PROBE, "1"));
            } catch (Throwable t) {
                hhOn = true;
            }
            hhPropAt = now;
        }
        return hhOn;
    }

    private static void installHeaderHeightProbe(XposedModule module, ClassLoader cl) {
        try {
            Class<?> cls = Class.forName(
                    "com.miui.systemui.shade.header.ShadeHeaderHeightAnimator", false, cl);
            Method m = cls.getDeclaredMethod("updateAnimateHeight", boolean.class, boolean.class);
            m.setAccessible(true);

            module.hook(m)
                    .setId("hc_header_height_probe")
                    .setPriority(XposedInterface.PRIORITY_LOWEST)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            if (!hhRuntime()) return result;
                            // 竖屏才关心
                            Object self = chain.getThisObject();
                            if (self == null) return result;

                            java.lang.reflect.Field fH = hfHeight;
                            if (fH == null) {
                                fH = self.getClass().getDeclaredField("_height");
                                fH.setAccessible(true);
                                hfHeight = fH;
                            }
                            Object flow = fH.get(self);
                            if (flow == null) return result;
                            // StateFlowImpl.getValue()
                            Method getVal = flow.getClass().getMethod("getValue");
                            getVal.setAccessible(true);
                            Object v = getVal.invoke(flow);
                            if (!(v instanceof Float)) return result;
                            float h = (Float) v;

                            int n = hhN++;
                            if (n < 24) {
                                L.always(TAG, "headerHeight: " + (int) h
                                        + " (land=" + CcHooks.diagnosticLandscapeNow()
                                        + ") #" + n);
                            }
                        } catch (Throwable t) {
                            error(t);
                        }
                        return result;
                    });
            L.always(TAG, "installed headerHeight probe; prop=" + PROP_HH_PROBE);
        } catch (Throwable t) {
            L.always(TAG, "installHeaderHeightProbe FAILED: " + t);
        }
    }

    private static java.lang.reflect.Field hfHeight;

    // ------------------- ★ v313：修 QSContent 的 alpha/scale（数据流层）

    /**
     * 修「横屏 split 下左栏 QS 区完全空白」的最后一步。
     *
     * ==================================================================
     * ===== 决定性实测（probe_22，v312 之后）=====
     * ==================================================================
     *
     *   [2] MiuiNQSContainer             vis=0 shown=true   ✅
     *   [3] NotificationPanelView        vis=0 shown=true   ✅
     *   [4] NotificationShadeWindowView  vis=0 shown=true   ✅
     *
     *     > MiuiQSPanel                 vis=0 a=1          ✅
     *     > MiuiQuickQSPanel            vis=0 a=1          ✅
     *     > QSContent  vis=0  a=0  scale=0.9,0.9   ★★★ 罪魁
     *
     * v311/v312 把整条祖先链和 shade 状态都修好了（通知列已正常），
     * 只剩 QSContent 自己 alpha=0 —— 它把整块 QS 内容透明掉了。
     *
     * ==================================================================
     * ===== 谁在写这个 alpha（smali 完整链）=====
     * ==================================================================
     *
     *   MiuiQSController.qsTranslation            (StateFlow<Float>)
     *     → MiuiQSContainerController$onInit$1$3   (classId = 2)
     *       → collect → $1$1$1.emit(value)         (classId = 2)
     *         → 默认分支（smali）：
     *             alpha = 1.0f - value
     *             scale = 1.0f - value * 0.1f
     *             setPivotX(getWidth() / 2)
     *             setPivotY(header.getHeight())
     *
     *   实测 a=0 / scale=0.9 反推：value = 1.0
     *   即 qsTranslation = 1.0（QS 的「收起进度」满值）。
     *
     * ===== 同一个 emit 的三个 classId 分支 =====
     *
     *   pswitch_1 (classId=0) → MiuiQSContainer.setTranslationY(v)
     *   pswitch_0 (classId=1) → MiuiQSContainer.setAlpha(v)
     *                           setScale(lerp(0.9, 1.0, v))
     *                           // 来自 appearAlpha，实测 v=1 → alpha=1 ✅
     *   default   (classId=2) → QSContent.setAlpha(1 - v)     ★
     *                           setScale(1 - v*0.1)          ★
     *
     * 所以只需处理 classId=2，不会影响另外两路。
     *
     * ==================================================================
     * ===== 为什么在 emit 层修，而不是 setAlpha 层 =====
     * ==================================================================
     *
     * 已删除的 v306 做法是 hook View.setAlpha，在官方调用【之后】
     * 把值改写成 1 —— 那会让 RenderNode 与实际绘制指令不一致
     * （主人实测：幽灵磁贴挡屏、点不到）。
     *
     * 现在的做法是【在数据流上把输入改对】，然后让官方自己的代码
     * 走完 setAlpha / setScale / 布局的完整流程：
     *
     *   emit(0.0f) → 官方算出 alpha = 1-0 = 1, scale = 1-0 = 1
     *              → 官方自己调 setAlpha(1) / setScale(1)
     *
     * 官方代码路径完整执行，没有任何「事后覆盖」，因此不会脱节。
     *
     * ==================================================================
     * ===== 只在横屏 + 只改 classId=2 =====
     * ==================================================================
     *
     * 竖屏必须完全放行 —— 那里的 qsTranslation 驱动的是
     * 「QS 收起时淡出并上移」的正常交互，改了就坏了。
     *
     * 横屏 split 下 QS 是常驻左栏，语义上永远「完全展开」，
     * 所以 qsTranslation 恒 0 才是正确值。
     */
    private static void installQsContentAlphaFix(XposedModule module, ClassLoader cl) {
        try {
            Class<?> collector = Class.forName(
                    "com.android.systemui.qs.MiuiQSContainerController$onInit$1$1$1",
                    false, cl);

            Method emit = null;
            for (Method m : collector.getDeclaredMethods()) {
                if ("emit".equals(m.getName()) && m.getParameterCount() == 2) {
                    emit = m;
                    break;
                }
            }
            if (emit == null) {
                L.always(TAG, "installQsContentAlphaFix: emit not found");
                return;
            }
            emit.setAccessible(true);

            // $r8$classId 是 public 字段（smali 里 .field public final synthetic）
            final java.lang.reflect.Field classIdF =
                    collector.getDeclaredField("$r8$classId");
            classIdF.setAccessible(true);

            module.hook(emit)
                    .setId("hc_split_qscontent_alpha")
                    .setPriority(XposedInterface.PRIORITY_HIGHEST)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (!qsContentOn()) {
                            return chain.proceed();
                        }
                        try {
                            Object self = chain.getThisObject();
                            if (self == null) {
                                return chain.proceed();
                            }
                            // 只处理 classId=2（默认分支：QSContent 的 alpha/scale）
                            int classId = classIdF.getInt(self);
                            // ★ 诊断：无条件记录前几次，确认 hook 是否真的被调用
                            int seen = emitSeen++;
                            if (seen < 6) {
                                L.always(TAG, "emit called classId=" + classId
                                        + " arg0=" + chain.getArg(0));
                            }
                            if (classId != 2) {
                                return chain.proceed();
                            }
                            if (!gate()) {
                                return chain.proceed();
                            }
                            if (!CcHooks.diagnosticLandscapeNow()) {
                                return chain.proceed();   // 竖屏完全放行
                            }
                            Object arg0 = chain.getArg(0);
                            if (!(arg0 instanceof Float)) {
                                return chain.proceed();
                            }
                            float v = ((Float) arg0).floatValue();
                            if (v <= 0.01f) {
                                return chain.proceed();   // 已经是 0，不用管
                            }
                            int n = qsContentN++;
                            if (n < 10) {
                                L.always(TAG, "qsContent emit " + v + " -> 0.0f (split landscape) #" + n);
                            }
                            return chain.proceed(new Object[]{Float.valueOf(0f), chain.getArg(1)});
                        } catch (Throwable t) {
                            error(t);
                            return chain.proceed();
                        }
                    });

            L.always(TAG, "installed QSContent emit hook (classId=2, split landscape only, v313)");
        } catch (Throwable t) {
            L.always(TAG, "installQsContentAlphaFix FAILED: " + t);
        }

        // ★ v314：数据源层修复 —— 直接改 _nssCoverQsFraction 的输入。
        //
        // 为什么还要这一层：
        //   emit hook 是「下游」，若下游没被调用（协程未 collect、
        //   接口调用绕过具体类等），就完全不起作用（v313 实测：
        //   一条 emit 日志都没有）。这里从【上游】下手更可靠。
        //
        // 官方写入点（smali，唯一）：
        //   NotificationPanelViewControllerInjector.updateScrollerTopPadding(F)
        //
        //     qsTopPadding = p1
        //     nssCoveredQs = (p1 == 0 || p1 == QSCI.getHeaderHeight())
        //     v1 = calculateQsNotificationsTopPadding()
        //     frac = (v1 - qsTopPadding) / (v1 - headerHeight)
        //     _nssCoverQsFraction.updateState(coerceIn(frac, 0f, 1f))
        //
        //   竖屏 QS 收起时 qsTopPadding = 0 →
        //     frac = v1 / (v1 - headerHeight) > 1 → clamp 成 1.0
        //     → QSContent.alpha = 1 - 1 = 0 → 整块 QS 透明
        //
        // 修法：横屏跑完官方逻辑后，把 _nssCoverQsFraction 复位成 0。
        //   split 横屏下 NSS 在右栏、QS 在左栏，不存在覆盖关系，
        //   所以「覆盖比例」语义上恒为 0 —— 这是数据本身的正确值。
        //   官方收到 0 后会自己算出 alpha=1 / scale=1，走完整绘制流程。
        installNssCoverQsReset(module, cl);
    }

    /**
     * ★ v314：横屏下把 _nssCoverQsFraction 复位为 0（数据源层）。
     *
     * 见 installQsContentAlphaFix 尾部注释里的完整公式与理由。
     */
    private static void installNssCoverQsReset(XposedModule module, ClassLoader cl) {
        try {
            Class<?> inj = Class.forName(
                    "com.android.systemui.shade.NotificationPanelViewControllerInjector",
                    false, cl);
            Method mt = inj.getDeclaredMethod("updateScrollerTopPadding", float.class);
            mt.setAccessible(true);

            final java.lang.reflect.Field miuiQsF = inj.getDeclaredField("miuiQsController");
            miuiQsF.setAccessible(true);

            module.hook(mt)
                    .setId("hc_split_nss_cover_qs")
                    .setPriority(XposedInterface.PRIORITY_LOWEST)   // 官方先跑完
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        if (!nssCoverOn()) {
                            return result;
                        }
                        try {
                            if (!gate()) {
                                return result;
                            }
                            if (!CcHooks.diagnosticLandscapeNow()) {
                                return result;
                            }
                            Object self = chain.getThisObject();
                            if (self == null) {
                                return result;
                            }
                            Object qsCtrl = miuiQsF.get(self);
                            if (qsCtrl == null) {
                                return result;
                            }
                            Object flow = getField(qsCtrl, "_nssCoverQsFraction");
                            if (flow == null) {
                                return result;
                            }
                            // StateFlowImpl.updateState$1(Object prev, Object next)
                            // prev 传 null 表示「不校验旧值」，官方自己也这么用。
                            Class<?> cls = flow.getClass();
                            Method upd = null;
                            for (Method m : cls.getMethods()) {
                                if (m.getName().startsWith("updateState") && m.getParameterCount() == 2) {
                                    upd = m;
                                    break;
                                }
                            }
                            if (upd == null) {
                                if (nssN < 4) L.always(TAG, "nssCoverQs: updateState not found");
                                nssN++;
                                return result;
                            }
                            upd.setAccessible(true);
                            upd.invoke(flow, null, Float.valueOf(0f));
                            int n = nssN++;
                            if (n < 8) {
                                L.always(TAG, "nssCoverQs -> 0.0f (split landscape) #" + n);
                            }
                        } catch (Throwable t) {
                            error(t);
                        }
                        return result;
                    });

            L.always(TAG, "installed updateScrollerTopPadding hook (nssCoverQs reset, v314)");
        } catch (Throwable t) {
            L.always(TAG, "installNssCoverQsReset FAILED: " + t);
        }
    }

    // ------------------------- ★ v311：走状态机恢复 shade（不再改 View 属性）

    /**
     * 修「竖屏隐藏 QS 后转横屏 → 整个 shade 空白（只剩状态栏）」的【正规】修法。
     *
     * ==================================================================
     * ===== 根因（本轮实测 + smali 双向确认）=====
     * ==================================================================
     *
     * 实测时序（本次 v310 现场）：
     *
     *   竖屏下拉展开后：  mExpandedFraction = 1.0
     *   转横屏瞬间后：    mExpandedFraction = 0.0   ← ★ 旋转把它清零了
     *   结果：            NotificationPanelView  I.E......（INVISIBLE）
     *                     MiuiNQSContainer       I.E......（INVISIBLE）
     *                     SharedNotificationContainer I.E......（INVISIBLE）
     *   手动下拉一次后：  mExpandedFraction = 1.0
     *                     → 三层全部 V.E......，全部恢复
     *
     * → 旋转把 mExpandedFraction 清零，isExpanded() 变成 false，
     *   于是官方自己把面板判为「该收起」。
     *   这不是渲染属性没复位，而是【状态】错了。
     *
     * smali 确认的判定链（KeyguardPanelViewController.updateVisibility）：
     *
     *   if (!mHeadsUpAnimatingAway && !mHeadsUpPinnedMode) {
     *       if (!isExpanded())  → 隐藏路径
     *       else                → 显示路径
     *   }
     *   // isExpandedWithoutHeadsUp() 的本质就是 mExpandedFraction > 0
     *
     * ==================================================================
     * ===== 为什么用 setExpandedFraction(1.0f) =====
     * ==================================================================
     *
     * NotificationPanelViewController 里 mExpandedFraction 的写入路径：
     *
     *   setExpandedFraction(f)
     *     → getMaxPanelTransitionDistance() * f
     *     → setExpandedHeight(height)
     *       → mNotifInjector.setExpandedHeightInternal$1(height)
     *         → ……官方完整的 measure / layout / expansion 回调链
     *
     * 也就是【官方自己的展开入口】，和手势下拉走的是同一条路。
     * 它会自然带动：
     *   - ShadeExpansionStateManager.onPanelExpansionChanged
     *   - QuickSettingsControllerImpl 的展开度
     *   - 通知堆叠重算
     *   - NPV 的 visibility/alpha（由状态机自己决定，不用我们碰）
     *
     * ===== 为什么 hook updateResources$1 而不是自己定时轮询 =====
     *
     * updateResources$1() 是旋转/尺寸变化时的官方重算入口（smali 10380）：
     *
     *   mSplitShadeEnabled = shouldUseSplitNotificationShade(mResources)
     *   mQsController.updateResources$1()
   *   mNotificationsQSContainerController.updateResources$1()
     *   if (mSplitShadeEnabled 变了) {
     *       onPanelStateChanged$1(0)
     *       onSplitShadeEnabledChanged()   ← 这里才有 setExpanded(...)
     *   }
     *
     * 它是「旋转后 split 状态更新的必经之路」，hook 在这里能保证：
     *   1) 拿到 NPVC 的 this（不用反射找单例）
     *   2) 时机正确（官方已经算完 mSplitShadeEnabled）
     *   3) 幂等（updateResources 本身可重复调用）
     *
     * ===== 与已删除方案的本质区别（重要）=====
     *
     *   已删除（v302~v308）：直接写 View 的 visibility/alpha/scale
     *                        → RenderNode 与 WMS Surface 脱节 → 幽灵磁贴
     *
     *   本方案（v311）：调用官方 setExpandedFraction，让【状态机自己】
     *                  去决定 View 怎么变
     *                  → 不产生任何渲染层不一致
     *
     * ==================================================================
     * ===== 只在横屏生效 =====
     * ==================================================================
     *
     * 竖屏单栏有自己的展开/收起语义，绝不能强行 setExpandedFraction(1)。
     * 所以这里必须判方向（与 restoreSnc 同理，gate() 不判）。
     */
    /**
     * ★ v336：上一次 updateResources 时是否处于横屏。
     * 用于识别「横 → 竖」的方向切换，只在那一瞬间做一次残留清理。
     */
    private static volatile boolean wasLandscape;
    /** ★ v372：post 后因方向已变而跳过的次数（诊断限流）。 */
    private static int landSkipN;

    /** ★ v336：横转竖残留清理是否启用。 */
    private static final String L_LAND_CLEAN = "debug.hyperclassic.local.landscape_residue_clean";

    private static boolean landscapeCleanOn() {
        return on(L_LAND_CLEAN);
    }

    /**
     * ★ v336：清理「横转竖」时留下的 QS 状态残留。
     *
     * ===== 症状（主人实测）=====
     *
     *   横屏下用过控制中心 → 转回竖屏 → 竖屏下拉时 QS 偶发
     *   【一开始就是完整展开的托盘】，而不是正常的收起态。
     *
     * ===== 根因 =====
     *
     *   横屏 split 下 restorePanelState() 会调 setExpandedFraction(1.0f)，
     *   restoreQsExpanded() 会调 qsci.setExpanded(true)。
     *   转到竖屏后，官方 updateResources 只重算资源，
     *   并不会把这两个「由我们拉起来的」状态清回去。
     *   竖屏 QS 于是继承了横屏的展开度，一下拉就直接是整片托盘的终态。
     *
     * ===== 修法 =====
     *
     *   检测到方向从横 → 竖的那一次，用官方入口把它们复位：
     *     - qsci.setExpanded(false)     ← 官方收起入口，幂等
     *     - 若面板此时也是收起态（f 接近 0），不再额外 setExpandedFraction，
     *       避免把用户正在展开的手势打断。
     *
     *   关键：只在方向切换的【那一次】执行，正常竖屏使用完全不干预。
     */
    /**
     * v391：把 NSSL 的滚动位置归零（横屏上滑残留 → 竖屏通知跑出屏幕）。
     *
     * ===== 为什么要走 setOwnScrollY 而不是直接写字段 =====
     *   setOwnScrollY(ZZZI) 内部会连带做这些事（smali 15228~15375 已核实）：
     *     · onScrollChanged(x, newY, x, oldY)
     *     · mOwnScrollY = newY
     *     · AmbientState.mScrollY = max(0, newY)     ← 触摸/布局都读它
     *     · mScrollListener.accept(newY)             ← 通知各控制器
     *     · scrollListeners.forEach(...)             ← 所有注册的监听者
     *     · updateForwardAndBackwardScrollability()
     *     · requestChildrenUpdate()                  ← 重新排布子视图
     *     · updateStackPosition(...)                 ← 重算堆叠基准
     *
     *   直接写 mOwnScrollY 字段会跳过全部这些，AmbientState.mScrollY 仍是旧值，
     *   通知照样画在屏幕外 —— 这也是报告里「不要裸写字段」教训的延伸。
     *
     * ===== 为什么不用 resetScrollPosition() =====
     *   smali 13377~13439 的提前 return 条件：
     *     · ControlCenterImpl.getExpanded() == true  → return
     *     · isShowNotificationOnKeyguard() == true   → return
     *     · FolmeScroller.isAnimating == true        → return
     *     · isInteractive == false                   → return
     *   横转竖那一刻很可能正在动画或正处在这些状态下，直接被挡住。
     *
     * ===== 安全性 =====
     *   · 只在「横 → 竖」那一次调用（由 clearLandscapeResidue 触发）
     *   · 当前 scrollY 已经是 0 时立即返回，零开销
     *   · 目标值恒为 0 —— 竖屏下拉面板的初始态就是顶部，不存在误伤
     */
    private static void resetNsslScroll(Object npvc) {
        try {
            // NPVC 里只有 mNotificationStackScrollLayoutController，
            // 没有直接的 NSSL 字段（smali 已核实）。所以走 controller.mView。
            Object nssl = null;
            Object ctrl = getField(npvc, "mNotificationStackScrollLayoutController");
            if (ctrl != null) {
                nssl = getField(ctrl, "mView");
            }
            if (!(nssl instanceof android.view.View)) return;
            Class<?> cls = nssl.getClass();
            if (fOwnScrollY == null) {
                fOwnScrollY = cls.getDeclaredField("mOwnScrollY");
                fOwnScrollY.setAccessible(true);
            }
            int cur = fOwnScrollY.getInt(nssl);
            if (cur == 0) return;   // 已经是顶部，什么都不做

            // 优先走官方 setOwnScrollY(I)（内部转调 setOwnScrollY(ZZZI)）
            boolean ok = false;
            try {
                Method m = cls.getMethod("setOwnScrollY", int.class);
                m.setAccessible(true);
                m.invoke(nssl, 0);
                ok = true;
            } catch (Throwable ignored) {
            }
            if (!ok) {
                // 退而求其次：四参版本（animate=false, force=true, setToTop=true）
                try {
                    Method m = cls.getMethod("setOwnScrollY",
                            boolean.class, boolean.class, boolean.class, int.class);
                    m.setAccessible(true);
                    m.invoke(nssl, false, true, true, 0);
                    ok = true;
                } catch (Throwable ignored) {
                }
            }
            if (!ok) {
                // 最后兜底：直接写字段（至少保证下一次 layout 用到正确值）
                fOwnScrollY.setInt(nssl, 0);
                try {
                    Method m = cls.getMethod("requestChildrenUpdate");
                    m.setAccessible(true);
                    m.invoke(nssl);
                } catch (Throwable ignored) {
                }
            }

            int n = scrollResetN++;
            if (n < 10) {
                L.always(TAG, "NSSL SCROLL RESET #" + n
                        + ": ownScrollY " + cur + " -> 0"
                        + (ok ? "" : " (field fallback)"));
            }
        } catch (Throwable t) {
            error(t);
        }
    }

    private static java.lang.reflect.Field fOwnScrollY;
    private static int scrollResetN;

    private static void clearLandscapeResidue(Object npvc, Method setFraction) {
        try {
            if (npvc == null) {
                return;
            }

            // ★★★ v391：滚动状态重置（治「横屏上滑后转竖屏通知跑到屏幕外」）★★★
            //
            // ===== 主人报告（2026-12-01 17:26）=====
            //   「当横屏通知列表过长且我上滑过通知后，转竖屏时状态机不会被正确重置，
            //     导致通知位置超出竖屏上部，不触发通知的 header 模糊并阻止触摸。
            //     我的推测是触摸区域在屏幕外，没有被恢复导致的」
            //
            // ===== smali 实证：滚动值确实不会被自动收敛 =====
            //
            //   mOwnScrollY 全库只有 4 处引用：
            //     ① 字段声明
            //     ② getOwnScrollY() 读取
            //     ③ 11622 甩动时读取（springBack）
            //     ④ 15254 setOwnScrollY(ZZZI) 唯一写入点
            //
            //   NSSL.onConfigurationChanged() 里【完全没有】触碰 mOwnScrollY，
            //   onLayout 也不 clamp → 旋转后滚动值原封不动保留。
            //
            // ===== 为什么横屏的值在竖屏就是错的 =====
            //   getScrollRange() = max(0, contentHeight - mMaxLayoutHeight)
            //     · 横屏 mMaxLayoutHeight ≈ 1440（屏幕高）
            //     · 竖屏 mMaxLayoutHeight ≈ 3200
            //   横屏上滑 1000px 后，mOwnScrollY=1000 在横屏是合法范围；
            //   但转竖屏后，通知按新方向重新排布，内容顶部可能只有几百 px，
            //   1000 就【超出】了 → 通知整体被推到屏幕上方之外。
            //
            //   通知跑出屏幕 → 触摸区域也在屏幕外 → 点击无效（主人推测正确）
            //   通知不在正确位置 → header 模糊层不触发
            //
            // ===== 修法 =====
            //   转竖屏时把 mOwnScrollY 归零，走官方 setOwnScrollY 入口
            //   （它会同步 AmbientState.mScrollY、通知 scroll listener、
            //     updateStackPosition、requestChildrenUpdate —— 一整套都要走）。
            //
            //   为什么不用 resetScrollPosition()：
            //     它内部有多个前置条件（ControlCenter 未展开、
            //     非 keyguard、scroller 未在动画、isInteractive），
            //     任一不满足就直接 return，实测在横转竖场景经常被挡住。
            //     这里直接调 setOwnScrollY(0) 更确定。
            resetNsslScroll(npvc);

            // 1) QS 收起
            Object qsci = getField(npvc, "mQsController");
            boolean qsWas = false;
            if (qsci != null) {
                try {
                    Method getExpanded = qsci.getClass().getMethod("getExpanded");
                    getExpanded.setAccessible(true);
                    qsWas = Boolean.TRUE.equals(getExpanded.invoke(qsci));
                    if (qsWas) {
                        Method setExpanded = qsci.getClass().getMethod("setExpanded", boolean.class);
                        setExpanded.setAccessible(true);
                        setExpanded.invoke(qsci, false);
                    }
                } catch (Throwable t) {
                    error(t);
                }
            }
            // 2) 面板 fraction：只在「几乎收起但没归零」时补一刀，
            //    不碰用户已经拉起来的状态。
            //
            // ★★★ v364 关键修复（主人 2026-11-27 23:38 复现）★★★
            //
            // ===== 旧逻辑的漏洞 =====
            //   if (cur > 0.02f && cur < 0.9f) { setFraction(0); }
            //   横屏 split 展开态实测 fraction = 1.0 → 落在区间【之外】→ "kept"
            //   日志实证：land->port clean #4: qsWasExpanded=false frac=1.0 (kept)
            //
            // ===== 造成的现象（主人描述完全对上）=====
            //   横 → 竖后 QS 是「固定状态机」（面板以为自己还展开在 1.0），
            //   此时下滑拉出 QS：有概率进「完整状态」，
            //   通知被叠到 QS 托盘下面，且卡在过渡动画不完整的半透明态。
            //   「关掉控制中心就恢复」——因为关闭动作把残留的 fraction 重置了。
            //
            // ===== 为什么可以无条件归零 =====
            //   本函数只在【横→竖方向切换的那一次】被调用（见调用点），
            //   不是每帧。方向刚变时用户不可能同时在拉面板，
            //   所以这里没有「打断用户手势」的风险。
            //   而 split 的 fraction=1.0 语义在竖屏【完全无效】——
            //   竖屏 1.0 是「QS 全展开」，与横屏 split 的「两栏都展开」不是一回事。
            //   因此横屏语义必须清掉，否则就是拿横屏状态污染竖屏状态机。
            float cur = curFraction(npvc);
            boolean fracFixed = false;
            if (cur > 0.001f) {
                try {
                    setFraction.invoke(npvc, 0f);
                    fracFixed = true;
                } catch (Throwable t) {
                    error(t);
                }
            }
            int n = landCleanN++;
            if (n < 8) {
                L.always(TAG, "land->port clean #" + n
                        + ": qsWasExpanded=" + qsWas
                        + " frac=" + cur + (fracFixed ? " -> 0" : " (kept)"));
            }
        } catch (Throwable t) {
            error(t);
        }
    }

    private static void installPanelStateRestore(XposedModule module, ClassLoader cl) {
        try {
            final Class<?> npvc = Class.forName(
                    "com.android.systemui.shade.NotificationPanelViewController",
                    false, cl);
            final Method updateResources = npvc.getDeclaredMethod("updateResources$1");
            updateResources.setAccessible(true);

            // setExpandedFraction(float) —— 官方展开入口
            final Method setFraction = npvc.getDeclaredMethod("setExpandedFraction", float.class);
            setFraction.setAccessible(true);

            // isExpanded() —— 只读，用来判断要不要干预
            final Method isExpanded = npvc.getDeclaredMethod("isExpanded");
            isExpanded.setAccessible(true);

            final Handler handler = new Handler(Looper.getMainLooper());

            module.hook(updateResources)
                    .setId("hc_split_panel_state")
                    .setPriority(XposedInterface.PRIORITY_LOWEST)   // 官方先跑完
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        if (!panelOn()) {
                            return result;
                        }
                        try {
                            if (!gate()) {
                                return result;
                            }
                            final Object self = chain.getThisObject();
                            if (self == null) {
                                return result;
                            }
                            // 官方逻辑刚跑完，此时 mSplitShadeEnabled 已是最新值。
                            // 只在横屏提供服务 —— 竖屏有自己的一套语义。
                            boolean land = CcHooks.diagnosticLandscapeNow();
                            if (!land) {
                                // ★★★ v373 根因修复（主人 2026-11-28 00:38 的完整诊断）★★★
                                //
                                // ===== 主人给出的完整矛盾链 =====
                                //   「横屏时 qs 被设为强制展开，且通知视图完整，
                                //    后者意味着 qs 的状态是被隐藏的，转竖屏后 qs 就会变成隐藏但展开。」
                                //
                                //   ——这是本项目对这个 bug 最准确的一次描述。
                                //
                                // ===== 状态矛盾的形式化 =====
                                //   横屏 split 语义下这两者是可以共存的：
                                //       NPVC.mExpandedFraction = 0    （用户没下拉 → 通知完整可见）
                                //       QSCI.getExpanded()     = true （我们 restore 的 → 左栏 QS 常驻）
                                //   在 split 双栏布局里视觉完全正常。
                                //
                                //   但竖屏单栏语义里，「fraction=0」代表整体收起，
                                //   此时 getExpanded() 必须也是 false。
                                //   一旦把横屏那对值原样带过来，就得到：
                                //       fraction = 0  但  expanded = true
                                //   → 「隐藏但展开」。
                                //   → 下次下拉时 QS 直接从 expanded=true 起跳，跳过紧凑态，
                                //     一拉就是完整托盘；而通知按 fraction 计算仍排在 161/紧凑位置，
                                //     于是被压在托盘下面。
                                //
                                // ===== 为什么之前"只清理一次"不够 =====
                                //   v336 只在 wasLandscape 由 true 翻 false 的那一次清理。
                                //   但官方 updateResources 在旋转后会连续跑多次，
                                //   每次都有可能重新 setExpanded(true)（它的判断依据
                                //   mSplitShadeEnabled 在那一瞬间可能还是 true）。
                                //   我们清理一次之后不再管，后续的写入就漏了。
                                //   再加上 handler.post 的执行顺序不确定，
                                //   清理与官方写入的先后完全随机 → 这就是"随机复现"。
                                //
                                // ===== 新策略：竖屏下常驻幂等纠偏 =====
                                //   不再依赖 wasLandscape 那一瞬间，改成：
                                //   只要当前是竖屏，就检查「expanded==true 但 fraction≈0」这个矛盾，
                                //   发现就纠正。检查本身很轻（两次反射读），
                                //   且不满足条件时直接 return，不会干扰正常竖屏使用。
                                //   这样无论官方写多少次、顺序如何，最终状态都会被拉成一致。
                                if (wasLandscape) {
                                    wasLandscape = false;
                                    if (landscapeCleanOn()) {
                                        final Object self2 = self;
                                        handler.post(() -> clearLandscapeResidue(self2, setFraction));
                                        // ★★★ v377：清理之后再补一串延迟纠偏 ★★★
                                        //
                                        // 为什么必须有：
                                        //   clearLandscapeResidue 只清 expanded / fraction，
                                        //   而 QSC.mExpansionHeight 的横屏残留需要等
                                        //   QS 片段按新方向 measure 完才能重算。
                                        //   但 updateResources$1 在旋转后只跑有限几次，
                                        //   很可能全部早于 measure 完成 → 修复窗口错过。
                                        //
                                        //   所以在这里排一串递增延迟（100/250/500/1000/1800ms），
                                        //   每次调用幂等的 enforcePortraitConsistency。
                                        //   任何一次赶上 measure 完成就能修好；
                                        //   修好之后后续调用全部走快速短路，零副作用。
                                        //
                                        //   执行时刻仍会二次确认方向（方法内部判），
                                        //   若期间又转回横屏则自动跳过。
                                        final long[] delays = {100L, 250L, 500L, 1000L, 1800L};
                                        for (long d : delays) {
                                            if (handler != null) {
                                                handler.postDelayed(
                                                        () -> enforcePortraitConsistency(self2, setFraction),
                                                        d);
                                            }
                                        }
                                    }
                                } else if (landscapeCleanOn()) {
                                    // ★ v373：非切换帧的持续纠偏（解决官方反复写回的问题）
                                    final Object self3 = self;
                                    handler.post(() -> enforcePortraitConsistency(self3, setFraction));
                                }
                                return result;
                            }
                            wasLandscape = true;
                            // post 到下一轮消息队列：避开当前 layout，且不打断官方流程。
                            //
                            // ★★★ v372 根因修复（主人 2026-11-28 00:35 指出）★★★
                            //
                            // ===== 主人的准确描述 =====
                            //   「横转竖后，为什么隐藏的 qs 托盘会在转为可见后已经是展开态。
                            //    要么不隐藏展开，要么隐藏且显示时为紧凑。」
                            //   ——这一句直接指出了病根：不是 padding 算错，
                            //     而是【QS 的状态机本身被写成了展开】。
                            //
                            // ===== 为什么是随机的 =====
                            //   handler.post() 是【异步】的。
                            //   第 683 行判断时确实是横屏（rotation/orientation 都还对），
                            //   于是把任务投递到主线程队列。
                            //   但等这个 Runnable 真正执行时，用户可能已经转回竖屏了，
                            //   而任务体【内部没有任何方向检查】，照样执行：
                            //       restorePanelState → setExpandedFraction(1.0)
                            //       restoreQsExpanded → qsci.setExpanded(true)
                            //   结果：竖屏下 QS 被强行设成「完全展开」。
                            //   下次下拉时它已经是展开态 → 通知被压在托盘后面。
                            //   「关掉控制中心就恢复」＝关闭动作把 expanded 状态重置了。
                            //
                            //   时序赛跑 = 有时中有时不中 → 这就是"随机复现"。
                            //
                            // ===== 修法：任务体内部二次确认方向 =====
                            //   投递前判一次（省掉绝大多数无用 post），
                            //   执行时再判一次（挡住旋转窗口内的漏网之鱼）。
                            //   只要执行那一刻不是横屏，就【绝不】动 QS 状态。
                            //   这样"隐藏且显示时为紧凑"就自然成立了：
                            //   竖屏下我们从没把 QS 设成展开过。
                            handler.post(() -> {
                                // ★ 二次方向确认：执行时刻必须仍是横屏
                                if (!CcHooks.diagnosticLandscapeNow()) {
                                    if (landSkipN < 10) {
                                        landSkipN++;
                                        L.always(TAG, "skip restore: rotated away before post ran #" + landSkipN);
                                    }
                                    return;
                                }
                                restorePanelState(self, setFraction, isExpanded);
                                // v312：shade 展开后，再把 QS 也展开（split 左栏）。
                                // 必须排在 restorePanelState 之后 ——
                                // QSCI.setExpanded 内部会回调
                                // NPVC.updateExpandedHeightToMaxHeight$1()，
                                // 依赖 shade 已经是展开态。
                                // ★ 这里再确认一次：restorePanelState 可能耗时，
                                //   期间方向也可能变。
                                if (CcHooks.diagnosticLandscapeNow()) {
                                    restoreQsExpanded(self);
                                }
                            });
                        } catch (Throwable t) {
                            error(t);
                        }
                        return result;
                    });

            L.always(TAG, "installed NPVC.updateResources hook (panel state restore, v311)");
        } catch (Throwable t) {
            L.always(TAG, "installPanelStateRestore FAILED: " + t);
        }
    }

    /**
     * 用官方入口把 shade 的展开状态拉回来。
     *
     * 只做一件事：如果官方判定「面板已收起」（isExpanded=false），
     * 就调 setExpandedFraction(1.0f) 让它回到完全展开。
     *
     * 为什么不判断「用户是不是真的想收起」：
     *   split shade 的语义是硬约束 —— 横屏时左栏 QS + 右栏通知必须都在。
     *   横屏下不存在「合法的收起状态」，所以拉回展开永远是对的。
     *
     * 为什么 isExpanded=true 时也调一次：
     *   mExpandedFraction 可能停在 0.96 之类的中间值，
     *   此时 isExpanded 已是 true 但视觉上不足满屏。
     *   直接拉到 1.0 不会有副作用（官方自己也会这么干）。
     */
    private static void restorePanelState(Object npvc, Method setFraction, Method isExpanded) {
        try {
            float cur = curFraction(npvc);
            boolean expanded;
            try {
                expanded = Boolean.TRUE.equals(isExpanded.invoke(npvc));
            } catch (Throwable t) {
                expanded = false;
            }

            if (expanded && cur >= 0.99f) {
                if (panelN < 6) {
                    L.always(TAG, "panel state ok (expanded, f=" + cur + ")");
                }
                panelN++;
                return;
            }

            setFraction.invoke(npvc, 1.0f);
            int n = panelN++;
            if (n < 8) {
                L.always(TAG, "panel state restore #" + n
                        + ": was expanded=" + expanded + " f=" + cur + " -> setExpandedFraction(1.0)");
            }
        } catch (Throwable t) {
            error(t);
        }
    }

    /**
     * ★ v312：把 QS 也展开（split 横屏下左栏必须显示磁贴）。
     *
     * ===== 症状（v311 实测）=====
     *
     *   setExpandedFraction(1.0) 之后：
     *     mExpandedFraction = 0.96        ← shade 展开了
     *     mQsExpansionFraction = 0.0      ← 但 QS 没展开
     *     NotificationPanelView       V.E
     *     MiuiQSContainer             V.E
     *     SharedNotificationContainer V.E  ← 通知显示了
     *
     *   截图：右栏通知正常，左栏 QS 仍然空白。
     *
     * ===== 为什么 shade 展开了 QS 却不展开 =====
     *
     * smali 确认 onSplitShadeEnabledChanged() 里：
     *
     *   if (!isKeyguardShowing() && isPanelExpanded()) {
     *       mQsController.setExpanded(mSplitShadeEnabled);
     *   }
     *
     * 也就是说：只有 mSplitShadeEnabled 发生变化的那一刻，
     * 官方才会把 QS 的展开状态同步到 split 值。
     * 而旋转过程中 mSplitShadeEnabled 可能一直是 true（没变），
     * 这个分支压根不执行 → QS 保持收起态。
     *
     * ===== 修法 =====
     *
     * 主动调 QuickSettingsControllerImpl.setExpanded(true)。
     * 它会（smali 4480）：
     *   _legacyIsQsExpanded.updateState(true)
     *   updateQsState()
     *   NPVC.updateExpandedHeightToMaxHeight$1()
     *   NPVC.updateSystemUiStateFlags()
     *   PanelExpansionObserver 回调通知
     *
     * 这是官方自己用的 QS 展开入口，不是渲染层硬改。
     *
     * ===== 幂等 =====
     *
     * setExpanded 开头有 if (getExpanded() != value) 的短路，
     * 重复调用无副作用。
     */
    private static void restoreQsExpanded(Object npvc) {
        try {
            Object qsci = getField(npvc, "mQsController");
            if (qsci == null) {
                if (panelN < 6) L.always(TAG, "restoreQs: mQsController not found");
                return;
            }
            Method getExpanded = qsci.getClass().getMethod("getExpanded");
            getExpanded.setAccessible(true);
            boolean cur = Boolean.TRUE.equals(getExpanded.invoke(qsci));
            if (qsN < 10) {
                L.always(TAG, "restoreQs: qsci.getExpanded()=" + cur
                        + " qsciCls=" + qsci.getClass().getSimpleName());
            }
            if (cur) {
                qsN++;
                return;   // 已经展开，不动
            }
            Method setExpanded = qsci.getClass().getMethod("setExpanded", boolean.class);
            setExpanded.setAccessible(true);
            setExpanded.invoke(qsci, true);
            if (qsN < 10) {
                L.always(TAG, "QS expanded: false -> true (split landscape) #" + qsN);
            }
            qsN++;
        } catch (Throwable t) {
            error(t);
        }
    }

    /** 反射读实例字段（失败返回 null）。 */
    private static Object getField(Object target, String name) {
        try {
            Class<?> c = target.getClass();
            while (c != null) {
                try {
                    java.lang.reflect.Field f = c.getDeclaredField(name);
                    f.setAccessible(true);
                    return f.get(target);
                } catch (NoSuchFieldException e) {
                    c = c.getSuperclass();
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    /** 反射读 mExpandedFraction（公共字段，读失败返回 -1）。 */
    private static float curFraction(Object npvc) {
        try {
            java.lang.reflect.Field f = npvc.getClass().getDeclaredField("mExpandedFraction");
            f.setAccessible(true);
            return f.getFloat(npvc);
        } catch (Throwable t) {
            return -1f;
        }
    }

    // ------------------------------------------------------------- 主 hook

    private static void installConfigHook(XposedModule module, ClassLoader cl) {
        try {
            Class<?> nssl = Class.forName(
                    "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout",
                    false, cl);
            Method changed = nssl.getDeclaredMethod(
                    "onConfigurationChanged", android.content.res.Configuration.class);
            changed.setAccessible(true);

            Method request = nssl.getDeclaredMethod("requestChildrenUpdate");
            request.setAccessible(true);

            // ★ v301：堆叠重算的关键入口。
            //
            // NotificationStackingInteractor.updateResourceValues 是**方向相关**的：
            // 它从 Resources 里重新读取 stackingHeight1/2、stackingBoundary、
            // padding 等全部堆叠参数，然后触发每行的 stackingInfo 重算。
            // 官方只在启动和部分配置变化时调用它，旋转时不一定跑，
            // 于是行保留了上一方向的堆叠参数 → 主人看到的「平铺开超过堆叠数量、
            // 下面的通知没有缩小模糊」。
            Method updateResourceValues = null;
            try {
                Class<?> inter = Class.forName(
                        "com.miui.systemui.notification.domain.interactor.NotificationStackingInteractor",
                        false, cl);
                for (Method m : inter.getDeclaredMethods()) {
                    if (m.getName().startsWith("updateResourceValues")) {
                        m.setAccessible(true);
                        updateResourceValues = m;
                        break;
                    }
                }
            } catch (Throwable ignored) { }

            // ★ v301：分组子通知的堆叠信息也需要重置。
            // TITLE: resetGroupChildrenStackingInfo(ExpandableNotificationRow)
            Method resetGroup = null;
            try {
                Class<?> inter = Class.forName(
                        "com.miui.systemui.notification.domain.interactor.NotificationStackingInteractor",
                        false, cl);
                Class<?> rowCls = Class.forName(
                        "com.android.systemui.statusbar.notification.row.ExpandableNotificationRow",
                        false, cl);
                resetGroup = inter.getDeclaredMethod("resetGroupChildrenStackingInfo", rowCls);
                resetGroup.setAccessible(true);
            } catch (Throwable ignored) { }

            final Method fUpdate = updateResourceValues;
            final Method fReset = resetGroup;

            final Handler handler = new Handler(Looper.getMainLooper());

            module.hook(changed)
                    .setId("hc_split_rotation_reset")
                    .setPriority(XposedInterface.PRIORITY_LOWEST)   // 让官方先跑完
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        if (!configOn()) {
                            return result;
                        }
                        try {
                            if (!gate()) {
                                return result;
                            }
                            if (!(chain.getThisObject() instanceof View)) {
                                return result;
                            }
                            final View nsslView = (View) chain.getThisObject();

                            // 用 Configuration.orientation 判断，比 getWidth() 更早可用。
                            Object cfgObj = chain.getArg(0);
                            if (!(cfgObj instanceof android.content.res.Configuration)) {
                                return result;
                            }
                            int orientation = ((android.content.res.Configuration) cfgObj).orientation;
                            if (orientation == lastOrientation) {
                                return result;   // 方向没变，不打扰
                            }
                            lastOrientation = orientation;

                            final int n = resets++;
                            if (n < 10) {
                                L.always(TAG, "orientation -> " + orientation
                                        + "，scheduled stack refresh #" + n);
                            }
                            // 双段堆叠刷新：32ms 覆盖「首帧已布好」，
                            // 120ms 覆盖「官方 updateResources 完成」。
                            handler.postDelayed(() -> refreshStack(nsslView, request, fUpdate, fReset, n, "t1"), 32L);
                            handler.postDelayed(() -> refreshStack(nsslView, request, fUpdate, fReset, n, "t2"), 120L);

                            // ★ v310：只恢复 SNC（SharedNotificationContainer）。
                            //
                            // 主人反馈：「这次代码回滚的多了一点，之前修好了
                            //   qs 隐藏状态切横屏时通知列的显示，
                            //   现在操作后 qs 与通知都被隐藏，只剩状态栏。」
                            //   → v308 里唯一有效且无害的修复就是 SNC 这一段，
                            //     回滚时被一起删掉了。
                            //
                            // ===== 为什么单独保留 SNC，而不恢复 NPV / 窗口级 =====
                            //
                            // View 树结构（dumpsys 实测）：
                            //   NotificationShadeWindowView      ← 窗口级（禁改）
                            //     ├─ NotificationPanelView       ← 窗口级（禁改）
                            //     │    └─ MiuiNQSContainer
                            //     │         └─ MiuiQSContainer   （左栏 QS）
                            //     └─ SharedNotificationContainer （右栏通知）★ 直接子层
                            //
                            // SNC 不在 NPV 子树里，它的可见性独立于 NPV。
                            // 而且 SNC 是纯应用层 ViewGroup，不是窗口根，
                            // 改它的 visibility/alpha 不会造成 WMS Surface 脱节，
                            // 所以「幽灵磁贴」不会由它产生（v308 实测已证实：
                            // 幽灵磁贴是 v307 改 NotificationShadeWindowView 造成的）。
                            //
                            // ===== 恢复哪些属性 =====
                            //
                            // v302 的实测：竖屏「QS 隐藏态」切横屏后
                            //   SharedNotificationContainer  I.E......  ← INVISIBLE
                            // 官方把它当作「shade 收起」的一部分一起隐藏了。
                            // 所以必须把 visibility / alpha / transitionAlpha /
                            // translation / scale 全部清回可见态。
                            //
                            // 时机：60ms / 160ms / 320ms 三个点，覆盖官方多轮回写。
                            handler.postDelayed(() -> restoreSnc(nsslView, n, "t60"), 60L);
                            handler.postDelayed(() -> restoreSnc(nsslView, n, "t160"), 160L);
                            handler.postDelayed(() -> restoreSnc(nsslView, n, "t320"), 320L);
                        } catch (Throwable t) {
                            error(t);
                        }
                        return result;
                    });

            L.always(TAG, "installed NSSL.onConfigurationChanged hook"
                    + " (stack refresh only, v309);"
                    + " updateResourceValues=" + (fUpdate != null) + " resetGroup=" + (fReset != null) + ";"
                    + " prop=" + PROP + " default=1");
        } catch (Throwable t) {
            L.always(TAG, "install FAILED (fail-closed): " + t);
        }
    }
    /** notification_shade 里的 shared_notification_container id。 */
    // ★ v420：资源编号随构建偏移，本机实测 0x7f0b0ac7（写死值 0x7f0b0ad3 指向 id/showHome）。
    //   一律按名解析 → 失败回退旧值。
    private static final int ID_SNC = 0x7f0b0ad3;
    private static int sncId(View root) {
        return ResCompat.resolve(root, "id", "shared_notification_container", ID_SNC);
    }


    /**
     * ★ v310：恢复 SharedNotificationContainer（右栏通知列）的可见性。
     *
     * ===== 只碰 SNC，绝不碰窗口级容器 =====
     *
     * View 树（dumpsys 实测）：
     *   NotificationShadeWindowView   ← 窗口级 root，禁改
     *     ├─ NotificationPanelView    ← 窗口级，禁改
     *     │    └─ MiuiNQSContainer    ← 禁改
     *     │         └─ MiuiQSContainer
     *     │              └─ ... QS 子树
     *     └─ SharedNotificationContainer  ★ 我们只改这一层
     *
     * SNC 是窗口 root 的直接子层，在 NPV 之外，
     * 所以：
     *   1) NPV 被官方设成 INVISIBLE 时，SNC 依然能独立显示
     *      （这正是 v308 实测「通知能显示、只有 QS 空白」的原因）
     *   2) 它不是窗口根，改属性不影响 WMS 的 Surface 生命周期
     *      （幽灵磁贴是 v307 改 NotificationShadeWindowView 造成的）
     *
     * ===== 为什么需要 =====
     *
     * 竖屏「上滑隐藏 QS」走到完整通知列表态时，官方把整个 shade
     * 视为「已收起」，连带把 SNC 也设成 INVISIBLE。
     * 转横屏后 split 布局要求右栏必须显示通知，但这个 INVISIBLE 没有复位。
     *
     * ===== 幂等 =====
     *
     * 只在值确实异常时才写，且三个时间点重复调用安全。
     */
    private static void restoreSnc(View nsslView, int n, String phase) {
        try {
            if (!sncRestoreOn()) {
                return;
            }
            if (!nsslView.isAttachedToWindow()) {
                return;
            }
            // ★ v311：必须只在横屏执行！
            //
            // 主人实测（v310）：「有时竖屏下拉打开控制中心时，
            //   进入就是展开态而不是紧凑态」。
            //
            // 原因：v310 的 restoreSnc 只过了 gate()（它只看 prop，不看方向），
            // 于是「横屏 → 竖屏」时也会把 SNC 强设成 VISIBLE。
            // 竖屏 split shade 不生效、左右分栏不存在，
            // SNC 本该跟随 shade 一起隐藏；被强顶之后，
            // 用户下拉时 SNC 的内容提前可见 → 看起来「一进来就是展开态」。
            //
            // 注意与 gate() 的区别（别搞混）：
            //   refreshStack（堆叠重算）是【双向】都需要，所以 gate() 不判方向；
            //   restoreSnc（split 右栏恢复）只在【横屏】有意义，所以判在这里。
            if (!CcHooks.diagnosticLandscapeNow()) {
                if (n < 6) L.always(TAG, "restoreSnc " + phase + ": portrait, skip");
                return;
            }
            View root = nsslView.getRootView();
            if (root == null) {
                return;
            }
            View snc = root.findViewById(sncId(root));
            if (snc == null) {
                if (n < 6) L.always(TAG, "restoreSnc " + phase + ": SNC not found");
                return;
            }

            int fixed = 0;
            StringBuilder detail = new StringBuilder();

            if (snc.getVisibility() != View.VISIBLE) {
                snc.setVisibility(View.VISIBLE);
                fixed++;
                detail.append(" vis");
            }
            if (snc.getAlpha() < 0.99f) {
                snc.setAlpha(1f);
                fixed++;
                detail.append(" alpha");
            }
            try {
                if (snc.getTransitionAlpha() < 0.99f) {
                    snc.setTransitionAlpha(1f);
                    fixed++;
                    detail.append(" tA");
                }
            } catch (Throwable ignored) { }
            if (Math.abs(snc.getTranslationX()) > 0.5f) {
                snc.setTranslationX(0f);
                fixed++;
                detail.append(" tX");
            }
            if (Math.abs(snc.getTranslationY()) > 0.5f) {
                snc.setTranslationY(0f);
                fixed++;
                detail.append(" tY");
            }
            if (Math.abs(snc.getScaleX() - 1f) > 0.01f) {
                snc.setScaleX(1f);
                fixed++;
                detail.append(" sx");
            }
            if (Math.abs(snc.getScaleY() - 1f) > 0.01f) {
                snc.setScaleY(1f);
                fixed++;
                detail.append(" sy");
            }

            if (n < 8) {
                L.always(TAG, "restoreSnc " + phase + ": fixed=" + fixed + detail);
            }
        } catch (Throwable t) {
            error(t);
        }
    }

    /**
     * 一次完整的堆叠刷新：
     *   1) resetGroupChildrenStackingInfo —— 清掉分组子通知残留的堆叠值
     *   2) updateResourceValues          —— 按新方向重新读取堆叠参数
     *   3) requestChildrenUpdate         —— 让 StackScrollAlgorithm 逐行重算
     *
     * 顺序不能反：先清残留、再读新参数、最后触发重算。
     */
    private static void refreshStack(View nsslView, Method request, Method updateResourceValues,
                                     Method resetGroup, int n, String phase) {
        try {
            if (!stackRefreshOn()) {
                return;
            }
            if (!nsslView.isAttachedToWindow()) {
                return;
            }
            int okReset = 0, okResource = 0;

            // 1) 逐个通知行清分组堆叠残留
            if (resetGroup != null && nsslView instanceof android.view.ViewGroup) {
                android.view.ViewGroup vg = (android.view.ViewGroup) nsslView;
                for (int i = 0; i < vg.getChildCount(); i++) {
                    View child = vg.getChildAt(i);
                    if (child == null) continue;
                    try {
                        resetGroup.invoke(null, child);
                        okReset++;
                    } catch (Throwable ignored) { }
                }
            }

            // 2) 重读堆叠参数（方向相关）
            if (updateResourceValues != null) {
                try {
                    Object inter = findInteractor(nsslView);
                    if (inter != null) {
                        updateResourceValues.invoke(inter);
                        okResource = 1;
                    }
                } catch (Throwable ignored) { }
            }

            // 3) 触发逐行重算
            request.invoke(nsslView);

            if (n < 8) {
                L.always(TAG, "stack refresh " + phase + " #" + n
                        + " resetGroups=" + okReset + " updateResourceValues=" + okResource);
            }
        } catch (Throwable t) {
            error(t);
        }
    }

    /**
     * 从 NSSL 的 injector 链里取 NotificationStackingInteractor。
     *
     * 路径（与 SplitStackRefreshBridge 中已验证的一致）：
     *   NSSL.mStackScrollAlgorithm            (StackScrollAlgorithm)
     *     → .mInjector                        (StackScrollAlgorithmInjector)
     *       → .notifStackingInteractor        (dagger.Lazy)
     *         → .get()                        → NotificationStackingInteractor
     *
     * 为什么必须走这条链：
     *   interactor 是 Dagger @Singleton，Xposed 里没有 Java.choose 那样的
     *   堆枚举能力，也无法反射构造。只能从已存在的对象图里摸过去。
     */
    private static Object findInteractor(View nsslView) {
        try {
            java.lang.reflect.Field algF = nsslView.getClass().getDeclaredField("mStackScrollAlgorithm");
            algF.setAccessible(true);
            Object alg = algF.get(nsslView);
            if (alg == null) return null;

            java.lang.reflect.Field injF = alg.getClass().getDeclaredField("mInjector");
            injF.setAccessible(true);
            Object inj = injF.get(alg);
            if (inj == null) return null;

            java.lang.reflect.Field lazyF = inj.getClass().getDeclaredField("notifStackingInteractor");
            lazyF.setAccessible(true);
            Object lazy = lazyF.get(inj);
            if (lazy == null) return null;

            // dagger.Lazy 不在本模块的编译 classpath 里，
            // 所以不能写 `instanceof dagger.Lazy`，改用反射调 get()。
            // 用接口名判断，避免误调其他类型的 get()。
            boolean isLazy = false;
            for (Class<?> itf : lazy.getClass().getInterfaces()) {
                if ("dagger.Lazy".equals(itf.getName())) { isLazy = true; break; }
            }
            if (!isLazy) {
                // 有些实现把接口放在父类上，再往上找一层
                Class<?> sup = lazy.getClass().getSuperclass();
                if (sup != null) {
                    for (Class<?> itf : sup.getInterfaces()) {
                        if ("dagger.Lazy".equals(itf.getName())) { isLazy = true; break; }
                    }
                }
            }
            if (!isLazy) return null;

            Method get = lazy.getClass().getMethod("get");
            get.setAccessible(true);
            return get.invoke(lazy);
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------ props

    /**
     * ★ 注意这里【不能】加 CcHooks.diagnosticLandscapeNow()。
     *
     * 血泪教训（v299 实测）：gate() 里带上横屏判定后，
     *   logcat 只有 "orientation -> 2"（转横屏），
     *   完全没有 "orientation -> 1"（转竖屏）——
     *   因为 diagnosticLandscapeNow() 在转成竖屏之后就已经是 false，
     *   于是整个钩子在【最需要重置的那一刻】直接跳过。
     *
     * 正确做法：旋转重置天然是双向的，
     *   横→竖和竖→横都需要 refresh 一次，
     *   所以闸门只看「功能开关」和「chrome 总闸」。
     */
    private static boolean gate() {
        return runtime() && chromeRuntimeOn();
    }

    /** v330：读某个本地子开关（默认 1=开）。 */
    private static boolean on(String key) {
        return !"0".equals(prop(key, "1"));
    }

    /** v330：面板状态恢复（setExpandedFraction / setExpanded）是否启用。 */
    private static boolean panelOn() {
        return on(L_PANEL);
    }

    /** v330：QSContent emit 改写是否启用。 */
    private static boolean qsContentOn() {
        return on(L_QSCONTENT);
    }

    /** v330：nssCoverQs 复位是否启用。 */
    private static boolean nssCoverOn() {
        return on(L_NSSCOVER);
    }

    /** v330：onConfigurationChanged 主钩子是否启用。 */
    private static boolean configOn() {
        return on(L_CONFIG);
    }

    /** v330：refreshStack 是否启用。 */
    private static boolean stackRefreshOn() {
        return on(L_STACK);
    }

    /** v330：restoreSnc 是否启用。 */
    private static boolean sncRestoreOn() {
        return on(L_SNC);
    }

    private static boolean runtime() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - propAt > 500L) {
            enabled = !"0".equals(prop(PROP, "1"));
            propAt = now;
        }
        return enabled;
    }

    private static boolean chromeRuntimeOn() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - chromeAt > 500L) {
            chromeOn = "1".equals(prop(PROP_CHROME, "1"));
            chromeAt = now;
        }
        return chromeOn;
    }

    private static String prop(String key, String def) {
        try {
            if (propGet == null) {
                propGet = Class.forName("android.os.SystemProperties")
                        .getMethod("get", String.class, String.class);
            }
            return String.valueOf(propGet.invoke(null, key, def)).trim();
        } catch (Throwable t) {
            return def;
        }
    }

    private static void error(Throwable t) {
        if (errors++ < 4) {
            L.always(TAG, "fallback to official: " + t);
        }
    }

    // ==================================================================
    // ★★★ v373：竖屏状态一致性纠偏（幂等，可高频调用）★★★
    //
    // ===== 要纠的矛盾（主人 2026-11-28 00:38 的完整诊断）=====
    //   「横屏时 qs 被设为强制展开，且通知视图完整，
    //    后者意味着 qs 的状态是被隐藏的，转竖屏后 qs 就会变成隐藏但展开。」
    //
    //   形式化：竖屏单栏语义下这两个值必须一致 ——
    //       NPVC.mExpandedFraction  （面板展开度，0=收起）
    //       QSCI.getExpanded()      （QS 是否展开）
    //   矛盾组合 = expanded(true) + fraction(≈0) = 「隐藏但展开」
    //
    //   来源：横屏 split 下 (fraction=0, expanded=true) 是合法组合，
    //   转竖屏后必须改回 (0, false)，否则一拉就是完整托盘，
    //   而通知按 fraction 算仍排在紧凑位置 → 被压在托盘下面。
    //
    // ===== 为什么必须每次都检查 =====
    //   官方 updateResources 在旋转后连续跑多次，每次都可能按
    //   mSplitShadeEnabled（那一瞬间可能还是旧 true）重新 setExpanded(true)。
    //   清一次不管，后面又被写回去 → 这就是随机复现。
    //
    // ===== 为什么可以放心高频调用 =====
    //   · 只做反射读；不满足矛盾条件立刻 return，零副作用
    //   · 满足时才 setExpanded(false)，而它内部有幂等短路
    //   · 不碰 fraction（那是用户手势的结果，不能擅自改）
    // ==================================================================
    private static int portFixN;

    // ==================================================================
    // ★★★ v374：NSSL.setSplitShade 竖屏强制 false ★★★
    //
    // ===== 为什么这才是真病灶 =====
    //
    // 前面 v367~v373 一直在治 padding / 堆叠重排 / QS expanded，
    // 但日志证明：
    //   · land->port clean: qsWasExpanded=false   ← QSCI.getExpanded() 一直是 false
    //   · v373 的 expanded 纠偏从未触发
    //   · 而 pad=1400 / 行位置错乱依旧复现
    //
    // smali 实证 NSSL 自己还有一个 split 标志：
    //
    //   .field public mShouldUseSplitNotificationShade:Z
    //
    // 读取点 12 处，其中直接参与我们的两个关键算法：
    //   line 17485  updateTopPadding 内  → 决定 padding 走不走 split 分支
    //   line 17335  updateStackPosition 内 → 决定堆叠基准 mStackY 怎么算
    //
    // 唯一写入点：
    //   .method public setSplitShade(Z)V
    //       iput-boolean p1, ...->mShouldUseSplitNotificationShade:Z
    //       iput-boolean 1,  ...->mShouldSkipTopPaddingAnimationAfterFold:Z
    //
    // 即官方通过 setSplitShade(boolean) 切换这个语义。
    // 若它在「横转竖」后没有被重新调用成 false（或调用了但被我们的
    // restore 流程 / 时序竞争覆盖），NSSL 就永远按 split 语义算：
    //   · padding 用 split 的分支 → 得到 1400 这类值
    //   · 堆叠用 split 的基准     → 通知行排到错误位置
    // 这与主人描述的「隐藏但展开」完全吻合，而且是【粘性】的
    // （字段一旦为 true 就一直 true，直到下一次 setSplitShade(false)）。
    // 这就是为什么"关掉控制中心能恢复"——那条路径会重新走 setSplitShade。
    //
    // ===== 修法 =====
    // hook setSplitShade：竖屏时无论传入什么，一律写 false。
    // 横屏时完全放行（官方怎么传就怎么用）。
    //
    // 为什么在 hook 里改参数而不是事后纠正：
    //   它的写入还连带 mShouldSkipTopPaddingAnimationAfterFold=true，
    //   事后改字段会留下这个副作用；直接在入口改写 p1 最干净。
    // ==================================================================
    private static final String PROP_SPLIT_SHADE_FIX = "debug.hyperclassic.local.portrait_split_shade_fix";
    private static boolean splitShadeFixOn = true;
    private static long splitShadePropAt;
    private static int splitShadeFixN;

    private static boolean splitShadeFixRuntime() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - splitShadePropAt > 800) {
            try {
                splitShadeFixOn = !"0".equals(prop(PROP_SPLIT_SHADE_FIX, "1"));
            } catch (Throwable t) {
                splitShadeFixOn = true;
            }
            splitShadePropAt = now;
        }
        return splitShadeFixOn;
    }

    private static void installSplitShadeGuard(XposedModule module, ClassLoader cl) {
        try {
            Class<?> nssl = Class.forName(
                    "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout",
                    false, cl);
            Method m = nssl.getDeclaredMethod("setSplitShade", boolean.class);
            m.setAccessible(true);

            module.hook(m)
                    .setId("hc_portrait_split_shade_guard")
                    .setPriority(XposedInterface.PRIORITY_HIGHEST)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        try {
                            if (!splitShadeFixRuntime()) return chain.proceed();
                            if (!CcHooks.diagnosticLandscapeNow()) {
                                Object a0 = chain.getArg(0);
                                boolean want = a0 instanceof Boolean && (Boolean) a0;
                                if (want) {
                                    // 竖屏下拦截 setSplitShade(true)：
                                    // 直接返回（不调用原方法），等价于写 false 但不碰
                                    // mShouldSkipTopPaddingAnimationAfterFold。
                                    // 竖屏下该字段本来就该保持官方默认值。
                                    int n = splitShadeFixN++;
                                    if (n < 12) {
                                        L.always(TAG, "PORTRAIT setSplitShade(true) blocked #" + n);
                                    }
                                    return null;
                                }
                            }
                        } catch (Throwable t) {
                            error(t);
                        }
                        return chain.proceed();
                    });
            L.always(TAG, "installed splitShade guard; prop=" + PROP_SPLIT_SHADE_FIX + " default=1");
        } catch (Throwable t) {
            L.always(TAG, "installSplitShadeGuard FAILED: " + t);
        }
    }

    private static void enforcePortraitConsistency(Object npvc, Method setFraction) {
        try {
            if (npvc == null) return;
            // post 是异步的，执行时刻必须再确认一次方向
            if (CcHooks.diagnosticLandscapeNow()) return;

            Object qsci = getField(npvc, "mQsController");
            if (qsci == null) return;

            // ==============================================================
            // ★★★ v376 根因修复：QSC.mExpansionHeight 横屏残留 ★★★
            //
            // ===== 主人 2026-11-28 20:17 报告的两种症状 =====
            //   ① 「qs 托盘部分扩大但磁贴按紧凑计」
            //   ② 「通知盖在 qs 下方」
            //   ——Coding酱一开始以为是两个 bug，实际是【同一个过期变量】。
            //
            // ===== 探针实测（v375，20:35:27）=====
            //   异常帧： pad=1400 qsH=1400 qsFrac=0.23 row1=161
            //   正常帧： pad=1211 qsH=1211 qsFrac=0.00 row1=1211
            //
            //   1400 = 横屏高度 1440 - 40
            //   竖屏合法值只有 469（紧凑）或 2038（完整），绝无 1400。
            //   → qsH 就是 QSC.mExpansionHeight，它被横屏值污染了。
            //
            //   而 1400 × 0.23 ≈ 322 ≠ 469（紧凑高度），
            //   两个数自相矛盾 —— 正是「托盘按 1400 撑开、磁贴按 0.23 排布」
            //   这个错位，视觉上就是「托盘部分扩大 + 磁贴按紧凑计 + 通知被压住」。
            //
            // ===== smali 实证：为什么它永远停在 1400 =====
            //
            //   QuickSettingsControllerImpl.onHeightChanged()V  (line 4048)
            //
            //       mMaxExpansionHeight = isQsFragmentCreated()
            //                             ? mQs.getDesiredHeight() : 0
            //
            //       if (getExpanded() && mFullyExpanded) {        ← ★ 致命短路
            //           mExpansionHeight = mMaxExpansionHeight    ← line 4085 唯一写入
            //           requestScrollerTopPaddingUpdate()
            //           updateExpandedHeightToMaxHeight$1()
            //       }
            //
            //   因果链：
            //     ① 横屏时我们 restoreQsExpanded() → setExpanded(true)
            //        → mFullyExpanded 也变 true
            //        → mExpansionHeight = 横屏 getDesiredHeight() = 1400
            //     ② 转竖屏后 getExpanded() 被我们清成 false
            //        → onHeightChanged() 的 if 不成立
            //        → 【重算被整体跳过】→ mExpansionHeight 永久卡在 1400
            //     ③ 主人再下拉：官方拿 mExpansionHeight=1400 当托盘高度
            //        → 托盘只撑到 1400（小于完整 2038）
            //        → 磁贴按 fraction 排 → 就是主人看到的那两个症状
            //
            // ===== 为什么之前所有版本都没修好 =====
            //   v367~v371 治 padding、v372 治 post 赛跑、v373 治 expanded、
            //   v374 治 setSplitShade —— 全都在治【下游表现】，
            //   没有一个去修 mExpansionHeight 这个【真正的过期源变量】。
            //
            // ===== 修法（最小、无副作用）=====
            //   既然官方要 getExpanded()==true 才肯重算，而竖屏下我们不能
            //   把 QS 设成展开（那才是「隐藏但展开」），那就在竖屏时
            //   【直接按官方公式把 mExpansionHeight 重算成新方向的值】：
            //
            //       mExpansionHeight = mMaxExpansionHeight
            //                        = mQs.getDesiredHeight()   （竖屏实测 1211/2038）
            //
            //   然后主动 requestScrollerTopPaddingUpdate() +
            //   updateExpandedHeightToMaxHeight$1()，
            //   让 padding 与堆叠按新值重排 —— 与官方展开态走完全同一条路径。
            //
            //   为什么安全：
            //     · 只在【竖屏】执行
            //     · 只在 mExpansionHeight 与「当前方向下合法值域」明显不符时执行
            //       （残留判据：值 > 竖屏宽度 且 不在 {紧凑, 完整} 附近）
            //     · 只在 QS 未展开（fraction≈0）时执行，用户正在拉就不碰
            //     · 纯幂等：修好一次后条件不再成立，自动静默
            // ==============================================================
            try {
                fixStaleExpansionHeight(npvc, qsci);
            } catch (Throwable t) {
                error(t);
            }

            Method getExpanded = qsci.getClass().getMethod("getExpanded");
            getExpanded.setAccessible(true);
            boolean expanded = Boolean.TRUE.equals(getExpanded.invoke(qsci));
            if (!expanded) return;                    // 状态已一致

            float frac = curFraction(npvc);
            // 矛盾判据：QS 说已展开，但面板几乎收起
            // 留 0.05 余量，避免用户正在下拉时被误判
            if (frac > 0.05f) return;

            Method setExpanded = qsci.getClass().getMethod("setExpanded", boolean.class);
            setExpanded.setAccessible(true);
            setExpanded.invoke(qsci, false);

            int n = portFixN++;
            if (n < 10) {
                L.always(TAG, "portrait consistency fix #" + n
                        + ": expanded true -> false (frac=" + frac + ")");
            }
        } catch (Throwable t) {
            error(t);
        }
    }

    // ==================================================================
    // ★★★ v376：修 QSC.mExpansionHeight 的横屏残留 ★★★
    // ==================================================================
    private static final String PROP_STALE_EH_FIX = "debug.hyperclassic.local.portrait_expansion_height_fix";
    private static boolean staleEhOn = true;
    private static long staleEhPropAt;
    private static int staleEhN;
    private static long staleEhDiagAt;

    private static boolean staleEhRuntime() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - staleEhPropAt > 800) {
            try {
                staleEhOn = !"0".equals(prop(PROP_STALE_EH_FIX, "1"));
            } catch (Throwable t) {
                staleEhOn = true;
            }
            staleEhPropAt = now;
        }
        return staleEhOn;
    }

    private static java.lang.reflect.Field fEh, fMaxEh, fQsObj, fMinEh, fQsFrac;

    /**
     * 竖屏下把 QSC.mExpansionHeight 从横屏残留值重算成本方向合法值。
     *
     * 判据（全部来自 v375 探针实测）：
     *   · 竖屏
     *   · QS 未展开（NPVC.mExpandedFraction <= 0.05，用户没在拉）
     *   · mExpansionHeight 落在「不可能区间」：
     *       值 >= 竖屏可用高度的 80%  而  值 <= 竖屏宽度的 1.1 倍
     *       （实测横屏残留 1400，竖屏宽 1440 → 命中；
     *         合法 469 / 1211 / 2038：469 不命中，1211/2038 与
     *         mMaxExpansionHeight 相等 → 也不需要修）
     *   · 且与 mMaxExpansionHeight 明显不等（>40px）
     *
     * 满足则写 mExpansionHeight = mMaxExpansionHeight，并触发官方重排链。
     */
    private static void fixStaleExpansionHeight(Object npvc, Object qsci) {
        if (!staleEhRuntime()) return;

        try {
            fixStaleExpansionHeight0(npvc, qsci);
        } catch (Throwable t) {
            error(t);
        }
    }

    private static void fixStaleExpansionHeight0(Object npvc, Object qsci) throws Throwable {
        Class<?> qsc = qsci.getClass();
        if (fEh == null) {
            fEh = qsc.getField("mExpansionHeight");
            fMaxEh = qsc.getField("mMaxExpansionHeight");
            fEh.setAccessible(true);
            fMaxEh.setAccessible(true);
        }

        float eh = fEh.getFloat(qsci);
        int maxEh = fMaxEh.getInt(qsci);

        // ===== 先取屏幕尺寸：这是判据的基准 =====
        //
        // ★★★ v377 关键修正 ★★★
        //   v376 这里写的是 getField(npvc, "mContext")，
        //   但 NotificationPanelViewController 【根本没有 mContext 字段】
        //   （smali 实证：grep '\.field.*mContext' 零命中）。
        //   于是 screenW/screenH 恒为 0 → 方法一进来就 return，
        //   整个 v376 修复从未执行过一次（日志里也没有 fix #n）。
        //
        //   改用 NPVC 自己的 mView（NotificationPanelView）拿 Resources。
        //   这是必然存在的字段（整个类都靠它工作），而且
        //   getResources() 在旋转后就是新方向的配置，尺寸可靠。
        int screenW = 0, screenH = 0;
        try {
            Object v = getField(npvc, "mView");
            if (v instanceof android.view.View) {
                android.view.View pv = (android.view.View) v;
                screenW = pv.getResources().getDisplayMetrics().widthPixels;
                screenH = pv.getResources().getDisplayMetrics().heightPixels;
                // View 自身尺寸比 Resources 更实时（旋转后 Resources 可能滞后）
                if (pv.getWidth() > 0 && pv.getHeight() > 0) {
                    int w = pv.getWidth(), h = pv.getHeight();
                    // 只有在方向一致时才采用 View 尺寸（避免 measure 中间态）
                    if ((w > h) == (screenW > screenH)) {
                        screenW = w;
                        screenH = h;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        if (screenW <= 0 || screenH <= 0) return;
        // 竖屏才有意义
        if (screenH <= screenW) return;

        // ★ v377：诊断 —— 每 3 秒打印一条，确认本方法确实被调用、
        //   并暴露判据的全部输入。避免再次出现「修复从未执行」却无人察觉。
        int minEhDiag = 0;
        try {
            if (fMinEh == null) {
                fMinEh = qsci.getClass().getField("mMinExpansionHeight");
                fMinEh.setAccessible(true);
            }
            minEhDiag = fMinEh.getInt(qsci);
        } catch (Throwable ignored) {
        }
        long diagNow = android.os.SystemClock.uptimeMillis();
        if (diagNow - staleEhDiagAt > 3000L) {
            staleEhDiagAt = diagNow;
            L.always(TAG, "staleEh probe: eh=" + (int) eh + " min=" + minEhDiag
                    + " max=" + maxEh + " frac=" + curFraction(npvc)
                    + " screen=" + screenW + "x" + screenH
                    + " band=[" + (int) (screenW * 0.85f) + ","
                    + (int) (screenH * 0.6f) + "]");
        }

        // ===== ★ 核心判据（v380 重写：不再依赖 mMinExpansionHeight）=====
        //
        // ===== 为什么要重写（v379 失败实证）=====
        //
        //   v379 日志：
        //     staleEh probe: eh=0 min=0 max=0 frac=0.0 screen=1440x3200
        //                            ↑ min=0 → 被 `if (minEh <= 0) return` 挡住
        //     整轮修复一次都没执行。
        //
        //   smali 实证 updateMinHeight()：
        //     mMinExpansionHeight =
        //         (barState != 1 && !mSplitShadeEnabled)
        //             ? mQs.getQsMinExpansionHeight()   // 1211
        //             : 0                               // ★ 直接清 0
        //
        //   barState==1（展开态）或 splitShade=true 时 min 恒为 0，
        //   所以「用 min 当判据」这条路在关键时刻必然失效。
        //
        // ===== 新判据：用 computeExpansionFraction 的自洽性 =====
        //
        //   官方 computeExpansionFraction()（line 1522）定义：
        //       frac = (mExpansionHeight - mMinExpansionHeight)
        //              / (mMaxExpansionHeight - mMinExpansionHeight)
        //       clamped to <= 1.0
        //
        //   也就是说 mExpansionHeight 与 frac 必须自洽。
        //   残留的典型特征是：eh 卡在中间值，而它算出的 frac 与
        //   QS 真实展开度 mQsExpansionFraction 严重不符。
        //
        //   但这套推理在 min=0 时也退化，所以改用更稳的【绝对量级】判据：
        //     · 竖屏高度 3200，QS 可用高度正常在 [161, 2038]
        //     · 横向残留 1400 的特点是：> 竖屏宽度 1440 的 0.85 倍，
        //       但 < 竖屏高度的 0.6 倍（1920）
        //   这个区间对 469/1211/2038 全都不命中，只命中 1224~1920。
        //
        //   再用【面板已稳定】+【QS 未真正展开】两个条件收窄，
        //   确保只在「静止 + 残留」时动手。
        boolean landSized = eh >= screenW * 0.85f && eh < screenH * 0.6f;
        if (!landSized) {
            // 值本身不在残留区间 → 交给官方
            return;
        }

        // 是中间值 → 确认面板处于稳定终态再动手
        float frac = curFraction(npvc);
        boolean stableEnd = frac <= 0.05f || frac >= 0.95f;
        if (!stableEnd) return;

        // ===== 目标端点（v380：min 可能为 0，需要兜底）=====
        //
        // v378 用 frac（面板展开度）决定目标，导致「完整但无磁贴的托盘」闪现：
        //   frac=1.0 → 给 eh=2038，但 mQsExpansionFraction=0.0（磁贴没展开）
        //   而 onExpansionStarted() 直接拿 eh 撑开 QS → 空托盘瞬现。
        //
        // 正确语义：mExpansionHeight 跟【QS 自己的展开度】走。
        //   · QS 未展开（qsFrac < 0.5） → eh = 紧凑态高度
        //   · QS 已展开（qsFrac >= 0.5）→ eh = max（2038 完整）
        //
        // 紧凑态高度 = mMinExpansionHeight，但它可能为 0（见上），
        // 此时不能用 0（会把 QS 压没），要退回 mQs.getQsMinExpansionHeight()。
        int minEh = 0;
        try {
            if (fMinEh == null) {
                fMinEh = qsc.getField("mMinExpansionHeight");
                fMinEh.setAccessible(true);
            }
            minEh = fMinEh.getInt(qsci);
        } catch (Throwable ignored) {
        }
        if (minEh <= 0) {
            // min 被官方清 0 时，直接问 QS 片段要紧凑高度
            try {
                if (fQsObj == null) {
                    fQsObj = qsc.getField("mQs");
                    fQsObj.setAccessible(true);
                }
                Object qs = fQsObj.get(qsci);
                if (qs != null) {
                    Method getMin = qs.getClass().getMethod("getQsMinExpansionHeight");
                    getMin.setAccessible(true);
                    Object v = getMin.invoke(qs);
                    if (v instanceof Integer) minEh = (Integer) v;
                }
            } catch (Throwable ignored) {
            }
        }
        if (minEh <= 0) return;                      // 仍拿不到就放弃，交给官方

        int target = minEh;
        try {
            if (fQsFrac == null) {
                fQsFrac = qsc.getField("mQsExpansionFraction");
                fQsFrac.setAccessible(true);
            }
            float qsFrac = fQsFrac.getFloat(qsci);
            if (qsFrac >= 0.5f && maxEh > 0) target = maxEh;
        } catch (Throwable ignored) {
        }

        // 与当前值相同 → 不做任何事（防死循环）
        if (Math.abs(eh - target) <= 20f) return;

        // ★★★ v379：改用官方 setExpansionHeight(F) 入口，不再裸写字段 ★★★
        //
        // ===== 为什么不能裸写 mExpansionHeight =====
        //
        //   smali 实证 setExpansionHeight(F) 才是官方唯一的正规写入通道
        //   （line 4656 定义，line 4827 才真正 iput 字段），它内部还会做：
        //       · mMinExpansionHeight 相关的 expanded 状态修正
        //       · updateExpansion()          ← 驱动 QS 真正重新展开
        //       · mExpansionHeightListener → 通知 padding 更新
        //
        //   Coding酱之前直接 fEh.setFloat() 只改字段，
        //   QS 内部视图并不知道，随后任何一次
        //       onExpansionStarted() → setExpansionHeight(mExpansionHeight)
        //   都会把旧语义再写一遍 → 「修了又变回去」的循环，
        //   主人看到的「闪现完整空托盘」就是这条循环的视觉表现。
        //
        // ===== 另外两个会把 eh 写回横屏值的官方路径 =====
        //
        //   ① NotificationPanelViewController$ShadeLayoutChangeListener  line 116
        //        if (getExpanded() && mFullyExpanded)
        //            mExpansionHeight = (float) mMaxExpansionHeight
        //      ——只在 expanded+fullyExpanded 时写，竖屏收起时不触发，安全。
        //
        //   ② QuickSettingsControllerImpl.updateMinHeight()  line 6206~6227
        //        if (mExpansionHeight == (float) mMinExpansionHeight)
        //            mExpansionHeight = (float) mMinExpansionHeight
        //      ——只有「恰好相等」才归位，卡在 1400 时永不成立，
        //        这就是官方自己修不回来的根本原因。
        //
        //   所以只要我们用 setExpansionHeight 把值改成 min 或 max，
        //   ①② 都不会再把它改坏。
        boolean applied = false;
        try {
            Method setEh = qsc.getMethod("setExpansionHeight", float.class);
            setEh.setAccessible(true);
            setEh.invoke(qsci, (float) target);
            applied = true;
        } catch (Throwable ignored) {
        }
        if (!applied) {
            // 兜底：拿不到方法时才裸写（至少保证字段不残留）
            fEh.setFloat(qsci, (float) target);
        }

        // 只触发 padding 重算，不再调 updateExpandedHeightToMaxHeight$1()
        // ——后者会回到 onHeightChanged → 可能再次触发本方法的写入链。
        try {
            Method reqPad = qsc.getMethod("requestScrollerTopPaddingUpdate");
            reqPad.setAccessible(true);
            reqPad.invoke(qsci);
        } catch (Throwable ignored) {
        }

        int n = staleEhN++;
        if (n < 8) {
            L.always(TAG, "portrait stale mExpansionHeight fix #" + n
                    + ": " + (int) eh + " -> " + target
                    + " (min=" + minEh + " max=" + maxEh
                    + " frac=" + frac + ")");
        }
    }
}
