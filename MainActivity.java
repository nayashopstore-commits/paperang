package fr.paperang.direct;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Paperang P2 Direct : l'interface (index.html) tourne dans une WebView,
 * et cette activité lui donne accès au Bluetooth série (SPP) du téléphone.
 */
public class MainActivity extends Activity {
    static final String HOST = "appassets.androidplatform.net";
    static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    static final int REQ_FILE = 1, REQ_PERM = 2;

    WebView web;
    ValueCallback<Uri[]> fileCb;
    boolean pageReady;
    Intent pendingShare;
    BroadcastReceiver scanRx;
    final ExecutorService io = Executors.newSingleThreadExecutor();
    volatile BluetoothSocket sock;
    volatile OutputStream out;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(0xFF10162E);
        getWindow().setNavigationBarColor(0xFF10162E);
        web = new WebView(this);
        web.setBackgroundColor(0xFF10162E);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);

        web.addJavascriptInterface(new Bridge(), "AndroidPrinter");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return asset(r.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (HOST.equals(u.getHost())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception e) { /* aucun navigateur */ }
                return true;
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                pageReady = true;
                deliverShare();
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCb != null) fileCb.onReceiveValue(null);
                fileCb = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "application/pdf", "text/plain"});
                try {
                    startActivityForResult(Intent.createChooser(i, "Choisir un fichier"), REQ_FILE);
                } catch (Exception e) {
                    fileCb = null;
                    return false;
                }
                return true;
            }
        });

        pendingShare = getIntent();
        askPermissions();
        web.loadUrl("https://" + HOST + "/index.html");
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        pendingShare = intent;
        deliverShare();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (req == REQ_FILE) {
            if (fileCb != null) fileCb.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data));
            fileCb = null;
            return;
        }
        super.onActivityResult(req, res, data);
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] results) {
        super.onRequestPermissionsResult(req, perms, results);
        js("window.__native && __native.onPerms(" + hasPerms() + ")");
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack(); else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        closeSock();
        if (scanRx != null) try { unregisterReceiver(scanRx); } catch (Exception e) { /* déjà retiré */ }
        io.shutdownNow();
        super.onDestroy();
    }

    /* ---------- Fichiers de l'interface, servis depuis l'APK ---------- */

    WebResourceResponse asset(Uri u) {
        if (!HOST.equals(u.getHost())) return null;
        String p = u.getPath();
        if (p == null || p.isEmpty() || p.equals("/")) p = "/index.html";
        p = p.substring(1);
        String type = mime(p);
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "no-cache");
        headers.put("Access-Control-Allow-Origin", "*");
        try {
            InputStream in = getAssets().open(p);
            return new WebResourceResponse(type, "utf-8", 200, "OK", headers, in);
        } catch (IOException e) {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", headers, new ByteArrayInputStream(new byte[0]));
        }
    }

    static String mime(String p) {
        if (p.endsWith(".html")) return "text/html";
        if (p.endsWith(".js") || p.endsWith(".mjs")) return "application/javascript";
        if (p.endsWith(".json")) return "application/json";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".css")) return "text/css";
        return "application/octet-stream";
    }

    /* ---------- Partage depuis une autre app (menu « Partager ») ---------- */

    void deliverShare() {
        final Intent it = pendingShare;
        if (!pageReady || it == null) return;
        pendingShare = null;
        if (!Intent.ACTION_SEND.equals(it.getAction())) return;
        new Thread(new Runnable() { @Override public void run() {
            try {
                Uri u = it.getParcelableExtra(Intent.EXTRA_STREAM);
                if (u != null) {
                    String type = getContentResolver().getType(u);
                    if (type == null) type = it.getType();
                    byte[] data = readAll(getContentResolver().openInputStream(u), 40 << 20);
                    js("window.receiveNative && receiveNative(" + q(displayName(u)) + "," + q(type == null ? "" : type)
                            + ",'" + Base64.encodeToString(data, Base64.NO_WRAP) + "')");
                } else {
                    CharSequence t = it.getCharSequenceExtra(Intent.EXTRA_TEXT);
                    if (t != null) js("window.receiveNativeText && receiveNativeText(" + q(t.toString()) + ")");
                }
            } catch (Exception e) {
                js("window.nativeSay && nativeSay(" + q("Partage impossible : " + e.getMessage()) + ")");
            }
        }}).start();
    }

    String displayName(Uri u) {
        String n = "partage";
        try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) n = c.getString(0);
        } catch (Exception e) { /* nom inconnu */ }
        return n;
    }

    static byte[] readAll(InputStream in, int max) throws IOException {
        if (in == null) throw new IOException("fichier illisible");
        try (InputStream src = in) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = src.read(buf)) > 0) {
                bo.write(buf, 0, n);
                if (bo.size() > max) throw new IOException("fichier trop gros");
            }
            return bo.toByteArray();
        }
    }

    /* ---------- Bluetooth ---------- */

    String[] needed() {
        if (Build.VERSION.SDK_INT >= 31) return new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN};
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    boolean hasPerms() {
        for (String p : needed()) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    void askPermissions() {
        if (!hasPerms()) requestPermissions(needed(), REQ_PERM);
    }

    BluetoothAdapter adapter() {
        BluetoothManager m = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        return m == null ? null : m.getAdapter();
    }

    void doConnect(String address) {
        closeSock();
        BluetoothAdapter a = adapter();
        if (a == null) { js("__native.onConnect(false," + q("ce téléphone n’a pas de Bluetooth") + ")"); return; }
        try {
            if (!a.isEnabled()) { js("__native.onConnect(false," + q("le Bluetooth est désactivé") + ")"); return; }
            a.cancelDiscovery();
        } catch (SecurityException e) {
            js("__native.onConnect(false," + q("autorisation Bluetooth refusée") + ")");
            return;
        }
        BluetoothDevice d;
        try { d = a.getRemoteDevice(address); } catch (Exception e) { js("__native.onConnect(false," + q("adresse invalide") + ")"); return; }

        BluetoothSocket s = null;
        String err = "";
        for (int attempt = 0; attempt < 3 && s == null; attempt++) {
            BluetoothSocket t = null;
            try {
                if (attempt == 0) t = d.createRfcommSocketToServiceRecord(SPP);
                else if (attempt == 1) t = d.createInsecureRfcommSocketToServiceRecord(SPP);
                else {
                    Method m = d.getClass().getMethod("createRfcommSocket", int.class);
                    t = (BluetoothSocket) m.invoke(d, 1);
                }
                t.connect();
                s = t;
            } catch (Exception e) {
                err = String.valueOf(e.getMessage());
                if (t != null) try { t.close(); } catch (IOException x) { /* rien */ }
            }
        }
        if (s == null) { js("__native.onConnect(false," + q(err) + ")"); return; }
        try {
            final BluetoothSocket mine = s;
            final InputStream in = s.getInputStream();
            out = s.getOutputStream();
            sock = s;
            new Thread(new Runnable() { @Override public void run() { readLoop(mine, in); } }).start();
            js("__native.onConnect(true,'')");
        } catch (IOException e) {
            closeSock();
            js("__native.onConnect(false," + q(String.valueOf(e.getMessage())) + ")");
        }
    }

    void readLoop(BluetoothSocket s, InputStream in) {
        byte[] buf = new byte[1024];
        try {
            int n;
            while ((n = in.read(buf)) > 0) js("window.__native && __native.onData('" + Base64.encodeToString(buf, 0, n, Base64.NO_WRAP) + "')");
        } catch (IOException e) { /* connexion fermée */ }
        if (sock == s) {
            closeSock();
            js("window.__native && __native.onLost()");
        }
    }

    synchronized void closeSock() {
        BluetoothSocket s = sock;
        sock = null;
        out = null;
        if (s != null) try { s.close(); } catch (IOException e) { /* rien */ }
    }

    void startScan() {
        BluetoothAdapter a = adapter();
        if (a == null) { js("window.__native && __native.onScanDone()"); return; }
        if (scanRx == null) {
            scanRx = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent i) {
                    if (BluetoothDevice.ACTION_FOUND.equals(i.getAction())) {
                        BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                        if (d == null) return;
                        String n = null;
                        try { n = d.getName(); } catch (SecurityException e) { /* nom masqué */ }
                        js("window.__native && __native.onFound(" + q(n == null ? "" : n) + "," + q(d.getAddress()) + ")");
                    } else if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(i.getAction())) {
                        js("window.__native && __native.onScanDone()");
                    }
                }
            };
            IntentFilter f = new IntentFilter(BluetoothDevice.ACTION_FOUND);
            f.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(scanRx, f, Context.RECEIVER_EXPORTED);
            else registerReceiver(scanRx, f);
        }
        try {
            a.cancelDiscovery();
            if (!a.startDiscovery()) js("window.__native && __native.onScanDone()");
        } catch (SecurityException e) {
            js("window.__native && __native.onScanDone()");
            askPermissions();
        }
    }

    /* ---------- Outils ---------- */

    void js(final String code) {
        web.post(new Runnable() { @Override public void run() { web.evaluateJavascript(code, null); } });
    }

    static String q(String s) {
        return JSONObject.quote(s == null ? "" : s);
    }

    /** Fonctions appelées depuis la page (window.AndroidPrinter). */
    class Bridge {
        @JavascriptInterface
        public boolean ready() {
            BluetoothAdapter a = adapter();
            try { return a != null && a.isEnabled(); } catch (SecurityException e) { return false; }
        }

        @JavascriptInterface
        public boolean hasPermissions() { return hasPerms(); }

        @JavascriptInterface
        public void askPermissions() { runOnUiThread(new Runnable() { @Override public void run() { MainActivity.this.askPermissions(); } }); }

        @JavascriptInterface
        public void enableBluetooth() {
            runOnUiThread(new Runnable() { @Override public void run() {
                try { startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)); } catch (Exception e) { /* refusé */ }
            }});
        }

        @JavascriptInterface
        public String devices() {
            JSONArray arr = new JSONArray();
            try {
                for (BluetoothDevice d : adapter().getBondedDevices()) {
                    JSONObject o = new JSONObject();
                    o.put("name", d.getName() == null ? "" : d.getName());
                    o.put("address", d.getAddress());
                    arr.put(o);
                }
            } catch (Exception e) { /* pas d'autorisation ou pas de Bluetooth */ }
            return arr.toString();
        }

        @JavascriptInterface
        public void scan() { runOnUiThread(new Runnable() { @Override public void run() { startScan(); } }); }

        @JavascriptInterface
        public void connect(final String address) { new Thread(new Runnable() { @Override public void run() { doConnect(address); } }).start(); }

        @JavascriptInterface
        public void write(final int id, String b64) {
            final byte[] data = Base64.decode(b64, Base64.DEFAULT);
            io.execute(new Runnable() { @Override public void run() {
                try {
                    OutputStream o = out;
                    if (o == null) throw new IOException("imprimante non connectée");
                    o.write(data);
                    o.flush();
                    js("window.__native && __native.onWrite(" + id + ",true,'')");
                } catch (Exception e) {
                    js("window.__native && __native.onWrite(" + id + ",false," + q(String.valueOf(e.getMessage())) + ")");
                }
            }});
        }

        @JavascriptInterface
        public void disconnect() { closeSock(); }

        @JavascriptInterface
        public void keepAwake(final boolean on) {
            runOnUiThread(new Runnable() { @Override public void run() {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }});
        }
    }
}
