package it.homecinema.tv;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.ConcurrentHashMap;
import org.json.JSONArray;
import org.json.JSONObject;
import java.net.Inet4Address;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Home Cinema TV - involucro (WebView) per Android TV / Google TV.
 * Trova da solo il server Home Cinema sulla rete (porta 5000), come Plex,
 * e mostra l'app a tutto schermo con il telecomando.
 */
public class MainActivity extends Activity {

    private static final int PORT = 5000;

    private FrameLayout root;
    private WebView web;
    private LinearLayout panel;
    private TextView status;
    private EditText input;
    private Button btnScan, btnGo;

    private Chrome chrome;
    private View customView;
    private WebChromeClient.CustomViewCallback customCb;

    private SharedPreferences prefs;
    private String base = null;
    private boolean pageOk = false;
    private final ConcurrentHashMap<String, long[]> dlState = new ConcurrentHashMap<>();   // job -> {stato(0 in corso,1 finito,2 errore,3 annullato), scaricati, totale}
    private final ExecutorService dlPool = Executors.newFixedThreadPool(2);
    private Button btnDl;
    // indirizzo privato su Tailscale (Tailscale Serve): funziona da qualsiasi rete, senza scrivere niente
    private static final String DEFAULT_REMOTE = "https://laptop.tail1d7e77.ts.net:8443";
    private boolean tv = true;   // true: Android TV / Google TV (telecomando); false: telefono o tablet (touch)
    private long lastBack = 0;
    private final Handler ui = new Handler(Looper.getMainLooper());

    // ------------------------------------------------------------ ciclo di vita

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences("hc", MODE_PRIVATE);
        android.app.UiModeManager um = (android.app.UiModeManager) getSystemService(UI_MODE_SERVICE);
        tv = (um != null && um.getCurrentModeType() == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION)
                || !getPackageManager().hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN);
        // TV: sempre orizzontale; telefono/tablet: segue la rotazione
        setRequestedOrientation(tv ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR);
        buildUi();
        setContentView(root);
        hideSystemUi();
        connect(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) {
            web.onResume();
            web.resumeTimers();
            if (pageOk && web.getVisibility() == View.VISIBLE) {
                web.requestFocus();
                ui.postDelayed(() -> { if (web != null) { web.requestFocus(); if (tv) web.evaluateJavascript("window.__tvResume&&window.__tvResume()", null); } }, 400);
            }
        }
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration c) {
        super.onConfigurationChanged(c);
        hideSystemUi();
    }

    @Override
    protected void onPause() {
        if (web != null) web.onPause();
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemUi();
    }

    @SuppressWarnings("deprecation")
    private void hideSystemUi() {
        if (!tv && getResources().getConfiguration().orientation != android.content.res.Configuration.ORIENTATION_LANDSCAPE) {
            // telefono in verticale: barra di stato visibile, colori dell'app
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
            getWindow().setStatusBarColor(0xFF141C2E);
            getWindow().setNavigationBarColor(0xFF0F1727);
            return;
        }
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    // ------------------------------------------------------------ interfaccia

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    @SuppressWarnings("SetJavaScriptEnabled")
    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF141C2E);

        web = new WebView(this);
        web.setBackgroundColor(0xFF141C2E);
        web.setVisibility(View.GONE);
        web.setFocusable(true);
        web.setFocusableInTouchMode(true);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setUseWideViewPort(true);          // la pagina sceglie la larghezza (modalita' TV)
        s.setLoadWithOverviewMode(true);
        s.setAllowFileAccess(true);   // pagina «Scaricati» (offline) legge i file nel telefono
        s.setAllowUniversalAccessFromFileURLs(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setUserAgentString(s.getUserAgentString() + (tv ? " HomeCinemaTV/0.92" : " HomeCinemaPhone/0.92"));
        WebView.setWebContentsDebuggingEnabled(true);
        web.addJavascriptInterface(new Bridge(), "HCTV");
        web.setWebViewClient(new Client());
        chrome = new Chrome();
        web.setWebChromeClient(chrome);
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER);
        panel.setPadding(dp(48), dp(24), dp(48), dp(24));

        TextView title = new TextView(this);
        title.setText("HOME CINEMA");
        title.setTextColor(Color.WHITE);
        title.setTextSize(34);
        title.setLetterSpacing(0.12f);
        title.setGravity(Gravity.CENTER);
        panel.addView(title);

        status = new TextView(this);
        status.setTextColor(0xFFB8C4DC);
        status.setTextSize(18);
        status.setGravity(Gravity.CENTER);
        status.setPadding(0, dp(16), 0, dp(20));
        panel.addView(status);

        input = new EditText(this);
        input.setHint("Indirizzo del PC, es. 192.168.1.20");
        input.setHintTextColor(0xFF7A879F);
        input.setTextColor(Color.WHITE);
        input.setTextSize(20);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setImeOptions(EditorInfo.IME_ACTION_DONE);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(420), ViewGroup.LayoutParams.WRAP_CONTENT);
        panel.addView(input, ilp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        row.setPadding(0, dp(18), 0, 0);
        btnGo = new Button(this);
        btnGo.setText("Connetti");
        btnScan = new Button(this);
        btnScan.setText("Cerca di nuovo");
        btnDl = new Button(this);
        btnDl.setText("Scaricati");
        btnDl.setVisibility(View.GONE);
        btnDl.setOnClickListener(v -> openDownloadsPage());
        row.addView(btnGo);
        row.addView(btnScan);
        row.addView(btnDl);
        panel.addView(row);

        btnGo.setOnClickListener(v -> connectManual());
        btnScan.setOnClickListener(v -> connect(true));
        input.setOnEditorActionListener((v, a, e) -> { connectManual(); return true; });

        root.addView(panel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void showSearching(String msg) {
        web.setVisibility(View.GONE);
        panel.setVisibility(View.VISIBLE);
        status.setText(msg);
        input.setVisibility(View.GONE);
        btnGo.setVisibility(View.GONE);
        btnScan.setVisibility(View.GONE);
        btnDl.setVisibility(View.GONE);
    }

    private void showManual(String msg) {
        panel.setVisibility(View.VISIBLE);
        status.setText(msg);
        input.setVisibility(View.VISIBLE);
        btnGo.setVisibility(View.VISIBLE);
        btnScan.setVisibility(View.VISIBLE);
        btnDl.setVisibility(!tv && dlCount() > 0 ? View.VISIBLE : View.GONE);   // senza rete: si possono guardare i titoli scaricati
        List<String> sv = savedAddrs();
        if (sv.size() > 1) status.setText(msg + "\n\nIndirizzi usati: " + android.text.TextUtils.join("  ·  ", sv).replace("http://", ""));
        String saved = prefs.getString("base", null);
        if (saved != null && input.getText().length() == 0) {
            input.setText(saved.replace("http://", "").replace(":" + PORT, ""));
        }
        btnGo.requestFocus();
    }

    private void openBase(String b) {
        base = b;
        pageOk = true;
        panel.setVisibility(View.GONE);
        web.setVisibility(View.VISIBLE);
        web.loadUrl(b + "/?t=" + System.currentTimeMillis());
        web.requestFocus();
    }

    // ------------------------------------------------------------ ricerca del server

    private void connect(final boolean forceScan) {
        showSearching("Cerco Home Cinema sulla rete…");
        new Thread(() -> {
            // 1) tutti gli indirizzi gia' usati (casa, Tailscale...) provati insieme; 2) ricerca nella rete locale
            String found = pingAny(savedAddrs());
            if (found == null) found = scan();
            final String f = found;
            ui.post(() -> {
                if (f != null) {
                    rememberAddr(f);
                    openBase(f);
                } else {
                    showManual("Non ho trovato Home Cinema. Controlla che il PC sia acceso e Docker avviato. "
                            + "Fuori casa serve Tailscale (indirizzo che inizia con 100.). "
                            + (!tv && dlCount() > 0 ? "I titoli scaricati si guardano anche senza rete: tocca Scaricati." : "Riprova oppure scrivi qui l'indirizzo del PC."));
                }
            });
        }).start();
    }

    private void connectManual() {
        String t = input.getText().toString().trim();
        if (t.isEmpty()) {
            showManual("Scrivi l'indirizzo del PC (lo trovi con ipconfig, voce IPv4).");
            return;
        }
        if (!t.startsWith("http")) t = "http://" + t;
        String hostPart = t.substring(t.indexOf("//") + 2);
        if (!hostPart.contains(":") && !t.startsWith("https")) t = t + ":" + PORT;
        final String cand = t;
        showSearching("Mi collego a " + cand + " …");
        new Thread(() -> {
            final boolean ok = ping(cand);
            ui.post(() -> {
                if (ok) {
                    rememberAddr(cand);
                    openBase(cand);
                } else {
                    showManual("Nessuna risposta da " + cand + ". Controlla l'indirizzo e che Home Cinema sia avviato.");
                }
            });
        }).start();
    }

    /** True se all'indirizzo risponde davvero Home Cinema. */
    private boolean ping(String b) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(b + "/api/profiles").openConnection();
            c.setConnectTimeout(2500);
            c.setReadTimeout(2500);
            if (c.getResponseCode() != 200) return false;
            InputStream in = c.getInputStream();
            byte[] buf = new byte[4096];
            int n = in.read(buf);
            if (n <= 0) return false;
            return new String(buf, 0, n, "UTF-8").contains("\"profiles\"");
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    // ------------------------------------------------------------ indirizzi ricordati

    private List<String> savedAddrs() {
        List<String> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(prefs.getString("addrs", "[]"));
            for (int i = 0; i < a.length(); i++) out.add(a.getString(i));
        } catch (Exception ignored) { }
        String b = prefs.getString("base", null);
        if (b != null && !out.contains(b)) out.add(b);
        if (!out.contains(DEFAULT_REMOTE)) out.add(DEFAULT_REMOTE);
        return out;
    }

    private void rememberAddr(String b) {
        List<String> l = savedAddrs();
        l.remove(b);
        l.add(0, b);
        while (l.size() > 4) l.remove(l.size() - 1);
        JSONArray a = new JSONArray();
        for (String x : l) a.put(x);
        prefs.edit().putString("addrs", a.toString()).putString("base", b).apply();
    }

    /** Prova insieme tutti gli indirizzi ricordati: vince il primo della lista che risponde. */
    private String pingAny(final List<String> list) {
        if (list.isEmpty()) return null;
        final String[] res = new String[list.size()];
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(list.size());
        for (int i = 0; i < list.size(); i++) {
            final int k = i;
            new Thread(() -> {
                try { if (ping(list.get(k))) res[k] = list.get(k); } finally { latch.countDown(); }
            }).start();
        }
        try { latch.await(4, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        for (String r : res) if (r != null) return r;
        return null;
    }

    private boolean portOpen(String host, int port, int timeoutMs) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            try { s.close(); } catch (Exception ignored) { }
        }
    }

    private List<String> localPrefixes() {
        List<String> out = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            if (ifs == null) return out;
            for (NetworkInterface ni : Collections.list(ifs)) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                        String ip = a.getHostAddress();
                        int k = ip.lastIndexOf('.');
                        String p = ip.substring(0, k + 1);
                        if (!out.contains(p)) out.add(p);
                    }
                }
            }
        } catch (Exception ignored) { }
        return out;
    }

    /** Scansiona la rete locale (/24) cercando la porta 5000 con Home Cinema. */
    private String scan() {
        List<String> prefixes = localPrefixes();
        if (prefixes.isEmpty()) return null;
        final AtomicReference<String> hit = new AtomicReference<>();
        ExecutorService ex = Executors.newFixedThreadPool(96);
        for (String p : prefixes) {
            for (int i = 1; i <= 254; i++) {
                final String ip = p + i;
                ex.submit(() -> {
                    if (hit.get() != null) return;
                    if (portOpen(ip, PORT, 450)) {
                        String b = "http://" + ip + ":" + PORT;
                        if (ping(b)) hit.compareAndSet(null, b);
                    }
                });
            }
        }
        ex.shutdown();
        long end = System.currentTimeMillis() + 25000;
        try {
            while (hit.get() == null && !ex.isTerminated() && System.currentTimeMillis() < end) {
                Thread.sleep(60);
            }
        } catch (InterruptedException ignored) { }
        ex.shutdownNow();
        return hit.get();
    }

    // ------------------------------------------------------------ WebView

    private class Client extends WebViewClient {
        private boolean sameServer(Uri u) {
            if (base == null || u == null || u.getHost() == null) return false;
            return u.getHost().equals(Uri.parse(base).getHost());
        }

        private boolean handle(Uri u) {
            if (sameServer(u)) return false;
            if (u != null && u.getScheme() != null && u.getScheme().startsWith("http")) {
                String host = u.getHost() == null ? "" : u.getHost().toLowerCase();
                if (host.contains("primevideo.") || host.contains("amazon.")) {
                    launchPrime(u, null, null);   // app Prime Video, senza Play Store ne browser
                } else if (host.contains("youtube.com") || host.equals("youtu.be")) {
                    openExternal(u, youtubePkg());        // app YouTube della TV
                } else {
                    openExternal(u, null);
                }
            }
            return true;
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
            return handle(r.getUrl());
        }

        @Override
        @SuppressWarnings("deprecation")
        public boolean shouldOverrideUrlLoading(WebView v, String url) {
            return handle(Uri.parse(url));
        }

        @Override
        public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
            if (r.isForMainFrame()) serverLost();
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onReceivedError(WebView v, int code, String desc, String failingUrl) {
            if (failingUrl != null && base != null && failingUrl.startsWith(base)) serverLost();
        }
    }

    private static final String PRIME_PKG_TV = "com.amazon.amazonvideo.livingroom";
    private static final String PRIME_PKG_PHONE = "com.amazon.avod.thirdpartyclient";
    private String primePkg() { return tv ? PRIME_PKG_TV : PRIME_PKG_PHONE; }
    private String youtubePkg() { return tv ? "com.google.android.youtube.tv" : "com.google.android.youtube"; }

    private boolean tryStart(Intent i) {
        try {
            if (i.resolveActivity(getPackageManager()) == null) return false;
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Apre Prime Video: prima la pagina del titolo, poi l'app aperta sulla Home. Mai il Play Store. */
    private void launchPrime(Uri web, String asin, String title) {
        if (asin == null && web != null) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("/(?:detail|dp|gp/video/detail)/([A-Z0-9]{10})").matcher(web.toString());
            if (m.find()) asin = m.group(1);
        }
        PackageManager pm = getPackageManager();
        boolean installed = true;
        try { pm.getPackageInfo(primePkg(), 0); } catch (Exception e) { installed = false; }
        if (!installed) {
            Toast.makeText(this, tv ? "App Prime Video non trovata su questa TV" : "App Prime Video non trovata su questo telefono", Toast.LENGTH_LONG).show();
            return;
        }
        if (asin != null) {
            Intent a = new Intent(Intent.ACTION_VIEW, Uri.parse("aiv://aiv/detail?asin=" + asin)).setPackage(primePkg());
            if (tryStart(a)) return;
            Intent b = new Intent(Intent.ACTION_VIEW, Uri.parse("aiv://aiv/detail?asin=" + asin));
            if (tryStart(b)) return;
        }
        if (web != null) {
            Intent c = new Intent(Intent.ACTION_VIEW, web).setPackage(primePkg());
            if (tryStart(c)) return;
        }
        Intent l = pm.getLeanbackLaunchIntentForPackage(primePkg());
        if (l == null) l = pm.getLaunchIntentForPackage(primePkg());
        if (l != null && tryStart(l)) {
            Toast.makeText(this, title != null ? "Cerca in Prime Video: " + title : "Prime Video aperto", Toast.LENGTH_LONG).show();
            return;
        }
        Toast.makeText(this, "Impossibile aprire Prime Video", Toast.LENGTH_LONG).show();
    }

    /** Apre un link nell'app giusta (se installata); altrimenti nel browser. Mai il Play Store. */
    private void openExternal(Uri u, String pkg) {
        if (pkg != null) {
            Intent i = new Intent(Intent.ACTION_VIEW, u).setPackage(pkg);
            if (tryStart(i)) return;
        }
        if (!tryStart(new Intent(Intent.ACTION_VIEW, u))) {
            Toast.makeText(this, "Nessuna app per aprire questo link", Toast.LENGTH_LONG).show();
        }
    }

    private void serverLost() {
        pageOk = false;
        web.setVisibility(View.GONE);
        showManual("Home Cinema non risponde. Controlla che il PC sia acceso e Docker avviato.");
    }

    private class Chrome extends WebChromeClient {
        @Override
        public void onShowCustomView(View view, CustomViewCallback cb) {
            if (customView != null) { cb.onCustomViewHidden(); return; }
            customView = view;
            customCb = cb;
            web.setVisibility(View.GONE);
            root.addView(view, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        @Override
        public void onHideCustomView() {
            if (customView == null) return;
            root.removeView(customView);
            customView = null;
            if (customCb != null) customCb.onCustomViewHidden();
            customCb = null;
            web.setVisibility(View.VISIBLE);
            web.requestFocus();
        }

        @Override
        public Bitmap getDefaultVideoPoster() {
            return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        }
    }

        // ------------------------------------------------------------ download per guardare senza rete

    private File dlDir() {
        File d = new File(getFilesDir(), "dl");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private int dlCount() {
        File[] f = dlDir().listFiles((dir, n) -> n.endsWith(".mp4"));
        return f == null ? 0 : f.length;
    }

    private void openDownloadsPage() {
        panel.setVisibility(View.GONE);
        web.setVisibility(View.VISIBLE);
        web.loadUrl("file:///android_asset/offline.html");
        web.requestFocus();
    }

    private HttpURLConnection dlOpen(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(30000);
        return c;
    }

    private void dlCopy(String url, File dest, long[] st, boolean track) throws Exception {
        HttpURLConnection c = dlOpen(url);
        try {
            if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
            if (track) st[2] = c.getContentLengthLong();
            InputStream in = c.getInputStream();
            OutputStream out = new FileOutputStream(dest);
            try {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (st[0] == 3) throw new Exception("annullato");
                    out.write(buf, 0, n);
                    if (track) st[1] += n;
                }
            } finally {
                try { out.close(); } catch (Exception ignored) { }
                try { in.close(); } catch (Exception ignored) { }
            }
        } finally {
            c.disconnect();
        }
    }

    private void dlRun(final String job, final String fileUrl, final String subUrl, final String metaJson) {
        final long[] st = new long[]{0, 0, 0};
        dlState.put(job, st);
        dlPool.submit(() -> {
            File dir = dlDir();
            File part = new File(dir, job + ".part");
            File out = new File(dir, job + ".mp4");
            try {
                dlCopy(fileUrl, part, st, true);
                if (!part.renameTo(out)) throw new Exception("impossibile salvare il file");
                JSONObject meta = new JSONObject(metaJson);
                boolean hasSub = false;
                if (subUrl != null && subUrl.length() > 5) {
                    try { dlCopy(subUrl, new File(dir, job + ".vtt"), new long[]{0, 0, 0}, false); hasSub = true; } catch (Exception ignored) { }
                }
                String poster = meta.optString("poster", "");
                if (poster.startsWith("http")) {
                    try { dlCopy(poster, new File(dir, job + ".jpg"), new long[]{0, 0, 0}, false); } catch (Exception e) { meta.put("poster", ""); }
                }
                meta.put("id", job);
                meta.put("hasSub", hasSub);
                meta.put("added", System.currentTimeMillis());
                FileOutputStream fo = new FileOutputStream(new File(dir, job + ".json"));
                fo.write(meta.toString().getBytes("UTF-8"));
                fo.close();
                try { HttpURLConnection c = dlOpen(base + "/api/dl/done/" + job); c.getResponseCode(); c.disconnect(); } catch (Exception ignored) { }
                st[0] = 1;
            } catch (Exception e) {
                if (st[0] != 3) st[0] = 2;
                part.delete();
                out.delete();
                if (st[0] == 3) {
                    try { HttpURLConnection c = dlOpen(base + "/api/dl/done/" + job); c.getResponseCode(); c.disconnect(); } catch (Exception ignored) { }
                }
            }
        });
    }

    private void dlDeleteFiles(String id) {
        if (id == null || !id.matches("[A-Za-z0-9]{6,40}")) return;
        File dir = dlDir();
        for (String ext : new String[]{".mp4", ".vtt", ".jpg", ".json", ".part"}) new File(dir, id + ext).delete();
        dlState.remove(id);
    }

    private String dlListJson() {
        JSONArray arr = new JSONArray();
        File[] js = dlDir().listFiles((dir, n) -> n.endsWith(".json"));
        if (js != null) for (File j : js) {
            try {
                String id = j.getName().replace(".json", "");
                File mp4 = new File(dlDir(), id + ".mp4");
                if (!mp4.exists()) { j.delete(); continue; }
                java.io.FileInputStream fi = new java.io.FileInputStream(j);
                byte[] b = new byte[(int) j.length()];
                int off = 0, n;
                while (off < b.length && (n = fi.read(b, off, b.length - off)) > 0) off += n;
                fi.close();
                JSONObject o = new JSONObject(new String(b, "UTF-8"));
                o.put("bytes", mp4.length());
                arr.put(o);
            } catch (Exception ignored) { }
        }
        return arr.toString();
    }

    /** Ponte per la pagina web (usato nella fase 2: modalita' TV). */
    private class Bridge {
        @JavascriptInterface
        public boolean isTv() { return tv; }

                @JavascriptInterface
        public void dlStart(String job, String fileUrl, String subUrl, String metaJson) {
            if (job == null || !job.matches("[A-Za-z0-9]{6,40}")) return;
            dlRun(job, fileUrl, subUrl, metaJson);
        }

        @JavascriptInterface
        public String dlProgress(String job) {
            long[] st = dlState.get(job);
            if (st == null) return "{\"state\":-1,\"done\":0,\"total\":0}";
            return "{\"state\":" + st[0] + ",\"done\":" + st[1] + ",\"total\":" + st[2] + "}";
        }

        @JavascriptInterface
        public void dlCancel(String job) {
            long[] st = dlState.get(job);
            if (st != null && st[0] == 0) st[0] = 3;
        }

        @JavascriptInterface
        public String dlList() { return dlListJson(); }

        @JavascriptInterface
        public String dlDir() { return "file://" + MainActivity.this.dlDir().getAbsolutePath() + "/"; }

        @JavascriptInterface
        public void dlDelete(String id) { dlDeleteFiles(id); }

        @JavascriptInterface
        public String dlFree() { return String.valueOf(MainActivity.this.dlDir().getUsableSpace()); }

        @JavascriptInterface
        public void openDownloads() { ui.post(() -> openDownloadsPage()); }

        @JavascriptInterface
        public void openOnline() { ui.post(() -> connect(false)); }

        @JavascriptInterface
        public String version() { return "0.92"; }

        @JavascriptInterface
        public void openYoutube(String id) {
            if (id == null || !id.matches("[A-Za-z0-9_-]{6,20}")) return;
            final Uri u = Uri.parse("https://www.youtube.com/watch?v=" + id);
            ui.post(() -> openExternal(u, youtubePkg()));
        }

        @JavascriptInterface
        public void openPrime(String url, String asin, String title) {
            final Uri u = (url != null && url.startsWith("http")) ? Uri.parse(url) : null;
            final String a = (asin != null && asin.matches("[A-Z0-9]{10}")) ? asin : null;
            final String t = title;
            ui.post(() -> launchPrime(u, a, t));
        }

        @JavascriptInterface
        public void changeServer() {
            ui.post(() -> showManual("Cambia l'indirizzo del PC oppure cerca di nuovo."));
        }
    }

    // ------------------------------------------------------------ telecomando

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            handleBack();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            showManual("Cambia l'indirizzo del PC oppure cerca di nuovo.");
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private void handleBack() {
        if (customView != null) {
            chrome.onHideCustomView();
            return;
        }
        if (panel.getVisibility() == View.VISIBLE) {
            if (pageOk) {                       // ero nel menu di connessione: torno all'app
                panel.setVisibility(View.GONE);
                web.setVisibility(View.VISIBLE);
                web.requestFocus();
                return;
            }
            exitPress();
            return;
        }
        // lascio che sia la pagina a gestire "Indietro" (chiudere schede, tornare alla lista...)
        web.evaluateJavascript(
                "(function(){try{return !!(window.__tvBack&&window.__tvBack());}catch(e){return false;}})()",
                v -> { if (!"true".equals(v)) exitPress(); });
    }

    private void exitPress() {
        long now = System.currentTimeMillis();
        if (now - lastBack < 2000) {
            finish();
        } else {
            lastBack = now;
            Toast.makeText(this, "Premi ancora Indietro per uscire", Toast.LENGTH_SHORT).show();
        }
    }
}
