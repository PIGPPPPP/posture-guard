package com.example.posture;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.PathInterpolator;
import android.widget.TextView;

/**
 * 屏幕顶部的悬浮提醒条。
 * v3：文案、宽度、上下位置、底色、深浅、圆角、字号全部可编辑；
 * 预览与真实窗口共用 buildOverlayView()，避免两处视觉漂移。
 * 未授予「显示在其他应用上层」权限时静默降级为仅通知。
 */
public final class OverlayReminder {

    private final Context ctx;
    private final Prefs prefs;
    private final WindowManager wm;
    private final int screenWidthPx;
    private final float motionScale;

    private View view;
    private TextView textView;
    private WindowManager.LayoutParams lp;
    private boolean hiding;
    /** 隐藏序号：把「淡出结束→延迟移除」与新的 show()/hide() 区分开，避免旧回调删掉新窗口。 */
    private int hideSeq;

    public OverlayReminder(Context ctx) {
        this.ctx = ctx;
        this.prefs = new Prefs(ctx);
        this.wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        this.screenWidthPx = ctx.getResources().getDisplayMetrics().widthPixels;
        this.motionScale = Settings.Global.getFloat(ctx.getContentResolver(),
                Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
    }

    public static boolean canDraw(Context ctx) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(ctx);
    }

    /** 共用绘制：设置页预览与真实悬浮窗都调用这一份，保证所见即所得。 */
    public static View buildOverlayView(Context ctx, Prefs prefs) {
        View v = LayoutInflater.from(ctx).inflate(R.layout.overlay_bar, null);
        int bg = prefs.getOverlayBgColor();
        GradientDrawable d = new GradientDrawable();
        d.setColor(bg);
        d.setAlpha(prefs.getOverlayBgAlpha());
        d.setCornerRadius(dp(ctx, prefs.getOverlayRadiusDp()));
        v.setBackground(d);
        float scale = scaleOf(prefs);
        int pad = (int) (ctx.getResources().getDimensionPixelSize(R.dimen.overlay_pad) * scale + 0.5f);
        v.setPadding(pad, pad, pad, pad);
        TextView tv = v.findViewById(R.id.overlay_text);
        if (tv != null) {
            tv.setText(prefs.getOverlayText());
            tv.setTextColor(textColorFor(bg));
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, prefs.getOverlayTextSizeSp() * scale);
        }
        return v;
    }

    /** 占屏缩放：100% = 1.0；MainActivity 的滑杆限制在 50%~400%。 */
    private static float scaleOf(Prefs prefs) {
        return Math.max(0.5f, Math.min(4f, prefs.getOverlayScalePct() / 100f));
    }

    /** 亮底配近黑墨字，其余配白字；避免用户选到米白后看不清。 */
    private static int textColorFor(int argb) {
        int lum = (Color.red(argb) * 299 + Color.green(argb) * 587
                + Color.blue(argb) * 114) / 1000;
        return lum > 170 ? 0xFF1A1A17 : 0xFFFFFFFF;
    }

    public void show(String text) {
        if (!canDraw(ctx)) return;   // 自动降级：由 NotifyHelper 的横幅兜底
        hiding = false;
        hideSeq++;
        if (view != null) {
            // 淡出途中又被触发：取消退出动画，恢复可见并套用最新样式。
            // 若当前已经淡到一半，从当前透明度平滑淡回来，避免瞬间跳回全亮造成「闪一下」。
            view.animate().cancel();
            view.setVisibility(View.VISIBLE);
            view.setTranslationY(0f);
            applyStyle(text);
            if (motionScale > 0.01f && view.getAlpha() < 1f) {
                view.animate().alpha(1f).setDuration(140)
                        .setInterpolator(new PathInterpolator(0.16f, 1f, 0.3f, 1f)).start();
            } else {
                view.setAlpha(1f);
            }
            return;
        }
        try {
            view = buildOverlayView(ctx, prefs);
            textView = view.findViewById(R.id.overlay_text);
            if (text != null && textView != null) textView.setText(text);
            lp = buildLayoutParams();
            // 先置为全透明再挂窗口：避免个别 ROM 在第一帧先把窗口以不透明画出来
            if (motionScale > 0.01f) {
                view.setAlpha(0f);
                view.setTranslationY(-dp(ctx, 8));
            }
            wm.addView(view, lp);
            fadeIn();
        } catch (Exception e) {
            removeNow(view);
        }
    }

    private WindowManager.LayoutParams buildLayoutParams() {
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        applySizeTo(p);
        return p;
    }

    private void applySizeTo(WindowManager.LayoutParams p) {
        int pct = prefs.getOverlayWidthPct();
        p.width = pct >= 100 ? WindowManager.LayoutParams.MATCH_PARENT
                : (int) (screenWidthPx * pct / 100f);
        p.y = dp(ctx, prefs.getOverlayYDp());
        // 故意不设 p.alpha / p.x / p.windowAnimations：
        // Android 12+ 对 FLAG_NOT_TOUCHABLE 的非可信窗口按 lp.alpha 判定触摸穿透（上限 0.8）；
        // windowAnimations 只接受系统资源，自定义动画只能画在根 View 上。
    }

    /** 重新套用样式并让宽度/位置即时生效；不重置判定、不撤提醒。 */
    private void applyStyle(String text) {
        if (view == null || lp == null) return;
        int bg = prefs.getOverlayBgColor();
        GradientDrawable d = new GradientDrawable();
        d.setColor(bg);
        d.setAlpha(prefs.getOverlayBgAlpha());
        d.setCornerRadius(dp(ctx, prefs.getOverlayRadiusDp()));
        view.setBackground(d);
        float scale = scaleOf(prefs);
        int pad = (int) (ctx.getResources().getDimensionPixelSize(R.dimen.overlay_pad) * scale + 0.5f);
        view.setPadding(pad, pad, pad, pad);
        if (textView != null) {
            textView.setText(text != null ? text : prefs.getOverlayText());
            textView.setTextColor(textColorFor(bg));
            textView.setTextSize(TypedValue.COMPLEX_UNIT_SP, prefs.getOverlayTextSizeSp() * scale);
        }
        applySizeTo(lp);
        try {
            wm.updateViewLayout(view, lp);   // 主线程；服务本就在主线程
        } catch (Exception ignored) {
        }
    }

    /** 外观参数变化时由已绑定的服务调用，仅刷新样式。 */
    public void refresh() {
        if (view != null && !hiding) applyStyle(null);
    }

    public void hide() {
        if (view == null || hiding) return;   // 幂等，避免重复淡出
        hiding = true;
        final int seq = ++hideSeq;
        final View v = view;
        if (motionScale <= 0.01f) {
            finishHide(v, seq);
            return;
        }
        v.animate().cancel();
        v.animate().alpha(0f).translationY(-dp(ctx, 6))
                .setDuration(180)
                .setInterpolator(new PathInterpolator(0.16f, 1f, 0.3f, 1f))
                .withEndAction(() -> {
                    if (hiding && seq == hideSeq && v == view) finishHide(v, seq);
                })
                .start();
    }

    /**
     * 隐藏收尾：先真正置为 INVISIBLE 并等几帧让合成器提交「全透明」画面，再 removeView。
     * 部分 ROM（如 vivo OriginOS）在 alpha 动画结束的同一帧调用 removeView 时会闪回旧帧；
     * 多等 48ms 肉眼无感，但能让所有安卓机都用同一套稳妥的移除时序。
     */
    private void finishHide(final View v, final int seq) {
        v.setAlpha(0f);
        v.setVisibility(View.INVISIBLE);
        v.postDelayed(() -> {
            if (hiding && seq == hideSeq && v == view) removeNow(v);
        }, 48L);
    }

    /** onDestroy 兜底：先 cancel 再同步 removeView，不依赖异步回调。 */
    public void destroy() {
        if (view == null) return;
        hideSeq++;
        view.animate().cancel();
        hiding = true;
        removeNow(view);
    }

    private void fadeIn() {
        if (view == null) return;
        if (motionScale <= 0.01f) {
            view.setAlpha(1f);
            view.setTranslationY(0f);
            return;
        }
        view.setAlpha(0f);
        view.setTranslationY(-dp(ctx, 8));
        view.animate().alpha(1f).translationY(0f)
                .setDuration(260)
                .setInterpolator(new PathInterpolator(0.16f, 1f, 0.3f, 1f))
                .start();
    }

    private void removeNow(View v) {
        if (v == null) return;
        try {
            wm.removeView(v);
        } catch (Exception ignored) {
        }
        if (v == view) {
            view = null;
            textView = null;
            lp = null;
        }
    }

    private static int dp(Context ctx, int v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }
}
