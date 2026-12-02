package com.aiot.paint.server;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * 畫布資料模型：依加入順序保存所有筆跡（後加入的畫在上面）。
 * <p>
 * <b>只能在 UI 執行緒使用。</b>網路執行緒收到資料後，必須先透過 Handler 交給 UI 執行緒再呼叫這裡，
 * 因此這個類別不需要任何鎖。資料改變時通知 Observer（PaintCanvasView 重畫、Activity 更新按鈕狀態）。
 */
public final class CanvasModel {

    /** 資料改變通知 */
    public interface Observer {
        void onCanvasChanged();
    }

    private final LinkedHashMap<String, Stroke> strokes = new LinkedHashMap<>();
    private final List<Observer> observers = new ArrayList<>();

    public void addObserver(Observer o) {
        if (!observers.contains(o)) observers.add(o);
    }

    public void removeObserver(Observer o) {
        observers.remove(o);
    }

    private void notifyChanged() {
        for (Observer o : new ArrayList<>(observers)) o.onCanvasChanged();
    }

    /** 新增一筆（ID 已存在時忽略並回傳 null） */
    public Stroke startStroke(String id, String ownerId, int color, float[] firstPoints) {
        if (id == null || strokes.containsKey(id)) return null;
        Stroke s = new Stroke(id, ownerId, color);
        if (firstPoints != null) s.addPoints(firstPoints);
        strokes.put(id, s);
        notifyChanged();
        return s;
    }

    /** 在既有筆跡後面接上多個點 */
    public void appendPoints(String id, float[] pts) {
        Stroke s = strokes.get(id);
        if (s == null || s.isEnded() || pts.length < 2) return;
        s.addPoints(pts);
        notifyChanged();
    }

    /** 在既有筆跡後面接上一個點（本機繪畫用） */
    public void appendPoint(String id, float x, float y) {
        Stroke s = strokes.get(id);
        if (s == null || s.isEnded()) return;
        s.addPoint(x, y);
        notifyChanged();
    }

    /** 標記一筆已畫完 */
    public void endStroke(String id) {
        Stroke s = strokes.get(id);
        if (s != null) s.markEnded();
    }

    /** 刪除一筆；回傳是否真的有刪 */
    public boolean removeStroke(String id) {
        if (strokes.remove(id) == null) return false;
        notifyChanged();
        return true;
    }

    /** 刪除某位使用者的所有筆跡；回傳刪除數量 */
    public int removeOwner(String ownerId) {
        int n = 0;
        for (Iterator<Stroke> it = strokes.values().iterator(); it.hasNext(); ) {
            if (it.next().ownerId.equals(ownerId)) {
                it.remove();
                n++;
            }
        }
        if (n > 0) notifyChanged();
        return n;
    }

    /** 清空畫布 */
    public void clear() {
        if (strokes.isEmpty()) return;
        strokes.clear();
        notifyChanged();
    }

    public Stroke get(String id) {
        return strokes.get(id);
    }

    public boolean contains(String id) {
        return strokes.containsKey(id);
    }

    /** 依繪製順序的唯讀集合 */
    public Collection<Stroke> strokes() {
        return Collections.unmodifiableCollection(strokes.values());
    }

    public int size() {
        return strokes.size();
    }

    /** 某位使用者目前的筆跡數 */
    public int countByOwner(String ownerId) {
        int n = 0;
        for (Stroke s : strokes.values()) {
            if (s.ownerId.equals(ownerId)) n++;
        }
        return n;
    }
}
