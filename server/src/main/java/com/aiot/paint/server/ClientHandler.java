package com.aiot.paint.server;

import android.util.Log;

import com.aiot.paint.server.PaintServer.LeaveReason;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 處理單一 Client 連線。
 * <ul>
 *   <li>讀取：自己的執行緒（PaintServer-client-N）以 readLine 逐行讀取並交給 {@link PaintServer}。</li>
 *   <li>寫入：單執行緒 ExecutorService 排隊送出，避免多條執行緒同時寫同一個 socket。</li>
 *   <li>結束：主動 LEAVE、被踢、readLine 回傳 null、IOException、寫入失敗、Server 關閉，
 *       都透過 AtomicBoolean ended 保證清理流程只執行一次。</li>
 * </ul>
 */
class ClientHandler implements Runnable {

    private static final String TAG = "PaintServer";
    /** 連線後等待 JOIN 的時間上限 */
    private static final int JOIN_TIMEOUT_MS = 10_000;

    private final PaintServer server;
    private final Socket socket;
    private final String address;
    /** 單一寫入執行緒 */
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    /** 清理流程只執行一次 */
    private final AtomicBoolean ended = new AtomicBoolean(false);

    private volatile PrintWriter out;
    private volatile String userId = "";
    private volatile String name = "";
    private volatile int color;
    private volatile String colorHex = "#000000";

    ClientHandler(PaintServer server, Socket socket) {
        this.server = server;
        this.socket = socket;
        // 經過 adb forward 時這裡會是 127.0.0.1，屬正常現象
        this.address = socket.getInetAddress().getHostAddress() + ":" + socket.getPort();
    }

    /** 啟動此 client 專屬的讀取執行緒 */
    void start() {
        new Thread(this, "PaintServer-client-" + socket.getPort()).start();
    }

    /** 註冊成功時由 PaintServer 指定 userId、名稱與顏色 */
    void assign(String userId, String name, int color, String colorHex) {
        this.userId = userId;
        this.name = name;
        this.color = color;
        this.colorHex = colorHex;
    }

    String getUserId() {
        return userId;
    }

    String getName() {
        return name;
    }

    int getColor() {
        return color;
    }

    String getColorHex() {
        return colorHex;
    }

    String getAddress() {
        return address;
    }

    /** 讀取迴圈：先處理 JOIN，成功後持續讀取繪畫請求 */
    @Override
    public void run() {
        LeaveReason reason = LeaveReason.DISCONNECTED;
        try {
            socket.setSoTimeout(JOIN_TIMEOUT_MS);
            socket.setTcpNoDelay(true); // 小封包（每 30ms 一批點）不要被 Nagle 延遲
            BufferedReader in = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            out = new PrintWriter(new BufferedWriter(
                    new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8)), true);

            // 1) 第一行必須是 JOIN|name
            Protocol.Packet first = Protocol.parse(in.readLine());
            if (first == null || !Protocol.JOIN.equals(first.type)) {
                Log.d(TAG, "first line is not JOIN, drop " + address);
                return;
            }
            String fail = server.tryRegister(this, first.field(0));
            if (fail != null) {
                Log.d(TAG, "JOIN_FAIL " + fail + " for " + first.field(0));
                send(Protocol.joinFail(fail)); // finally 會在送出後才關閉 socket
                return;
            }
            socket.setSoTimeout(0); // 加入成功後不再限制讀取時間

            // 2) 持續讀取請求
            String line;
            while (!ended.get() && (line = in.readLine()) != null) {
                Protocol.Packet p = Protocol.parse(line);
                switch (p.type) {
                    case Protocol.STROKE_START:
                        server.onStrokeStart(this, p.field(0), Protocol.decodePoints(p.field(1)));
                        break;
                    case Protocol.STROKE_POINTS:
                        server.onStrokePoints(this, p.field(0), Protocol.decodePoints(p.field(1)));
                        break;
                    case Protocol.STROKE_END:
                        server.onStrokeEnd(this, p.field(0));
                        break;
                    case Protocol.UNDO:
                        server.onUndo(this);
                        break;
                    case Protocol.DELETE_STROKE:
                        server.onDeleteStroke(this, p.field(0));
                        break;
                    case Protocol.CLEAR_MINE:
                        server.onClearMine(this);
                        break;
                    case Protocol.LEAVE:
                        Log.d(TAG, "LEAVE from " + name);
                        reason = LeaveReason.LEAVE;
                        return;
                    default:
                        Log.d(TAG, "unknown packet from " + name + ": " + line);
                }
            }
            // readLine 回傳 null = 對方關閉連線（意外斷線也走離開流程）
        } catch (SocketTimeoutException e) {
            Log.d(TAG, "JOIN timeout " + address);
        } catch (IOException e) {
            // Server 關閉 / 被踢 / 我們自己關 socket 時也會進來，只記 log
            Log.d(TAG, "read ended for " + name + ": " + e.getMessage());
        } finally {
            disconnect(reason);
            Log.d(TAG, "reader thread exit: " + (name.isEmpty() ? address : name));
        }
    }

    /**
     * 把一行加入寫入佇列（任何執行緒都可呼叫，不會阻塞）。
     * 寫入失敗（checkError 為 true）時觸發離開流程：從清單移除並通知其他人。
     */
    void send(String line) {
        try {
            writer.execute(() -> {
                PrintWriter w = out;
                if (w == null) return;
                w.println(line);
                if (w.checkError()) {
                    Log.d(TAG, "write failed to " + name + ", removing");
                    disconnect(LeaveReason.DISCONNECTED);
                }
            });
        } catch (RejectedExecutionException ignored) {
            // 寫入執行緒已關閉（client 已離開），忽略
        }
    }

    /** 離開流程（只執行一次）：通知 Server 清除筆跡與廣播，然後在送完佇列後關閉 socket */
    void disconnect(LeaveReason reason) {
        if (!ended.compareAndSet(false, true)) return;
        server.onClientLeft(this, reason);
        closeAfterPendingWrites();
    }

    /** 被 Server 踢出（只執行一次）：先送 KICKED，再走離開流程，最後關閉連線 */
    void kick() {
        if (!ended.compareAndSet(false, true)) return;
        Log.d(TAG, "kick " + name);
        send(Protocol.kicked());
        server.onClientLeft(this, LeaveReason.KICKED);
        closeAfterPendingWrites();
    }

    /** Server 關閉時呼叫：送出 SERVER_CLOSE 後關閉連線，不廣播離開訊息 */
    void closeByServer() {
        if (!ended.compareAndSet(false, true)) return;
        send(Protocol.serverClose());
        closeAfterPendingWrites();
    }

    /** 在寫入佇列最後排入「關閉 socket」，再關閉 executor，讓執行緒自然結束（不留殭屍執行緒） */
    private void closeAfterPendingWrites() {
        try {
            writer.execute(() -> PaintServer.closeQuietly(socket));
        } catch (RejectedExecutionException e) {
            PaintServer.closeQuietly(socket);
        }
        writer.shutdown();
    }
}
