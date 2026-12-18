# 車機啟動器 Car Launcher

獨立的 Android 車機啟動器（不修改 Google Android Auto 原版，圖示與桌布皆自繪）。
本機螢幕獨立啟動、顯示裝置所有已安裝可啟動 App，可設為預設主畫面。

目前版本：4.23（versionCode 45）、package `com.kuo.carlauncher`、
minSdk 29（Android 10）、targetSdk 34、橫向。

## 功能

- 極簡扁平介面、首頁自訂卡片（地圖/媒體/電話/聯絡人/時鐘/最近使用/通知/離線資訊）
- 小工具即時更新（時鐘秒級、媒體/通知/電量事件驅動、定位依速度自適應）
- 所有應用程式：搜尋、排序、隱藏、釘選、資料夾
- 全台灣離線地圖（地圖包使用者下載/匯入、按需載入圖磚）、多包切換、車頭朝上
- 離線算路（BRouter，路網包使用者下載/匯入）、轉彎語音播報
- 離線語音助手（底部助手條）：Whisper 辨識 + Gemma 3 理解、規則優先、
  模型可自訂（下載/匯入）、喚醒詞自訂文字、麥克風強化管線
- 控制中心與通知中心分離頁面、手勢操作、行車模式、設定簡化分類

## 建置

Android Studio 開啟本專案（Gradle / AGP 8.5.2），或使用專案內 `build.sh`
（手動 Android SDK 工具鏈，需自行調整工具路徑）。

注意：二進位函式庫未包含在本儲存庫，需另行取得後放入對應位置：

- `app/libs/brouter-1.7.10-ro.jar`（BRouter，MIT）
- `app/src/main/jniLibs/arm64-v8a/`、`armeabi-v7a/` 下的 `.so`
  （whisper.cpp、llama.cpp/ggml 與自編的 libcarwhisper/libcarllm，原始碼見
  `app/src/main/cpp/`）

地圖包、路網包與語音模型皆由使用者在 App 內下載或匯入，不包含在 APK。

簽章 keystore 與密碼不進版控；release 簽章見 `build-release.sh` 說明。

## 自動建置 APK（GitHub Actions）

push 到 `main` 或在 Actions 頁手動觸發 `Build APK`，會自動：
下載官方 BRouter jar、從固定版本原始碼編譯 whisper.cpp/llama.cpp native
函式庫（NDK）、建置 debug APK 並上傳為 artifact
（`car-launcher-<版本>-debug-apk`，保留 30 天）。

注意：CI 用臨時產生的 debug keystore 簽章，與本機 debug 版簽章不同，
安裝前需先移除舊版（設定請先備份）；正式版仍用本機 release 簽章。
