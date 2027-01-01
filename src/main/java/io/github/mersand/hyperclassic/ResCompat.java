package io.github.mersand.hyperclassic;

import android.content.Context;
import android.content.res.Resources;
import android.view.View;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ResCompat —— 按「资源名称」动态解析 SystemUI 资源 ID 的兼容层。
 *
 * ===== 为什么需要它 =====
 *
 * v2.2.0 及更早版本里，SystemUI 的 View id / drawable id 全部是**写死的整数**
 * （例如 brightness_slider = 2131430146、qs_frame = 0x7f0b0999）。
 * 这些数值是在 Redmi K80 Pro 的 MiuiSystemUI.apk 上标定的。
 *
 * 换机型 / 换 SystemUI 构建 → 资源表编号整体偏移，同一个数字会指向完全不同的控件：
 *
 *   K80 Pro：0x7f0b0b02 = id/brightness_slider
 *   K20 Pro：0x7f0b0b02 = id/snap               ← 亮度条 hook 找不到目标，玻璃挂不上
 *   K80 Pro：0x7f0b0999 = id/qs_frame
 *   K20 Pro：0x7f0b0999 = id/quadInOut          ← split layout 拿错 View，横屏元素错位
 *
 * ===== 做法 =====
 *
 * 以「名字」为准：用 Resources.getIdentifier(name, "id"/"drawable"/..., pkg) 解析，
 * 解析成功就用解析值；解析不到（老版本没有这个资源名）就**回退到原硬编码值**。
 *
 * 这样 K80 Pro 上行为与 v2.2.0 完全一致（名称解析到的就是原值），
 * 其它机型也能拿到正确的 View。
 *
 * getIdentifier 有字符串拼接 + 资源表查找的开销，所以结果按 (type+"|"+name) 缓存，
 * 命中就是一次 ConcurrentHashMap.get，热路径可用。
 *
 * 开关：debug.hyperclassic.res_compat  （默认 1）
 *       置 0 → 全部退回旧硬编码值（保底回滚手段）
 */
final class ResCompat {

    private static final String PKG = "com.android.systemui";
    private static final String PROP = "debug.hyperclassic.res_compat";

    private static final ConcurrentHashMap<String, Integer> CACHE =
            new ConcurrentHashMap<String, Integer>();

    /** 解析结果缓存：0 表示「这个资源名不存在」，用 -1 做「未探测」。 */
    private static final int NOT_RESOLVED = -1;

    private static volatile long lastPropAt;
    private static volatile boolean enabled = true;

    private ResCompat() {
    }

    /** 运行开关（默认开，省得每次 getProp）。 */
    private static boolean enabled() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastPropAt > 1000L) {
            lastPropAt = now;
            String s;
            try {
                Class<?> sp = Class.forName("android.os.SystemProperties");
                s = String.valueOf(sp.getMethod("get", String.class, String.class)
                        .invoke(null, PROP, "1")).trim();
            } catch (Throwable t) {
                s = "1";
            }
            enabled = !"0".equals(s);
        }
        return enabled;
    }

    /** 清空缓存（SystemUI 重建资源的调试场景用）。 */
    static void reset() {
        CACHE.clear();
        lastPropAt = 0L;
    }

    /**
     * 按名称解析资源 ID。
     *
     * @param res      SystemUI 的 Resources（可为 null）
     * @param type     "id" / "drawable" / "dimen" / "color" ...
     * @param name     资源名（不含 type 前缀）
     * @param fallback 解析失败时返回的旧硬编码值
     */
    static int resolve(Resources res, String type, String name, int fallback) {
        if (res == null || !enabled()) {
            return fallback;
        }
        final String key = type + "|" + name;
        Integer hit = CACHE.get(key);
        if (hit != null) {
            return hit == NOT_RESOLVED ? fallback : hit;
        }
        int v = 0;
        try {
            v = res.getIdentifier(name, type, PKG);
        } catch (Throwable ignored) {
        }
        CACHE.put(key, v == 0 ? NOT_RESOLVED : v);
        if (v == 0) {
            return fallback;
        }
        return v;
    }

    /** View 版本：用 View 自己的 Resources（SystemUI 进程里就是它的包资源）。 */
    static int resolve(View v, String type, String name, int fallback) {
        if (v == null) {
            return fallback;
        }
        Resources r;
        try {
            r = v.getResources();
        } catch (Throwable t) {
            return fallback;
        }
        return resolve(r, type, name, fallback);
    }

    /** Context 版本。 */
    static int resolve(Context ctx, String type, String name, int fallback) {
        if (ctx == null) {
            return fallback;
        }
        Resources r;
        try {
            r = ctx.getResources();
        } catch (Throwable t) {
            return fallback;
        }
        return resolve(r, type, name, fallback);
    }

    /**
     * 从「系统 Context」拿 Resources 再解析 —— 给没有 View 参照的静态安装期用。
     * 取不到时回退。
     */
    static int resolveSystem(String type, String name, int fallback) {
        if (!enabled()) {
            return fallback;
        }
        try {
            Class<?> atC = Class.forName("android.app.ActivityThread");
            Object at = atC.getMethod("currentActivityThread").invoke(null);
            if (at == null) {
                return fallback;
            }
            Object ctx = atC.getMethod("getSystemContext").invoke(at);
            if (ctx == null) {
                return fallback;
            }
            Object res = ctx.getClass().getMethod("getResources").invoke(ctx);
            if (!(res instanceof Resources)) {
                return fallback;
            }
            return resolve((Resources) res, type, name, fallback);
        } catch (Throwable t) {
            return fallback;
        }
    }

    // ------------------------------------------------------------------
    // 常用资源名的便捷入口（名字集中处，方便统一维护）
    // ------------------------------------------------------------------

    /** R.id.brightness_slider */
    static final int FALLBACK_BRIGHTNESS_SLIDER = 2131430146;   // 0x7f0b0b02
    /** R.id.qs_content */
    static final int FALLBACK_QS_CONTENT = 2131429767;          // 0x7f0b0987
    /** R.id.qs_footer */
    static final int FALLBACK_QS_FOOTER = 2131429780;           // 0x7f0b0994

    /**
     * ★ v424：透明圆角 shape 的 drawable。
     *
     * 标定名 = notification_heads_up_transparent_bg（全圆角透明 shape）。
     * 写死值 2131236940 (0x7f08184c) 在 K20 Pro 上指向
     * notification_media_fullaod_item_bg —— 那是带 solid 色的实心圆角 shape，
     * 媒体通知卡片一旦用它打底就被涂成纯色（主人实测到的"纯色卡片"）。
     */
    static final int FALLBACK_TRANSPARENT_ROUND_BG = 2131236940; // 0x7f08184c

    static int transparentRoundBg(Resources r) {
        return resolve(r, "drawable", "notification_heads_up_transparent_bg",
                FALLBACK_TRANSPARENT_ROUND_BG);
    }

    static int transparentRoundBg(View v) {
        return resolve(v, "drawable", "notification_heads_up_transparent_bg",
                FALLBACK_TRANSPARENT_ROUND_BG);
    }

    static int transparentRoundBg(Context ctx) {
        return resolve(ctx, "drawable", "notification_heads_up_transparent_bg",
                FALLBACK_TRANSPARENT_ROUND_BG);
    }

    /**
     * ★ v424：toast 的官方背景 drawable（自带 padding + 16dp 圆角）。
     *
     * 写死值 2131238093 (0x7f081ccd) 在 K20 Pro 上**不存在**该资源名，
     * 本机 toast_frame_new = 0x7f081cc3。按名解析失败才回退旧值。
     */
    static final int FALLBACK_TOAST_FRAME = 2131238093; // 0x7f081ccd

    static int toastFrameNew(Resources r) {
        return resolve(r, "drawable", "toast_frame_new", FALLBACK_TOAST_FRAME);
    }

    static int toastFrameNew(View v) {
        return resolve(v, "drawable", "toast_frame_new", FALLBACK_TOAST_FRAME);
    }

    static int toastFrameNew(Context ctx) {
        return resolve(ctx, "drawable", "toast_frame_new", FALLBACK_TOAST_FRAME);
    }

    static int brightnessSlider(View v) {
        return resolve(v, "id", "brightness_slider", FALLBACK_BRIGHTNESS_SLIDER);
    }

    static int brightnessSlider(Resources r) {
        return resolve(r, "id", "brightness_slider", FALLBACK_BRIGHTNESS_SLIDER);
    }

    static int qsContent(View v) {
        return resolve(v, "id", "qs_content", FALLBACK_QS_CONTENT);
    }

    static int qsFooter(View v) {
        return resolve(v, "id", "qs_footer", FALLBACK_QS_FOOTER);
    }
}
