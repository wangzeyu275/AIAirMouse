package com.aimouse;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

/**
 * 虚拟触控板自定义View。
 *
 * 功能：
 *   - 绘制半透明矩形触控板区域 + 高亮发光边框
 *   - 单指滑动 → 移动鼠标指针（受 isPointerEnabled 控制）
 *   - 单指轻点 → 鼠标左键单击
 *   - 单指长按(>500ms) → 鼠标左键按住/拖拽
 *   - 双指上下滑动 → 垂直滚轮
 *   - 双指左右滑动 → 水平滚轮
 *   - 超过两指 → 忽略，避免误触
 *
 * 注意：不再使用 MotionEvent.getSize() 做防误触。部分设备对普通手指
 * 也会返回接近 1.0 的 size，旧逻辑会把正常触摸全部误判为手掌；
 * 触控板本身面积有限，仅保留"超过两指忽略"的约束。
 */
public class TouchpadView extends View {

    // 绘制相关
    private final Paint fillPaint;
    private final Paint borderPaint;
    private final Paint glowPaint;
    private final Paint crossPaint;
    private final RectF touchpadRect;
    private final RectF glowRect;
    private final float density;
    private final float glowPaddingPx;
    private final float centerLineInsetPx;

    // 触摸状态
    private boolean isPointerEnabled = true;  // 指针移动开关
    private TouchpadListener listener;

    // 单指状态
    private float lastX, lastY;
    private long touchDownTime;
    private boolean isLongPressTriggered;
    private boolean isDragging; // 是否正在拖拽（长按后移动）
    private boolean hasMoved;   // 本次触摸是否发生过滑动（滑动后不再触发点击）
    private boolean twoFingerGesture; // 本次触摸序列是否包含双指操作
    private final float moveSlopPx;   // 滑动判定阈值（12dp，参考 Bluke 的 TAP_SLOP_DP）
    private static final long LONG_PRESS_DURATION_MS = 500;

    // 双指状态
    private boolean isTwoFinger;
    private float lastTwoFingerY;
    private float lastTwoFingerX;
    private static final float SCROLL_SCALE_FACTOR = 0.15f; // 滚轮缩放因子

    // 长按检测Handler
    private final Handler longPressHandler;
    private final Runnable longPressRunnable;

    // 触控板绘制区域：铺满自身，仅保留内边距
    private static final float TOUCHPAD_INSET_DP = 6f;
    private static final float TOUCHPAD_CORNER_RADIUS_DP = 18f;
    private static final float GLOW_PADDING_DP = 6f;
    private static final float CENTER_LINE_INSET_DP = 20f;
    private static final float BORDER_STROKE_WIDTH_DP = 1.5f;
    private static final float GLOW_STROKE_WIDTH_DP = 4f;
    private static final float CROSS_STROKE_WIDTH_DP = 0.5f;

    public TouchpadView(Context context) {
        this(context, null);
    }

    public TouchpadView(Context context, AttributeSet attrs) {
        super(context, attrs);

        moveSlopPx = 12f * getResources().getDisplayMetrics().density;

        density = getResources().getDisplayMetrics().density;
        glowPaddingPx = GLOW_PADDING_DP * density;
        centerLineInsetPx = CENTER_LINE_INSET_DP * density;

        // 填充画笔
        fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        fillPaint.setStyle(Paint.Style.FILL);
        fillPaint.setColor(Color.parseColor("#334A90E2")); // 半透明蓝色

        // 边框画笔
        borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(BORDER_STROKE_WIDTH_DP * density);
        borderPaint.setColor(Color.parseColor("#884A90E2"));

        // 发光效果画笔
        glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        glowPaint.setStyle(Paint.Style.STROKE);
        glowPaint.setStrokeWidth(GLOW_STROKE_WIDTH_DP * density);
        glowPaint.setColor(Color.parseColor("#1A4A90E2"));

        // 中心十字线画笔：预先创建，避免 onDraw 每帧分配对象
        crossPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        crossPaint.setStyle(Paint.Style.STROKE);
        crossPaint.setStrokeWidth(CROSS_STROKE_WIDTH_DP * density);
        crossPaint.setColor(Color.parseColor("#224A90E2"));

        touchpadRect = new RectF();
        glowRect = new RectF();

        longPressHandler = new Handler(Looper.getMainLooper());
        longPressRunnable = new Runnable() {
            @Override
            public void run() {
                if (!isLongPressTriggered && !isTwoFinger) {
                    isLongPressTriggered = true;
                    isDragging = true;
                    if (listener != null) {
                        listener.onLeftButtonDown();
                    }
                    // 震动反馈
                    performHapticFeedback(HAPTIC_FEEDBACK_ENABLED);
                }
            }
        };
    }

    /**
     * 设置触控板事件监听器。
     */
    public void setTouchpadListener(TouchpadListener listener) {
        this.listener = listener;
    }

    /**
     * 设置指针移动是否启用。
     */
    public void setPointerEnabled(boolean enabled) {
        this.isPointerEnabled = enabled;
        invalidate();
    }

    /**
     * 获取指针移动是否启用。
     */
    public boolean isPointerEnabled() {
        return isPointerEnabled;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);

        int width = getWidth();
        int height = getHeight();

        // 触控板区域铺满 View，仅保留少量内边距，避免卡片内出现大片空白
        float inset = TOUCHPAD_INSET_DP * density;
        float padLeft = inset;
        float padTop = inset;
        float padWidth = width - inset * 2f;
        float padHeight = height - inset * 2f;
        if (padWidth <= 0f || padHeight <= 0f) {
            return;
        }

        touchpadRect.set(padLeft, padTop, padLeft + padWidth, padTop + padHeight);

        float cornerRadius = TOUCHPAD_CORNER_RADIUS_DP * density;

        // 发光效果（外扩）
        glowRect.set(padLeft - glowPaddingPx, padTop - glowPaddingPx,
                padLeft + padWidth + glowPaddingPx, padTop + padHeight + glowPaddingPx);

        // 绘制发光层
        canvas.drawRoundRect(glowRect, cornerRadius + glowPaddingPx, cornerRadius + glowPaddingPx, glowPaint);

        // 绘制填充
        canvas.drawRoundRect(touchpadRect, cornerRadius, cornerRadius, fillPaint);

        // 绘制边框
        canvas.drawRoundRect(touchpadRect, cornerRadius, cornerRadius, borderPaint);

        // 绘制中心十字线（辅助定位），复用预创建的 Paint
        float cx = touchpadRect.centerX();
        float cy = touchpadRect.centerY();

        canvas.drawLine(cx, padTop + centerLineInsetPx, cx, padTop + padHeight - centerLineInsetPx, crossPaint);
        canvas.drawLine(padLeft + centerLineInsetPx, cy, padLeft + padWidth - centerLineInsetPx, cy, crossPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int pointerCount = event.getPointerCount();

        // === 双指处理 ===
        if (pointerCount == 2) {
            return handleTwoFingerTouch(event);
        }

        // === 单指处理 ===
        if (pointerCount > 2) {
            // 超过两指，忽略
            resetTouchState();
            return true;
        }

        return handleSingleFingerTouch(event);
    }

    /**
     * 单指触摸处理。
     */
    private boolean handleSingleFingerTouch(MotionEvent event) {
        float x = event.getX();
        float y = event.getY();

        // 触控板绘制区域仅在 View 内缩进 6dp，直接以 View 边界接收触摸，
        // 避免手指落在内边距时 ACTION_DOWN 返回 false 导致整个手势丢失。

        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                lastX = x;
                lastY = y;
                touchDownTime = System.currentTimeMillis();
                isLongPressTriggered = false;
                isDragging = false;
                hasMoved = false;
                twoFingerGesture = false;

                // 启动长按检测
                longPressHandler.removeCallbacks(longPressRunnable);
                longPressHandler.postDelayed(longPressRunnable, LONG_PRESS_DURATION_MS);
                return true;

            case MotionEvent.ACTION_MOVE:
                if (isDragging) {
                    // 长按拖拽模式：移动指针
                    if (isPointerEnabled && listener != null) {
                        float dx = x - lastX;
                        float dy = y - lastY;
                        listener.onPointerMove(dx, dy);
                    }
                    lastX = x;
                    lastY = y;
                } else if (!isLongPressTriggered) {
                    // 正常滑动模式
                    float dx = x - lastX;
                    float dy = y - lastY;
                    if (isPointerEnabled && listener != null) {
                        listener.onPointerMove(dx, dy);
                    }
                    // 如果移动距离超过阈值，取消长按检测，并标记为滑动（不再触发点击）
                    if (Math.abs(dx) > moveSlopPx || Math.abs(dy) > moveSlopPx) {
                        hasMoved = true;
                        longPressHandler.removeCallbacks(longPressRunnable);
                    }
                    lastX = x;
                    lastY = y;
                }
                return true;

            case MotionEvent.ACTION_UP:
                longPressHandler.removeCallbacks(longPressRunnable);

                long duration = System.currentTimeMillis() - touchDownTime;

                if (isDragging) {
                    // 结束拖拽
                    if (listener != null) {
                        listener.onLeftButtonUp();
                    }
                    isDragging = false;
                } else if (!isLongPressTriggered && !hasMoved && !twoFingerGesture
                        && duration < LONG_PRESS_DURATION_MS) {
                    // 未移动的短按 → 单击
                    if (listener != null) {
                        listener.onLeftButtonClick();
                    }
                } else if (isLongPressTriggered && duration >= LONG_PRESS_DURATION_MS) {
                    // 长按未移动 → 释放
                    if (listener != null) {
                        listener.onLeftButtonUp();
                    }
                }

                twoFingerGesture = false;
                resetTouchState();
                return true;

            case MotionEvent.ACTION_CANCEL:
                longPressHandler.removeCallbacks(longPressRunnable);
                if (isDragging && listener != null) {
                    listener.onLeftButtonUp();
                }
                resetTouchState();
                return true;
        }

        return false;
    }

    /**
     * 双指触摸处理。
     * 双指上下滑动 → 垂直滚轮
     * 双指左右滑动 → 水平滚轮
     */
    private boolean handleTwoFingerTouch(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_POINTER_DOWN:
                if (event.getPointerCount() == 2) {
                    longPressHandler.removeCallbacks(longPressRunnable);
                    // 若单指已在拖拽，切换双指前先释放左键，避免按键一直卡住
                    if (isDragging && listener != null) {
                        listener.onLeftButtonUp();
                    }
                    isTwoFinger = true;
                    twoFingerGesture = true;
                    isLongPressTriggered = false;
                    isDragging = false;

                    // 使用两个手指的平均位置
                    float avgY = (event.getY(0) + event.getY(1)) / 2f;
                    float avgX = (event.getX(0) + event.getX(1)) / 2f;
                    lastTwoFingerY = avgY;
                    lastTwoFingerX = avgX;
                }
                return true;

            case MotionEvent.ACTION_MOVE:
                if (isTwoFinger && event.getPointerCount() == 2) {
                    float avgY = (event.getY(0) + event.getY(1)) / 2f;
                    float avgX = (event.getX(0) + event.getX(1)) / 2f;

                    float dy = lastTwoFingerY - avgY; // 注意：向上滑动为正（符合滚动直觉）
                    float dx = lastTwoFingerX - avgX;

                    if (listener != null) {
                        // 垂直滚动
                        if (Math.abs(dy) > 1f) {
                            int scrollAmount = Math.round(dy * SCROLL_SCALE_FACTOR);
                            if (scrollAmount != 0) {
                                listener.onVerticalScroll(scrollAmount);
                            }
                        }

                        // 水平滚动
                        if (Math.abs(dx) > 1f) {
                            int scrollAmount = Math.round(dx * SCROLL_SCALE_FACTOR);
                            if (scrollAmount != 0) {
                                listener.onHorizontalScroll(scrollAmount);
                            }
                        }
                    }

                    lastTwoFingerY = avgY;
                    lastTwoFingerX = avgX;
                }
                return true;

            case MotionEvent.ACTION_POINTER_UP:
                // 双指变单指：用剩余手指位置继续跟踪，避免下一次 MOVE 产生跳变
                int remainingIndex = event.getActionIndex() == 0 ? 1 : 0;
                lastX = event.getX(remainingIndex);
                lastY = event.getY(remainingIndex);
                longPressHandler.removeCallbacks(longPressRunnable);
                isTwoFinger = false;
                isDragging = false;
                isLongPressTriggered = false;
                hasMoved = true; // 本次触摸序列已发生双指手势，不再触发单击
                return true;

            case MotionEvent.ACTION_UP:
                isTwoFinger = false;
                resetTouchState();
                return true;

            case MotionEvent.ACTION_CANCEL:
                isTwoFinger = false;
                resetTouchState();
                return true;
        }

        return false;
    }

    @Override
    protected void onDetachedFromWindow() {
        // View 销毁时取消长按回调，避免回调持有已销毁的 View
        longPressHandler.removeCallbacks(longPressRunnable);
        if (isDragging && listener != null) {
            listener.onLeftButtonUp();
        }
        isDragging = false;
        isLongPressTriggered = false;
        super.onDetachedFromWindow();
    }

    /**
     * 重置触摸状态，防止状态残留导致异常。
     */
    private void resetTouchState() {
        longPressHandler.removeCallbacks(longPressRunnable);
        isLongPressTriggered = false;

        // 如果拖拽中意外重置，确保释放按键
        if (isDragging && listener != null) {
            listener.onLeftButtonUp();
        }
        isDragging = false;
        isTwoFinger = false;
        hasMoved = false;
        twoFingerGesture = false;
    }

    /**
     * 触控板事件监听器接口。
     */
    public interface TouchpadListener {
        /**
         * 指针移动。
         * @param dx X轴位移增量 (像素)
         * @param dy Y轴位移增量 (像素)
         */
        void onPointerMove(float dx, float dy);

        /**
         * 左键单击。
         */
        void onLeftButtonClick();

        /**
         * 左键按下（拖拽开始）。
         */
        void onLeftButtonDown();

        /**
         * 左键释放（拖拽结束）。
         */
        void onLeftButtonUp();

        /**
         * 垂直滚轮。
         * @param amount 滚动量，正数向上，负数向下
         */
        void onVerticalScroll(int amount);

        /**
         * 水平滚轮。
         * @param amount 滚动量
         */
        void onHorizontalScroll(int amount);
    }
}