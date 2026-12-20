package ee.kodu.seinapaneel;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.app.admin.DevicePolicyManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** Täisekraanil Home Assistant koos kaugjuhtimisega Home Assistantist. */
@SuppressWarnings("deprecation")
public class MainActivity extends Activity {
    public static MainActivity instance;

    /** Home Assistanti abiolemid, kuhu tahvel oma oleku saadab. */
    private static final Map<String, String> TARGETS = new HashMap<String, String>();

    static {
        TARGETS.put("battery", "input_number.seinapaneel_aku");
        TARGETS.put("light", "input_number.seinapaneel_valgus");
        TARGETS.put("motion", "input_boolean.seinapaneel_liikumine");
        TARGETS.put("screen", "input_boolean.seinapaneel_ekraan");
        TARGETS.put("charging", "input_boolean.seinapaneel_laeb");
        TARGETS.put("camera_url", "input_text.seinapaneel_kaamera");
        TARGETS.put("lock", "input_boolean.seinapaneel_lukk");
    }

    private static final String COMMAND_ENTITY = "input_text.seinapaneel_kask";

    /** Seob lehe Home Assistanti ühendusega: kuulab käske ja võimaldab olekut saata. */
    private static final String BRIDGE_JS =
            "(function(){try{"
            + "var ha=document.querySelector('home-assistant');"
            + "if(!ha||!ha.hass||!ha.hass.connection){return 'wait';}"
            + "var c=ha.hass.connection;"
            + "if(window.__spConn===c){return 'ok';}"
            + "window.__spConn=c;"
            + "window.__spCall=function(d,s,data){return c.sendMessagePromise({type:'call_service',domain:d,service:s,service_data:data}).catch(function(){});};"
            + "var last=null;"
            + "c.subscribeMessage(function(ev){"
            + "var e=null;"
            + "if(ev.a&&ev.a['" + COMMAND_ENTITY + "']){e=ev.a['" + COMMAND_ENTITY + "'].s;}"
            + "else if(ev.c&&ev.c['" + COMMAND_ENTITY + "']&&ev.c['" + COMMAND_ENTITY + "']['+']){e=ev.c['" + COMMAND_ENTITY + "']['+'].s;}"
            + "if(e===null||e===undefined){return;}"
            + "if(last!==null&&e!==last){SP.command(e);}"
            + "last=e;"
            + "},{type:'subscribe_entities',entity_ids:['" + COMMAND_ENTITY + "']});"
            + "SP.connected();"
            + "return 'bound';"
            + "}catch(err){return 'err '+err;}})()";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Map<String, String> sent = new HashMap<String, String>();
    private final Map<String, String> pending = new HashMap<String, String>();

    private FrameLayout root;
    private WebView web;
    private TextView errorView;
    private TextToSpeech tts;
    private boolean ttsReady = false;
    private boolean mainFrameError = false;
    private int notReadyChecks = 0;
    private int cornerTaps = 0;
    private long firstTap = 0;
    private int rightTaps = 0;
    private long rightFirstTap = 0;

    // Lukurežiim: lapsed ei pääse rakendusest välja.
    private static final long UNLOCK_MS = 10 * 60 * 1000;
    private boolean locked = true;
    private long unlockUntil = 0;
    private boolean allowLeave = false;
    private boolean dialogOpen = false;
    private TextView lockBanner;

    /** Teeb Home Assistanti nupuikoonid alati ümaraks (ka siis, kui card-mod jõuab hiljem). */
    private static final String ROUND_JS =
            "(function(){var n=0;function w(r){if(!r)return;var a=r.querySelectorAll('*');"
            + "for(var i=0;i<a.length;i++){var e=a[i];if(e.tagName==='HA-TILE-ICON'&&e.shadowRoot){"
            + "var c=e.shadowRoot.querySelector('.container');if(c&&c.style.borderRadius!=='50%'){"
            + "c.style.borderRadius='50%';n++;}}if(e.shadowRoot)w(e.shadowRoot);}}"
            + "w(document);return n;})()";

    private final Runnable bridgeLoop = new Runnable() {
        @Override
        public void run() {
            bind();
            web.evaluateJavascript(ROUND_JS, null);
            handler.postDelayed(this, 10000);
        }
    };

    private final Runnable lockLoop = new Runnable() {
        @Override
        public void run() {
            if (!locked && SystemClock.elapsedRealtime() >= unlockUntil) {
                lock();
            }
            updateBanner();
            handler.postDelayed(this, 15000);
        }
    };

    private final Runnable backToFront = new Runnable() {
        @Override
        public void run() {
            if (locked && !allowLeave && Panel.screenOn(MainActivity.this)) {
                Intent i = new Intent(MainActivity.this, MainActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                try {
                    startActivity(i);
                } catch (Exception ignored) {
                }
            }
        }
    };

    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            checkHealth();
            handler.postDelayed(this, 30000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        instance = this;
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window w = getWindow();
        w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            w.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        web = new WebView(this);
        web.setBackgroundColor(Color.BLACK);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setTextZoom(100);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        WebView.setWebContentsDebuggingEnabled(true);
        web.addJavascriptInterface(new Bridge(), "SP");
        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                if (!mainFrameError) {
                    errorView.setVisibility(View.GONE);
                }
                sent.clear();
                handler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        bind();
                    }
                }, 3000);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) {
                    mainFrameError = true;
                    showError("Home Assistant ei vasta (" + error.getDescription() + "). Proovin uuesti…");
                    handler.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            reload();
                        }
                    }, 15000);
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return false;
            }
        });
        root.addView(web, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        errorView = new TextView(this);
        errorView.setTextColor(Color.WHITE);
        errorView.setBackgroundColor(Color.BLACK);
        errorView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        errorView.setGravity(Gravity.CENTER);
        errorView.setVisibility(View.GONE);
        root.addView(errorView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // Nähtamatu nurk: 7 puudutust vasakus ülanurgas avab seaded.
        View corner = new View(this);
        corner.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cornerTap();
            }
        });
        root.addView(corner, new FrameLayout.LayoutParams(dp(70), dp(70), Gravity.TOP | Gravity.START));

        // Nähtamatu nurk paremal üleval: 7 puudutust küsib lukurežiimist väljumist.
        View rightCorner = new View(this);
        rightCorner.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                rightCornerTap();
            }
        });
        root.addView(rightCorner, new FrameLayout.LayoutParams(dp(70), dp(70), Gravity.TOP | Gravity.END));

        lockBanner = new TextView(this);
        lockBanner.setTextColor(Color.WHITE);
        lockBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        lockBanner.setBackgroundColor(0xCC3E6AE1);
        lockBanner.setPadding(dp(14), dp(6), dp(14), dp(6));
        lockBanner.setVisibility(View.GONE);
        lockBanner.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                lock();
            }
        });
        root.addView(lockBanner, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));

        setContentView(root);
        hideSystemUi();
        applyBrightness(Panel.prefs(this).getInt(Panel.KEY_BRIGHTNESS, -1));

        tts = new TextToSpeech(this, new TextToSpeech.OnInitListener() {
            @Override
            public void onInit(int status) {
                ttsReady = status == TextToSpeech.SUCCESS;
                if (ttsReady) {
                    int r = tts.setLanguage(new Locale("et", "EE"));
                    if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                        tts.setLanguage(Locale.getDefault());
                    }
                }
            }
        });

        web.loadUrl(Panel.url(this));
        handler.postDelayed(bridgeLoop, 5000);
        handler.postDelayed(watchdog, 30000);

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            allowLeave = true;
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
        } else {
            Panel.startService(this);
        }

        // Käivitamisel alati lukus.
        lock();
        handler.postDelayed(lockLoop, 15000);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        allowLeave = false;
        Panel.startService(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.removeCallbacks(backToFront);
        hideSystemUi();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (locked && !allowLeave) {
            handler.removeCallbacks(backToFront);
            handler.postDelayed(backToFront, 400);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            hideSystemUi();
        } else if (locked && !allowLeave && !dialogOpen) {
            // Teavituste riba või kiirseaded avati: sulge kohe.
            closeSystemDialogs();
        }
    }

    private void closeSystemDialogs() {
        try {
            sendBroadcast(new Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS));
        } catch (Exception ignored) {
        }
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (locked && !allowLeave && !hasWindowFocus()) {
                    try {
                        sendBroadcast(new Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS));
                    } catch (Exception ignored) {
                    }
                }
            }
        }, 300);
    }

    private boolean deviceOwner() {
        DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(Context.DEVICE_POLICY_SERVICE);
        return dpm != null && dpm.isDeviceOwnerApp(getPackageName());
    }

    /** Lülitab lukurežiimi sisse. */
    void lock() {
        locked = true;
        unlockUntil = 0;
        allowLeave = false;
        if (deviceOwner()) {
            try {
                DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(Context.DEVICE_POLICY_SERVICE);
                dpm.setLockTaskPackages(Panel.admin(this), new String[]{getPackageName()});
                startLockTask();
            } catch (Exception ignored) {
            }
        }
        updateBanner();
        report("lock", "on");
        hideSystemUi();
    }

    /** Lukurežiim maha 10 minutiks. */
    void unlock() {
        locked = false;
        unlockUntil = SystemClock.elapsedRealtime() + UNLOCK_MS;
        handler.removeCallbacks(backToFront);
        if (deviceOwner()) {
            try {
                stopLockTask();
            } catch (Exception ignored) {
            }
        }
        updateBanner();
        report("lock", "off");
    }

    private void updateBanner() {
        if (lockBanner == null) {
            return;
        }
        if (locked) {
            lockBanner.setVisibility(View.GONE);
        } else {
            long left = Math.max(0, unlockUntil - SystemClock.elapsedRealtime());
            long min = (left + 59999) / 60000;
            lockBanner.setText("Lukk maas · lukustub " + min + " min pärast · puuduta, et kohe lukustada");
            lockBanner.setVisibility(View.VISIBLE);
        }
    }

    private void rightCornerTap() {
        long now = SystemClock.elapsedRealtime();
        if (now - rightFirstTap > 4000) {
            rightFirstTap = now;
            rightTaps = 0;
        }
        if (++rightTaps >= 7) {
            rightTaps = 0;
            if (!locked) {
                lock();
                return;
            }
            dialogOpen = true;
            new AlertDialog.Builder(this)
                    .setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
                        @Override
                        public void onDismiss(android.content.DialogInterface d) {
                            dialogOpen = false;
                            hideSystemUi();
                        }
                    })
                    .setTitle("Lukurežiim")
                    .setMessage("Välju lukurežiimist? Lukk läheb 10 minuti pärast ise uuesti peale.")
                    .setPositiveButton("Välju", new android.content.DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(android.content.DialogInterface d, int which) {
                            unlock();
                        }
                    })
                    .setNegativeButton("Tühista", null)
                    .show();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        hideSystemUi();
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (tts != null) {
            tts.shutdown();
        }
        if (web != null) {
            web.destroy();
        }
        if (instance == this) {
            instance = null;
        }
        super.onDestroy();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void hideSystemUi() {
        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
            WindowInsetsController c = w.getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            w.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN);
        }
    }

    private void showError(String text) {
        errorView.setText(text);
        errorView.setVisibility(View.VISIBLE);
    }

    private void reload() {
        mainFrameError = false;
        String current = web.getUrl();
        if (current == null || current.startsWith("data:") || current.equals("about:blank")) {
            web.loadUrl(Panel.url(this));
        } else {
            web.reload();
        }
    }

    /** Laeb lehe uuesti, kui Home Assistant pole pikalt laadinud. */
    private void checkHealth() {
        String url = web.getUrl();
        if (url != null && url.contains("/auth/")) {
            notReadyChecks = 0;
            return;
        }
        web.evaluateJavascript(
                "(function(){var h=document.querySelector('home-assistant');return !!(h&&h.hass&&h.hass.connected!==false);})()",
                new android.webkit.ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String value) {
                        if ("true".equals(value)) {
                            notReadyChecks = 0;
                        } else if (++notReadyChecks >= 3) {
                            notReadyChecks = 0;
                            reload();
                        }
                    }
                });
    }

    private void bind() {
        if (web == null) {
            return;
        }
        web.evaluateJavascript(BRIDGE_JS, null);
    }

    /** Ekraan äratati (liikumine või käsk). */
    public void onWoken() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
                if (km != null && km.isKeyguardLocked()) {
                    km.requestDismissKeyguard(MainActivity.this, null);
                }
                hideSystemUi();
            }
        });
    }

    private void screenOff() {
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (!Panel.lockNow(this)) {
            // Ilma administraatori loata: kõige tumedam heledus, Android kustutab ekraani oma ajalõpuga.
            applyBrightness(0);
        }
    }

    /** 0–100, või -1 = süsteemi heledus. */
    private void applyBrightness(int percent) {
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        if (percent < 0) {
            lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        } else {
            lp.screenBrightness = Math.max(0.01f, Math.min(1f, percent / 100f));
        }
        getWindow().setAttributes(lp);
    }

    /** Täidab Home Assistantist tulnud käsu. Kuju: "käsk:väärtus|id". */
    void handleCommand(String raw) {
        if (raw == null) {
            return;
        }
        String cmd = raw;
        int bar = cmd.lastIndexOf('|');
        if (bar >= 0) {
            cmd = cmd.substring(0, bar);
        }
        cmd = cmd.trim();
        if (cmd.isEmpty() || cmd.equals("unknown")) {
            return;
        }
        String arg = "";
        int colon = cmd.indexOf(':');
        if (colon >= 0) {
            arg = cmd.substring(colon + 1).trim();
            cmd = cmd.substring(0, colon).trim();
        }
        cmd = cmd.toLowerCase(Locale.ROOT);
        SharedPreferences.Editor e = Panel.prefs(this).edit();
        switch (cmd) {
            case "screen_on":
                Panel.wake(this);
                break;
            case "screen_off":
                screenOff();
                break;
            case "brightness":
                try {
                    int b = Integer.parseInt(arg);
                    e.putInt(Panel.KEY_BRIGHTNESS, b).apply();
                    applyBrightness(b);
                } catch (NumberFormatException ignored) {
                }
                break;
            case "reload":
                reload();
                break;
            case "url":
                loadPath(arg);
                break;
            case "tts":
                if (ttsReady && !arg.isEmpty()) {
                    tts.speak(arg, TextToSpeech.QUEUE_FLUSH, null, "seinapaneel");
                }
                break;
            case "motion":
                e.putBoolean(Panel.KEY_MOTION, "on".equals(arg)).apply();
                break;
            case "wake_on_motion":
                e.putBoolean(Panel.KEY_WAKE_ON_MOTION, "on".equals(arg)).apply();
                break;
            case "sensitivity":
                try {
                    e.putInt(Panel.KEY_SENSITIVITY, Math.max(1, Math.min(100, Integer.parseInt(arg)))).apply();
                } catch (NumberFormatException ignored) {
                }
                break;
            case "lock":
                lock();
                break;
            case "unlock":
                unlock();
                break;
            case "status":
                if (PanelService.instance != null) {
                    PanelService.instance.reportAll();
                }
                break;
            default:
                break;
        }
    }

    private void loadPath(String arg) {
        if (arg.isEmpty()) {
            return;
        }
        if (arg.startsWith("http://") || arg.startsWith("https://")) {
            web.loadUrl(arg);
            return;
        }
        Uri base = Uri.parse(Panel.url(this));
        String origin = base.getScheme() + "://" + base.getEncodedAuthority();
        web.loadUrl(origin + (arg.startsWith("/") ? arg : "/" + arg));
    }

    /** Saadab tahvli oleku Home Assistanti (ainult muutunud väärtused). */
    public void report(final String key, final String value) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (value.equals(sent.get(key))) {
                    return;
                }
                pending.put(key, value);
                flush();
            }
        });
    }

    private void flush() {
        if (web == null || pending.isEmpty()) {
            return;
        }
        StringBuilder js = new StringBuilder("(function(){if(!window.__spCall){return false;}");
        for (Map.Entry<String, String> en : pending.entrySet()) {
            String entity = TARGETS.get(en.getKey());
            if (entity == null) {
                continue;
            }
            String v = en.getValue();
            if (entity.startsWith("input_text.")) {
                js.append("__spCall('input_text','set_value',{entity_id:'").append(entity)
                        .append("',value:").append(org.json.JSONObject.quote(v)).append("});");
            } else if (entity.startsWith("input_boolean.")) {
                js.append("__spCall('input_boolean','").append("on".equals(v) ? "turn_on" : "turn_off")
                        .append("',{entity_id:'").append(entity).append("'});");
            } else {
                js.append("__spCall('input_number','set_value',{entity_id:'").append(entity)
                        .append("',value:").append(v.replaceAll("[^0-9.\\-]", "")).append("});");
            }
        }
        js.append("return true;})()");
        final Map<String, String> batch = new HashMap<String, String>(pending);
        web.evaluateJavascript(js.toString(), new android.webkit.ValueCallback<String>() {
            @Override
            public void onReceiveValue(String result) {
                if ("true".equals(result)) {
                    for (Map.Entry<String, String> en : batch.entrySet()) {
                        sent.put(en.getKey(), en.getValue());
                        if (en.getValue().equals(pending.get(en.getKey()))) {
                            pending.remove(en.getKey());
                        }
                    }
                }
            }
        });
    }

    private void cornerTap() {
        long now = SystemClock.elapsedRealtime();
        if (now - firstTap > 4000) {
            firstTap = now;
            cornerTaps = 0;
        }
        if (++cornerTaps >= 7) {
            cornerTaps = 0;
            if (locked) {
                // Lukus olles seadeid ei avata.
                return;
            }
            showSettings();
        }
    }

    /** Seadete aken (7 puudutust vasakus ülanurgas). */
    private void showSettings() {
        final SharedPreferences p = Panel.prefs(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        box.setPadding(pad, pad, pad, pad);

        TextView l1 = new TextView(this);
        l1.setText("Avaleht (Home Assistanti aadress)");
        box.addView(l1);
        final EditText url = new EditText(this);
        url.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        url.setText(Panel.url(this));
        box.addView(url);

        final CheckBox motion = new CheckBox(this);
        motion.setText("Liikumisandur (esikaamera)");
        motion.setChecked(p.getBoolean(Panel.KEY_MOTION, true));
        box.addView(motion);

        final CheckBox wake = new CheckBox(this);
        wake.setText("Liikumine äratab ekraani");
        wake.setChecked(p.getBoolean(Panel.KEY_WAKE_ON_MOTION, true));
        box.addView(wake);

        final TextView l2 = new TextView(this);
        final SeekBar sens = new SeekBar(this);
        sens.setMax(100);
        sens.setProgress(p.getInt(Panel.KEY_SENSITIVITY, 50));
        l2.setText("Liikumisanduri tundlikkus: " + sens.getProgress());
        sens.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                l2.setText("Liikumisanduri tundlikkus: " + progress);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
        box.addView(l2);
        box.addView(sens);

        TextView admin = new TextView(this);
        admin.setText(Panel.adminActive(this)
                ? "Ekraani väljalülitus: lubatud"
                : "Ekraani väljalülitus: EI OLE lubatud (vajuta allpool nuppu)");
        admin.setPadding(0, dp(12), 0, 0);
        box.addView(admin);

        addButton(box, "Luba ekraani väljalülitus", new Runnable() {
            @Override
            public void run() {
                Intent i = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
                i.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, Panel.admin(MainActivity.this));
                i.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                        "Seinapaneel saab ekraani Home Assistanti käsul päriselt välja lülitada.");
                startActivity(i);
            }
        });
        TextView overlay = new TextView(this);
        overlay.setText(Settings.canDrawOverlays(this)
                ? "Lukurežiimi luba (teiste rakenduste peal kuvamine): lubatud"
                : "Lukurežiimi luba: EI OLE lubatud – ilma selleta saab lukust mööda (vajuta allpool nuppu)");
        overlay.setPadding(0, dp(12), 0, 0);
        box.addView(overlay);
        addButton(box, "Luba lukurežiim (kuvamine teiste rakenduste peal)", new Runnable() {
            @Override
            public void run() {
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            }
        });
        addButton(box, "Vali avaekraani rakendus", new Runnable() {
            @Override
            public void run() {
                startActivity(new Intent(Settings.ACTION_HOME_SETTINGS));
            }
        });
        addButton(box, "Androidi seaded", new Runnable() {
            @Override
            public void run() {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            }
        });
        addButton(box, "Laadi leht uuesti", new Runnable() {
            @Override
            public void run() {
                reload();
            }
        });

        TextView ver = new TextView(this);
        String v = "?";
        try {
            v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception ignored) {
        }
        ver.setText("Versioon " + v);
        ver.setPadding(0, dp(12), 0, 0);
        box.addView(ver);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(box);

        new AlertDialog.Builder(this)
                .setTitle("Seinapaneeli seaded")
                .setView(scroll)
                .setPositiveButton("Salvesta", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        String newUrl = url.getText().toString().trim();
                        boolean urlChanged = !newUrl.equals(Panel.url(MainActivity.this));
                        p.edit()
                                .putString(Panel.KEY_URL, newUrl)
                                .putBoolean(Panel.KEY_MOTION, motion.isChecked())
                                .putBoolean(Panel.KEY_WAKE_ON_MOTION, wake.isChecked())
                                .putInt(Panel.KEY_SENSITIVITY, Math.max(1, sens.getProgress()))
                                .apply();
                        if (urlChanged) {
                            web.loadUrl(Panel.url(MainActivity.this));
                        }
                        hideSystemUi();
                    }
                })
                .setNegativeButton("Sulge", null)
                .show();
    }

    private void addButton(LinearLayout box, String text, final Runnable action) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                action.run();
            }
        });
        box.addView(b);
    }

    /** Lehe JavaScripti sild. */
    private class Bridge {
        @JavascriptInterface
        public void command(final String value) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    handleCommand(value);
                }
            });
        }

        @JavascriptInterface
        public void connected() {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    sent.clear();
                    if (PanelService.instance != null) {
                        PanelService.instance.reportAll();
                    }
                }
            });
        }
    }
}
