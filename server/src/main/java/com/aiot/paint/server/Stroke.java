package com.aiot.paint.server;

import android.graphics.Path;

/**
 * 一筆筆跡：ID、擁有者、顏色，以及正規化（0～1）座標的點。
 * <p>
 * 只在 UI 執行緒上建立與修改（由 {@link CanvasModel} 管理）。
 * 另外保存一份像素座標的 Path 快取，讓 {@link PaintCanvasView} 只需要把新加的點接上去，不必每次重畫整條。
 */
public final class Stroke {

    public final String id;
    public final String ownerId;
    public final int color;

    /** 交錯存放 x0,y0,x1,y1...（正規化座標） */
    private float[] xy = new float[64];
    /** 目前的點數 */
    private int count;
    private boolean ended;

    // ---- 繪製快取（PaintCanvasView 使用） ----
    final Path path = new Path();
    /** 已經放進 path 的點數 */
    int bakedCount;
    /** path 是用哪個畫布尺寸算的；尺寸改變就要重建 */
    int bakedWidth;
    int bakedHeight;

    Stroke(String id, String ownerId, int color) {
        this.id = id;
        this.ownerId = ownerId;
        this.color = color;
    }

    /** 加入多個點（[x,y,x,y...]），超過上限的點會被忽略 */
    void addPoints(float[] pts) {
        int pairs = pts.length / 2;
        int room = Protocol.MAX_POINTS_PER_STROKE - count;
        if (pairs > room) pairs = Math.max(0, room);
        if (pairs == 0) return;
        ensureCapacity((count + pairs) * 2);
        System.arraycopy(pts, 0, xy, count * 2, pairs * 2);
        count += pairs;
    }

    /** 加入單一點 */
    void addPoint(float x, float y) {
        if (count >= Protocol.MAX_POINTS_PER_STROKE) return;
        ensureCapacity((count + 1) * 2);
        xy[count * 2] = x;
        xy[count * 2 + 1] = y;
        count++;
    }

    private void ensureCapacity(int size) {
        if (size <= xy.length) return;
        float[] bigger = new float[Math.max(size, xy.length * 2)];
        System.arraycopy(xy, 0, bigger, 0, count * 2);
        xy = bigger;
    }

    public int pointCount() {
        return count;
    }

    public float x(int i) {
        return xy[i * 2];
    }

    public float y(int i) {
        return xy[i * 2 + 1];
    }

    public boolean isEnded() {
        return ended;
    }

    void markEnded() {
        ended = true;
    }
}
