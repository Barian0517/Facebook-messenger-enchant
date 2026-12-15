# Facebook-messenger-enchant

針對 Android **Facebook Messenger (`com.facebook.orca`)** 開發的 LSPosed 模塊，提供**防已讀**、**懸浮窗一鍵已讀**、**全訊息種類本機持久化防撤回（原生 `🚫` 標記）**、**限時相片永久可看**與**純 Java 跨版本自動混淆分析**，支援直接在手機上本機編譯打包。

## 主要功能

- **防已讀 + 應用內懸浮窗一鍵已讀**
  - 攔截 `MailboxSDK.markAsReadThread` 與 `markAsReadThreadWithThreadIdentifier`（支援一般對話與端對端加密 E2EE / TAM）。
  - 在 Messenger 視窗內附著可拖動的「已讀」懸浮按鈕（無需系統懸浮窗權限），單擊立即對當前對話發送已讀，長按開啟控制面板與防撤回紀錄。
- **全訊息種類防撤回 + 本機持久化 + 原生 `🚫` 標記**
  - 支援 **一般群組 / 私聊（Open）** 與 **端對端加密（E2EE / TAM）**，涵蓋**文字、表情符號、貼圖、相片、語音、影片**。
  - 所有訊息欄位快照（String / Integer / Boolean / Long）持久化存於本地 SQLite 資料庫；媒體附件（`ChildResultSetUtils`）與遠端 CDN 媒體檔案（圖片、貼圖、語音、影片）自動背景快取至本機並改寫為 `file://`，強制停止重開也不消失、不轉圈圈。
  - 撤回救回的訊息透過 `ChildResultSetUtils` 與 `MessageReactions` 以 Messenger 原生回應表情模式掛上 **`🚫`** 標記（內建純 Java 預設範本合成，全新手機與應用分身 999 皆可開箱即用）。
- **保存限時相片（解除閱後即焚）**
  - 攔截 `sendVisualMessageOpened`（TAM/E2EE）與 `UpdateEphemeralMediaStateRemoteDataSource`（Open），並鎖定觀看狀態欄位，點開限時相片後不會被標記為已查看，可反覆觀看。
- **純 Java 跨版本自動分析（零 `.so` 依賴）**
  - `DexResolver`：依版本指紋快取（首次掃描約 0.6 秒，後續 0ms），透過穩定字串與呼叫圖錨點自動解析混淆後的類別與方法名稱。
  - `MessageListSchema`：保留 590 高速預設路徑，若未來 Messenger 更新導致 `OrcaTempMessageList` 欄位數變動時自動推斷新欄位偏移。
- **模組 App 獨立設定介面 + 跨行程即時同步**
  - 開啟模組 App（`MainActivity`）即可切換「防已讀」、「防撤回」、「保存限時相片」、「懸浮按鈕」開關，透過 `ConfigProvider` 即時同步至 Messenger。

## 專案結構

```text
.
├── build.sh                                  # 本機編譯、D8 打包、zipalign 與簽名腳本
└── module/
    ├── AndroidManifest.xml                   # LSPosed 模塊宣告與 ConfigProvider
    ├── assets/xposed_init                    # Xposed 入口類別宣告
    ├── res/values/arrays.xml                 # 作用域 (com.facebook.orca)
    └── src/com/antigravity/messengerhook/
        ├── MainHook.java                     # LSPosed 入口
        ├── DexResolver.java                  # 純 Java 跨版本 DEX 混淆自動分析引擎
        ├── ReadReceiptHook.java              # 防已讀與手動重放已讀
        ├── AntiRecallHook.java               # 全訊息類型防撤回、媒體落地快取、限時相片保存與原生 🚫 標記
        ├── MessageDatabaseHelper.java        # 本地 SQLite 訊息持久化
        ├── FloatingOverlayManager.java       # 應用內懸浮窗與紀錄面板
        ├── ConfigProvider.java               # 跨行程設定同步 Provider
        ├── ModuleConfig.java                 # 設定存取封裝
        └── MainActivity.java                 # 模組主介面開關
```

## 使用方式

1. 安裝編譯後的 APK（如需應用分身可使用 `pm install --user 999`）。
2. 在 **LSPosed 管理器** 中啟用模塊並勾選 **Messenger (`com.facebook.orca`)**。
3. 強制停止並重新開啟 Messenger 即可生效。
