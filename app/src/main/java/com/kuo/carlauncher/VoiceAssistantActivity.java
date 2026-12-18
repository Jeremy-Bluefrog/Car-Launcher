package com.kuo.carlauncher;

import android.Manifest;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Locale;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 離線語音助手底部條：不再彈出全螢幕頁，視窗只佔螢幕最底部
 * （taskbar 區域向上延伸），上方主畫面保持可見、可操作。
 * 車機沒有網路，辨識走裝置上的離線語音服務（EXTRA_PREFER_OFFLINE），
 * 結果以 TTS 朗讀。裝置若沒有辨識服務，誠實說明並降級為點按
 * 指令範例，不假裝能聽。
 *
 * 視窗語意：gravity=BOTTOM、寬 match_parent、高固定 dp（收起
 * 224dp／行車 260dp，展開見 expandedHeightDp）、背景透明、
 * dimAmount=0、FLAG_NOT_TOUCH_MODAL（條外觸控穿透到主畫面）+
 * FLAG_WATCH_OUTSIDE_TOUCH（條外第一下觸控以 ACTION_OUTSIDE 通知
 * 本頁收起助手；該次觸控同時照常送達主畫面，不攔截）。
 * 前提是 manifest theme 為 translucent（windowIsTranslucent=true、
 * windowBackground 透明），否則底層主畫面不會被繪製。
 */
public class VoiceAssistantActivity extends Activity {
    private static final int REQ_RECORD_AUDIO = 4101;

    private final Handler handler = new Handler(Looper.getMainLooper());

    private boolean driving;
    private boolean recognitionAvailable;
    private boolean modelInstalled;
    private VoiceModel.Session modelSession;
    private TextView modeText;
    private boolean listening;
    private boolean processing;
    private boolean suppressError;
    private boolean autoStartDone;
    private boolean destroyed;
    /** 理解世代：新指令/離頁/重新聆聽遞增，舊 離線理解/AI 結果回來直接丟棄，
     *  不可遲到執行（跳頁/撥號）或與新指令順序顛倒。 */
    private int understandGen;
    /** 模型本輪失敗後改走裝置辨識一次（下次手動點麥克風再試模型）。 */
    private boolean useDeviceOnce;

    private SpeechRecognizer recognizer;
    private boolean deviceActive; // 裝置辨識進行中（模型降級後 modelSession 殘留不可擋停止）
    private TextToSpeech tts;
    private boolean ttsReady;
    private boolean ttsLangUnsupported;
    private boolean ttsInitFailed;
    private boolean ttsInitializing;
    private int ttsGen;
    private String pendingSpeech;
    private String pendingSpeechUtteranceId;
    private int utteranceSeq;
    /** 跳頁後待朗讀完成才 finish 的狀態（與 understandGen 分開：
     *  跳頁造成的 onPause 會遞增 understandGen，但不可取消待 finish；
     *  使用者返回本頁／新指令／返回鍵才取消，避免遲到把人踢走）。 */
    private boolean pendingFinish;
    private int pendingFinishGen;
    private String pendingFinishUtteranceId;
    private Runnable pendingFinishTimeout;
    /** 日夜／行車切換後待朗讀完成才 recreate 的狀態（與 pendingFinish 同理：
     *  立即 recreate 會讓 onDestroy 的 TTS shutdown 截斷該句朗讀；
     *  使用者新指令／點麥克風／返回鍵取消，改由下一次結果或返回本頁時
     *  以外觀快照比對補上 recreate，不會永久停在舊色票／尺寸）。 */
    private boolean pendingRecreate;
    private int pendingRecreateGen;
    private String pendingRecreateUtteranceId;
    private Runnable pendingRecreateTimeout;
    /** 多輪追問待自動聆聽：等結果朗讀 onDone/onStop 才開麥，
     *  不錄到助手自己的朗讀；逾時兜底，避免 TTS 回呼遺失就卡住。 */
    private boolean pendingFollowUp;
    private int pendingFollowUpGen;
    private int pendingFollowUpUnderstandGen;
    private String pendingFollowUpUtteranceId;
    private Runnable pendingFollowUpTimeout;
    /** 建置當下的日夜與外觀快照（行車狀態即 driving 欄位）：
     *  與目前值不同代表整頁色票／尺寸／taskbar 已過期。 */
    private boolean builtNight;
    private String builtAppearance = "";

    // 狀態機：待機/聆聽中/理解中/執行中/完成/錯誤，標籤與顏色分明。
    private static final int STATE_IDLE = 0;
    private static final int STATE_LISTENING = 1;
    private static final int STATE_UNDERSTANDING = 2;
    private static final int STATE_EXECUTING = 3;
    private static final int STATE_DONE = 4;
    private static final int STATE_ERROR = 5;
    private int currentState = STATE_IDLE;
    private boolean lastOutcomeSuccess = true;
    private String lastCommand;
    /** 本輪對話紀錄 [role("u"/"a"), text]，最多 20 則。 */
    private final ArrayList<String[]> history = new ArrayList<>();
    private TextView titleText;
    private TextView statusPill;
    private TextView retryButton;
    private ScrollView historyScroll;
    private LinearLayout historyCol;
    private LinearLayout frequentRow;
    private LinearLayout categoryRow;
    private LinearLayout groupSelectorRow;
    private int selectedGroup; // 0導航 1媒體 2系統 3查詢
    private TextView statusText;
    private TextView noteText;
    private TextView heardText;
    private TextView resultText;
    private FrameLayout micButton;
    private ImageView micIcon;
    private WaveformView waveform;
    // 底部條版面狀態：展開面板（紀錄+chips）預設收起，不遮主畫面卡片；
    // 行車模式永遠收起。fullScreenHeightDp 在 onCreate 視窗縮小前擷取，
    // 展開高度以它為基準，不受本視窗高度影響而遞減。
    private LinearLayout barRoot;
    private LinearLayout expandedPanel;
    private View panelDivider;
    private TextView expandButton;
    private boolean expanded;
    private boolean resumed;
    private boolean exitAnimating;
    private boolean superFinishDone;
    private boolean permissionPending;
    private long createdAtMs;
    private float fullScreenHeightDp;
    private float fullScreenWidthDp;
    private ValueAnimator heightAnimator;
    private final Runnable noteRestoreRunnable = () -> {
        try {
            if (noteText != null) noteText.setVisibility(View.GONE);
            if (modeText != null) modeText.setVisibility(View.VISIBLE);
        } catch (Exception ignored) {}
    };

    private final Runnable autoStartRunnable = () -> {
        try {
            if (!destroyed && !listening) requestListen();
        } catch (Exception ignored) {}
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        createdAtMs = android.os.SystemClock.elapsedRealtime();
        try {
            // 先擷取完整視窗（task）尺寸，之後本視窗縮成底部條，
            // 展開高度計算不可再讀可能已縮小的 configuration。
            fullScreenHeightDp = CarUi.windowHeightDp(this);
            fullScreenWidthDp = CarUi.windowWidthDp(this);
        } catch (Exception ignored) {}
        try {
            driving = CarUi.drivingActive(this);
        } catch (Exception ignored) {
            driving = false;
        }
        try { modelInstalled = VoiceModel.isInstalled(this); }
        catch (Exception e) { modelInstalled = false; }
        try {
            builtNight = CarUi.isNight(this);
            builtAppearance = Prefs.shellAppearanceSnapshot(this);
        } catch (Exception ignored) {
            builtAppearance = "";
        }
        try {
            // 模式順序：離線模型（Vosk）優先，其次裝置內建離線辨識，最後指令清單。
            recognitionAvailable = modelInstalled
                    || SpeechRecognizer.isRecognitionAvailable(this);
        } catch (Exception e) {
            recognitionAvailable = modelInstalled;
        }
        // 對話紀錄：重建/還原走 savedInstanceState（不遺失本輪）；
        // 全新進入只有 voice_keep_history=true 才載入上次保留的紀錄，
        // false（預設）離開即清除，不載入也不留存。
        try {
            if (savedInstanceState != null
                    && savedInstanceState.getString("history_json") != null) {
                loadHistoryJson(savedInstanceState.getString("history_json"));
                lastCommand = savedInstanceState.getString("last_command");
            } else if (keepHistory()) {
                loadHistoryJson(prefString("voice_history_json", ""));
            }
        } catch (Exception ignored) {}
        // 展開狀態：recreate／還原帶回上次狀態；全新進入預設收起，
        // 只有完全不能辨識（指令清單模式）時自動展開，讓 chips
        // 立即可點，不必先找展開鈕。行車模式永遠收起。
        expanded = (!driving && savedInstanceState != null)
                ? savedInstanceState.getBoolean("expanded", false)
                : (!driving && !recognitionAvailable);
        // 底部條視窗必須在 setContentView 前設定；不再套 CarUi.shell
        // （桌布／狀態列／taskbar 由底層主畫面透出，不重複繪製）。
        configureBottomWindow();
        try {
            setContentView(buildContent());
        } catch (Exception e) {
            try {
                setContentView(buildContent());
            } catch (Exception ignored) {}
        }
        try {
            CarUi.applyImmersive(this);
        } catch (Exception ignored) {}
        // 進場：底部滑入（俐落，不誇張）；recreate／還原不重播，
        // 避免日夜／行車切換時整條再滑一次。
        if (savedInstanceState == null && barRoot != null) {
            try {
                barRoot.setTranslationY(CarUi.dp(this, currentWindowHeightDp()));
                barRoot.animate().translationY(0f)
                        .setDuration(driving ? 140 : 240)
                        .setInterpolator(CarUi.EMPHASIZED_DECEL)
                        .start();
            } catch (Exception ignored) {}
        }
        initTts();
        updateMicVisual();
        // recreate（日夜／行車切換、外觀變更）或程序還原後，
        // 把上一句聽到的話與結果帶回來，不因重建而空白。
        if (savedInstanceState != null) {
            try {
                String heard = savedInstanceState.getString("heard_text");
                if (heard != null && !heard.isEmpty() && heardText != null) {
                    heardText.setText(heard);
                }
                String result = savedInstanceState.getString("result_text");
                if (result != null && !result.isEmpty() && resultText != null) {
                    resultText.setText(result);
                    resultText.setTextColor(CarUi.onSurface(this));
                    setState(STATE_DONE, recognitionAvailable
                            ? "點麥克風再說一次"
                            : driving ? "指令清單模式" : "點指令可繼續執行");
                }
            } catch (Exception ignored) {}
        }
        if (!recognitionAvailable) {
            // 底部條狀態文字最多兩行，說明壓短；chips 已自動展開可點。
            setStatus("尚未安裝離線語音模型：到設定 → 語音助手下載"
                    + "（約 25MB），或點上方指令執行", true);
        }
        boolean autoListen = false;
        boolean tokenValid = false;
        try {
            // auto_listen 與行車自動聆聽都只認本 App 內部入口權杖；
            // 外部 ASSIST/explicit intent 只能顯示助手條，即使行車中
            // 也不可自動開麥。內部入口（taskbar/喚醒/設定/首頁）皆
            // 經 CarUi.openVoiceAssistant/openVoice 帶權杖，行為不變。
            tokenValid = getIntent() != null
                    && CarUi.voiceInternalToken().equals(
                            getIntent().getStringExtra("internal_token"));
            autoListen = tokenValid
                    && getIntent().getBooleanExtra("auto_listen", false);
        } catch (Exception ignored) {}
        // savedInstanceState 非空代表 recreate／還原（例如剛用語音開啟
        // 行車模式而重建）：不可因 driving 或 intent 殘留的 auto_listen
        // 自動開麥克風，使用者沒預期它會自己開始聆聽。
        if (savedInstanceState == null
                && tokenValid && (autoListen || driving)
                && recognitionAvailable && !autoStartDone) {
            autoStartDone = true;
            // 等版面與 TTS 就緒再開始，避免進頁瞬間搶麥克風。
            handler.postDelayed(autoStartRunnable, 400);
        }
    }

    private String modeLabel() {
        String base;
        try {
            if (VoiceModel.isInstalled(this)) {
                ModelLibrary.Entry asr = VoiceModel.activeEntry(this);
                base = "Whisper 離線辨識 · " + (asr == null ? "" : asr.displayName()) + " · 不需網路";
            }
            else if (SpeechRecognizer.isRecognitionAvailable(this))
                base = "裝置離線辨識 · 不需網路";
            else base = "指令清單模式 · 到設定下載離線模型";
        } catch (Exception e) { base = "離線辨識 · 不需網路"; }
        try {
            // 理解模式只在真的能辨識時標示；指令清單模式點按走規則，
            // 不標 離線理解/AI 免得假標。離線理解 優先於 AI（與降級鏈一致）。
            boolean canRecognize = VoiceModel.isInstalled(this)
                    || SpeechRecognizer.isRecognitionAvailable(this);
            if (canRecognize && VoiceLlm.isInstalled(this)
                    && VoiceLlm.isSupported()) {
                ModelLibrary.Entry llm = VoiceLlm.activeEntry(this);
                base += " · 離線理解 " + (llm == null ? "" : llm.displayName());
            }
            else if (canRecognize && VoiceAi.configured(this))
                base += " · AI API 理解（聽不懂時）";
        } catch (Exception ignored) {}
        if (driving) base += " · 行車模式";
        return base;
    }

    // ---------- 底部條視窗 ----------

    /** 收起高度：一般 224dp、行車 260dp（字體放大）；螢幕很矮時
     *  上限為全高 72%，不把主畫面完全蓋住。 */
    private int collapsedHeightDp() {
        int spec = driving ? 260 : 224;
        if (fullScreenHeightDp > 0) {
            int cap = Math.round(fullScreenHeightDp * 0.72f);
            spec = Math.min(spec, Math.max(176, cap));
        }
        return spec;
    }

    /**
     * 展開高度：目標約螢幕 45%，但車機橫向全高常只有 480–540dp，
     * 45% 僅 216–243dp，扣掉收起條後紀錄+chips 無處放；故下限
     * 收起+252dp，上限全高 80%（上方至少留 20% 主畫面可見）。
     * 例：全高 540dp→432dp（80%）、720dp→476dp（66%）、
     * 960dp→476dp（約 50%，接近 45% 目標）。
     */
    private int expandedHeightDp() {
        int collapsed = collapsedHeightDp();
        float h = fullScreenHeightDp > 0 ? fullScreenHeightDp : 720f;
        int target = Math.max(Math.round(h * 0.45f), collapsed + 252);
        int cap = Math.max(collapsed + 160, Math.round(h * 0.80f));
        return Math.min(target, cap);
    }

    private int currentWindowHeightDp() {
        return expanded && !driving ? expandedHeightDp() : collapsedHeightDp();
    }

    /**
     * 視窗錨定底部：寬 match_parent、高固定 dp、背景透明、不變暗。
     * FLAG_NOT_TOUCH_MODAL 讓條外觸控穿透到主畫面（保持可操作），
     * FLAG_WATCH_OUTSIDE_TOUCH 讓條外第一下以 ACTION_OUTSIDE 通知
     * 本頁收起（見 onTouchEvent；該次觸控同時送達主畫面，不攔截）。
     * 不加 FLAG_NOT_FOCUSABLE：返回鍵與旋鈕/D-pad 焦點仍歸本頁。
     * windowAnimations=0：進出動畫由 barRoot 位移負責（底部滑入/出），
     * 不疊系統 activity 轉場。theme 仍須 translucent，見類別註解。
     */
    private void configureBottomWindow() {
        try {
            Window w = getWindow();
            if (w == null) return;
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            w.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN);
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            lp.width = WindowManager.LayoutParams.MATCH_PARENT;
            lp.height = CarUi.dp(this, currentWindowHeightDp());
            lp.x = 0;
            lp.y = 0;
            lp.dimAmount = 0f;
            lp.windowAnimations = 0;
            w.setAttributes(lp);
        } catch (Exception ignored) {}
    }

    /** 直接設定視窗高度（展開/收起動畫逐幀呼叫）；底部錨定不變，
     *  高度增加只往上長，主列永遠貼在最底部 taskbar 區域。 */
    private void applyWindowHeightPx(int heightPx) {
        try {
            Window w = getWindow();
            if (w == null) return;
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            lp.width = WindowManager.LayoutParams.MATCH_PARENT;
            lp.height = heightPx;
            lp.dimAmount = 0f;
            w.setAttributes(lp);
        } catch (Exception ignored) {}
    }

    /**
     * 展開/收起紀錄+chips 面板：視窗高度動畫增減，面板在主列上方
     * 長出/縮回（chips 貼著主列、紀錄區伸縮），俐落 220ms。
     * 行車模式不展開（隱藏 chips/紀錄，專心看路）。
     */
    private void setExpanded(boolean value, boolean animate) {
        try {
            if (driving) {
                expanded = false;
                return;
            }
            expanded = value;
            if (expandButton != null) {
                expandButton.setText(expanded ? "收起" : "展開");
                expandButton.setContentDescription(expanded
                        ? "收起對話紀錄與指令" : "展開對話紀錄與指令");
            }
            if (expandedPanel == null) {
                applyWindowHeightPx(CarUi.dp(this, currentWindowHeightDp()));
                return;
            }
            if (heightAnimator != null) {
                heightAnimator.cancel();
                heightAnimator = null;
            }
            int targetPx = CarUi.dp(this, currentWindowHeightDp());
            if (expanded) {
                expandedPanel.setVisibility(View.VISIBLE);
                if (panelDivider != null) panelDivider.setVisibility(View.VISIBLE);
                renderHistory();
                refreshFrequent();
                refreshCategoryChips();
            }
            if (!animate || barRoot == null) {
                if (!expanded) {
                    expandedPanel.setVisibility(View.GONE);
                    if (panelDivider != null) panelDivider.setVisibility(View.GONE);
                }
                applyWindowHeightPx(targetPx);
                return;
            }
            int startPx = getWindow() != null
                    ? getWindow().getAttributes().height : targetPx;
            if (startPx <= 0) startPx = targetPx;
            final ValueAnimator anim = ValueAnimator.ofInt(startPx, targetPx);
            heightAnimator = anim;
            anim.setDuration(220);
            anim.setInterpolator(CarUi.EMPHASIZED_DECEL);
            anim.addUpdateListener(a -> {
                try {
                    applyWindowHeightPx((Integer) a.getAnimatedValue());
                } catch (Exception ignored) {}
            });
            anim.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(android.animation.Animator a) {
                    // 被新動畫取代而 cancel 時也會觸發 onAnimationEnd，
                    // 只有目前動畫能收尾，避免誤藏面板或清掉新動畫參照。
                    if (heightAnimator != anim) return;
                    try {
                        if (!expanded && expandedPanel != null) {
                            expandedPanel.setVisibility(View.GONE);
                            if (panelDivider != null) {
                                panelDivider.setVisibility(View.GONE);
                            }
                        }
                        heightAnimator = null;
                    } catch (Exception ignored) {}
                }
            });
            anim.start();
        } catch (Exception ignored) {}
    }

    // ---------- 版面（底部條） ----------

    /**
     * 根布局只佔底部條：頂部強調色細線 + （展開面板）+ 主列。
     * 條上方完全透明，主畫面透出。主列固定高度貼底，展開時
     * 面板在主列上方長出，主列位置不動。
     */
    private View buildContent() {
        int sidePad = CarUi.dp(this, driving ? 24 : 20);
        barRoot = new LinearLayout(this);
        barRoot.setOrientation(LinearLayout.VERTICAL);
        barRoot.setGravity(Gravity.BOTTOM);
        // 與 taskbar 同色階（tonal 0），視覺上就是 taskbar 區域長高，
        // 不是另彈一個介面；頂線標示助手條邊界。
        barRoot.setBackgroundColor(Color.parseColor(CarUi.tonal(this, 0)));
        View accentStrip = new View(this);
        accentStrip.setBackgroundColor(Color.parseColor(CarUi.accent(this)));
        barRoot.addView(accentStrip, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, CarUi.dp(this, 3)));

        // 展開面板：對話紀錄（可捲、伸縮）+ 常用/分組 chips（貼主列）。
        expandedPanel = new LinearLayout(this);
        expandedPanel.setOrientation(LinearLayout.VERTICAL);
        expandedPanel.setPadding(sidePad, CarUi.dp(this, 10),
                sidePad, CarUi.dp(this, 6));
        expandedPanel.addView(buildHistoryArea(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        View chips = buildChipsArea();
        LinearLayout.LayoutParams chipsLp = matchWrap();
        chipsLp.topMargin = CarUi.dp(this, 10);
        expandedPanel.addView(chips, chipsLp);
        expandedPanel.setVisibility(expanded && !driving
                ? View.VISIBLE : View.GONE);
        barRoot.addView(expandedPanel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        panelDivider = new View(this);
        panelDivider.setBackgroundColor(Color.parseColor(CarUi.hairline(this)));
        panelDivider.setVisibility(expanded && !driving
                ? View.VISIBLE : View.GONE);
        barRoot.addView(panelDivider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, CarUi.dp(this, 1))));

        // 主列：縮小波形/呼吸圓 + 中央文字欄 + 麥克風 + 展開/關閉。
        LinearLayout mainRow = new LinearLayout(this);
        mainRow.setOrientation(LinearLayout.HORIZONTAL);
        mainRow.setGravity(Gravity.CENTER_VERTICAL);
        mainRow.setPadding(sidePad, CarUi.dp(this, 8),
                sidePad, CarUi.dp(this, 10));

        waveform = new WaveformView(this);
        waveform.setColors(CarUi.accentText(this), CarUi.muted(this),
                stateColor(STATE_ERROR), stateColor(STATE_DONE));
        waveform.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        int waveSize = driving ? 80 : 64;
        mainRow.addView(waveform, new LinearLayout.LayoutParams(
                CarUi.dp(this, waveSize), CarUi.dp(this, waveSize)));

        LinearLayout center = buildCenterColumn();
        LinearLayout.LayoutParams centerLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        centerLp.leftMargin = CarUi.dp(this, driving ? 20 : 16);
        centerLp.rightMargin = CarUi.dp(this, driving ? 20 : 16);
        mainRow.addView(center, centerLp);

        micButton = buildMicButton();
        int micSize = driving ? 88 : 72;
        mainRow.addView(micButton, new LinearLayout.LayoutParams(
                CarUi.dp(this, micSize), CarUi.dp(this, micSize)));

        // 右側控制欄：展開/收起（行車隱藏）+ 關閉。
        LinearLayout sideCol = new LinearLayout(this);
        sideCol.setOrientation(LinearLayout.VERTICAL);
        sideCol.setGravity(Gravity.CENTER_HORIZONTAL);
        expandButton = buildExpandButton();
        if (!driving) sideCol.addView(expandButton, wrap());
        View closeButton = buildCloseButton();
        LinearLayout.LayoutParams closeLp = wrap();
        if (!driving) closeLp.topMargin = CarUi.dp(this, 8);
        sideCol.addView(closeButton, closeLp);
        LinearLayout.LayoutParams sideLp = wrap();
        sideLp.leftMargin = CarUi.dp(this, driving ? 16 : 14);
        mainRow.addView(sideCol, sideLp);

        // 主列高度固定 = 收起高度扣頂線，展開/收起時主列不跳動。
        barRoot.addView(mainRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                CarUi.dp(this, collapsedHeightDp() - 3)));
        renderHistory();
        refreshFrequent();
        refreshCategoryChips();
        return barRoot;
    }

    /**
     * 中央文字欄：狀態膠囊+助手名+重試、狀態說明（至多兩行）、
     * 即時辨識（一行）、結果（至多兩行）、模式/提示小字（同槽）。
     * 行車模式字體放大；長文字以省略號截斷，不撐高底部條。
     */
    private LinearLayout buildCenterColumn() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_VERTICAL);
        int gap = CarUi.dp(this, driving ? 4 : 5);

        LinearLayout topLine = new LinearLayout(this);
        topLine.setOrientation(LinearLayout.HORIZONTAL);
        topLine.setGravity(Gravity.CENTER_VERTICAL);
        statusPill = CarUi.text(this, "● 待機", driving ? 18 : 14,
                CarUi.muted(this), true);
        statusPill.setGravity(Gravity.CENTER);
        statusPill.setSingleLine(true);
        statusPill.setBackground(CarUi.flatSurface(this, CarUi.tonal(this, 2), 999));
        statusPill.setPadding(CarUi.dp(this, 14), CarUi.dp(this, driving ? 6 : 5),
                CarUi.dp(this, 14), CarUi.dp(this, driving ? 6 : 5));
        topLine.addView(statusPill, wrap());
        titleText = CarUi.text(this, assistantName(), driving ? 18 : 15,
                CarUi.onSurface(this), true);
        titleText.setSingleLine(true);
        titleText.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleLp = wrap();
        titleLp.leftMargin = CarUi.dp(this, 12);
        topLine.addView(titleText, titleLp);
        // 錯誤重試鈕放頂列（行車隱藏，只留大字結果+朗讀），
        // 出現/消失不改變底部條高度。
        retryButton = CarUi.text(this, "重試", 14, CarUi.onAccent(this), true);
        retryButton.setGravity(Gravity.CENTER);
        retryButton.setFocusable(true);
        retryButton.setContentDescription("重試聆聽或重新執行");
        retryButton.setBackground(CarUi.focusBg(this, CarUi.accent(this), 999));
        retryButton.setPadding(CarUi.dp(this, 18), CarUi.dp(this, 6),
                CarUi.dp(this, 18), CarUi.dp(this, 6));
        retryButton.setVisibility(View.GONE);
        CarUi.attachPress(retryButton);
        retryButton.setOnClickListener(v -> {
            try { onRetryTapped(); } catch (Exception ignored) {}
        });
        LinearLayout.LayoutParams retryLp = wrap();
        retryLp.leftMargin = CarUi.dp(this, 12);
        if (!driving) topLine.addView(retryButton, retryLp);
        col.addView(topLine, matchWrap());

        statusText = CarUi.text(this, "點麥克風說話", driving ? 22 : 17,
                CarUi.muted(this), false);
        statusText.setMaxLines(2);
        statusText.setEllipsize(TextUtils.TruncateAt.END);
        statusText.setMinHeight(CarUi.dp(this, driving ? 30 : 25));
        LinearLayout.LayoutParams statusLp = matchWrap();
        statusLp.topMargin = gap;
        col.addView(statusText, statusLp);

        // 即時辨識：一行大字，長句省略尾端（指令通常短於一行）。
        heardText = CarUi.text(this, "", driving ? 32 : 24,
                CarUi.onSurface(this), true);
        heardText.setSingleLine(true);
        heardText.setEllipsize(TextUtils.TruncateAt.END);
        heardText.setMinHeight(CarUi.dp(this, driving ? 40 : 33));
        LinearLayout.LayoutParams heardLp = matchWrap();
        heardLp.topMargin = gap;
        col.addView(heardText, heardLp);

        resultText = CarUi.text(this,
                recognitionAvailable ? "結果會顯示在這裡" : "點指令後結果顯示在這裡",
                driving ? 24 : 16, CarUi.muted(this), false);
        resultText.setMaxLines(2);
        resultText.setEllipsize(TextUtils.TruncateAt.END);
        resultText.setMinHeight(CarUi.dp(this, driving ? 65 : 47));
        LinearLayout.LayoutParams resultLp = matchWrap();
        resultLp.topMargin = gap;
        col.addView(resultText, resultLp);

        // 模式標示小字與暫時提示（showNote）共用一槽，提示顯示
        // 數秒後自動切回模式標示，不額外佔高。
        FrameLayout modeSlot = new FrameLayout(this);
        modeText = CarUi.text(this, modeLabel(), driving ? 13 : 12,
                CarUi.muted(this), false);
        modeText.setSingleLine(true);
        modeText.setEllipsize(TextUtils.TruncateAt.END);
        modeSlot.addView(modeText, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        noteText = CarUi.text(this, "", 12, CarUi.muted(this), false);
        noteText.setSingleLine(true);
        noteText.setEllipsize(TextUtils.TruncateAt.END);
        noteText.setVisibility(View.GONE);
        modeSlot.addView(noteText, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams modeLp = matchWrap();
        modeLp.topMargin = gap;
        col.addView(modeSlot, modeLp);
        return col;
    }

    private TextView buildExpandButton() {
        TextView btn = CarUi.text(this, expanded ? "收起" : "展開", 14,
                CarUi.onSurface(this), true);
        btn.setGravity(Gravity.CENTER);
        btn.setSingleLine(true);
        btn.setFocusable(true);
        btn.setContentDescription(expanded
                ? "收起對話紀錄與指令" : "展開對話紀錄與指令");
        btn.setBackground(CarUi.focusBg(this, CarUi.tonal(this, 2), 999));
        btn.setPadding(CarUi.dp(this, 16), CarUi.dp(this, 8),
                CarUi.dp(this, 16), CarUi.dp(this, 8));
        CarUi.attachPress(btn);
        btn.setOnClickListener(v -> {
            try { setExpanded(!expanded, true); } catch (Exception ignored) {}
        });
        return btn;
    }

    private void onRetryTapped() {
        if (listening || processing) return;
        if (recognitionAvailable) {
            cancelPendingAfterSpeech();
            stopSpeechQuietly();
            useDeviceOnce = false;
            requestListen();
        } else if (lastCommand != null && !lastCommand.trim().isEmpty()) {
            executeCommand(lastCommand, false);
        }
    }

    private View buildHistoryArea() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.addView(CarUi.text(this, "對話紀錄", 13, CarUi.muted(this), false),
                wrap());
        historyCol = new LinearLayout(this);
        historyCol.setOrientation(LinearLayout.VERTICAL);
        historyCol.setPadding(0, CarUi.dp(this, 6), 0, CarUi.dp(this, 6));
        historyScroll = new ScrollView(this);
        historyScroll.setVerticalScrollBarEnabled(false);
        historyScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        historyScroll.addView(historyCol, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        scrollLp.topMargin = CarUi.dp(this, 6);
        col.addView(historyScroll, scrollLp);
        return col;
    }

    private FrameLayout buildMicButton() {
        FrameLayout btn = new FrameLayout(this);
        btn.setFocusable(true);
        btn.setContentDescription("麥克風，點按開始或停止聆聽");
        micIcon = new ImageView(this);
        micIcon.setImageResource(R.drawable.ic_mic);
        int iconSize = CarUi.dp(this, driving ? 44 : 36);
        FrameLayout.LayoutParams iconLp =
                new FrameLayout.LayoutParams(iconSize, iconSize);
        iconLp.gravity = Gravity.CENTER;
        btn.addView(micIcon, iconLp);
        CarUi.attachPressStrong(btn);
        btn.setOnClickListener(v -> {
            try {
                onMicTapped();
            } catch (Exception ignored) {}
        });
        return btn;
    }

    private View buildCloseButton() {
        FrameLayout btn = new FrameLayout(this);
        btn.setFocusable(true);
        btn.setContentDescription("關閉語音助手");
        btn.setBackground(CarUi.focusBg(this, CarUi.tonal(this, 2), 999));
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_close);
        icon.setColorFilter(CarUi.onSurface(this));
        int s = CarUi.dp(this, 22);
        FrameLayout.LayoutParams iconLp = new FrameLayout.LayoutParams(s, s);
        iconLp.gravity = Gravity.CENTER;
        btn.addView(icon, iconLp);
        CarUi.attachPress(btn);
        btn.setOnClickListener(v -> {
            try { dismissAssistant(); } catch (Exception ignored) {}
        });
        int size = CarUi.dp(this, driving ? 52 : 44);
        btn.setLayoutParams(new LinearLayout.LayoutParams(size, size));
        return btn;
    }

    private static final String[] GROUP_NAMES = {"導航", "媒體", "系統", "查詢"};

    private int groupOf(String cmd) {
        if (cmd.contains("導航") || cmd.contains("地圖")
                || cmd.contains("回家") || cmd.contains("公司")) return 0;
        if (cmd.contains("音樂") || cmd.contains("播放")
                || cmd.contains("暫停") || cmd.contains("下一首")
                || cmd.contains("上一首") || cmd.contains("音量")
                || cmd.contains("歌")) return 1;
        if (cmd.contains("幾點") || cmd.contains("幾號")
                || cmd.contains("電量") || cmd.contains("天氣")
                || cmd.contains("多少") || cmd.contains("什麼")) return 3;
        return 2;
    }

    private TextView chipView(String cmd, boolean frequent) {
        TextView chip = CarUi.text(this, cmd, 14, CarUi.onSurface(this), false);
        chip.setSingleLine(true);
        chip.setFocusable(true);
        chip.setBackground(CarUi.focusBg(this,
                frequent ? CarUi.accentContainer(this) : CarUi.tonal(this, 2), 999));
        chip.setPadding(CarUi.dp(this, 14), CarUi.dp(this, 7),
                CarUi.dp(this, 14), CarUi.dp(this, 7));
        CarUi.attachPress(chip);
        chip.setOnClickListener(v -> {
            // 點按走既有指令執行路徑（規則執行，不送 離線理解/AI）。
            try { executeCommand(cmd, false); } catch (Exception ignored) {}
        });
        return chip;
    }

    private HorizontalScrollView chipScroll(LinearLayout row) {
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.addView(row, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    private void fillChipRow(LinearLayout row, ArrayList<String> cmds,
            boolean frequent) {
        row.removeAllViews();
        for (String cmd : cmds) {
            if (cmd == null || cmd.trim().isEmpty()) continue;
            LinearLayout.LayoutParams lp = wrap();
            if (row.getChildCount() > 0) lp.leftMargin = CarUi.dp(this, 10);
            row.addView(chipView(cmd, frequent), lp);
        }
        if (row.getChildCount() == 0) {
            row.addView(CarUi.text(this, frequent ? "用過的指令會出現在這裡" : "—",
                    14, CarUi.muted(this), false), wrap());
        }
    }

    /** 常用區：依 voice_cmd_counts 次數排序前 6。 */
    private void refreshFrequent() {
        try {
            if (frequentRow != null) fillChipRow(frequentRow,
                    frequentCommands(), true);
        } catch (Exception ignored) {}
    }

    private void refreshCategoryChips() {
        try {
            if (groupSelectorRow != null) {
                groupSelectorRow.removeAllViews();
                for (int i = 0; i < GROUP_NAMES.length; i++) {
                    final int idx = i;
                    boolean sel = idx == selectedGroup;
                    TextView pill = CarUi.text(this, GROUP_NAMES[i], 13,
                            sel ? CarUi.accentText(this) : CarUi.muted(this), sel);
                    pill.setFocusable(true);
                    pill.setBackground(CarUi.focusBg(this,
                            sel ? CarUi.accentContainer(this)
                                    : CarUi.tonal(this, 2), 999));
                    pill.setPadding(CarUi.dp(this, 12), CarUi.dp(this, 6),
                            CarUi.dp(this, 12), CarUi.dp(this, 6));
                    CarUi.attachPress(pill);
                    pill.setOnClickListener(v -> {
                        try {
                            selectedGroup = idx;
                            refreshCategoryChips();
                        } catch (Exception ignored) {}
                    });
                    LinearLayout.LayoutParams lp = wrap();
                    if (groupSelectorRow.getChildCount() > 0)
                        lp.leftMargin = CarUi.dp(this, 8);
                    groupSelectorRow.addView(pill, lp);
                }
            }
            if (categoryRow != null) {
                ArrayList<String> cmds = new ArrayList<>();
                String[] examples = null;
                try { examples = VoiceCommands.EXAMPLES; }
                catch (Exception ignored) {}
                if (examples != null) {
                    for (String e : examples) {
                        if (e != null && groupOf(e) == selectedGroup) cmds.add(e);
                    }
                }
                fillChipRow(categoryRow, cmds, false);
            }
        } catch (Exception ignored) {}
    }

    /**
     * 緊湊 chips 區（展開面板內，兩列）：常用一列、分組選擇+分類
     * 指令同一列，各自橫向捲動，把面板高度留給對話紀錄。
     */
    private View buildChipsArea() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        LinearLayout frequentLine = new LinearLayout(this);
        frequentLine.setOrientation(LinearLayout.HORIZONTAL);
        frequentLine.setGravity(Gravity.CENTER_VERTICAL);
        TextView frequentLabel = CarUi.text(this, "常用", 13,
                CarUi.muted(this), false);
        frequentLine.addView(frequentLabel, new LinearLayout.LayoutParams(
                CarUi.dp(this, 44), ViewGroup.LayoutParams.WRAP_CONTENT));
        frequentRow = new LinearLayout(this);
        frequentRow.setOrientation(LinearLayout.HORIZONTAL);
        frequentLine.addView(chipScroll(frequentRow),
                new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(frequentLine, matchWrap());

        LinearLayout categoryLine = new LinearLayout(this);
        categoryLine.setOrientation(LinearLayout.HORIZONTAL);
        categoryLine.setGravity(Gravity.CENTER_VERTICAL);
        TextView tryLabel = CarUi.text(this, "試試", 13,
                CarUi.muted(this), false);
        categoryLine.addView(tryLabel, new LinearLayout.LayoutParams(
                CarUi.dp(this, 44), ViewGroup.LayoutParams.WRAP_CONTENT));
        groupSelectorRow = new LinearLayout(this);
        groupSelectorRow.setOrientation(LinearLayout.HORIZONTAL);
        categoryLine.addView(groupSelectorRow, wrap());
        View divider = new View(this);
        divider.setBackgroundColor(Color.parseColor(CarUi.hairline(this)));
        LinearLayout.LayoutParams dividerLp = new LinearLayout.LayoutParams(
                Math.max(1, CarUi.dp(this, 1)), CarUi.dp(this, 24));
        dividerLp.leftMargin = CarUi.dp(this, 12);
        dividerLp.rightMargin = CarUi.dp(this, 12);
        categoryLine.addView(divider, dividerLp);
        categoryRow = new LinearLayout(this);
        categoryRow.setOrientation(LinearLayout.HORIZONTAL);
        categoryLine.addView(chipScroll(categoryRow),
                new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams categoryLp = matchWrap();
        categoryLp.topMargin = CarUi.dp(this, 8);
        col.addView(categoryLine, categoryLp);
        return col;
    }

    private LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    // ---------- 設定（新鍵直接讀 Prefs.sp，型別異常一律退預設） ----------

    private boolean prefBool(String key, boolean def) {
        try { return Prefs.sp(this).getBoolean(key, def); }
        catch (Exception e) { return def; }
    }
    private String prefString(String key, String def) {
        try {
            String v = Prefs.sp(this).getString(key, def);
            return v == null ? def : v;
        } catch (Exception e) { return def; }
    }
    private int prefInt(String key, int def, int min, int max) {
        try {
            int v = Prefs.sp(this).getInt(key, def);
            return Math.max(min, Math.min(max, v));
        } catch (Exception e) { return def; }
    }
    private float prefFloat(String key, float def, float min, float max) {
        try {
            float v = Prefs.sp(this).getFloat(key, def);
            if (Float.isNaN(v) || Float.isInfinite(v)) return def;
            return Math.max(min, Math.min(max, v));
        } catch (Exception e) { return def; }
    }

    private String assistantName() {
        String name = prefString("voice_assistant_name", "語音助手").trim();
        if (name.isEmpty()) return "語音助手";
        return name.length() > 16 ? name.substring(0, 16) : name;
    }

    private boolean keepHistory() {
        return prefBool("voice_keep_history", false);
    }

    // ---------- 對話紀錄 ----------

    private String historyJson() {
        try {
            JSONArray arr = new JSONArray();
            for (String[] e : history) {
                JSONObject o = new JSONObject();
                o.put("r", e[0]);
                o.put("t", e[1]);
                arr.put(o);
            }
            return arr.toString();
        } catch (Exception e) { return "[]"; }
    }

    private void loadHistoryJson(String json) {
        history.clear();
        if (json == null || json.trim().isEmpty()) return;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String t = o.optString("t", "").trim();
                if (t.isEmpty()) continue;
                history.add(new String[]{"u".equals(o.optString("r", "a"))
                        ? "u" : "a", t});
            }
            while (history.size() > 20) history.remove(0);
        } catch (Exception ignored) { history.clear(); }
    }

    private void persistHistory() {
        try {
            if (keepHistory()) {
                Prefs.sp(this).edit()
                        .putString("voice_history_json", historyJson()).apply();
            }
        } catch (Exception ignored) {}
    }

    private void addHistory(boolean user, String text) {
        try {
            if (text == null || text.trim().isEmpty()) return;
            String t = text.trim();
            // 同角色連續同文不重複（重試/降級回呼防呆）。
            if (!history.isEmpty()) {
                String[] last = history.get(history.size() - 1);
                if (last[0].equals(user ? "u" : "a") && last[1].equals(t)) return;
            }
            history.add(new String[]{user ? "u" : "a", t});
            while (history.size() > 20) history.remove(0);
            persistHistory();
            renderHistory();
        } catch (Exception ignored) {}
    }

    private void renderHistory() {
        try {
            if (historyCol == null || driving) return;
            historyCol.removeAllViews();
            if (history.isEmpty()) {
                historyCol.addView(CarUi.text(this, "對話紀錄會顯示在這裡",
                        14, CarUi.muted(this), false), wrap());
                return;
            }
            for (String[] e : history) {
                boolean user = "u".equals(e[0]);
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(user ? Gravity.END : Gravity.START);
                TextView bubble = CarUi.text(this, e[1], 15,
                        CarUi.onSurface(this), false);
                bubble.setBackground(CarUi.flatSurface(this,
                        user ? CarUi.accentContainer(this)
                                : CarUi.tonal(this, 2), 20));
                bubble.setPadding(CarUi.dp(this, 16), CarUi.dp(this, 10),
                        CarUi.dp(this, 16), CarUi.dp(this, 10));
                bubble.setMaxWidth(CarUi.dp(this, fullScreenWidthDp > 0
                        ? Math.min(520, Math.round(fullScreenWidthDp * 0.62f))
                        : 420));
                row.addView(bubble, wrap());
                LinearLayout.LayoutParams rowLp = matchWrap();
                if (historyCol.getChildCount() > 0)
                    rowLp.topMargin = CarUi.dp(this, 8);
                historyCol.addView(row, rowLp);
            }
            if (historyScroll != null) {
                historyScroll.post(() -> {
                    try {
                        historyScroll.fullScroll(View.FOCUS_DOWN);
                    } catch (Exception ignored) {}
                });
            }
        } catch (Exception ignored) {}
    }

    // ---------- 常用指令計數 ----------

    private JSONObject cmdCounts() {
        try {
            String json = prefString("voice_cmd_counts", "");
            if (!json.trim().isEmpty()) return new JSONObject(json);
        } catch (Exception ignored) {}
        return new JSONObject();
    }

    private void recordCommandCount(String cmd) {
        try {
            if (cmd == null) return;
            String key = cmd.trim();
            if (key.isEmpty() || key.length() > 40) return;
            JSONObject counts = cmdCounts();
            counts.put(key, counts.optInt(key, 0) + 1);
            // 只留次數前 50，避免 JSON 無限長大。
            if (counts.length() > 50) {
                ArrayList<String> keys = new ArrayList<>();
                java.util.Iterator<String> it = counts.keys();
                while (it.hasNext()) keys.add(it.next());
                final JSONObject countsForSort = counts;
                Collections.sort(keys, (a, b) ->
                        countsForSort.optInt(b, 0)
                                - countsForSort.optInt(a, 0));
                JSONObject pruned = new JSONObject();
                for (int i = 0; i < Math.min(50, keys.size()); i++)
                    pruned.put(keys.get(i), counts.optInt(keys.get(i), 0));
                counts = pruned;
            }
            Prefs.sp(this).edit()
                    .putString("voice_cmd_counts", counts.toString()).apply();
            refreshFrequent();
        } catch (Exception ignored) {}
    }

    private ArrayList<String> frequentCommands() {
        ArrayList<String> out = new ArrayList<>();
        try {
            JSONObject counts = cmdCounts();
            ArrayList<String> keys = new ArrayList<>();
            java.util.Iterator<String> it = counts.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (counts.optInt(k, 0) > 0) keys.add(k);
            }
            Collections.sort(keys, new Comparator<String>() {
                @Override public int compare(String a, String b) {
                    int d = counts.optInt(b, 0) - counts.optInt(a, 0);
                    return d != 0 ? d : a.compareTo(b);
                }
            });
            for (int i = 0; i < Math.min(6, keys.size()); i++) out.add(keys.get(i));
        } catch (Exception ignored) {}
        return out;
    }

    // ---------- 狀態機 ----------

    private String stateLabel(int state) {
        switch (state) {
            case STATE_LISTENING: return "聆聽中";
            case STATE_UNDERSTANDING: return "理解中";
            case STATE_EXECUTING: return "執行中";
            case STATE_DONE: return "完成";
            case STATE_ERROR: return "錯誤";
            default: return "待機";
        }
    }

    private int stateColor(int state) {
        boolean night = false;
        try { night = CarUi.isNight(this); } catch (Exception ignored) {}
        switch (state) {
            case STATE_LISTENING:
            case STATE_UNDERSTANDING:
            case STATE_EXECUTING:
                return CarUi.accentText(this);
            case STATE_DONE:
                return Color.parseColor(night ? "#4ADE80" : "#1E8E5A");
            case STATE_ERROR:
                return Color.parseColor(night ? "#F87171" : "#D64545");
            default:
                return CarUi.muted(this);
        }
    }

    private void setState(int state, String detail) {
        try {
            currentState = state;
            if (statusPill != null) {
                statusPill.setText("● " + stateLabel(state)
                        + (driving ? " · 行車模式" : ""));
                statusPill.setTextColor(stateColor(state));
                statusPill.setBackground(CarUi.flatSurface(this,
                        state == STATE_LISTENING
                                || state == STATE_UNDERSTANDING
                                || state == STATE_EXECUTING
                                ? CarUi.accentContainer(this)
                                : CarUi.tonal(this, 2), 999));
            }
            if (statusText != null && detail != null) {
                statusText.setText(detail);
                statusText.setTextColor(state == STATE_IDLE
                        || state == STATE_DONE
                        ? CarUi.muted(this) : stateColor(state));
            }
            if (retryButton != null) {
                boolean show = state == STATE_ERROR && !driving
                        && (recognitionAvailable
                                || (lastCommand != null
                                        && !lastCommand.trim().isEmpty()));
                retryButton.setVisibility(show ? View.VISIBLE : View.GONE);
            }
            if (waveform != null) waveform.setMode(state);
            updateMicVisual();
        } catch (Exception ignored) {}
    }

    private void setStatus(String s, boolean error) {
        setState(error ? STATE_ERROR : STATE_IDLE, s);
    }

    private void setStatusListening(String s) {
        setState(STATE_LISTENING, s);
    }

    /** 暫時提示借用模式標示槽顯示 6 秒，之後切回模式標示。 */
    private void showNote(String s) {
        try {
            if (noteText == null || driving) return;
            noteText.setText(s);
            noteText.setVisibility(View.VISIBLE);
            if (modeText != null) modeText.setVisibility(View.INVISIBLE);
            handler.removeCallbacks(noteRestoreRunnable);
            handler.postDelayed(noteRestoreRunnable, 6000);
        } catch (Exception ignored) {}
    }

    private void updateMicVisual() {
        try {
            if (micButton == null || micIcon == null) return;
            if (!recognitionAvailable) {
                micButton.setBackground(
                        CarUi.flatSurface(this, CarUi.tonal(this, 2), 999));
                micIcon.setColorFilter(CarUi.muted(this));
            } else if (listening || processing) {
                micButton.setBackground(
                        CarUi.flatSurface(this, CarUi.tonal(this, 3), 999));
                micIcon.setColorFilter(CarUi.accentText(this));
            } else {
                micButton.setBackground(
                        CarUi.flatSurface(this, CarUi.accent(this), 999));
                micIcon.setColorFilter(CarUi.onAccent(this));
            }
            micButton.setContentDescription(!recognitionAvailable
                    ? "麥克風，沒有語音辨識服務"
                    : listening ? "停止聆聽"
                    : processing ? "處理中，點按取消並重新聆聽"
                    : "麥克風，點按開始聆聽");
            if (waveform != null) waveform.setListening(listening);
        } catch (Exception ignored) {}
    }

    // ---------- 聆聽流程 ----------

    private void onMicTapped() {
        if (!recognitionAvailable) {
            setStatus("沒有語音辨識服務，需安裝離線語音包；"
                    + "上方指令仍可點按執行", true);
            // 指令清單是此模式唯一操作方式，直接展開 chips。
            if (!expanded) setExpanded(true, true);
            try {
                CarUi.toast(this, "沒有語音辨識服務，上方指令仍可點按執行");
            } catch (Exception ignored) {}
            return;
        }
        if (listening) {
            // 點按停止：交給辨識器收尾，結果由 onResults / onError 回來。
            listening = false;
            processing = true;
            setState(STATE_UNDERSTANDING, "辨識中…");
            updateMicVisual();
            try {
                boolean stoppedModel = false;
                if (modelSession != null) {
                    // Whisper 非串流：提前結束並辨識已錄內容，結果走 onFinal。
                    modelSession.finish(); stoppedModel = true;
                }
                // 模型失敗降級裝置辨識後，停止必須真的停裝置辨識器，
                // 不可只停已結束的舊 session 就 return（麥克風還在錄）。
                if (deviceActive && recognizer != null) {
                    recognizer.stopListening();
                } else if (stoppedModel) {
                    // 等 onFinal 回來執行，不先清狀態。
                }
            } catch (Exception e) {
                processing = false;
                setStatus("點麥克風說話", false);
                updateMicVisual();
            }
            return;
        }
        if (processing) {
            // 收尾中又點按：取消這輪，直接重新聆聽。
            // understandGen 遞增同時讓背景「開啟 App」查詢失效，不遲到開啟。
            understandGen++;
            cancelQuietly();
            processing = false;
        }
        cancelPendingAfterSpeech();
        stopSpeechQuietly();
        useDeviceOnce = false;
        requestListen();
    }

    /** 漸進式權限：真的要聆聽時才請求錄音權限。 */
    private void requestListen() {
        if (!recognitionAvailable) return;
        try {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                setStatus("需要錄音權限才能聆聽", false);
                // 權限對話框期間忽略條外觸控收起（見 onTouchEvent）。
                permissionPending = true;
                requestPermissions(
                        new String[]{Manifest.permission.RECORD_AUDIO},
                        REQ_RECORD_AUDIO);
                return;
            }
        } catch (Exception ignored) {}
        startListening();
    }

    @Override public void onRequestPermissionsResult(int requestCode,
            String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        try {
            if (requestCode != REQ_RECORD_AUDIO) return;
            permissionPending = false;
            if (grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                if (!destroyed) startListening();
            } else {
                setStatus("沒有錄音權限，無法聆聽；可在系統設定開啟，"
                        + "或點上方指令執行", true);
                if (!expanded) setExpanded(true, true);
            }
        } catch (Exception ignored) {}
    }

    private String languageTag() {
        try {
            int lang = Prefs.voiceLang(this);
            if (lang == 1) return "zh-CN";
            if (lang == 2) return "en-US";
        } catch (Exception ignored) {}
        return "zh-TW";
    }

    private void startListening() {
        if (modelInstalled && !useDeviceOnce) { startModelListening(); return; }
        try {
            if (recognizer == null) {
                recognizer = SpeechRecognizer.createSpeechRecognizer(this);
                if (recognizer == null) {
                    recognitionAvailable = false;
                    updateMicVisual();
                    setStatus("沒有語音辨識服務，需安裝離線語音包；"
                            + "上方指令仍可點按執行", true);
                    if (!expanded) setExpanded(true, true);
                    return;
                }
                recognizer.setRecognitionListener(listener);
            }
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag());
            intent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3);
            intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE,
                    getPackageName());
            // 靈敏度/靜音逾時只套用在本檔的裝置辨識路徑；Whisper 模型
            // 的 endpoint 在 VoiceModel 內，本檔不假裝能調。
            // voice_silence_timeout_ms 預設 0=沿用系統現值（不送 extra）；
            // voice_sensitivity 預設 1=現行行為，0 較不易誤觸（等更久）、
            // 2 較快反應（靜音判定較短）。
            try {
                int sensitivity = prefInt("voice_sensitivity", 1, 0, 2);
                int silenceMs = prefInt("voice_silence_timeout_ms", 0, 0, 10000);
                if (silenceMs > 0 && silenceMs < 500) silenceMs = 500;
                int complete = silenceMs;
                int possibly = 0;
                int minLength = 0;
                if (sensitivity == 0) {
                    if (complete == 0) complete = 3000;
                    possibly = Math.max(complete, 2000);
                    minLength = 1200;
                } else if (sensitivity == 2) {
                    if (complete == 0) complete = 1200;
                    possibly = Math.min(complete, 700);
                    minLength = 500;
                } else if (complete > 0) {
                    possibly = Math.max(500, complete * 2 / 3);
                }
                if (complete > 0) intent.putExtra(
                        RecognizerIntent
                                .EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                        complete);
                if (possibly > 0) intent.putExtra(
                        RecognizerIntent
                                .EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                        possibly);
                if (minLength > 0) intent.putExtra(
                        RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS,
                        minLength);
            } catch (Exception ignored) {}
            suppressError = false;
            listening = true;
            processing = false;
            deviceActive = true;
            if (heardText != null) heardText.setText("");
            setStatusListening("準備聆聽…");
            updateMicVisual();
            recognizer.startListening(intent);
        } catch (Exception e) {
            listening = false;
            processing = false;
            updateMicVisual();
            setStatus("無法開始聆聽，請點麥克風再試一次", true);
        }
    }

    /** 離線模型（Vosk）聆聽：背景執行緒辨識，不需網路。 */
    private void startModelListening() {
        try {
            listening = true;
            processing = false;
            if (heardText != null) heardText.setText("");
            setStatusListening("聆聽中，請說話（Whisper 離線）");
            updateMicVisual();
            modelSession = VoiceModel.startSession(this, new VoiceModel.Listener() {
                @Override public void onPartial(String text) {
                    try {
                        if (text != null && !text.trim().isEmpty() && heardText != null)
                            heardText.setText(text.trim());
                    } catch (Exception ignored) {}
                }
                @Override public void onFinal(String text) {
                    try {
                        modelSession = null;
                        onListeningEnded();
                        if (text == null || text.trim().isEmpty()) {
                            setStatus("沒有聽清楚，點麥克風再說一次", true);
                            return;
                        }
                        executeCommand(text.trim());
                    } catch (Exception ignored) {}
                }
                @Override public void onLevel(float level01) {
                    try { if (waveform != null) waveform.setLevel(level01); }
                    catch (Exception ignored) {}
                }
                @Override public void onLevelHint(String hint) {
                    try {
                        if (listening && hint != null && !hint.isEmpty()) {
                            setStatusListening(hint);
                        }
                    } catch (Exception ignored) {}
                }
                @Override public void onError(String message) {
                    try {
                        modelSession = null;
                        onListeningEnded();
                        // 模型壞掉/不支援時降級裝置離線辨識一次，不可每次都卡在模型。
                        boolean deviceOk = false;
                        try {
                            deviceOk = !useDeviceOnce
                                    && SpeechRecognizer.isRecognitionAvailable(
                                            VoiceAssistantActivity.this);
                        } catch (Exception ignored) {}
                        if (deviceOk && !destroyed) {
                            useDeviceOnce = true;
                            showNote("離線模型無法使用，已改用裝置離線辨識");
                            startListening();
                            return;
                        }
                        setStatus(message == null ? "離線辨識失敗，點麥克風再試"
                                : message, true);
                    } catch (Exception ignored) {}
                }
            });
            if (modelSession == null) {
                listening = false;
                updateMicVisual();
            }
        } catch (Exception e) {
            listening = false;
            processing = false;
            updateMicVisual();
            setStatus("離線模型無法開始，請點麥克風再試一次", true);
        }
    }

    private void cancelQuietly() {
        try {
            if (modelSession != null) { modelSession.stop(); modelSession = null; }
        } catch (Exception ignored) {}
        try {
            if (recognizer != null) {
                // cancel 後立即 restart 會吃到舊 callback（ERROR_CLIENT/
                // 舊結果）污染新一輪；直接 destroy，下次聆聽重建新實例，
                // 舊實例的遲到 callback 不會送到新 listener 流程。
                suppressError = true;
                deviceActive = false;
                recognizer.cancel();
                recognizer.destroy();
                recognizer = null;
            }
        } catch (Exception ignored) {}
    }

    private void onListeningEnded() {
        listening = false;
        processing = false;
        updateMicVisual();
    }

    private final RecognitionListener listener = new RecognitionListener() {
        @Override public void onReadyForSpeech(Bundle params) {
            try {
                if (listening) setStatusListening("聆聽中，請說話");
            } catch (Exception ignored) {}
        }

        @Override public void onBeginningOfSpeech() {
            try {
                if (listening) setStatusListening("聆聽中…");
            } catch (Exception ignored) {}
        }

        @Override public void onRmsChanged(float rmsdB) {
            try {
                if (waveform != null) {
                    // rmsdB 約 -2 ~ 10，壓到 0~1。
                    float level = (rmsdB + 2f) / 12f;
                    if (level < 0f) level = 0f;
                    if (level > 1f) level = 1f;
                    waveform.setLevel(level);
                }
            } catch (Exception ignored) {}
        }

        @Override public void onBufferReceived(byte[] buffer) {}

        @Override public void onEndOfSpeech() {
            try {
                if (listening) {
                    listening = false;
                    processing = true;
                    setState(STATE_UNDERSTANDING, "辨識中…");
                    updateMicVisual();
                }
            } catch (Exception ignored) {}
        }

        @Override public void onError(int error) {
            try {
                boolean suppressed = suppressError;
                suppressError = false;
                deviceActive = false;
                onListeningEnded();
                if (suppressed || destroyed) return;
                setStatus(errorMessage(error), true);
            } catch (Exception ignored) {}
        }

        @Override public void onResults(Bundle results) {
            try {
                suppressError = false;
                deviceActive = false;
                onListeningEnded();
                String heard = firstResult(results);
                if (heard == null || heard.trim().isEmpty()) {
                    setStatus("沒有聽清楚，點麥克風再說一次", true);
                    return;
                }
                executeCommand(heard.trim());
            } catch (Exception ignored) {}
        }

        @Override public void onPartialResults(Bundle partialResults) {
            try {
                String partial = firstResult(partialResults);
                if (partial != null && !partial.trim().isEmpty()
                        && heardText != null) {
                    heardText.setText(partial.trim());
                }
            } catch (Exception ignored) {}
        }

        @Override public void onEvent(int eventType, Bundle params) {}
    };

    private String firstResult(Bundle bundle) {
        try {
            if (bundle == null) return null;
            ArrayList<String> list = bundle.getStringArrayList(
                    SpeechRecognizer.RESULTS_RECOGNITION);
            if (list == null) return null;
            for (String s : list) {
                if (s != null && !s.trim().isEmpty()) return s;
            }
        } catch (Exception ignored) {}
        return null;
    }

    private String errorMessage(int error) {
        switch (error) {
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                return "沒有錄音權限，無法聆聽；可在系統設定開啟後再試";
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                return "沒有聽到聲音，點麥克風再試一次";
            case SpeechRecognizer.ERROR_NO_MATCH:
                return "沒有聽清楚，點麥克風再說一次";
            case SpeechRecognizer.ERROR_NETWORK:
            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                return "連不上語音服務，車機沒有網路；"
                        + "請確認離線語音包已下載後再試";
            case SpeechRecognizer.ERROR_SERVER:
            case SpeechRecognizer.ERROR_SERVER_DISCONNECTED:
                return "語音服務暫時無法使用；"
                        + "請確認離線語音包已下載，點麥克風再試";
            case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                try {
                    if (recognizer != null) {
                        suppressError = true;
                        deviceActive = false;
                        recognizer.cancel();
                        recognizer.destroy();
                        recognizer = null;
                    }
                } catch (Exception ignored) {}
                return "語音辨識忙碌中，稍等一下點麥克風再試";
            case SpeechRecognizer.ERROR_AUDIO:
                return "錄音發生問題，點麥克風再試一次";
            case SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED:
            case SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE:
                return "這個語言的離線語音包尚未下載，請先下載或到設定換語言";
            case SpeechRecognizer.ERROR_TOO_MANY_REQUESTS:
                return "請求太頻繁，稍等一下點麥克風再試";
            case SpeechRecognizer.ERROR_CLIENT:
            default:
                return "語音辨識失敗，點麥克風再試一次";
        }
    }

    // ---------- 指令執行與朗讀 ----------

    private void executeCommand(String text) { executeCommand(text, true); }

    private void executeCommand(String text, boolean allowAi) {
        try {
            final int gen = ++understandGen;
            // 新指令取消上一輪待 finish／待 recreate（世代遞增也讓背景
            // 開啟 App 查詢失效）；外觀若已過期，本輪結果朗讀完會補 recreate。
            cancelPendingAfterSpeech();
            if (listening || processing) {
                cancelQuietly();
                onListeningEnded();
            }
            if (heardText != null) heardText.setText("「" + text + "」");
            lastCommand = text;
            addHistory(true, text);
            recordCommandCount(text);
            // 理解順序（4.11 速度優先）：規則指令先行（即時、離線），
            // 聽不懂才送 離線理解 離線理解，再不行才 AI API。追問回答
            // （pendingPrompt）與 chips 精確指令都走規則，不被 LLM 改寫。
            setState(STATE_EXECUTING, "執行中…");
            VoiceCommands.Outcome outcome = runVoiceCommand(text, gen, null);
            if (outcome == null) return; // 背景查詢中，結果經 callback 回來
            String result = outcome.text;
            boolean notUnderstood = result != null && result.startsWith("聽不懂");
            if (!notUnderstood || !allowAi) { showOutcome(outcome, null); return; }
            boolean useLlm = false;
            try { useLlm = VoiceLlm.isInstalled(this)
                    && VoiceLlm.isSupported(); } catch (Exception ignored) {}
            if (useLlm) {
                processing = true;
                updateMicVisual();
                setState(STATE_UNDERSTANDING, "離線理解中…");
                VoiceLlm.ask(this, text, new VoiceLlm.Callback() {
                    @Override public void onResult(String command, String reply) {
                        if (gen != understandGen || destroyed || isFinishing()) return;
                        processing = false;
                        handleUnderstood(command, reply, gen);
                    }
                    @Override public void onError(String message) {
                        try {
                            if (gen != understandGen || destroyed || isFinishing()) return;
                            processing = false;
                            showNote("離線理解無法使用（" + message + "）");
                            tryAiOrFallback(text, gen, result);
                        } catch (Exception ignored) {}
                    }
                });
                return;
            }
            tryAiOrFallback(text, gen, result);
        } catch (Exception ignored) {}
    }

    /** 規則與 離線理解 都聽不懂時的最後一層：AI API（有網路+key），否則顯示聽不懂。 */
    private void tryAiOrFallback(final String text, final int gen,
            final String fallback) {
        boolean useAi = false;
        try { useAi = VoiceAi.configured(this); } catch (Exception ignored) {}
        if (!useAi) {
            lastOutcomeSuccess = false;
            showResult(fallback, false);
            return;
        }
        processing = true;
        updateMicVisual();
        setState(STATE_UNDERSTANDING, "AI 理解中…");
        VoiceAi.ask(this, text, new VoiceAi.Callback() {
            @Override public void onResult(String command, String reply) {
                if (gen != understandGen || destroyed || isFinishing()) return;
                processing = false;
                handleUnderstood(command, reply, gen);
            }
            @Override public void onError(String message) {
                try {
                    if (gen != understandGen || destroyed || isFinishing()) return;
                    processing = false;
                    lastOutcomeSuccess = false;
                    showResult(fallback, false);
                    showNote("AI 無法使用（" + message + "）");
                } catch (Exception ignored) {}
            }
        });
    }

    private void handleUnderstood(String command, String reply, int gen) {
        try {
            if (destroyed) return;
            if (command != null && !command.trim().isEmpty()) {
                VoiceCommands.Outcome outcome =
                        runVoiceCommand(command.trim(), gen, reply);
                if (outcome != null) showOutcome(outcome, reply);
            } else {
                lastOutcomeSuccess = true;
                showResult(reply == null || reply.trim().isEmpty()
                        ? "我不太確定怎麼回答" : reply.trim(), false);
            }
        } catch (Exception ignored) {}
    }

    /**
     * 執行規則指令。立即完成回傳 Outcome；「開啟 App」背景查詢中回傳 null，
     * 完成後經 callback 顯示／朗讀（失效世代的結果由 VoiceCommands 擋下，
     * 不啟動也不回呼；此處再以 gen 檢查一次）。
     */
    private VoiceCommands.Outcome runVoiceCommand(String command, final int gen,
            final String replyOverride) {
        VoiceCommands.Outcome outcome;
        try {
            outcome = VoiceCommands.executeAsync(this, command,
                    new VoiceCommands.Callback() {
                        @Override public void onResult(VoiceCommands.Outcome o) {
                            if (gen != understandGen || destroyed || isFinishing()) return;
                            processing = false;
                            showOutcome(o, replyOverride);
                        }
                    },
                    new VoiceCommands.Validity() {
                        @Override public boolean isValid() {
                            return gen == understandGen && !destroyed && !isFinishing();
                        }
                    });
        } catch (Exception e) {
            return new VoiceCommands.Outcome(
                    "執行指令時發生錯誤，請再試一次", false, false, false);
        }
        if (outcome.asyncPending) {
            processing = true;
            updateMicVisual();
            setState(STATE_EXECUTING, "正在尋找應用程式…");
            return null;
        }
        return outcome;
    }

    private void showOutcome(VoiceCommands.Outcome outcome, String replyOverride) {
        // 離線理解/AI 的 reply 只在指令真的成功時取代結果文字；
        // 找不到／開啟失敗必須顯示實際結果，不可被「好的」蓋掉而靜默。
        String shown = replyOverride != null && !replyOverride.trim().isEmpty()
                && outcome.success ? replyOverride.trim() : outcome.text;
        lastOutcomeSuccess = outcome.success;
        String utteranceId = showResult(shown, outcome.finishAssistant,
                outcome.recreateAssistant);
        // 多輪追問：等回答時自動重新聆聽（有辨識能力才開麥），
        // 但必須等結果朗讀結束（onDone/onStop）才開麥，
        // 不可固定延遲就開麥錄到助手自己的朗讀。
        if (outcome.pendingPrompt != null && recognitionAvailable
                && !destroyed && !isFinishing()
                && !outcome.finishAssistant) {
            scheduleFollowUpListen(shown, utteranceId);
        }
    }

    private void scheduleFollowUpListen(String shown, String utteranceId) {
        cancelPendingFollowUp();
        pendingFollowUp = true;
        pendingFollowUpUtteranceId = utteranceId;
        final int gen = ++pendingFollowUpGen;
        final int understand = understandGen;
        pendingFollowUpUnderstandGen = understand;
        if (utteranceId == null) {
            // 沒有朗讀（關閉/無語音）：短暫停頓後直接聆聽。
            handler.postDelayed(() -> completeFollowUpListen(gen, understand),
                    400);
            return;
        }
        pendingFollowUpTimeout = () -> completeFollowUpListen(gen, understand);
        // 逾時兜底：TTS 回呼遺失/初始化失敗時仍開麥；估時比朗讀
        // 預估寬裕，避免正常朗讀還沒說完就被逾時搶先開麥。
        handler.postDelayed(pendingFollowUpTimeout,
                followUpSpeechTimeoutMs(shown));
    }

    private long followUpSpeechTimeoutMs(String result) {
        int rate = 100;
        try { rate = Prefs.voiceRate(this); } catch (Exception ignored) {}
        if (rate < 50) rate = 50;
        if (rate > 150) rate = 150;
        int len = result == null ? 0 : result.length();
        long estimate = 3000 + len * 350L * 100 / rate;
        if (estimate < 4000) estimate = 4000;
        if (estimate > 30000) estimate = 30000;
        return estimate;
    }

    private void completeFollowUpListen(final int gen, final int understand) {
        if (!pendingFollowUp || gen != pendingFollowUpGen) return;
        pendingFollowUp = false;
        pendingFollowUpUtteranceId = null;
        if (pendingFollowUpTimeout != null) {
            handler.removeCallbacks(pendingFollowUpTimeout);
            pendingFollowUpTimeout = null;
        }
        // 朗讀結束後留 400ms 讓喇叭殘響/TTS 尾巴消退再開麥，
        // 期間使用者介入（世代改變/點麥克風）就不再自動聆聽。
        handler.postDelayed(() -> {
            if (understand == understandGen && !destroyed && !isFinishing()
                    && recognitionAvailable && !listening && !processing) {
                try { startListening(); } catch (Exception ignored) {}
            }
        }, 400);
    }

    private void cancelPendingFollowUp() {
        if (!pendingFollowUp) return;
        pendingFollowUp = false;
        pendingFollowUpGen++;
        pendingFollowUpUtteranceId = null;
        if (pendingFollowUpTimeout != null) {
            handler.removeCallbacks(pendingFollowUpTimeout);
            pendingFollowUpTimeout = null;
        }
    }

    private void showResult(String result, boolean finishAfterSpeech) {
        showResult(result, finishAfterSpeech, false);
    }

    /** 回傳朗讀 utteranceId（無朗讀回 null），追問自動聆聽等它結束。 */
    private String showResult(String result, boolean finishAfterSpeech,
            boolean recreateAfterSpeech) {
        processing = false;
        updateMicVisual();
        String utteranceId = null;
        try {
            if (resultText != null) {
                resultText.setText(result);
                resultText.setTextColor(CarUi.onSurface(this));
            }
            addHistory(false, result);
            setState(lastOutcomeSuccess ? STATE_DONE : STATE_ERROR,
                    recognitionAvailable
                            ? "點麥克風再說一次"
                            : driving ? "指令清單模式" : "點指令可繼續執行");
            // 跳頁已立即發生（行車不被朗讀阻擋），助手頁留在返回堆疊中
            // 把結果朗讀完才 finish；無朗讀（關閉／無語音）就立即 finish。
            utteranceId = speak(result);
            if (finishAfterSpeech) {
                if (utteranceId != null) {
                    schedulePendingFinish(result, utteranceId);
                } else if (!destroyed && !isFinishing()) {
                    finish();
                }
            } else if (recreateAfterSpeech || appearanceStale()) {
                // 日夜／行車剛切換（或外觀在前景期間被外部改動）：
                // 先把結果朗讀完才 recreate 套用新色票／尺寸，
                // 結果文字經 onSaveInstanceState 帶到新實例；
                // 無朗讀就立即 recreate，不停留在舊外觀。
                if (utteranceId != null) {
                    schedulePendingRecreate(result, utteranceId);
                } else if (!destroyed && !isFinishing()) {
                    recreate();
                }
            }
        } catch (Exception ignored) {}
        return utteranceId;
    }

    // ---------- 跳頁後朗讀完成才 finish ----------

    private void schedulePendingFinish(String result, String utteranceId) {
        cancelPendingFinish();
        pendingFinish = true;
        pendingFinishUtteranceId = utteranceId;
        final int gen = ++pendingFinishGen;
        pendingFinishTimeout = new Runnable() {
            @Override public void run() { completePendingFinish(gen); }
        };
        // 安全逾時：朗讀完成回呼若沒來（TTS 異常），逾時仍 finish，
        // 不讓助手頁無限留在返回堆疊。跳頁已發生，逾時不阻擋操作。
        handler.postDelayed(pendingFinishTimeout, speechTimeoutMs(result));
    }

    private long speechTimeoutMs(String result) {
        int rate = 100;
        try { rate = Prefs.voiceRate(this); } catch (Exception ignored) {}
        if (rate < 50) rate = 50;
        if (rate > 150) rate = 150;
        int len = result == null ? 0 : result.length();
        long estimate = 800 + len * 300L * 100 / rate;
        if (estimate < 1500) estimate = 1500;
        // 逾時依估計朗讀時長，長回覆不被固定 30 秒截斷 finish/
        // recreate；僅留 10 分鐘絕對上限防 TTS 異常回呼遺失時
        // 無限等待（正常朗讀由 onDone/onStop 提早完成）。
        return Math.min(estimate, 600000L);
    }

    private void completePendingFinish(int gen) {
        if (!pendingFinish || gen != pendingFinishGen || destroyed) return;
        pendingFinish = false;
        pendingFinishUtteranceId = null;
        if (pendingFinishTimeout != null) {
            handler.removeCallbacks(pendingFinishTimeout);
            pendingFinishTimeout = null;
        }
        // 此時多半已在目標頁之後（paused/stopped），finish 只是把本頁
        // 移出返回堆疊，不影響前景頁面。
        if (!isFinishing()) finish();
    }

    /** 使用者返回本頁／新指令／點麥克風／返回鍵時取消待 finish，不遲到踢人。 */
    private void cancelPendingFinish() {
        if (!pendingFinish) return;
        pendingFinish = false;
        pendingFinishGen++;
        pendingFinishUtteranceId = null;
        if (pendingFinishTimeout != null) {
            handler.removeCallbacks(pendingFinishTimeout);
            pendingFinishTimeout = null;
        }
    }

    /** 整頁外觀是否已過期（日夜翻轉、行車狀態改變、外觀設定被外部改動）。 */
    private boolean appearanceStale() {
        if (builtAppearance == null || builtAppearance.isEmpty()) return false;
        try {
            return CarUi.isNight(this) != builtNight
                    || CarUi.drivingActive(this) != driving
                    || !builtAppearance.equals(
                            Prefs.shellAppearanceSnapshot(this));
        } catch (Exception e) {
            return false;
        }
    }

    private void schedulePendingRecreate(String result, String utteranceId) {
        cancelPendingRecreate();
        pendingRecreate = true;
        pendingRecreateUtteranceId = utteranceId;
        final int gen = ++pendingRecreateGen;
        pendingRecreateTimeout = new Runnable() {
            @Override public void run() { completePendingRecreate(gen); }
        };
        // 安全逾時同 pendingFinish：朗讀回呼沒來也 recreate，
        // 不無限停留在舊色票／尺寸。
        handler.postDelayed(pendingRecreateTimeout, speechTimeoutMs(result));
    }

    private void completePendingRecreate(int gen) {
        if (!pendingRecreate || gen != pendingRecreateGen || destroyed) return;
        pendingRecreate = false;
        pendingRecreateUtteranceId = null;
        if (pendingRecreateTimeout != null) {
            handler.removeCallbacks(pendingRecreateTimeout);
            pendingRecreateTimeout = null;
        }
        if (!isFinishing()) recreate();
    }

    private void cancelPendingRecreate() {
        if (!pendingRecreate) return;
        pendingRecreate = false;
        pendingRecreateGen++;
        pendingRecreateUtteranceId = null;
        if (pendingRecreateTimeout != null) {
            handler.removeCallbacks(pendingRecreateTimeout);
            pendingRecreateTimeout = null;
        }
    }

    /** 使用者介入（新指令／點麥克風／關閉／返回）時取消兩種待朗讀動作。 */
    private void cancelPendingAfterSpeech() {
        cancelPendingFinish();
        cancelPendingRecreate();
        cancelPendingFollowUp();
    }

    private void onUtteranceFinished(final String utteranceId) {
        // TTS 回呼可能不在主執行緒，統一丟回 handler 處理。
        handler.post(new Runnable() {
            @Override public void run() {
                if (pendingFinish && utteranceId != null
                        && utteranceId.equals(pendingFinishUtteranceId)) {
                    completePendingFinish(pendingFinishGen);
                }
                if (pendingRecreate && utteranceId != null
                        && utteranceId.equals(pendingRecreateUtteranceId)) {
                    completePendingRecreate(pendingRecreateGen);
                }
                // 追問自動聆聽等這句朗讀 onDone/onStop/onError 才開麥。
                if (pendingFollowUp && utteranceId != null
                        && utteranceId.equals(pendingFollowUpUtteranceId)) {
                    completeFollowUpListen(pendingFollowUpGen,
                            pendingFollowUpUnderstandGen);
                }
            }
        });
    }

    private void stopSpeechQuietly() {
        try {
            if (tts != null) tts.stop();
        } catch (Exception ignored) {}
        pendingSpeech = null;
        pendingSpeechUtteranceId = null;
    }

    private Locale ttsLocale() {
        try {
            int lang = Prefs.voiceLang(this);
            if (lang == 1) return Locale.SIMPLIFIED_CHINESE;
            if (lang == 2) return Locale.US;
        } catch (Exception ignored) {}
        return Locale.TAIWAN;
    }

    private void initTts() {
        // 防重入：初始化進行中不重複建引擎；onResume 只在失敗/
        // 無引擎時呼叫到這裡重試（使用者可能已安裝/修好 TTS）。
        if (ttsInitializing || destroyed) return;
        ttsInitializing = true;
        final int gen = ++ttsGen;
        try {
            if (tts != null) {
                try { tts.shutdown(); } catch (Exception ignored) {}
                tts = null;
            }
            ttsReady = false;
            ttsInitFailed = false;
            ttsLangUnsupported = false;
            tts = new TextToSpeech(this, status -> {
                try {
                    if (gen != ttsGen) return; // 舊引擎遲到回呼不干擾新引擎
                    ttsInitializing = false;
                    if (destroyed) return;
                    if (status != TextToSpeech.SUCCESS || tts == null) {
                        ttsReady = false;
                        ttsInitFailed = true;
                        String failedId = pendingSpeechUtteranceId;
                        pendingSpeech = null;
                        pendingSpeechUtteranceId = null;
                        if (failedId != null) onUtteranceFinished(failedId);
                        showNote("這台裝置沒有可用的語音朗讀，只顯示文字");
                        // 已跳頁且在等朗讀才 finish：朗讀確定不會發生，立即完成。
                        if (pendingFinish) completePendingFinish(pendingFinishGen);
                        if (pendingRecreate) {
                            completePendingRecreate(pendingRecreateGen);
                        }
                        return;
                    }
                    int r = tts.setLanguage(ttsLocale());
                    if (r == TextToSpeech.LANG_MISSING_DATA
                            || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                        ttsLangUnsupported = true;
                        ttsReady = false;
                        String langName = "zh-TW".equals(languageTag())
                                || "zh-CN".equals(languageTag())
                                ? "中文" : "英文";
                        String failedId = pendingSpeechUtteranceId;
                        pendingSpeech = null;
                        pendingSpeechUtteranceId = null;
                        if (failedId != null) onUtteranceFinished(failedId);
                        showNote("這台裝置沒有" + langName
                                + "語音，只顯示文字不朗讀");
                        if (pendingFinish) completePendingFinish(pendingFinishGen);
                        if (pendingRecreate) {
                            completePendingRecreate(pendingRecreateGen);
                        }
                        return;
                    }
                    applySpeechRate();
                    ttsReady = true;
                    if (pendingSpeech != null) {
                        String queued = pendingSpeech;
                        String queuedId = pendingSpeechUtteranceId;
                        pendingSpeech = null;
                        pendingSpeechUtteranceId = null;
                        if (!speakNow(queued, queuedId) && queuedId != null) {
                            onUtteranceFinished(queuedId);
                            if (pendingFinish
                                    && queuedId.equals(pendingFinishUtteranceId)) {
                                completePendingFinish(pendingFinishGen);
                            }
                            if (pendingRecreate
                                    && queuedId.equals(pendingRecreateUtteranceId)) {
                                completePendingRecreate(pendingRecreateGen);
                            }
                        }
                    }
                } catch (Exception ignored) {}
            });
            // 朗讀完成／錯誤／被 flush 中斷都要通知，才能在跳頁後及時 finish；
            // 以 utteranceId 對應，避免舊一句的回呼誤觸新一輪待 finish。
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String utteranceId) {}
                @Override public void onDone(String utteranceId) {
                    MicPipeline.ttsDone();
                    onUtteranceFinished(utteranceId);
                }
                @Override public void onError(String utteranceId) {
                    MicPipeline.ttsDone();
                    onUtteranceFinished(utteranceId);
                }
                @Override public void onStop(String utteranceId, boolean interrupted) {
                    MicPipeline.ttsDone();
                    onUtteranceFinished(utteranceId);
                }
            });
        } catch (Exception e) {
            tts = null;
            ttsInitializing = false;
            ttsInitFailed = true;
            showNote("這台裝置沒有可用的語音朗讀，只顯示文字");
        }
    }

    private void applySpeechRate() {
        try {
            if (tts == null) return;
            int rate = 100;
            try {
                rate = Prefs.voiceRate(this);
            } catch (Exception ignored) {}
            if (rate < 50) rate = 50;
            if (rate > 150) rate = 150;
            tts.setSpeechRate(rate / 100f);
            // voice_tts_pitch（float，預設 1.0）夾限 0.5–2.0。
            tts.setPitch(prefFloat("voice_tts_pitch", 1.0f, 0.5f, 2.0f));
        } catch (Exception ignored) {}
    }

    /**
     * 朗讀文字。回傳 utteranceId 表示已開始或已排入 TTS 初始化後朗讀，
     * 呼叫端可等其完成；回傳 null 表示不會朗讀（關閉／無語音／送出失敗）。
     */
    private String speak(String text) {
        try {
            if (text == null || text.trim().isEmpty()) return null;
            boolean enabled = true;
            try {
                enabled = Prefs.voiceTts(this);
            } catch (Exception ignored) {}
            if (!enabled || tts == null || ttsLangUnsupported || ttsInitFailed) return null;
            String utteranceId = "voice_result_" + (++utteranceSeq);
            if (!ttsReady) {
                // TTS 非同步初始化中：只排最後一句，完成後朗讀。
                // 初始化失敗時 initTts 會完成待 finish；另有逾時兜底。
                pendingSpeech = text;
                pendingSpeechUtteranceId = utteranceId;
                return utteranceId;
            }
            return speakNow(text, utteranceId) ? utteranceId : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private boolean speakNow(String text, String utteranceId) {
        try {
            if (tts == null || destroyed) return false;
            applySpeechRate();
            boolean ok = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null,
                    utteranceId) == TextToSpeech.SUCCESS;
            if (ok) {
                // 防回授：朗讀期間喚醒監聽丟棄片段，不被自己觸發。
                MicPipeline.ttsStarted(1500L + text.length() * 220L);
            }
            return ok;
        } catch (Exception ignored) {
            return false;
        }
    }

    // ---------- 生命週期 ----------

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        // 跳頁後使用者又返回本頁（或目標頁立即結束）：取消待 finish，
        // 不可在朗讀結束／逾時時把人遲到踢走。首次 onResume 時無待 finish。
        cancelPendingFinish();
        // 待 recreate 不在此取消：離頁期間朗讀可能還在播，播完／逾時
        // 會自己 recreate。沒有待 recreate 但外觀已過期（在設定頁改了
        // 強調色／桌布／taskbar、日夜或行車狀態在背景翻轉）就立即重建，
        // 結果文字經 onSaveInstanceState 保留。首次 onResume 快照相符。
        if (!pendingRecreate && appearanceStale()
                && !destroyed && !isFinishing()) {
            recreate();
            return;
        }
        try {
            CarUi.applyImmersive(this);
        } catch (Exception ignored) {}
        // TTS 初始化曾失敗/無引擎：返回前景時重試一次（使用者可能
        // 已在設定安裝/切換引擎），不必重開助手頁。初始化進行中
        // 由 initTts 防重入擋下；首次 onResume 引擎尚在初始化，
        // ttsInitFailed 為 false、tts 非 null，不會重複初始化。
        if ((ttsInitFailed || tts == null) && !ttsInitializing
                && !destroyed && !isFinishing()) {
            initTts();
        }
        // 從設定下載/移除模型後返回要反映新狀態，不可用 onCreate 快照。
        try {
            boolean wasAvailable = recognitionAvailable;
            modelInstalled = VoiceModel.isInstalled(this);
            recognitionAvailable = modelInstalled
                    || SpeechRecognizer.isRecognitionAvailable(this);
            if (modeText != null) modeText.setText(modeLabel());
            if (titleText != null) titleText.setText(assistantName());
            applySpeechRate();
            // 設定頁改朗讀語言後返回要生效；原本不支援的語言換了要能恢復。
            if (tts != null && ttsReady || tts != null && ttsLangUnsupported) {
                try {
                    int r = tts.setLanguage(ttsLocale());
                    if (r != TextToSpeech.LANG_MISSING_DATA
                            && r != TextToSpeech.LANG_NOT_SUPPORTED) {
                        ttsLangUnsupported = false;
                        if (!ttsInitFailed) ttsReady = true;
                    } else {
                        ttsLangUnsupported = true;
                        ttsReady = false;
                    }
                } catch (Exception ignored) {}
            }
            // keep 開啟就保留本輪；關閉就清掉留存（本輪記憶體紀錄不動，
            // 離開頁面後不留存）。
            if (keepHistory()) persistHistory();
            else {
                try {
                    Prefs.sp(this).edit()
                            .remove("voice_history_json").apply();
                } catch (Exception ignored) {}
            }
            refreshFrequent();
            updateMicVisual();
            if (!listening && !processing && wasAvailable != recognitionAvailable) {
                setStatus(recognitionAvailable ? "點麥克風說話"
                        : "尚未安裝離線語音模型，點上方指令仍可執行",
                        !recognitionAvailable);
                if (!recognitionAvailable && !expanded) setExpanded(true, true);
            }
        } catch (Exception ignored) {}
        try {
            if (waveform != null) waveform.start();
        } catch (Exception ignored) {}
    }

    @Override protected void onPause() {
        resumed = false;
        // 離頁後待處理的 離線理解/AI 結果作廢，不可遲到執行指令。
        understandGen++;
        super.onPause();
        try {
            handler.removeCallbacks(autoStartRunnable);
        } catch (Exception ignored) {}
        try {
            if (waveform != null) waveform.stop();
        } catch (Exception ignored) {}
        try {
            if (listening || processing) {
                cancelQuietly();
                boolean wasActive = listening || processing;
                onListeningEnded();
                if (wasActive && recognitionAvailable) {
                    setStatus("點麥克風說話", false);
                }
            }
        } catch (Exception ignored) {}
        // 不在 onPause 停 TTS、也不取消待 finish：跳頁後朗讀要在背景說完，
        // 說完（或逾時）才 finish 本頁；使用者返回本頁時 onResume 會取消待 finish。
    }

    /** 返回鍵收起助手條（展開中也直接收起，不先收面板）。 */
    @Override public void onBackPressed() {
        dismissAssistant();
    }

    /** 使用者主動收起：取消待朗讀動作後滑出 finish。 */
    private void dismissAssistant() {
        cancelPendingAfterSpeech();
        finish();
    }

    /**
     * 條外觸控：FLAG_NOT_TOUCH_MODAL 使該次觸控照常送達主畫面
     * （點卡片就開卡片、滑動照常），本頁只收到一次 ACTION_OUTSIDE
     * 通知，據此收起助手條，不攔截、不消費主畫面的觸控語意。
     * 代價是條外一下同時完成主畫面操作+收起；聆聽中點條外也會
     * 收起並取消聆聽（onPause 既有行為）。
     * 守衛：進場 350ms 內（入口點按殘留）、權限對話框期間、
     * 已在背景（跳頁待朗讀 finish）時不收起。
     */
    @Override public boolean onTouchEvent(MotionEvent event) {
        try {
            if (event != null
                    && event.getActionMasked() == MotionEvent.ACTION_OUTSIDE) {
                long age = android.os.SystemClock.elapsedRealtime() - createdAtMs;
                if (resumed && !destroyed && !exitAnimating
                        && !permissionPending && age > 350) {
                    dismissAssistant();
                }
                return true;
            }
        } catch (Exception ignored) {}
        return super.onTouchEvent(event);
    }

    /**
     * 入口不變（taskbar 麥克風短按/長按、ACTION_ASSIST）：
     * singleTop 下助手條已開著又被喚起時，auto_listen 直接開始
     * 聆聽，不重建、不重播進場動畫。
     */
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        try {
            setIntent(intent);
            boolean autoListen = intent != null
                    && intent.getBooleanExtra("auto_listen", false)
                    && CarUi.voiceInternalToken().equals(
                            intent.getStringExtra("internal_token"));
            if (autoListen && recognitionAvailable
                    && !listening && !processing && !destroyed) {
                cancelPendingAfterSpeech();
                stopSpeechQuietly();
                useDeviceOnce = false;
                requestListen();
            }
        } catch (Exception ignored) {}
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // configChanges 已宣告 orientation|screenSize，不重建；
        // 更新擷取的完整尺寸（task bounds，非底部條高度）並重套
        // 底部錨定與目前高度（寬度 match_parent 自動跟隨）。
        try {
            if (newConfig != null && newConfig.screenHeightDp > 0) {
                fullScreenHeightDp = newConfig.screenHeightDp;
            }
            if (newConfig != null && newConfig.screenWidthDp > 0) {
                fullScreenWidthDp = newConfig.screenWidthDp;
            }
            configureBottomWindow();
        } catch (Exception ignored) {}
    }

    /**
     * 收起動畫：前景時整條向下滑出再真正 finish（俐落 200ms，
     * 行車 120ms）；背景時（跳頁後朗讀完待 finish）立即 finish，
     * 不在目標頁上播動畫。動畫若被中斷，320ms 逾時兜底 finish，
     * 不讓助手條卡在返回堆疊。重複 finish 在動畫期間忽略。
     */
    @Override public void finish() {
        if (superFinishDone) return;
        if (exitAnimating) return;
        if (destroyed || !resumed || barRoot == null) {
            superFinishDone = true;
            try { overridePendingTransition(0, 0); } catch (Exception ignored) {}
            super.finish();
            return;
        }
        exitAnimating = true;
        try {
            if (heightAnimator != null) {
                heightAnimator.cancel();
                heightAnimator = null;
            }
            int heightPx = getWindow() != null
                    ? getWindow().getAttributes().height
                    : CarUi.dp(this, currentWindowHeightDp());
            barRoot.animate().cancel();
            barRoot.animate().translationY(heightPx)
                    .setDuration(driving ? 120 : 200)
                    .setInterpolator(CarUi.EMPHASIZED)
                    .withEndAction(this::completeExitFinish)
                    .start();
            handler.postDelayed(this::completeExitFinish, 320);
        } catch (Exception e) {
            completeExitFinish();
        }
    }

    private void completeExitFinish() {
        if (superFinishDone) return;
        superFinishDone = true;
        try { overridePendingTransition(0, 0); } catch (Exception ignored) {}
        super.finish();
    }

    @Override protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        // recreate（日夜／行車／外觀）與程序還原時保留聽到的話與結果，
        // 不讓使用者切換模式後面對空白結果。
        try {
            if (heardText != null) {
                outState.putString("heard_text",
                        String.valueOf(heardText.getText()));
            }
            if (resultText != null) {
                outState.putString("result_text",
                        String.valueOf(resultText.getText()));
            }
            // 重建/日夜切換不遺失本輪對話（與 keep 設定無關）。
            outState.putString("history_json", historyJson());
            outState.putString("last_command", lastCommand);
            outState.putBoolean("expanded", expanded);
        } catch (Exception ignored) {}
    }

    @Override protected void onDestroy() {
        destroyed = true;
        // voice_keep_history=false（預設）：離開清除留存紀錄；
        // recreate 的本輪紀錄已由 savedInstanceState 帶走，不受影響。
        try {
            if (!keepHistory()) {
                Prefs.sp(this).edit().remove("voice_history_json").apply();
            }
        } catch (Exception ignored) {}
        understandGen++;
        pendingFinish = false;
        pendingFinishUtteranceId = null;
        pendingFinishTimeout = null;
        pendingRecreate = false;
        pendingRecreateUtteranceId = null;
        pendingRecreateTimeout = null;
        pendingFollowUp = false;
        pendingFollowUpUtteranceId = null;
        pendingFollowUpTimeout = null;
        try {
            if (heightAnimator != null) {
                heightAnimator.cancel();
                heightAnimator = null;
            }
        } catch (Exception ignored) {}
        try {
            handler.removeCallbacksAndMessages(null);
        } catch (Exception ignored) {}
        try {
            if (waveform != null) waveform.stop();
        } catch (Exception ignored) {}
        try {
            if (recognizer != null) {
                recognizer.cancel();
                recognizer.destroy();
                recognizer = null;
            }
        } catch (Exception ignored) {}
        try {
            if (tts != null) {
                tts.stop();
                tts.shutdown();
                tts = null;
            }
        } catch (Exception ignored) {}
        super.onDestroy();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        try {
            if (hasFocus) CarUi.applyImmersive(this);
        } catch (Exception ignored) {}
    }

    // ---------- 聆聽波形 ----------

    /**
     * 縮小波形/呼吸圓（底部條 64dp／行車 80dp）：單一強調色扁平自繪。
     * 閒置緩慢呼吸圓+低波形，
     * 聆聽依音量擴張圓環與波形，理解/執行轉弧，錯誤壓低變紅，
     * 完成靜止綠環。狀態值與 STATE_* 對應。
     */
    private static class WaveformView extends View {
        private static final int BARS = 7;
        private static final float[] SHAPE =
                {0.40f, 0.65f, 0.90f, 1.00f, 0.90f, 0.65f, 0.40f};

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final RectF arcRect = new RectF();
        private final float[] heights = new float[BARS];
        private final Handler handler = new Handler(Looper.getMainLooper());
        private int activeColor = Color.GRAY;
        private int idleColor = Color.GRAY;
        private int errorColor = Color.RED;
        private int doneColor = Color.GREEN;
        private boolean listening;
        private boolean running;
        private int mode; // STATE_*
        private float level;
        private float phase;

        private final Runnable tick = new Runnable() {
            @Override public void run() {
                if (!running) return;
                try {
                    phase += mode == 2 || mode == 3 ? 0.22f : 0.32f;
                    level *= 0.86f;
                    invalidate();
                } catch (Exception ignored) {}
                handler.postDelayed(this, 50);
            }
        };

        WaveformView(Activity a) {
            super(a);
            paint.setStyle(Paint.Style.FILL);
            ringPaint.setStyle(Paint.Style.STROKE);
            for (int i = 0; i < BARS; i++) heights[i] = 0.15f;
        }

        void setColors(int active, int idle, int error, int done) {
            activeColor = active;
            idleColor = idle;
            errorColor = error;
            doneColor = done;
        }

        void setListening(boolean value) {
            listening = value;
            if (!value) level = 0f;
            invalidate();
        }

        void setMode(int state) {
            mode = state;
            invalidate();
        }

        void setLevel(float value) {
            if (value > level) level = value;
        }

        void start() {
            if (running) return;
            running = true;
            handler.post(tick);
        }

        void stop() {
            running = false;
            handler.removeCallbacks(tick);
        }

        @Override protected void onDetachedFromWindow() {
            stop();
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            try {
                float density = getResources().getDisplayMetrics().density;
                float cx = getWidth() / 2f;
                float cy = getHeight() / 2f;
                float maxR = Math.min(getWidth(), getHeight()) / 2f
                        - 4f * density;
                boolean busy = mode == 2 || mode == 3;
                // 呼吸圓環：聆聽依音量擴張，閒置緩慢呼吸。
                float breath = 0.5f + 0.5f * (float) Math.sin(phase * 0.55f);
                float ringR;
                int ringColor;
                int ringAlpha;
                if (listening || mode == 1) {
                    ringR = maxR * (0.72f + 0.26f * Math.max(level, 0.15f)
                            + 0.04f * breath);
                    ringColor = activeColor;
                    ringAlpha = 90 + (int) (120 * Math.min(1f, level + 0.3f));
                } else if (busy) {
                    ringR = maxR * 0.92f;
                    ringColor = activeColor;
                    ringAlpha = 200;
                } else if (mode == 5) {
                    ringR = maxR * 0.82f;
                    ringColor = errorColor;
                    ringAlpha = 160;
                } else if (mode == 4) {
                    ringR = maxR * 0.88f;
                    ringColor = doneColor;
                    ringAlpha = 180;
                } else {
                    ringR = maxR * (0.78f + 0.10f * breath);
                    ringColor = idleColor;
                    ringAlpha = 70 + (int) (50 * breath);
                }
                if (ringR > maxR) ringR = maxR;
                ringPaint.setColor(ringColor);
                ringPaint.setAlpha(ringAlpha);
                ringPaint.setStrokeWidth((listening ? 5f : 3.5f) * density);
                ringPaint.setStrokeCap(Paint.Cap.ROUND);
                if (busy) {
                    arcRect.set(cx - ringR, cy - ringR, cx + ringR, cy + ringR);
                    float startAngle = (phase * 57.3f) % 360f;
                    canvas.drawArc(arcRect, startAngle, 110f, false, ringPaint);
                    ringPaint.setAlpha(60);
                    canvas.drawCircle(cx, cy, ringR, ringPaint);
                } else {
                    canvas.drawCircle(cx, cy, ringR, ringPaint);
                    if (listening || mode == 1) {
                        ringPaint.setAlpha(45);
                        float outer = Math.min(maxR, ringR + 6f * density);
                        canvas.drawCircle(cx, cy, outer, ringPaint);
                    }
                }
                // 中央波形直條：依 view 寬度等比縮放，底部條小尺寸
                // 不溢出呼吸圓（原大尺寸 7/13dp 為上限）。
                float barW = Math.min(7f * density, getWidth() * 0.062f);
                float gap = Math.min(13f * density, getWidth() * 0.088f);
                float totalW = BARS * barW + (BARS - 1) * gap;
                float startX = cx - totalW / 2f;
                float maxH = ringR * 1.35f;
                float minH = 6f * density;
                paint.setColor(mode == 5 ? errorColor
                        : mode == 4 ? doneColor
                        : listening || busy ? activeColor : idleColor);
                paint.setAlpha(listening || busy ? 255 : 150);
                for (int i = 0; i < BARS; i++) {
                    float target;
                    if (listening) {
                        float wave = 0.55f + 0.45f
                                * (float) Math.sin(phase + i * 0.9f);
                        float amp = Math.max(level, 0.18f);
                        target = 0.12f + 0.88f * amp * SHAPE[i] * wave;
                    } else if (busy) {
                        float wave = 0.5f + 0.5f
                                * (float) Math.sin(phase * 1.6f + i * 0.9f);
                        target = 0.18f + 0.42f * SHAPE[i] * wave;
                    } else if (mode == 5) {
                        target = 0.10f;
                    } else {
                        float b = 0.5f + 0.5f
                                * (float) Math.sin(phase * 0.55f + i * 0.7f);
                        target = 0.10f + 0.16f * SHAPE[i] * b;
                    }
                    if (target > 1f) target = 1f;
                    heights[i] += (target - heights[i]) * 0.35f;
                    float h = Math.max(minH, maxH * heights[i]);
                    float x = startX + i * (barW + gap);
                    rect.set(x, cy - h / 2f, x + barW, cy + h / 2f);
                    canvas.drawRoundRect(rect, barW / 2f, barW / 2f, paint);
                }
            } catch (Exception ignored) {}
        }
    }
}
