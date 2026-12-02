package com.aiot.paint.client;

import android.content.Context;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Client 端的連線 singleton（沿用上一份作業的 ChatConnection 架構）：
 * 讓 Socket 在第一頁與畫布頁之間共用，並保存這次連線的畫布資料、在線名單與最近通知。
 * <p>
 * 執行緒規則：
 * <ul>
 *   <li>連線與 JOIN 在背景執行緒（PaintClient-connect）。</li>
 *   <li>每次連線是一個 {@link Session}：讀取執行緒 + 單執行緒寫入佇列 + AtomicBoolean ended，
 *       主動離開、被踢、Server 關閉、意外斷線都只會觸發一次結束流程。</li>
 *   <li>讀取執行緒只負責解析，所有資料一律透過 mainHandler.post 交給 UI 執行緒，
 *       因此 {@link CanvasModel}、名單、通知只在 UI 執行緒被修改，且依抵達順序處理。</li>
 * </ul>
 */
public final class PaintConnection {

    private static final String TAG = "PaintClient";
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int JOIN_REPLY_TIMEOUT_MS = 5000;
    /** 保留最近幾則通知（畫布頁重建時還原） */
    private static final int MAX_NOTICES = 5;

    private static volatile PaintConnection instance;

    /** 取得 singleton（只保存 ApplicationContext，不會洩漏 Activity） */
    public static PaintConnection getInstance(Context context) {
        if (instance == null) {
            synchronized (PaintConnection.class) {
                if (instance == null) instance = new PaintConnection(context.getApplicationContext());
            }
        }
        return instance;
    }

    /** 連線失敗原因 */
    public enum FailReason { NAME_TAKEN, INVALID_NAME, SERVER_CLOSING, TIMEOUT, REFUSED, UNKNOWN_HOST, NO_RESPONSE, IO }

    /** 連線被動結束的原因 */
    public enum EndReason { KICKED, SERVER_CLOSED, CONNECTION_LOST }

    /** connect() 的結果（在 UI 執行緒呼叫） */
    public interface ConnectCallback {
        void onConnected();

        void onFailed(FailReason reason, String detail);
    }

    /** 畫布頁的事件（在 UI 執行緒呼叫） */
    public interface Listener {
        void onUsersChanged(List<UserInfo> users);

        void onNotice(Notice notice);

        /** 被踢出 / Server 關閉 / 意外斷線 */
        void onSessionEnded(EndReason reason);
    }

    /** 一則通知：種類（Protocol.NOTICE_*）、相關名稱、時間 */
    public static final class Notice {
        public final String kind;
        public final String name;
        public final long time;

        Notice(String kind, String name, long time) {
            this.kind = kind;
            this.name = name;
            this.time = time;
        }
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    // ---- 以下欄位只在 UI 執行緒存取 ----
    private final CanvasModel model = new CanvasModel();
    private final ArrayDeque<Notice> notices = new ArrayDeque<>();
    private List<UserInfo> users = Collections.emptyList();
    private Listener listener;
    private Session session;
    private EndReason pendingEndReason;
    private int strokeSeq = 0;
    private String myName = "";
    private String myUserId = "";
    private int myColor = Color.BLACK;
    private String serverName = "";
    private String host = "";
    private int port;

    private PaintConnection(Context appContext) {
        // 不需要保存 Context；保留參數讓呼叫端一致
    }

    // ================== 狀態查詢（UI 執行緒） ==================

    public CanvasModel getModel() {
        return model;
    }

    public String getMyName() {
        return myName;
    }

    public String getMyUserId() {
        return myUserId;
    }

    public int getMyColor() {
        return myColor;
    }

    public String getServerName() {
        return serverName;
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    public List<UserInfo> getUsers() {
        return users;
    }

    /** 最近的通知（新的在前） */
    public List<Notice> getNotices() {
        return new ArrayList<>(notices);
    }

    /** 是否仍連線中 */
    public boolean isConnected() {
        return session != null && !session.ended.get();
    }

    /** 取出並清除「上一次連線為什麼結束」（第一頁用來顯示對話框） */
    public EndReason consumeEndReason() {
        EndReason r = pendingEndReason;
        pendingEndReason = null;
        return r;
    }

    /** 畫布頁註冊 / 取消事件 */
    public void attach(Listener l) {
        listener = l;
    }

    public void detach(Listener l) {
        if (listener == l) listener = null;
    }

    /** 產生下一筆的 ID：「名稱-遞增序號」 */
    public String nextStrokeId() {
        return Protocol.strokeId(myName, ++strokeSeq);
    }

    // ================== 連線 ==================

    /**
     * 在背景執行緒連線（timeout 5 秒）並送出 JOIN，等待 JOIN_OK / JOIN_FAIL；結果回到 UI 執行緒。
     */
    public void connect(String name, String host, int port, ConnectCallback callback) {
        new Thread(() -> {
            Session s = new Session();
            try {
                Log.d(TAG, "connecting to " + host + ":" + port + " as " + name);
                s.open(host, port);
                s.writeNow(Protocol.join(name));
                Protocol.Packet reply = Protocol.parse(s.in.readLine());
                if (reply == null) {
                    fail(s, callback, FailReason.NO_RESPONSE, "");
                    return;
                }
                if (Protocol.JOIN_FAIL.equals(reply.type)) {
                    String code = reply.field(0);
                    Log.d(TAG, "JOIN_FAIL: " + code);
                    FailReason r = Protocol.REASON_NAME_TAKEN.equals(code) ? FailReason.NAME_TAKEN
                            : Protocol.REASON_INVALID_NAME.equals(code) ? FailReason.INVALID_NAME
                            : FailReason.SERVER_CLOSING;
                    fail(s, callback, r, code);
                    return;
                }
                if (!Protocol.JOIN_OK.equals(reply.type)) {
                    fail(s, callback, FailReason.NO_RESPONSE, reply.type);
                    return;
                }
                s.socket.setSoTimeout(0); // 進入畫布頁後不限制讀取等待時間
                String userId = reply.field(0);
                int color = Protocol.parseColor(reply.field(1), Color.BLACK);
                String srvName = reply.field(2);
                Log.d(TAG, "JOIN_OK userId=" + userId + " color=" + reply.field(1));

                // 在 UI 執行緒切換到新的 session；讀取執行緒在這之後才啟動，所以它 post 的資料一定排在重設之後
                mainHandler.post(() -> {
                    Session old = session;
                    session = s;
                    model.clear();
                    notices.clear();
                    users = Collections.emptyList();
                    pendingEndReason = null;
                    strokeSeq = 0;
                    myName = name;
                    myUserId = userId;
                    myColor = color;
                    serverName = srvName;
                    this.host = host;
                    this.port = port;
                    if (old != null) old.end(true, null); // 理論上不會發生，保險起見
                    s.startReader();
                    callback.onConnected();
                });
            } catch (SocketTimeoutException e) {
                fail(s, callback, FailReason.TIMEOUT, "");
            } catch (UnknownHostException e) {
                fail(s, callback, FailReason.UNKNOWN_HOST, host);
            } catch (ConnectException e) {
                fail(s, callback, FailReason.REFUSED, String.valueOf(e.getMessage()));
            } catch (IOException | IllegalArgumentException e) {
                fail(s, callback, FailReason.IO, String.valueOf(e.getMessage()));
            }
        }, "PaintClient-connect").start();
    }

    private void fail(Session s, ConnectCallback cb, FailReason r, String detail) {
        s.closeNow();
        mainHandler.post(() -> cb.onFailed(r, detail));
    }

    /**
     * 主動離開：送 LEAVE → 關閉 socket，並清掉目前 session。已經斷線時只清除狀態。可重複呼叫。
     */
    public void leave() {
        Session s = session;
        session = null;
        listener = null;
        if (s != null) {
            Log.d(TAG, "leave()");
            s.end(true, null);
        }
    }

    // ================== 送出（只排入寫入佇列，UI 執行緒可直接呼叫） ==================

    private void send(String line) {
        Session s = session;
        if (s != null && !s.ended.get()) s.send(line);
    }

    public void sendStrokeStart(String id, float x, float y) {
        send(Protocol.strokeStart(id, x, y));
    }

    public void sendStrokePoints(String id, String encodedPoints) {
        send(Protocol.strokePoints(id, encodedPoints));
    }

    public void sendStrokeEnd(String id) {
        send(Protocol.strokeEnd(id));
    }

    public void sendUndo() {
        send(Protocol.undo());
    }

    public void sendDeleteStroke(String id) {
        send(Protocol.deleteStroke(id));
    }

    public void sendClearMine() {
        send(Protocol.clearMine());
    }

    // ================== 收到資料：一律在 UI 執行緒處理 ==================

    /** 交給 UI 執行緒；若已經不是目前的 session（舊連線殘留）就丟棄 */
    private void post(Session from, Runnable r) {
        mainHandler.post(() -> {
            if (session == from) r.run();
        });
    }

    private void addNotice(Notice n) {
        notices.addFirst(n);
        while (notices.size() > MAX_NOTICES) notices.removeLast();
        if (listener != null) listener.onNotice(n);
    }

    /** 被動結束（被踢 / Server 關閉 / 斷線）：記下原因、清掉 session、通知畫布頁回到第一頁 */
    private void dispatchEnded(Session from, EndReason reason) {
        post(from, () -> {
            Log.d(TAG, "session ended: " + reason);
            session = null;
            pendingEndReason = reason;
            Listener l = listener;
            if (l != null) l.onSessionEnded(reason);
        });
    }

    // ================== 一次連線 ==================

    /** 一次 Socket 連線的所有資源 */
    private final class Session {
        Socket socket;
        BufferedReader in;
        PrintWriter out;
        /** 單一寫入執行緒，避免同時寫入同一個 socket */
        final ExecutorService writer = Executors.newSingleThreadExecutor();
        /** 結束流程只執行一次（主動離開 / 被踢 / Server 關閉 / 意外斷線） */
        final AtomicBoolean ended = new AtomicBoolean(false);

        /** 建立連線（connect timeout 5 秒），並指定 UTF-8 */
        void open(String host, int port) throws IOException {
            socket = new Socket();
            socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(JOIN_REPLY_TIMEOUT_MS);
            socket.setTcpNoDelay(true); // 每 30ms 的小封包不要被延遲
            in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            out = new PrintWriter(new BufferedWriter(
                    new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8)), true);
        }

        /** 只在 connect 執行緒（尚未有其他寫入者）時直接寫入 JOIN */
        void writeNow(String line) throws IOException {
            out.println(line);
            if (out.checkError()) throw new IOException("write failed");
        }

        /** 排入寫入佇列；寫入失敗視為斷線 */
        void send(String line) {
            try {
                writer.execute(() -> {
                    out.println(line);
                    if (out.checkError()) {
                        Log.d(TAG, "write failed");
                        end(false, EndReason.CONNECTION_LOST);
                    }
                });
            } catch (RejectedExecutionException ignored) {
                // 已結束
            }
        }

        void startReader() {
            new Thread(this::readLoop, "PaintClient-reader").start();
        }

        /** 讀取迴圈：解析後 post 到 UI 執行緒 */
        private void readLoop() {
            EndReason reason = EndReason.CONNECTION_LOST;
            try {
                String line;
                while (!ended.get() && (line = in.readLine()) != null) {
                    Protocol.Packet p = Protocol.parse(line);
                    switch (p.type) {
                        case Protocol.USERS:
                            handleUsers(p.field(0));
                            break;
                        case Protocol.SYNC_BEGIN:
                            Log.d(TAG, "SYNC_BEGIN " + p.field(0));
                            post(this, model::clear);
                            break;
                        case Protocol.STROKE: {
                            String id = p.field(0);
                            String owner = p.field(1);
                            int color = Protocol.parseColor(p.field(2), Color.BLACK);
                            boolean done = "1".equals(p.field(3));
                            float[] pts = Protocol.decodePoints(p.field(4));
                            post(this, () -> {
                                model.startStroke(id, owner, color, pts);
                                if (done) model.endStroke(id);
                            });
                            break;
                        }
                        case Protocol.SYNC_END:
                            Log.d(TAG, "SYNC_END");
                            break;
                        case Protocol.STROKE_START: {
                            String id = p.field(0);
                            String owner = p.field(1);
                            int color = Protocol.parseColor(p.field(2), Color.BLACK);
                            float[] pts = Protocol.decodePoints(p.field(3));
                            post(this, () -> model.startStroke(id, owner, color, pts));
                            break;
                        }
                        case Protocol.STROKE_POINTS: {
                            String id = p.field(0);
                            float[] pts = Protocol.decodePoints(p.field(1));
                            post(this, () -> model.appendPoints(id, pts));
                            break;
                        }
                        case Protocol.STROKE_END: {
                            String id = p.field(0);
                            post(this, () -> model.endStroke(id));
                            break;
                        }
                        case Protocol.REMOVE_STROKE: {
                            String id = p.field(0);
                            post(this, () -> model.removeStroke(id));
                            break;
                        }
                        case Protocol.CLEAR_USER: {
                            String userId = p.field(0);
                            post(this, () -> model.removeOwner(userId));
                            break;
                        }
                        case Protocol.CLEAR_ALL:
                            post(this, model::clear);
                            break;
                        case Protocol.NOTICE: {
                            Notice n = new Notice(p.field(0), p.field(1), System.currentTimeMillis());
                            post(this, () -> addNotice(n));
                            break;
                        }
                        case Protocol.KICKED:
                            Log.d(TAG, "KICKED received");
                            reason = EndReason.KICKED;
                            return;
                        case Protocol.SERVER_CLOSE:
                            Log.d(TAG, "SERVER_CLOSE received");
                            reason = EndReason.SERVER_CLOSED;
                            return;
                        default:
                            Log.d(TAG, "unknown packet: " + line);
                    }
                }
                Log.d(TAG, "readLine returned null (server gone)");
            } catch (IOException e) {
                // 主動 LEAVE 時自己關 socket 也會到這裡；ended 已是 true 就只記 log
                Log.d(TAG, "reader ended: " + e.getMessage());
            } finally {
                end(false, reason); // 已經結束（主動離開）時什麼都不做
                Log.d(TAG, "reader thread exit");
            }
        }

        private void handleUsers(String body) {
            List<UserInfo> list = new ArrayList<>();
            for (String[] f : Protocol.parseUsers(body)) {
                list.add(new UserInfo(f[0], f[1], Protocol.parseColor(f[2], Color.GRAY), f[3]));
            }
            List<UserInfo> copy = Collections.unmodifiableList(list);
            post(this, () -> {
                users = copy;
                if (listener != null) listener.onUsersChanged(copy);
            });
        }

        /**
         * 結束這次連線（只執行一次）。
         *
         * @param byUser true = 使用者按離開（先送 LEAVE 再關閉）；false = 被踢 / Server 關閉 / 斷線
         */
        void end(boolean byUser, EndReason reason) {
            if (!ended.compareAndSet(false, true)) return;
            if (byUser) {
                send(Protocol.leave());
            } else {
                dispatchEnded(this, reason);
            }
            try {
                writer.execute(this::closeNow); // 排在 LEAVE 之後才關閉 socket
            } catch (RejectedExecutionException e) {
                closeNow();
            }
            writer.shutdown();
        }

        /** 立即關閉 socket（不拋例外） */
        void closeNow() {
            try {
                if (socket != null) socket.close();
            } catch (IOException ignored) {
            }
            if (ended.compareAndSet(false, true)) writer.shutdown();
        }
    }
}
