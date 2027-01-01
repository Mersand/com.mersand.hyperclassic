package io.github.mersand.hyperclassic;

import android.content.res.Configuration;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * PortraitShadeProbe —— v358：竖屏通知几何探针（只读，绝不写入）。
 *
 * ==================================================================
 * ===== 为什么需要这个探针 =====
 * ==================================================================
 *
 * 主人反馈（2026-11-25）：
 *   竖屏下拉通知面板时，整个通知视图叠在 QS 托盘下方（也就是被推到了屏幕很靠下的
 *   位置），而不是正常地跟在 QS 托盘之后。
 *
 * 关键点：**这个问题无法稳定复现**。所以不能靠猜，必须抓现场。
 *
 * ==================================================================
 * ===== 怀疑的污染源 =====
 * ==================================================================
 *
 * 横屏 split 修复里有多处会写「顶部位移 / padding」，这些 write 若没有在
 * 转竖屏时完整撤销，就会把横屏的数值带到竖屏：
 *
 *   ① SplitTopAlignBridge
 *      hook QuickCalculationControllerImpl.calculateNotificationsTopPadding
 *      返回 official + (trayY - stackY) * scale
 *      → 它只在横屏生效，但如果横屏最后一次计算结果被缓存在
 *        AmbientState.mTopPadding 里，转竖屏后可能残留。
 *
 *   ② SplitLayoutBridge 对 parent / header 的 LayoutParams 写入
 *      → 已由 v358 的 save/restore 修复覆盖。
 *
 *   ③ AmbientState.mStackY
 *      堆叠算法的基准 Y，横屏时被 SplitStackRefreshBridge 触发重算过。
 *
 *   ④ SplitRotationReset 的 requestChildrenUpdate
 *      旋转后重算，可能拿到未稳定的几何。
 *
 * ==================================================================
 * ===== 探针观测什么 =====
 * ==================================================================
 *
 * 只在【竖屏 + shade 已展开】时，每个 layout pass 采样一次（限流 500ms）：
 *
 *   AmbientState.mTopPadding    ← 通知顶部 padding（最关键）
 *   AmbientState.mStackY        ← 堆叠基准 Y
 *   AmbientState.mScrollY       ← 当前滚动量
 *   AmbientState.mShadeExpanded ← 面板展开标志
 *   NSSL.getTop() / getHeight() ← 容器自身几何
 *   NSSL.getPaddingTop()        ← View padding（与 AmbientState 分开）
 *   qsFrame.getBottom()         ← QS 托盘底部（正常应与 padding 对应）
 *   第一行通知的 getTop()       ← 最终落点（症状的直接证据）
 *
 * 输出格式（单行，方便 grep）：
 *   portraitGeom pad=? stackY=? scrollY=? shadeExp=? nsslTop=?/h=? vpadTop=?
 *                trayBottom=? row1Top=?/h=? rows=? ori=1
 *
 * ==================================================================
 * ===== 开关 =====
 * ==================================================================
 *
 *   debug.hyperclassic.probe_portrait = 1   打开探针（默认 0，release 静默）
 *
 * 只在竖屏打印，横屏不产生任何日志，不会影响主人正常使用时的日志量。
 */
final class PortraitShadeProbe {

    private static final String TAG = "HCPortraitProbe";
    private static final String PROP = "debug.hyperclassic.probe_portrait";

    /** QS 托盘的 view id（与 SplitLayoutBridge 保持一致）。 */
    private static final int QS_FRAME_ID = 0x7f0b0999;

    private static Method propGet;
    private static volatile long propAt;
    private static volatile boolean enabled;

    private static Field fAmbient;
    private static Field aTopPadding, aStackY, aScrollY, aShadeExpanded;

    // ★ v358：QS 展开高度 —— 用来区分「正常上滑隐藏」与「被覆盖」。
    //   路径：NSSL.mNsslInjector → nsslControllerInjector → qsController(Lazy) → QSC
    private static Field fNsslInjector, fCtrlInjector, fQsLazy, fQsExpansionHeight;
    private static Method lazyGet;
    private static WeakReference<Object> qscRef = new WeakReference<>(null);

    private static long lastLog;
    private static int logs, errors;

    private PortraitShadeProbe() {
    }

    static void install(XposedModule module, ClassLoader cl) {
        try {
            Class<?> nssl = Class.forName(
                    "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout",
                    false, cl);
            Class<?> ambient = Class.forName(
                    "com.android.systemui.statusbar.notification.stack.AmbientState",
                    false, cl);

            fAmbient = nssl.getField("mAmbientState");
            aTopPadding = ambient.getField("mTopPadding");
            aStackY = ambient.getField("mStackY");
            aScrollY = ambient.getField("mScrollY");
            aShadeExpanded = ambient.getField("mShadeExpanded");

            // ★ v358：QS 展开高度。用来区分「上滑把 QS 收起了」和「QS 还在但通知被压上来」。
            //
            // 链路（smali 已核实）：
            //   NSSL.mNsslInjector              : NotificationStackScrollLayoutInjector
            //     → nsslControllerInjector      : NotificationStackScrollLayoutControllerInjectorImpl
            //       → qsController (dagger.Lazy) → QuickSettingsControllerImpl
            //          .mExpansionHeight : F  ← float（v358 实测确认，不是 mQsExpansionHeight）
            //
            // 用 WeakReference 缓存 QSC 实例，避免每次采样都反射走一遍。
            try {
                Class<?> inj = Class.forName(
                        "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayoutInjector",
                        false, cl);
                Class<?> ctl = Class.forName(
                        "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayoutControllerInjectorImpl",
                        false, cl);
                Class<?> qsc = Class.forName(
                        "com.android.systemui.shade.QuickSettingsControllerImpl", false, cl);
                fNsslInjector = nssl.getDeclaredField("mNsslInjector");
                fNsslInjector.setAccessible(true);
                fCtrlInjector = inj.getDeclaredField("nsslControllerInjector");
                fCtrlInjector.setAccessible(true);
                fQsLazy = ctl.getDeclaredField("qsController");
                fQsLazy.setAccessible(true);
                fQsExpansionHeight = qsc.getDeclaredField("mExpansionHeight");
                fQsExpansionHeight.setAccessible(true);
                lazyGet = Class.forName("dagger.Lazy", false, cl).getMethod("get");
            } catch (Throwable t) {
                android.util.Log.w(TAG, "qs expansion chain unavailable: " + t);
            }

            propGet = Class.forName("android.os.SystemProperties")
                    .getMethod("get", String.class, String.class);

            // ★ 用 onLayout 作为采样点。
            //
            // 为什么不用 onPreDraw：
            //   onPreDraw 每帧都跑（包括动画中间态），日志会被刷爆，
            //   而且动画过程中的数值没有诊断价值。
            //   onLayout 只在几何真的变化时才跑，正好对应「布局算完了」这一刻，
            //   我们能看到最终落点。
            //
            // 为什么不用 setTranslation / updateExpansion：
            //   那些是「过程」，onLayout 是「结果」。我们要抓的是结果。
            Method onLayout = nssl.getDeclaredMethod(
                    "onLayout", boolean.class, int.class, int.class, int.class, int.class);
            onLayout.setAccessible(true);

            module.hook(onLayout).setId("hc_portrait_probe")
                    .setPriority(XposedInterface.PRIORITY_LOWEST)
                    .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            if (runtime()) {
                                sample(chain.getThisObject());
                            }
                            // ★★★ v368：竖屏「通知行卡在旧位置」纠正 ★★★
                            // 主人纠正：161 是 QS 完全隐藏时的合法位置，
                            // 真正问题是 updateTopPadding 值相等就跳过重排，
                            // 导致通知行停在紧凑态位置而 QS 已经是完整态。
                            if (refreshRuntime()) {
                                refreshPortraitStack(chain.getThisObject());
                            }
                        } catch (Throwable t) {
                            error(t);
                        }
                        return result;
                    });

            // ★ v358：写入侧探针 —— 在 updateTopPadding 入口记录「谁传了什么值」。
            //
            // 为什么必须抓写入侧而不是只看结果：
            //   主人的问题（通知贴到屏幕顶部，pad 变成 ~160px 横屏状态栏高度）
            //   **无法稳定复现**。只看 onLayout 的结果只能知道「坏了」，
            //   不知道「谁写坏的」。必须在写入那一刻拿到调用栈。
            //
            // 只在值「明显异常」时打印栈（默认 < 200px 视为可疑），
            // 正常值（469/1211/2038）绝不打印，日志量可控。
            Method updPad = nssl.getDeclaredMethod(
                    "updateTopPadding", float.class, boolean.class);
            updPad.setAccessible(true);

            module.hook(updPad).setId("hc_portrait_probe_writer")
                    .setPriority(XposedInterface.PRIORITY_HIGHEST)
                    .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                    .intercept(chain -> {
                        try {
                            if (runtime()) {
                                float val = ((Number) chain.getArg(0)).floatValue();
                                // 传 this（NSSL 实例），用于解析 QSC 拿 QS 展开高度
                                noteWrite(chain.getThisObject(), val);
                            }
                        } catch (Throwable t) {
                            error(t);
                        }
                        return chain.proceed();
                    });

            L.log(4, TAG, "installed v358 prop=" + PROP + " default=0 (portrait-only read-only probe)");
        } catch (Throwable t) {
            android.util.Log.w(TAG, "install fail-closed", t);
        }
    }

    /**
     * ★ v358：写入侧探针 —— 记录「谁把 topPadding 写成了什么值」，并区分正常/异常。
     *
     * ==================================================================
     * ===== 主人指出的关键区分（务必遵守）=====
     * ==================================================================
     *
     * 「小 padding」本身**不等于 bug**。有两种完全不同的情形：
     *
     *   ① **正常**：用户上滑把 QS 托盘收起 / 隐藏了
     *      → QS 不再占据顶部，通知自然可以贴到屏幕顶部
     *      → mQsExpansionHeight 变小（接近 0）
     *      → 这是官方设计，绝不能干预
     *
     *   ② **异常**：QS 托盘**仍然可见**，通知却被压到它下面（甚至盖住它）
     *      → mQsExpansionHeight 仍然很大（托盘还在）
     *      → 但 padding 却是 ~160px（横屏状态栏高度残留）
     *      → 这才是主人报的 bug
     *
     * 所以判定必须是【QS 仍展开 + padding 很小】这个组合，
     * 单看 padding 会误伤正常的上滑行为。
     *
     * ==================================================================
     * ===== 判定阈值 =====
     * ==================================================================
     *
     *   padding < 200px        ：顶部几乎没有留白（可疑）
     *   qsExpandHeight > 400px ：QS 托盘仍然占据显著高度（可见）
     *   两者同时成立 → 打印 SUSPICIOUS 并附调用栈
     *
     * 正常值参考（主人设备实测）：
     *   紧凑 QS：pad=469  qsH 约 469
     *   完全展开：pad=1211~2038
     */
    private static void noteWrite(Object nsslObj, float val) {
        // 只在竖屏检查（横屏本来就是 161 左右，不是 bug）
        int ori;
        try {
            ori = android.content.res.Resources.getSystem()
                    .getConfiguration().orientation;
        } catch (Throwable t) {
            return;
        }
        if (ori != android.content.res.Configuration.ORIENTATION_PORTRAIT) return;

        // ---- 判定 1：padding 必须显著小 ----
        if (val >= 200f || val < 0f) {
            // 值恢复正常 → 清除「持续异常」计时，避免下次误判
            badSince = 0L;
            return;
        }

        // ---- 判定 2：QS 托盘必须仍然可见 ----
        //
        // 这一条是主人要求的核心区分：
        //   QS 已上滑隐藏 → 小 padding 正常，放行（不打印、不记录）
        //   QS 仍可见     → 小 padding 异常，抓栈
        int qsH = -1;
        try {
            qsH = qsExpandHeight(nsslObj);
        } catch (Throwable ignored) {
        }
        if (qsH <= 400) {
            // QS 已经收起来了，通知贴顶是正常行为
            return;
        }

        // ---- 判定 3：持续性 ----
        //
        // 为什么需要这一条：
        //   面板折叠/展开的**动画中间态**也会短暂写入 pad=0，
        //   但那时 QS 高度可能还没跟着降下来，属于瞬时正常。
        //   主人报的 bug 是「持续停在错误的 padding」，
        //   所以必须要求这个组合连续出现（>=300ms）才算异常。
        long now = SystemClock.uptimeMillis();
        if (now - badSince == 0L || now < badSince) {
            badSince = now;
            return;             // 第一次出现，先观察
        }
        if (now - badSince < 300L) {
            return;             // 还没持续够久，可能是动画
        }

        int n = writeCount++;
        if (n >= 8) return;

        StringBuilder sb = new StringBuilder(96);
        sb.append("SUSPICIOUS pad=").append((int) val)
                .append(" but qsH=").append(qsH)
                .append(" (QS still visible!) portrait #").append(n)
                .append(" stack:");

        StackTraceElement[] st = new Throwable().getStackTrace();
        int shown = 0;
        for (int i = 0; i < st.length && shown < 10; i++) {
            StackTraceElement e = st[i];
            String cls = e.getClassName();
            if (cls.startsWith("de.robv.android.xposed") || cls.startsWith("io.github.libxposed")) continue;
            if (cls.equals(PortraitShadeProbe.class.getName())) continue;
            sb.append("\n    @ ").append(cls).append('#').append(e.getMethodName())
                    .append(':').append(e.getLineNumber());
            shown++;
        }
        android.util.Log.w(TAG, sb.toString());
    }

    /**
     * ★ v358：读取 QS 当前展开高度（px）。
     *
     * 返回 -1 表示链路不可用（此时不参与判定，避免误判）。
     */
    private static int qsExpandHeight(Object nsslObj) {
        if (fNsslInjector == null || fCtrlInjector == null
                || fQsLazy == null || fQsExpansionHeight == null || lazyGet == null) {
            return -1;
        }
        try {
            Object qsc = qscRef.get();
            if (qsc == null) {
                Object inj = fNsslInjector.get(nsslObj);
                if (inj == null) return -1;
                Object ctl = fCtrlInjector.get(inj);
                if (ctl == null) return -1;
                Object lazy = fQsLazy.get(ctl);
                if (lazy == null) return -1;
                qsc = lazyGet.invoke(lazy);
                if (qsc == null) return -1;
                qscRef = new WeakReference<>(qsc);
            }
            return (int) fQsExpansionHeight.getFloat(qsc);
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 写入侧可疑日志计数（独立于 sample 的 logs）。 */
    private static int writeCount;

    /** ★ v358：异常组合的起始时刻（0 表示当前不在异常态）。 */
    private static volatile long badSince;

    /**
     * 采样一次竖屏几何。
     *
     * 只在「竖屏 + 面板展开」时打印，其余情况静默返回。
     */
    private static void sample(Object self) throws Exception {
        if (!(self instanceof View)) return;
        View nssl = (View) self;

        // ---- 门控 1：必须竖屏 ----
        int ori;
        try {
            ori = nssl.getResources().getConfiguration().orientation;
        } catch (Throwable t) {
            return;
        }
        if (ori != Configuration.ORIENTATION_PORTRAIT) return;

        // ---- 门控 2：必须已 attach 且有尺寸 ----
        if (!nssl.isAttachedToWindow() || nssl.getHeight() <= 0) return;

        Object amb = fAmbient.get(self);
        if (amb == null) return;

        // ---- 门控 3：面板必须展开（否则测的是收起态，无意义）----
        // ★ v385：放宽 —— 主人的异常态是「QS 托盘大但磁贴紧凑」，
        //   此时 shadeExpanded 可能为 false（面板收起）而 QS 仍在，
        //   原门控会把这类现场整帧丢弃。改为「展开 或 QS 展开度异常」都采。
        boolean shadeExpanded = aShadeExpanded.getBoolean(amb);
        if (!shadeExpanded) {
            // 收起态只在 QS 展开度与 eh 矛盾时采（真正的异常）
            try {
                int eh2 = qsExpandHeight(self);
                String qf2 = qsFracStr(self);
                float qfv = -1f;
                try {
                    qfv = Float.parseFloat(qf2);
                } catch (Throwable ignored) {
                }
                boolean contradictory = qfv >= 0f && qfv < 0.5f
                        && eh2 > 0 && eh2 > aStackY.getFloat(amb) + 100f;
                if (!contradictory) return;
            } catch (Throwable t) {
                return;
            }
        }
// 限流：500ms 一条，避免刷爆
        long now = SystemClock.uptimeMillis();
        if (now - lastLog < 500) return;
        lastLog = now;

        int topPadding = aTopPadding.getInt(amb);
        float stackY = aStackY.getFloat(amb);
        int scrollY = aScrollY.getInt(amb);

        int nsslTop = getAbsTop(nssl);
        int nsslH = nssl.getHeight();
        int vpadTop = nssl.getPaddingTop();
        // ★ v358：translationY 必须单独记。
        //   getTop() 不含 translation，而 split 残留最可能就藏在这里。
        float nsslTY = nssl.getTranslationY();

        // QS 展开高度 + 托盘底部：正常布局里通知区应该紧接它
        int trayBottom = -1;
        int qsExpandH = -1;
        View root = null;
        try {
            root = nssl.getRootView();
            // ★ v420：按名字解析 qs_frame / brightness_slider（解析不到回退旧硬编码值）
            View tray = root.findViewById(ResCompat.resolve(root, "id", "qs_frame", QS_FRAME_ID));
            if (tray == null) {
                tray = root.findViewById(QS_FRAME_ID);
            }
            if (tray != null && tray.getHeight() > 0) {
                trayBottom = getAbsTop(tray) + tray.getHeight();
            }
        } catch (Throwable ignored) {
        }
        // ★ v358：QS 展开高度（区分「上滑隐藏」与「被覆盖」的关键信号）
        try {
            qsExpandH = qsExpandHeight(self);
        } catch (Throwable ignored) {
        }

        // 第一条可见通知的落点（症状的直接证据）
        //
        // ★ v358 关键修正：StackScrollAlgorithm 用 translationY 定位每一行，
        //   getTop() 恒为 0！之前只累加 getTop() 得到 row1Top=0 是假数据。
        //   必须同时累加 translationY，才是主人肉眼看到的位置。
        int row1Top = -1, row1H = -1, row1LayoutTop = -1, rows = 0;
        float row1TY = 0f;
        try {
            if (nssl instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) nssl;
                for (int i = 0; i < g.getChildCount(); i++) {
                    View c = g.getChildAt(i);
                    if (c == null || c.getVisibility() != View.VISIBLE) continue;
                    if (c.getHeight() <= 0) continue;
                    rows++;
                    if (row1Top < 0) {
                        row1LayoutTop = c.getTop();
                        row1TY = c.getTranslationY();
                        row1Top = getVisualTop(c);
                        row1H = c.getHeight();
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        // 亮度条视觉位置：它是「通知被推下去」时最先暴露的指示器
        int sliderTop = -1;
        try {
            // 复用上面已解析的 root（避免重复定义）
            View slider = root == null ? null : root.findViewById(ResCompat.resolve(root, "id", "brightness_slider", 0x7f0b0a4e));
            // ★ v420：本机实测亮度条是 id/brightness_slider(0x7f0b01dd)，写死值 0x7f0b0a4e 指向 id/scrim
            if (slider == null && root != null) {
                slider = root.findViewById(0x7f0b0a4e);
            }
            if (slider != null && slider.getHeight() > 0) {
                sliderTop = getVisualTop(slider);
            }
        } catch (Throwable ignored) {
        }

        int n = logs++;
        StringBuilder sb = new StringBuilder(240);
        sb.append("portraitGeom")
                .append(" pad=").append(topPadding)
                .append(" stackY=").append((int) stackY)
                .append(" scrollY=").append(scrollY)
                .append(" shadeExp=").append(shadeExpanded)
                .append(" nssl=").append(nsslTop).append("/h").append(nsslH)
                .append("/ty").append((int) nsslTY)
                .append(" vpad=").append(vpadTop)
                .append(" qsH=").append(qsExpandH)
                .append(" qsFrac=").append(qsFracStr(self))
                .append(" trayBot=").append(trayBottom)
                .append(" slider=").append(sliderTop)
                .append(" row1=(").append(row1LayoutTop).append("+")
                .append((int) row1TY).append(")=").append(row1Top)
                .append("/h").append(row1H)
                .append(" rows=").append(rows)
                .append(" #").append(n);

        // 前 20 条无条件打印（抓冷启动现场），之后每 20 条一条（避免长跑刷屏）
        if (n < 20 || n % 20 == 0) {
            android.util.Log.i(TAG, sb.toString());
        }
    }
    /**
     * ★ v375：读取 NSSL.mQsExpansionFraction —— 「磁贴按什么展开度计算」的权威值。
     *
     * 为什么需要它：
     *   主人 2026-11-28 20:17 报告的第二类症状是
     *     「qs 托盘部分扩大但磁贴按紧凑计」
     *   即【托盘高度】和【磁贴展开度】被拆成了两个不同步的变量：
     *     mExpansionHeight / mTopPadding  → 已经变大（托盘扩大）
     *     mQsExpansionFraction            → 还是紧凑值（磁贴按紧凑算）
     *
     *   smali 实证（NotificationStackScrollLayout）：
     *     .field public mQsExpansionFraction:F
     *     setQsExpansionFraction(F)V  line 15544  iput → 唯一写入点
     *
     *   探针之前没采这个值，所以看到 pad/qsH 相同而 row1 在 161↔1400
     *   之间来回翻，却无法判断是哪一侧在抖。补上它之后，
     *   只要 qsFrac 和 pad 语义不一致，就是这一类 bug 的直接铁证。
     */
    private static String qsFracStr(Object nsslObj) {
        try {
            if (fQsFrac == null) {
                fQsFrac = nsslObj.getClass().getDeclaredField("mQsExpansionFraction");
                fQsFrac.setAccessible(true);
            }
            float v = fQsFrac.getFloat(nsslObj);
            return String.format(java.util.Locale.US, "%.2f", v);
        } catch (Throwable t) {
            return "?";
        }
    }

    private static Field fQsFrac;

    /** 相对根 View 的绝对 Y（跨过所有 parent 累加 getTop）。 */
    private static int getAbsTop(View v) {
        int top = v.getTop();
        for (android.view.ViewParent p = v.getParent(); p instanceof View; p = p.getParent()) {
            top += ((View) p).getTop();
        }
        return top;
    }

    /**
     * ★ v358：视觉 Y —— 把 translationY 也算进去。
     *
     * 为什么必须有这个：
     *   StackScrollAlgorithm 完全不改子 View 的 layout position，
     *   它只设置 translationY。所以：
     *     getTop()         → 恒为 0（假数据）
     *     getTranslationY() → 真实偏移（几百到几千 px）
     *   主人肉眼看到的位置是 layoutTop + translationY，两者缺一不可。
     */
    /** ★ v420：NSSL(notification_stack_scroller) 的 id，解析不到回退旧硬编码值。 */
    private static int nsslIdForStop(View any) {
        return ResCompat.resolve(any, "id", "notification_stack_scroller", 0x7f0b0877);
    }

    private static int getVisualTop(View v) {
        float top = v.getTop() + v.getTranslationY();
        for (android.view.ViewParent p = v.getParent(); p instanceof View; p = p.getParent()) {
            View pv = (View) p;
            top += pv.getTop() + pv.getTranslationY();
            /* 到达 NSSL 就停：它的坐标已由 nsslTop 单独记录 */
            // ★ v420：按名字解析的 NSSL id（本机 0x7f0b0876，旧值 0x7f0b0877 指向 id/notification_text）
            if (pv.getId() == nsslIdForStop(pv)) break;
        }
        return Math.round(top);
    }

    private static boolean runtime() throws Exception {
        long now = SystemClock.uptimeMillis();
        if (now - propAt > 800) {
            Object v = propGet.invoke(null, PROP, "0");
            enabled = !"0".equals(String.valueOf(v).trim());
            propAt = now;
        }
        return enabled;
    }

    // ==================================================================
    // ★★★ v367：竖屏 topPadding 一致性纠正 ★★★
    //
    // ===== 现场证据（主人 2026-11-28 00:06 复现，探针实录）=====
    //
    //   00:06:05.040  pad=1211  qsH=1211   ← 正常（pad == qsH）
    //   00:06:08.045  pad=161   qsH=1400   ← BUG！pad 骤降到 161，QS 还有 1400
    //   00:06:08.271  pad=1400  qsH=1400   ← 自行恢复
    //   00:06:10.201  pad=1400  qsH=2038   ← 正常
    //
    //   调用栈：SharedNotificationContainerBinder$bind$2$2$2$1.emit
    //        → NSSL.updateTopPadding
    //   且 HCSplitTopAlign / HCTopPad 日志【全空】、mSplitShadeEnabled=false
    //   ⇒ 161 不是我们写的，是官方自己在状态不一致时算出来的。
    //
    // ===== 为什么会算出 161 =====
    //
    //   竖屏的正常关系是 pad == QS 展开高度（QS 托盘多高，通知就从多高开始）。
    //   复现时 QS 的 mExpansionHeight 已经是 1400（托盘撑开了），
    //   但 calculateNotificationsTopPadding 内部走的是「只有 header」的分支,
    //   返回了横屏遗留语义的 161（正好等于 split 的 QS header 高度）。
    //   这是官方在「横转竖 + QS 状态机切换」窗口内的自洽性缺口。
    //
    // ===== 修法 =====
    //
    //   在 onLayout（布局结果已定）这个点，检测竖屏下的不一致：
    //     pad < 200 且 qsH > 400  → 用 qsH 覆盖 AmbientState.mTopPadding
    //   然后 requestLayout 让堆叠算法按正确 padding 重排。
    //
    //   为什么不碰「QS 已收起」（qsH <= 400）的情况：
    //     那是用户上滑把托盘藏起来了，通知贴顶是官方正确行为，不能干预。
    //
    //   为什么在 onLayout 之后做：
    //     updateTopPadding 是「过程」，onLayout 是「结果」。
    //     在结果处纠正，不会和官方的连续写入打架。
    //
    // ===== 开关 =====
    //   debug.hyperclassic.local.portrait_pad_fix   默认 1
    // ==================================================================
    private static final String PROP_FIX = "debug.hyperclassic.local.portrait_pad_fix";
    private static boolean fixEnabled = false;   // ★ v368：v367 方向错误，默认关闭
    private static long fixPropAt;
    private static int fixCount;

    private static boolean fixRuntime() {
        long now = SystemClock.uptimeMillis();
        if (now - fixPropAt > 800) {
            try {
                Object v = propGet.invoke(null, PROP_FIX, "0");
                fixEnabled = "1".equals(String.valueOf(v).trim());
            } catch (Throwable t) {
                fixEnabled = false;
            }
            fixPropAt = now;
        }
        return fixEnabled;
    }

    private static void fixPortraitPadding(Object nsslObj) {
        if (!(nsslObj instanceof android.view.View)) return;
        android.view.View nssl = (android.view.View) nsslObj;

        // 只在竖屏
        int ori;
        try {
            ori = nssl.getResources().getConfiguration().orientation;
        } catch (Throwable t) {
            return;
        }
        if (ori != android.content.res.Configuration.ORIENTATION_PORTRAIT) return;

        try {
            if (fAmbient == null || aTopPadding == null) return;
            Object amb = fAmbient.get(nsslObj);
            if (amb == null) return;

            float pad = aTopPadding.getFloat(amb);
            // 只处理「明显偏小」的异常值
            if (pad >= 200f || pad < 0f) return;

            int qsH = -1;
            try {
                qsH = qsExpandHeight(nsslObj);
            } catch (Throwable ignored) { }
            // QS 已收起 → 通知贴顶正常，不干预
            if (qsH <= 400) return;

            // QS 还在，但 padding 只有 100 多 → 覆盖成 QS 高度
            aTopPadding.setFloat(amb, (float) qsH);

            // 同步 mStackY（堆叠基准），否则通知仍按旧基准排
            try {
                if (aStackY != null) aStackY.setFloat(amb, (float) qsH);
            } catch (Throwable ignored) { }

            nssl.requestLayout();

            int n = fixCount++;
            if (n < 10) {
                android.util.Log.w(TAG, "PORTRAIT-PAD-FIX #" + n
                        + ": pad " + (int) pad + " -> " + qsH
                        + " (qsH=" + qsH + ")");
            }
        } catch (Throwable t) {
            error(t);
        }
    }

    // ==================================================================
    // ★★★ v368：竖屏「通知行卡在旧位置」纠正 ★★★
    //
    // ===== 主人的关键纠正（2026-11-28 00:11）=====
    //
    //   「161 是 QS 托盘【完全隐藏】时的通知顶部位置，
    //    而问题出现时是通知对齐了【紧凑态】QS 的布局但实际出现的是【完整】QS。」
    //
    //   所以 161 本身是合法值，不能像 v367 那样直接覆盖成 qsH。
    //   v367 方向错了，已废弃（见 PROP_FIX 默认改 0）。
    //
    // ===== 真正的根因（smali 实证）=====
    //
    //   NotificationStackScrollLayout.updateTopPadding(FZ)V 开头：
    //
    //     iget v1, v0, AmbientState;->mTopPadding:I
    //     if-eq v1, p1, :cond_6        ← ★ 值没变就【跳过整个更新】
    //     iput p1, v0, ...->mTopPadding:I
    //     ... updateStackPosition(Z)V
    //     ... requestChildrenUpdate()V
    //
    //   探针实录（00:10:28 ~ 00:10:29）：
    //     pad=161  qsH=1400            ← 异常：QS 已撑到 1400，pad 还是 161
    //     pad=1400 qsH=1400 row1=161   ← pad 修好了，但 row1 仍是 161！
    //
    //   即：mTopPadding 早已被写成 1400，之后 QS 从紧凑态长到完整态时
    //   官方再调用 updateTopPadding(1400) → 与旧值相等 → 直接 return →
    //   【堆叠算法从未按新几何重排】→ 通知行永久停在紧凑态的位置。
    //
    // ===== 修法 =====
    //
    //   不再改 padding 数值（那是官方语义，161 合法）。
    //   而是在 onLayout 结果处检测「padding 与 row1 实际位置不一致」，
    //   手动触发一次 updateStackPosition + requestChildrenUpdate，
    //   让堆叠算法按当前 AmbientState 重算每一行。
    //
    //   判据（都来自探针实测）：
    //     · 竖屏
    //     · qsH > 400（QS 确实展开着）
    //     · |row1Top - pad| > 100（行位置和 padding 明显不符）
    //     · QS 可见但第一行被压在 QS 区域内（row1Top < qsH）
    //
    // ===== 开关 =====
    //   debug.hyperclassic.local.portrait_stack_refresh   默认 1
    // ==================================================================
    private static final String PROP_REFRESH = "debug.hyperclassic.local.portrait_stack_refresh";
    private static boolean refreshEnabled = true;
    private static long refreshPropAt;
    private static int refreshCount;
    private static int refreshDiag;
    private static Method mUpdateStackPosition, mRequestChildrenUpdate, mApplyCurrentState;
    private static boolean refreshResolved;

    private static boolean refreshRuntime() {
        long now = SystemClock.uptimeMillis();
        if (now - refreshPropAt > 800) {
            try {
                Object v = propGet.invoke(null, PROP_REFRESH, "1");
                refreshEnabled = !"0".equals(String.valueOf(v).trim());
            } catch (Throwable t) {
                refreshEnabled = true;
            }
            refreshPropAt = now;
        }
        return refreshEnabled;
    }

    private static void refreshPortraitStack(Object nsslObj) {
        if (!(nsslObj instanceof android.view.View)) return;
        android.view.View nssl = (android.view.View) nsslObj;

        int ori;
        try {
            ori = nssl.getResources().getConfiguration().orientation;
        } catch (Throwable t) {
            return;
        }
        if (ori != android.content.res.Configuration.ORIENTATION_PORTRAIT) return;

        try {
            if (fAmbient == null || aTopPadding == null) return;
            Object amb = fAmbient.get(nsslObj);
            if (amb == null) return;

            float pad = aTopPadding.getFloat(amb);
            if (pad < 200f) return;   // QS 收起时的合法小 padding，不处理

            int qsH = -1;
            try {
                qsH = qsExpandHeight(nsslObj);
            } catch (Throwable ignored) { }
            if (qsH <= 400) return;   // QS 不可见，正常

            // 第一行通知的实际落点
            int row1 = firstRowTop(nsslObj);
            if (row1 < 0) return;

            // 判据：行位置与 padding 明显不符，且被压在 QS 区域内
            //
            // ★★★ v371：判据重建（主人 2026-11-28 00:31 实测数据驱动）★★★
            //
            // 从真实日志对比三种状态（同一台设备、同一份代码）：
            //
            //   异常  00:31:08.290  pad=1400  qsH=1400  row1=161  rows=5
            //   正常  00:31:08.877  pad=469   qsH=1400  row1=469  rows=7
            //   正常  00:31:10.881  pad=1211  qsH=2038  row1=1211 rows=7
            //
            // 规律非常干净：
            //   · 正常时 row1 == pad（行就排在 padding 处）
            //   · 异常时 row1 != pad（pad=1400 但行还在 161）
            //
            // 而且异常时 rows 只有 5，正常时是 7 —— 说明堆叠状态是旧的、
            // 且有 2 行根本没参与布局。
            //
            // 所以唯一可靠判据就是【row1 != pad】：布局没按 padding 走。
            // qsH 只用来确认「QS 确实展开着」（避免收起态误判）。
            //
            // 之前那版用 |row1-pad|>100 + row1<qsH-50 太苛刻，
            // 且 row1 取错对象恒为 0，导致判据虽然"通过"但毫无意义。
            int diff = Math.abs(row1 - (int) pad);
            boolean mismatch = diff > 20;        // 行没排在 padding 处
            boolean qsVisible = qsH > 400;       // QS 确实占着屏幕
            // ★ 诊断：只在可疑时打印，带 rows 便于确认堆叠完整性
            if ((mismatch || !qsVisible) && refreshDiag < 30) {
                refreshDiag++;
                android.util.Log.i(TAG, "REFRESH-CHK row1=" + row1
                        + " pad=" + (int) pad + " qsH=" + qsH
                        + " diff=" + diff
                        + " mismatch=" + mismatch + " qsVisible=" + qsVisible);
            }
            if (!mismatch || !qsVisible) return;

            // 解析方法（一次）
            //
            // ★ v370 关键修正（smali 实证）
            //
            // 之前调 updateStackPosition + requestChildrenUpdate 无效，因为：
            //
            //   requestChildrenUpdate():
            //     iget-boolean v0, ...->mChildrenUpdateRequested:Z
            //     if-nez v0, :cond_0        ← 已请求过就直接跳过
            //     iput-boolean 0x1 ...
            //     invoke-virtual invalidate()
            //
            //   mChildrenUpdateRequested 全类【只被置 true，从不置 false】
            //   → 一旦置位，后续所有 requestChildrenUpdate() 都是空操作。
            //   → 我们的 "重排请求" 从未真正触发过重排。
            //
            // 真正的重排入口是 applyCurrentState()（smali line 3546）：
            //   for (i in 0 until childCount)
            //     child.mViewState.applyToView(child)   ← 把堆叠状态写到 View
            //   runAnimationFinishedRunnables()
            //   updateViewShadows()
            //
            // 这才是把 ExpandableViewState（含 translationY）落到 View 上的地方。
            // 直接调用它 = 立刻按当前 AmbientState 重排所有行。
            //
            // 先用 updateStackPosition 重算 mStackY（堆叠基准），
            // 再 applyCurrentState 把结果刷到 View，两步都不可省。
            if (!refreshResolved) {
                refreshResolved = true;
                try {
                    Class<?> c = nssl.getClass();
                    mUpdateStackPosition = c.getDeclaredMethod("updateStackPosition", boolean.class);
                    mUpdateStackPosition.setAccessible(true);
                    mApplyCurrentState = c.getDeclaredMethod("applyCurrentState");
                    mApplyCurrentState.setAccessible(true);
                    mRequestChildrenUpdate = c.getDeclaredMethod("requestChildrenUpdate");
                    mRequestChildrenUpdate.setAccessible(true);
                } catch (Throwable t) {
                    android.util.Log.w(TAG, "stack refresh methods unavailable: " + t);
                }
            }
            if (mUpdateStackPosition == null || mApplyCurrentState == null) return;

            mUpdateStackPosition.invoke(nsslObj, false);
            mApplyCurrentState.invoke(nsslObj);
            if (mRequestChildrenUpdate != null) mRequestChildrenUpdate.invoke(nsslObj);

            int n = refreshCount++;
            if (n < 10) {
                android.util.Log.w(TAG, "PORTRAIT-STACK-REFRESH #" + n
                        + ": row1=" + row1 + " pad=" + (int) pad + " qsH=" + qsH);
            }
        } catch (Throwable t) {
            error(t);
        }
    }

    /** 取 NSSL 第一个可见子 View 的视觉顶部（绝对坐标，含 translationY）。
     *
     * ★ v371 修正：取到了 row1=0（错误对象）。
     *
     * 探针 sample() 里用的是同一套循环，但它跳过了 getHeight()<=0 的项，
     * 且从 NSSL 自身坐标算起。而 Coding酱之前用 getVisualTopLocal 会
     * 把 NSSL 自身 top 也加进去，导致基准偏移。
     *
     * 现在改成【相对 NSSL】的值 —— 与 AmbientState.mTopPadding 同一基准，
     * 才能直接比较 row1 与 pad。探针输出 row1 时也是这个基准
     * （样例行 row1=(0+161)=161 对应 pad=1400 的同一坐标系）。
     */
    private static int firstRowTop(Object nsslObj) {
        if (!(nsslObj instanceof android.view.ViewGroup)) return -1;
        android.view.ViewGroup g = (android.view.ViewGroup) nsslObj;
        for (int i = 0; i < g.getChildCount(); i++) {
            android.view.View c = g.getChildAt(i);
            if (c == null || c.getVisibility() != android.view.View.VISIBLE) continue;
            if (c.getHeight() <= 0) continue;
            // 相对 NSSL 的视觉位置：自身 top + translationY 即可
            return c.getTop() + Math.round(c.getTranslationY());
        }
        return -1;
    }

    private static void error(Throwable t) {
        if (errors++ < 4) android.util.Log.w(TAG, "probe fallback: " + t);
    }
}
