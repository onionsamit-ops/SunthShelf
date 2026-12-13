package com.synthshelf.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.provider.OpenableColumns;
import android.database.Cursor;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.Manifest;
import android.content.pm.PackageManager;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.WebViewAssetLoader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Synth Shelf: the instruments are web pages inside the app. Chrome on some handhelds never passes
 * L2/R2 to web pages, so this activity reads every control straight from Android and hands the
 * page a standard controller layout (17 buttons, 4 stick axes) through window.__np(bits, axes).
 */
public class MainActivity extends Activity implements SensorEventListener {
    // tilt: the gravity sensor, so instruments can be played by tilting the handheld
    SensorManager sensors;
    Sensor gravity;
    volatile float gx, gy, gz;

    @Override
    public void onSensorChanged(SensorEvent e) {
        gx = e.values[0];
        gy = e.values[1];
        gz = e.values[2];
    }

    @Override
    public void onAccuracyChanged(Sensor s, int a) { }

    static final String HOST = "appassets.androidplatform.net";
    static final String BASE = "https://" + HOST + "/assets/www/";
    static final String HOME = BASE + "index.html";
    static final int PICK_FILE = 42;
    static final int PICK_INSTRUMENT = 43;
    static final int PICK_SAMPLE = 44;
    static final int ASK_MIC = 7;
    PermissionRequest pendingMic;

    // standard layout: 0 bottom, 1 right, 2 left, 3 top face button, 4 L1, 5 R1, 6 L2, 7 R2,
    // 8 select, 9 start, 10 L3, 11 R3, 12 up, 13 down, 14 left, 15 right, 16 home
    final boolean[] keys = new boolean[17];   // from button presses
    final boolean[] hat = new boolean[17];    // a d-pad that reports as an axis
    final boolean[] trig = new boolean[17];   // L2 / R2 that report as axes
    float lx, ly, rx, ry;
    String lastSent = "";
    volatile String rawInfo = "Press a button or move a stick.";
    boolean swap;

    WebView web;
    WebViewAssetLoader loader;
    SharedPreferences prefs;
    ValueCallback<Uri[]> fileCallback;
    File extraDir;   // instruments added on the device, served at https://appassets.androidplatform.net/extra/

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences("shelf", MODE_PRIVATE);
        sensors = (SensorManager) getSystemService(SENSOR_SERVICE);
        if (sensors != null) {
            gravity = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY);
            if (gravity == null) gravity = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        }
        swap = prefs.getBoolean("swap", false);

        extraDir = new File(getFilesDir(), "extra");
        extraDir.mkdirs();
        loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .addPathHandler("/extra/", new WebViewAssetLoader.InternalStoragePathHandler(this, extraDir))
                .build();

        web = new WebView(this);
        web.setBackgroundColor(Color.BLACK);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);   // sound can start from a button press, not only a tap
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                WebResourceResponse r = loader.shouldInterceptRequest(request.getUrl());
                // CHIMERA's audio module only loads if its scripts are labelled as JavaScript
                String path = request.getUrl().getPath();
                if (r != null && path != null) {
                    String mime = mimeFor(path);
                    if (mime != null) r.setMimeType(mime);
                }
                return r;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                // stay inside the app; ignore links to anywhere else
                return !HOST.equals(request.getUrl().getHost());
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                lastSent = "";
                send();
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            // "Load your own sound" in Slice Club opens the Android file picker
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                try {
                    startActivityForResult(params.createIntent(), PICK_FILE);
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }

            // the microphone, for instruments that sample (Cumulus): ask Android once, then let the page use it
            @Override
            public void onPermissionRequest(PermissionRequest req) {
                runOnUiThread(() -> {
                    boolean wantsMic = false;
                    for (String r : req.getResources()) if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)) wantsMic = true;
                    if (!wantsMic) { req.deny(); return; }
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        req.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
                    } else {
                        pendingMic = req;
                        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, ASK_MIC);
                    }
                });
            }
        });
        web.addJavascriptInterface(new Bridge(), "NativeApp");
        setContentView(web);
        web.loadUrl(HOME);
        hideBars();
    }

    static String mimeFor(String path) {
        String p = path.toLowerCase(Locale.US);
        if (p.endsWith(".js") || p.endsWith(".mjs")) return "text/javascript";
        if (p.endsWith(".wasm")) return "application/wasm";
        if (p.endsWith(".css")) return "text/css";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".woff2")) return "font/woff2";
        if (p.endsWith(".otf")) return "font/otf";
        if (p.endsWith(".gz")) return "application/gzip";
        if (p.endsWith(".html")) return "text/html";
        return null;
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] perms, int[] results) {
        super.onRequestPermissionsResult(request, perms, results);
        if (request == ASK_MIC && pendingMic != null) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) pendingMic.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
            else pendingMic.deny();
            pendingMic = null;
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PICK_FILE && fileCallback != null) {
            fileCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result, data));
            fileCallback = null;
        }
        if (request == PICK_SAMPLE) {
            String url = "", name = "";
            if (result == RESULT_OK && data != null && data.getData() != null) {
                Uri uri = data.getData();
                try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                    if (c != null && c.moveToFirst()) name = c.getString(0);
                } catch (Exception ignored) { }
                if (name == null || name.isEmpty()) name = "sound";
                String safe = name.replaceAll("[^A-Za-z0-9._-]", "-");
                File dir = new File(extraDir, "samples");
                dir.mkdirs();
                File[] old = dir.listFiles();
                if (old != null) for (File f : old) f.delete();          // keep just the newest one
                File out = new File(dir, safe);
                try (InputStream in = getContentResolver().openInputStream(uri); OutputStream o = new FileOutputStream(out)) {
                    byte[] buf = new byte[65536];
                    int n;
                    long total = 0;
                    while (in != null && (n = in.read(buf)) > 0) {
                        o.write(buf, 0, n);
                        total += n;
                        if (total > 80L * 1024 * 1024) throw new Exception("too big");
                    }
                    url = "/extra/samples/" + safe;
                } catch (Exception e) {
                    out.delete();
                }
            }
            web.evaluateJavascript("window.__sample&&__sample(" + JSONObject.quote(url) + "," + JSONObject.quote(name) + ")", null);
        }
        if (request == PICK_INSTRUMENT) {
            String added = "";
            if (result == RESULT_OK && data != null && data.getData() != null) added = importInstrument(data.getData());
            String js = "window.__added&&__added(" + JSONObject.quote(added) + ")";
            web.evaluateJavascript(js, null);
        }
    }

    // ------------------------------------------------------------------ instruments added on the device
    /** copies a picked .html file into the app; returns its file name, or "" if it was not an instrument */
    String importInstrument(Uri uri) {
        String name = null;
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) name = c.getString(0);
        } catch (Exception ignored) { }
        if (name == null) name = uri.getLastPathSegment();
        if (name == null) return "";
        name = name.toLowerCase(Locale.US)
                .replaceAll("\\s*\\(\\d+\\)(?=\\.html?$)", "")     // thumper (1).html -> thumper.html
                .replaceAll("\\.htm$", ".html")
                .replaceAll("[^a-z0-9._-]", "-");
        if (!name.endsWith(".html")) return "";
        File out = new File(extraDir, name);
        try (InputStream in = getContentResolver().openInputStream(uri); OutputStream o = new FileOutputStream(out)) {
            if (in == null) return "";
            byte[] buf = new byte[65536];
            int n;
            long total = 0;
            while ((n = in.read(buf)) > 0) {
                o.write(buf, 0, n);
                total += n;
                if (total > 60L * 1024 * 1024) throw new Exception("too big");
            }
        } catch (Exception e) {
            out.delete();
            return "";
        }
        return name;
    }

    static String titleOf(File f) {
        byte[] head = new byte[8192];
        int n = 0;
        try (InputStream in = new FileInputStream(f)) {
            n = Math.max(0, in.read(head));
        } catch (Exception ignored) { }
        Matcher m = Pattern.compile("<title>([^<]{1,60})</title>", Pattern.CASE_INSENSITIVE)
                .matcher(new String(head, 0, n, StandardCharsets.UTF_8));
        return m.find() ? m.group(1).trim() : f.getName().replace(".html", "");
    }

    /** What the pages can ask the app for. These run on a background thread. */
    class Bridge {
        /** gravity in screen terms, as "x,y,z" in g (x: tilt right, y: tilt top away), or "" if there's no sensor */
        @JavascriptInterface
        public String tilt() {
            if (gravity == null) return "";
            float x = gx, y = gy;
            int rot = getWindowManager().getDefaultDisplay().getRotation();
            if (rot == Surface.ROTATION_90) { x = -gy; y = gx; }
            else if (rot == Surface.ROTATION_180) { x = -gx; y = -gy; }
            else if (rot == Surface.ROTATION_270) { x = gy; y = -gx; }
            return (x / 9.81f) + "," + (y / 9.81f) + "," + (gz / 9.81f);
        }

        // ---- saving recordings: the page sends a WAV in base64 chunks; it lands in Music/SynthShelf
        OutputStream recOut;
        String recName = "";

        @JavascriptInterface
        public boolean recBegin(String name) {
            try {
                recName = name.replaceAll("[^A-Za-z0-9._ -]", "-");
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.MediaColumns.DISPLAY_NAME, recName);
                    v.put(MediaStore.MediaColumns.MIME_TYPE, "audio/wav");
                    v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/SynthShelf");
                    Uri uri = getContentResolver().insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, v);
                    recOut = uri == null ? null : getContentResolver().openOutputStream(uri);
                } else {
                    File dir = new File(getExternalFilesDir(null), "recordings");
                    dir.mkdirs();
                    recOut = new FileOutputStream(new File(dir, recName));
                }
                return recOut != null;
            } catch (Exception e) {
                recOut = null;
                return false;
            }
        }

        @JavascriptInterface
        public boolean recChunk(String b64) {
            try {
                recOut.write(Base64.decode(b64, Base64.DEFAULT));
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public String recEnd() {
            try {
                if (recOut != null) recOut.close();
            } catch (Exception ignored) { }
            recOut = null;
            return Build.VERSION.SDK_INT >= 29 ? "Music/SynthShelf/" + recName : "the app's recordings folder";
        }

        @JavascriptInterface
        public void home() {
            runOnUiThread(() -> web.loadUrl(HOME));
        }

        @JavascriptInterface
        public boolean getSwap() {
            return swap;
        }

        @JavascriptInterface
        public void setSwap(boolean on) {
            swap = on;
            prefs.edit().putBoolean("swap", on).apply();
            runOnUiThread(() -> {
                java.util.Arrays.fill(keys, false);
                send();
            });
        }

        @JavascriptInterface
        public String rawInfo() {
            return rawInfo;
        }

        /** [{file, title, time}] for every instrument added on the device */
        @JavascriptInterface
        public String listExtra() {
            JSONArray a = new JSONArray();
            File[] files = extraDir.listFiles();
            if (files != null) {
                Arrays.sort(files, (x, y) -> Long.compare(x.lastModified(), y.lastModified()));
                for (File f : files) {
                    if (!f.getName().endsWith(".html")) continue;
                    try {
                        a.put(new JSONObject().put("file", f.getName()).put("title", titleOf(f)).put("time", f.lastModified()));
                    } catch (Exception ignored) { }
                }
            }
            return a.toString();
        }

        /** opens the Android file picker; the result arrives as window.__added(fileName) */
        /** opens the Android file picker for a sound; the result arrives as window.__sample(url, name) */
        @JavascriptInterface
        public void pickSample() {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("audio/*");
                i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"audio/*", "application/octet-stream"});
                try {
                    startActivityForResult(i, PICK_SAMPLE);
                } catch (Exception e) {
                    web.evaluateJavascript("window.__sample&&__sample('','')", null);
                }
            });
        }

        @JavascriptInterface
        public void addInstrument() {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                try {
                    startActivityForResult(i, PICK_INSTRUMENT);
                } catch (Exception e) {
                    web.evaluateJavascript("window.__added&&__added('')", null);
                }
            });
        }

        @JavascriptInterface
        public boolean removeExtra(String file) {
            if (file == null || file.contains("/") || !file.endsWith(".html")) return false;
            return new File(extraDir, file).delete();
        }
    }

    // ------------------------------------------------------------------ buttons
    int indexFor(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_BUTTON_A: return swap ? 1 : 0;
            case KeyEvent.KEYCODE_BUTTON_B: return swap ? 0 : 1;
            case KeyEvent.KEYCODE_BUTTON_X: return swap ? 3 : 2;
            case KeyEvent.KEYCODE_BUTTON_Y: return swap ? 2 : 3;
            case KeyEvent.KEYCODE_BUTTON_L1: return 4;
            case KeyEvent.KEYCODE_BUTTON_R1: return 5;
            case KeyEvent.KEYCODE_BUTTON_L2: return 6;
            case KeyEvent.KEYCODE_BUTTON_R2: return 7;
            case KeyEvent.KEYCODE_BUTTON_SELECT: return 8;
            case KeyEvent.KEYCODE_BUTTON_START: return 9;
            case KeyEvent.KEYCODE_BUTTON_THUMBL: return 10;
            case KeyEvent.KEYCODE_BUTTON_THUMBR: return 11;
            case KeyEvent.KEYCODE_DPAD_UP: return 12;
            case KeyEvent.KEYCODE_DPAD_DOWN: return 13;
            case KeyEvent.KEYCODE_DPAD_LEFT: return 14;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 15;
            case KeyEvent.KEYCODE_BUTTON_MODE: return 16;
            default: return -1;
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        if (code == KeyEvent.KEYCODE_BACK) {
            // the system Back button: from an instrument go to the list; from the list leave the app
            if (e.getAction() == KeyEvent.ACTION_UP) {
                String url = web.getUrl();
                if (url != null && !url.startsWith(HOME)) web.loadUrl(HOME);
                else moveTaskToBack(true);
            }
            return true;
        }
        int i = indexFor(code);
        if (i < 0) return super.dispatchKeyEvent(e);
        if (e.getAction() == KeyEvent.ACTION_DOWN) keys[i] = true;
        else if (e.getAction() == KeyEvent.ACTION_UP) keys[i] = false;
        if (e.getRepeatCount() == 0) {
            rawInfo = "button " + KeyEvent.keyCodeToString(code) + (e.getAction() == KeyEvent.ACTION_DOWN ? " down" : " up")
                    + " → " + NAMES[i] + "\n" + deviceName(e.getDevice());
        }
        send();
        return true;   // handled here, so the page never sees it twice and B never acts as Back
    }

    // ------------------------------------------------------------------ sticks, triggers, hat
    static float dz(float v) {
        return Math.abs(v) < 0.12f ? 0f : v;
    }

    static boolean has(InputDevice d, int axis, int source) {
        return d != null && d.getMotionRange(axis, source) != null;
    }

    /** a trigger is pressed when it has moved past half of its travel from where it rests */
    static boolean pressed(InputDevice d, MotionEvent e, int axis, int source) {
        if (!has(d, axis, source)) return false;
        InputDevice.MotionRange r = d.getMotionRange(axis, source);
        float v = e.getAxisValue(axis), min = r.getMin(), max = r.getMax();
        return v > min + (max - min) * 0.45f;
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent e) {
        int src = e.getSource();
        if ((src & InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK || e.getAction() != MotionEvent.ACTION_MOVE) {
            return super.dispatchGenericMotionEvent(e);
        }
        InputDevice d = e.getDevice();
        boolean triggerAxes = has(d, MotionEvent.AXIS_LTRIGGER, src) || has(d, MotionEvent.AXIS_BRAKE, src);
        boolean zrz = has(d, MotionEvent.AXIS_Z, src) && has(d, MotionEvent.AXIS_RZ, src);
        boolean rxry = has(d, MotionEvent.AXIS_RX, src) && has(d, MotionEvent.AXIS_RY, src);

        lx = dz(e.getAxisValue(MotionEvent.AXIS_X));
        ly = dz(e.getAxisValue(MotionEvent.AXIS_Y));
        // the right stick is usually Z/RZ; on some pads it is RX/RY and then Z/RZ (or RX/RY) may be the triggers
        boolean rightOnZ = zrz || !rxry;
        rx = dz(e.getAxisValue(rightOnZ ? MotionEvent.AXIS_Z : MotionEvent.AXIS_RX));
        ry = dz(e.getAxisValue(rightOnZ ? MotionEvent.AXIS_RZ : MotionEvent.AXIS_RY));

        float hx = e.getAxisValue(MotionEvent.AXIS_HAT_X), hy = e.getAxisValue(MotionEvent.AXIS_HAT_Y);
        hat[14] = hx < -0.5f; hat[15] = hx > 0.5f; hat[12] = hy < -0.5f; hat[13] = hy > 0.5f;

        if (triggerAxes) {
            trig[6] = pressed(d, e, MotionEvent.AXIS_LTRIGGER, src) || pressed(d, e, MotionEvent.AXIS_BRAKE, src);
            trig[7] = pressed(d, e, MotionEvent.AXIS_RTRIGGER, src) || pressed(d, e, MotionEvent.AXIS_GAS, src);
        } else if (zrz && rxry) {
            // right stick on Z/RZ, triggers on RX/RY
            trig[6] = pressed(d, e, MotionEvent.AXIS_RX, src);
            trig[7] = pressed(d, e, MotionEvent.AXIS_RY, src);
        }

        // for the controller test on the menu
        StringBuilder sb = new StringBuilder(deviceName(d)).append('\n');
        if (d != null) {
            List<InputDevice.MotionRange> ranges = d.getMotionRanges();
            for (InputDevice.MotionRange r : ranges) {
                if ((r.getSource() & InputDevice.SOURCE_JOYSTICK) == 0) continue;
                String name = MotionEvent.axisToString(r.getAxis()).replace("AXIS_", "");
                sb.append(name).append(' ').append(String.format(Locale.US, "%.2f", e.getAxisValue(r.getAxis()))).append("  ");
            }
        }
        rawInfo = sb.toString();
        send();
        return true;
    }

    static String deviceName(InputDevice d) {
        return d == null ? "unknown controller" : d.getName();
    }

    static final String[] NAMES = {"B (bottom)", "A (right)", "Y (left)", "X (top)", "L1", "R1", "L2", "R2",
            "SELECT", "START", "L3", "R3", "UP", "DOWN", "LEFT", "RIGHT", "HOME"};

    /** hand the current state to the page, only when something changed */
    void send() {
        if (web == null) return;
        StringBuilder bits = new StringBuilder(17);
        for (int i = 0; i < 17; i++) bits.append(keys[i] || hat[i] || trig[i] ? '1' : '0');
        String js = String.format(Locale.US, "window.__np&&__np('%s',[%.3f,%.3f,%.3f,%.3f])", bits, lx, ly, rx, ry);
        if (js.equals(lastSent)) return;
        lastSent = js;
        web.evaluateJavascript(js, null);
    }

    // ------------------------------------------------------------------ full screen, pause and resume
    void hideBars() {
        web.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override
    public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) hideBars();
    }

    @Override
    protected void onPause() {
        super.onPause();
        java.util.Arrays.fill(keys, false);
        java.util.Arrays.fill(hat, false);
        java.util.Arrays.fill(trig, false);
        lx = ly = rx = ry = 0;
        send();
        web.onPause();
        if (sensors != null) sensors.unregisterListener(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        web.onResume();
        hideBars();
        if (sensors != null && gravity != null) sensors.registerListener(this, gravity, SensorManager.SENSOR_DELAY_GAME);
    }

    @Override
    protected void onDestroy() {
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
