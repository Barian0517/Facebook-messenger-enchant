# Facebook-messenger-enchant

針對 Android **Facebook Messenger (`com.facebook.orca`, 測試版本 `590.0.0.61.199`)** 開發的 LSPosed 模塊，提供**防已讀**、**懸浮窗一鍵已讀**與**全訊息種類防撤回（原生 `🚫` 標記）**功能，支援直接在手機上本機編譯打包。

## 主要功能

- **防已讀 + 應用內懸浮窗一鍵已讀**
  - 攔截 `MailboxSDK.markAsReadThread`（`X.4Z2.A02`）與 `markAsReadThreadWithThreadIdentifier`（`X.AJg.A00`），進入對話不自動發送已讀回條。
  - 在 Messenger 視窗內附著可拖動的「已讀」懸浮按鈕（無需系統懸浮窗權限），單擊立即對當前對話發送已讀，長按開啟控制與防撤回紀錄面板。
- **全訊息種類防撤回（支援一般群組 / 私聊 + 端對端加密 E2EE / TAM）**
  - 透過本地 SQLite 資料庫持久化記錄所有訊息欄位快照（String / Integer / Boolean / Long）。
  - 透過 `ChildResultSetUtils` 將照片、影片、語音、貼圖等媒體附件 `JQLResultSet` 持久化至私有目錄，強制停止重啟 Messenger 後仍可完整還原顯示。
  - 撤回救回的訊息透過 `ChildResultSetUtils.A03`（`X.7Fl`）與 `X.7fm.A04` 以 Messenger 原生回應表情模式掛上 **`🚫`** 標記。
- **模組 App 獨立設定介面 + 跨行程即時同步**
  - 打開模組 App（`MainActivity`）即可切換「防已讀」、「防撤回」、「懸浮按鈕」開關，透過 `ConfigProvider` 即時同步至 Messenger。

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
        ├── ReadReceiptHook.java              # 防已讀與手動重放已讀
        ├── AntiRecallHook.java               # 全訊息類型防撤回與原生 🚫 標記
        ├── MessageDatabaseHelper.java        # 本地 SQLite 訊息持久化
        ├── FloatingOverlayManager.java       # 應用內懸浮窗與紀錄面板
        ├── ConfigProvider.java               # 跨行程設定同步 Provider
        ├── ModuleConfig.java                 # 設定存取封裝
        └── MainActivity.java                 # 模組主介面開關
```

## 使用方式

1. 安裝編譯後的 APK，在 **LSPosed 管理器** 中啟用模塊並勾選 **Messenger (`com.facebook.orca`)**。
2. 強制停止並重新開啟 Messenger 即可生效。
