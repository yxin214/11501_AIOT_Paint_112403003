package com.aiot.paint.server;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.text.TextPaint;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewParent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * 共用畫布 View：固定 3:4（直向）比例、白色背景，依 {@link CanvasModel} 繪製所有筆跡。
 * <ul>
 *   <li>每一筆用 Path 繪製（二次曲線平滑），圓頭、抗鋸齒、粗細約 6dp。</li>
 *   <li>畫筆模式：手指畫出新筆跡（正規化成 0～1 座標），透過 {@link DrawListener} 交給 Activity 送出。</li>
 *   <li>橡皮擦模式：點擊或劃過「自己的」筆跡，以點到線段距離（容許約 24dp）判定命中，請求刪除整筆。</li>
 *   <li>drawingEnabled = false 時只顯示不接受觸控（Server 端只能觀看）。</li>
 * </ul>
 * 所有方法都在 UI 執行緒呼叫。
 */
public class PaintCanvasView extends View implements CanvasModel.Observer {

    /** 繪畫模式 */
    public enum Mode { PEN, ERASER }

    /** 本機繪畫事件（Activity 負責把它們轉成協定送出） */
    public interface DrawListener {
        /** 取得下一筆的 ID（名稱-遞增序號） */
        String nextStrokeId();

        /** ACTION_DOWN：新筆跡開始 */
        void onStrokeStarted(String id, float x, float y);

        /** ACTION_MOVE：新增一個點（Activity 會累積後每 30ms 批次送出） */
        void onStrokePoint(String id, float x, float y);

        /** ACTION_UP：筆跡結束 */
        void onStrokeFinished(String id);

        /** 畫到一半時這一筆被 Server 移除（例如剛好被清除），本機停止這一筆 */
        void onStrokeAborted(String id);

        /** 橡皮擦命中自己的筆跡，請 Server 刪除 */
        void onEraseStroke(String id);
    }

    private static final float ASPECT_W = 3f;
    private static final float ASPECT_H = 4f;
    /** 刪除請求送出、等待 Server 確認時的透明度 */
    private static final int PENDING_ALPHA = 70;

    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Paint cursorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint hintPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final float eraseTolerancePx;
    private final float minStepPx;

    private CanvasModel model;
    private DrawListener listener;
    private boolean drawingEnabled = false;
    private Mode mode = Mode.PEN;
    private String myUserId = "";
    private int myColor = Color.BLACK;
    private String emptyHint;

    // ---- 觸控狀態 ----
    private String activeId;
    private int activePointerId = MotionEvent.INVALID_POINTER_ID;
    private float lastX, lastY;
    private boolean showCursor;
    private float cursorX, cursorY;
    /** 已送出刪除請求、尚未收到 Server 廣播的筆跡（畫成半透明） */
    private final Set<String> pendingErase = new HashSet<>();

    public PaintCanvasView(Context context) {
        this(context, null);
    }

    public PaintCanvasView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        float strokeWidth = getResources().getDimension(R.dimen.stroke_width);
        eraseTolerancePx = getResources().getDimension(R.dimen.eraser_tolerance);
        minStepPx = getResources().getDimension(R.dimen.stroke_min_step);

        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        strokePaint.setStrokeJoin(Paint.Join.ROUND);
        strokePaint.setStrokeWidth(strokeWidth);

        cursorPaint.setStyle(Paint.Style.STROKE);
        cursorPaint.setStrokeWidth(getResources().getDimension(R.dimen.eraser_cursor_stroke));
        cursorPaint.setColor(ContextCompat.getColor(context, R.color.eraser_cursor));

        hintPaint.setColor(ContextCompat.getColor(context, R.color.canvas_hint));
        hintPaint.setTextSize(getResources().getDimension(R.dimen.canvas_hint_text));
        hintPaint.setTextAlign(Paint.Align.CENTER);

        setBackgroundColor(ContextCompat.getColor(context, R.color.canvas_paper));
    }

    // ================== 設定 ==================

    /** 指定資料模型（會自動註冊 / 取消 Observer） */
    public void setModel(CanvasModel m) {
        if (model == m) return;
        if (model != null) model.removeObserver(this);
        model = m;
        if (model != null && isAttachedToWindow()) model.addObserver(this);
        invalidate();
    }

    public void setDrawListener(DrawListener l) {
        listener = l;
    }

    /** 是否允許用手指繪畫（Server 為 false） */
    public void setDrawingEnabled(boolean enabled) {
        drawingEnabled = enabled;
        if (!enabled) cancelActiveStroke();
    }

    /** 自己的 userId 與顏色（決定新筆跡的顏色、橡皮擦能刪哪些筆） */
    public void setOwner(String userId, int color) {
        myUserId = userId == null ? "" : userId;
        myColor = color;
    }

    public void setMode(Mode m) {
        if (mode == m) return;
        cancelActiveStroke();
        mode = m;
        showCursor = false;
        invalidate();
    }

    public Mode getMode() {
        return mode;
    }

    /** 畫布沒有任何筆跡時顯示的提示文字 */
    public void setEmptyHint(String hint) {
        emptyHint = hint;
        invalidate();
    }

    /** 目前是否正在畫（用來避免在畫到一半時執行其他操作） */
    public boolean isDrawing() {
        return activeId != null;
    }

    // ================== 生命週期 / Observer ==================

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (model != null) model.addObserver(this);
    }

    @Override
    protected void onDetachedFromWindow() {
        if (model != null) model.removeObserver(this);
        super.onDetachedFromWindow();
    }

    /** 模型改變：清掉已不存在的待刪除標記；正在畫的那一筆若被移除就中止；重畫 */
    @Override
    public void onCanvasChanged() {
        if (model == null) return;
        if (!pendingErase.isEmpty()) {
            for (Iterator<String> it = pendingErase.iterator(); it.hasNext(); ) {
                if (!model.contains(it.next())) it.remove();
            }
        }
        if (activeId != null && !model.contains(activeId)) {
            String aborted = activeId;
            activeId = null;
            activePointerId = MotionEvent.INVALID_POINTER_ID;
            if (listener != null) listener.onStrokeAborted(aborted);
        }
        invalidate();
    }

    // ================== 量測：固定 3:4 ==================

    /** 在可用空間內取最大的 3:4 矩形 */
    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int wMode = MeasureSpec.getMode(widthMeasureSpec);
        int hMode = MeasureSpec.getMode(heightMeasureSpec);
        int wSize = MeasureSpec.getSize(widthMeasureSpec);
        int hSize = MeasureSpec.getSize(heightMeasureSpec);
        if (wMode == MeasureSpec.UNSPECIFIED && hMode == MeasureSpec.UNSPECIFIED) {
            wSize = getSuggestedMinimumWidth() > 0 ? getSuggestedMinimumWidth() : 300;
        }
        float w;
        float h;
        if (wMode == MeasureSpec.UNSPECIFIED) {
            h = hSize;
            w = h * ASPECT_W / ASPECT_H;
        } else {
            w = wSize;
            h = w * ASPECT_H / ASPECT_W;
            if (hMode != MeasureSpec.UNSPECIFIED && h > hSize) {
                h = hSize;
                w = h * ASPECT_W / ASPECT_H;
            }
        }
        setMeasuredDimension(Math.round(w), Math.round(h));
    }

    // ================== 繪製 ==================

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w == 0 || h == 0) return;
        if (model == null || model.size() == 0) {
            if (emptyHint != null && !emptyHint.isEmpty()) {
                float y = h / 2f - (hintPaint.descent() + hintPaint.ascent()) / 2f;
                canvas.drawText(emptyHint, w / 2f, y, hintPaint);
            }
        } else {
            for (Stroke s : model.strokes()) drawStroke(canvas, s, w, h);
        }
        if (showCursor && mode == Mode.ERASER) {
            canvas.drawCircle(cursorX, cursorY, eraseTolerancePx, cursorPaint);
        }
    }

    /** 畫一筆：單點畫圓點，多點畫平滑 Path 再補上最後半段 */
    private void drawStroke(Canvas canvas, Stroke s, int w, int h) {
        int n = s.pointCount();
        if (n == 0) return;
        strokePaint.setColor(s.color);
        if (pendingErase.contains(s.id)) strokePaint.setAlpha(PENDING_ALPHA);
        if (n == 1) {
            canvas.drawPoint(s.x(0) * w, s.y(0) * h, strokePaint);
            return;
        }
        bakePath(s, w, h);
        canvas.drawPath(s.path, strokePaint);
        // Path 只畫到倒數兩點的中點，最後半段用直線補齊
        float mx = (s.x(n - 2) + s.x(n - 1)) / 2f * w;
        float my = (s.y(n - 2) + s.y(n - 1)) / 2f * h;
        canvas.drawLine(mx, my, s.x(n - 1) * w, s.y(n - 1) * h, strokePaint);
    }

    /** 把新加入的點接到 Path 上（以中點做 quadTo 平滑）；畫布尺寸改變時整條重建 */
    private static void bakePath(Stroke s, int w, int h) {
        if (s.bakedWidth != w || s.bakedHeight != h) {
            s.path.reset();
            s.bakedCount = 0;
            s.bakedWidth = w;
            s.bakedHeight = h;
        }
        int n = s.pointCount();
        if (s.bakedCount == 0 && n > 0) {
            s.path.moveTo(s.x(0) * w, s.y(0) * h);
            s.bakedCount = 1;
        }
        for (int i = s.bakedCount; i < n; i++) {
            float px = s.x(i - 1) * w;
            float py = s.y(i - 1) * h;
            float cx = s.x(i) * w;
            float cy = s.y(i) * h;
            s.path.quadTo(px, py, (px + cx) / 2f, (py + cy) / 2f);
        }
        s.bakedCount = n;
    }

    // ================== 觸控 ==================

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!drawingEnabled || model == null || listener == null || getWidth() == 0) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                ViewParent parent = getParent();
                if (parent != null) parent.requestDisallowInterceptTouchEvent(true);
                activePointerId = event.getPointerId(0);
                float x = event.getX(0);
                float y = event.getY(0);
                if (mode == Mode.PEN) {
                    beginStroke(x, y);
                } else {
                    moveCursor(x, y);
                    eraseAt(x, y);
                }
                lastX = x;
                lastY = y;
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                int idx = event.findPointerIndex(activePointerId);
                if (idx < 0) return true;
                // 先處理 historical 點，快速移動時線條才會平順
                for (int hIdx = 0; hIdx < event.getHistorySize(); hIdx++) {
                    handleMove(event.getHistoricalX(idx, hIdx), event.getHistoricalY(idx, hIdx));
                }
                handleMove(event.getX(idx), event.getY(idx));
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP: {
                // 只追蹤第一根手指；它離開就當作這一筆結束
                if (event.getPointerId(event.getActionIndex()) == activePointerId) endTouch();
                return true;
            }
            case MotionEvent.ACTION_UP:
                performClick();
                endTouch();
                return true;
            case MotionEvent.ACTION_CANCEL:
                endTouch();
                return true;
            default:
                return true;
        }
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    private void handleMove(float x, float y) {
        if (activePointerId == MotionEvent.INVALID_POINTER_ID) return;
        if (mode == Mode.PEN) {
            addTouchPoint(x, y);
        } else {
            eraseAlong(lastX, lastY, x, y);
            lastX = x;
            lastY = y;
            moveCursor(x, y);
        }
    }

    /** ACTION_DOWN（畫筆）：在模型中建立自己的新筆跡並通知 Activity */
    private void beginStroke(float x, float y) {
        String id = listener.nextStrokeId();
        float nx = norm(x, getWidth());
        float ny = norm(y, getHeight());
        if (model.startStroke(id, myUserId, myColor, new float[]{nx, ny}) == null) return;
        activeId = id;
        listener.onStrokeStarted(id, nx, ny);
    }

    /** ACTION_MOVE（畫筆）：距離上一點太近的點略過，減少傳輸量 */
    private void addTouchPoint(float x, float y) {
        if (activeId == null) return;
        float dx = x - lastX;
        float dy = y - lastY;
        if (dx * dx + dy * dy < minStepPx * minStepPx) return;
        lastX = x;
        lastY = y;
        float nx = norm(x, getWidth());
        float ny = norm(y, getHeight());
        model.appendPoint(activeId, nx, ny);
        listener.onStrokePoint(activeId, nx, ny);
    }

    /** ACTION_UP / CANCEL：結束目前的筆跡或橡皮擦 */
    private void endTouch() {
        activePointerId = MotionEvent.INVALID_POINTER_ID;
        if (activeId != null) {
            String id = activeId;
            activeId = null;
            model.endStroke(id);
            listener.onStrokeFinished(id);
        }
        if (showCursor) {
            showCursor = false;
            invalidate();
        }
    }

    /** 切換模式或停用繪畫時，正常結束目前這一筆 */
    private void cancelActiveStroke() {
        if (activeId != null && model != null && listener != null) {
            endTouch();
        } else {
            activeId = null;
            activePointerId = MotionEvent.INVALID_POINTER_ID;
        }
    }

    private void moveCursor(float x, float y) {
        showCursor = true;
        cursorX = x;
        cursorY = y;
        invalidate();
    }

    /** 沿著手指移動的線段取樣，避免快速劃過時漏掉中間的筆跡 */
    private void eraseAlong(float x0, float y0, float x1, float y1) {
        float dx = x1 - x0;
        float dy = y1 - y0;
        float dist = (float) Math.sqrt(dx * dx + dy * dy);
        int steps = Math.max(1, (int) Math.ceil(dist / (eraseTolerancePx / 2f)));
        for (int i = 1; i <= steps; i++) {
            float t = i / (float) steps;
            eraseAt(x0 + dx * t, y0 + dy * t);
        }
    }

    /** 在 (x, y) 命中的「自己的」筆跡都請求刪除；別人的筆跡完全不理會 */
    private void eraseAt(float x, float y) {
        int w = getWidth();
        int h = getHeight();
        List<String> hits = null;
        for (Stroke s : model.strokes()) {
            if (!s.ownerId.equals(myUserId) || pendingErase.contains(s.id)) continue;
            if (hitTest(s, x, y, w, h, eraseTolerancePx)) {
                if (hits == null) hits = new ArrayList<>();
                hits.add(s.id);
            }
        }
        if (hits == null) return;
        for (String id : hits) {
            pendingErase.add(id);
            listener.onEraseStroke(id);
        }
        invalidate();
    }

    /** 命中判定：點到每一段線段的最短距離 ≤ 容許誤差 */
    static boolean hitTest(Stroke s, float px, float py, int w, int h, float tolerance) {
        int n = s.pointCount();
        if (n == 0) return false;
        float tol2 = tolerance * tolerance;
        float ax = s.x(0) * w;
        float ay = s.y(0) * h;
        if (n == 1) return dist2(px, py, ax, ay) <= tol2;
        for (int i = 1; i < n; i++) {
            float bx = s.x(i) * w;
            float by = s.y(i) * h;
            if (pointSegmentDist2(px, py, ax, ay, bx, by) <= tol2) return true;
            ax = bx;
            ay = by;
        }
        return false;
    }

    /** 點 P 到線段 AB 的最短距離平方 */
    static float pointSegmentDist2(float px, float py, float ax, float ay, float bx, float by) {
        float abx = bx - ax;
        float aby = by - ay;
        float len2 = abx * abx + aby * aby;
        if (len2 == 0f) return dist2(px, py, ax, ay);
        float t = ((px - ax) * abx + (py - ay) * aby) / len2;
        t = Math.max(0f, Math.min(1f, t));
        return dist2(px, py, ax + t * abx, ay + t * aby);
    }

    private static float dist2(float x0, float y0, float x1, float y1) {
        float dx = x1 - x0;
        float dy = y1 - y0;
        return dx * dx + dy * dy;
    }

    /** 像素座標 → 0～1 */
    private static float norm(float v, int size) {
        return Math.max(0f, Math.min(1f, v / size));
    }
}
