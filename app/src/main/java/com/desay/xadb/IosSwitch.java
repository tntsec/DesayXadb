package com.desay.xadb;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/**
 * iOS 风格的开关：52×32dp，圆角轨道 + 白色圆形滑块，点按带 140ms 位移与配色渐变。
 *
 * <p>没有引入 AndroidX，所以不用 SwitchCompat —— 直接自绘，尺寸、配色、动效都能对齐 iOS。
 */
public class IosSwitch extends View {

    /** iOS 系统绿。 */
    private static final int TRACK_ON = 0xFF34C759;
    /** 关闭态轨道（iOS 的 fill 灰）。 */
    private static final int TRACK_OFF = 0xFFE9E9EA;
    private static final int THUMB = 0xFFFFFFFF;

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF trackRect = new RectF();

    private boolean checked;
    private float progress;
    private ValueAnimator anim;

    public interface OnCheckedChangeListener {
        void onCheckedChanged(IosSwitch v, boolean isChecked);
    }

    private OnCheckedChangeListener listener;

    public IosSwitch(Context c) {
        super(c);
        init();
    }

    public IosSwitch(Context c, AttributeSet a) {
        super(c, a);
        init();
    }

    public IosSwitch(Context c, AttributeSet a, int defStyle) {
        super(c, a, defStyle);
        init();
    }

    private void init() {
        setClickable(true);
        // 滑块要一点投影，需要软件层
        setLayerType(LAYER_TYPE_SOFTWARE, null);
        thumbPaint.setShadowLayer(dp(1.6f), 0, dp(1f), 0x38000000);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = (int) dp(52);
        int h = (int) dp(32);
        setMeasuredDimension(resolveSize(w, widthSpec), resolveSize(h, heightSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float h = getHeight();
        float radius = h / 2f;

        trackPaint.setColor(blend(TRACK_OFF, TRACK_ON, progress));
        trackRect.set(0, 0, w, h);
        canvas.drawRoundRect(trackRect, radius, radius, trackPaint);

        float d = h - dp(4);
        float left = dp(2) + progress * (w - d - dp(4));
        thumbPaint.setColor(THUMB);
        canvas.drawCircle(left + d / 2f, h / 2f, d / 2f, thumbPaint);
    }

    /** ARGB 线性插值。 */
    private static int blend(int from, int to, float t) {
        float f = Math.max(0f, Math.min(1f, t));
        int a = (int) (Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * f);
        int r = (int) (Color.red(from) + (Color.red(to) - Color.red(from)) * f);
        int g = (int) (Color.green(from) + (Color.green(to) - Color.green(from)) * f);
        int b = (int) (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * f);
        return Color.argb(a, r, g, b);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (!isEnabled()) {
            return false;
        }
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                return true;
            case MotionEvent.ACTION_UP:
                toggle();
                performClick();
                return true;
            default:
                return super.onTouchEvent(e);
        }
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    public boolean isChecked() {
        return checked;
    }

    public void toggle() {
        setChecked(!checked, true);
    }

    public void setChecked(boolean value) {
        setChecked(value, false);
    }

    private void setChecked(boolean value, boolean animate) {
        if (checked == value) {
            return;
        }
        checked = value;
        float target = value ? 1f : 0f;

        if (anim != null) {
            anim.cancel();
            anim = null;
        }
        if (!animate) {
            progress = target;
            invalidate();
        } else {
            anim = ValueAnimator.ofFloat(progress, target);
            anim.setDuration(140);
            anim.setInterpolator(new DecelerateInterpolator());
            anim.addUpdateListener(a -> {
                progress = (float) a.getAnimatedValue();
                invalidate();
            });
            anim.start();
        }
        if (listener != null) {
            listener.onCheckedChanged(this, checked);
        }
    }

    public void setOnCheckedChangeListener(OnCheckedChangeListener l) {
        listener = l;
    }
}
