/*
 * Mureka Player - load and play all Mureka songs of an account
 * Android host, the one WebView the player lives in
 *
 * Copyright (C) 2026 EvTheFuture
 * https://github.com/EvTheFuture/MurekaPlayer
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package dev.evthefuture.murekaplayer;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.MutableContextWrapper;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.VpnService;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.Settings;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

// The player runs in a single WebView that belongs to the app, not to the
// screen. The service creates it, even at boot with nothing on screen, and
// the activity only borrows it to show it. Closing the activity leaves the
// player playing and the web view working
final class PlayerWeb {

    static final String HOME = "https://www.mureka.ai/";

    // What only a visible activity can do for the page: show a popup window,
    // such as the Google sign in, and open the file picker
    interface Host {
        boolean openPopup(Message resultMsg);

        void closePopup();

        boolean showFileChooser(ValueCallback<Uri[]> callback, WebChromeClient.FileChooserParams params);

        // Fullscreen from the page, the player's fullscreen button and the
        // screen off cover. The view is what the page shows fullscreen
        void showFullscreen(android.view.View view, WebChromeClient.CustomViewCallback callback);

        void hideFullscreen();

        // Android's question whether the app may run a VPN, which only an
        // activity can show
        void askVpnPermission(Intent intent);

        void finishApp();

        // The page's process died and a new WebView took the old one's place
        void replaceWeb(WebView fresh);

        // Save a file the player built, asking the user where it goes. Only
        // an activity can show that question
        void saveFile(String name, String text);

        // Hide or show Android's status and navigation bars, which only an
        // activity can do
        void applyFullscreen();

        // Android's question whether the app may see Bluetooth devices,
        // which only an activity can show
        void askBluetoothPermission();

        // Android's question whether the app may turn WireGuard tunnels on
        // and off, which only an activity can show
        void askWireGuardPermission();

        // The web view as the screen on a tablet, or the Mureka page, as
        // the settings now say
        void applyScreen();

        // Back from the Mureka page to the web view on a tablet
        void showWebView();

        // The microphone for Mureka's page, a recording to remix. Android
        // is asked first when the app may not use it yet, which only an
        // activity can do; the request is granted or denied after
        void askMicrophone(PermissionRequest request);
    }

    // Whether the phone has a working internet connection, as Android last
    // said, and whether the player runs on the app's offline page
    private static volatile boolean online = true;
    private static volatile boolean offlinePage = false;
    private static boolean watchingNetwork = false;

    // The network the phone last used for the internet, so a switch to
    // another one, Wi-Fi to mobile data say, has the player check Mureka
    private static Network lastNetwork = null;

    // The page the player runs on when Mureka cannot be reached. It is
    // handed out at Mureka's own address, so the player has its library,
    // its stored songs and its covers, which are kept for that address
    private static final String OFFLINE_PAGE = "<!doctype html><html><head><meta charset=\"utf-8\">"
        + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1, viewport-fit=cover\">"
        + "<title>Mureka Player</title>"
        + "<style>html,body{margin:0;height:100%;overflow:hidden;background:#000}</style>"
        + "</head><body></body></html>";

    private static WebView web;
    private static MutableContextWrapper context;
    private static Context appContext;
    private static WeakReference<Host> hostRef = new WeakReference<>(null);
    private static String playerJs;

    private PlayerWeb() {
    }

    static boolean exists() {
        return web != null;
    }

    // The player's WebView, created and loaded the first time it is asked
    // for. Main thread only
    static WebView get(Context c) {

        if (web != null) {
            return web;
        }

        appContext = c.getApplicationContext();
        playerJs = readAsset(appContext, "player.js");
        WebViewSettings.applyDebugging(appContext);

        // A context that can be pointed at the activity while it is on
        // screen, which dialogs and popups need, and back at the application
        // when it is not, so the activity is never kept alive by the page
        context = new MutableContextWrapper(appContext);

        web = setUp(new PageView(context));
        web.setWebViewClient(new MainClient());
        web.setWebChromeClient(new MainChrome());
        web.addJavascriptInterface(new Bridge(), "MurekaHost");

        CookieManager cookies = CookieManager.getInstance();

        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(web, true);

        Hub.attach(web, PlayerWeb::quitAll);

        // Without internet the offline page is opened at once, rather than
        // waiting for Mureka's site to fail
        online = hasInternet(appContext);
        offlinePage = !online;
        watchNetwork(appContext);
        web.loadUrl(HOME);

        return web;
    }

    static void attachHost(Activity activity, Host host) {

        if (context != null) {
            context.setBaseContext(activity);
        }

        hostRef = new WeakReference<>(host);
    }

    static void detachHost(Host host) {

        if (hostRef.get() != host) {
            return;
        }

        hostRef = new WeakReference<>(null);

        if (context != null && appContext != null) {
            context.setBaseContext(appContext);
        }

        if (web != null && web.getParent() instanceof ViewGroup) {
            ((ViewGroup) web.getParent()).removeView(web);
        }
    }

    // Quit from the notification: the page, the service and the activity
    static void quitAll() {

        Host host = hostRef.get();

        if (host != null) {
            host.finishApp();
        }

        AutoService.quit();

        if (appContext != null) {
            appContext.stopService(new Intent(appContext, PlayerService.class));
        }

        if (web != null) {

            if (web.getParent() instanceof ViewGroup) {
                ((ViewGroup) web.getParent()).removeView(web);
            }

            web.destroy();
            web = null;
        }

        Hub.detach();
    }

    // A WebView set up like a real phone browser. Google refuses to sign in
    // inside anything that calls itself a WebView, so the markers that give
    // it away are taken out of the user agent
    static WebView make(Context c) {
        return setUp(new WebView(c));
    }

    @SuppressWarnings("deprecation")
    private static WebView setUp(WebView w) {

        WebSettings s = w.getSettings();

        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);

        // No files or content of the phone for the pages shown
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportMultipleWindows(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);

        String ua = s.getUserAgentString()
            .replace("; wv)", ")")
            .replaceAll("Version/\\d+(\\.\\d+)* ", "");

        s.setUserAgentString(ua);
        w.setBackgroundColor(Color.parseColor("#1d1d22"));

        // The page runs in a process of its own. Off screen Android counts
        // it as unimportant and freezes it after a while, and the player then
        // does nothing until the app is opened again. Kept important, the
        // page keeps running with the phone asleep in a pocket or a bag
        w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);

        return w;
    }

    // How long the page counts as on screen after a command
    private static final long WAKE_MS = 15000;

    // A command arrived, from a Bluetooth button, the lock screen or a web
    // view. Main thread only
    static void wake() {

        if (web instanceof PageView) {
            ((PageView) web).wakeFor(WAKE_MS);
        }
    }

    // The player's own WebView. Android tells a WebView its window is hidden
    // as soon as the screen goes off, and the page's paused song then does
    // not start again while it stays hidden: the lock screen shows it
    // playing, but no sound comes until the phone is unlocked. For a short
    // while after each command the view tells the page its window is
    // visible, so the song gets going. Once it plays it keeps playing with
    // the screen off, as it always has, and the rest of the time the page
    // sees the window as it really is, so a paused player uses nothing
    static final class PageView extends WebView {

        private int realVisibility = VISIBLE;
        private long awakeUntil;

        private final Runnable settle = this::applyVisibility;

        PageView(Context c) {
            super(c);
        }

        @Override
        protected void onWindowVisibilityChanged(int visibility) {

            realVisibility = visibility;
            applyVisibility();
        }

        void wakeFor(long ms) {

            awakeUntil = SystemClock.uptimeMillis() + ms;
            applyVisibility();

            // A view's own post waits while it has no window, the main
            // handler runs either way
            MAIN.removeCallbacks(settle);
            MAIN.postDelayed(settle, ms);
        }

        private void applyVisibility() {

            boolean awake = SystemClock.uptimeMillis() < awakeUntil;

            super.onWindowVisibilityChanged(awake ? VISIBLE : realVisibility);
        }
    }

    // Web pages stay in the app, anything else, mail or a store link, goes
    // to whichever app handles it
    static boolean openOutside(WebResourceRequest request) {

        Uri uri = request.getUrl();
        String scheme = uri.getScheme();

        if ("http".equals(scheme) || "https".equals(scheme)) {
            return false;
        }

        // Another app opened only for a tap, never by a page on its own
        if (appContext != null && request.hasGesture()) {

            try {
                appContext.startActivity(new Intent(Intent.ACTION_VIEW, uri)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (ActivityNotFoundException e) {
                // Nothing handles it, the tap simply does nothing
            } catch (RuntimeException e) {
                Hub.note("Page", "could not open a link in another app: " + e.getClass().getSimpleName());
            }
        }

        return true;
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    // The player has a file to save. On screen the user is asked where it
    // goes, otherwise it lands in Downloads, which needs nobody to answer
    static void saveFile(String name, String text) {

        MAIN.post(() -> {

            Host host = hostRef.get();

            if (host != null) {

                host.saveFile(name, text);
                return;
            }

            saveToDownloads(name, text);
        });
    }

    // Straight into the phone's Downloads folder, no question asked
    static void saveToDownloads(String name, String text) {

        if (appContext == null) {

            savedResult(false, "Nothing to save with");
            return;
        }

        byte[] data = text.getBytes(StandardCharsets.UTF_8);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {

            ContentValues values = new ContentValues();

            values.put(MediaStore.Downloads.DISPLAY_NAME, name);
            values.put(MediaStore.Downloads.MIME_TYPE, name != null && name.endsWith(".txt") ? "text/plain" : "application/json");

            try {

                Uri where = appContext.getContentResolver()
                    .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);

                if (where == null) {

                    savedResult(false, "Could not save the file");
                    return;
                }

                try (OutputStream out = appContext.getContentResolver().openOutputStream(where)) {

                    if (out == null) {

                        savedResult(false, "Could not save the file");
                        return;
                    }

                    out.write(data);
                }

                savedResult(true, "Downloads, " + name);
            } catch (IOException | SecurityException | IllegalArgumentException e) {
                savedResult(false, "Could not save the file");
            }

            return;
        }

        // Before Android 10 the folder is written straight
        try {

            File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);

            if (dir != null && !dir.exists() && !dir.mkdirs()) {

                savedResult(false, "Could not save the file");
                return;
            }

            File file = new File(dir, name);

            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(data);
            }

            savedResult(true, "Downloads, " + name);
        } catch (IOException | SecurityException e) {
            savedResult(false, "Could not save the file");
        }
    }

    // Tell the player how the save went, so it can show it in its own line
    static void savedResult(boolean ok, String where) {

        MAIN.post(() -> {

            if (web == null) {
                return;
            }

            web.evaluateJavascript("window.__murekaSaveResult && window.__murekaSaveResult("
                + (ok ? "true" : "false") + ", " + JSONObject.quote(where == null ? "" : where) + ")", null);
        });
    }

    // Listening together: what the relay said, to the player. Only JSON
    // made here goes into the page, never text as the relay sent it
    static void syncToPage(JSONObject o) {

        String json = o.toString();

        MAIN.post(() -> {

            if (web == null || !onMureka) {
                return;
            }

            web.evaluateJavascript("window.__murekaSync && window.__murekaSync(" + json + ")", null);
        });
    }

    // The bars follow the setting as soon as it moves, while the app is on
    // screen. With no activity there is nothing to hide
    private static void tellFullscreen() {

        Host host = hostRef.get();

        if (host != null) {
            host.applyFullscreen();
        }
    }

    private static void tellScreen() {

        Host host = hostRef.get();

        if (host != null) {
            host.applyScreen();
        }
    }

    // The permission is given once and stays until another VPN app takes
    // over. When it is missing and the app is not on screen, the setting
    // says so and switching it on again asks
    private static void askVpnIfNeeded() {

        if (appContext == null) {
            return;
        }

        Intent ask = VpnService.prepare(appContext);

        if (ask == null) {
            return;
        }

        Host host = hostRef.get();

        if (host != null) {
            host.askVpnPermission(ask);
        } else {
            CarVpn.setStatus("needs permission, open the app and switch it on again");
        }
    }

    // A Mureka page over https only, a plain http one could have been
    // written by anyone on the network between
    private static boolean isMureka(String url) {

        if (url == null) {
            return false;
        }

        return Mureka.isUrl(url);
    }

    private static String readAsset(Context c, String name) {

        try (InputStream in = c.getAssets().open(name)) {
            return new String(Io.readAll(in, Integer.MAX_VALUE), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    // Whether the network Android uses now reaches the internet
    private static boolean hasInternet(Context c) {

        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);

        if (cm == null) {
            return true;
        }

        NetworkCapabilities caps = cm.getNetworkCapabilities(cm.getActiveNetwork());

        return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    }

    // The internet coming and going, told to the player. Watched once, for
    // as long as the app runs
    private static void watchNetwork(Context c) {

        if (watchingNetwork) {
            return;
        }

        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);

        if (cm == null) {
            return;
        }

        try {

            cm.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {

                @Override
                public void onAvailable(Network network) {

                    Network before = lastNetwork;

                    lastNetwork = network;

                    if (before != null && !before.equals(network)) {

                        Hub.note("Network", "the phone switched to another network");
                        Hub.command("netCheck", "the phone switched to another network");
                    }
                }

                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {

                    setOnline(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED));
                }

                @Override
                public void onLost(Network network) {
                    setOnline(false);
                }
            }, MAIN);

            watchingNetwork = true;
        } catch (RuntimeException e) {
            Hub.note("Network", "the internet cannot be watched, " + e.getClass().getSimpleName());
        }
    }

    // Whether the phone has an internet connection, as Android last said.
    // Any thread
    static boolean hasNetwork() {
        return online;
    }

    // Main thread only. Only a change is told
    private static void setOnline(boolean now) {

        if (now == online) {
            return;
        }

        online = now;
        Hub.note("Network", now ? "the internet is back" : "the internet is gone");

        if (now) {
            PlayerService.networkBack();
        }

        if (web != null) {
            web.evaluateJavascript("window.__murekaHostCommand && window.__murekaHostCommand(\"network\", " + now + ")", null);
        }
    }

    // Mureka's site loaded again, from the offline page once the internet
    // is back. Should it still fail, the offline page comes back
    private static void loadOnline() {

        if (web == null) {
            return;
        }

        offlinePage = false;
        web.loadUrl(HOME);
    }

    // The player's way out to the app
    // Whether the page shown is Mureka's own. The bridge below is offered to
    // every page and frame the WebView loads, so it answers nothing on any
    // other page, a site a link led to or a sign in page
    private static volatile boolean onMureka = false;

    // The largest file a page may have saved to Downloads, in characters
    private static final int SAVE_MAX_CHARS = 32 * 1024 * 1024;

    private static final class Bridge {

        @JavascriptInterface
        public void publish(String json) {

            if (!onMureka) {
                return;
            }

            Hub.publish(json);
        }

        // The app's own web view settings: which networks may open it, the
        // fixed public address and the local name
        @JavascriptInterface
        public String getPref(String key, String fallback) {

            if (!onMureka) {
                return fallback;
            }

            if (appContext == null) {
                return fallback;
            }

            if (WebViewSettings.VPN_ADDRESS.equals(key)) {
                return WebViewSettings.vpnAddress(appContext);
            }

            if (WebViewSettings.MDNS_NAME.equals(key)) {

                String name = WebViewSettings.mdnsName(appContext);

                return name.substring(0, name.length() - ".local".length());
            }

            return WebViewSettings.prefs(appContext).getString(key, fallback);
        }

        // Stores the value when it is valid, and brings the name and the VPN
        // in line. Switching the public address on asks for the VPN permission
        // the first time, which needs the app on screen
        @JavascriptInterface
        public boolean setPref(String key, String value) {

            if (!onMureka) {
                return false;
            }

            if (appContext == null || !WebViewSettings.store(appContext, key, value)) {
                return false;
            }

            if (WebViewSettings.VPN.equals(key) && "1".equals(value)) {
                MAIN.post(PlayerWeb::askVpnIfNeeded);
            }

            // A WireGuard tunnel named, the permission to switch it is asked
            // for at once, while the app is on screen
            if (WebViewSettings.WG_TUNNEL.equals(key) && !WebViewSettings.wgTunnel(appContext).isEmpty()
                && WireGuard.installed(appContext) && !WireGuard.allowed(appContext)) {

                Host host = hostRef.get();

                if (host != null) {
                    MAIN.post(host::askWireGuardPermission);
                }
            }

            if (WebViewSettings.FULLSCREEN.equals(key)) {
                MAIN.post(PlayerWeb::tellFullscreen);
            }

            if (WebViewSettings.TABLET_VIEW.equals(key)) {
                MAIN.post(PlayerWeb::tellScreen);
            }

            if (WebViewSettings.WEB_DEBUGGING.equals(key)) {
                MAIN.post(() -> WebViewSettings.applyDebugging(appContext));
            }

            // The power saving's master switches, the devices that count and
            // the background work's settings: a countdown or the quiet follows
            ChargeWatch.settingsChanged(key);

            // WireGuard for each Bluetooth device, one connected now follows
            if (WebViewSettings.WG_BT.equals(key) || WebViewSettings.WG_TUNNEL.equals(key)) {
                BtTunnel.settingsChanged(appContext);
            }

            // Turning the hotspot off, or how: a wait for browsers follows it
            if (WebViewSettings.UNPLUG_HOTSPOT.equals(key) || WebViewSettings.BT_HOTSPOT.equals(key)
                || WebViewSettings.HOTSPOT_OFF_MODE.equals(key)) {
                ChargeWatch.hotspotSettingChanged();
            }

            PlayerService.settingsChanged();

            return true;
        }

        // Whether the device is a tablet, "1" when it is, where the app can
        // show the web view as its screen
        @JavascriptInterface
        public String isTablet() {

            if (!onMureka) {
                return "";
            }

            return AppScreen.tablet ? "1" : "0";
        }

        // From the Mureka page back to the web view, on a tablet showing it
        @JavascriptInterface
        public void showWebView() {

            if (!onMureka) {
                return;
            }

            MAIN.post(() -> {

                Host host = hostRef.get();

                if (host != null) {
                    host.showWebView();
                }
            });
        }

        // Whether Android lets the app run freely in the background, "1" when
        // it is left out of battery optimisation
        @JavascriptInterface
        public String batteryFree() {

            if (!onMureka) {
                return "";
            }

            if (appContext == null) {
                return "0";
            }

            PowerManager pm = appContext.getSystemService(PowerManager.class);

            return pm != null && pm.isIgnoringBatteryOptimizations(appContext.getPackageName()) ? "1" : "0";
        }

        // Whether WireGuard is left out of battery optimisation. Android
        // lets it start its tunnel from the background only then
        @JavascriptInterface
        public String wireGuardFree() {

            if (!onMureka || appContext == null) {
                return "";
            }

            if (!WireGuard.installed(appContext)) {
                return "";
            }

            return WireGuard.unrestricted(appContext) ? "1" : "0";
        }

        // WireGuard's tunnel for the web view's badge: on or off, empty
        // when no tunnel is named or WireGuard is not installed
        @JavascriptInterface
        public String wireGuardState() {

            if (!onMureka || appContext == null) {
                return "";
            }

            if (WebViewSettings.wgTunnel(appContext).isEmpty() || !WireGuard.installed(appContext)) {
                return "";
            }

            return WireGuard.tunnelUp(appContext) ? "on" : "off";
        }

        // The pings through WireGuard in figures, for the settings
        @JavascriptInterface
        public String wireGuardPing() {

            if (!onMureka) {
                return "";
            }

            return WireGuard.pingStats();
        }

        // The ping figures started over
        @JavascriptInterface
        public void wireGuardPingReset() {

            if (onMureka) {
                WireGuard.resetPingStats();
            }
        }

        // WireGuard's own app settings, where its battery use is set.
        // Android asks only for the app itself, never for another one
        @JavascriptInterface
        public void openWireGuardSettings() {

            if (!onMureka || appContext == null) {
                return;
            }

            try {
                appContext.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + WireGuard.PACKAGE)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (ActivityNotFoundException e) {

                // No page for it, the list of battery settings instead
                try {
                    appContext.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (ActivityNotFoundException e2) {
                    // Nothing to open
                }
            }
        }

        // Ask Android to leave the app out of battery optimisation, a
        // question Android shows itself
        @JavascriptInterface
        public void askBatteryFree() {

            if (!onMureka) {
                return;
            }

            if (appContext == null) {
                return;
            }

            Intent ask = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:" + appContext.getPackageName()))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

            try {
                appContext.startActivity(ask);
            } catch (ActivityNotFoundException e) {

                // No such question on this phone, the list of apps instead
                try {
                    appContext.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (ActivityNotFoundException e2) {
                    // Nothing to open
                }
            }
        }

        // What the web view is reachable at right now, for the settings panel
        // A song downloaded, in Downloads/Mureka where the Files app finds
        // it, with no question asked, the way the extension saves them.
        // The page hands it over in pieces, a song is megabytes: begun,
        // written piece by piece, and ended. The id, or -1 refused
        @JavascriptInterface
        public int saveSongStart(String name) {
            return onMureka ? SongSave.start(appContext, name) : -1;
        }

        @JavascriptInterface
        public boolean saveSongChunk(int id, String base64) {
            return onMureka && SongSave.chunk(id, base64);
        }

        // Done well kept, else what was written is taken away again
        @JavascriptInterface
        public String saveSongEnd(int id, boolean ok) {
            return onMureka ? SongSave.end(appContext, id, ok) : "";
        }

        // A file the player built, saved where the user says or, with the
        // app off screen, in Downloads
        @JavascriptInterface
        public void saveFile(String name, String text) {

            if (!onMureka) {
                return;
            }

            // An export is a few megabytes at the most, a page asking to
            // save much more is not saving an export
            if (text != null && text.length() > SAVE_MAX_CHARS) {

                Hub.note("Files", "a file of " + (text.length() / 1048576) + " MB was not saved, too large for an export");
                return;
            }

            String clean = name == null ? "" : name.replaceAll("[^A-Za-z0-9._-]", "_");

            if (clean.isEmpty()) {
                clean = "mureka-player.json";
            }

            PlayerWeb.saveFile(clean, text == null ? "" : text);
        }

        // Whether the app was just started again by an update of itself,
        // true once, so the player can put the music back where it was
        @JavascriptInterface
        public boolean takeUpdateRestart() {

            if (!onMureka) {
                return false;
            }

            return appContext != null && BootReceiver.takeUpdateRestart(appContext);
        }

        // The charger countdown skipped from the player's notice
        @JavascriptInterface
        public void skipUnplug() {

            if (!onMureka) {
                return;
            }

            ChargeWatch.skip();
        }

        // The hotspot helper: running, old or stopped, the hotspot's state
        // as it reads it, what the last hotspot command said, the charger
        // countdown, the pairing with wireless debugging and the helper's
        // last start, and the command that starts it from a computer
        // How warm the phone is: Android's own heat level, 0 for none up to
        // 6 for shutdown, and the battery's temperature in tenths of a
        // degree, from the battery status Android keeps. Either is -1000
        // when not known
        @JavascriptInterface
        public String heatStatus() {

            if (!onMureka || appContext == null) {
                return "";
            }

            int level = -1000;
            int temp = -1000;

            // The battery's charge in percent, how it is plugged in, 0 for
            // not at all, and whether it is charging or full
            int charge = -1;
            int plugged = -1;
            int state = -1;

            try {

                PowerManager pm = (PowerManager) appContext.getSystemService(Context.POWER_SERVICE);

                if (pm != null) {
                    level = pm.getCurrentThermalStatus();
                }
            } catch (RuntimeException e) {
                level = -1000;
            }

            try {

                Intent battery = appContext.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));

                if (battery != null) {

                    temp = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1000);

                    int now = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                    int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1);

                    if (now >= 0 && scale > 0) {
                        charge = Math.round(now * 100f / scale);
                    }

                    plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1);
                    state = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                }
            } catch (RuntimeException e) {
                temp = -1000;
            }

            JSONObject o = new JSONObject();

            try {

                o.put("level", level);
                o.put("temp", temp);
                o.put("charge", charge);

                // ac, usb, wireless, dock, none, or empty when not known
                o.put("plug", plugged < 0 ? "" : plugged == 0 ? "none"
                    : (plugged & BatteryManager.BATTERY_PLUGGED_AC) != 0 ? "ac"
                    : (plugged & BatteryManager.BATTERY_PLUGGED_USB) != 0 ? "usb"
                    : (plugged & BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0 ? "wireless" : "dock");
                o.put("charging", state == BatteryManager.BATTERY_STATUS_CHARGING);
                o.put("full", state == BatteryManager.BATTERY_STATUS_FULL);
            } catch (JSONException e) {
                return "{}";
            }

            return o.toString();
        }

        @JavascriptInterface
        public String hotspotStatus() {

            if (!onMureka) {
                return "";
            }

            JSONObject o = new JSONObject();

            if (appContext == null) {
                return "{}";
            }

            try {

                String helper = Hotspot.helper(appContext);

                o.put("helper", helper);
                o.put("state", "stopped".equals(helper) ? "" : Hotspot.state());
                o.put("live", Hotspot.liveState(appContext));
                o.put("last", Hotspot.lastResult());
                o.put("countdown", ChargeWatch.left());
                o.put("reason", ChargeWatch.reason());
                o.put("quiet", ChargeWatch.quiet());
                o.put("quietNow", PlayerService.quietNow());
                o.put("start", Hotspot.startCommand(appContext));
                o.put("paired", HelperStart.paired(appContext));
                o.put("pairing", HelperStart.pairText());
                o.put("starting", HelperStart.starting());
                o.put("startText", HelperStart.startText());
                o.put("auto", HelperStart.canSwitchAdb(appContext));
            } catch (JSONException e) {
                return "{}";
            }

            return o.toString();
        }

        // The paired Bluetooth devices, whether each is connected, and
        // whether the app may see them at all
        @JavascriptInterface
        public String btDevices() {

            if (!onMureka) {
                return "";
            }

            if (appContext == null) {
                return "{}";
            }

            return BtWatch.devices(appContext);
        }

        // The AirPlay speakers and what is going on with them, as JSON. "1"
        // looks for more of them on the network
        @JavascriptInterface
        public String airPlayView(String look) {
            return onMureka && appContext != null ? AirPlay.view(appContext, "1".equals(look)) : "{}";
        }

        // A speaker chosen, let go, added, set or forgotten, as JSON
        @JavascriptInterface
        public String airPlayAct(String json) {

            if (!onMureka || appContext == null) {
                return "{}";
            }

            try {
                return AirPlay.act(appContext, new JSONObject(json));
            } catch (JSONException | NullPointerException e) {
                return "{}";
            }
        }

        // The song the player plays now and from where, sent to the speaker
        @JavascriptInterface
        public void airPlayPlay(String json) {

            if (onMureka && json != null) {
                AirPlay.play(json);
            }
        }

        // The playing song faded out on the speaker over some seconds.
        // Where it ends, as JSON
        @JavascriptInterface
        public String airPlayFade(double seconds) {
            return onMureka ? AirPlay.fade(seconds) : "{}";
        }

        // The sound profile for the AirPlay speaker, {} for none
        @JavascriptInterface
        public void airPlaySound(String json) {

            if (onMureka && json != null) {
                AirPlay.sound(json);
            }
        }

        // A piece of a song the trimmer plays, sent to the speaker
        @JavascriptInterface
        public void airPlayPiece(String json) {

            if (onMureka && json != null) {
                AirPlay.piece(json);
            }
        }

        // A song about to be played, fetched ahead
        @JavascriptInterface
        public void airPlayReady(String url) {

            if (onMureka) {
                AirPlay.ready(url);
            }
        }

        // The speaker quiet at once. The place heard last in seconds, or -1
        @JavascriptInterface
        public double airPlayPause() {
            return onMureka ? AirPlay.pause() : -1;
        }

        // Where in which song the speaker is, as JSON
        @JavascriptInterface
        public String airPlayNow() {
            return onMureka ? AirPlay.now() : "{}";
        }

        // The media volume lowered by about the dB given, as night mode goes
        // off. JSON with the step before, the step after and the highest
        @JavascriptInterface
        public String lowerVolume(String db) {

            if (!onMureka) {
                return "";
            }

            try {
                return SysVolume.lowerBy(Float.parseFloat(db));
            } catch (NumberFormatException | NullPointerException e) {
                return "{}";
            }
        }

        // How long the music takes from the mixer to the ear in ms, as
        // Android tells it for the way out in use, Bluetooth included
        @JavascriptInterface
        public int outputLatencyMs() {
            return onMureka ? OutLatency.ms(appContext) : 0;
        }

        // How far the player turns its own sound down under more volume
        // steps, 1 while they are off
        @JavascriptInterface
        public String fineVolumeGain() {
            return onMureka ? String.valueOf(SysVolume.fineGain()) : "1";
        }

        // The size of the phone's steps in dB for more volume steps, set by
        // hand for each speaker in the sound profiles, as JSON
        @JavascriptInterface
        public void volumeStepSizes(String json) {

            if (onMureka) {
                MAIN.post(() -> SysVolume.setStepSizes(json));
            }
        }

        // Whether the app lowers a speaker's volume to the highest set for
        // it as it connects, the highest sent with the step sizes
        @JavascriptInterface
        public boolean connectMaxOffered() {
            return onMureka;
        }

        // More steps as they are, for the stats, as JSON
        @JavascriptInterface
        public String fineVolumeInfo() {
            return onMureka ? SysVolume.fineInfo() : "{}";
        }

        // More steps, or the volume buttons moving them, on or off from the
        // player's settings ("1" for on)
        @JavascriptInterface
        public void fineVolume(String on) {

            if (onMureka) {
                MAIN.post(() -> SysVolume.setFine("1".equals(on), -1));
            }
        }

        // The training of the gaps between the phone's steps, on with its
        // step, gap and quieter amount, or off, as JSON
        @JavascriptInterface
        public void volumeTrain(String json) {

            if (onMureka) {
                MAIN.post(() -> SysVolume.train(json));
            }
        }

        // More steps at a level in percent, from the volume to try in the
        // sound profiles
        @JavascriptInterface
        public void fineVolumeAt(String pct) {

            if (!onMureka) {
                return;
            }

            float p;

            try {
                p = Float.parseFloat(pct);
            } catch (NumberFormatException e) {
                return;
            }

            if (!Float.isNaN(p)) {
                MAIN.post(() -> SysVolume.setFine(true, Math.max(0, Math.min(100, p))));
            }
        }

        @JavascriptInterface
        public void volumeButtons(String on) {

            if (onMureka) {
                MAIN.post(() -> SysVolume.setButtons("1".equals(on)));
            }
        }

        // The gap between two of the phone's steps by its own curve, for a
        // Bluetooth speaker ("1") or this phone, -1 when it tells none
        @JavascriptInterface
        public String volumeCurveStep(String bluetooth) {
            return onMureka ? String.valueOf(SysVolume.curveStepDb("1".equals(bluetooth))) : "-1";
        }

        // The WireGuard tunnel named in the settings on or off by hand, to
        // try the hand over. "1" for on
        @JavascriptInterface
        public boolean wireGuard(String on) {

            if (!onMureka || appContext == null) {
                return false;
            }

            MAIN.post(() -> WireGuard.test(appContext, "1".equals(on)));

            return true;
        }

        // Android's question whether the app may see Bluetooth devices,
        // asked by the app on screen. False when it is not on screen
        @JavascriptInterface
        public boolean askBluetooth() {

            if (!onMureka) {
                return false;
            }

            Host host = hostRef.get();

            if (host == null) {
                return false;
            }

            MAIN.post(host::askBluetoothPermission);

            return true;
        }

        // Pairing with wireless debugging begins, Developer options open
        // and a notification asks for the code
        @JavascriptInterface
        public void hotspotPair() {

            if (!onMureka) {
                return;
            }

            if (appContext != null) {
                HelperStart.pair(appContext);
            }
        }

        // The hotspot helper started now through wireless debugging
        @JavascriptInterface
        public void hotspotStartHelper() {

            if (!onMureka) {
                return;
            }

            if (appContext != null) {
                HelperStart.start(appContext);
            }
        }

        // The pairing forgotten, to pair again
        @JavascriptInterface
        public void hotspotUnpair() {

            if (!onMureka) {
                return;
            }

            if (appContext != null) {
                HelperStart.unpair(appContext);
            }
        }

        // The web view's password: whether one is set, setting a new one,
        // taking it away and signing every browser out. The password itself
        // is never handed back
        @JavascriptInterface
        public boolean webLoginOn() {
            return onMureka && appContext != null && WebLogin.on(appContext);
        }

        @JavascriptInterface
        public boolean setWebPassword(String password) {
            return onMureka && appContext != null && WebLogin.setPassword(appContext, password);
        }

        @JavascriptInterface
        public void clearWebLogin() {

            if (onMureka && appContext != null) {
                WebLogin.clear(appContext);
            }
        }

        // The key for scripts, made when first asked for, a new one when
        // renew
        @JavascriptInterface
        public String webScriptKey(boolean renew) {
            return onMureka && appContext != null ? WebLogin.scriptKey(appContext, renew) : "";
        }

        @JavascriptInterface
        public void signOutWebBrowsers() {

            if (onMureka && appContext != null) {
                WebLogin.signOutAll(appContext);
            }
        }

        // The hotspot switched by hand, to try the settings
        @JavascriptInterface
        public void hotspotSwitch(boolean on) {

            if (!onMureka) {
                return;
            }

            if (appContext == null) {
                return;
            }

            if (on) {
                Hotspot.start(appContext);
            } else {
                Hotspot.stop(appContext);
            }
        }

        // The Wi-Fi the phone has joined, for the Wi-Fi badge, a line of
        // JSON, see WifiNow
        @JavascriptInterface
        public String wifiState() {

            if (!onMureka || appContext == null) {
                return "";
            }

            return WifiNow.state(appContext);
        }

        // The Wi-Fi joined and the networks saved in Android, as the hotspot
        // helper reads them, for the Wi-Fi panel. With "1" a new scan is
        // asked for. Empty without a running helper
        @JavascriptInterface
        public String wifiNetworks(String scan) {

            if (!onMureka || appContext == null) {
                return "";
            }

            String json = Hotspot.wifiList(appContext, "1".equals(scan));

            WifiNow.noteList(json);

            return json == null ? "" : json;
        }

        // Joins the saved network with this id, through the hotspot helper.
        // It may wait for Android a few seconds, so it is done aside, and the
        // debug log says how it went
        @JavascriptInterface
        public void wifiConnect(String id) {

            if (!onMureka || appContext == null) {
                return;
            }

            final int netId;

            try {
                netId = Integer.parseInt(id);
            } catch (NumberFormatException e) {
                return;
            }

            final Context c = appContext;

            new Thread(() -> {

                String answer = Hotspot.wifiConnect(c, netId);

                Hub.note("Wi-Fi", "joining the saved network " + netId + ": " + answer);
            }, "wifi-connect").start();
        }

        // Whether the phone reaches the internet now
        @JavascriptInterface
        public boolean online() {

            if (!onMureka) {
                return false;
            }

            return online;
        }

        // The internet is back: Mureka's site in place of the offline page
        @JavascriptInterface
        public void reloadOnline() {

            if (!onMureka) {
                return;
            }

            MAIN.post(PlayerWeb::loadOnline);
        }

        // Listening together through the relay: sharing what plays here,
        // listening along with a room, and the rooms open. The answers come
        // back through window.__murekaSync
        @JavascriptInterface
        public void syncLead(String url, String room, String key, String state) {

            if (onMureka) {
                Sync.lead(url, room, key, state);
            }
        }

        @JavascriptInterface
        public void syncLeadStop(String url, String room, String key) {

            if (onMureka) {
                Sync.leadStop(url, room, key);
            }
        }

        @JavascriptInterface
        public void syncFollow(String url, String room) {

            if (onMureka) {
                Sync.follow(url, room);
            }
        }

        @JavascriptInterface
        public void syncFollowStop() {

            if (onMureka) {
                Sync.followStop();
            }
        }

        @JavascriptInterface
        public void syncRooms(String url) {

            if (onMureka) {
                Sync.rooms(url);
            }
        }

        @JavascriptInterface
        public void syncCommands(String url, String room, String key) {

            if (onMureka) {
                Sync.commands(url, room, key);
            }
        }

        @JavascriptInterface
        public void syncCommand(String url, String room, String json) {

            if (onMureka) {
                Sync.command(url, room, json);
            }
        }

        @JavascriptInterface
        public void syncChat(String url, String room, String json) {

            if (onMureka) {
                Sync.chat(url, room, json);
            }
        }

        @JavascriptInterface
        public void syncChatEdit(String url, String room, String json) {

            if (onMureka) {
                Sync.chatEdit(url, room, json);
            }
        }

        // Mentioned in the room's chat while it is not open: a notification
        // with who and what, a tap opens the app
        @JavascriptInterface
        public void chatMention(String who, String text) {

            if (onMureka) {
                PlayerService.chatMention(who, text);
            }
        }

        @JavascriptInterface
        public void syncChatLoad(String url, String room) {

            if (onMureka) {
                Sync.chatLoad(url, room);
            }
        }

        @JavascriptInterface
        public void syncTiming(String url) {

            if (onMureka) {
                Sync.timing(url);
            }
        }

        // The answer to one of the app's slower questions, a piece of a song
        // for the web view among them
        @JavascriptInterface
        public void reply(String id, String value) {

            if (!onMureka) {
                return;
            }

            Hub.reply(id, value);
        }

        // The covers kept for the web view: how many, how much room, and how
        // far a clearing has come
        @JavascriptInterface
        public String coverCacheInfo() {

            if (!onMureka) {
                return "";
            }

            CoverCache.init(appContext);
            return CoverCache.info();
        }

        // Every kept cover removed, in the background
        // Text onto the phone's clipboard. The WebView's own clipboard
        // calls are refused without a tap it counts, and many copies here
        // come after a request to Mureka
        @JavascriptInterface
        public boolean copyText(String text) {

            if (!onMureka || text == null || appContext == null || text.length() > 2000000) {
                return false;
            }

            final boolean[] done = { false };
            final Object lock = new Object();

            new Handler(Looper.getMainLooper()).post(() -> {

                boolean ok = false;

                try {

                    ClipboardManager cm = (ClipboardManager) appContext.getSystemService(Context.CLIPBOARD_SERVICE);

                    if (cm != null) {

                        cm.setPrimaryClip(ClipData.newPlainText("Mureka Player", text));
                        ok = true;
                    }
                } catch (RuntimeException e) {
                    ok = false;
                }

                synchronized (lock) {

                    done[0] = ok;
                    lock.notifyAll();
                }
            });

            synchronized (lock) {

                try {
                    lock.wait(2000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            return done[0];
        }

        @JavascriptInterface
        public void clearCoverCache() {

            if (!onMureka) {
                return;
            }

            CoverCache.init(appContext);
            CoverCache.clear();
        }

        // The debug buttons that send the car the loading cover, "loading",
        // or the song's own cover, "real"
        @JavascriptInterface
        public void testArt(String which) {

            if (!onMureka) {
                return;
            }

            PlayerService.testArt(which == null ? "" : which);
        }

        // Updates for the About page: where they stand as JSON, phase
        // (idle, checking, uptodate, available, downloading, verifying,
        // ready, installing, error), message, channel, auto, installed, the
        // release found with its versionName, notes and size, and the
        // download's bytes, total and percent. Also pushed to the page as
        // the command updateState when it changes
        @JavascriptInterface
        public String updateState() {
            return onMureka && appContext != null ? AppUpdater.state(appContext) : "{}";
        }

        // stable, rc or devel
        @JavascriptInterface
        public String updateChannel() {
            return appContext != null ? AppUpdater.channel(appContext) : AppUpdater.STABLE;
        }

        @JavascriptInterface
        public void updateSetChannel(String channel) {

            if (onMureka && appContext != null) {
                AppUpdater.setChannel(appContext, channel);
            }
        }

        // Check for updates automatically, at most every six hours
        @JavascriptInterface
        public boolean updateAuto() {
            return appContext == null || AppUpdater.autoCheck(appContext);
        }

        @JavascriptInterface
        public void updateSetAuto(boolean on) {

            if (onMureka && appContext != null) {
                AppUpdater.setAuto(appContext, on);
            }
        }

        // Check now
        @JavascriptInterface
        public void updateCheck() {

            if (onMureka && appContext != null) {
                AppUpdater.check(appContext, true);
            }
        }

        // Download & install
        @JavascriptInterface
        public void updateInstall() {

            if (onMureka && appContext != null) {
                AppUpdater.installOrDownload(appContext);
            }
        }

        // The head unit's cover connection for the settings, JSON: now,
        // checked, history newest first
        @JavascriptInterface
        public String coverConnection() {

            if (!onMureka) {
                return "{}";
            }

            return PlayerService.coverConnection();
        }

        // The settings' Check now for the cover connection
        @JavascriptInterface
        public void checkCoverConnection() {

            if (onMureka) {
                PlayerService.checkCoverConnection();
            }
        }

        // The debug button that disconnects the Bluetooth output and
        // connects it again. Empty when it started, else why it did not
        @JavascriptInterface
        public String reconnectBluetooth() {

            if (!onMureka) {
                return "Not on Mureka";
            }

            return PlayerService.reconnectBluetooth();
        }

        // Wireless debugging's address and port for the About page, off or
        // empty while still looked for
        @JavascriptInterface
        public String wirelessDebugging() {

            if (!onMureka || appContext == null) {
                return "";
            }

            return HelperStart.wirelessDebugging(appContext);
        }

        @JavascriptInterface
        public String carStatus() {

            if (!onMureka) {
                return "";
            }

            JSONObject o = new JSONObject();

            if (appContext == null) {
                return "{}";
            }

            try {

                String publicAddr = CarVpn.publicAddress();
                String name = WebViewSettings.mdnsName(appContext);
                List<String> addresses = WebViewServer.addresses(PlayerService.PORT);

                o.put("vpnEnabled", WebViewSettings.vpnEnabled(appContext));
                o.put("vpnExternal", WebViewSettings.vpnExternal(appContext));
                o.put("vpnOnce", CarVpn.externalListedOnce());
                o.put("vpn", CarVpn.status());
                o.put("wg", WireGuard.status(appContext));
                o.put("wgLast", WireGuard.last());
                o.put("wgUp", WireGuard.tunnelUp(appContext));
                o.put("wgBt", BtTunnel.asked());
                o.put("carUrl", publicAddr != null ? "http://" + publicAddr + ":" + PlayerService.PORT : "");
                o.put("name", name);
                o.put("localUrl", "http://" + name + ":" + PlayerService.PORT);
                o.put("mdns", PlayerService.mdnsStatus());
                o.put("addresses", new JSONArray(addresses));
                o.put("nets", PlayerService.webAddresses());
                o.put("port", PlayerService.PORT);
            } catch (JSONException e) {
                // Whatever was put so far
            }

            return o.toString();
        }
    }

    // The page's process was ended by Android. The old WebView is useless
    // then, so a new one loads the player again, and the screen shows it
    // when the app is open
    private static void rebuild() {

        WebView old = web;

        web = null;

        if (old != null) {

            if (old.getParent() instanceof ViewGroup) {
                ((ViewGroup) old.getParent()).removeView(old);
            }

            old.destroy();
        }

        if (appContext == null) {
            return;
        }

        WebView fresh = get(appContext);
        Host host = hostRef.get();

        if (host instanceof Activity && context != null) {
            context.setBaseContext((Activity) host);
        }

        if (host != null) {
            host.replaceWeb(fresh);
        }
    }

    private static final class MainClient extends WebViewClient {

        // Every page the main view starts loading, so the bridge knows
        // whether it is Mureka's
        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {

            if (view == web) {
                onMureka = isMureka(url);
            }

            super.onPageStarted(view, url, favicon);
        }

        // Without this the whole app would be ended with the page
        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {

            if (view == web) {
                MAIN.post(PlayerWeb::rebuild);
            }

            return true;
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {

            boolean outside = openOutside(request);

            // A page that is not Mureka's about to load in the main view:
            // the bridge stops answering now, before its first script can
            // run, not only once the page has started
            if (!outside && view == web && request.isForMainFrame() && !isMureka(request.getUrl().toString())) {
                onMureka = false;
            }

            return outside;
        }

        // The offline page, handed out for Mureka's address while it cannot
        // be reached. Called off the main thread
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {

            // A frame inside Mureka's page from a site not trusted gets an
            // empty page, every frame would get the app's bridge
            if (!request.isForMainFrame() && isFrame(request) && !frameAllowed(request.getUrl())) {

                noteBlockedFrame(request.getUrl().getHost());

                return new WebResourceResponse("text/html", "utf-8", 403, "Forbidden", new HashMap<>(),
                    new ByteArrayInputStream(new byte[0]));
            }

            if (!offlinePage || !request.isForMainFrame() || !isMureka(request.getUrl().toString())) {
                return null;
            }

            Map<String, String> headers = new HashMap<>();

            headers.put("Cache-Control", "no-store");

            return new WebResourceResponse("text/html", "utf-8", 200, "OK", headers,
                new ByteArrayInputStream(OFFLINE_PAGE.getBytes(StandardCharsets.UTF_8)));
        }

        // Mureka's site did not load, no internet after all or Mureka down:
        // the offline page takes its place
        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {

            if (view != web || offlinePage || !request.isForMainFrame() || !isMureka(request.getUrl().toString())) {
                return;
            }

            offlinePage = true;
            Hub.note("Network", "Mureka could not be reached, the player opens offline");
            view.stopLoading();
            view.loadUrl(HOME);
        }

        // Tag the page as the app, and as offline on the offline page, and
        // run the player. Only on a page that really is Mureka's, not the
        // error page a failed load leaves. The player guards itself against
        // a second run on the same page
        @Override
        public void onPageFinished(WebView view, String url) {

            if (!isMureka(url) || playerJs == null) {
                return;
            }

            final String tags = "document.documentElement.setAttribute('data-mureka-host','apk');"
                + (offlinePage ? "document.documentElement.setAttribute('data-mureka-offline','1');"
                    : "document.documentElement.removeAttribute('data-mureka-offline');");

            view.evaluateJavascript("location.protocol === 'https:' ? location.hostname : ''", host -> {

                String h = host == null ? "" : host.replace("\"", "");

                if (!Mureka.isHost(h)) {
                    return;
                }

                view.evaluateJavascript(tags, null);
                view.evaluateJavascript(playerJs, null);
            });
        }
    }

    // Hosts whose frames Mureka's page may show, besides Mureka's own: the
    // sign in, robot check and payment pages it embeds, by exact name. A
    // frame gets the native bridge like the page, so not whole domains,
    // which hold pages anyone can make, sites.google.com say. A frame kept
    // out is said once in the debug log
    private static final Set<String> FRAME_HOSTS = new HashSet<>(java.util.Arrays.asList(
        "accounts.google.com", "www.google.com", "www.gstatic.com", "recaptcha.net", "www.recaptcha.net",
        "appleid.apple.com", "js.stripe.com", "hooks.stripe.com", "m.stripe.network", "checkout.stripe.com",
        "www.paypal.com", "discord.com"));

    // Whether a request loads a frame's page rather than a picture, a script
    // or data. Android tells by Sec-Fetch-Dest, else the page asks for HTML
    private static boolean isFrame(WebResourceRequest request) {

        String dest = null;
        String accept = null;

        for (Map.Entry<String, String> h : request.getRequestHeaders().entrySet()) {

            if ("sec-fetch-dest".equalsIgnoreCase(h.getKey())) {
                dest = h.getValue();
            } else if ("accept".equalsIgnoreCase(h.getKey())) {
                accept = h.getValue();
            }
        }

        if (dest != null) {
            return "iframe".equalsIgnoreCase(dest) || "frame".equalsIgnoreCase(dest);
        }

        return accept != null && accept.startsWith("text/html");
    }

    private static boolean frameAllowed(Uri uri) {

        String host = uri.getHost();
        String scheme = uri.getScheme();

        if (host == null || !"https".equalsIgnoreCase(scheme)) {
            return false;
        }

        String h = host.toLowerCase(Locale.ROOT);

        return Mureka.isHost(h) || FRAME_HOSTS.contains(h);
    }

    // Each blocked site once in the debug log, so a part of Mureka that
    // stops working can be traced to it
    private static final Set<String> BLOCKED_SEEN = Collections.synchronizedSet(new HashSet<>());

    private static void noteBlockedFrame(String host) {

        if (host != null && BLOCKED_SEEN.add(host)) {
            Hub.note("Network", "kept a frame from " + host + " out of Mureka's page");
        }
    }

    private static final class MainChrome extends WebChromeClient {

        // A page asking for a new window gets one from the activity, when
        // one is on screen. Without it the request is refused
        @Override
        public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {

            Host host = hostRef.get();

            return host != null && host.openPopup(resultMsg);
        }

        @Override
        public void onCloseWindow(WebView window) {

            Host host = hostRef.get();

            if (host != null) {
                host.closePopup();
            }
        }

        // Having these is what makes the page's fullscreen work at all, a
        // WebView without them reports fullscreen as unavailable
        @Override
        public void onShowCustomView(android.view.View view, CustomViewCallback callback) {

            Host host = hostRef.get();

            if (host == null) {

                callback.onCustomViewHidden();
                return;
            }

            host.showFullscreen(view, callback);
        }

        @Override
        public void onHideCustomView() {

            Host host = hostRef.get();

            if (host != null) {
                host.hideFullscreen();
            }
        }

        // The microphone, for a recording made in Create to remix. Only
        // Mureka's own page over https gets it, and nothing but sound
        @Override
        public void onPermissionRequest(PermissionRequest request) {

            boolean audio = false;

            for (String r : request.getResources()) {

                if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)) {
                    audio = true;
                }
            }

            Uri origin = request.getOrigin();
            String host = origin != null ? String.valueOf(origin.getHost()) : "";
            boolean mureka = origin != null && "https".equals(origin.getScheme())
                && (host.equals("mureka.ai") || host.endsWith(".mureka.ai"));
            Host h = hostRef.get();

            if (!audio || !mureka || h == null) {

                Hub.note("Microphone", "not given to " + origin);
                request.deny();
                return;
            }

            h.askMicrophone(request);
        }

        // Import from file in the player's settings
        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {

            Host host = hostRef.get();

            return host != null && host.showFileChooser(callback, params);
        }
    }
}
