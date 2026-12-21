package com.ferhad.batteryguard;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

public class MainActivity extends Activity {
    private WebView webview1;
    private Runnable pushStateNow;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        webview1 = new WebView(this);
        setContentView(webview1);

        int night = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        boolean isDark = (night == Configuration.UI_MODE_NIGHT_YES);

        WebSettings ws = webview1.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setUserAgentString(ws.getUserAgentString() + (isDark ? " AppThemeDark" : " AppThemeLight"));

        int bgCol = isDark ? 0xFF000000 : 0xFFFBFAF7;
        webview1.setBackgroundColor(bgCol);
        getWindow().getDecorView().setBackgroundColor(bgCol);
        if (Build.VERSION.SDK_INT >= 21) {
            getWindow().setStatusBarColor(bgCol);
            getWindow().setNavigationBarColor(bgCol);
        }
        if (Build.VERSION.SDK_INT >= 23 && !isDark) {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        }

        pushStateNow = new Runnable() {
            @Override
            public void run() {
                BatteryMonitorService.readSnapshot(MainActivity.this);
                boolean notifOk = true;
                if (Build.VERSION.SDK_INT >= 33) {
                    notifOk = (checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED);
                }
                String melName = BatteryMonitorService.getMelodyName(MainActivity.this)
                    .replace("\\", "\\\\").replace("\"", "\\\"");
                String plug = BatteryMonitorService.lastPlugType
                    .replace("\\", "\\\\").replace("\"", "\\\"");
                String json = "{\"monitoring\":" + BatteryMonitorService.isMonitoring
                    + ",\"alarmRinging\":" + BatteryMonitorService.isAlarmRinging
                    + ",\"testingSound\":" + BatteryMonitorService.isTestingSound
                    + ",\"level\":" + (BatteryMonitorService.lastLevel >= 0 ? BatteryMonitorService.lastLevel : 0)
                    + ",\"charging\":" + BatteryMonitorService.lastCharging
                    + ",\"plugType\":\"" + plug + "\""
                    + ",\"tempC\":" + BatteryMonitorService.lastTempC
                    + ",\"voltageV\":" + BatteryMonitorService.lastVoltageV
                    + ",\"targetPct\":" + BatteryMonitorService.getTargetPct(MainActivity.this)
                    + ",\"delayMin\":" + BatteryMonitorService.getDelayMin(MainActivity.this)
                    + ",\"delayRemainingMs\":" + BatteryMonitorService.currentDelayRemainingMs()
                    + ",\"loopSound\":" + BatteryMonitorService.getLoopSound(MainActivity.this)
                    + ",\"vibrate\":" + BatteryMonitorService.getVibrate(MainActivity.this)
                    + ",\"alarmStream\":" + BatteryMonitorService.getAlarmStream(MainActivity.this)
                    + ",\"customMelody\":" + BatteryMonitorService.hasCustomMelody(MainActivity.this)
                    + ",\"melodyName\":\"" + melName + "\""
                    + ",\"notifGranted\":" + notifOk
                    + ",\"api\":" + Build.VERSION.SDK_INT + "}";
                webview1.evaluateJavascript("window.onNativeBatteryUpdate && window.onNativeBatteryUpdate(" + json + ");", null);
            }
        };

        BatteryMonitorService.listener = new BatteryMonitorService.StateListener() {
            @Override
            public void onBatteryState() {
                runOnUiThread(pushStateNow);
            }
        };

        webview1.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                pushStateNow.run();
            }
        });

        webview1.addJavascriptInterface(new Object() {
            @JavascriptInterface
            public void startMonitoring() {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (Build.VERSION.SDK_INT >= 33 &&
                            checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
                            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 3001);
                        }
                        BatteryMonitorService.startMonitoring(MainActivity.this);
                        pushStateNow.run();
                    }
                });
            }

            @JavascriptInterface
            public void stopMonitoring() {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        BatteryMonitorService.stopMonitoring(MainActivity.this);
                        pushStateNow.run();
                    }
                });
            }

            @JavascriptInterface
            public void stopAlarm() {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        BatteryMonitorService.stopAlarmOnly(MainActivity.this);
                        pushStateNow.run();
                    }
                });
            }

            @JavascriptInterface
            public void toggleTestSound() {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        BatteryMonitorService.toggleTestSound(MainActivity.this);
                        pushStateNow.run();
                    }
                });
            }

            @JavascriptInterface
            public void setTargetPct(final int pct) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        int p = Math.max(50, Math.min(100, pct));
                        BatteryMonitorService.prefs(MainActivity.this).edit().putInt(BatteryMonitorService.KEY_TARGET, p).apply();
                        BatteryMonitorService.notifySettingsChanged(MainActivity.this);
                        pushStateNow.run();
                    }
                });
            }

            @JavascriptInterface
            public void setDelayMin(final int mins) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        int d = Math.max(0, Math.min(60, mins));
                        BatteryMonitorService.prefs(MainActivity.this).edit().putInt(BatteryMonitorService.KEY_DELAY_MIN, d).apply();
                        BatteryMonitorService.notifySettingsChanged(MainActivity.this);
                        pushStateNow.run();
                    }
                });
            }

            @JavascriptInterface
            public void setLoopSound(final boolean v) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        BatteryMonitorService.prefs(MainActivity.this).edit().putBoolean(BatteryMonitorService.KEY_LOOP, v).apply();
                        pushStateNow.run();
                    }
                });
            }

            @JavascriptInterface
            public void setVibrate(final boolean v) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        BatteryMonitorService.prefs(MainActivity.this).edit().putBoolean(BatteryMonitorService.KEY_VIBRATE, v).apply();
                        pushStateNow.run();
                    }
                });
            }

            @JavascriptInterface
            public void setAlarmStream(final boolean v) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        BatteryMonitorService.prefs(MainActivity.this).edit().putBoolean(BatteryMonitorService.KEY_ALARM_STREAM, v).apply();
                        pushStateNow.run();
                    }
                });
            }

            @JavascriptInterface
            public void pickMelody() {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                            i.addCategory(Intent.CATEGORY_OPENABLE);
                            i.setType("audio/*");
                            startActivityForResult(i, 3002);
                        } catch (Throwable e) {
                            Toast.makeText(MainActivity.this, "Не удалось открыть выбор файла", Toast.LENGTH_SHORT).show();
                        }
                    }
                });
            }

            @JavascriptInterface
            public void resetMelody() {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        BatteryMonitorService.stopPreviewSound();
                        BatteryMonitorService.clearCustomMelody(MainActivity.this);
                        pushStateNow.run();
                    }
                });
            }

            @JavascriptInterface
            public String getState() {
                BatteryMonitorService.readSnapshot(MainActivity.this);
                boolean notifOk = true;
                if (Build.VERSION.SDK_INT >= 33) {
                    notifOk = (checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED);
                }
                String melName = BatteryMonitorService.getMelodyName(MainActivity.this)
                    .replace("\\", "\\\\").replace("\"", "\\\"");
                String plug = BatteryMonitorService.lastPlugType
                    .replace("\\", "\\\\").replace("\"", "\\\"");
                return "{\"monitoring\":" + BatteryMonitorService.isMonitoring
                    + ",\"alarmRinging\":" + BatteryMonitorService.isAlarmRinging
                    + ",\"testingSound\":" + BatteryMonitorService.isTestingSound
                    + ",\"level\":" + (BatteryMonitorService.lastLevel >= 0 ? BatteryMonitorService.lastLevel : 0)
                    + ",\"charging\":" + BatteryMonitorService.lastCharging
                    + ",\"plugType\":\"" + plug + "\""
                    + ",\"tempC\":" + BatteryMonitorService.lastTempC
                    + ",\"voltageV\":" + BatteryMonitorService.lastVoltageV
                    + ",\"targetPct\":" + BatteryMonitorService.getTargetPct(MainActivity.this)
                    + ",\"delayMin\":" + BatteryMonitorService.getDelayMin(MainActivity.this)
                    + ",\"delayRemainingMs\":" + BatteryMonitorService.currentDelayRemainingMs()
                    + ",\"loopSound\":" + BatteryMonitorService.getLoopSound(MainActivity.this)
                    + ",\"vibrate\":" + BatteryMonitorService.getVibrate(MainActivity.this)
                    + ",\"alarmStream\":" + BatteryMonitorService.getAlarmStream(MainActivity.this)
                    + ",\"customMelody\":" + BatteryMonitorService.hasCustomMelody(MainActivity.this)
                    + ",\"melodyName\":\"" + melName + "\""
                    + ",\"notifGranted\":" + notifOk
                    + ",\"api\":" + Build.VERSION.SDK_INT + "}";
            }

            @JavascriptInterface
            public void openNotifSettings() {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                            i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
                            startActivity(i);
                        } catch (Throwable ignored) {}
                    }
                });
            }
        }, "AndroidInterface");

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 3001);
        }

        webview1.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (BatteryMonitorService.lastError != null && !BatteryMonitorService.lastError.isEmpty()) {
            Toast.makeText(this, BatteryMonitorService.lastError, Toast.LENGTH_LONG).show();
            BatteryMonitorService.lastError = "";
        }
        webview1.evaluateJavascript("if(window.AndroidInterface && window.onNativeBatteryUpdate){window.onNativeBatteryUpdate(JSON.parse(window.AndroidInterface.getState()));}", null);
    }

    @Override
    public void onBackPressed() {
        webview1.evaluateJavascript("window.appGoBack ? window.appGoBack() : false", new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String val) {
                if (!"true".equals(val)) {
                    finish();
                }
            }
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 3002 && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            try {
                String displayName = "Своя мелодия";
                Cursor cur = getContentResolver().query(uri, null, null, null, null);
                if (cur != null) {
                    try {
                        int idx = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                        if (idx >= 0 && cur.moveToFirst()) {
                            String n = cur.getString(idx);
                            if (n != null && !n.trim().isEmpty()) displayName = n.trim();
                        }
                    } finally {
                        cur.close();
                    }
                }
                File tmpFile = new File(getFilesDir(), BatteryMonitorService.CUSTOM_AUDIO_FILENAME + ".tmp");
                File outFile = new File(getFilesDir(), BatteryMonitorService.CUSTOM_AUDIO_FILENAME);
                InputStream in = getContentResolver().openInputStream(uri);
                FileOutputStream out = new FileOutputStream(tmpFile);
                long copied = 0L;
                try {
                    byte[] buf = new byte[8192];
                    int len;
                    while ((len = in.read(buf)) > 0) {
                        out.write(buf, 0, len);
                        copied += len;
                    }
                    out.flush();
                } finally {
                    try { in.close(); } catch (Throwable ignored) {}
                    try { out.close(); } catch (Throwable ignored) {}
                }
                if (copied <= 128L || !tmpFile.renameTo(outFile)) {
                    tmpFile.delete();
                    throw new IOException("Файл пуст или не сохранён");
                }
                BatteryMonitorService.stopPreviewSound();
                BatteryMonitorService.prefs(this).edit().putString(BatteryMonitorService.KEY_CUSTOM_NAME, displayName).apply();
                Toast.makeText(this, "Мелодия сохранена: " + displayName, Toast.LENGTH_SHORT).show();
                webview1.evaluateJavascript("if(window.AndroidInterface && window.onNativeBatteryUpdate){window.onNativeBatteryUpdate(JSON.parse(window.AndroidInterface.getState()));}", null);
            } catch (Throwable e) {
                Toast.makeText(this, "Ошибка загрузки аудио: " + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        }
    }
}
