# OpenCode 用量小工具

給 Android 桌面用的原生 Kotlin App Widget，顯示 **OpenCode Go** 的：

- 左半邊：5 小時、每週、每月限額的剩餘百分比、進度條、重置倒數
- 右半邊：本月累計成本（USD）、請求數、Tokens（含 input、output、cache read/write）
- 底部：最後更新時間；失敗時顯示原因，有快取資料時仍保留上次的數字

目前只包含 OpenCode；GitHub Copilot、Claude、Grok Build 之後再接。

## 需求

- Android 8.0 以上（`minSdk 26`）
- OpenCode Go / Go Plus / Go Teams 訂閱
- OpenCode **Personal API key**（`oc_sk_...`）
  - 到 <https://opencode.ai/console> → 帳號選單的 **API keys** → **Create API key**
  - 要同時顯示額度與成本/請求/Tokens 統計，權限請選 **Read only**（或 **Full access**）；只選 **Models only** 只會顯示額度，右半邊會提示需要 Read only
  - 期限可選 **Never**，否則 key 過期後要回來重新貼一次

## 安裝

已建好的 APK 在：

```text
app/build/outputs/apk/debug/app-debug.apk
```

用 USB 安裝：

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

或把 APK 傳到平板後直接點開安裝（需允許「安裝未知的應用程式」）。

## 在 OPPO Pad Mini 上使用

1. 先打開 App「OpenCode 用量」，貼上 API key，按「儲存並更新」。
2. 長按桌面空白處 → **小工具**（ColorOS 也可能叫「卡片」）→ 找到 **OpenCode 用量** → 拖到桌面。
3. Widget 上的按鈕：
   - **更新**：立刻抓一次用量
   - **設定**：回到 App 改 key 或清除 key
   - 點卡片其他空白處也會立刻更新

Widget 可自行調整大小；最低需求 250×170dp。

## 自動更新

- 系統 Widget 更新：每 30 分鐘（`updatePeriodMillis`）
- App 內建的 `AlarmManager`：每 15 分鐘重新抓一次，順便重算重置倒數
- 裝置進入深度睡眠時，Android 會把這些更新延後；解鎖後或按「更新」就會拿到最新數字

## 資料與隱私

- 只連 OpenCode 的兩個端點，帶 `Authorization: Bearer <你的 key>`：
  - `https://opencode.ai/inference/go/v1/usage`：5 小時 / 每週 / 每月額度
  - `https://opencode.ai/console/api/v2/usage/export?range=90d`：取回 CSV 後加總本月（依 UTC 日）的 cost、requests、tokens
- API key 與最後一次用量存在 App 的私人 `SharedPreferences`（`MODE_PRIVATE`），已關閉備份（`allowBackup=false`）
- key 不會被寫進 log，也不會被打包進 APK
- 完全沒有第三方執行期函式庫；只用 Android SDK、Kotlin 標準庫與平台內建 `org.json`

## 開發

需要 JDK 17+ 與 Android SDK（`platforms;android-35`、`build-tools;35.0.0`）。`local.properties` 的 `sdk.dir` 指向你的 SDK。

```bash
./gradlew testDebugUnitTest
./gradlew assembleDebug
```

專案結構：

```text
app/src/main/java/dev/opencode/usagewidget/
  Usage.kt             資料模型、JSON 解析、倒數/更新時間格式化
  UsageRepository.kt   SharedPreferences 存取與用量 API 呼叫
  UsageWidgetProvider.kt  Widget 更新、RemoteViews、排程
  ConfigActivity.kt    API key 設定畫面
app/src/main/res/
  layout/widget_usage.xml
  layout/activity_config.xml
  xml/usage_widget_info.xml
```

## 已知限制

- 只支援 OpenCode Go 訂閱的用量端點；OpenCode Zen 的 PAYG 餘額不在範圍內
- 額度端點只回百分比，所以左半邊顯示百分比
- 成本/請求/Tokens 是「日曆月」的累計（依 CSV 的 UTC 日期），和每月額度的帳單週期（例如每月 27 日重置）不一定完全對齊
- Tokens 是 input + output + cache read + cache write（5m/1h）的總和
- 倒數以最後一次更新時間計算，睡眠期間可能不是即時精確
- `app-debug.apk` 是 debug 簽章，只適合自己 sideload
