package com.kuo.carlauncher;

import android.app.Activity;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.SSLException;

/**
 * 更新檢查與匯入 APK 更新（4.21，4.22 強化）。
 * 車機通常沒網路：無網路或未填來源時誠實顯示，不假裝檢查成功。
 * 更新來源由使用者填寫（回傳含 versionCode/versionName 的 JSON 或文字），
 * 只接受 https（含轉址後），非 2xx 回應不解析內容，避免 404 頁誤判。
 */
final class UpdateManager {
    private UpdateManager() {}

    /** 帶中文訊息的更新錯誤，直接顯示給使用者。 */
    private static final class UpdateException extends Exception {
        UpdateException(String msg) { super(msg); }
    }

    static void check(Activity a) {
        String url = Prefs.updateUrl(a).trim();
        if (url.isEmpty()) {
            CarUi.toast(a, "尚未填寫更新來源網址，請先在下方填寫");
            return;
        }
        if (!url.regionMatches(true, 0, "https://", 0, 8)) {
            CarUi.toast(a, "更新來源需使用 https 網址，請修改後再檢查");
            return;
        }
        if (!hasNetwork(a)) {
            CarUi.toast(a, "目前沒有網路，無法檢查更新");
            return;
        }
        CarUi.toast(a, "正在檢查更新…");
        final android.content.Context appCtx = a.getApplicationContext();
        new Thread(() -> {
            String msg;
            try {
                String body = fetch(url);
                Integer remoteCode = extractInt(body, "versionCode");
                String remoteName = extractString(body, "versionName");
                int localCode = 0;
                String localName = "";
                try {
                    android.content.pm.PackageInfo pi = appCtx.getPackageManager()
                            .getPackageInfo(appCtx.getPackageName(), 0);
                    localCode = (int) pi.getLongVersionCode();
                    localName = pi.versionName == null ? "" : pi.versionName;
                } catch (Exception ignored) {}
                if (remoteCode == null) {
                    msg = "更新來源沒有版本資訊（需含 versionCode）";
                } else if (remoteCode > localCode) {
                    msg = "有新版本 " + (remoteName == null ? "" : remoteName)
                            + "（" + remoteCode + "），目前 " + localName
                            + "（" + localCode + "）。下載 APK 後用「匯入 APK 更新」安裝";
                } else {
                    msg = "已是最新版本 " + localName + "（" + localCode + "）";
                }
            } catch (UpdateException e) {
                msg = e.getMessage();
            } catch (UnknownHostException e) {
                msg = "無法連線到更新來源，請確認網路與網址";
            } catch (SocketTimeoutException e) {
                msg = "連線逾時，請確認網路後再試";
            } catch (SSLException e) {
                msg = "安全連線失敗，更新來源憑證可能有問題";
            } catch (Exception e) {
                msg = "檢查更新失敗，請確認網路與更新來源網址";
            }
            final String m = msg;
            a.runOnUiThread(() -> {
                if (!a.isFinishing() && !a.isDestroyed()) {
                    android.widget.Toast.makeText(appCtx, m,
                            android.widget.Toast.LENGTH_LONG).show();
                }
            });
        }).start();
    }

    private static boolean hasNetwork(Activity a) {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    a.getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network n = cm.getActiveNetwork();
            if (n == null) return false;
            NetworkCapabilities cap = cm.getNetworkCapabilities(n);
            return cap != null && cap.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception e) { return false; }
    }

    /**
     * 抓更新資訊：只接受 https，手動跟隨轉址（最多 5 次）且轉址後
     * 仍須為 https（跨協定降級拒絕）；非 2xx 直接報錯不解析內容，
     * 避免 404 錯誤頁裡的 versionCode 字樣被誤判成有新版。
     */
    private static String fetch(String url) throws Exception {
        String current = url;
        for (int hop = 0; hop <= 5; hop++) {
            URL u = new URL(current);
            if (!"https".equalsIgnoreCase(u.getProtocol())) {
                throw new UpdateException("更新來源需使用 https 網址，請修改後再檢查");
            }
            HttpURLConnection conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", "CarLauncher");
            try {
                int code = conn.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.trim().isEmpty()) {
                        throw new UpdateException(
                                "更新來源轉址異常（HTTP " + code + "），請確認網址");
                    }
                    URL next = new URL(u, loc.trim());
                    if (!"https".equalsIgnoreCase(next.getProtocol())) {
                        throw new UpdateException(
                                "更新來源轉址到非 https 網址，已拒絕，請確認來源");
                    }
                    current = next.toString();
                    continue;
                }
                if (code < 200 || code >= 300) {
                    throw new UpdateException(
                            "更新來源回應錯誤（HTTP " + code + "），請確認網址");
                }
                try (InputStream in = conn.getInputStream();
                     BufferedReader br = new BufferedReader(
                             new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    StringBuilder sb = new StringBuilder();
                    char[] buf = new char[4096];
                    int n;
                    while ((n = br.read(buf)) > 0) {
                        sb.append(buf, 0, n);
                        if (sb.length() > 256 * 1024) break;
                    }
                    return sb.toString();
                }
            } finally { conn.disconnect(); }
        }
        throw new UpdateException("更新來源轉址次數過多，請確認網址");
    }

    private static Integer extractInt(String body, String key) {
        Matcher m = Pattern.compile(
                "\"?" + key + "\"?\\s*[:=]\\s*\"?(\\d{1,10})").matcher(body);
        if (m.find()) {
            try { return Integer.parseInt(m.group(1)); } catch (Exception ignored) {}
        }
        return null;
    }

    private static String extractString(String body, String key) {
        Matcher m = Pattern.compile(
                "\"" + key + "\"\\s*:\\s*\"([^\"]+)\"").matcher(body);
        return m.find() ? m.group(1) : null;
    }

    /**
     * 匯入 APK 更新：先確認「安裝未知應用程式」授權，再驗證檔案
     * 確實是本 App 的新版（套件名相同、versionCode 較大），
     * 才交給系統安裝程式；簽章不同會被系統拒絕覆蓋，需重裝。
     */
    static void installApk(Activity a, Uri uri) {
        if (!a.getPackageManager().canRequestPackageInstalls()) {
            CarUi.toast(a, "尚未授權安裝，請在開啟的設定頁允許後再匯入一次");
            try {
                Intent i = new Intent(
                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + a.getPackageName()));
                a.startActivity(i);
            } catch (Exception e) {
                CarUi.toast(a, "無法開啟安裝授權設定，請到系統設定手動允許");
            }
            return;
        }
        CarUi.toast(a, "正在驗證 APK…");
        final android.content.Context appCtx = a.getApplicationContext();
        new Thread(() -> {
            String err = verifyApk(appCtx, uri);
            a.runOnUiThread(() -> {
                if (a.isFinishing() || a.isDestroyed()) return;
                if (err != null) {
                    android.widget.Toast.makeText(appCtx, err,
                            android.widget.Toast.LENGTH_LONG).show();
                    return;
                }
                try {
                    Intent i = new Intent(Intent.ACTION_VIEW);
                    i.setDataAndType(uri,
                            "application/vnd.android.package-archive");
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_ACTIVITY_NEW_TASK);
                    a.startActivity(i);
                } catch (Exception e) {
                    CarUi.toast(a, "無法開啟安裝程式，請確認檔案是 APK");
                }
            });
        }).start();
    }

    /**
     * 把選到的檔案複製到快取後以 getPackageArchiveInfo 驗證：
     * 套件名須與本 App 相同、versionCode 須大於目前版本。
     * 回傳 null 表示通過，否則為中文錯誤訊息。
     */
    private static String verifyApk(android.content.Context ctx, Uri uri) {
        File tmp = null;
        try {
            tmp = File.createTempFile("update-check", ".apk", ctx.getCacheDir());
            long total = 0;
            try (InputStream in = ctx.getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(tmp)) {
                if (in == null) return "無法讀取選擇的檔案，請重新選擇";
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > 512L * 1024 * 1024) {
                        return "檔案過大，不像本 App 的安裝檔，已取消";
                    }
                    out.write(buf, 0, n);
                }
            }
            android.content.pm.PackageInfo archive = ctx.getPackageManager()
                    .getPackageArchiveInfo(tmp.getAbsolutePath(), 0);
            if (archive == null) {
                return "無法辨識此檔案，可能不是有效的 APK，已取消安裝";
            }
            if (!ctx.getPackageName().equals(archive.packageName)) {
                return "此 APK 不是本 App（" + archive.packageName
                        + "），已取消安裝，避免誤裝";
            }
            long archiveCode = archive.getLongVersionCode();
            long localCode = 0;
            try {
                localCode = ctx.getPackageManager()
                        .getPackageInfo(ctx.getPackageName(), 0)
                        .getLongVersionCode();
            } catch (Exception ignored) {}
            if (archiveCode < localCode) {
                return "此 APK 版本（" + archiveCode + "）比目前（" + localCode
                        + "）舊，不降版安裝";
            }
            if (archiveCode == localCode) {
                return "此 APK 與目前版本相同（" + localCode + "），不需安裝";
            }
            return null;
        } catch (IOException e) {
            return "讀取 APK 失敗，請重新選擇檔案";
        } catch (Exception e) {
            return "驗證 APK 失敗，請確認檔案完整後再試";
        } finally {
            if (tmp != null) tmp.delete();
        }
    }
}
