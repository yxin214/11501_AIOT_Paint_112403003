package com.aiot.paint.client;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Online Paint 通訊協定：所有訊息類型、編碼與解碼集中在這裡。
 * <p>
 * 一行一則訊息（UTF-8，PrintWriter.println + BufferedReader.readLine），格式為 TYPE|欄位|欄位...
 * <pre>
 * Client → Server
 *   JOIN|name
 *   STROKE_START|strokeId|x,y            （第一個點）
 *   STROKE_POINTS|strokeId|x,y;x,y;...   （每 30ms 一批）
 *   STROKE_END|strokeId
 *   UNDO                                  （Server 找出此人最近的一筆刪除）
 *   DELETE_STROKE|strokeId                （橡皮擦）
 *   CLEAR_MINE
 *   LEAVE
 *
 * Server → Client
 *   JOIN_OK|userId|#RRGGBB|serverName
 *   JOIN_FAIL|reason
 *   USERS|userId,name,#RRGGBB,ip:port;userId,name,#RRGGBB,ip:port;...
 *   SYNC_BEGIN|count → STROKE|strokeId|ownerId|#RRGGBB|ended(0/1)|x,y;... （count 行） → SYNC_END
 *   STROKE_START|strokeId|ownerId|#RRGGBB|x,y
 *   STROKE_POINTS|strokeId|x,y;x,y;...
 *   STROKE_END|strokeId
 *   REMOVE_STROKE|strokeId
 *   CLEAR_USER|userId
 *   CLEAR_ALL
 *   NOTICE|kind|name                      （kind：JOIN / LEAVE / DISCONNECT / KICK / CLEAR_USER / CLEAR_ALL）
 *   KICKED
 *   SERVER_CLOSE
 * </pre>
 * 座標一律是 0～1 的相對座標，保留 4 位小數。名稱不可含 | , ; : 與換行，所以欄位可以直接用 "|" 切割。
 * <p>
 * Server 與 Client 兩個 module 各放一份相同內容的 Protocol（沿用上一份作業：不建立 library module）。
 */
public final class Protocol {

    private Protocol() {
    }

    /** Server 固定使用的 Port */
    public static final int DEFAULT_PORT = 6200;
    /** 名稱長度上限 */
    public static final int MAX_NAME_LENGTH = 16;
    /** 單一筆跡的點數上限（保護 Server 記憶體） */
    public static final int MAX_POINTS_PER_STROKE = 20000;
    /** 繪畫中批次送出點的間隔 */
    public static final long BATCH_INTERVAL_MS = 30;

    // ---- Client → Server ----
    public static final String JOIN = "JOIN";
    public static final String UNDO = "UNDO";
    public static final String DELETE_STROKE = "DELETE_STROKE";
    public static final String CLEAR_MINE = "CLEAR_MINE";
    public static final String LEAVE = "LEAVE";

    // ---- 雙向（Client 送出時不含擁有者與顏色，Server 轉發時補上） ----
    public static final String STROKE_START = "STROKE_START";
    public static final String STROKE_POINTS = "STROKE_POINTS";
    public static final String STROKE_END = "STROKE_END";

    // ---- Server → Client ----
    public static final String JOIN_OK = "JOIN_OK";
    public static final String JOIN_FAIL = "JOIN_FAIL";
    public static final String USERS = "USERS";
    public static final String SYNC_BEGIN = "SYNC_BEGIN";
    public static final String STROKE = "STROKE";
    public static final String SYNC_END = "SYNC_END";
    public static final String REMOVE_STROKE = "REMOVE_STROKE";
    public static final String CLEAR_USER = "CLEAR_USER";
    public static final String CLEAR_ALL = "CLEAR_ALL";
    public static final String NOTICE = "NOTICE";
    public static final String KICKED = "KICKED";
    public static final String SERVER_CLOSE = "SERVER_CLOSE";

    // ---- JOIN_FAIL 原因代碼 ----
    public static final String REASON_NAME_TAKEN = "NAME_TAKEN";
    public static final String REASON_INVALID_NAME = "INVALID_NAME";
    public static final String REASON_SERVER_CLOSING = "SERVER_CLOSING";

    // ---- NOTICE 種類 ----
    public static final String NOTICE_JOIN = "JOIN";
    public static final String NOTICE_LEAVE = "LEAVE";
    public static final String NOTICE_DISCONNECT = "DISCONNECT";
    public static final String NOTICE_KICK = "KICK";
    public static final String NOTICE_CLEAR_USER = "CLEAR_USER";
    public static final String NOTICE_CLEAR_ALL = "CLEAR_ALL";

    private static final char SEP = '|';
    /** 名稱中禁止出現的字元（會破壞欄位切割） */
    private static final String FORBIDDEN_NAME_CHARS = "|,;:\r\n";

    // ================== 名稱與筆跡 ID ==================

    /** 名稱是否合法：不可空白、長度有限、不可含分隔字元 */
    public static boolean isValidName(String name) {
        if (name == null) return false;
        String t = name.trim();
        if (t.isEmpty() || t.length() > MAX_NAME_LENGTH || !t.equals(name)) return false;
        for (int i = 0; i < t.length(); i++) {
            if (FORBIDDEN_NAME_CHARS.indexOf(t.charAt(i)) >= 0) return false;
        }
        return true;
    }

    /** 產生筆跡 ID：「名稱-遞增序號」 */
    public static String strokeId(String name, int seq) {
        return name + "-" + seq;
    }

    /** 檢查筆跡 ID 是否屬於這個名稱：必須是 name + "-" + 數字 */
    public static boolean isStrokeIdOf(String id, String name) {
        if (id == null || name == null || !id.startsWith(name + "-")) return false;
        String seq = id.substring(name.length() + 1);
        if (seq.isEmpty() || seq.length() > 9) return false;
        for (int i = 0; i < seq.length(); i++) {
            if (!Character.isDigit(seq.charAt(i))) return false;
        }
        return true;
    }

    // ================== 點座標（緊湊格式 x,y;x,y，4 位小數） ==================

    /** 把一個 0～1 的座標以 4 位小數寫入（不用 String.format，避免繪畫時大量配置） */
    private static void appendCoord(StringBuilder sb, float v) {
        if (Float.isNaN(v) || v < 0f) v = 0f;
        if (v > 1f) v = 1f;
        int n = Math.round(v * 10000f);
        sb.append(n / 10000).append('.');
        int frac = n % 10000;
        if (frac < 1000) sb.append('0');
        if (frac < 100) sb.append('0');
        if (frac < 10) sb.append('0');
        sb.append(frac);
    }

    /** 在 sb 後面加一個點（sb 不是空的就先補 ';'） */
    public static void appendPoint(StringBuilder sb, float x, float y) {
        if (sb.length() > 0) sb.append(';');
        appendCoord(sb, x);
        sb.append(',');
        appendCoord(sb, y);
    }

    /** 把 [x0,y0,x1,y1,...] 編碼成 "x,y;x,y" */
    public static String encodePoints(float[] xy) {
        StringBuilder sb = new StringBuilder(xy.length * 7);
        for (int i = 0; i + 1 < xy.length; i += 2) appendPoint(sb, xy[i], xy[i + 1]);
        return sb.toString();
    }

    /** 解碼 "x,y;x,y" → [x0,y0,x1,y1,...]；格式錯誤的點直接略過，數值夾在 0～1 */
    public static float[] decodePoints(String s) {
        if (s == null || s.isEmpty()) return new float[0];
        String[] parts = s.split(";");
        float[] out = new float[parts.length * 2];
        int n = 0;
        for (String p : parts) {
            int comma = p.indexOf(',');
            if (comma <= 0) continue;
            try {
                float x = Float.parseFloat(p.substring(0, comma));
                float y = Float.parseFloat(p.substring(comma + 1));
                if (Float.isNaN(x) || Float.isNaN(y)) continue;
                out[n++] = Math.max(0f, Math.min(1f, x));
                out[n++] = Math.max(0f, Math.min(1f, y));
            } catch (NumberFormatException ignored) {
                // 略過壞掉的點
            }
        }
        if (n == out.length) return out;
        float[] trimmed = new float[n];
        System.arraycopy(out, 0, trimmed, 0, n);
        return trimmed;
    }

    // ================== 顏色 ==================

    /** ARGB int → "#RRGGBB" */
    public static String colorToHex(int color) {
        String hex = Integer.toHexString(color & 0xFFFFFF).toUpperCase();
        StringBuilder sb = new StringBuilder("#");
        for (int i = hex.length(); i < 6; i++) sb.append('0');
        return sb.append(hex).toString();
    }

    /** "#RRGGBB" → 不透明 ARGB int；格式錯誤回傳 fallback */
    public static int parseColor(String hex, int fallback) {
        if (hex == null || hex.length() != 7 || hex.charAt(0) != '#') return fallback;
        try {
            return 0xFF000000 | Integer.parseInt(hex.substring(1), 16);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    // ================== 編碼：Client → Server ==================

    public static String join(String name) {
        return JOIN + SEP + name;
    }

    public static String strokeStart(String id, float x, float y) {
        StringBuilder sb = new StringBuilder();
        appendPoint(sb, x, y);
        return STROKE_START + SEP + id + SEP + sb;
    }

    public static String strokePoints(String id, String encodedPoints) {
        return STROKE_POINTS + SEP + id + SEP + encodedPoints;
    }

    public static String strokeEnd(String id) {
        return STROKE_END + SEP + id;
    }

    public static String undo() {
        return UNDO;
    }

    public static String deleteStroke(String id) {
        return DELETE_STROKE + SEP + id;
    }

    public static String clearMine() {
        return CLEAR_MINE;
    }

    public static String leave() {
        return LEAVE;
    }

    // ================== 編碼：Server → Client ==================

    public static String joinOk(String userId, String colorHex, String serverName) {
        return JOIN_OK + SEP + userId + SEP + colorHex + SEP + serverName;
    }

    public static String joinFail(String reason) {
        return JOIN_FAIL + SEP + reason;
    }

    /** USERS 的單一項目：userId,name,#RRGGBB,ip:port */
    public static String userEntry(String userId, String name, String colorHex, String address) {
        return userId + ',' + name + ',' + colorHex + ',' + address;
    }

    public static String users(List<String> entries) {
        StringBuilder sb = new StringBuilder(USERS).append(SEP);
        for (int i = 0; i < entries.size(); i++) {
            if (i > 0) sb.append(';');
            sb.append(entries.get(i));
        }
        return sb.toString();
    }

    public static String syncBegin(int count) {
        return SYNC_BEGIN + SEP + count;
    }

    /** 快照中的一筆完整筆跡 */
    public static String stroke(String id, String ownerId, String colorHex, boolean ended, String encodedPoints) {
        return STROKE + SEP + id + SEP + ownerId + SEP + colorHex + SEP + (ended ? '1' : '0') + SEP + encodedPoints;
    }

    public static String syncEnd() {
        return SYNC_END;
    }

    /** Server 轉發的 STROKE_START：補上擁有者與顏色 */
    public static String strokeStartRelay(String id, String ownerId, String colorHex, String encodedPoints) {
        return STROKE_START + SEP + id + SEP + ownerId + SEP + colorHex + SEP + encodedPoints;
    }

    public static String removeStroke(String id) {
        return REMOVE_STROKE + SEP + id;
    }

    public static String clearUser(String userId) {
        return CLEAR_USER + SEP + userId;
    }

    public static String clearAll() {
        return CLEAR_ALL;
    }

    public static String notice(String kind, String name) {
        return NOTICE + SEP + kind + SEP + (name == null ? "" : name);
    }

    public static String kicked() {
        return KICKED;
    }

    public static String serverClose() {
        return SERVER_CLOSE;
    }

    // ================== 解碼 ==================

    /** 解碼後的一則封包：type + 欄位 */
    public static final class Packet {
        public final String type;
        public final List<String> fields;

        Packet(String type, List<String> fields) {
            this.type = type;
            this.fields = fields;
        }

        /** 取第 i 個欄位，不存在時回傳空字串（避免 IndexOutOfBounds） */
        public String field(int i) {
            return i < fields.size() ? fields.get(i) : "";
        }
    }

    /** 解碼一行文字；line 為 null 時回傳 null。所有欄位都不含 "|"，直接切割即可 */
    public static Packet parse(String line) {
        if (line == null) return null;
        String[] parts = line.split("\\|", -1);
        List<String> fields = new ArrayList<>(parts.length);
        for (int i = 1; i < parts.length; i++) fields.add(parts[i]);
        return new Packet(parts[0].trim(), Collections.unmodifiableList(fields));
    }

    /** 解碼 USERS 的內容 → 每個元素為 {userId, name, color, address} */
    public static List<String[]> parseUsers(String body) {
        List<String[]> list = new ArrayList<>();
        if (body == null || body.isEmpty()) return list;
        for (String entry : body.split(";")) {
            String[] f = entry.split(",", 4);
            if (f.length == 4) list.add(f);
        }
        return list;
    }
}
