package com.fresh4k.androidtv;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The fresh4k UI (web/, staged into assets by stage.py) running on the TV itself. The portal
 * client is Portal.java, a port of the LG build's Node service. The page talks to it through
 * the fkNative bridge in tv/app/transport.js, the same way the LG build does.
 */
public class MainActivity extends Activity {

    private WebView web;
    private Portal portal;
    private final ExecutorService work = Executors.newCachedThreadPool();
    private final Handler ui = new Handler(Looper.getMainLooper());

    // Android remote key -> the code the TV remote sends (see fkKeyMap in tv/app/transport.js).
    // The page maps those codes itself, so this file sends the TV codes, not the K.* values.
    private static final Map<Integer, Integer> KEY_MAP = new HashMap<>();
    static {
        KEY_MAP.put(KeyEvent.KEYCODE_BACK, 413);               // Back acts as the TV's Stop (closes a screen)
        KEY_MAP.put(KeyEvent.KEYCODE_MEDIA_STOP, 413);
        KEY_MAP.put(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 415);   // Play (the page toggles pause)
        KEY_MAP.put(KeyEvent.KEYCODE_MEDIA_PLAY, 415);
        KEY_MAP.put(KeyEvent.KEYCODE_MEDIA_PAUSE, 415);
        KEY_MAP.put(KeyEvent.KEYCODE_MEDIA_REWIND, 412);
        KEY_MAP.put(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, 417);
        KEY_MAP.put(KeyEvent.KEYCODE_CHANNEL_UP, 33);          // sent as PageUp; the page maps it to next channel
        KEY_MAP.put(KeyEvent.KEYCODE_CHANNEL_DOWN, 34);        // sent as PageDown; previous channel
        KEY_MAP.put(KeyEvent.KEYCODE_INFO, 457);
        KEY_MAP.put(KeyEvent.KEYCODE_PROG_RED, 403);
        KEY_MAP.put(KeyEvent.KEYCODE_PROG_GREEN, 404);
        KEY_MAP.put(KeyEvent.KEYCODE_PROG_YELLOW, 405);
        KEY_MAP.put(KeyEvent.KEYCODE_PROG_BLUE, 406);
    }

    /** The page's only call into native code: fkNative.call(id, "api", '{"path":..,"params":..}'). */
    final class Native {
        @JavascriptInterface
        public void call(final int id, final String method, final String json) {
            work.execute(new Runnable() {
                @Override public void run() {
                    JSONObject reply = new JSONObject();
                    try {
                        JSONObject req = new JSONObject(json);
                        Object data = portal.route(req.optString("path", ""), req.optJSONObject("params"));
                        reply.put("ok", true);
                        reply.put("data", data);
                    } catch (Portal.PortalError e) {
                        putError(reply, e.getMessage());
                    } catch (Exception e) {
                        putError(reply, String.valueOf(e.getMessage()));
                    }
                    final String text = reply.toString();
                    ui.post(new Runnable() {
                        @Override public void run() {
                            web.evaluateJavascript("window.fkResolve(" + id + "," + JSONObject.quote(text) + ");", null);
                        }
                    });
                }
            });
        }
    }

    private static void putError(JSONObject reply, String message) {
        try {
            reply.put("ok", false);
            reply.put("error", message);
        } catch (org.json.JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        try {
            portal = new Portal(new JSONObject(readAsset("config.json")));
        } catch (Exception e) {
            TextView msg = new TextView(this);
            msg.setTextSize(20);
            msg.setPadding(60, 60, 60, 60);
            msg.setText("config.json is missing or invalid in the app. Run android-tv/stage.py and rebuild.\n\n"
                + e.getMessage());
            setContentView(msg);
            return;
        }

        web = new WebView(this);
        web.setBackgroundColor(0xFF0A0C10);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);                  // My List, resume points and settings live in localStorage
        s.setAllowFileAccess(true);                    // the UI is in the app's assets
        s.setMediaPlaybackRequiresUserGesture(false);  // start playback without a tap
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        // The page sizes itself to window.innerWidth (app.js scale()). Use the real screen width,
        // not Android's default 980 px layout, so the UI fills the TV.
        s.setUseWideViewPort(false);
        s.setLoadWithOverviewMode(false);

        web.setWebChromeClient(new WebChromeClient());
        web.addJavascriptInterface(new Native(), "fkNative");
        web.loadUrl("file:///android_asset/web/index.html");
    }

    private String readAsset(String name) throws java.io.IOException {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(getAssets().open(name), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
        }
        return sb.toString();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        Integer mapped = KEY_MAP.get(keyCode);
        if (mapped != null && web != null) {
            sendKey(mapped);
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    /** Fires a keydown with the given code into the page, as the TV's remote would. */
    private void sendKey(int code) {
        web.evaluateJavascript(
            "(function(){var e=document.createEvent('Event');e.initEvent('keydown',true,true);" +
            "e.keyCode=" + code + ";e.which=" + code + ";document.dispatchEvent(e);})();", null);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (web != null) web.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) web.onResume();
    }

    @Override
    protected void onDestroy() {
        work.shutdownNow();
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
