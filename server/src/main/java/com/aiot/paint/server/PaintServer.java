package com.aiot.paint.server;

import android.content.Context;
import android.util.Log;

import java.io.IOException;
import java.net.BindException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.ListIterator;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Online Paint Server 核心：ServerSocket、accept 迴圈、使用者 / 顏色管理、權威的筆跡資料與廣播。
 * <p>
 * 執行緒模型（沿用上一份作業）：
 * <ul>
 *   <li>一條 accept 執行緒（PaintServer-accept）建立 ServerSocket 並不斷 accept。</li>
 *   <li>每個 Client 一條讀取執行緒 + 一個單執行緒寫入佇列（見 {@link ClientHandler}）。</li>
 *   <li>使用者清單用 CopyOnWriteArrayList；筆跡資料與「修改 + 廣播」一律在 synchronized(this) 內完成，
 *       因為 send() 只是排入佇列，所以所有人收到的訊息順序都一致，新使用者的快照也不會漏掉或重複任何更新。</li>
 *   <li>Listener callback 在背景執行緒（或呼叫者的執行緒）被呼叫，Activity 必須 post 回 UI 執行緒。</li>
 * </ul>
 */
public class PaintServer {

    private static final String TAG = "PaintServer";

    /** 使用者離開的原因 */
    public enum LeaveReason { LEAVE, KICKED, DISCONNECTED }

    /** 事件紀錄的種類（決定 log 圖示顏色） */
    public enum EventType { INFO, JOIN, LEAVE, KICK, CLEAR, ERROR }

    /** 給 Activity 的事件通知（背景執行緒呼叫，Activity 需 post 回 UI 執行緒） */
    public interface Listener {
        void onServerStarted(String ip, int port);

        void onServerError(String reason);

        void onUsersChanged();

        void onEvent(EventType type, String text);

        void onStrokeStarted(String id, String ownerId, int color, float[] points);

        void onStrokePoints(String id, float[] points);

        void onStrokeEnded(String id);

        void onStrokeRemoved(String id);

        void onUserStrokesCleared(String userId);

        void onAllStrokesCleared();
    }

    /** Server 端保存的一筆筆跡（只在 synchronized(this) 內存取） */
    private static final class ServerStroke {
        final String id;
        final String ownerId;
        final String colorHex;
        /** 已編碼的點 "x,y;x,y"，快照時直接輸出 */
        final StringBuilder points = new StringBuilder();
        int count;
        boolean ended;

        ServerStroke(String id, String ownerId, String colorHex) {
            this.id = id;
            this.ownerId = ownerId;
            this.colorHex = colorHex;
        }

        /** 接上點（超過上限的點丟掉）；回傳實際接受的點 */
        float[] append(float[] xy) {
            int pairs = Math.min(xy.length / 2, Protocol.MAX_POINTS_PER_STROKE - count);
            if (pairs <= 0) return new float[0];
            float[] accepted = new float[pairs * 2];
            System.arraycopy(xy, 0, accepted, 0, pairs * 2);
            for (int i = 0; i < accepted.length; i += 2) {
                Protocol.appendPoint(points, accepted[i], accepted[i + 1]);
            }
            count += pairs;
            return accepted;
        }
    }

    private final Context appContext;
    private final String serverName;
    private final int port;
    /** 10 種高辨識度筆跡顏色（來自 colors.xml） */
    private final int[] palette;

    /** 已加入的 client（CopyOnWriteArrayList：走訪不需要鎖） */
    private final CopyOnWriteArrayList<ClientHandler> clients = new CopyOnWriteArrayList<>();
    /** 權威的筆跡資料（依加入順序；由 synchronized(this) 保護） */
    private final LinkedHashMap<String, ServerStroke> strokes = new LinkedHashMap<>();
    /** stop() 只執行一次 */
    private final AtomicBoolean stopped = new AtomicBoolean(false);

    private volatile ServerSocket serverSocket;
    private volatile Listener listener;
    private volatile String localIp = "0.0.0.0";
    private int nextUserNumber = 1;

    public PaintServer(Context context, String serverName, int port) {
        this.appContext = context.getApplicationContext();
        this.serverName = serverName;
        this.port = port;
        this.palette = appContext.getResources().getIntArray(R.array.stroke_palette);
    }

    public void setListener(Listener l) {
        listener = l;
    }

    public String getServerName() {
        return serverName;
    }

    public int getPort() {
        return port;
    }

    public String getLocalIp() {
        return localIp;
    }

    public boolean isStopped() {
        return stopped.get();
    }

    // ================== 啟動 / accept ==================

    /** 啟動 Server：在背景執行緒建立 ServerSocket 並進入 accept 迴圈（主執行緒不做網路 I/O） */
    public void start() {
        new Thread(this::acceptLoop, "PaintServer-accept").start();
    }

    /** accept 迴圈：每接到一個連線就建立一個 ClientHandler（各自一條讀取執行緒） */
    private void acceptLoop() {
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true); // 關閉後馬上重開也能綁定同一個 Port
            serverSocket = ss;
            if (stopped.get()) { // start 與 stop 幾乎同時發生
                closeQuietly(ss);
                return;
            }
            bindWithRetry(ss);
            localIp = getLocalIpAddress();
            Log.d(TAG, "server started at " + localIp + ":" + port);
            Listener l = listener;
            if (l != null) {
                l.onServerStarted(localIp, port);
                l.onEvent(EventType.INFO, appContext.getString(R.string.log_server_started, localIp, port));
            }
            while (!stopped.get()) {
                Socket socket = ss.accept();
                Log.d(TAG, "accept: " + socket.getRemoteSocketAddress());
                if (stopped.get()) {
                    closeQuietly(socket);
                    break;
                }
                new ClientHandler(this, socket).start();
            }
        } catch (SocketException e) {
            // ServerSocket.close() 讓 accept() 拋出 SocketException：屬於正常結束，安靜處理
            if (stopped.get()) {
                Log.d(TAG, "accept loop ended normally (server closed)");
            } else {
                Log.d(TAG, "accept loop error", e);
                notifyError(e.getMessage());
            }
        } catch (IOException e) {
            Log.d(TAG, "server error", e);
            if (!stopped.get()) notifyError(e.getMessage());
        } finally {
            Log.d(TAG, "accept thread exit");
        }
    }

    /** 綁定 Port；上一個 Server 可能還在收尾，Port 暫時被占用時重試幾次 */
    private void bindWithRetry(ServerSocket ss) throws IOException {
        final int maxTries = 5;
        for (int i = 1; ; i++) {
            try {
                ss.bind(new InetSocketAddress(port));
                return;
            } catch (BindException e) {
                if (i >= maxTries || stopped.get()) throw e;
                Log.d(TAG, "port busy, retry " + i);
                try {
                    Thread.sleep(300);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    private void notifyError(String reason) {
        Listener l = listener;
        String r = reason == null ? "unknown" : reason;
        if (l != null) {
            l.onServerError(r);
            l.onEvent(EventType.ERROR, appContext.getString(R.string.log_server_error, r));
        }
    }

    // ================== 加入 / 離開 ==================

    /**
     * 嘗試註冊一個 Client。名稱檢查、分配顏色、送出 JOIN_OK 與畫布快照、加入清單，
     * 全部在同一把鎖內完成：快照之後的任何筆跡更新都一定排在快照後面，不會漏也不會重複。
     *
     * @return null 表示成功；否則為 JOIN_FAIL 原因代碼
     */
    synchronized String tryRegister(ClientHandler h, String name) {
        if (stopped.get()) return Protocol.REASON_SERVER_CLOSING;
        if (!Protocol.isValidName(name)) return Protocol.REASON_INVALID_NAME;
        for (ClientHandler c : clients) {
            if (name.equalsIgnoreCase(c.getName())) return Protocol.REASON_NAME_TAKEN;
        }
        int color = pickColor();
        h.assign("u" + (nextUserNumber++), name, color, Protocol.colorToHex(color));

        h.send(Protocol.joinOk(h.getUserId(), h.getColorHex(), serverName));
        h.send(Protocol.syncBegin(strokes.size()));
        for (ServerStroke s : strokes.values()) {
            h.send(Protocol.stroke(s.id, s.ownerId, s.colorHex, s.ended, s.points.toString()));
        }
        h.send(Protocol.syncEnd());
        clients.add(h);

        Log.d(TAG, "joined: " + name + " " + h.getAddress() + " color=" + h.getColorHex());
        broadcastExcept(Protocol.notice(Protocol.NOTICE_JOIN, name), h);
        broadcastUsersLocked();
        Listener l = listener;
        if (l != null) {
            l.onEvent(EventType.JOIN, appContext.getString(R.string.log_joined, name, h.getAddress()));
        }
        return null;
    }

    /** 從 10 種顏色中挑一個目前沒人用的；全部用完時挑使用人數最少的（同數量取順序較前者） */
    private int pickColor() {
        int[] usage = new int[palette.length];
        for (ClientHandler c : clients) {
            for (int i = 0; i < palette.length; i++) {
                if (palette[i] == c.getColor()) usage[i]++;
            }
        }
        int best = 0;
        for (int i = 1; i < palette.length; i++) {
            if (usage[i] < usage[best]) best = i;
        }
        return palette[best];
    }

    /**
     * Client 離開（主動 LEAVE、被踢、斷線、寫入失敗都會到這裡；ClientHandler 的 AtomicBoolean 保證每人只呼叫一次）。
     * 清除此人所有筆跡並通知其他人。Server 關閉中時不廣播。
     */
    synchronized void onClientLeft(ClientHandler h, LeaveReason reason) {
        boolean wasMember = clients.remove(h);
        if (!wasMember || stopped.get()) return;
        String name = h.getName();
        Log.d(TAG, "left: " + name + " reason=" + reason);
        boolean hadStrokes = removeStrokesOfLocked(h.getUserId());
        broadcast(Protocol.clearUser(h.getUserId()));
        String kind;
        int logRes;
        EventType type;
        switch (reason) {
            case KICKED:
                kind = Protocol.NOTICE_KICK;
                logRes = R.string.log_kicked;
                type = EventType.KICK;
                break;
            case DISCONNECTED:
                kind = Protocol.NOTICE_DISCONNECT;
                logRes = R.string.log_disconnected;
                type = EventType.LEAVE;
                break;
            default:
                kind = Protocol.NOTICE_LEAVE;
                logRes = R.string.log_left;
                type = EventType.LEAVE;
                break;
        }
        broadcast(Protocol.notice(kind, name));
        broadcastUsersLocked();
        Listener l = listener;
        if (l != null) {
            if (hadStrokes) l.onUserStrokesCleared(h.getUserId());
            l.onEvent(type, appContext.getString(logRes, name));
        }
    }

    // ================== 筆跡（Client 請求；全部先驗證擁有者） ==================

    /** STROKE_START：ID 必須是「此人名稱-序號」且尚未存在，才建立並轉發給其他人 */
    synchronized void onStrokeStart(ClientHandler h, String id, float[] pts) {
        if (!isMember(h)) return;
        if (!Protocol.isStrokeIdOf(id, h.getName()) || strokes.containsKey(id) || pts.length < 2) {
            Log.d(TAG, "reject STROKE_START " + id + " from " + h.getName());
            h.send(Protocol.removeStroke(id)); // 讓送出者把這筆拿掉，畫面保持一致
            return;
        }
        ServerStroke s = new ServerStroke(id, h.getUserId(), h.getColorHex());
        float[] accepted = s.append(pts);
        strokes.put(id, s);
        broadcastExcept(Protocol.strokeStartRelay(id, s.ownerId, s.colorHex, Protocol.encodePoints(accepted)), h);
        Listener l = listener;
        if (l != null) l.onStrokeStarted(id, s.ownerId, h.getColor(), accepted);
    }

    /** STROKE_POINTS：必須是本人且尚未結束的筆跡 */
    synchronized void onStrokePoints(ClientHandler h, String id, float[] pts) {
        ServerStroke s = ownedStroke(h, id);
        if (s == null || s.ended || pts.length < 2) return;
        float[] accepted = s.append(pts);
        if (accepted.length == 0) return;
        broadcastExcept(Protocol.strokePoints(id, Protocol.encodePoints(accepted)), h);
        Listener l = listener;
        if (l != null) l.onStrokePoints(id, accepted);
    }

    /** STROKE_END */
    synchronized void onStrokeEnd(ClientHandler h, String id) {
        ServerStroke s = ownedStroke(h, id);
        if (s == null || s.ended) return;
        s.ended = true;
        broadcastExcept(Protocol.strokeEnd(id), h);
        Listener l = listener;
        if (l != null) l.onStrokeEnded(id);
    }

    /** UNDO：刪除此人最近畫的一筆，廣播給所有人（包含本人） */
    synchronized void onUndo(ClientHandler h) {
        if (!isMember(h)) return;
        List<ServerStroke> list = new ArrayList<>(strokes.values());
        for (ListIterator<ServerStroke> it = list.listIterator(list.size()); it.hasPrevious(); ) {
            ServerStroke s = it.previous();
            if (s.ownerId.equals(h.getUserId())) {
                removeStrokeLocked(s.id);
                return;
            }
        }
    }

    /** DELETE_STROKE（橡皮擦）：只能刪自己的 */
    synchronized void onDeleteStroke(ClientHandler h, String id) {
        if (ownedStroke(h, id) == null) {
            Log.d(TAG, "reject DELETE_STROKE " + id + " from " + h.getName());
            return;
        }
        removeStrokeLocked(id);
    }

    /** CLEAR_MINE：清除自己的所有筆跡 */
    synchronized void onClearMine(ClientHandler h) {
        if (!isMember(h)) return;
        boolean had = removeStrokesOfLocked(h.getUserId());
        broadcast(Protocol.clearUser(h.getUserId()));
        Listener l = listener;
        if (l != null) {
            if (had) l.onUserStrokesCleared(h.getUserId());
            l.onEvent(EventType.CLEAR, appContext.getString(R.string.log_clear_mine, h.getName()));
        }
    }

    private boolean isMember(ClientHandler h) {
        return !stopped.get() && clients.contains(h);
    }

    /** 取得「屬於 h」的筆跡，不是本人的回傳 null */
    private ServerStroke ownedStroke(ClientHandler h, String id) {
        if (!isMember(h)) return null;
        ServerStroke s = strokes.get(id);
        if (s == null || !s.ownerId.equals(h.getUserId())) return null;
        return s;
    }

    private void removeStrokeLocked(String id) {
        if (strokes.remove(id) == null) return;
        broadcast(Protocol.removeStroke(id));
        Listener l = listener;
        if (l != null) l.onStrokeRemoved(id);
    }

    private boolean removeStrokesOfLocked(String userId) {
        boolean any = false;
        for (Iterator<ServerStroke> it = strokes.values().iterator(); it.hasNext(); ) {
            if (it.next().ownerId.equals(userId)) {
                it.remove();
                any = true;
            }
        }
        return any;
    }

    // ================== Server 管理動作（UI 執行緒呼叫：只排入佇列，不做 I/O） ==================

    /** 清除指定使用者的所有筆跡，並通知所有人 */
    public synchronized void clearUserStrokes(String userId) {
        ClientHandler h = findByUserId(userId);
        if (h == null || stopped.get()) return;
        removeStrokesOfLocked(userId);
        broadcast(Protocol.clearUser(userId));
        broadcast(Protocol.notice(Protocol.NOTICE_CLEAR_USER, h.getName()));
        Listener l = listener;
        if (l != null) {
            l.onUserStrokesCleared(userId);
            l.onEvent(EventType.CLEAR, appContext.getString(R.string.log_clear_user, h.getName()));
        }
    }

    /** 清除畫布上所有筆跡 */
    public synchronized void clearAll() {
        if (stopped.get()) return;
        strokes.clear();
        broadcast(Protocol.clearAll());
        broadcast(Protocol.notice(Protocol.NOTICE_CLEAR_ALL, ""));
        Listener l = listener;
        if (l != null) {
            l.onAllStrokesCleared();
            l.onEvent(EventType.CLEAR, appContext.getString(R.string.log_clear_all));
        }
    }

    /** 踢出指定使用者：送出 KICKED → 走離開流程（清筆跡、通知其他人）→ 關閉連線 */
    public void kick(String userId) {
        ClientHandler h = findByUserId(userId);
        if (h != null) h.kick();
    }

    private ClientHandler findByUserId(String userId) {
        for (ClientHandler c : clients) {
            if (c.getUserId().equals(userId)) return c;
        }
        return null;
    }

    // ================== 廣播 ==================

    /** 廣播一行給所有 Client；寫入失敗的 client 會在 ClientHandler 內走離開流程 */
    void broadcast(String line) {
        for (ClientHandler c : clients) c.send(line);
    }

    /** 廣播給除了 except 之外的所有人 */
    private void broadcastExcept(String line, ClientHandler except) {
        for (ClientHandler c : clients) {
            if (c != except) c.send(line);
        }
    }

    /** 廣播完整名單（名稱、顏色、IP:Port）並通知畫面 */
    private void broadcastUsersLocked() {
        List<String> entries = new ArrayList<>();
        for (ClientHandler c : clients) {
            entries.add(Protocol.userEntry(c.getUserId(), c.getName(), c.getColorHex(), c.getAddress()));
        }
        broadcast(Protocol.users(entries));
        Listener l = listener;
        if (l != null) l.onUsersChanged();
    }

    /** 目前在線的使用者（給 UI 顯示；CopyOnWriteArrayList 不需要鎖） */
    public List<UserInfo> getUsers() {
        List<UserInfo> list = new ArrayList<>();
        for (ClientHandler c : clients) {
            list.add(new UserInfo(c.getUserId(), c.getName(), c.getColor(), c.getAddress()));
        }
        return Collections.unmodifiableList(list);
    }

    public int getOnlineCount() {
        return clients.size();
    }

    // ================== 關閉 ==================

    /**
     * 關閉 Server：每個 client 先送 SERVER_CLOSE 再關閉 socket，最後關閉 ServerSocket。
     * 在背景執行緒進行；可重複呼叫（只執行一次）。
     */
    public void stop() {
        if (!stopped.compareAndSet(false, true)) return;
        Log.d(TAG, "stopping server...");
        listener = null;
        new Thread(() -> {
            List<ClientHandler> snapshot;
            synchronized (PaintServer.this) { // 與 tryRegister 互斥：不會有人在清單快照之後才加入
                snapshot = new ArrayList<>(clients);
                clients.clear();
                strokes.clear();
            }
            for (ClientHandler c : snapshot) c.closeByServer(); // SERVER_CLOSE → 關 socket → 關寫入執行緒
            closeQuietly(serverSocket); // 讓 accept() 拋 SocketException 結束迴圈
            Log.d(TAG, "server stopped, closed " + snapshot.size() + " client(s)");
        }, "PaintServer-stop").start();
    }

    /**
     * 取得本機 IP（沿用上一份作業的做法）：走訪 NetworkInterface，回傳第一個非 loopback、非 link-local 的 IPv4。
     */
    public static String getLocalIpAddress() {
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (!addr.isLoopbackAddress() && !addr.isLinkLocalAddress()
                            && addr instanceof Inet4Address) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (SocketException | NullPointerException e) {
            Log.d(TAG, "getLocalIpAddress failed", e);
        }
        return "127.0.0.1";
    }

    static void closeQuietly(java.io.Closeable c) {
        try {
            if (c != null) c.close();
        } catch (IOException ignored) {
        }
    }
}
