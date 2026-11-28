package com.ai.agy;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.AttributeSet;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 启动 / 加载 / 错误三态的外壳界面。
 *
 * 为什么手写而不是用 layout xml：
 *   这套东西的尺寸、颜色、节奏全部来自昂惕屈官网的设计 token，
 *   写在同一处才好对照（--palette-grey-1200 / --palette-blue-600 等）。
 *
 * 对齐的官网规格（见 MEMORY §6）：
 *   背景   #121317        --palette-grey-1200
 *   主色   #3279f9        --palette-blue-600
 *   淡入   .14s ease-out  @keyframes agy-fade-in
 *   缓动   cubic-bezier(.2, 0, 0, 1)
 *   spinner  1.75px 描边、右侧透明、.75s linear infinite、12px
 */
public final class SplashView extends FrameLayout {

    /** 官网 --palette-grey-1200。 */
    static final int BG = Color.parseColor("#121317");
    /** 官网 --palette-blue-600。 */
    static final int ACCENT = Color.parseColor("#3279f9");
    /** --palette-grey-400，次要文字。 */
    static final int MUTED = Color.parseColor("#b7bfd9");
    /** --palette-grey-200，错误正文。 */
    static final int BODY = Color.parseColor("#cdd4dc");

    private final ImageView logo;
    private final Spinner spinner;
    private final TextView title;
    private final TextView detail;
    private final TextView retry;

    public SplashView(Context ctx) {
        super(ctx);
        setBackgroundColor(BG);

        LinearLayout column = new LinearLayout(ctx);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER_HORIZONTAL);

        logo = new ImageView(ctx);
        logo.setImageResource(R.mipmap.ic_launcher);
        int size = dp(96);
        column.addView(logo, new LinearLayout.LayoutParams(size, size));

        spinner = new Spinner(ctx);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(dp(20), dp(20));
        sp.topMargin = dp(36);
        column.addView(spinner, sp);

        title = new TextView(ctx);
        title.setTextColor(Color.WHITE);
        title.setTextSize(15f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setGravity(Gravity.CENTER);
        title.setText("Antigravity");
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tp.topMargin = dp(20);
        column.addView(title, tp);

        detail = new TextView(ctx);
        detail.setTextColor(MUTED);
        detail.setTextSize(12.5f);
        detail.setGravity(Gravity.CENTER);
        detail.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams dp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dp2.topMargin = dp(10);
        dp2.leftMargin = dp(32);
        dp2.rightMargin = dp(32);
        column.addView(detail, dp2);

        retry = new TextView(ctx);
        retry.setTextColor(ACCENT);
        retry.setTextSize(13f);
        retry.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        retry.setGravity(Gravity.CENTER);
        retry.setText("重试");
        retry.setVisibility(View.GONE);
        retry.setPadding(dp(24), dp(12), dp(24), dp(12));
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rp.topMargin = dp(24);
        column.addView(retry, rp);

        addView(column, new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));

        // 官网淡入 0.14s ease-out，但首帧黑屏到出现之间加一点位移更自然
        column.setAlpha(0f);
        column.setTranslationY(dp(8));
        column.animate().alpha(1f).translationY(0f)
                .setDuration(220)
                .setInterpolator(new DecelerateInterpolator(1.6f))
                .start();
    }

    /** 显示进度文案。null 会退回 "Antigravity"。 */
    public void setStatus(String text) {
        post(() -> {
            if (text == null || text.trim().isEmpty()) {
                title.setText("Antigravity");
                detail.setText("");
            } else {
                title.setText("Antigravity");
                detail.setText(text);
            }
        });
    }

    /** 出错：停 spinner、显示可读信息 + 重试按钮。 */
    public void showError(String summary, String hint, Runnable onRetry) {
        post(() -> {
            spinner.stop();
            spinner.setVisibility(View.GONE);
            title.setText("启动失败");
            title.setTextColor(Color.WHITE);
            detail.setTextColor(BODY);
            detail.setText(summary + (hint != null && !hint.isEmpty() ? "\n\n" + hint : ""));
            if (onRetry != null) {
                retry.setVisibility(View.VISIBLE);
                retry.setOnClickListener(v -> onRetry.run());
            }
        });
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /**
     * 官网那个 spinner 的 Android 等价物。
     *
     * 官网原样：
     *   border: 1.75px solid; border-right-color: transparent;
     *   border-radius: 50%; width: 12px; height: 12px;
     *   animation: .75s linear infinite prompt-deep-link-spin
     *
     * 这里用 Canvas 画圆环（右侧留 90° 缺口）+ 线性无限旋转。
     */
    static final class Spinner extends View {

        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF box = new RectF();
        private ValueAnimator anim;
        private float angle;

        Spinner(Context ctx) {
            super(ctx);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeCap(Paint.Cap.ROUND);
            ring.setColor(ACCENT);
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            start();
        }

        @Override
        protected void onDetachedFromWindow() {
            stop();
            super.onDetachedFromWindow();
        }

        void start() {
            if (anim != null && anim.isRunning()) return;
            anim = ValueAnimator.ofFloat(0f, 360f);
            anim.setDuration(750);                      // 官网 .75s
            anim.setRepeatCount(ValueAnimator.INFINITE);
            anim.setInterpolator(null);                 // linear
            anim.addUpdateListener(a -> {
                angle = (float) a.getAnimatedValue();
                invalidate();
            });
            anim.start();
        }

        void stop() {
            if (anim != null) {
                anim.cancel();
                anim = null;
            }
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            float stroke = Math.max(2f, w * 0.088f);   // 20dp 里约 1.75px 的比例
            ring.setStrokeWidth(stroke);
            float inset = stroke / 2f + 1f;
            box.set(inset, inset, w - inset, h - inset);
            // 右侧留 90 度透明缺口，等价 border-right-color: transparent
            c.drawArc(box, angle, 270f, false, ring);
        }
    }
}
