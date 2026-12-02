#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Online Paint 協定自動測試：用多個模擬 client 連到 Paint Server，逐項驗證協定行為。

使用方式（Server App 已在 emulator-5554 按下 START SERVER，且已執行 adb forward tcp:6200 tcp:6200）：
    python scripts/protocol_test.py                 # 自動測試
    python scripts/protocol_test.py --hold 60       # 連上 Alice / Bob 各畫一筆後保持 60 秒並印出收到的訊息
                                                    #（方便在 Server 上手動測試 清除 / 踢出 / STOP）
"""
import argparse
import socket
import sys
import time

HOST = "127.0.0.1"
PORT = 6200


class Client:
    """一個模擬的 Paint Client：逐行 UTF-8 收送"""

    def __init__(self, name, host=HOST, port=PORT):
        self.name = name
        self.sock = socket.create_connection((host, port), timeout=5)
        self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self.buf = b""
        self.closed = False
        self.user_id = None
        self.color = None

    def send(self, line):
        self.sock.sendall((line + "\n").encode("utf-8"))

    def recv_line(self, timeout=2.0):
        """讀一行；逾時回傳 None；對方關閉回傳 '' """
        deadline = time.time() + timeout
        while b"\n" not in self.buf:
            remain = deadline - time.time()
            if remain <= 0:
                return None
            self.sock.settimeout(remain)
            try:
                chunk = self.sock.recv(65536)
            except socket.timeout:
                return None
            except OSError:
                self.closed = True
                return ""
            if not chunk:
                self.closed = True
                return ""
            self.buf += chunk
        line, self.buf = self.buf.split(b"\n", 1)
        return line.decode("utf-8").rstrip("\r")

    def drain(self, wait=0.6):
        """收集 wait 秒內的所有行"""
        lines = []
        end = time.time() + wait
        while True:
            line = self.recv_line(max(0.05, end - time.time()))
            if line is None or line == "":
                break
            lines.append(line)
            if time.time() >= end:
                break
        return lines

    def expect(self, prefix, timeout=3.0):
        """等到某個開頭的訊息；中間的其他訊息略過"""
        end = time.time() + timeout
        skipped = []
        while time.time() < end:
            line = self.recv_line(end - time.time())
            if line is None:
                break
            if line == "":
                raise AssertionError(f"[{self.name}] 連線被關閉，等不到 {prefix}；略過：{skipped}")
            if line.startswith(prefix):
                return line
            skipped.append(line)
        raise AssertionError(f"[{self.name}] 等不到 {prefix}；收到：{skipped}")

    def join(self):
        self.send(f"JOIN|{self.name}")
        ok = self.expect("JOIN_")
        if ok.startswith("JOIN_OK"):
            f = ok.split("|")
            self.user_id, self.color = f[1], f[2]
        return ok

    def close(self):
        try:
            self.sock.close()
        except OSError:
            pass


PASSED = []


def check(cond, msg):
    if not cond:
        raise AssertionError(msg)
    PASSED.append(msg)
    print(f"  ✔ {msg}")


def types(lines):
    return [l.split("|", 1)[0] for l in lines]


def run_tests(host, port):
    print(f"連線到 {host}:{port}")

    # 1. 加入、顏色、快照、名單
    a = Client("Alice", host, port)
    ok = a.join()
    check(ok.startswith("JOIN_OK|"), "Alice 收到 JOIN_OK（含 userId、顏色、Server 名稱）")
    sync = a.drain()
    check("SYNC_BEGIN|0" in sync and "SYNC_END" in sync, "Alice 收到空畫布快照 SYNC_BEGIN|0 … SYNC_END")
    users = [l for l in sync if l.startswith("USERS|")]
    check(users and "Alice" in users[-1] and a.color in users[-1], "USERS 含名稱、顏色、IP:Port")

    b = Client("Bob", host, port)
    b.join()
    check(b.color != a.color, f"Bob 分配到不同顏色（{a.color} vs {b.color}）")
    la = a.drain()
    check("NOTICE|JOIN|Bob" in la, "Alice 收到 NOTICE|JOIN|Bob")
    check(any(l.startswith("USERS|") and "Bob" in l and "Alice" in l for l in la), "Alice 收到更新後的 USERS（2 人）")
    b.drain()

    # 2. 名稱重複 / 不合法
    dup = Client("alice", host, port)
    check(dup.join() == "JOIN_FAIL|NAME_TAKEN", "名稱重複（不分大小寫）→ JOIN_FAIL|NAME_TAKEN")
    dup.close()
    bad = Client("a,b", host, port)
    check(bad.join() == "JOIN_FAIL|INVALID_NAME", "名稱含逗號 → JOIN_FAIL|INVALID_NAME")
    bad.close()
    check(not [l for l in a.drain(0.4) if l.startswith("NOTICE")], "加入失敗的連線不會通知其他人")

    # 3. 即時繪畫轉發
    a.send("STROKE_START|Alice-1|0.1,0.1")
    a.send("STROKE_POINTS|Alice-1|0.2,0.25;0.3,0.35")
    a.send("STROKE_END|Alice-1")
    lb = b.drain()
    check(f"STROKE_START|Alice-1|{a.user_id}|{a.color}|0.1000,0.1000" in lb,
          "Bob 收到 STROKE_START（補上擁有者與顏色，座標 4 位小數）")
    check("STROKE_POINTS|Alice-1|0.2000,0.2500;0.3000,0.3500" in lb, "Bob 收到 STROKE_POINTS（批次點）")
    check("STROKE_END|Alice-1" in lb, "Bob 收到 STROKE_END")
    check(not [l for l in a.drain(0.3) if l.startswith("STROKE")], "Server 不會把筆跡回送給畫的人")

    # 4. 擁有者驗證
    b.send("STROKE_POINTS|Alice-1|0.9,0.9")
    b.send("DELETE_STROKE|Alice-1")
    b.send("STROKE_START|Alice-9|0.5,0.5")
    lb = b.drain()
    la = a.drain()
    check("REMOVE_STROKE|Alice-9" in lb, "Bob 冒用 Alice 名稱的筆跡 ID → 只回給 Bob REMOVE_STROKE（拒絕）")
    check(not [l for l in la if "Alice-1" in l or "Alice-9" in l], "Bob 對 Alice 筆跡的 POINTS / DELETE 全部被忽略")

    # 5. 新加入者收到快照
    c = Client("Carol", host, port)
    c.join()
    lc = c.drain()
    snap = [l for l in lc if l.startswith("STROKE|")]
    check(lc[0].startswith("SYNC_BEGIN|1") if lc else False, "Carol 收到 SYNC_BEGIN|1")
    check(snap and snap[0].startswith(f"STROKE|Alice-1|{a.user_id}|{a.color}|1|0.1000,0.1000;0.2000,0.2500;0.3000,0.3500"),
          "快照含完整點、擁有者、顏色、已完成旗標")
    check(len({a.color, b.color, c.color}) == 3, "三人三種顏色")
    a.drain(); b.drain()

    # 6. 撤銷：刪除自己最近的一筆，廣播給所有人（含自己）
    a.send("STROKE_START|Alice-2|0.5,0.5")
    a.send("STROKE_END|Alice-2")
    time.sleep(0.2)
    a.send("UNDO")
    check("REMOVE_STROKE|Alice-2" in a.drain(), "UNDO → Alice 自己也收到 REMOVE_STROKE|Alice-2")
    check("REMOVE_STROKE|Alice-2" in b.drain(), "UNDO → Bob 收到 REMOVE_STROKE|Alice-2")
    c.drain()

    # 7. 橡皮擦：只能刪自己的
    b.send("STROKE_START|Bob-1|0.6,0.6")
    b.send("STROKE_END|Bob-1")
    time.sleep(0.2)
    a.send("DELETE_STROKE|Bob-1")
    check(not [l for l in a.drain(0.4) if l.startswith("REMOVE")], "Alice 刪 Bob 的筆跡 → 被拒絕")
    b.send("DELETE_STROKE|Bob-1")
    check("REMOVE_STROKE|Bob-1" in a.drain(), "Bob 刪自己的筆跡 → 所有人收到 REMOVE_STROKE|Bob-1")
    b.drain(); c.drain()

    # 8. 清除我的筆跡
    a.send("CLEAR_MINE")
    check(f"CLEAR_USER|{a.user_id}" in c.drain(), "CLEAR_MINE → 所有人收到 CLEAR_USER|Alice 的 userId")
    a.drain(); b.drain()

    # 9. 意外斷線：清除筆跡並通知
    b.send("STROKE_START|Bob-2|0.7,0.7")
    b.send("STROKE_END|Bob-2")
    time.sleep(0.2)
    a.drain(); c.drain()
    b_id = b.user_id
    b.close()  # 不送 LEAVE，直接斷線
    la = a.drain(1.0)
    check(f"CLEAR_USER|{b_id}" in la, "Bob 意外斷線 → 其他人收到 CLEAR_USER（筆跡被清除）")
    check("NOTICE|DISCONNECT|Bob" in la, "Bob 意外斷線 → NOTICE|DISCONNECT|Bob")
    check(any(l.startswith("USERS|") and "Bob" not in l for l in la), "名單已移除 Bob")
    c.drain()

    # 10. 顏色回收：Bob 的顏色空出來後給下一位
    d = Client("Dave", host, port)
    d.join()
    check(d.color == b.color, f"Bob 離開後，新使用者拿到空出來的顏色 {b.color}")
    d.drain(); a.drain(); c.drain()

    # 11. 主動離開
    c.send("LEAVE")
    la = a.drain(1.0)
    check("NOTICE|LEAVE|Carol" in la and f"CLEAR_USER|{c.user_id}" in la, "Carol LEAVE → NOTICE|LEAVE + CLEAR_USER")
    check(c.recv_line(2.0) == "", "Carol 送出 LEAVE 後 Server 關閉她的連線")
    c.close()
    d.drain()

    # 12. 10 種顏色用完才重複
    extra = []
    for i in range(9):
        e = Client(f"U{i}", host, port)
        e.join()
        extra.append(e)
    colors = [a.color, d.color] + [e.color for e in extra[:8]]
    check(len(set(colors)) == 10, "前 10 位使用者的顏色互不重複")
    check(extra[8].color in colors, "第 11 位才開始重複使用顏色")
    for e in extra:
        e.send("LEAVE")
        e.close()
    time.sleep(0.5)
    a.drain(); d.drain()

    # 13. 中文名稱（UTF-8）
    z = Client("小明", host, port)
    check(z.join().startswith("JOIN_OK"), "中文名稱可加入（UTF-8）")
    check("NOTICE|JOIN|小明" in a.drain(), "其他人收到中文名稱的通知")
    z.send("LEAVE")
    z.close()

    for cl in (a, d):
        cl.send("LEAVE")
        cl.close()
    print(f"\n全部通過：{len(PASSED)} 項")


def hold(host, port, seconds):
    """保持兩個 client 連線並印出收到的訊息，方便在 Server 端手動測試管理功能"""
    a = Client("Alice", host, port)
    b = Client("Bob", host, port)
    print(a.join())
    print(b.join())
    a.send("STROKE_START|Alice-1|0.2,0.2")
    a.send("STROKE_POINTS|Alice-1|" + ";".join(f"{0.2 + i * 0.01:.4f},{0.2 + i * 0.012:.4f}" for i in range(40)))
    a.send("STROKE_END|Alice-1")
    b.send("STROKE_START|Bob-1|0.8,0.2")
    b.send("STROKE_POINTS|Bob-1|" + ";".join(f"{0.8 - i * 0.012:.4f},{0.2 + i * 0.01:.4f}" for i in range(40)))
    b.send("STROKE_END|Bob-1")
    end = time.time() + seconds
    while time.time() < end and not (a.closed and b.closed):
        for cl in (a, b):
            if cl.closed:
                continue
            line = cl.recv_line(0.1)
            if line == "":
                print(f"[{cl.name}] <連線已關閉>")
            elif line:
                print(f"[{cl.name}] {line}")
        sys.stdout.flush()
    for cl in (a, b):
        cl.close()


if __name__ == "__main__":
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default=HOST)
    ap.add_argument("--port", type=int, default=PORT)
    ap.add_argument("--hold", type=int, default=0, help="保持連線秒數（手動測試用）")
    args = ap.parse_args()
    try:
        if args.hold:
            hold(args.host, args.port, args.hold)
        else:
            run_tests(args.host, args.port)
    except AssertionError as e:
        print(f"\n✘ 失敗：{e}")
        sys.exit(1)
