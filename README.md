# Online Paint（多人即時共享畫布）

一個 Server App 加上兩個以上的 Client App，透過 TCP Socket（Port **6200**）共用同一張畫布即時繪畫。

- **Paint Server**（`:server`，`com.aiot.paint.server`）：建立畫布，只能觀看、不能畫。負責分配顏色、轉發筆跡、管理使用者（清除筆跡、踢出），並有事件紀錄。
- **Paint Client**（`:client`，`com.aiot.paint.client`）：連上 Server 後用自己被分配的顏色畫圖。可切換畫筆或橡皮擦、撤銷、清除自己的筆跡，並能看到其他人的動態通知。

技術：Java、XML 版面、Material 3（DayNight）、minSdk 24、AGP 8.13 / Gradle 9.2.0。

---

## 功能一覽

### Server
| 頁面 | 功能 |
|---|---|
| 第一頁 | 輸入 Server 名稱（不可空白）、顯示 Port 6200、START SERVER |
| 畫布頁 | 頂部 Toolbar 顯示 Server 名稱與 **本機 IP:Port**；狀態列有運作狀態、在線人數 Chip、STOP SERVER |
| | 白色 3:4 直式畫布即時顯示所有人的筆跡（只能觀看） |
| | 使用者列表（BottomSheet）：顏色圓點、名稱、IP:Port、筆跡數、**清除**按鈕、**踢出**按鈕（需確認） |
| | 清除所有筆跡（需確認） |
| | 可收合的事件紀錄（加入、離開、斷線、踢出、清除） |
| | STOP 或返回鍵：廣播 `SERVER_CLOSE`、關閉所有 socket 與執行緒，然後回到第一頁 |
| | 10 種高對比顏色，優先分配還沒被使用的顏色 |

### Client
| 頁面 | 功能 |
|---|---|
| 第一頁 | 輸入名稱、IP（預設 10.0.2.2）、Port（預設 6200）並驗證；背景連線（5 秒逾時）時顯示 loading；失敗用 Snackbar 顯示；名稱重複會顯示「名稱已被使用」 |
| 畫布頁 | 用自己被分配的顏色自由繪畫；顯示「Hi! 名稱」與顏色圓點；在線人數及名單 |
| | 畫筆 / 橡皮擦切換（MaterialButtonToggleGroup，選中狀態明顯） |
| | 撤銷自己最近一筆；橡皮擦以點到線段距離判定（容差 24dp）刪除自己的整筆筆跡；清除我的（需確認） |
| | 固定高度的通知區，保留最新 3 則（最多 5 則記錄），以膠囊樣式淡入 |
| | 離開或返回鍵：送 `LEAVE`、關閉 socket，然後回到第一頁 |
| | 被踢出時顯示「你已被 Server 踢出」；Server 關閉或斷線時顯示「Server 已關閉」，並自動回到第一頁 |

---

## 專案架構

```
11501_AIOT_Paint_112403003/
├── server/                         Paint Server App
│   └── src/main/java/com/aiot/paint/server/
│       ├── ServerSetupActivity     第一頁：名稱 + START SERVER
│       ├── ServerCanvasActivity    畫布頁：觀看、使用者管理、事件紀錄、STOP
│       ├── PaintServer             ServerSocket accept 迴圈、權威狀態、廣播
│       ├── ClientHandler           每個連線一條讀取執行緒 + 單執行緒寫入佇列
│       ├── UsersSheet              使用者列表 BottomSheet
│       └── （共用）Protocol / Stroke / CanvasModel / PaintCanvasView / UiUtils / UserInfo
├── client/                         Paint Client App
│   └── src/main/java/com/aiot/paint/client/
│       ├── ClientSetupActivity     第一頁：名稱 / IP / Port + CONNECT
│       ├── ClientCanvasActivity    畫布頁：繪畫工具、通知、名單、離開
│       ├── PaintConnection         單例連線：背景讀取、單執行緒寫入、Handler 交給 UI
│       ├── NoticeBar               通知區（最新 3 則）
│       └── （共用）Protocol / Stroke / CanvasModel / PaintCanvasView / UiUtils / UserInfo
├── scripts/
│   ├── demo_setup.bat              Demo 前置：adb forward（ASCII + CRLF）
│   └── protocol_test.py            Python 多 Client 自動測試
└── docs/screenshots/               畫面截圖
```

兩個 App 各自帶一份共用類別（只有 package 名稱不同），兩個模組互相獨立。

### 執行緒模型

```
                 ┌──────── Server ────────┐
 Client A ──TCP──┤ ClientHandler A        │
   (reader)      │  ├ 讀取執行緒（readLine）│──► PaintServer（synchronized）
   (writer)      │  └ 單執行緒寫入佇列     │      ├ 驗證擁有者、修改權威狀態
 Client B ──TCP──┤ ClientHandler B …      │      ├ 同一把鎖內排入廣播 → 順序一致
                 │                        │      └ Listener → Handler.post → UI 執行緒
                 └── accept 執行緒 ────────┘
```

- **網路 I/O 一律不在主執行緒**：連線、accept、讀取在背景執行緒；每個 socket 都有自己的**單執行緒寫入佇列**（`ExecutorService`），保證送出順序。
- **Server 是權威**：Client 只送「請求」，畫面上的筆跡（包含自己的）要等 Server 廣播才新增或刪除。Server 會用筆跡 ID 驗證擁有者。
- **筆跡資料只在 UI 執行緒修改**：網路執行緒透過 `Handler.post` 交給 UI 執行緒，`CanvasModel` 不需要加鎖。
- **清理只跑一次**：`AtomicBoolean` 防止離開、斷線、踢出被重複處理。寫入失敗時直接移除該 Client。關閉 `ServerSocket` 時的例外會安靜處理。
- Server 的集合使用 `CopyOnWriteArrayList`，狀態修改與廣播在同一個 `synchronized` 區塊，所以新加入者的快照不會漏掉或重複任何更新。
- Log TAG：`PaintServer` / `PaintClient`。

### 畫布與同步

- 座標正規化為 0~1，點以 `x,y;x,y` 表示（4 位小數）。畫布固定 3:4 直式、置中、白底並有卡片陰影；深色模式下畫布仍是白色。
- 筆跡 ID = `名稱-序號`（例如 `Alice-3`），Server 會檢查 ID 是否屬於發送者。
- 手指按下送 `STROKE_START`，移動時每 **30ms** 批次送出 `STROKE_POINTS`，放開送 `STROKE_END`。
- 新加入的 Client 會收到完整快照（`SYNC_BEGIN` … `STROKE` × n … `SYNC_END`）。
- `PaintCanvasView` 每筆一個 `Path`（以中點 quadTo 平滑），圓角筆觸、抗鋸齒、線寬約 6dp。

---

## 通訊協定

文字行協定：UTF-8，每則訊息一行（`\n` 結尾），欄位以 `|` 分隔。定義在 `Protocol.java`。
名稱不可包含 `| , ; :` 及換行，最多 16 個字。`<pts>` = `x,y;x,y;…`（0~1 正規化），`<color>` = `#RRGGBB`。

### Client → Server

| 訊息 | 格式 | 用途 |
|---|---|---|
| JOIN | `JOIN\|<name>` | 連線後第一則訊息，申請加入 |
| STROKE_START | `STROKE_START\|<strokeId>\|<x,y>` | 開始一筆（含第一個點） |
| STROKE_POINTS | `STROKE_POINTS\|<strokeId>\|<pts>` | 每 30ms 批次送出移動的點 |
| STROKE_END | `STROKE_END\|<strokeId>` | 結束一筆 |
| UNDO | `UNDO` | 撤銷自己最近的一筆 |
| DELETE_STROKE | `DELETE_STROKE\|<strokeId>` | 橡皮擦刪除自己的某一筆 |
| CLEAR_MINE | `CLEAR_MINE` | 清除自己所有筆跡 |
| LEAVE | `LEAVE` | 主動離開 |

### Server → Client

| 訊息 | 格式 | 用途 |
|---|---|---|
| JOIN_OK | `JOIN_OK\|<userId>\|<color>\|<serverName>` | 加入成功，告知 ID 與分配的顏色 |
| JOIN_FAIL | `JOIN_FAIL\|NAME_TAKEN` / `INVALID_NAME` / `SERVER_CLOSING` | 加入失敗原因 |
| USERS | `USERS\|uid,name,#hex,ip:port;…` | 在線名單（有變動就廣播） |
| SYNC_BEGIN | `SYNC_BEGIN\|<n>` | 快照開始，共 n 筆 |
| STROKE | `STROKE\|<id>\|<ownerId>\|<color>\|<ended 0/1>\|<pts>` | 快照中的一筆 |
| SYNC_END | `SYNC_END` | 快照結束 |
| STROKE_START | `STROKE_START\|<id>\|<ownerId>\|<color>\|<pts>` | 廣播：有人開始畫一筆 |
| STROKE_POINTS | `STROKE_POINTS\|<id>\|<pts>` | 廣播：追加點 |
| STROKE_END | `STROKE_END\|<id>` | 廣播：一筆結束 |
| REMOVE_STROKE | `REMOVE_STROKE\|<id>` | 移除一筆（撤銷、橡皮擦，或拒絕不合法的筆跡） |
| CLEAR_USER | `CLEAR_USER\|<userId>` | 移除某使用者的所有筆跡（清除、離開、被踢、斷線） |
| CLEAR_ALL | `CLEAR_ALL` | 清除所有筆跡 |
| NOTICE | `NOTICE\|<kind>\|<name>` | 通知；kind = `JOIN` `LEAVE` `DISCONNECT` `KICK` `CLEAR_USER` `CLEAR_ALL` |
| KICKED | `KICKED` | 你被踢出了（之後 Server 關閉連線） |
| SERVER_CLOSE | `SERVER_CLOSE` | Server 即將關閉 |

### 範例流程

```
C→S  JOIN|Alice
S→C  JOIN_OK|u1|#E53935|PaintRoom
S→C  SYNC_BEGIN|0
S→C  SYNC_END
S→*  USERS|u1,Alice,#E53935,10.0.2.16:41234
C→S  STROKE_START|Alice-1|0.2000,0.3000
S→*  STROKE_START|Alice-1|u1|#E53935|0.2000,0.3000
C→S  STROKE_POINTS|Alice-1|0.2100,0.3100;0.2200,0.3300
S→*  STROKE_POINTS|Alice-1|0.2100,0.3100;0.2200,0.3300
C→S  STROKE_END|Alice-1
S→*  STROKE_END|Alice-1
C→S  UNDO
S→*  REMOVE_STROKE|Alice-1
```

---

## 建置

```powershell
.\gradlew.bat :server:assembleDebug :client:assembleDebug
```

APK 輸出位置：
- `server/build/outputs/apk/debug/server-debug.apk`
- `client/build/outputs/apk/debug/client-debug.apk`

---

## Demo 步驟（模擬器）

1. 在 Android Studio 啟動 3 台模擬器。**第一台（emulator-5554）當 Server**，其他當 Client。
2. 安裝 App：在 5554 安裝 `server`，其他模擬器安裝 `client`（在 Android Studio 選擇裝置後 Run，或用 `adb -s <device> install -r <apk>`）。
3. 在專案根目錄用 **PowerShell** 執行：
   ```powershell
   .\scripts\demo_setup.bat
   ```
   腳本會依序：列出裝置 → 用 `emu avd name` 確認 emulator-5554 是哪一台 AVD → `adb -s emulator-5554 forward tcp:6200 tcp:6200` → 顯示 `forward --list` → 暫停。
   （也可以手動執行 `adb -s emulator-5554 forward tcp:6200 tcp:6200`。）
4. emulator-5554：開啟 Paint Server，輸入名稱，按 **START SERVER**。
5. 每台 Client：開啟 Paint Client，輸入不同名稱，IP 用 **10.0.2.2**、Port 用 **6200**，按 CONNECT。
   > 10.0.2.2 是模擬器連到電腦本機的位址；電腦的 6200 已經轉送到 emulator-5554。
6. 開始一起畫圖。

### 用 Python 模擬更多 Client

完成 adb forward 並在 Server 按下 START 後：

```powershell
python scripts\protocol_test.py            # 自動測試（加入、重名、快照、撤銷、擁有者檢查、清除、踢出…）
python scripts\protocol_test.py --hold 60  # Alice / Bob 各畫一筆並保持連線 60 秒，可在 App 上觀察
```

---

## Demo 影片腳本（約 3 分鐘）

| 時間 | 畫面 | 操作與旁白 |
|---|---|---|
| 0:00 | PowerShell | 執行 `.\scripts\demo_setup.bat`，說明 emulator-5554 是 Server，並把 6200 轉送給它 |
| 0:15 | Server 第一頁 | 清空名稱並按 START，展示「請輸入 Server 名稱」錯誤；輸入名稱後按 START SERVER |
| 0:30 | Server 畫布頁 | 指出頂部 IP:Port、運作中狀態、在線 0 人 |
| 0:40 | Client 1 第一頁 | 名稱留空，展示驗證錯誤；輸入 Alice / 10.0.2.2 / 6200 後 CONNECT，顯示 loading 後進入畫布 |
| 1:00 | Client 2 | 也用 Alice 連線，展示「名稱已被使用」；改成 Bob 後成功，Alice 收到「Bob 加入」通知 |
| 1:15 | 兩個 Client | 兩人同時畫畫，展示不同顏色及即時同步；Server 畫面同步顯示 |
| 1:35 | Client 1 | 撤銷最近一筆；切換橡皮擦，擦 Bob 的筆跡沒有反應，擦自己的筆跡才會刪除；清除我的（確認對話框） |
| 2:00 | 新 Client / Python | 中途加入，展示新加入者會看到完整快照 |
| 2:10 | Server 使用者列表 | 打開列表，展示名稱、IP:Port、顏色；清除 Bob 的筆跡；踢出 Bob（確認），Bob 顯示「你已被 Server 踢出」並回到第一頁，其他人收到通知且 Bob 的筆跡消失 |
| 2:35 | Server | 清除所有筆跡（確認）；展開事件紀錄 |
| 2:45 | Client | 按返回離開，Server 和其他人收到離開通知並移除他的筆跡 |
| 2:55 | Server | 按 STOP SERVER，Client 顯示「Server 已關閉」並自動回到第一頁；Server 回到第一頁並可再次 START |

---

## 截圖

位於 `docs/screenshots/`：

| 檔案 | 內容 |
|---|---|
| `server_setup.png` | Server 第一頁 |
| `server_canvas.png` | Server 畫布頁（觀看模式） |
| `server_users.png` | 使用者列表（清除 / 踢出） |
| `server_dark.png` | Server 深色模式與事件紀錄 |
| `client_setup.png` | Client 第一頁 |
| `client_canvas.png` | Client 畫布頁 |
| `client_clear_confirm.png` | 清除我的筆跡確認 |
| `client_kicked.png` | 被踢出後回到第一頁 |
| `client_server_closed.png` | Server 關閉後回到第一頁 |
| `client_dark.png` | Client 深色模式（畫布維持白色） |
