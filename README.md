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

## 協定測試（Python）

先執行 `adb -s emulator-5554 forward tcp:6200 tcp:6200`（或 `.\scripts\demo_setup.bat`），並在 Server 按下 START SERVER 後：

```powershell
python scripts\protocol_test.py            # 自動測試（加入、重名、快照、撤銷、擁有者檢查、清除、踢出…）
python scripts\protocol_test.py --hold 60  # Alice / Bob 各畫一筆並保持連線 60 秒，可在 App 上觀察
```

---

## 介面截圖

### Server

| Server 第一頁 | Server 畫布頁（觀看模式） | 使用者列表（清除 / 踢出） | Server 深色模式與事件紀錄 |
|---|---|---|---|
| <img src="docs/screenshots/server_setup.png" width="220" alt="Server 第一頁"> | <img src="docs/screenshots/server_canvas.png" width="220" alt="Server 畫布頁（觀看模式）"> | <img src="docs/screenshots/server_users.png" width="220" alt="使用者列表（清除 / 踢出）"> | <img src="docs/screenshots/server_dark.png" width="220" alt="Server 深色模式與事件紀錄"> |

### Client

| Client 第一頁 | Client 畫布頁 | 清除我的筆跡確認 |
|---|---|---|
| <img src="docs/screenshots/client_setup.png" width="220" alt="Client 第一頁"> | <img src="docs/screenshots/client_canvas.png" width="220" alt="Client 畫布頁"> | <img src="docs/screenshots/client_clear_confirm.png" width="220" alt="清除我的筆跡確認"> |

| 被踢出後回到第一頁 | Server 關閉後回到第一頁 | Client 深色模式（畫布維持白色） |
|---|---|---|
| <img src="docs/screenshots/client_kicked.png" width="220" alt="被踢出後回到第一頁"> | <img src="docs/screenshots/client_server_closed.png" width="220" alt="Server 關閉後回到第一頁"> | <img src="docs/screenshots/client_dark.png" width="220" alt="Client 深色模式（畫布維持白色）"> |
