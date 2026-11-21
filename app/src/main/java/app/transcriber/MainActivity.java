package app.transcriber;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One screen: paste link(s), press Start. Each page is opened in the WebView,
 * scrolled from top to bottom by assets/extract.js, and its text is saved to
 * Downloads/Transcriber as a .txt file.
 */
public class MainActivity extends Activity {

    private static final String FOLDER = "Transcriber";
    private static final long POLL_MS = 800;
    /** How long a page may take to settle after it starts showing content. */
    private static final long LOAD_TIMEOUT_MS = 45_000;
    /** How long to wait on a "verify you are human" screen. */
    private static final long CHECK_TIMEOUT_MS = 180_000;
    /** How long scrolling may go without reporting progress. */
    private static final long SILENCE_TIMEOUT_MS = 60_000;
    private static final Pattern URL_PATTERN = Pattern.compile("https?://[^\\s<>\"']+");

    private static final int IDLE = 0;
    private static final int LOADING = 1;
    private static final int CAPTURING = 2;
    private static final int SAVING = 3;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private EditText urlsInput;
    private Button pasteButton;
    private Button startButton;
    private Button stopButton;
    private ProgressBar progressBar;
    private TextView statusView;
    private View fileRow;
    private WebView web;

    private String script;

    private final ArrayDeque<String> queue = new ArrayDeque<>();
    private final List<String> results = new ArrayList<>();
    private final ArrayList<Uri> saved = new ArrayList<>();
    private int total;
    private int index;
    private String currentUrl;

    private int phase = IDLE;
    /** Bumped for every page and on Stop, so late callbacks from an old page are ignored. */
    private int session;
    private boolean pageStarted;
    private long loadStart;
    private long contentStart;
    private long lastSignal;
    private long lastTextLen;
    private int stableCount;

    private final Runnable poll = this::probe;
    private final Runnable watchdog = this::checkSilence;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        urlsInput = findViewById(R.id.urls);
        pasteButton = findViewById(R.id.paste);
        startButton = findViewById(R.id.start);
        stopButton = findViewById(R.id.stop);
        progressBar = findViewById(R.id.progress);
        statusView = findViewById(R.id.status);
        fileRow = findViewById(R.id.fileRow);
        web = findViewById(R.id.web);

        applyWindowInsets(findViewById(R.id.root));

        try {
            script = readAsset("extract.js");
        } catch (IOException e) {
            script = "";
            statusView.setText("Could not load the page script: " + e.getMessage());
        }

        setUpWebView();

        pasteButton.setOnClickListener(v -> pasteFromClipboard());
        startButton.setOnClickListener(v -> startFromInput());
        stopButton.setOnClickListener(v -> stop());
        findViewById(R.id.open).setOnClickListener(v -> openLastFile());
        findViewById(R.id.share).setOnClickListener(v -> shareFiles());

        handleShareIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleShareIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Coming back from another app: give the page a fresh grace period.
        lastSignal = SystemClock.uptimeMillis();
    }

    @Override
    protected void onDestroy() {
        session++;
        phase = IDLE;
        ui.removeCallbacksAndMessages(null);
        io.shutdown();
        if (web != null) {
            web.stopLoading();
            web.destroy();
        }
        super.onDestroy();
    }

    // ---------------------------------------------------------------- set-up

    private void applyWindowInsets(View root) {
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Insets i = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.ime()
                        | WindowInsets.Type.displayCutout());
                v.setPadding(i.left, i.top, i.right, i.bottom);
                return WindowInsets.CONSUMED;
            }
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
    }

    private void setUpWebView() {
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setMediaPlaybackRequiresUserGesture(true);

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(web, true); // needed by security-check widgets

        web.addJavascriptInterface(new Bridge(), "TranscriberBridge");
        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String scheme = request.getUrl().getScheme();
                // Stay inside the WebView for web pages; ignore app links like intent://.
                return !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme));
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                if (phase == LOADING && url != null && url.startsWith("http")) pageStarted = true;
            }
        });
    }

    // ------------------------------------------------------------- input

    private void handleShareIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())) return;
        CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
        List<String> urls = extractUrls(text == null ? "" : text.toString());
        if (urls.isEmpty()) {
            toast("No link found in what was shared.");
            return;
        }
        urlsInput.setText(String.join("\n", urls));
        if (phase == IDLE) {
            startRun(urls);
        } else {
            toast("Still working. Press Start again when it finishes.");
        }
    }

    private void pasteFromClipboard() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip() || cm.getPrimaryClip() == null
                || cm.getPrimaryClip().getItemCount() == 0) {
            toast("Clipboard is empty.");
            return;
        }
        CharSequence clip = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
        String raw = clip == null ? "" : clip.toString().trim();
        List<String> urls = extractUrls(raw);
        String add = urls.isEmpty() ? raw : String.join("\n", urls);
        if (add.isEmpty()) {
            toast("Clipboard is empty.");
            return;
        }
        String existing = urlsInput.getText().toString().trim();
        urlsInput.setText(existing.isEmpty() ? add : existing + "\n" + add);
        urlsInput.setSelection(urlsInput.getText().length());
    }

    private void startFromInput() {
        List<String> urls = extractUrls(urlsInput.getText().toString());
        if (urls.isEmpty()) {
            setStatus("Paste a link first. It should start with https://");
            return;
        }
        hideKeyboard();
        startRun(urls);
    }

    static List<String> extractUrls(String text) {
        LinkedHashSet<String> found = new LinkedHashSet<>();
        Matcher m = URL_PATTERN.matcher(text);
        while (m.find()) {
            String u = m.group().replaceAll("[).,;:!?\\]]+$", "");
            if (u.length() > 10) found.add(u);
        }
        return new ArrayList<>(found);
    }

    // ------------------------------------------------------------- the run

    private void startRun(List<String> urls) {
        queue.clear();
        queue.addAll(urls);
        results.clear();
        saved.clear();
        total = urls.size();
        index = 0;
        fileRow.setVisibility(View.GONE);
        startButton.setEnabled(false);
        stopButton.setEnabled(true);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        nextPage();
    }

    private void nextPage() {
        ui.removeCallbacks(poll);
        ui.removeCallbacks(watchdog);
        currentUrl = queue.poll();
        if (currentUrl == null) {
            finishRun();
            return;
        }
        index++;
        session++;
        phase = LOADING;
        pageStarted = false;
        stableCount = 0;
        lastTextLen = -1;
        contentStart = 0;
        loadStart = SystemClock.uptimeMillis();
        progressBar.setProgress(0);
        setStatus(prefix() + "Opening " + currentUrl);
        web.stopLoading();
        web.loadUrl(currentUrl);
        ui.postDelayed(poll, POLL_MS);
    }

    /** While loading: ask the page how it is doing until its content settles. */
    private void probe() {
        if (phase != LOADING) return;
        long now = SystemClock.uptimeMillis();
        if (!pageStarted && now - loadStart < 8_000) {
            ui.postDelayed(poll, POLL_MS);
            return;
        }
        final int s = session;
        web.evaluateJavascript(script + "\n;window.__cc.probe();", value -> {
            if (s == session && phase == LOADING) onProbe(value);
        });
    }

    private void onProbe(String value) {
        long now = SystemClock.uptimeMillis();
        JSONObject o = parse(value);
        if (o == null) {
            if (now - loadStart > LOAD_TIMEOUT_MS) {
                beginCapture();
            } else {
                ui.postDelayed(poll, POLL_MS);
            }
            return;
        }

        if (o.optBoolean("challenge")) {
            contentStart = 0;
            stableCount = 0;
            lastTextLen = -1;
            if (now - loadStart > CHECK_TIMEOUT_MS) {
                pageFailed("The site's security check did not finish.");
                return;
            }
            setStatus(prefix() + "Waiting for the site's security check. If a box appears below, tap it.");
            ui.postDelayed(poll, POLL_MS);
            return;
        }

        if (contentStart == 0) contentStart = now;
        long len = o.optLong("textLen");
        int turns = o.optInt("turns");
        boolean complete = "complete".equals(o.optString("ready"));
        if (len == lastTextLen) {
            stableCount++;
        } else {
            stableCount = 0;
            lastTextLen = len;
        }

        setStatus(prefix() + (turns > 0
                ? "Page loaded (" + turns + " messages showing). Getting ready to scroll…"
                : "Loading page…"));

        boolean settled = complete && stableCount >= 3 && (turns > 0 || len > 300);
        if (settled || now - contentStart > LOAD_TIMEOUT_MS) {
            beginCapture();
        } else {
            ui.postDelayed(poll, POLL_MS);
        }
    }

    private void beginCapture() {
        phase = CAPTURING;
        lastSignal = SystemClock.uptimeMillis();
        setStatus(prefix() + "Scrolling through the page…");
        web.evaluateJavascript(script + "\n;window.__cc.start({token:" + session + ",stepDelay:200});", null);
        ui.postDelayed(watchdog, 5_000);
    }

    private void checkSilence() {
        if (phase != CAPTURING) return;
        if (SystemClock.uptimeMillis() - lastSignal > SILENCE_TIMEOUT_MS) {
            pageFailed("The page stopped responding while scrolling.");
            return;
        }
        ui.postDelayed(watchdog, 5_000);
    }

    private void onProgress(String json) {
        JSONObject o = parse(json);
        if (o == null || o.optInt("token") != session || phase != CAPTURING) return;
        lastSignal = SystemClock.uptimeMillis();
        int pct = o.optInt("pct");
        int items = o.optInt("items");
        progressBar.setProgress(pct);
        boolean turns = "turns".equals(o.optString("mode"));
        setStatus(prefix() + "Scrolling… " + pct + "%" + (turns ? " (" + items + " messages so far)" : ""));
    }

    private void onDone(String json) {
        JSONObject o = parse(json);
        if (o == null || o.optInt("token") != session || phase != CAPTURING) return;
        phase = SAVING;
        ui.removeCallbacks(watchdog);
        progressBar.setProgress(100);

        final int s = session;
        final String title = o.optString("title", "Claude page");
        final String text = o.optString("text", "");
        final boolean turns = "turns".equals(o.optString("mode"));
        final int count = o.optInt("count");
        final int gaps = o.optInt("gaps");
        setStatus(prefix() + "Saving…");

        io.execute(() -> {
            String line;
            Uri uri = null;
            try {
                uri = saveText(title, text);
                line = "✓ Saved " + displayName(uri)
                        + (turns ? " (" + count + " messages)" : "")
                        + (gaps > 0 ? ", " + gaps + " possible gap(s) marked [...]" : "");
            } catch (IOException | RuntimeException e) {
                line = "✗ Could not save " + title + ": " + e.getMessage();
            }
            final String result = line;
            final Uri file = uri;
            ui.post(() -> {
                if (file != null) saved.add(file);
                results.add(result);
                if (s == session) {
                    nextPage();
                } else {
                    finishRun(); // Stop was pressed while saving: just refresh the screen.
                }
            });
        });
    }

    private void onFail(String json) {
        JSONObject o = parse(json);
        if (o == null || o.optInt("token") != session || phase != CAPTURING) return;
        pageFailed(o.optString("message", "Unknown error"));
    }

    private void pageFailed(String why) {
        results.add("✗ " + currentUrl + ": " + why);
        nextPage();
    }

    private void stop() {
        if (phase == IDLE) return;
        session++;
        queue.clear();
        web.evaluateJavascript("window.__cc && (window.__cc.cancel = true);", null);
        web.stopLoading();
        results.add("Stopped.");
        finishRun();
    }

    private void finishRun() {
        phase = IDLE;
        ui.removeCallbacks(poll);
        ui.removeCallbacks(watchdog);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        startButton.setEnabled(true);
        stopButton.setEnabled(false);
        fileRow.setVisibility(saved.isEmpty() ? View.GONE : View.VISIBLE);
        String summary = saved.isEmpty()
                ? "Nothing was saved."
                : "Done. " + saved.size() + " file(s) in Downloads/" + FOLDER + ".";
        setStatus(summary);
    }

    private String prefix() {
        return total > 1 ? "[" + index + "/" + total + "] " : "";
    }

    private void setStatus(String current) {
        StringBuilder b = new StringBuilder();
        for (String r : results) b.append(r).append('\n');
        b.append(current);
        statusView.setText(b.toString());
    }

    // ------------------------------------------------------------- files

    private Uri saveText(String title, String text) throws IOException {
        String stamp = new SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(new Date());
        String name = safeFileName(title) + "_" + stamp + ".txt";

        ContentResolver resolver = getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);

        Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("Android refused to create the file");
        try (OutputStream out = resolver.openOutputStream(uri)) {
            if (out == null) throw new IOException("Could not open the file for writing");
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            resolver.delete(uri, null, null);
            throw e;
        }
        values.clear();
        values.put(MediaStore.MediaColumns.IS_PENDING, 0);
        resolver.update(uri, values, null, null);
        return uri;
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri,
                new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (RuntimeException ignored) {
            // fall through
        }
        return uri.getLastPathSegment();
    }

    static String safeFileName(String title) {
        String s = title == null ? "" : title;
        s = s.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ").replaceAll("\\s+", " ").trim();
        if (s.length() > 60) s = s.substring(0, 60).trim();
        return s.isEmpty() ? "Claude page" : s;
    }

    private void openLastFile() {
        if (saved.isEmpty()) return;
        Intent view = new Intent(Intent.ACTION_VIEW);
        view.setDataAndType(saved.get(saved.size() - 1), "text/plain");
        view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(view);
        } catch (ActivityNotFoundException e) {
            toast("No app here opens text files. Try Share instead.");
        }
    }

    private void shareFiles() {
        if (saved.isEmpty()) return;
        Intent send;
        if (saved.size() == 1) {
            send = new Intent(Intent.ACTION_SEND);
            send.putExtra(Intent.EXTRA_STREAM, saved.get(0));
        } else {
            send = new Intent(Intent.ACTION_SEND_MULTIPLE);
            send.putParcelableArrayListExtra(Intent.EXTRA_STREAM, new ArrayList<>(saved));
        }
        send.setType("text/plain");
        ClipData clip = ClipData.newRawUri("", saved.get(0));
        for (int i = 1; i < saved.size(); i++) clip.addItem(new ClipData.Item(saved.get(i)));
        send.setClipData(clip);
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(send, "Share transcript"));
    }

    // ------------------------------------------------------------- helpers

    private static JSONObject parse(String json) {
        if (json == null || !json.startsWith("{")) return null;
        try {
            return new JSONObject(json);
        } catch (JSONException e) {
            return null;
        }
    }

    private String readAsset(String name) throws IOException {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        }
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(urlsInput.getWindowToken(), 0);
        urlsInput.clearFocus();
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }

    /** Called by extract.js from a background thread; hops to the main thread. */
    public final class Bridge {
        @JavascriptInterface
        public void progress(String json) {
            ui.post(() -> onProgress(json));
        }

        @JavascriptInterface
        public void done(String json) {
            ui.post(() -> onDone(json));
        }

        @JavascriptInterface
        public void fail(String json) {
            ui.post(() -> onFail(json));
        }
    }
}
