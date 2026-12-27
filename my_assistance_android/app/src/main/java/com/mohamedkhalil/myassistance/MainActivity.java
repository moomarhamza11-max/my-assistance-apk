package com.mohamedkhalil.myassistance;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.MediaRecorder;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.text.format.Formatter;
import android.util.Base64;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.activity.result.ActivityResultLauncher;
import com.journeyapps.barcodescanner.ScanContract;
import com.journeyapps.barcodescanner.ScanOptions;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends AppCompatActivity {
    private static final String PREFS = "my_assistance_prefs";
    private static final String KEY_URL = "server_url";
    private static final String KEY_PIN = "server_pin";
    private static final int REQ_AUDIO = 101;
    private static final int REQ_FILE = 102;

    private WebView webView;
    private LinearLayout setupPanel;
    private EditText inputUrl;
    private EditText inputPin;
    private TextView scanStatus;
    private Button btnScan;
    private ImageButton btnSettings;
    private ValueCallback<Uri[]> filePathCallback;

    // Native in-app voice recorder (NO jumping out to phone's Sound Recorder!)
    private MediaRecorder recorder;
    private File recFile;
    private boolean isRecording = false;
    private ExecutorService scanPool;
    private final ActivityResultLauncher<ScanOptions> qrLauncher =
            registerForActivityResult(new ScanContract(), result -> {
                if (result != null && result.getContents() != null) {
                    if (!handleQrPayload(result.getContents())) {
                        Toast.makeText(MainActivity.this, "الرمز غير صالح — امسح رمز QR من نافذة «موبايل» على الكمبيوتر", Toast.LENGTH_LONG).show();
                    }
                }
            });

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        webView = findViewById(R.id.webview);
        setupPanel = findViewById(R.id.setupPanel);
        inputUrl = findViewById(R.id.inputUrl);
        inputPin = findViewById(R.id.inputPin);
        scanStatus = findViewById(R.id.scanStatus);
        btnScan = findViewById(R.id.btnScan);
        Button btnConnect = findViewById(R.id.btnConnect);
        btnSettings = findViewById(R.id.btnSettings);

        ensureAudioPermission();

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        // Expose native in-app recorder to MOBILE_REMOTE_HTML (window.AndroidVoice)
        webView.addJavascriptInterface(new NativeVoiceBridge(), "AndroidVoice");
        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> request.grant(request.getResources()));
            }

            @Override
            public boolean onShowFileChooser(WebView wv, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (filePathCallback != null) filePathCallback.onReceiveValue(null);
                filePathCallback = cb;
                try {
                    Intent i = params.createIntent();
                    startActivityForResult(i, REQ_FILE);
                } catch (Exception e) {
                    Intent audio = new Intent(Intent.ACTION_GET_CONTENT);
                    audio.setType("audio/*");
                    startActivityForResult(Intent.createChooser(audio, "اختر التسجيل الصوتي"), REQ_FILE);
                }
                return true;
            }
        });

        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String savedUrl = prefs.getString(KEY_URL, "");
        String savedPin = prefs.getString(KEY_PIN, "");
        inputUrl.setText(savedUrl);
        inputPin.setText(savedPin);

        Button btnQrScan = findViewById(R.id.btnQrScan);
        if (btnQrScan != null) {
            btnQrScan.setOnClickListener(v -> startInAppQrScan());
        }
        btnScan.setOnClickListener(v -> discoverPcOnWifi());

        btnConnect.setOnClickListener(v -> {
            String url = inputUrl.getText().toString().trim();
            String pin = inputPin.getText().toString().trim();
            if (url.isEmpty() || pin.isEmpty()) {
                Toast.makeText(this, "اضغط «بحث تلقائي» أو أدخل عنوان الكمبيوتر ورمز PIN", Toast.LENGTH_SHORT).show();
                return;
            }
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                url = "http://" + url;
            }
            if (url.endsWith("/")) url = url.substring(0, url.length() - 1);
            prefs.edit().putString(KEY_URL, url).putString(KEY_PIN, pin).apply();
            openServer(url, pin);
        });

        btnSettings.setOnClickListener(v -> {
            releaseRecorder();
            webView.setVisibility(View.GONE);
            btnSettings.setVisibility(View.GONE);
            setupPanel.setVisibility(View.VISIBLE);
        });

        // Handle direct QR deep-link (myassistance://connect?h=IP&t=PORT&p=PIN)
        if (!handleDeepLink(getIntent())) {
            // Instant auto-connect on every launch!
            if (!savedUrl.isEmpty() && !savedPin.isEmpty()) {
                openServer(savedUrl, savedPin);
            }
        }
    }

    private boolean hasAudioPermission() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void ensureAudioPermission() {
        if (!hasAudioPermission()) {
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.RECORD_AUDIO}, REQ_AUDIO);
        }
    }

    // ---- Native In-App Audio Bridge (records .m4a directly inside app!) ----
    public class NativeVoiceBridge {
        @JavascriptInterface
        public boolean isAvailable() {
            return true;
        }

        @JavascriptInterface
        public boolean startRecording() {
            if (!hasAudioPermission()) {
                runOnUiThread(() -> ensureAudioPermission());
                return false;
            }
            try {
                releaseRecorder();
                recFile = new File(getCacheDir(), "myassist_voice_" + System.currentTimeMillis() + ".m4a");
                MediaRecorder mr;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    mr = new MediaRecorder(MainActivity.this);
                } else {
                    mr = new MediaRecorder();
                }
                mr.setAudioSource(MediaRecorder.AudioSource.MIC);
                mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                mr.setAudioEncodingBitRate(64000);
                mr.setAudioSamplingRate(16000);
                mr.setOutputFile(recFile.getAbsolutePath());
                mr.prepare();
                mr.start();
                recorder = mr;
                isRecording = true;
                return true;
            } catch (Exception e) {
                releaseRecorder();
                emitVoiceError("تعذر بدء التسجيل الداخلي: " + e.getMessage());
                return false;
            }
        }

        @JavascriptInterface
        public void stopRecording() {
            if (!isRecording || recorder == null) {
                emitVoiceError("لا يوجد تسجيل نشط");
                return;
            }
            File target = recFile;
            try {
                recorder.stop();
            } catch (Exception e) {
                releaseRecorder();
                if (target != null && target.exists()) target.delete();
                emitVoiceError("التسجيل قصير جداً — حاول مرة أخرى");
                return;
            }
            releaseRecorder();
            if (target == null || !target.exists() || target.length() < 256) {
                if (target != null && target.exists()) target.delete();
                emitVoiceError("التسجيل فارغ — حاول مرة أخرى");
                return;
            }
            try {
                FileInputStream fis = new FileInputStream(target);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = fis.read(buf)) > 0) bos.write(buf, 0, n);
                fis.close();
                target.delete();
                final String b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
                runOnUiThread(() -> webView.evaluateJavascript(
                        "window.__onNativeVoiceReady && window.__onNativeVoiceReady('" + b64 + "','audio/mp4');",
                        null));
            } catch (Exception e) {
                emitVoiceError("تعذر تجهيز التسجيل الصوتي");
            }
        }

        @JavascriptInterface
        public void cancelRecording() {
            File target = recFile;
            releaseRecorder();
            if (target != null && target.exists()) target.delete();
        }
    }

    private void emitVoiceError(String msg) {
        final String safe = msg.replace("'", "\\'").replace("\n", " ");
        runOnUiThread(() -> webView.evaluateJavascript(
                "window.__onNativeVoiceError && window.__onNativeVoiceError('" + safe + "');",
                null));
    }

    private void releaseRecorder() {
        isRecording = false;
        if (recorder != null) {
            try {
                recorder.release();
            } catch (Exception ignored) {}
            recorder = null;
        }
    }

    // ---- 1-Tap Wi-Fi Auto-Discovery (/api/ping on port 8765) ----
    private String getLocalSubnetPrefix() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wm != null) {
                int ipInt = wm.getConnectionInfo().getIpAddress();
                if (ipInt != 0) {
                    String ip = Formatter.formatIpAddress(ipInt);
                    int dot = ip.lastIndexOf('.');
                    if (dot > 0) return ip.substring(0, dot + 1);
                }
            }
        } catch (Exception ignored) {}
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (!addr.isLoopbackAddress() && addr instanceof Inet4Address) {
                        String ip = addr.getHostAddress();
                        if (ip != null) {
                            int dot = ip.lastIndexOf('.');
                            if (dot > 0) return ip.substring(0, dot + 1);
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private void discoverPcOnWifi() {
        String prefix = getLocalSubnetPrefix();
        if (prefix == null) {
            scanStatus.setText("تأكد أن الهاتف متصل بشبكة Wi-Fi مع الكمبيوتر");
            return;
        }
        btnScan.setEnabled(false);
        scanStatus.setText("جاري البحث في الشبكة " + prefix + "x ...");
        final AtomicBoolean found = new AtomicBoolean(false);
        if (scanPool != null) scanPool.shutdownNow();
        scanPool = Executors.newFixedThreadPool(32);
        final int[] remaining = new int[]{254};

        for (int i = 1; i <= 254; i++) {
            final String host = prefix + i;
            scanPool.execute(() -> {
                if (found.get()) return;
                HttpURLConnection conn = null;
                try {
                    URL u = new URL("http://" + host + ":8765/api/ping");
                    conn = (HttpURLConnection) u.openConnection();
                    conn.setConnectTimeout(350);
                    conn.setReadTimeout(350);
                    conn.setRequestMethod("GET");
                    if (conn.getResponseCode() == 200) {
                        if (found.compareAndSet(false, true)) {
                            final String foundUrl = "http://" + host + ":8765";
                            runOnUiThread(() -> {
                                inputUrl.setText(foundUrl);
                                scanStatus.setText("✓ تم العثور على الكمبيوتر: " + foundUrl);
                                btnScan.setEnabled(true);
                                Toast.makeText(MainActivity.this, "تم العثور على الكمبيوتر! أدخل رمز PIN واضغط اتصال", Toast.LENGTH_SHORT).show();
                            });
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    if (conn != null) conn.disconnect();
                    synchronized (remaining) {
                        remaining[0]--;
                        if (remaining[0] <= 0 && !found.get()) {
                            runOnUiThread(() -> {
                                btnScan.setEnabled(true);
                                scanStatus.setText("لم يتم العثور على الكمبيوتر — تأكد أن الأداة تعمل على نفس Wi-Fi");
                            });
                        }
                    }
                }
            });
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleDeepLink(intent);
    }

    private void startInAppQrScan() {
        ScanOptions opts = new ScanOptions();
        opts.setDesiredBarcodeFormats(ScanOptions.QR_CODE);
        opts.setPrompt("وجّه الكاميرا نحو رمز QR في نافذة «موبايل» على الكمبيوتر");
        opts.setBeepEnabled(true);
        opts.setOrientationLocked(true);
        opts.setBarcodeImageEnabled(false);
        qrLauncher.launch(opts);
    }

    private boolean handleDeepLink(Intent intent) {
        if (intent == null) return false;
        Uri data = intent.getData();
        if (data == null) return false;
        if (!"myassistance".equalsIgnoreCase(data.getScheme())) return false;
        return handleQrPayload(data.toString());
    }

    private boolean handleQrPayload(String raw) {
        if (raw == null || raw.trim().isEmpty()) return false;
        Uri data = Uri.parse(raw.trim());
        String scheme = data.getScheme() == null ? "" : data.getScheme().toLowerCase();
        String url = "";
        String pin = "";
        if ("myassistance".equals(scheme)) {
            url = data.getQueryParameter("u");
            if (url == null || url.trim().isEmpty()) url = data.getQueryParameter("url");
            String host = data.getQueryParameter("h");
            if (host == null || host.trim().isEmpty()) host = data.getQueryParameter("host");
            String port = data.getQueryParameter("t");
            if (port == null || port.trim().isEmpty()) port = data.getQueryParameter("port");
            pin = data.getQueryParameter("p");
            if (pin == null || pin.trim().isEmpty()) pin = data.getQueryParameter("pin");
            if ((url == null || url.trim().isEmpty()) && host != null && !host.trim().isEmpty()) {
                String pStr = (port != null && !port.trim().isEmpty()) ? port.trim() : "8765";
                url = "http://" + host.trim() + ":" + pStr;
            }
        } else if ("http".equals(scheme) || "https".equals(scheme)) {
            String host = data.getHost();
            int port = data.getPort();
            if (host != null && !host.trim().isEmpty()) {
                url = scheme + "://" + host.trim() + (port > 0 ? (":" + port) : "");
            }
            pin = data.getQueryParameter("p");
            if (pin == null || pin.trim().isEmpty()) pin = data.getQueryParameter("pin");
        } else {
            return false;
        }
        if (url == null || url.trim().isEmpty() || pin == null || pin.trim().isEmpty()) return false;
        url = url.trim();
        pin = pin.trim();
        if (!url.startsWith("http://") && !url.startsWith("https://")) url = "http://" + url;
        if (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        prefs.edit().putString(KEY_URL, url).putString(KEY_PIN, pin).apply();
        if (inputUrl != null) inputUrl.setText(url);
        if (inputPin != null) inputPin.setText(pin);
        Toast.makeText(this, "✓ تم الربط بالتطبيق مباشرة!", Toast.LENGTH_SHORT).show();
        openServer(url, pin);
        return true;
    }

    private void openServer(String url, String pin) {
        setupPanel.setVisibility(View.GONE);
        webView.setVisibility(View.VISIBLE);
        btnSettings.setVisibility(View.VISIBLE);
        String target = url + "/?pin=" + Uri.encode(pin);
        webView.loadUrl(target);
    }

    @Override
    protected void onActivityResult(int reqCode, int resCode, Intent data) {
        super.onActivityResult(reqCode, resCode, data);
        if (reqCode == REQ_FILE && filePathCallback != null) {
            Uri[] result = WebChromeClient.FileChooserParams.parseResult(resCode, data);
            filePathCallback.onReceiveValue(result);
            filePathCallback = null;
        }
    }

    @Override
    public void onBackPressed() {
        if (isRecording) {
            releaseRecorder();
            webView.evaluateJavascript("window.__onNativeVoiceError && window.__onNativeVoiceError('تم إلغاء التسجيل');", null);
            return;
        }
        if (webView.getVisibility() == View.VISIBLE && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        releaseRecorder();
        if (scanPool != null) scanPool.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int reqCode, @NonNull String[] perms, @NonNull int[] res) {
        super.onRequestPermissionsResult(reqCode, perms, res);
    }
}
