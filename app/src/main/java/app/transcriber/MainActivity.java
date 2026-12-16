package app.transcriber;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One screen: paste link(s), press Start. Each page is opened in the WebView.
 *
 * Claude chat links: assets/hook.js keeps a copy of the chat data the page
 * downloads for itself, and assets/extract.js writes it out as text. If that
 * is not possible, or for any other page, extract.js scrolls the page from top
 * to bottom once its content is really showing and collects the text instead.
 *
 * Each page is saved as one text file in Downloads/Transcriber. A very long
 * chat is handed over from the page in ~2 MB pieces, all written into that file.
 */
public class MainActivity extends Activity {

    private static final String FOLDER = "Transcriber";
    private static final long POLL_MS = 800;
    /** A probe whose answer never came back is re-sent after this long. */
    private static final long PROBE_RETRY_MS = 5_000;
    /** The page must at least start loading within this time. */
    private static final long START_TIMEOUT_MS = 30_000;
    /** A Claude chat must show its messages within this time once the page is up. */
    private static final long CHAT_TIMEOUT_MS = 90_000;
    /** Any other page must settle within this time once it is up. */
    private static final long PAGE_TIMEOUT_MS = 45_000;
    /** How long to wait on a "verify you are human" screen. */
    private static final long CHECK_TIMEOUT_MS = 180_000;
    /** Hard limit for one page from start to the beginning of copying. */
    private static final long PAGE_DEADLINE_MS = 300_000;
    /** Very long chats can take a while to download on a phone connection. */
    private static final long DOWNLOAD_TIMEOUT_MS = 1_200_000;
    /** How long scrolling may go without reporting progress. */
    private static final long SILENCE_TIMEOUT_MS = 60_000;
    /** How often a page may reload itself while being copied before we give up. */
    private static final int MAX_RESTARTS = 4;
    private static final Pattern URL_PATTERN = Pattern.compile("https?://[^\\s<>\"']+");

    private static final int IDLE = 0;
    private static final int LOADING = 1;
    private static final int CAPTURING = 2;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final SecureRandom random = new SecureRandom();

    private View intro;
    private EditText urlsInput;
    private Button pasteButton;
    private Button startButton;
    private Button stopButton;
    private ProgressBar progressBar;
    private TextView statusView;
    private View fileRow;
    private WebView web;

    private String script;
    private String hook;
    private boolean hookInstalled;

    private final ArrayDeque<String> queue = new ArrayDeque<>();
    private final List<String> results = new ArrayList<>();
    private final ArrayList<Uri> saved = new ArrayList<>();
    private int total;
    private int index;
    private String currentUrl;
    private String previousHref;

    private int phase = IDLE;
    /** Bumped for every page and on Stop, so late callbacks from an old page are ignored. */
    private int session;
    /** Random per capture; the page script must echo it back. */
    private int token;
    private boolean pageStarted;
    private boolean probeInFlight;
    private long probeSentAt;
    private long loadStart;
    private long contentStart;
    private long lastSignal;
    private String lastSignature;
    private int stableCount;
    private int turnPolls;
    private int restarts;
    private int lastHttpError;
    private String lastSnippet = "";
    private boolean downloading;
    private boolean dataFailed;
    private boolean dataRoute;

    // Read by the bridge thread while the file is written.
    private volatile int captureToken;
    private volatile String captureStamp;
    private final List<Uri> partFiles = Collections.synchronizedList(new ArrayList<>());
    // The file being written, piece by piece (guarded by this).
    private OutputStream chunkOut;
    private Uri chunkUri;

    private boolean stopped;
    private long stoppedAt;

    private final Runnable poll = this::tick;
    private final Runnable watchdog = this::checkSilence;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        intro = findViewById(R.id.intro);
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
            hook = readAsset("hook.js");
        } catch (IOException e) {
            script = "";
            hook = null;
            statusView.setText("Could not load the page script: " + e.getMessage());
        }

        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            // Lets the page be inspected from desktop Chrome (chrome://inspect).
            WebView.setWebContentsDebuggingEnabled(true);
        }
        setUpWebView();

        pasteButton.setOnClickListener(v -> pasteFromClipboard());
        startButton.setOnClickListener(v -> startFromInput());
        stopButton.setOnClickListener(v -> stop());
        findViewById(R.id.open).setOnClickListener(v -> openLastFile());
        findViewById(R.id.share).setOnClickListener(v -> shareFiles());

        if (savedInstanceState == null) handleShareIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleShareIntent(intent);
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!stopped) return;
        stopped = false;
        // Time spent in the background does not count against the page.
        long now = SystemClock.uptimeMillis();
        long away = now - stoppedAt;
        loadStart += away;
        if (contentStart != 0) contentStart += away;
        lastSignal = now;
        probeInFlight = false;
        if (phase == LOADING) {
            ui.removeCallbacks(poll);
            ui.post(poll);
        } else if (phase == CAPTURING) {
            ui.removeCallbacks(watchdog);
            ui.postDelayed(watchdog, 5_000);
        }
    }

    @Override
    protected void onStop() {
        stopped = true;
        stoppedAt = SystemClock.uptimeMillis();
        ui.removeCallbacks(poll);
        ui.removeCallbacks(watchdog);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        session++;
        phase = IDLE;
        captureToken = 0;
        closeChunkFile(false);
        ui.removeCallbacksAndMessages(null);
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
        // Pop-ups are ignored instead of replacing the page being copied.
        s.setSupportMultipleWindows(true);
        // The user agent is left as WebView's own: changing it confuses security checks.

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(web, true); // needed by security-check widgets

        web.addJavascriptInterface(new Bridge(), "TranscriberBridge");
        hookInstalled = false;
        if (hook != null && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                WebViewCompat.addDocumentStartJavaScript(web, hook, Collections.singleton("https://claude.ai"));
                hookInstalled = true;
            } catch (RuntimeException e) {
                hookInstalled = false; // older WebView: the app scrolls instead
            }
        }
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
                return false;
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (!request.isForMainFrame()) return false;
                String scheme = request.getUrl().getScheme();
                if (scheme == null) return true;
                switch (scheme.toLowerCase(Locale.ROOT)) {
                    case "http":
                    case "https":
                    case "about":
                    case "blob":
                    case "data":
                        return false;
                    default:
                        return true; // app links like intent:// or market://
                }
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                if (view != web || url == null || !url.startsWith("http")) return;
                onMainFrameNavigation();
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                if (view != web || url == null || phase != CAPTURING) return;
                // The page switched to another screen (for example a sign-in page) mid-copy.
                if (isShareUrl(currentUrl) && !isShareUrl(url)) restartWaiting();
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (view != web || !request.isForMainFrame() || phase != LOADING) return;
                String what = String.valueOf(error.getDescription());
                if (what.contains("ERR_ABORTED")) return; // a navigation we replaced ourselves
                failLater("Couldn't load the page (" + what + "). Check your internet connection.");
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse response) {
                if (view != web || !request.isForMainFrame() || phase != LOADING) return;
                int code = response.getStatusCode();
                if (isChallengeResponse(response)) return; // the page shows a security check; we wait for it
                lastHttpError = code;
                if (code == 404 || code == 410) {
                    failLater("The site says this page doesn't exist (" + code + "). Check the link is complete and the chat is still shared.");
                } else if (code >= 400 && code < 500 && code != 403 && code != 429) {
                    failLater("The site answered with error " + code + ".");
                }
                // 403, 429 and 5xx: the page may still recover (security check, retry); the timeouts decide.
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                // Android stopped the page (often low memory). Keep the app alive and start fresh.
                ui.post(() -> {
                    recreateWebView();
                    if (phase != IDLE) pageFailed("The page crashed (Android stopped it, maybe low on memory).");
                });
                return true;
            }
        });
    }

    /** Fails the current page from inside a WebView callback, once that callback has returned. */
    private void failLater(String why) {
        final int s = session;
        ui.post(() -> {
            if (s == session) pageFailed(why);
        });
    }

    private void recreateWebView() {
        ViewGroup parent = (ViewGroup) web.getParent();
        int at = parent.indexOfChild(web);
        ViewGroup.LayoutParams lp = web.getLayoutParams();
        parent.removeView(web);
        web.destroy();
        web = new WebView(this);
        web.setId(R.id.web);
        parent.addView(web, at, lp);
        setUpWebView();
    }

    private static boolean isChallengeResponse(WebResourceResponse response) {
        Map<String, String> headers = response.getResponseHeaders();
        if (headers == null) return false;
        for (Map.Entry<String, String> h : headers.entrySet()) {
            if ("cf-mitigated".equalsIgnoreCase(h.getKey())) return true;
        }
        return false;
    }

    static boolean isShareUrl(String url) {
        if (url == null) return false;
        Uri u = Uri.parse(url);
        String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
        String path = u.getPath() == null ? "" : u.getPath();
        return (host.equals("claude.ai") || host.endsWith(".claude.ai")) && path.startsWith("/share/");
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
        previousHref = null;
        fileRow.setVisibility(View.GONE);
        // Give the page as much of the screen as possible while it is copied.
        intro.setVisibility(View.GONE);
        urlsInput.setVisibility(View.GONE);
        pasteButton.setEnabled(false);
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
        probeInFlight = false;
        restarts = 0;
        lastHttpError = 0;
        lastSnippet = "";
        downloading = false;
        dataFailed = !hookInstalled;
        resetSettling();
        loadStart = SystemClock.uptimeMillis();
        progressBar.setProgress(0);
        setStatus(prefix() + "Opening " + currentUrl);
        web.stopLoading();
        web.loadUrl(currentUrl);
        ui.postDelayed(poll, POLL_MS);
    }

    private void resetSettling() {
        contentStart = 0;
        stableCount = 0;
        turnPolls = 0;
        lastSignature = null;
    }

    /** A new document started loading in the WebView (first load, redirect or reload). */
    private void onMainFrameNavigation() {
        if (phase == LOADING) {
            pageStarted = true;
            resetSettling();
        } else if (phase == CAPTURING) {
            restartWaiting(); // the page reloaded itself mid-copy
        }
    }

    /** Goes back to waiting for the page, e.g. after it reloaded while being copied. */
    private void restartWaiting() {
        if (phase != CAPTURING) return;
        if (++restarts > MAX_RESTARTS) {
            pageFailed("The page kept reloading while it was being copied.");
            return;
        }
        web.evaluateJavascript("window.__cc && (window.__cc.cancel = true);", null);
        token = 0;
        phase = LOADING;
        pageStarted = true;
        probeInFlight = false;
        resetSettling();
        ui.removeCallbacks(watchdog);
        ui.removeCallbacks(poll);
        ui.postDelayed(poll, POLL_MS);
        setStatus(prefix() + "The page changed while copying; waiting for it again…");
    }

    /** While loading: ask the page how it is doing, on a steady timer. */
    private void tick() {
        if (phase != LOADING || stopped) return;
        ui.postDelayed(poll, POLL_MS);
        long now = SystemClock.uptimeMillis();
        if (now - loadStart > (downloading ? DOWNLOAD_TIMEOUT_MS : PAGE_DEADLINE_MS)) {
            pageFailed(downloading ? "The chat took too long to download." : "The page took too long to load.");
            return;
        }
        if (!pageStarted) {
            if (now - loadStart > START_TIMEOUT_MS) pageFailed("The page didn't start loading. Check your internet connection.");
            return;
        }
        if (probeInFlight && now - probeSentAt < PROBE_RETRY_MS) return;
        probeInFlight = true;
        probeSentAt = now;
        final int s = session;
        web.evaluateJavascript(script + "\n;window.__cc.probe();", value -> {
            if (s != session) return;
            probeInFlight = false;
            if (phase == LOADING) onProbe(value);
        });
    }

    private void onProbe(String value) {
        long now = SystemClock.uptimeMillis();
        JSONObject o = parse(value);
        if (o == null) return; // between pages; the next tick asks again

        String href = o.optString("href");
        if (previousHref != null && href.equals(previousHref) && !href.equals(currentUrl)) {
            return; // still the previous page
        }

        if (o.optBoolean("challenge")) {
            resetSettling();
            if (now - loadStart > CHECK_TIMEOUT_MS) {
                pageFailed("The site's security check did not finish.");
                return;
            }
            setStatus(prefix() + "Waiting for the site's security check. If a box appears below, tap it.");
            return;
        }

        String path = o.optString("path");
        if (isShareUrl(currentUrl) && path.startsWith("/login")) {
            pageFailed("This link needs signing in, so it can't be copied. Only public links work: in Claude, "
                    + "open Share, choose the public link option, and copy that link.");
            return;
        }
        String error = o.optString("error");
        if (!error.isEmpty()) {
            pageFailed("The page shows: \"" + error + "\"");
            return;
        }

        // Claude chats: use the chat data the page downloaded for itself.
        JSONObject snap = o.optJSONObject("snapshot");
        String snapState = snap == null ? "none" : snap.optString("state");
        downloading = false;
        if (!dataFailed && "done".equals(snapState)) {
            beginCapture(true);
            return;
        }
        if (!dataFailed && "pending".equals(snapState)) {
            downloading = true;
            setStatus(prefix() + "Downloading the chat… " + megabytes(snap.optLong("bytes")));
            return;
        }

        if (contentStart == 0) contentStart = now;
        boolean share = isShareUrl(currentUrl);
        int turns = o.optInt("turns");
        long turnChars = o.optLong("turnChars");
        long visible = o.optLong("visibleLen");
        boolean loading = o.optBoolean("loading");
        boolean complete = "complete".equals(o.optString("ready"));
        lastSnippet = o.optString("snippet");

        String signature = share ? turns + ":" + turnChars : String.valueOf(visible);
        if (signature.equals(lastSignature)) {
            stableCount++;
        } else {
            stableCount = 0;
            lastSignature = signature;
        }
        turnPolls = turns > 0 ? turnPolls + 1 : 0;
        long waited = now - contentStart;

        if (turns > 0) {
            setStatus(prefix() + "Chat is showing (" + turns + " messages so far). Starting to scroll…");
        } else {
            setStatus(prefix() + "Waiting for the page to show the chat… " + (waited / 1000) + " s");
        }

        boolean ready;
        if (turns > 0 && !loading) {
            ready = turnPolls >= 2; // messages are showing; the scroll waits for the rest
        } else if (share) {
            ready = false; // a chat link is only ready once messages show
        } else {
            ready = complete && !loading && visible > 200 && stableCount >= 3;
        }
        if (ready) {
            beginCapture();
            return;
        }

        if (share && waited > CHAT_TIMEOUT_MS) {
            pageFailed("The chat didn't appear within " + (CHAT_TIMEOUT_MS / 1000) + " seconds"
                    + (lastHttpError > 0 ? " (the site answered with error " + lastHttpError + ")" : "")
                    + ". The page was showing: \"" + lastSnippet + "\". Try again, or check the link opens in your browser.");
        } else if (!share && waited > PAGE_TIMEOUT_MS) {
            if (visible > 0 && !loading) {
                beginCapture();
            } else {
                pageFailed("The page didn't finish loading. It was showing: \"" + lastSnippet + "\"");
            }
        }
    }

    private void beginCapture() {
        beginCapture(false);
    }

    private void beginCapture(boolean fromData) {
        phase = CAPTURING;
        dataRoute = fromData;
        token = 1 + random.nextInt(1_000_000_000);
        captureStamp = new SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(new Date());
        closeChunkFile(false);
        partFiles.clear();
        captureToken = token;
        lastSignal = SystemClock.uptimeMillis();
        ui.removeCallbacks(poll);
        setStatus(prefix() + (fromData ? "Copying the chat…" : "Scrolling through the page…"));
        String opts = "{token:" + token + ",route:'" + (fromData ? "data" : "page") + "',stepDelay:150,fastScreens:2.5,waitForTurnsMs:"
                + (isShareUrl(currentUrl) ? 20000 : 0) + "}";
        web.evaluateJavascript(script + "\n;window.__cc.start(" + opts + ");", null);
        ui.removeCallbacks(watchdog);
        ui.postDelayed(watchdog, 5_000);
    }

    private void checkSilence() {
        if (phase != CAPTURING || stopped) return;
        if (SystemClock.uptimeMillis() - lastSignal > SILENCE_TIMEOUT_MS) {
            pageFailed("The page stopped responding while scrolling.");
            return;
        }
        ui.postDelayed(watchdog, 5_000);
    }

    private boolean fromThisCapture(JSONObject o) {
        return o != null && phase == CAPTURING && token != 0 && o.optInt("token") == token;
    }

    private void onProgress(String json) {
        JSONObject o = parse(json);
        if (!fromThisCapture(o)) return;
        lastSignal = SystemClock.uptimeMillis();
        int pct = o.optInt("pct");
        int items = o.optInt("items");
        progressBar.setProgress(pct);
        if ("data".equals(o.optString("mode"))) {
            if ("writing".equals(o.optString("phase"))) {
                setStatus(prefix() + "Saving " + items + " messages… " + pct + "%");
            } else {
                setStatus(prefix() + "Reading the chat…");
            }
            return;
        }
        boolean turns = "turns".equals(o.optString("mode"));
        setStatus(prefix() + "Scrolling… " + pct + "%" + (turns ? " (" + items + " messages so far)" : ""));
    }

    private void onDone(String json) {
        JSONObject o = parse(json);
        if (!fromThisCapture(o)) return;
        ui.removeCallbacks(watchdog);
        captureToken = 0;
        closeChunkFile(true); // normally already finished by the last piece

        boolean turns = "turns".equals(o.optString("mode"));
        int count = o.optInt("count");
        List<Uri> files;
        synchronized (partFiles) {
            files = new ArrayList<>(partFiles);
            partFiles.clear();
        }
        if (isShareUrl(currentUrl) && (!turns || count == 0)) {
            deleteFiles(files);
            pageFailed("No chat messages were found on the page, so nothing was saved.");
            return;
        }
        previousHref = o.optString("url", null);
        progressBar.setProgress(100);
        saved.addAll(files);
        int gaps = o.optInt("gaps");
        String where = files.isEmpty() ? "nothing" : displayName(files.get(0));
        results.add("✓ " + o.optString("title", "Page") + ": saved " + where
                + (turns ? " (" + count + " messages" + ("data".equals(o.optString("source")) ? "" : ", copied by scrolling") + ")" : "")
                + (gaps > 0 ? ", " + gaps + " possible gap(s) marked [...]" : ""));
        CookieManager.getInstance().flush();
        nextPage();
    }

    private void onFail(String json) {
        JSONObject o = parse(json);
        if (!fromThisCapture(o)) return;
        captureToken = 0;
        closeChunkFile(false);
        List<Uri> files;
        synchronized (partFiles) {
            files = new ArrayList<>(partFiles);
            partFiles.clear();
        }
        deleteFiles(files);
        if (dataRoute && !"Stopped".equals(o.optString("message"))) {
            // Reading the chat data failed: fall back to scrolling the page.
            dataFailed = true;
            phase = LOADING;
            token = 0;
            probeInFlight = false;
            resetSettling();
            ui.removeCallbacks(watchdog);
            ui.removeCallbacks(poll);
            ui.postDelayed(poll, POLL_MS);
            setStatus(prefix() + "Couldn't read the chat data (" + o.optString("message") + "). Scrolling the page instead…");
            return;
        }
        pageFailed(o.optString("message", "Unknown error"));
    }

    private void pageFailed(String why) {
        if (phase == IDLE) return;
        captureToken = 0;
        closeChunkFile(false);
        results.add("✗ " + currentUrl + "\n   " + why);
        nextPage();
    }

    private void stop() {
        if (phase == IDLE) return;
        session++;
        captureToken = 0;
        closeChunkFile(false);
        queue.clear();
        web.evaluateJavascript("window.__cc && (window.__cc.cancel = true);", null);
        web.stopLoading();
        results.add("Stopped.");
        finishRun();
    }

    private void finishRun() {
        phase = IDLE;
        token = 0;
        ui.removeCallbacks(poll);
        ui.removeCallbacks(watchdog);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        intro.setVisibility(View.VISIBLE);
        urlsInput.setVisibility(View.VISIBLE);
        pasteButton.setEnabled(true);
        startButton.setEnabled(true);
        stopButton.setEnabled(false);
        fileRow.setVisibility(saved.isEmpty() ? View.GONE : View.VISIBLE);
        web.stopLoading();
        web.loadUrl("about:blank"); // a huge chat page uses a lot of memory; let it go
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

    /**
     * Writes one piece of the text. Called on the bridge thread, in order, so only
     * one piece is in memory at a time. The first piece creates
     * Transcriber/<title>_<time>.txt, each piece is added to it, and the last one
     * finishes it.
     */
    private synchronized boolean writeChunk(int forToken, int index, int total, String title, String text) {
        if (forToken == 0 || forToken != captureToken) {
            closeChunkFile(false);
            return false;
        }
        try {
            if (index == 0) {
                closeChunkFile(false);
                chunkUri = createFile(FOLDER, safeFileName(title) + "_" + captureStamp + ".txt");
                partFiles.add(chunkUri);
                chunkOut = getContentResolver().openOutputStream(chunkUri);
                if (chunkOut == null) throw new IOException("Could not open the file for writing");
            } else if (chunkOut == null) {
                return false;
            }
            chunkOut.write(text.getBytes(StandardCharsets.UTF_8));
            if (index == total - 1) closeChunkFile(true);
            return true;
        } catch (IOException | RuntimeException e) {
            closeChunkFile(false);
            return false;
        }
    }

    /** Finishes the file being written (keep) or deletes it (a failed or stopped copy). */
    private synchronized void closeChunkFile(boolean keep) {
        if (chunkOut != null) {
            try {
                chunkOut.close();
            } catch (IOException e) {
                keep = false;
            }
            chunkOut = null;
        }
        if (chunkUri == null) return;
        try {
            if (keep) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                getContentResolver().update(chunkUri, done, null, null);
            } else {
                getContentResolver().delete(chunkUri, null, null);
            }
        } catch (RuntimeException ignored) {
            // nothing more to do
        }
        chunkUri = null;
    }

    /** Creates an empty, still-hidden file in Downloads/<folder>. */
    private Uri createFile(String folder, String name) throws IOException {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + folder);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("Android refused to create the file");
        return uri;
    }

    private void deleteFiles(List<Uri> files) {
        for (Uri u : files) {
            try {
                getContentResolver().delete(u, null, null);
            } catch (RuntimeException ignored) {
                // nothing more to do
            }
        }
    }

    private static String megabytes(long bytes) {
        return bytes <= 0 ? "" : String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0);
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
        if (s.codePointCount(0, s.length()) > 60) s = s.substring(0, s.offsetByCodePoints(0, 60)).trim();
        return s.isEmpty() ? "Claude chat" : s;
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
        /** Adds one piece of the text to the file; runs on the bridge thread and returns once written. */
        @JavascriptInterface
        public boolean chunk(int forToken, int index, int total, String title, String text) {
            boolean ok = writeChunk(forToken, index, total, title, text);
            if (ok) {
                ui.post(() -> lastSignal = SystemClock.uptimeMillis());
            }
            return ok;
        }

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
