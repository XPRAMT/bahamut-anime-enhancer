package dev.xpramt.bahamutenhancer;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

/**
 * Animad-styled compact vertical speed slider (flat #CC000000 backdrop, #00B4D8 cyan accent,
 * 20 evenly spaced stops from 10x at the top to 0.1x at the bottom).
 */
final class AnimadSpeedSliderView extends View {
    private static final int BACKDROP_COLOR = 0xCC000000;
    private static final int ACCENT_COLOR = 0xFF00B4D8;
    private static final int LABEL_COLOR = 0xFFFFFFFF;
    private static final int TRACK_COLOR = 0x4DFFFFFF;

    private static final float LEFT_PAD_DP = 16.0f;
    private static final float LABEL_GAP_DP = 20.0f;
    private static final float THUMB_DP = 10.0f;
    private static final float TICK_HALF_DP = 6.0f;
    private static final float TRACK_WIDTH_DP = 3.5f;
    private static final float TICK_WIDTH_DP = 1.75f;
    private static final float RIGHT_PAD_DP = 18.0f;
    private static final float VERTICAL_INSET_DP = 24.0f;

    interface OnSpeedPickedListener {
        void onSpeedPicked(float speed);
    }

    private final float density;
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private int currentIndex = SpeedSliderScale.DEFAULT_INDEX;
    private int previewIndex = -1;
    private int endInsetPx;
    private int topInsetPx;
    private int bottomInsetPx;
    private OnSpeedPickedListener listener;

    AnimadSpeedSliderView(Context context) {
        super(context);
        this.density = context.getResources().getDisplayMetrics().density;
        this.textPaint.setTextAlign(Paint.Align.RIGHT);
        this.trackPaint.setColor(TRACK_COLOR);
        this.trackPaint.setStrokeCap(Paint.Cap.ROUND);
        this.thumbPaint.setColor(ACCENT_COLOR);
        this.thumbPaint.setStyle(Paint.Style.FILL);
        setClickable(true);
        setFocusable(true);
        setCurrentSpeed(1.0f);
    }

    void setOnSpeedPickedListener(OnSpeedPickedListener listener) {
        this.listener = listener;
    }

    void setCurrentSpeed(float speed) {
        currentIndex = SpeedSliderScale.nearestIndex(speed);
        previewIndex = -1;
        updateAccessibilityDescription();
        invalidate();
    }

    void setSafeInsets(int topPx, int rightPx, int bottomPx) {
        int clampedTop = Math.max(0, topPx);
        int clampedRight = Math.max(0, rightPx);
        int clampedBottom = Math.max(0, bottomPx);
        if (clampedTop == topInsetPx && clampedRight == endInsetPx && clampedBottom == bottomInsetPx) {
            return;
        }
        topInsetPx = clampedTop;
        endInsetPx = clampedRight;
        bottomInsetPx = clampedBottom;
        requestLayout();
        invalidate();
    }

    private void updateAccessibilityDescription() {
        setContentDescription("倍速 " + SpeedSliderScale.label(SpeedSliderScale.STOPS[currentIndex]));
    }

    private float top() {
        return getPaddingTop() + topInsetPx + VERTICAL_INSET_DP * density;
    }

    private float bottom() {
        return getHeight() - getPaddingBottom() - bottomInsetPx - VERTICAL_INSET_DP * density;
    }

    private float trackX() {
        return getWidth() - endInsetPx - (RIGHT_PAD_DP + THUMB_DP) * density;
    }

    private float textSizeFor(int height) {
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        int effectiveHeight = height > 0 ? height : metrics.heightPixels;
        float usable = effectiveHeight - getPaddingTop() - getPaddingBottom()
                - topInsetPx - bottomInsetPx - 2.0f * VERTICAL_INSET_DP * density;
        if (usable <= 0.0f) {
            return 1.0f;
        }
        float spacing = usable / (float) (SpeedSliderScale.STOPS.length - 1);
        float maxTextPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15.0f, metrics);
        return Math.max(1.0f, Math.min(maxTextPx, spacing * 0.72f));
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int height = MeasureSpec.getSize(heightSpec);
        textPaint.setTextSize(textSizeFor(height));
        textPaint.setTypeface(Typeface.DEFAULT_BOLD);
        float widest = 0.0f;
        for (float stop : SpeedSliderScale.STOPS) {
            widest = Math.max(widest, textPaint.measureText(SpeedSliderScale.label(stop)));
        }
        int wantWidth = (int) Math.ceil(LEFT_PAD_DP * density + widest
                + (LABEL_GAP_DP + THUMB_DP + RIGHT_PAD_DP) * density + endInsetPx);
        setMeasuredDimension(resolveSize(wantWidth, widthSpec), resolveSize(height, heightSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        canvas.drawColor(BACKDROP_COLOR);
        float top = top();
        float bottom = bottom();
        if (bottom <= top) {
            return;
        }

        float size = textSizeFor(getHeight());
        textPaint.setTextSize(size);
        float x = trackX();
        trackPaint.setStrokeWidth(TRACK_WIDTH_DP * density);
        canvas.drawLine(x, top, x, bottom, trackPaint);

        int shown = previewIndex >= 0 ? previewIndex : currentIndex;
        float tickHalf = TICK_HALF_DP * density;
        float labelX = x - LABEL_GAP_DP * density;
        float textBaselineOffset = size * 0.35f;
        for (int i = 0; i < SpeedSliderScale.STOPS.length; i++) {
            float y = SpeedSliderScale.positionOf(i, top, bottom);
            trackPaint.setStrokeWidth(TICK_WIDTH_DP * density);
            canvas.drawLine(x - tickHalf, y, x + tickHalf, y, trackPaint);

            boolean selected = i == shown;
            textPaint.setColor(selected ? ACCENT_COLOR : LABEL_COLOR);
            textPaint.setTypeface(selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            canvas.drawText(
                    SpeedSliderScale.label(SpeedSliderScale.STOPS[i]),
                    labelX,
                    y + textBaselineOffset,
                    textPaint);
        }

        float thumbY = SpeedSliderScale.positionOf(shown, top, bottom);
        canvas.drawCircle(x, thumbY, THUMB_DP * density, thumbPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int index = SpeedSliderScale.indexAt(event.getY(), top(), bottom());
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                previewIndex = index;
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (index != previewIndex) {
                    previewIndex = index;
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_UP:
                previewIndex = -1;
                currentIndex = index;
                updateAccessibilityDescription();
                invalidate();
                final float picked = SpeedSliderScale.STOPS[index];
                final OnSpeedPickedListener callback = listener;
                if (callback != null) {
                    post(() -> callback.onSpeedPicked(picked));
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                previewIndex = -1;
                invalidate();
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }
}
