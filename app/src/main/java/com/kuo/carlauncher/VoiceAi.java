package com.kuo.carlauncher;

import android.app.Activity;
import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 語音助手 AI 理解層（可選功能）。
 *
 * 只有使用者自行啟用、填入自己的 API key 且裝置有網路時才會使用；
 * 送出的內容僅為語音辨識後的文字，不送錄音。API key 以 AndroidKeyStore
 * 的 AES/GCM 金鑰加密後才存入 SharedPreferences，絕不明文保存或寫入 log。
 */
final class VoiceAi {
    private VoiceAi() {}

    interface Callback {
        void onResult(String command, String reply);
        void onError(String message);
    }

    private static final String PREF_ENABLED = "ai_enabled";
    private static final String PREF_ENDPOINT = "ai_endpoint";
    private static final String PREF_MODEL = "ai_model";
    private static final String PREF_KEY_ENC = "ai_key_enc";

    private static final String DEFAULT_ENDPOINT =
            "https://api.openai.com/v1/chat/completions";
    private static final String DEFAULT_MODEL = "gpt-4o-mini";
    private static final String KEY_ALIAS = "car_launcher_ai_key";
    private static final String KEYSTORE_PROVIDER = "AndroidKeyStore";
    private static final String CIPHER_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int GCM_TAG_BITS = 128;

    /** 避免多個執行緒同時建立或使用 KeyStore 金鑰時互相干擾。 */
    private static final Object KEY_LOCK = new Object();

    private static final String SYSTEM_PROMPT =
            "你是車機語音助手。把使用者口語轉成一條可執行指令或簡短回覆，"
            + "只輸出 JSON：{\"command\":\"指令文字或空字串\",\"reply\":\"給使用者的繁中回覆\"}。"
            + "可執行指令格式範例：導航回家、導航去公司、導航到<地點>、播放音樂、暫停、"
            + "下一首、上一首、音量大一點、音量小一點、靜音、打給<聯絡人>、"
            + "開啟<應用程式名稱>、開啟地圖、開啟設定、所有應用程式、回首頁、控制中心、"
            + "通知、亮一點、暗一點、日間模式、夜間模式、開啟行車模式、關閉行車模式、"
            + "現在幾點、今天日期、電量、通知幾則、正在播放什麼、駕駛專注版型、"
            + "媒體優先版型、極簡版型、資訊豐富版型。"
            + "無法對應指令時 command 留空、reply 簡短回答（繁體中文、口語、一兩句）。"
            + "不要輸出 JSON 以外文字。";

    static boolean enabled(Context c) {
        if (c == null) return false;
        try {
            return Prefs.sp(c).getBoolean(PREF_ENABLED, false);
        } catch (Exception e) {
            return false;
        }
    }

    static boolean configured(Context c) {
        return c != null && enabled(c) && hasKey(c) && !endpoint(c).isEmpty();
    }

    static String endpoint(Context c) {
        if (c == null) return DEFAULT_ENDPOINT;
        try {
            // 尚未設定過才用預設值；使用者明確清空時保留空字串，讓 configured() 能判斷未設定。
            if (!Prefs.sp(c).contains(PREF_ENDPOINT)) return DEFAULT_ENDPOINT;
            String value = Prefs.sp(c).getString(PREF_ENDPOINT, DEFAULT_ENDPOINT);
            return value == null ? "" : value.trim();
        } catch (Exception e) {
            return DEFAULT_ENDPOINT;
        }
    }

    static String model(Context c) {
        if (c == null) return DEFAULT_MODEL;
        try {
            String value = Prefs.sp(c).getString(PREF_MODEL, DEFAULT_MODEL);
            if (value == null || value.trim().isEmpty()) return DEFAULT_MODEL;
            return value.trim();
        } catch (Exception e) {
            return DEFAULT_MODEL;
        }
    }

    static boolean hasKey(Context c) {
        return c != null && !loadKey(c).isEmpty();
    }

    /** 儲存 API key；傳入 null 或空字串代表清除。加密失敗時絕不改存明文。 */
    static void saveKey(Context c, String key) {
        if (c == null) return;
        String value = key == null ? "" : key.trim();
        if (value.isEmpty()) {
            try {
                Prefs.sp(c).edit().remove(PREF_KEY_ENC).apply();
            } catch (Exception ignored) {
                // 清除失敗不應讓設定畫面崩潰。
            }
            return;
        }

        synchronized (KEY_LOCK) {
            try {
                Cipher cipher = Cipher.getInstance(CIPHER_TRANSFORMATION);
                cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey());
                byte[] iv = cipher.getIV();
                byte[] cipherBytes = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
                String stored = Base64.encodeToString(iv, Base64.NO_WRAP)
                        + ":" + Base64.encodeToString(cipherBytes, Base64.NO_WRAP);
                Prefs.putString(c, PREF_KEY_ENC, stored);
            } catch (Exception e) {
                // 不保存明文，也不保留可能已被誤認成新 key 的舊密文。
                try {
                    Prefs.sp(c).edit().remove(PREF_KEY_ENC).apply();
                } catch (Exception ignored) {
                    // 同上，儲存失敗只靜默處理，不輸出任何 key 相關資訊。
                }
            }
        }
    }

    /**
     * 在背景執行緒呼叫 OpenAI 相容的 Chat Completions API，
     * 結果一律切回 UI 執行緒交給 callback。
     */
    static void ask(final Activity a, final String userText, final Callback cb) {
        if (cb == null) return;
        if (a == null) {
            cb.onError("AI 語音助手無法啟動，請稍後再試。");
            return;
        }
        final String text = userText == null ? "" : userText.trim();
        if (text.isEmpty()) {
            postError(a, cb, "沒有聽清楚，請再說一次。");
            return;
        }

        final Context appContext = a.getApplicationContext();
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                askInBackground(a, appContext, text, cb);
            }
        }, "VoiceAiAsk");
        thread.setDaemon(true);
        try {
            thread.start();
        } catch (Exception e) {
            postError(a, cb, "AI 語音助手無法啟動，請稍後再試。");
        }
    }

    private static void askInBackground(Activity a, Context c, String userText, Callback cb) {
        HttpURLConnection conn = null;
        try {
            if (!enabled(c)) {
                postError(a, cb, "AI 語音助手尚未啟用，請先到設定開啟。");
                return;
            }

            String endpoint = endpoint(c);
            String key = loadKey(c);
            if (endpoint.isEmpty() || key.isEmpty()) {
                postError(a, cb, "AI 語音助手尚未設定完成，請檢查 API key 與 endpoint。");
                return;
            }

            JSONObject body = new JSONObject();
            body.put("model", model(c));
            body.put("temperature", 0.2);

            JSONArray messages = new JSONArray();
            JSONObject system = new JSONObject();
            system.put("role", "system");
            system.put("content", SYSTEM_PROMPT);
            messages.put(system);

            JSONObject user = new JSONObject();
            user.put("role", "user");
            user.put("content", userText);
            messages.put(user);
            body.put("messages", messages);

            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);

            conn = (HttpURLConnection) new URL(endpoint).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(20000);
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + key);
            conn.setFixedLengthStreamingMode(payload.length);

            OutputStream out = conn.getOutputStream();
            try {
                out.write(payload);
                out.flush();
            } finally {
                out.close();
            }

            int status = conn.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                // 只讀掉錯誤回應以釋放連線，不把伺服器內容（更不含 key）顯示給使用者。
                readFully(conn.getErrorStream());
                postError(a, cb, httpErrorMessage(status));
                return;
            }

            String response = readFully(conn.getInputStream());
            parseAndDeliver(a, cb, response);
        } catch (SocketTimeoutException e) {
            postError(a, cb, "AI 連線逾時，請檢查網路後再試。");
        } catch (UnknownHostException | ConnectException e) {
            postError(a, cb, "無法連上 AI 服務，請檢查網路後再試。");
        } catch (Exception e) {
            // 例外訊息可能含 endpoint 等細節，一律改用不含敏感資訊的繁中提示。
            postError(a, cb, "AI 語音助手暫時無法使用，請檢查網路與設定後再試。");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void parseAndDeliver(Activity a, Callback cb, String response) {
        try {
            JSONObject root = new JSONObject(response == null ? "" : response);
            JSONArray choices = root.optJSONArray("choices");
            JSONObject first = choices == null ? null : choices.optJSONObject(0);
            JSONObject message = first == null ? null : first.optJSONObject("message");
            String content = message == null ? "" : message.optString("content", "");
            if (content == null) content = "";
            content = content.trim();

            if (content.isEmpty()) {
                postError(a, cb, "AI 沒有回覆，請再說一次。");
                return;
            }

            String jsonText = stripCodeFence(content);
            JSONObject parsed = tryParseObject(jsonText);
            if (parsed == null) {
                // 少數相容服務可能在 JSON 前後多加文字，嘗試擷取最外層物件再解析一次。
                int start = jsonText.indexOf('{');
                int end = jsonText.lastIndexOf('}');
                if (start >= 0 && end > start) {
                    parsed = tryParseObject(jsonText.substring(start, end + 1));
                }
            }

            if (parsed == null) {
                // 模型直接用自然語言回答時，整段當回覆，不執行任何指令。
                postResult(a, cb, "", content.length() > 500
                        ? content.substring(0, 500) : content);
                return;
            }

            String command = parsed.optString("command", "");
            String reply = parsed.optString("reply", "");
            command = command == null ? "" : command.trim();
            reply = reply == null ? "" : reply.trim();
            // 比照 VoiceLlm 截斷：超長 reply 進 TTS 會朗讀失敗，
            // 超長 command 不可進正規化與比對。
            if (command.length() > 100) command = command.substring(0, 100);
            if (reply.length() > 500) reply = reply.substring(0, 500);

            if (command.isEmpty() && reply.isEmpty()) {
                postError(a, cb, "AI 沒有回覆，請再說一次。");
                return;
            }
            postResult(a, cb, command, reply);
        } catch (Exception e) {
            postError(a, cb, "AI 回覆格式無法解析，請再說一次。");
        }
    }

    private static JSONObject tryParseObject(String text) {
        try {
            return new JSONObject(text);
        } catch (Exception e) {
            return null;
        }
    }

    /** 去掉模型可能包上的 ```json ... ``` 或 ``` ... ``` 圍欄。 */
    private static String stripCodeFence(String content) {
        String text = content == null ? "" : content.trim();
        if (!text.startsWith("```")) return text;

        int firstNewline = text.indexOf('\n');
        if (firstNewline < 0) return text;
        text = text.substring(firstNewline + 1).trim();
        if (text.endsWith("```")) {
            text = text.substring(0, text.length() - 3).trim();
        }
        return text;
    }

    private static String httpErrorMessage(int status) {
        if (status == 401 || status == 403) {
            return "AI API key 無效或沒有使用權限，請檢查設定。";
        }
        if (status == 404) {
            return "找不到 AI 服務或模型，請檢查 endpoint 與模型設定。";
        }
        if (status == 429) {
            return "AI 請求太頻繁或額度不足，請稍後再試。";
        }
        if (status >= 500) {
            return "AI 服務暫時異常，請稍後再試。";
        }
        return "AI 請求失敗（HTTP " + status + "），請檢查設定後再試。";
    }

    private static String readFully(InputStream input) {
        if (input == null) return "";
        StringBuilder sb = new StringBuilder();
        BufferedReader reader = null;
        // 總截止時間 + 大小上限：慢速串流不可無限拖住，異常端點不可吃光
        // 記憶體。逐 chunk 讀取並逐 chunk 檢查——readLine 遇到無換行的
        // 超大行會在檢查前就無上限膨脹，繞過上限。超限回空字串走格式錯誤。
        long deadline = System.currentTimeMillis() + 30000L;
        try {
            reader = new BufferedReader(
                    new InputStreamReader(input, StandardCharsets.UTF_8));
            char[] chunk = new char[4096];
            int n;
            while ((n = reader.read(chunk)) > 0) {
                if (System.currentTimeMillis() > deadline
                        || sb.length() + n > 256 * 1024) {
                    return "";
                }
                sb.append(chunk, 0, n);
            }
        } catch (Exception ignored) {
            // 讀取失敗交由上層以空回應／格式錯誤處理，避免遮蔽原始 HTTP 狀態。
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (Exception ignored) {
                    // 關閉失敗不影響已讀到的內容。
                }
            }
        }
        return sb.toString();
    }

    /** 解密已儲存的 key；任何失敗都回空字串，絕不崩潰也不輸出 key。 */
    private static String loadKey(Context c) {
        if (c == null) return "";
        synchronized (KEY_LOCK) {
            try {
                String stored = Prefs.sp(c).getString(PREF_KEY_ENC, "");
                if (stored == null || stored.trim().isEmpty()) return "";

                int separator = stored.indexOf(':');
                if (separator <= 0 || separator >= stored.length() - 1) return "";

                byte[] iv = Base64.decode(stored.substring(0, separator), Base64.NO_WRAP);
                byte[] cipherBytes = Base64.decode(
                        stored.substring(separator + 1), Base64.NO_WRAP);

                Cipher cipher = Cipher.getInstance(CIPHER_TRANSFORMATION);
                cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(),
                        new GCMParameterSpec(GCM_TAG_BITS, iv));
                byte[] plain = cipher.doFinal(cipherBytes);
                return new String(plain, StandardCharsets.UTF_8).trim();
            } catch (Exception e) {
                return "";
            }
        }
    }

    private static SecretKey getOrCreateSecretKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER);
        keyStore.load(null);

        if (keyStore.containsAlias(KEY_ALIAS)) {
            KeyStore.Entry entry = keyStore.getEntry(KEY_ALIAS, null);
            if (entry instanceof KeyStore.SecretKeyEntry) {
                return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
            }
            // 同名但型別不符的舊項目無法使用，移除後重新建立。
            keyStore.deleteEntry(KEY_ALIAS);
        }

        KeyGenerator generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER);
        KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build();
        generator.init(spec);
        return generator.generateKey();
    }

    private static void postResult(final Activity a, final Callback cb,
                                   final String command, final String reply) {
        if (a == null || cb == null) return;
        a.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (a.isFinishing() || a.isDestroyed()) return;
                cb.onResult(command == null ? "" : command,
                        reply == null ? "" : reply);
            }
        });
    }

    private static void postError(final Activity a, final Callback cb,
                                  final String message) {
        if (a == null || cb == null) return;
        a.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (a.isFinishing() || a.isDestroyed()) return;
                cb.onError(message == null || message.isEmpty()
                        ? "AI 語音助手暫時無法使用，請稍後再試。" : message);
            }
        });
    }
}
