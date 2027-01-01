package io.github.mersand.hyperclassic;

import android.os.Looper;
import android.view.View;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * SplitTopAlignBridge —— v280 L4 层：把通知列顶部对齐到 QS 托盘上沿。
 *
 * 来源：v225 已验证（像素实测 -6px → -1px）。
 * hook QuickSettingsControllerImpl.calculateNotificationsTopPadding(float, boolean, int)
 * 返回官方值 + 「托盘 Y - 通知栈 Y」的差值，按 expansion fraction 渐变。
 *
 * prop: debug.hyperclassic.split_top_align        默认 1
 *       debug.hyperclassic.split_top_align_extra  默认 0（px 微调）
 */
final class SplitTopAlignBridge {
    private static final String TAG = "HCSplitTopAlign", PROP = "debug.hyperclassic.split_top_align";
    private static final String NSSL = "com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout";

    private static Method propGet, lazyGet;
    private static Field nsslInjector, owner, qsLazy, fragment, container, bgField, split, barState, fraction;
    private static volatile WeakReference<View> cachedContainer = new WeakReference<>(null);
    private static volatile WeakReference<View> cachedStack = new WeakReference<>(null);

    private static long propAt;
    private static volatile boolean enabled = true;
    private static int logs, errors;
    private static long lastLog;
    /** ★ v365：竖屏污染探针计数（限流，最多 12 条）。 */
    private static int portraitLeak;

    private SplitTopAlignBridge() {
    }

    static void install(XposedModule module, ClassLoader cl) {
        try {
            Class<?> n = Class.forName(NSSL, false, cl);
            Class<?> ni = Class.forName("com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayoutInjector", false, cl);
            Class<?> ctl = Class.forName("com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayoutControllerInjectorImpl", false, cl);
            Class<?> q = Class.forName("com.android.systemui.shade.QuickSettingsControllerImpl", false, cl);
            Class<?> f = Class.forName("com.android.systemui.qs.MiuiQSFragment", false, cl);
            Class<?> c = Class.forName("com.android.systemui.qs.MiuiQSContainer", false, cl);

            propGet = Class.forName("android.os.SystemProperties").getMethod("get", String.class, String.class);
            lazyGet = Class.forName("dagger.Lazy", false, cl).getMethod("get");
            nsslInjector = fieldCls(n, "mNsslInjector");
            owner = fieldCls(ni, "nsslControllerInjector");
            qsLazy = fieldCls(ctl, "qsController");
            fragment = fieldCls(q, "mQs");
            container = fieldCls(f, "qsContainer");
            bgField = fieldCls(c, "qsBackground");
            split = fieldCls(q, "mSplitShadeEnabled");
            barState = fieldCls(q, "mBarState");
            fraction = fieldCls(q, "mShadeExpandedFraction");

            Method padding = q.getDeclaredMethod("calculateNotificationsTopPadding", float.class, boolean.class, int.class);
            padding.setAccessible(true);
            module.hook(padding).setId("hc_split_top_align")
                    .setPriority(XposedInterface.PRIORITY_HIGHEST)
                    .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT).intercept(chain -> {
                        Object original = chain.proceed();
                        try {
                            Object qsc = chain.getThisObject();
                            if (!runtime() || Looper.myLooper() != Looper.getMainLooper()) return original;
                            // ★★★ v365：竖屏污染探针（常驻，只在异常时打印）★★★
                            //
                            // 【为什么要这个探针】（主人 2026-11-27 23:51 反馈）
                            //   v364 修了 fraction 残留 + Display.getRotation 实时判定，
                            //   但问题仍「比较随机地复现」。
                            //   说明还有第二个变量在竖屏下把我们带进这个 hook。
                            //   不能靠猜，必须抓到【复现那一刻】的完整现场。
                            //
                            // 【触发条件】竖屏，但其余条件全部满足（本来会执行补偿）。
                            //   这才是真正的 bug 现场，正常竖屏不会打。
                            if (!CcHooks.diagnosticLandscapeNow()) {
                                try {
                                    if (split.getBoolean(qsc) && barState.getInt(qsc) == 0
                                            && fraction.getFloat(qsc) > 0.90f) {
                                        if (portraitLeak < 12) {
                                            portraitLeak++;
                                            View st = resolveStack(qsc);
                                            View tr = resolveTray(qsc);
                                            StringBuilder sb = new StringBuilder(220);
                                            sb.append("PORTRAIT-LEAK #").append(portraitLeak)
                                              .append(" splitShade=true frac=")
                                              .append(fraction.getFloat(qsc))
                                              .append(" barState=0 base=").append(original);
                                            if (st != null) {
                                                sb.append(" stackH=").append(st.getHeight())
                                                  .append(" stackY=").append(layoutY(st));
                                                View rt = st.getRootView();
                                                if (rt != null) {
                                                    sb.append(" root=").append(rt.getWidth())
                                                      .append("x").append(rt.getHeight());
                                                }
                                            }
                                            if (tr != null) {
                                                sb.append(" trayH=").append(tr.getHeight())
                                                  .append(" trayY=").append(layoutY(tr));
                                            }
                                            android.util.Log.w(TAG, sb.toString());
                                        }
                                    }
                                } catch (Throwable ignored) { }
                                return original;
                            }
                            if (!split.getBoolean(qsc) || barState.getInt(qsc) != 0) return original;
                            float frac = fraction.getFloat(qsc);
                            if (!(frac > 0.90f)) return original;
                            // 稳定的展开态报告 0.96 而非 1.0，所以按 0.96 做满
                            float scale = (frac - 0.90f) / 0.06f;
                            if (scale > 1f) scale = 1f;
                            View stack = resolveStack(qsc);
                            View tray = resolveTray(qsc);
                            if (stack == null || tray == null) return original;
                            if (stack.getHeight() <= 0 || tray.getHeight() <= 0) return original;
                            // ★★★ v364：几何兜底 —— 根视图必须真的「宽 > 高」才继续。
                            //
                            // 【为什么还要这一道】（主人 2026-11-27 23:38 复现报告）
                            //   横 → 竖后 QS 处于「固定状态机」，此时下滑拉出：
                            //   偶尔进入「完整状态」把通知叠到托盘下面，
                            //   而且会卡在过渡动画不完整的半透明状态。
                            //   ——这是典型的「横屏判定滞后」症状：
                            //     13 个 split 层同时误动作，alpha / padding / 裁剪全跑一遍，
                            //     又因为旋转后没有第二帧去撤销，就永久卡住。
                            //
                            //   Display.getRotation() 已经改成实时源（见 CcHooks），
                            //   但「布局本身有没有真的切成横屏」仍是另一个维度：
                            //   旋转动画进行中，rotation 可能已是 1/3，
                            //   而 View 树还是竖屏尺寸（中间态）。
                            //   用根视图实际宽高做最后一道闸，这个值不可能说谎。
                            View rootOfStack = stack.getRootView();
                            if (rootOfStack == null
                                    || rootOfStack.getWidth() <= rootOfStack.getHeight()) {
                                return original;
                            }
                            // ★ v364 诊断：把判定依据打出来（只打前 6 次）
                            if (logs < 6) {
                                int rot = -1;
                                try {
                                    android.view.Display d = stack.getDisplay();
                                    if (d != null) rot = d.getRotation();
                                } catch (Throwable ignored) { }
                                android.util.Log.i(TAG, "LANDCHK rot=" + rot
                                        + " orient=" + stack.getResources().getConfiguration().orientation
                                        + " root=" + rootOfStack.getWidth() + "x" + rootOfStack.getHeight()
                                        + " stackH=" + stack.getHeight() + " trayH=" + tray.getHeight());
                            }
                            int delta = layoutY(tray) - layoutY(stack);
                            if (delta <= 0 || delta >= stack.getHeight() / 2) return original;
                            int extra = extraOffset();
                            float base = original instanceof Float ? (Float) original : 0f;
                            float result = base + (delta + extra) * scale;
                            note("delta=" + delta + " extra=" + extra + " frac=" + frac
                                    + " scale=" + scale + " base=" + base + " result=" + result);
                            return result;
                        } catch (Throwable t) {
                            error(t);
                        }
                        return original;
                    });
            L.log(4, TAG, "installed v280; prop=" + PROP + " default=1; also " + PROP
                    + "_extra for pixel trim; split landscape only, official value untouched elsewhere");
        } catch (Throwable t) {
            android.util.Log.w(TAG, "install fail-closed", t);
        }
    }

    private static View resolveStack(Object qsc) throws Exception {
        View cached = cachedStack.get();
        if (cached != null && cached.isAttachedToWindow()) return cached;
        View c = resolveContainer(qsc);
        if (c == null) return null;
        View rootv = c.getRootView();
        // ★ v420：按名字解析 notification_stack_scroller；解析不到回退旧硬编码值
        int stackId = ResCompat.resolve(rootv, "id", "notification_stack_scroller", 0x7f0b0877);
        View stack = rootv.findViewById(stackId);
        if (stack == null && stackId != 0x7f0b0877) stack = rootv.findViewById(0x7f0b0877);
        if (stack == null) return null;
        cachedStack = new WeakReference<>(stack);
        return stack;
    }

    private static View resolveContainer(Object qsc) throws Exception {
        View cached = cachedContainer.get();
        if (cached != null && cached.isAttachedToWindow()) return cached;
        Object f = fragment.get(qsc);
        if (f == null) return null;
        Object c = container.get(f);
        if (!(c instanceof View)) return null;
        cachedContainer = new WeakReference<>((View) c);
        return (View) c;
    }

    private static View resolveTray(Object qsc) throws Exception {
        View c = resolveContainer(qsc);
        return c == null ? null : (View) bgField.get(c);
    }

    private static boolean runtime() throws Exception {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - propAt > 500) {
            Object v = propGet.invoke(null, PROP, "1");
            enabled = !"0".equals(String.valueOf(v).trim());
            propAt = now;
        }
        return enabled;
    }

    private static void note(String text) {
        if (logs >= 10) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastLog < 400) return;
        lastLog = now;
        logs++;
        android.util.Log.i(TAG, "align " + text);
    }

    private static int layoutY(View v) {
        int r = v.getTop();
        for (android.view.ViewParent p = v.getParent(); p instanceof View; p = p.getParent()) r += ((View) p).getTop();
        return r;
    }

    private static long extraAt;
    private static volatile int extra;

    private static int extraOffset() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - extraAt > 400) {
            try {
                Object v = Class.forName("android.os.SystemProperties")
                        .getMethod("get", String.class, String.class)
                        .invoke(null, "debug.hyperclassic.split_top_align_extra", "0");
                extra = Integer.parseInt(String.valueOf(v).trim());
            } catch (Throwable ignored) {
                extra = 0;
            }
            extraAt = now;
        }
        return extra;
    }

    private static Field fieldCls(Class<?> c, String n) throws Exception {
        Field f = c.getDeclaredField(n);
        f.setAccessible(true);
        return f;
    }

    private static void error(Throwable t) {
        if (errors++ < 4) android.util.Log.w(TAG, "align fallback to official value: " + t);
    }
}