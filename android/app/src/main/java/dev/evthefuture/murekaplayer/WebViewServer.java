/*
 * Mureka Player - load and play all Mureka songs of an account
 * Android host, the small web server the browser showing the web view connects to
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

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.os.Build;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

// Serves the web view and a tiny JSON API on the local network, the phone's
// hotspot in the web view. GET / is the page, GET /state the now playing state,
// POST /cmd with {"cmd": "...", "arg": ...} runs a command in the player
final class WebViewServer {

    // With the sound in the browser, the phone plays muted. If the web view
    // stops asking for the state for this long, it is gone, and the phone
    // takes the sound back so the music does not go silent. Eight seconds
    // was too short: a car's browser fetching the next song over a slow
    // hotspot could miss that long and lose the music for no good reason
    private static final long CAR_GONE_MS = 25000;

    // A browser that has not asked for the state for this long has gone
    private static final long CLIENT_GONE_MS = 20000;

    // Requests larger than this are refused, the API only needs a few bytes
    private static final int MAX_BODY = 16384;

    // A cover picture from a web view, sent as it is, as large as the
    // covers kept may be, and an import, the largest a library export is
    // near. Each grows several times over in memory as it is passed on, so
    // these stay well below what the app can hold
    private static final int MAX_COVER = 8 * 1024 * 1024;
    private static final int MAX_IMPORT = 12 * 1024 * 1024;

    // A song file to remix, sent on to the player as text, which makes it a
    // third larger, and the form for making songs, its lyrics written out
    private static final int MAX_SONG = 16 * 1024 * 1024;
    private static final int MAX_CREATE = 256 * 1024;

    // One large upload at a time, the room the others need in memory
    private static final java.util.concurrent.Semaphore BIG_ONE = new java.util.concurrent.Semaphore(1);

    // Connections one device may hold at once. A browser holds two or
    // three, and up to six more while it fetches covers, a laptop may have
    // two of them open. Half of all there are, so one device cannot hold
    // them all
    private static final int MAX_PER_DEVICE = 16;
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger> perDevice =
        new java.util.concurrent.ConcurrentHashMap<>();

    // Browsers counted at most, a page making up names cannot grow the
    // lists every browser is sent
    private static final int MAX_CLIENTS = 32;

    // The commands a browser may give the player: those the web view page
    // sends, nothing else. What only the app itself tells the player, or a
    // command added later, cannot come in from the network by being left
    // off a list. make check fails when the page sends one not listed here
    // BEGIN WEB_COMMANDS
    private static final Set<String> WEB_COMMANDS = new HashSet<>(java.util.Arrays.asList(
        "addChoice", "airPlay", "browserVol", "bt", "cacheAll", "cameBack", "carAudio", "clearCache", "clearQueue",
        "closeInfo", "coverStep", "createWatch", "feed", "followAnswer", "forceAnswer", "goneAnswer",
        "hclick", "hcolor", "hotspotSwitch", "hset", "leaveThen", "like", "likeId", "lyricSeek",
        "newAnswer", "next", "night", "pause", "play", "playId", "playLast", "playNext", "playNextRun",
        "playNow", "playRun", "playSetAllFrom", "playSetFrom", "playWhenReady", "playlistAdd",
        "playlistClose", "playlistCover", "playlistCreate", "playlistDelete", "playlistDrag",
        "playlistOpenId", "playlistPlay", "playlistRemove", "playlistSave", "prev", "queueCut",
        "queueJump", "queueMove", "queueRemove", "rate", "rateKey", "readPlaylists", "readPlays",
        "reconnect", "refresh", "repeat", "rescan", "retryAnswer", "roomChoice", "seek", "seekBy",
        "seenStubs", "setAskAnswer", "setAskResume", "setBadges", "setById", "setControls", "setSort",
        "sets", "setsFold", "shuffle", "skipUnplug", "smart", "songAction", "soundLive", "soundPick", "soundSpeaker",
        "startHotspotHelper", "stats", "stop", "stopPlays", "stopWork", "syncBeep", "sysVolume",
        "sysVolumeButtons", "sysVolumeFine", "sysVolumeNudge", "toPlaylist", "toastUndo", "together",
        "togetherJoin", "togetherRename", "togetherRooms", "togetherSettings", "toggle", "trimFade",
        "trimHold", "trimPreview", "trimPreviewStop", "trimResume", "trimSong", "unplayLast",
        "unplayNext", "vocals", "volEdit", "volTrain", "webDebugLog", "webDebugOff", "webLostPhone",
        "wifiConnect", "wireGuardSwitch"));
    // END WEB_COMMANDS

    // Requests served at once. A browser holds two or three, the state it
    // waits for and a song or a cover, so this is plenty for several of
    // them. Anything over it is closed at once rather than queued
    private static final int MAX_REQUESTS = 32;

    // The most header lines one request may send, and how long it may take
    // to send them. A browser sends a dozen in an instant
    private static final int MAX_HEADERS = 100;
    private static final long HEAD_MS = 15000;

    // How long an upload may take as a whole, a cover over a slow hotspot
    private static final long BODY_MS = 60000;

    // How much of the large uploads, covers and imports, may be read at
    // once by all requests together, so a few of them cannot use up the
    // app's memory. Those over it are told to come back later
    private static final long MAX_BIG_TOTAL = 40L * 1024 * 1024;
    private static final AtomicLong BIG_READING = new AtomicLong();

    // How deep a JSON body may nest. Android reads JSON by calling itself
    // for every level, so a body nested thousands deep would overflow the
    // stack. A real one nests a handful of levels
    private static final int MAX_JSON_DEPTH = 64;

    // The sortings of the song list the player knows, anything else is
    // Mureka's own order
    private static final String[] LIST_VIEWS = {
        "alpha", "alphaDesc", "playsDown", "playsUp", "sets", "stars", "starsDown", "starsUp"
    };

    private final Context context;
    private final int port;
    private final ExecutorService pool = new ThreadPoolExecutor(2, MAX_REQUESTS, 30, TimeUnit.SECONDS,
        new SynchronousQueue<>(), new ThreadPoolExecutor.AbortPolicy());
    private final ScheduledExecutorService watch = Executors.newSingleThreadScheduledExecutor();

    private volatile ServerSocket socket;

    // The same web view over https on its own port, with a certificate
    // brought in from a browser, see TlsKeys. Off until there is one
    static final int TLS_PORT = 8443;
    private volatile ServerSocket tlsSocket;
    private volatile String tlsStatus = "off";

    // The DNS names of the certificate kept, the phone's own too, as only
    // the phone has the key for them; read as https opens or closes
    private static volatile java.util.Set<String> certNames = java.util.Collections.emptySet();

    // The certificate and its key, from a browser, are a few kB as PEM or
    // as a PKCS #12 file written out as text
    private static final int MAX_TLS = 65536;

    // The last time a web view asked for the state. It starts a little in
    // the future, so after the app starts, an update in particular, a
    // browser playing the music has time to find the phone again before
    // the phone takes the sound back
    private static final long START_GRACE_MS = 20000;
    private volatile long lastPoll = System.currentTimeMillis() + START_GRACE_MS;

    // The app's own screen on a tablet shows the web view too. It asks over
    // the device itself and names itself in its user agent. It is not a
    // browser that comes and goes, so it never counts as one: not for the
    // music coming back, not for the browsers here, not for power saving
    static final String APP_AGENT = "MurekaPlayerApp/";

    // The app's own screen proves itself with this cookie, a new random one
    // each time the app starts, set by the app in its own WebView. Another
    // app on the phone can send the app's name, but not this
    static final String APP_COOKIE = "mp_app";
    static final String APP_SECRET = newSecret();

    private static String newSecret() {

        byte[] raw = new byte[32];
        StringBuilder sb = new StringBuilder();

        new SecureRandom().nextBytes(raw);

        for (byte b : raw) {
            sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        }

        return sb.toString();
    }

    // Whether a Cookie header carries the app's secret
    static boolean appCookie(String header) {

        String v = WebLogin.cookieValue(header, APP_COOKIE);

        return v != null && MessageDigest.isEqual(v.getBytes(StandardCharsets.US_ASCII),
            APP_SECRET.getBytes(StandardCharsets.US_ASCII));
    }
    private static final ThreadLocal<Boolean> APP_REQUEST = new ThreadLocal<>();

    // Every browser that asked for the state lately, by the id it sends with
    // the request. Two browsers on one page each count once
    private final java.util.Map<String, Long> clients = new java.util.concurrent.ConcurrentHashMap<>();

    // What each browser says of its own sound with every request for the
    // state: its name, its volume and whether the song is heard out of it,
    // so each browser can show and set the others' volumes
    private static final class Sound {
        volatile String name = "";
        volatile int vol = -1;
        volatile boolean playing = false;
        volatile String via = "";
        volatile long at = 0;
    }

    private final java.util.Map<String, Sound> sounds = new java.util.concurrent.ConcurrentHashMap<>();

    // A volume one browser asked for another, handed to that browser with
    // its next state, numbered so it is taken once
    private final java.util.Map<String, long[]> volAsks = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong volAskCount = new java.util.concurrent.atomic.AtomicLong();

    // How long a browser's word on its sound stands, and an asked volume
    // waits for it
    private static final long SOUND_STALE_MS = 6000;
    private static final long VOL_ASK_MS = 10000;

    // Those of them that came over the phone's hotspot, and how many of them
    // are here now, for the power saving that may wait for them to go
    private final java.util.Set<String> hotspotIds = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static volatile int hotspotBrowsers = 0;
    private volatile boolean running = false;

    // What the server is doing, shown in the notification so a server that
    // cannot start says so instead of leaving the car with nothing
    private volatile String status = "starting";

    private byte[] page;

    // The page's content security policy, made with the page, null when
    // the page has no single script to name by its hash
    private String pageCsp;

    // Which interfaces are the phone's own Wi-Fi connection and which the
    // mobile network, looked up now and then rather than for every request
    private Set<String> wifiInterfaces = new HashSet<>();
    private Set<String> cellInterfaces = new HashSet<>();
    private long interfacesAt = 0;

    static final String PREFS = WebViewSettings.PREFS;

    WebViewServer(Context context, int port) {

        this.context = context.getApplicationContext();
        this.port = port;
        CoverCache.init(this.context);
    }

    boolean listening() {
        return "listening".equals(status);
    }

    String status() {
        return status;
    }

    void start() {

        page = readAsset("webview.html");
        pageCsp = pagePolicy(page);

        if (page != null && pageCsp == null) {
            Hub.note("Web view", "The page has no single script, sent without its content security policy");
        }

        running = true;

        Thread accept = new Thread(this::acceptLoop, "car-server");

        accept.setDaemon(true);
        accept.start();

        Thread acceptTls = new Thread(this::acceptLoopTls, "car-server-tls");

        acceptTls.setDaemon(true);
        acceptTls.start();

        watch.scheduleWithFixedDelay(this::checkCar, 2, 2, TimeUnit.SECONDS);

        // A certificate fetched now and then, see TlsFetch, takes over at once
        TlsFetch.start(context, this::restartTls);
    }

    void stop() {

        running = false;
        status = "stopped";
        watch.shutdownNow();
        TlsFetch.stop();

        try {

            ServerSocket s = socket;

            if (s != null) {
                s.close();
            }
        } catch (IOException e) {
            // Closing anyway
        }

        restartTls();
        pool.shutdownNow();
    }

    // The https socket closed, to be opened again with the certificate
    // there is now, or none
    private void restartTls() {

        try {

            ServerSocket s = tlsSocket;

            if (s != null) {
                s.close();
            }
        } catch (IOException e) {
            // Closing anyway
        }
    }

    // Like the plain one, over https while there is a certificate, looked
    // for again every few seconds while there is none
    private void acceptLoopTls() {

        while (running) {

            javax.net.ssl.SSLServerSocketFactory f;

            try {
                f = TlsKeys.factory(context);
            } catch (java.security.GeneralSecurityException | IOException e) {

                f = null;
                tlsStatus = "certificate not usable: " + e.getMessage();
            }

            certNames = TlsKeys.dnsNames(context);

            if (f == null) {

                if (!TlsKeys.have(context)) {
                    tlsStatus = "off";
                }

                Io.sleep(3000);
                continue;
            }

            try (ServerSocket s = f.createServerSocket()) {

                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(TLS_PORT));
                tlsSocket = s;
                tlsStatus = "listening";

                while (running && !s.isClosed()) {

                    final Socket client = s.accept();

                    try {
                        pool.execute(() -> handle(client));
                    } catch (RejectedExecutionException e) {
                        closeQuietly(client);
                    }
                }
            } catch (IOException e) {

                if (!running) {
                    break;
                }

                tlsStatus = "port " + TLS_PORT + " busy, trying again";
            } finally {
                tlsSocket = null;
            }

            if (running) {
                Io.sleep(1000);
            }
        }
    }

    // Keep a listening socket alive. A port still held by the previous
    // install, or a network that is not up yet, must not leave the car with
    // nothing forever, so this tries again rather than giving up
    private void acceptLoop() {

        while (running) {

            try (ServerSocket s = new ServerSocket()) {

                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(port));
                socket = s;
                status = "listening";

                while (running && !s.isClosed()) {

                    final Socket client = s.accept();

                    try {
                        pool.execute(() -> handle(client));
                    } catch (RejectedExecutionException e) {

                        // Too many at once, this one is turned away
                        closeQuietly(client);
                    }
                }
            } catch (IOException e) {

                if (!running) {
                    break;
                }

                status = "port " + port + " busy, trying again";
            } finally {
                socket = null;
            }

            if (running) {
                Io.sleep(5000);
            }
        }

        if (!running) {
            status = "stopped";
        }
    }

    private static void closeQuietly(Socket s) {

        try {
            s.close();
        } catch (IOException e) {
            // Gone already
        }
    }

    private void checkCar() {

        JSONObject s = Hub.state();

        long quiet = System.currentTimeMillis() - lastPoll;

        // Said in the debug log and to the player, so the music moving back
        // to the phone has a reason everyone can see
        if (s.optBoolean("carAudio", false) && quiet > CAR_GONE_MS) {

            Hub.note("Command", "no word from the web view's browser for " + (quiet / 1000) + " s, the music comes back to the phone");
            Hub.command("carGone", quiet / 1000);
        }

        countClients();
    }

    // A browser of the web view was heard from. The app's own screen does
    // not count, it is there while the app is on screen anyway
    private void markPoll() {

        if (!Boolean.TRUE.equals(APP_REQUEST.get())) {
            lastPoll = System.currentTimeMillis();
        }
    }

    // A browser asked for the state, so it is here. Its own id keeps two
    // pages on one machine apart
    private boolean noteClient(String id, boolean viaHotspot) {

        // An id as the page makes one, and no more browsers than there can
        // really be
        if (id == null || !id.matches("[A-Za-z0-9_-]{8,64}")) {
            return false;
        }

        if (!clients.containsKey(id) && clients.size() >= MAX_CLIENTS) {
            return false;
        }

        clients.put(id, System.currentTimeMillis());

        if (viaHotspot) {
            hotspotIds.add(id);
        } else {
            hotspotIds.remove(id);
        }

        countClients();

        return true;
    }

    // How this browser reaches the phone, so the web view can warn before
    // a switch that cuts it off: public, the public address over the
    // hotspot, hotspot, vpn, or wifi
    private static String reachedVia(InetAddress localAddr, boolean viaHotspot) {

        String publicAddr = CarVpn.publicAddress();
        InetAddress v4 = plainV4(localAddr);
        InetAddress local = v4 != null ? v4 : localAddr;

        if (local != null && publicAddr != null && publicAddr.equals(local.getHostAddress())) {
            return "public";
        }

        try {

            NetworkInterface arrived = local != null ? NetworkInterface.getByInetAddress(local) : null;

            if (arrived != null && vpnInterface(arrived.getName())) {
                return "vpn";
            }
        } catch (IOException e) {
            // Taken as the network it came from below
        }

        return viaHotspot ? "hotspot" : "wifi";
    }

    // The state with how this browser reaches the phone added, the state
    // itself being the same for every browser
    private static String withVia(String json, String via) {

        String t = json == null ? "" : json.trim();

        if (!t.startsWith("{") || !t.endsWith("}")) {
            return json;
        }

        String inner = t.substring(1, t.length() - 1).trim();

        return "{" + inner + (inner.isEmpty() ? "" : ",") + "\"via\":\"" + via + "\"}";
    }

    // A browser's word on its own sound, kept with its id
    private void noteSound(String id, String query, String via) {

        if (id == null || id.isEmpty() || id.length() > 64) {
            return;
        }

        Sound snd = sounds.get(id);

        if (snd == null) {

            snd = new Sound();
            sounds.put(id, snd);
        }

        // Without control or direction marks, which could make one name
        // look like another
        String name = param(query, "nm").replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]", "").trim();

        snd.name = name.length() > 60 ? name.substring(0, 60) : name;
        snd.vol = Math.max(-1, Math.min(100, number(param(query, "vol"), -1)));
        snd.playing = "1".equals(param(query, "snd"));
        snd.via = via == null ? "" : via;
        snd.at = System.currentTimeMillis();
    }

    // The browsers heard from lately with their sound, and a volume asked
    // for this one when there is one waiting, for the state of one browser
    private String soundsFor(String id) {

        long now = System.currentTimeMillis();
        StringBuilder sb = new StringBuilder("\"browsers\":[");
        boolean first = true;

        for (java.util.Map.Entry<String, Sound> e : sounds.entrySet()) {

            Sound snd = e.getValue();

            if (now - snd.at > SOUND_STALE_MS) {
                continue;
            }

            if (!first) {
                sb.append(',');
            }

            first = false;
            sb.append("{\"id\":").append(JSONObject.quote(e.getKey()))
                .append(",\"name\":").append(JSONObject.quote(snd.name))
                .append(",\"vol\":").append(snd.vol)
                .append(",\"playing\":").append(snd.playing)
                .append(",\"via\":").append(JSONObject.quote(snd.via))
                .append('}');
        }

        sb.append(']');

        long[] ask = id == null || id.isEmpty() ? null : volAsks.get(id);

        if (ask != null && now - ask[2] > VOL_ASK_MS) {

            volAsks.remove(id);
            ask = null;
        }

        if (ask != null) {
            sb.append(",\"volAsk\":{\"v\":").append(ask[0]).append(",\"n\":").append(ask[1]).append('}');
        }

        return sb.toString();
    }

    // More fields put into the state's object
    private static String withExtra(String json, String extra) {

        String t = json == null ? "" : json.trim();

        if (extra == null || extra.isEmpty() || !t.startsWith("{") || !t.endsWith("}")) {
            return json;
        }

        String inner = t.substring(1, t.length() - 1).trim();

        return "{" + inner + (inner.isEmpty() ? "" : ",") + extra + "}";
    }

    // One browser setting the volume of another, kept until that browser
    // asks for the state next
    private void askVolume(Object arg) {

        if (!(arg instanceof JSONObject)) {
            return;
        }

        JSONObject a = (JSONObject) arg;
        String id = a.optString("cid", "");
        int v = a.optInt("v", -1);

        if (id.isEmpty() || id.length() > 64 || v < 0 || v > 100 || !sounds.containsKey(id)) {
            return;
        }

        volAsks.put(id, new long[] { v, volAskCount.incrementAndGet(), System.currentTimeMillis() });

        if (a.optBoolean("last", false)) {

            Sound snd = sounds.get(id);

            Hub.note("Command", "From a web view: the volume of " + (snd != null && !snd.name.isEmpty() ? snd.name : "another browser")
                + " to " + v + " %");
        }
    }

    // How many browsers of the web view are on the phone's hotspot now
    static int hotspotBrowsers() {
        return hotspotBrowsers;
    }

    // A sender on a network the phone hands out itself: not its Wi-Fi, not
    // the mobile network and not the phone itself. The car on the VPN comes
    // over the hotspot too
    private boolean onHotspot(InetAddress remote) {

        InetAddress r = plainV4(remote);

        if (r == null || r.isLoopbackAddress()) {
            return false;
        }

        NetworkInterface ni = interfaceFor(r);
        String name = ni != null && ni.getName() != null ? ni.getName() : "";

        return !name.isEmpty() && !wifiInterfaces.contains(name) && !isCell(name) && !vpnInterface(name);
    }

    // An interface a VPN app made: WireGuard's own, or the tunnel Android
    // gives a VPN app
    private static boolean vpnInterface(String name) {

        String n = name == null ? "" : name;

        return n.startsWith("tun") || n.startsWith("wg") || n.startsWith("ppp") || n.startsWith("ipsec");
    }

    // A private IPv4 address, or one of the shared range many VPNs and
    // carriers hand out, 100.64.0.0/10
    private static boolean privateAddress(InetAddress a) {

        if (!(a instanceof Inet4Address)) {
            return false;
        }

        byte[] b = a.getAddress();

        return a.isSiteLocalAddress() || ((b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64);
    }

    // How many browsers are here now, into the state so each of them can
    // tell whether it is alone
    private void countClients() {

        long now = System.currentTimeMillis();
        int here = 0;

        boolean left = false;

        int onHotspot = 0;

        for (java.util.Map.Entry<String, Long> e : clients.entrySet()) {

            if (now - e.getValue() > CLIENT_GONE_MS) {

                clients.remove(e.getKey());
                hotspotIds.remove(e.getKey());
                sounds.remove(e.getKey());
                volAsks.remove(e.getKey());
                left = true;
            } else {

                here += 1;

                if (hotspotIds.contains(e.getKey())) {
                    onHotspot += 1;
                }
            }
        }

        hotspotBrowsers = onHotspot;

        Hub.setClients(here);

        // A browser that stops asking may have lost the network along with
        // the phone, so the player checks whether Mureka still answers
        if (left) {
            Hub.command("netCheck", "a browser of the web view went away");
        }
    }

    // One request per connection, then close. Plenty for one car browser
    private void handle(Socket client) {

        // The share of the large upload room this request holds, given back
        // when it is done
        long bigReserved = 0;

        // The device's share of the connections, given back when done
        final String device = client.getInetAddress() != null ? client.getInetAddress().getHostAddress() : "";
        final java.util.concurrent.atomic.AtomicInteger held =
            perDevice.computeIfAbsent(device, k -> new java.util.concurrent.atomic.AtomicInteger());

        // The request line and the headers must all be in within their time,
        // whatever pace they come at, or the connection is closed
        java.util.concurrent.ScheduledFuture<?> headWatch = null;
        boolean big = false;
        boolean bigTurn = false;

        try (Socket c = client) {

            if (held.incrementAndGet() > MAX_PER_DEVICE) {
                return;
            }

            // Anything that did not come from an allowed local network is
            // closed without a word, the mobile network always among them
            if (!allowed(c.getLocalAddress(), c.getInetAddress())) {
                return;
            }

            try {
                headWatch = watch.schedule(() -> closeQuietly(c), HEAD_MS, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException e) {
                return;
            }

            c.setSoTimeout(10000);
            APP_REQUEST.set(Boolean.FALSE);

            // Whether it came over the hotspot rather than the phone's Wi-Fi
            boolean viaHotspot = onHotspot(c.getInetAddress());

            // Buffered, so the head is not read one system call a byte. The
            // body is read from this same stream, which may hold its start
            InputStream in = new java.io.BufferedInputStream(c.getInputStream(), 8192);
            OutputStream out = c.getOutputStream();

            String requestLine = readLine(in);

            if (requestLine == null) {
                return;
            }

            String[] parts = requestLine.split(" ");

            // Only what a browser of the web view sends: GET or POST of a
            // path on this server
            if (parts.length < 2 || !("GET".equals(parts[0]) || "POST".equals(parts[0]))
                || !parts[1].startsWith("/")) {

                send(out, 400, "text/plain", bytes("Bad request"));
                return;
            }

            String method = parts[0];
            String path = parts[1];
            String query = "";
            int q = path.indexOf('?');

            if (q >= 0) {

                query = path.substring(q + 1);
                path = path.substring(0, q);
            }

            int length = 0;
            String range = "";
            String agent = "";
            String host = null;
            String origin = null;
            String contentType = null;
            String cookie = null;
            String scriptKey = null;
            String fetchSite = null;
            String fetchMode = null;
            String line;
            int headers = 0;
            long headUntil = System.currentTimeMillis() + HEAD_MS;

            while ((line = readLine(in)) != null && !line.isEmpty()) {

                // A request that sends headers without end, or one slowly
                // enough to hold the connection, is closed
                headers += 1;

                if (headers > MAX_HEADERS || System.currentTimeMillis() > headUntil) {

                    send(out, 431, "text/plain", bytes("Too many headers"));
                    return;
                }

                int colon = line.indexOf(':');

                if (colon <= 0) {
                    continue;
                }

                // Each header's name read once, its value as each one needs it
                String value = line.substring(colon + 1);

                switch (line.substring(0, colon).trim().toLowerCase(Locale.ROOT)) {

                    // The part of a song the browser asks for, to seek in it
                    case "range":
                        range = value.trim();
                        break;

                    case "user-agent":
                        agent = value;
                        break;

                    // Where the browser thinks it is and which page sent it,
                    // to turn away requests from other websites
                    case "host":
                        host = value.trim();
                        break;

                    case "origin":
                        origin = value.trim();
                        break;

                    case "cookie":
                        cookie = value.trim();
                        break;

                    // A script's key, for /cmd and /ping
                    case "x-mureka-key":
                        scriptKey = value.trim().toLowerCase(Locale.ROOT);
                        break;

                    // Whether the browser says another site made the request
                    case "sec-fetch-site":
                        fetchSite = value.trim().toLowerCase(Locale.ROOT);
                        break;

                    case "sec-fetch-mode":
                        fetchMode = value.trim().toLowerCase(Locale.ROOT);
                        break;

                    case "content-type":
                        contentType = value.trim().toLowerCase(Locale.ROOT);
                        break;

                    case "content-length":

                        try {
                            length = Integer.parseInt(value.trim());
                        } catch (NumberFormatException e) {
                            length = 0;
                        }

                        break;

                    default:
                        break;
                }
            }

            // All of the head is in, the rest has its own limits
            headWatch.cancel(false);

            // Another website open in a browser here may not use the web
            // view: not through a name of its own pointing at the phone, not
            // by sending commands from its page, not by asking for anything
            // from its page but the page itself, a link to it
            boolean fromElsewhere = "cross-site".equals(fetchSite) || "same-site".equals(fetchSite);
            boolean linkToPage = "GET".equals(method) && "navigate".equals(fetchMode)
                && ("/".equals(path) || "/index.html".equals(path));

            if (!sameSite(method, host, origin, contentType) || fromElsewhere && !linkToPage) {

                noteTurnedAway(path);
                send(out, 403, "text/plain", bytes("Not from this page"));
                return;
            }

            // The app's own screen, from the device itself, named so and
            // with the app's secret
            boolean appScreen = c.getInetAddress() != null && plainV4(c.getInetAddress()).isLoopbackAddress()
                && agent.contains(APP_AGENT) && appCookie(cookie);

            APP_REQUEST.set(appScreen);

            big = "/setCover".equals(path) || "/importText".equals(path) || "/importApply".equals(path)
                || "/shareLine".equals(path) || "/create".equals(path) || "/createUpload".equals(path);

            int most = !big ? ("/tls".equals(path) ? MAX_TLS : MAX_BODY) : "/setCover".equals(path) ? MAX_COVER : "/createUpload".equals(path) ? MAX_SONG
                : "/create".equals(path) ? MAX_CREATE : MAX_IMPORT;

            if (length < 0 || length > most) {

                send(out, 413, "text/plain", bytes("Too large"));
                return;
            }

            // With a password set, all but the page itself and signing in
            // and out needs a browser that has signed in. The app's own
            // screen never. Checked before the body is read, so a browser
            // that is not allowed in cannot make the app hold an upload
            String key = WebLogin.fromCookie(cookie);
            boolean pageItself = "GET".equals(method) && ("/".equals(path) || "/index.html".equals(path));
            boolean signing = "POST".equals(method) && ("/login".equals(path) || "/logout".equals(path));

            // An address to play from, opened by a voice assistant say,
            // may carry the script's key as ?key= as it cannot send a header
            boolean playAddress = "GET".equals(method) && path.startsWith("/play/");

            if (playAddress && scriptKey == null) {

                String k = param(query, "key");

                scriptKey = k == null ? null : k.trim().toLowerCase(Locale.ROOT);
            }

            // A script with the key may send commands, ask whether this is
            // the player and open the addresses to play from, nothing else
            boolean script = (("POST".equals(method) && "/cmd".equals(path)) || ("GET".equals(method) && "/ping".equals(path)) || playAddress)
                && WebLogin.scriptValid(context, scriptKey);

            if (!appScreen && !pageItself && !signing && !script && WebLogin.on(context) && !WebLogin.valid(context, key)) {

                send(out, 401, "application/json", bytes("{\"login\":true}"));
                return;
            }

            // A request from a web view let in keeps the phone awake a while
            if (!appScreen) {
                PlayerService.webViewActive();
            }

            // A large upload only one at a time, and while there is room for
            // it in memory. Not a question to the player (/create): those
            // are small, and one waiting on the player held the turn, so
            // the chat, the notifications and making songs in a web view
            // were refused as busy while another question was answered
            if (big && length > 0 && !"/create".equals(path)) {

                if (!BIG_ONE.tryAcquire()) {

                    send(out, 503, "text/plain", bytes("Busy, try again"));
                    return;
                }

                bigTurn = true;

                if (BIG_READING.addAndGet(length) > MAX_BIG_TOTAL) {

                    BIG_READING.addAndGet(-length);
                    send(out, 503, "text/plain", bytes("Busy, try again"));
                    return;
                }

                bigReserved = length;
            }

            byte[] body = readBody(in, length, System.currentTimeMillis() + BODY_MS);

            // A cover is a picture and a song a sound, not JSON, every other
            // body is read as JSON
            if (!"/setCover".equals(path) && !"/createUpload".equals(path) && tooDeep(body)) {

                send(out, 400, "text/plain", bytes("Nested too deep"));
                return;
            }

            if ("POST".equals(method) && "/login".equals(path)) {

                signIn(out, body, who(c));
                return;
            }

            if ("POST".equals(method) && "/logout".equals(path)) {

                WebLogin.signOut(context, key);
                sendCookie(out, "{\"ok\":true}", "");
                return;
            }

            // The password itself, from a browser allowed in: setting or
            // changing it, which signs this browser in with the new one,
            // taking it away and signing every browser out. With one set,
            // changing or removing it needs the current one too
            if ("POST".equals(method) && "/password".equals(path)) {

                changePassword(out, body, who(c), appScreen);
                return;
            }

            if ("POST".equals(method) && "/passwordOff".equals(path)) {

                removePassword(out, body, who(c), appScreen);
                return;
            }

            // Songs played as they are made, asked by opening an address, a
            // voice assistant in the car say: /play/next-new waits for the
            // next generation, /play/<feed id> for that one, /play/latest
            // plays the newest. The player does the waiting and answers at
            // once what it will do
            if (playAddress) {

                playAddress(out, path.substring("/play/".length()), param(query, "mode"));
                return;
            }

            // The certificate for https: what is kept, and one brought in or
            // taken away, which with a password set needs it too
            if ("GET".equals(method) && "/tls".equals(path)) {

                JSONObject info = TlsKeys.info(context, TLS_PORT);

                try {
                    info.put("status", tlsStatus);
                } catch (JSONException e) {
                    // Told without it
                }

                send(out, 200, "application/json", bytes(info.toString()));
                return;
            }

            if ("POST".equals(method) && "/tls".equals(path)) {

                changeTls(out, body, who(c), appScreen);
                return;
            }

            if ("POST".equals(method) && "/signOutAll".equals(path)) {

                WebLogin.signOutAll(context);
                sendCookie(out, "{\"ok\":true}", "");
                return;
            }

            if ("GET".equals(method) && ("/".equals(path) || "/index.html".equals(path))) {
                send(out, 200, "text/html; charset=utf-8", page != null ? page : bytes("webview.html missing"),
                    page != null ? pageCsp : null);
            } else if ("GET".equals(method) && "/ping".equals(path)) {

                // This is the player, for a script finding the phone's
                // address; with the key it says the key is right
                send(out, 200, "application/json", bytes("{\"player\":\"Mureka Player\",\"key\":" + script + "}"));
            } else if ("GET".equals(method) && "/clock".equals(path)) {

                // The phone's time, the player's clock too, for a browser
                // heard at once with the phone to keep in step with it
                send(out, 200, "application/json", bytes("{\"t\":" + System.currentTimeMillis() + "}"));
            } else if ("GET".equals(method) && "/state".equals(path)) {

                // With since, the answer waits for the next state, so a tap
                // on play shows as soon as the player has acted on it. The
                // player publishes on every change and at least every five
                // seconds, and the wait ends after five anyway
                String since = param(query, "since");
                String json;

                markPoll();
                if (!appScreen) {

                    if (noteClient(param(query, "cid"), viaHotspot)) {
                        noteSound(param(query, "cid"), query, reachedVia(c.getLocalAddress(), viaHotspot));
                    }
                }

                if (since.isEmpty()) {
                    json = Hub.awaitState(-1, 0);
                } else {
                    json = Hub.awaitState(longNumber(since, -1), 5000);
                }

                markPoll();
                send(out, 200, "application/json", bytes(withExtra(withVia(json, reachedVia(c.getLocalAddress(), viaHotspot)),
                    soundsFor(appScreen ? "" : param(query, "cid")))));
            } else if ("GET".equals(method) && "/list".equals(path)) {
                sendList(out, query);
            } else if ("GET".equals(method) && "/queue".equals(path)) {

                // The search text goes in as data, quoted, never as code
                JSONObject req = new JSONObject();

                try {
                    req.put("q", param(query, "q"));
                } catch (JSONException e) {
                    // An empty search then
                }

                sendCall(out, "__murekaHostQueue", req.toString());
            } else if ("GET".equals(method) && "/panel".equals(path)) {

                String name = param(query, "name");

                // Only the panels the player offers, never a name from the
                // car put straight into the page
                if (!"settings".equals(name) && !"filters".equals(name) && !"creators".equals(name)
                    && !"info".equals(name) && !"playlists".equals(name)) {
                    name = "settings";
                }

                // With the fingerprint of the copy the browser shows, which
                // only ever goes in quoted
                String have = param(query, "have");

                sendCall(out, "__murekaHostPanel", JSONObject.quote(name) + ", "
                    + (have.isEmpty() || have.length() > 40 ? "null" : JSONObject.quote(have)));
            } else if ("GET".equals(method) && "/bt".equals(path)) {

                // The phone's paired Bluetooth devices, read by the app
                // itself, not the player
                send(out, 200, "application/json", bytes(BtAudio.devices(context)));
            } else if ("GET".equals(method) && "/airplay".equals(path)) {

                // The AirPlay speakers, found and kept by the app itself
                send(out, 200, "application/json", bytes(AirPlay.view(context, true)));
            } else if ("GET".equals(method) && "/export".equals(path)) {

                // The data behind an export, so the browser showing the web
                // view can save the file itself
                String asked = param(query, "kind");
                String kind = "songs".equals(asked) || "library".equals(asked) || "queue".equals(asked) ? asked : "settings";

                // The song library is thousands of songs and takes the page
                // longer to put together
                sendCall(out, "__murekaHostExport", JSONObject.quote(kind),
                    "library".equals(kind) ? 30000 : 4000);
            } else if ("GET".equals(method) && "/exportName".equals(path)) {

                String asked = param(query, "kind");
                String kind = "songs".equals(asked) || "library".equals(asked) || "queue".equals(asked) ? asked : "settings";

                sendCall(out, "__murekaHostExportName", JSONObject.quote(kind));
            } else if ("GET".equals(method) && "/download".equals(path)) {
                sendDownload(out, param(query, "kind"), param(query, "name"));
            } else if ("GET".equals(method) && path.startsWith("/download/")) {

                // The name as the last part of the address too, for browsers
                // that name a download after its address rather than after
                // the answer's headers
                String named;

                try {
                    named = java.net.URLDecoder.decode(path.substring("/download/".length()), "UTF-8");
                } catch (IllegalArgumentException e) {
                    named = "";
                }

                sendDownload(out, param(query, "kind"), named);
            } else if ("GET".equals(method) && "/parts".equals(path)) {

                // The playing song's waveforms and lyrics, read apart from
                // the state, which goes out every second without them
                sendCall(out, "__murekaHostStateParts", "null");
            } else if ("GET".equals(method) && "/wifi".equals(path)) {

                // The phone's Wi-Fi and its saved networks for the Wi-Fi
                // panel, with scan=1 a new scan asked for
                sendCall(out, "__murekaHostWifi", "1".equals(param(query, "scan")) ? "true" : "false");
            } else if ("GET".equals(method) && "/menu".equals(path)) {

                // What the long press menu offers for one song, the id goes
                // in quoted, as data. With similar=1 the songs alike too,
                // which the phone takes a while to weigh, so waited for longer
                boolean similar = "1".equals(param(query, "similar"));

                if (similar) {
                    sendCall(out, "__murekaHostSongMenu", "{\"id\":" + JSONObject.quote(param(query, "id")) + ",\"similar\":true}", 14000);
                } else {
                    sendCall(out, "__murekaHostSongMenu", JSONObject.quote(param(query, "id")));
                }
            } else if ("GET".equals(method) && "/audio".equals(path)) {
                sendAudio(out, param(query, "url"));
            } else if ("GET".equals(method) && "/cover".equals(path)) {
                sendCover(out, param(query, "u"));
            } else if ("GET".equals(method) && "/song".equals(path)) {
                sendSong(out, param(query, "u"), range);
            } else if ("POST".equals(method) && "/cmd".equals(path)) {
                runCommand(out, body);
            } else if ("POST".equals(method) && "/importText".equals(path)) {
                importText(out, query, body);
            } else if ("POST".equals(method) && "/importApply".equals(path)) {
                importApply(out, body);
            } else if ("POST".equals(method) && "/shareLine".equals(path)) {
                shareLine(out, body);
            } else if ("POST".equals(method) && "/setCover".equals(path)) {
                setCover(out, query, body);
            } else if ("POST".equals(method) && "/create".equals(path)) {
                createAsk(out, body);
            } else if ("POST".equals(method) && "/createUpload".equals(path)) {
                createUpload(out, query, body);
            } else {
                send(out, 404, "text/plain", bytes("Not found"));
            }
        } catch (IOException e) {
            // The car dropped the connection, nothing to answer
        } catch (RuntimeException e) {

            // A request the code did not expect, broken escapes in the
            // address say. The connection is closed, the app runs on
            Hub.note("Server", "A request could not be read: " + e.getClass().getSimpleName());
        } catch (StackOverflowError | OutOfMemoryError e) {

            // A request too large or too deep to work on. Only this
            // connection is given up, the app runs on
            Hub.note("Server", "A request was too much to work on: " + e.getClass().getSimpleName());
        } finally {

            if (bigReserved > 0) {
                BIG_READING.addAndGet(-bigReserved);
            }

            if (bigTurn) {
                BIG_ONE.release();
            }

            if (headWatch != null) {
                headWatch.cancel(false);
            }

            if (held.decrementAndGet() <= 0) {
                perDevice.remove(device, held);
            }

            APP_REQUEST.remove();
        }
    }

    // Requests from other websites, said in the debug log at most once a
    // minute, so a page asking without end does not fill it
    private volatile long turnedAwayAt = 0;
    private volatile int turnedAway = 0;

    private void noteTurnedAway(String path) {

        long now = System.currentTimeMillis();

        turnedAway += 1;

        if (now - turnedAwayAt < 60000) {
            return;
        }

        Hub.note("Web view", "turned away " + turnedAway + " request" + (turnedAway == 1 ? "" : "s")
            + " from another website, the last for " + (path.length() > 60 ? path.substring(0, 60) : path));
        turnedAwayAt = now;
        turnedAway = 0;
    }

    // Whether a body nests brackets deeper than a JSON body ever should.
    // Brackets inside strings, escaped quotes among them, do not count
    private static boolean tooDeep(byte[] body) {

        int depth = 0;
        boolean inString = false;
        boolean escaped = false;

        for (byte b : body) {

            if (inString) {

                if (escaped) {
                    escaped = false;
                } else if (b == '\\') {
                    escaped = true;
                } else if (b == '"') {
                    inString = false;
                }

                continue;
            }

            if (b == '"') {
                inString = true;
            } else if (b == '[' || b == '{') {

                depth += 1;

                if (depth > MAX_JSON_DEPTH) {
                    return true;
                }
            } else if (b == ']' || b == '}') {
                depth -= 1;
            }
        }

        return false;
    }

    // The sorting asked for when the player knows it, otherwise Mureka's order
    private static String listView(String asked) {

        for (String view : LIST_VIEWS) {

            if (view.equals(asked)) {
                return view;
            }
        }

        return "mureka";
    }

    // A page of the song list, straight from the player. The search text and
    // the paging come in as query parameters
    private void sendList(OutputStream out, String query) throws IOException {

        markPoll();

        JSONObject req = new JSONObject();

        try {

            req.put("q", param(query, "q"));
            req.put("view", listView(param(query, "view")));
            req.put("offset", number(param(query, "offset"), 0));
            req.put("limit", number(param(query, "limit"), 60));

            // The folds of left out songs this browser opened, and one fold
            // asked for alone, song ids the player only compares
            req.put("open", param(query, "open"));
            req.put("run", param(query, "run"));

            // The song sets opened, and one set asked for alone, set ids the
            // player only compares
            req.put("sets", param(query, "sets"));
            req.put("set", param(query, "set"));

            // Whether the done sets show in the Sets view
            req.put("done", param(query, "done"));
        } catch (JSONException e) {
            // A default request then
        }

        String json = Hub.requestList(req.toString(), 4000);

        if (json.isEmpty()) {

            send(out, 503, "application/json", bytes("{\"error\":\"no player\"}"));
            return;
        }

        send(out, 200, "application/json", bytes(json));
    }

    // A song's file for the web view, whose trimmer reads it in the
    // browser. The phone's own copy when the song is stored there, from
    // Mureka otherwise. The browser may not fetch it from Mureka itself, the
    // file comes from another address. Only Mureka's own files over https,
    // never an address of the browser's choosing
    private void sendAudio(OutputStream out, String url) throws IOException {

        markPoll();

        if (!Mureka.isUrl(url)) {

            send(out, 403, "text/plain", bytes("Not a Mureka song"));
            return;
        }

        if (sendStored(out, url)) {
            return;
        }

        HttpURLConnection c = null;

        try {

            c = CoverCache.openMureka(url, 10000, 30000);

            int code = c.getResponseCode();

            if (code != 200) {

                send(out, 502, "text/plain", bytes("Mureka answered " + code));
                return;
            }

            String type = headerValue(c.getContentType(), "audio/mpeg");
            long length = c.getContentLengthLong();
            StringBuilder head = new StringBuilder();

            head.append("HTTP/1.1 200 OK\r\nContent-Type: ").append(type).append("\r\n");

            // The length when Mureka says, so the page can show how much
            // has arrived
            if (length >= 0) {
                head.append("Content-Length: ").append(length).append("\r\n");
            }

            head.append("Cache-Control: no-store\r\nConnection: close\r\n\r\n");
            out.write(head.toString().getBytes(StandardCharsets.US_ASCII));

            try (InputStream in = c.getInputStream()) {
                Io.copy(in, out, -1);
            }

            out.flush();
        } catch (IOException e) {

            // Nothing sent yet when Mureka could not be reached, the page
            // hears why. Once the file is under way the connection just ends
            Hub.note("Web view", "song file for the trimmer failed, " + e.getClass().getSimpleName());
        } finally {

            if (c != null) {
                c.disconnect();
            }
        }
    }

    // A cover kept on the phone, fetched from Mureka first when it is not
    // there yet. The browser may keep it for good, a cover's address never
    // shows another picture
    private void sendCover(OutputStream out, String url) throws IOException {

        if (!Mureka.isUrl(url)) {

            send(out, 403, "text/plain", bytes("Not a Mureka cover"));
            return;
        }

        long asked = System.currentTimeMillis();
        java.io.File file = CoverCache.get(url);
        long took = System.currentTimeMillis() - asked;

        if (file == null) {

            Hub.note("Covers", "a cover could not be given to the web view, after " + took + " ms");
            send(out, 502, "text/plain", bytes("Mureka did not give the cover"));
            return;
        }

        // A slow one says so, to see where covers get stuck
        if (took > 3000) {
            Hub.note("Covers", "a cover took " + took + " ms to get from Mureka");
        }

        String head = "HTTP/1.1 200 OK\r\nContent-Type: " + headerValue(CoverCache.type(file), "image/jpeg") + "\r\n"
            + "Content-Length: " + file.length() + "\r\n"
            + "Cache-Control: public, max-age=31536000, immutable\r\nConnection: close\r\n\r\n";

        out.write(head.getBytes(StandardCharsets.US_ASCII));

        try (InputStream in = new java.io.FileInputStream(file)) {
            Io.copy(in, out, -1);
        }

        out.flush();
    }

    // A song for the browser out of the phone's own song cache, read from
    // the player a piece at a time, the part asked for when the browser
    // seeks. A song the phone does not have yet sends the browser to Mureka
    // for it, as before, while the phone fetches it for the next time
    private static final int SONG_PIECE = 256 * 1024;

    private void sendSong(OutputStream out, String url, String range) throws IOException {

        markPoll();

        if (!Mureka.isUrl(url)) {

            send(out, 403, "text/plain", bytes("Not a Mureka song"));
            return;
        }

        String info = Hub.requestLater("__murekaHostSongInfo", JSONObject.quote(url), 8000);
        long size = 0;
        String type = "audio/mpeg";

        try {

            if (!info.isEmpty()) {

                JSONObject o = new JSONObject(info);

                size = (long) o.optDouble("size", 0);
                type = headerValue(o.optString("type", type), "audio/mpeg");
            }
        } catch (JSONException e) {
            size = 0;
        }

        // Not on the phone, the browser gets it from Mureka itself
        if (size <= 0) {

            // The address as plain ASCII, nothing in it may break the line
            String where = headerValue(asciiUrl(url), null);

            if (where == null) {

                send(out, 400, "text/plain", bytes("Bad address"));
                return;
            }

            String head = "HTTP/1.1 302 Found\r\nLocation: " + where + "\r\n"
                + "Content-Length: 0\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";

            out.write(head.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return;
        }

        long start = 0;
        long end = size - 1;
        boolean partial = false;

        // bytes=start-end, bytes=start- or bytes=-last
        if (range.startsWith("bytes=")) {

            // Only the first range is served. "bytes=," has none at all
            String[] specs = range.substring(6).split(",");
            String spec = specs.length > 0 ? specs[0].trim() : "";
            int dash = spec.indexOf('-');

            try {

                if (dash == 0) {

                    long last = Long.parseLong(spec.substring(1).trim());

                    start = Math.max(0, size - last);
                } else if (dash > 0) {

                    start = Long.parseLong(spec.substring(0, dash).trim());

                    String rest = spec.substring(dash + 1).trim();

                    if (!rest.isEmpty()) {
                        end = Math.min(size - 1, Long.parseLong(rest));
                    }
                }

                partial = true;
            } catch (NumberFormatException e) {

                start = 0;
                end = size - 1;
            }
        }

        if (start > end || start >= size) {

            String head = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + size + "\r\n"
                + "Content-Length: 0\r\nConnection: close\r\n\r\n";

            out.write(head.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return;
        }

        StringBuilder head = new StringBuilder();

        head.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        head.append("Content-Type: ").append(type).append("\r\n");
        head.append("Content-Length: ").append(end - start + 1).append("\r\n");

        if (partial) {
            head.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(size).append("\r\n");
        }

        head.append("Accept-Ranges: bytes\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n");
        out.write(head.toString().getBytes(StandardCharsets.US_ASCII));

        sendPieces(out, url, start, end, size);
    }

    // A stored song in full, read from the player a piece at a time. False
    // when the phone does not have it, nothing is sent then
    private boolean sendStored(OutputStream out, String url) throws IOException {

        String info = Hub.requestLater("__murekaHostStoredInfo", JSONObject.quote(url), 8000);
        long size = 0;
        String type = "audio/mpeg";

        try {

            if (!info.isEmpty()) {

                JSONObject o = new JSONObject(info);

                size = (long) o.optDouble("size", 0);
                type = headerValue(o.optString("type", type), "audio/mpeg");
            }
        } catch (JSONException e) {
            size = 0;
        }

        if (size <= 0) {
            return false;
        }

        // Marked, so the page can say the song is read from the phone
        String head = "HTTP/1.1 200 OK\r\nContent-Type: " + type + "\r\n"
            + "Content-Length: " + size + "\r\nX-Mureka-Stored: 1\r\n"
            + "Cache-Control: no-store\r\nConnection: close\r\n\r\n";

        out.write(head.getBytes(StandardCharsets.US_ASCII));
        sendPieces(out, url, 0, size - 1, size);
        return true;
    }

    // The bytes from start to end of a stored song, asked of the player a
    // piece at a time. Should the player not read on, the connection just
    // ends and the browser asks again from where it got to
    private void sendPieces(OutputStream out, String url, long start, long end, long size) throws IOException {

        long pos = start;

        while (pos <= end) {

            int want = (int) Math.min(SONG_PIECE, end - pos + 1);
            JSONObject ask = new JSONObject();

            try {

                ask.put("u", url);
                ask.put("start", pos);
                ask.put("len", want);
            } catch (JSONException e) {
                break;
            }

            String b64 = Hub.requestLater("__murekaHostSongPart", ask.toString(), 8000);

            // The player could not read on, the connection just ends and the
            // browser asks again from where it got to
            if (b64.isEmpty()) {

                Hub.note("Web view", "a song piece could not be read at " + pos + " of " + size);
                break;
            }

            byte[] piece;

            try {
                piece = java.util.Base64.getDecoder().decode(b64);
            } catch (IllegalArgumentException e) {
                break;
            }

            if (piece.length == 0) {
                break;
            }

            out.write(piece);
            pos += piece.length;
            markPoll();
        }

        out.flush();
    }

    // An export as a real download, under the name asked for. A browser
    // takes the name from the answer's headers, which a page cannot give a
    // file made in the page, some then call it Unknown. Where it is saved
    // is the browser's own choice, or its question
    private void sendDownload(OutputStream out, String asked, String wantedName) throws IOException {

        markPoll();

        // The debug log goes the same way, as plain text: a night's log is
        // over a megabyte, so it is waited for longer too
        boolean log = "log".equals(asked);
        String kind = log || "songs".equals(asked) || "library".equals(asked) || "queue".equals(asked) ? asked : "settings";
        String json = Hub.request("__murekaHostExportText", JSONObject.quote(kind),
            "library".equals(kind) ? 30000 : (log ? 20000 : 4000));
        String text;
        String name;

        try {

            JSONObject o = new JSONObject(json);

            text = o.getString("text");
            name = o.optString("name", log ? "mureka-player-log.txt" : "mureka-player.json");
        } catch (JSONException e) {

            send(out, 503, "text/plain", bytes("The phone did not give the file"));
            return;
        }

        String clean = wantedName == null ? "" : wantedName.replaceAll("[\\\\/:*?\"<>|\\r\\n]+", "_").trim();
        String ending = log ? ".txt" : ".json";

        if (!clean.isEmpty()) {
            name = clean.toLowerCase(Locale.ROOT).endsWith(ending) ? clean : clean + ending;
        }

        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        String ascii = name.replaceAll("[^\\x20-\\x7e]", "_").replace("\"", "_");
        // The plain form of the name only, which every browser reads
        String head = "HTTP/1.1 200 OK\r\nContent-Type: " + (log ? "text/plain" : "application/json") + "; charset=utf-8\r\n"
            + "Content-Disposition: attachment; filename=\"" + ascii + "\"\r\n"
            + "Content-Length: " + body.length + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";

        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    // Whatever one of the player's host functions returns
    private void sendCall(OutputStream out, String function, String argJson) throws IOException {
        sendCall(out, function, argJson, 4000);
    }

    // The same, waiting longer for a call with a large answer
    private void sendCall(OutputStream out, String function, String argJson, long timeoutMs)
        throws IOException {

        markPoll();

        String json = Hub.request(function, argJson, timeoutMs);

        if (json.isEmpty()) {

            send(out, 503, "application/json", bytes("{\"error\":\"no player\"}"));
            return;
        }

        send(out, 200, "application/json", bytes(json));
    }

    // Whether a connection may use the web view. The sender has to be on a
    // network the phone is on, the hotspot or a Wi-Fi, as the settings
    // allow, and the request has to be for one of the phone's own addresses
    // that is not on the mobile network. The mobile network never, whatever
    // its address looks like. The phone itself, through adb, always
    private boolean allowed(InetAddress local, InetAddress remote) {

        if (local == null || remote == null) {
            return false;
        }

        local = plainV4(local);
        remote = plainV4(remote);

        if (local.isLoopbackAddress()) {
            return true;
        }

        if (!(local instanceof Inet4Address) || !(remote instanceof Inet4Address)) {
            return false;
        }

        // A browser coming through a VPN the phone is on, WireGuard and the
        // like, asks for the address the phone has inside it. Only when
        // allowed, and only from a private address, so a VPN that carries
        // all of the phone's traffic does not open the web view to the
        // internet. The public address is a VPN too, but the car comes to
        // it over the hotspot, which the checks further down handle. Given
        // by another VPN, it may be asked for through that VPN as well, by
        // a browser at its other end, let in as any through a VPN
        String car = CarVpn.publicAddress();

        if (car != null && car.equals(local.getHostAddress()) && interfaceFor(remote) == null) {
            return WebViewSettings.allowVpn(context) && privateAddress(remote);
        }

        if (car == null || !car.equals(local.getHostAddress())) {

            NetworkInterface arrived;

            try {
                arrived = NetworkInterface.getByInetAddress(local);
            } catch (IOException e) {
                arrived = null;
            }

            if (arrived != null && vpnInterface(arrived.getName())) {
                return WebViewSettings.allowVpn(context) && privateAddress(remote);
            }
        }

        // Where the sender is. The interface whose network holds its address
        NetworkInterface ni = interfaceFor(remote);

        if (ni == null) {
            return false;
        }

        refreshInterfaces();

        String name = ni.getName() == null ? "" : ni.getName();

        if (isCell(name)) {
            return false;
        }

        // The request may be for any of the phone's own addresses, except
        // one on the mobile network. The car on the hotspot asks for the
        // address the phone has on another network, such as the one an
        // ESP32 access point hands out, or the VPN's car address
        boolean carAddress = car != null && car.equals(local.getHostAddress());

        if (!carAddress) {

            NetworkInterface own;

            try {
                own = NetworkInterface.getByInetAddress(local);
            } catch (IOException e) {
                return false;
            }

            if (own == null || own.getName() == null || isCell(own.getName())) {
                return false;
            }
        }

        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        boolean wifi = wifiInterfaces.contains(name);

        // Not the phone's Wi-Fi and not the mobile network, so a network the
        // phone hands out itself, the hotspot, or USB tethering
        return wifi
            ? "1".equals(prefs.getString(WebViewSettings.ALLOW_WIFI, "1"))
            : "1".equals(prefs.getString(WebViewSettings.ALLOW_HOTSPOT, "1"));
    }

    // Whether a request comes from the web view's own page. The address
    // asked for must be the phone's: an IP address, a .local name,
    // localhost or a DNS name of the certificate kept for https, so a
    // website whose name was made to point at the phone gets nothing. A POST must come from a page on that same address, and
    // be of a type a browser only sends from another website after asking
    // first, which this server never agrees to
    static boolean sameSite(String method, String host, String origin, String contentType) {

        String name = hostName(host);

        if (name != null && !ownName(name)) {
            return false;
        }

        if (!"POST".equals(method)) {
            return true;
        }

        if (contentType == null || contentType.isEmpty() || contentType.startsWith("text/plain")
            || contentType.startsWith("multipart/form-data")
            || contentType.startsWith("application/x-www-form-urlencoded")) {
            return false;
        }

        if (origin == null) {
            return true;
        }

        if ("null".equals(origin)) {
            return false;
        }

        try {

            String from = URI.create(origin).getHost();

            return from != null && name != null
                && from.replace("[", "").replace("]", "").equalsIgnoreCase(name.replace("[", "").replace("]", ""));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    // The name part of a Host header, without the port. Null without one
    private static String hostName(String host) {

        if (host == null || host.isEmpty()) {
            return null;
        }

        String h = host.toLowerCase(Locale.ROOT);

        if (h.startsWith("[")) {

            int end = h.indexOf(']');

            return end > 0 ? h.substring(0, end + 1) : h;
        }

        int colon = h.indexOf(':');

        return colon >= 0 ? h.substring(0, colon) : h;
    }

    // An address or name that can only be the phone itself, or a name of
    // the certificate it keeps for https
    private static boolean ownName(String name) {

        if (name.startsWith("[") || "localhost".equals(name) || name.endsWith(".local") || certNames.contains(name)) {
            return true;
        }

        return name.matches("\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}");
    }

    // The mobile network, whatever Android or the chip maker calls it
    private boolean isCell(String name) {
        return cellInterfaces.contains(name) || name.startsWith("rmnet") || name.startsWith("ccmni");
    }

    // Interfaces a car or a laptop can be on. Mobile data, VPNs and the
    // translation interfaces for IPv6 only networks are never among them
    private static boolean usable(NetworkInterface ni) throws IOException {

        String name = ni.getName() == null ? "" : ni.getName();

        return ni.isUp() && !ni.isLoopback() && !name.startsWith("rmnet") && !name.startsWith("ccmni")
            && !name.startsWith("v4-") && !name.startsWith("clat") && !name.startsWith("tun")
            && !name.startsWith("dummy");
    }

    // The interface whose IPv4 network holds this address
    private static NetworkInterface interfaceFor(InetAddress remote) {

        try {

            java.util.Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();

            if (all == null) {
                return null;
            }

            for (NetworkInterface ni : Collections.list(all)) {

                if (!usable(ni)) {
                    continue;
                }

                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {

                    if (ia.getAddress() instanceof Inet4Address && sameNetwork(ia, remote)) {
                        return ni;
                    }
                }
            }
        } catch (IOException e) {
            // No interfaces to look at
        }

        return null;
    }

    // An IPv4 address that arrived dressed as IPv6, ::ffff:a.b.c.d
    private static InetAddress plainV4(InetAddress a) {

        if (a instanceof Inet6Address) {

            byte[] b = a.getAddress();
            boolean mapped = true;

            for (int i = 0; i < 10; i++) {

                if (b[i] != 0) {
                    mapped = false;
                }
            }

            if (mapped && (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff) {

                try {
                    return InetAddress.getByAddress(new byte[] { b[12], b[13], b[14], b[15] });
                } catch (IOException e) {
                    return a;
                }
            }
        }

        return a;
    }

    // Whether an address is inside the network of one of our addresses. A
    // network of one address, such as the VPN's, holds nobody else
    private static boolean sameNetwork(InterfaceAddress ia, InetAddress remote) {

        int bits = ia.getNetworkPrefixLength();

        if (!(remote instanceof Inet4Address) || bits <= 0 || bits >= 32) {
            return false;
        }

        byte[] a = ia.getAddress().getAddress();
        byte[] b = remote.getAddress();

        for (int i = 0; i < bits; i++) {

            int mask = 1 << (7 - (i % 8));

            if ((a[i / 8] & mask) != (b[i / 8] & mask)) {
                return false;
            }
        }

        return true;
    }

    // Ask Android which interfaces carry the phone's own Wi-Fi and which the
    // mobile network. The hotspot is neither, Android keeps it apart
    @SuppressWarnings("deprecation")
    private synchronized void refreshInterfaces() {

        long now = System.currentTimeMillis();

        if (now - interfacesAt < 10000) {
            return;
        }

        interfacesAt = now;

        Set<String> wifi = new HashSet<>();
        Set<String> cell = new HashSet<>();
        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);

        if (cm != null) {

            for (Network n : cm.getAllNetworks()) {

                NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                LinkProperties lp = cm.getLinkProperties(n);

                if (caps == null || lp == null || lp.getInterfaceName() == null) {
                    continue;
                }

                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                    cell.add(lp.getInterfaceName());
                } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && joinedWifi(caps, lp)) {
                    wifi.add(lp.getInterfaceName());
                }
            }
        }

        wifiInterfaces = wifi;
        cellInterfaces = cell;
    }

    // A Wi-Fi the phone has joined, not its own hotspot. From Android 15
    // the hotspot is listed as a Wi-Fi network too, marked as a local
    // network, and it leads nowhere: no internet and no router to go out
    // through, where a joined Wi-Fi has at least one of them
    private static boolean joinedWifi(NetworkCapabilities caps, LinkProperties lp) {

        if (Build.VERSION.SDK_INT >= 35
            && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_LOCAL_NETWORK)) {
            return false;
        }

        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            return true;
        }

        for (RouteInfo r : lp.getRoutes()) {

            if (r.isDefaultRoute() && r.hasGateway()) {
                return true;
            }
        }

        return false;
    }

    // One query parameter, URL decoded, or an empty string
    private static String param(String query, String name) {

        for (String pair : query.split("&")) {

            int eq = pair.indexOf('=');
            String key = eq < 0 ? pair : pair.substring(0, eq);

            if (key.equals(name)) {

                String value = eq < 0 ? "" : pair.substring(eq + 1);

                try {
                    return java.net.URLDecoder.decode(value, "UTF-8");
                } catch (java.io.UnsupportedEncodingException e) {
                    return value;
                } catch (IllegalArgumentException e) {

                    // A broken escape such as %zz, taken as no value
                    return "";
                }
            }
        }

        return "";
    }

    private static long longNumber(String text, long fallback) {

        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static int number(String text, int fallback) {

        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private void runCommand(OutputStream out, byte[] body) throws IOException {

        try {

            JSONObject req = new JSONObject(new String(body, StandardCharsets.UTF_8));
            String cmd = req.optString("cmd", "");
            Object arg = req.opt("arg");

            if (arg == JSONObject.NULL) {
                arg = null;
            }

            if (cmd.isEmpty()) {

                send(out, 400, "application/json", bytes("{\"ok\":false}"));
                return;
            }

            // Asking for the sound counts as the web view being there
            markPoll();

            // The phone's own media volume is the app's business, not the
            // player's, so it never goes into the page
            if ("sysVolume".equals(cmd)) {

                SysVolume.set(arg instanceof Number ? ((Number) arg).intValue()
                    : number(String.valueOf(arg), 0));
                send(out, 200, "application/json", bytes("{\"ok\":true}"));
                return;
            }

            // More steps one level up or down, counted by the app as its
            // own buttons do, finer under the first step when set so
            if ("sysVolumeNudge".equals(cmd)) {

                int dir = Integer.signum(arg instanceof Number ? ((Number) arg).intValue() : number(String.valueOf(arg), 0));

                // With more steps off, a whole step, so a script's key does
                // something either way
                if (dir != 0 && SysVolume.finePct() >= 0) {
                    SysVolume.nudge(dir, false);
                } else if (dir != 0) {
                    SysVolume.step(dir);
                }

                send(out, 200, "application/json", bytes("{\"ok\":true}"));
                return;
            }

            // One of Android's own steps up or down, more steps or not
            if ("sysVolumeStep".equals(cmd)) {

                SysVolume.step(Integer.signum(arg instanceof Number ? ((Number) arg).intValue() : number(String.valueOf(arg), 0)));
                send(out, 200, "application/json", bytes("{\"ok\":true}"));
                return;
            }

            // More steps than the phone has, on or off, and the level in
            // percent
            if ("sysVolumeFine".equals(cmd)) {

                JSONObject a = arg instanceof JSONObject ? (JSONObject) arg : new JSONObject();

                SysVolume.setFine(a.optBoolean("on", false), (float) a.optDouble("pct", -1));
                send(out, 200, "application/json", bytes("{\"ok\":true}"));
                return;
            }

            // The phone's volume buttons moving more steps one at a time, on or off
            if ("sysVolumeButtons".equals(cmd)) {

                SysVolume.setButtons(Boolean.TRUE.equals(arg));
                send(out, 200, "application/json", bytes("{\"ok\":true}"));
                return;
            }

            // A paired Bluetooth device connected, disconnected or made
            // where the music goes, or Bluetooth switched on, by the app
            // and its helper, never the player
            if ("bt".equals(cmd)) {

                JSONObject a = arg instanceof JSONObject ? (JSONObject) arg : new JSONObject();
                boolean taken = BtAudio.act(context, a.optString("what", ""), a.optString("address", ""));

                send(out, taken ? 200 : 400, "application/json", bytes(taken ? "{\"ok\":true}" : "{\"ok\":false}"));
                return;
            }

            // An AirPlay speaker chosen, let go or set, by the app too
            if ("airPlay".equals(cmd)) {

                String seen = AirPlay.act(context, arg instanceof JSONObject ? (JSONObject) arg : new JSONObject());

                send(out, 200, "application/json", bytes(seen));
                return;
            }

            // Only what the web view page sends
            if (!WEB_COMMANDS.contains(cmd)) {

                Hub.note("Command", "From a web view: " + (cmd.length() > 40 ? cmd.substring(0, 40) : cmd)
                    + " refused, not a command the web view gives");
                send(out, 403, "application/json", bytes("{\"ok\":false}"));
                return;
            }

            // Deleting songs on Mureka cannot be undone, so a browser may do
            // it only once the web view has a password, when only those
            // signed in can reach it. The app's own screen always may
            if (!Boolean.TRUE.equals(APP_REQUEST.get()) && !WebLogin.on(context) && deletes(cmd, arg)) {

                Hub.note("Command", "From a web view: deleting on Mureka refused, the web view has no password");
                JSONObject say = new JSONObject();

                say.put("text", "Deleting on Mureka from a web view needs a web view password, set one on the phone under Web view");
                say.put("ok", false);
                Hub.command("appToast", say);
                send(out, 403, "application/json", bytes("{\"ok\":false,\"needsPassword\":true}"));
                return;
            }

            // One browser's volume set from another, handed on with the state
            if ("browserVol".equals(cmd)) {

                askVolume(arg);
                send(out, 200, "application/json", bytes("{\"ok\":true}"));
                return;
            }

            // A web view's own debug log is too long for one line
            String shown = "webDebugLog".equals(cmd) ? "its debug log"
                : cmd + (arg != null ? " " + arg : "");

            // The stats are asked for again every few seconds while open,
            // which would only fill the log
            if (!"stats".equals(cmd)) {
                Hub.note("Command", "From a web view: " + (shown.length() > 100 ? shown.substring(0, 100) + "..." : shown));
            }

            Hub.command(cmd, arg);
            send(out, 200, "application/json", bytes("{\"ok\":true}"));
        } catch (JSONException e) {
            send(out, 400, "application/json", bytes("{\"ok\":false}"));
        }
    }

    // Whether a command deletes a song on Mureka: the song menu's delete,
    // or a trim that takes the original away
    private static boolean deletes(String cmd, Object arg) {

        if (!(arg instanceof JSONObject)) {
            return false;
        }

        JSONObject a = (JSONObject) arg;

        return "songAction".equals(cmd) && "deleteMureka".equals(a.optString("action", ""))
            || "trimSong".equals(cmd) && a.optBoolean("deleteOriginal", false);
    }

    // An export from a web view, pasted there or read from a file there,
    // read on the phone. The answer says what it holds and what differs,
    // for the browser to ask about before importApply
    private void importText(OutputStream out, String query, byte[] body) throws IOException {

        markPoll();

        JSONObject ask = new JSONObject();

        try {

            ask.put("text", new String(body, StandardCharsets.UTF_8));
            ask.put("from", "file".equals(param(query, "from")) ? "file" : "paste");
        } catch (JSONException e) {

            send(out, 400, "application/json", bytes("{\"ok\":false}"));
            return;
        }

        Hub.note("Command", "From a web view: an import, " + (body.length / 1024) + " kB");

        String answer = Hub.requestLater("__murekaHostImportText", ask.toString(), 30000);

        send(out, 200, "application/json", bytes(answer.isEmpty() ? "{\"ok\":false,\"why\":\"The phone did not answer\"}" : answer));
    }

    // An import the browser has asked everything about, put into effect on
    // the phone with its answers
    private void importApply(OutputStream out, byte[] body) throws IOException {

        markPoll();

        String json = new String(body, StandardCharsets.UTF_8);
        String clean;

        // Written out again from what was parsed, never passed on as it came:
        // the parser accepts more than JSON, and the text goes into the
        // player as script
        try {
            clean = new JSONObject(json).toString();
        } catch (JSONException e) {

            send(out, 400, "application/json", bytes("{\"ok\":false}"));
            return;
        }

        String answer = Hub.requestLater("__murekaHostImportApply", clean, 30000);

        send(out, 200, "application/json", bytes(answer.isEmpty() ? "{\"ok\":false,\"why\":\"The phone did not answer\"}" : answer));
    }

    // The short line for a web view's copy: its picked songs, the play
    // queue or the song tweaks, with the kinds of values it chose
    private void shareLine(OutputStream out, byte[] body) throws IOException {

        markPoll();

        String clean;

        // Written out again from what was parsed, never passed on as it came,
        // the text goes into the player as script
        try {
            clean = new JSONObject(new String(body, StandardCharsets.UTF_8)).toString();
        } catch (JSONException e) {

            send(out, 400, "application/json", bytes("{\"ok\":false}"));
            return;
        }

        String answer = Hub.requestLater("__murekaHostShareLine", clean, 10000);

        send(out, 200, "application/json", bytes(answer.isEmpty() ? "{\"ok\":false,\"why\":\"The phone did not answer\"}" : answer));
    }

    // A new cover for a song from a web view, the picture and the square
    // chosen in it. The player uploads it to Mureka and answers whether it
    // went, which takes a few seconds
    private void setCover(OutputStream out, String query, byte[] body) throws IOException {

        markPoll();

        String id = param(query, "id");
        String type = param(query, "type");

        // A playlist's cover instead of a song's, by the playlist's id
        String playlist = param(query, "playlist");

        if ((id.isEmpty() && playlist.isEmpty()) || body.length == 0) {

            send(out, 400, "application/json", bytes("{\"ok\":false,\"why\":\"No picture\"}"));
            return;
        }

        JSONObject ask = new JSONObject();

        try {

            ask.put("id", id);
            ask.put("playlist", playlist.length() <= 40 ? playlist : "");
            ask.put("type", type.startsWith("image/") && type.length() < 40 ? type : "image/jpeg");

            for (String k : new String[] { "x", "y", "s", "w", "h" }) {
                ask.put(k, longNumber(param(query, k), 0));
            }

            ask.put("data", java.util.Base64.getEncoder().encodeToString(body));
        } catch (JSONException e) {

            send(out, 400, "application/json", bytes("{\"ok\":false}"));
            return;
        }

        Hub.note("Command", "From a web view: a new cover for " + (playlist.isEmpty() ? id : "playlist " + playlist)
            + ", " + (body.length / 1024) + " kB");

        String answer = Hub.requestLater("__murekaHostSetCover", ask.toString(), 90000);

        send(out, 200, "application/json", bytes(answer.isEmpty() ? "{\"ok\":false,\"why\":\"The phone did not answer\"}" : answer));
    }

    // A request about making songs from a web view: a list to choose from,
    // Mureka's writing help, a change to the form or the songs made. Mureka
    // can take a while, getting a song ready to remix most of all
    private void createAsk(OutputStream out, byte[] body) throws IOException {

        markPoll();

        String clean;

        // Written out again from what was parsed, never passed on as it came,
        // the text goes into the player as script
        try {
            clean = new JSONObject(new String(body, StandardCharsets.UTF_8)).toString();
        } catch (JSONException e) {

            send(out, 400, "application/json", bytes("{\"ok\":false}"));
            return;
        }

        String answer = Hub.requestLater("__murekaHostCreate", clean, 240000);

        send(out, 200, "application/json", bytes(answer.isEmpty() ? "{\"ok\":false,\"why\":\"The phone did not answer\"}" : answer));
    }

    // A song file from a web view, which the player uploads to Mureka and
    // makes ready to remix. Uploading and Mureka's reading take minutes at
    // most
    private void createUpload(OutputStream out, String query, byte[] body) throws IOException {

        markPoll();

        if (body.length == 0) {

            send(out, 400, "application/json", bytes("{\"ok\":false,\"why\":\"No song\"}"));
            return;
        }

        String name = param(query, "name");
        String type = param(query, "type");
        JSONObject ask = new JSONObject();

        try {

            ask.put("name", name.length() <= 200 ? name : name.substring(0, 200));
            ask.put("type", type.startsWith("audio/") && type.length() < 40 ? type : "audio/mpeg");
            ask.put("data", java.util.Base64.getEncoder().encodeToString(body));

            // Uploaded only, the browser has the part chosen next
            ask.put("pick", "1".equals(param(query, "pick")));
        } catch (JSONException e) {

            send(out, 400, "application/json", bytes("{\"ok\":false}"));
            return;
        }

        Hub.note("Command", "From a web view: a song to remix, " + (body.length / 1024) + " kB");

        String answer = Hub.requestLater("__murekaHostCreateUpload", ask.toString(), 600000);

        send(out, 200, "application/json", bytes(answer.isEmpty() ? "{\"ok\":false,\"why\":\"The phone did not answer\"}" : answer));
    }

    // A browser signing in with the password. Right, it gets its key in a
    // cookie only this server sees. Wrong, it is told how long to wait
    // before the next try, if at all
    private void signIn(OutputStream out, byte[] body, String who) throws IOException {

        if (!WebLogin.on(context)) {

            send(out, 200, "application/json", bytes("{\"ok\":true}"));
            return;
        }

        String password = "";

        try {
            password = new JSONObject(new String(body, StandardCharsets.UTF_8)).optString("password", "");
        } catch (JSONException e) {
            password = "";
        }

        long wait = WebLogin.waitSeconds(who);

        if (wait > 0) {

            send(out, 429, "application/json", bytes("{\"wait\":" + wait + "}"));
            return;
        }

        String key = WebLogin.signIn(context, password, who);

        if (key == null) {

            send(out, 401, "application/json", bytes("{\"wrong\":true,\"wait\":" + WebLogin.waitSeconds(who) + "}"));
            return;
        }

        sendCookie(out, "{\"ok\":true}", key);
    }

    // The device a request came from, to count its wrong passwords. An IPv6
    // device can make up new addresses at will inside its network, so there
    // the first half of the address, the network, is what is counted
    private static String who(Socket c) {

        InetAddress a = c.getInetAddress() == null ? null : plainV4(c.getInetAddress());

        if (a instanceof Inet6Address) {

            byte[] b = a.getAddress();
            StringBuilder sb = new StringBuilder("v6:");

            for (int i = 0; i < 8; i++) {
                sb.append(String.format(Locale.ROOT, "%02x", b[i] & 0xff));
            }

            return sb.toString();
        }

        return a == null ? "" : a.getHostAddress();
    }

    private static String field(byte[] body, String name) {

        try {
            return new JSONObject(new String(body, StandardCharsets.UTF_8)).optString(name, "");
        } catch (JSONException e) {
            return "";
        }
    }

    // One of the addresses to play from, see the route. ?mode=after plays
    // it after the playing song rather than at once. Done, and whatever
    // opened it, the car's browser say, sent on to the web view's own page,
    // which shows the player's answer as a toast: the address only starts
    // something, the page is what is shown
    private void playAddress(OutputStream out, String what, String mode) throws IOException {

        String w = what.trim().toLowerCase(Locale.ROOT);
        JSONObject ask = new JSONObject();

        try {

            String m = mode == null ? "" : mode.trim().toLowerCase(Locale.ROOT);

            ask.put("mode", "after".equals(m) || "next".equals(m) ? "after" : "now");

            if ("next-new".equals(w) || "latest".equals(w)) {
                ask.put("what", w);
            } else if (w.matches("[0-9]{1,30}")) {

                ask.put("what", "feed");
                ask.put("id", w);
            } else {

                toPage(out, "Not an address to play from: /play/next-new, /play/latest or /play/<feed id>", false);
                return;
            }
        } catch (JSONException e) {

            toPage(out, "Could not ask the player", false);
            return;
        }

        String json = Hub.request("__murekaHostPlayAsked", ask.toString(), 4000);
        String said = "The player did not answer";
        boolean ok = false;

        if (json != null && !json.isEmpty()) {

            try {

                JSONObject r = new JSONObject(json);

                ok = r.optBoolean("ok", false);
                said = r.optString("said", ok ? "OK" : "Not done");
            } catch (JSONException e) {
                said = "The player's answer could not be read";
            }
        }

        toPage(out, said, ok);
    }

    // On to the web view's own page, the words for its toast along, so a
    // reload there does not do it again
    private static void toPage(OutputStream out, String said, boolean ok) throws IOException {

        String where = "/?said=" + java.net.URLEncoder.encode(said, "UTF-8") + (ok ? "" : "&bad=1");
        String head = "HTTP/1.1 303 See Other\r\nLocation: " + where + "\r\n"
            + "Content-Length: 0\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";

        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    // A certificate brought in, as PEM or as PKCS #12, or the one kept taken
    // away. With a password set the current one has to be right, as for
    // changing it, the app's own screen excepted. The https socket opens
    // again with it
    private void changeTls(OutputStream out, byte[] body, String who, boolean appScreen) throws IOException {

        if (WebLogin.on(context) && !appScreen && !WebLogin.check(context, field(body, "current"), who)) {

            send(out, 403, "application/json", bytes("{\"wrong\":true,\"wait\":" + WebLogin.waitSeconds(who) + "}"));
            return;
        }

        try {

            JSONObject req = new JSONObject(new String(body, StandardCharsets.UTF_8));

            if (req.has("csr")) {

                // A signing request for these names, with the phone's own key
                java.util.List<String> names = new java.util.ArrayList<>();

                for (String n : req.optString("csr", "").split("[,\\s]+")) {
                    names.add(n);
                }

                TlsKeys.makeRequest(context, names, req.optBoolean("newKey", false));
                send(out, 200, "application/json", bytes(TlsKeys.info(context, TLS_PORT).toString()));
                return;
            }

            if (req.has("fetchUrl") || req.optBoolean("fetchNow", false)) {

                // Where the signed certificate is fetched from, looked for at once
                if (req.has("fetchUrl")) {
                    TlsFetch.setUrl(context, req.optString("fetchUrl", ""));
                }

                if (TlsFetch.fetch(context)) {
                    restartTls();
                }

                send(out, 200, "application/json", bytes(TlsKeys.info(context, TLS_PORT).toString()));
                return;
            }

            if (req.optBoolean("remove", false)) {
                TlsKeys.remove(context);
            } else if (!req.optString("p12", "").isEmpty()) {
                TlsKeys.importP12(context, android.util.Base64.decode(req.optString("p12", ""), android.util.Base64.DEFAULT),
                    req.optString("pass", "").toCharArray());
            } else {
                TlsKeys.importPem(context, req.optString("cert", ""), req.optString("key", ""));
            }
        } catch (JSONException | IllegalArgumentException | java.security.GeneralSecurityException | IOException e) {

            JSONObject err = new JSONObject();

            try {
                err.put("error", String.valueOf(e.getMessage()));
            } catch (JSONException ignored) {
                // Told without words
            }

            send(out, 400, "application/json", bytes(err.toString()));
            return;
        }

        restartTls();
        send(out, 200, "application/json", bytes(TlsKeys.info(context, TLS_PORT).toString()));
    }

    // A new password. With one set already, the current one has to be right,
    // the app's own screen excepted. The browser setting it stays signed in
    private void changePassword(OutputStream out, byte[] body, String who, boolean appScreen) throws IOException {

        String password = field(body, "password");

        if (WebLogin.on(context) && !appScreen && !WebLogin.check(context, field(body, "current"), who)) {

            send(out, 403, "application/json", bytes("{\"wrong\":true,\"wait\":" + WebLogin.waitSeconds(who) + "}"));
            return;
        }

        if (!WebLogin.setPassword(context, password)) {

            send(out, 400, "application/json", bytes("{\"short\":true}"));
            return;
        }

        sendCookie(out, "{\"ok\":true}", WebLogin.newKey(context));
    }

    // No password any more, which needs the current one, the app's own
    // screen excepted
    private void removePassword(OutputStream out, byte[] body, String who, boolean appScreen) throws IOException {

        if (WebLogin.on(context) && !appScreen && !WebLogin.check(context, field(body, "current"), who)) {

            send(out, 403, "application/json", bytes("{\"wrong\":true,\"wait\":" + WebLogin.waitSeconds(who) + "}"));
            return;
        }

        WebLogin.clear(context);
        sendCookie(out, "{\"ok\":true}", "");
    }

    // An answer that sets the sign in cookie, or clears it when the key is
    // empty. Not readable by the page's scripts and never sent along from
    // another website
    private static void sendCookie(OutputStream out, String json, String key) throws IOException {

        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        String cookie = WebLogin.COOKIE + "=" + key + "; Path=/; HttpOnly; SameSite=Strict; Max-Age="
            + (key.isEmpty() ? "0" : "31536000");

        String head = String.format(Locale.ROOT,
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: %d\r\n"
            + "Set-Cookie: %s\r\n"
            + "Cache-Control: no-store\r\nX-Frame-Options: DENY\r\n"
            + "Content-Security-Policy: frame-ancestors 'none'\r\nX-Content-Type-Options: nosniff\r\n"
            + "Connection: close\r\n\r\n",
            body.length, cookie);

        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    // The policy for the web view page. Its one script is named by its
    // hash, so a script brought in some other way, by a song title shown
    // wrongly say, does not run. Styles stay inline, since the page makes
    // its own. Covers, songs and the check of the network may come from
    // Mureka's hosts over https, anything else only from the player itself.
    // Null when the page has not exactly one script
    static String pagePolicy(byte[] html) {

        if (html == null) {
            return null;
        }

        String text = new String(html, StandardCharsets.UTF_8);
        int open = text.indexOf("<script>");
        int close = text.indexOf("</script>");

        if (open < 0 || close < open || text.indexOf("<script", open + 1) >= 0
            || text.indexOf("</script>", close + 1) >= 0) {
            return null;
        }

        String hash;

        try {

            byte[] script = text.substring(open + "<script>".length(), close).getBytes(StandardCharsets.UTF_8);

            hash = java.util.Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(script));
        } catch (java.security.NoSuchAlgorithmException e) {
            return null;
        }

        String mureka = "https://*.mureka.ai";

        return "default-src 'self'; script-src 'sha256-" + hash + "'; style-src 'self' 'unsafe-inline'; "
            + "img-src 'self' data: blob: " + mureka + "; media-src 'self' data: blob: " + mureka + "; "
            + "connect-src 'self' " + mureka + "; font-src 'self' data:; object-src 'none'; frame-src 'none'; "
            + "worker-src 'self' blob:; base-uri 'none'; form-action 'self'; frame-ancestors 'none'";
    }

    private static void send(OutputStream out, int code, String type, byte[] body) throws IOException {
        send(out, code, type, body, null);
    }

    // With a content security policy of its own, else only that no other
    // page may frame it
    private static void send(OutputStream out, int code, String type, byte[] body, String csp) throws IOException {

        String reason = code == 200 ? "OK" : (code == 404 ? "Not Found" : "Error");

        String head = String.format(Locale.ROOT,
            "HTTP/1.1 %d %s\r\nContent-Type: %s\r\nContent-Length: %d\r\n"
            + "Cache-Control: no-store\r\nX-Frame-Options: DENY\r\n"
            + "Content-Security-Policy: %s\r\nX-Content-Type-Options: nosniff\r\n"
            + "Connection: close\r\n\r\n",
            code, reason, headerValue(type, "application/octet-stream"), body.length,
            csp != null ? csp : "frame-ancestors 'none'");

        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    // One header line, without the line break. Null at the end of the stream
    private static String readLine(InputStream in) throws IOException {

        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;

        while ((b = in.read()) != -1) {

            if (b == '\n') {
                break;
            }

            if (b != '\r') {
                buf.write(b);
            }

            if (buf.size() > 8192) {
                throw new IOException("Header too long");
            }
        }

        if (b == -1 && buf.size() == 0) {
            return null;
        }

        return buf.toString(StandardCharsets.ISO_8859_1.name());
    }

    // The body as it arrives, never more than it says it has, and grown as
    // the bytes come, so a request claiming a large body without sending it
    // takes no memory. Given up once the time is over
    private static byte[] readBody(InputStream in, int length, long until) throws IOException {

        if (length <= 0) {
            return new byte[0];
        }

        ByteArrayOutputStream body = new ByteArrayOutputStream(Math.min(length, 65536));
        byte[] buf = new byte[65536];
        int got = 0;

        while (got < length) {

            if (System.currentTimeMillis() > until) {
                throw new IOException("Body too slow");
            }

            int n = in.read(buf, 0, Math.min(buf.length, length - got));

            if (n < 0) {
                break;
            }

            body.write(buf, 0, n);
            got += n;
        }

        return body.toByteArray();
    }

    // An address with everything outside plain printable ASCII written as
    // escapes, spaces and line breaks among them. Escapes already in it
    // stay as they are
    private static String asciiUrl(String url) {

        if (url == null) {
            return null;
        }

        StringBuilder sb = new StringBuilder();

        for (byte b : url.getBytes(StandardCharsets.UTF_8)) {

            int v = b & 0xff;

            if (v > 0x20 && v < 0x7f) {
                sb.append((char) v);
            } else {
                sb.append('%').append(String.format(Locale.ROOT, "%02X", v));
            }
        }

        return sb.toString();
    }

    // A value safe to put in a header: printable ASCII only, so nothing in
    // it can end the line and start a header of its own. Anything else
    // gives the fallback
    static String headerValue(String value, String fallback) {

        if (value == null || value.isEmpty()) {
            return fallback;
        }

        for (int i = 0; i < value.length(); i++) {

            char ch = value.charAt(i);

            if (ch < 0x20 || ch > 0x7e) {
                return fallback;
            }
        }

        return value;
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private byte[] readAsset(String name) {

        try (InputStream in = context.getAssets().open(name)) {
            return Io.readAll(in, Integer.MAX_VALUE);
        } catch (IOException e) {
            return null;
        }
    }

    // The addresses other devices can open the page on, each with the
    // network it is on, the hotspot, a Wi-Fi or USB tethering, and whether
    // the settings let that network in. IPv4 only, never the mobile data
    // side or the VPN
    JSONArray describeAddresses(int port) {

        refreshInterfaces();

        JSONArray out = new JSONArray();
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        boolean allowWifi = "1".equals(prefs.getString(WebViewSettings.ALLOW_WIFI, "1"));
        boolean allowHotspot = "1".equals(prefs.getString(WebViewSettings.ALLOW_HOTSPOT, "1"));

        try {

            java.util.Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();

            if (all == null) {
                return out;
            }

            for (NetworkInterface ni : Collections.list(all)) {

                String name = ni.getName() == null ? "" : ni.getName();

                if (!usable(ni) || isCell(name)) {
                    continue;
                }

                boolean wifi = wifiInterfaces.contains(name);
                boolean usb = name.startsWith("rndis") || name.startsWith("usb") || name.startsWith("ncm");
                String net = wifi ? "Wi-Fi" : (usb ? "USB" : "Hotspot");

                for (InetAddress a : Collections.list(ni.getInetAddresses())) {

                    if (!(a instanceof Inet4Address) || a.isLinkLocalAddress()) {
                        continue;
                    }

                    JSONObject o = new JSONObject();

                    o.put("url", "http://" + a.getHostAddress() + ":" + port);
                    o.put("net", net);
                    o.put("allowed", wifi ? allowWifi : allowHotspot);
                    out.put(o);
                }
            }

            addVpnAddresses(out, port, "1".equals(prefs.getString(WebViewSettings.ALLOW_VPN, "0")));
        } catch (IOException | JSONException e) {
            // What was found so far
        }

        return out;
    }

    // The phone's own address in a VPN it is on, WireGuard's for one, which
    // devices at the other end of the tunnel open the page on. Only private
    // ones, as only those are let in, and never the public address, which
    // About lists by itself
    private static void addVpnAddresses(JSONArray out, int port, boolean allowVpn) throws IOException, JSONException {

        String publicAddr = CarVpn.publicAddress();
        java.util.Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();

        if (all == null) {
            return;
        }

        for (NetworkInterface ni : Collections.list(all)) {

            String name = ni.getName() == null ? "" : ni.getName();

            if (!ni.isUp() || !vpnInterface(name)) {
                continue;
            }

            for (InetAddress a : Collections.list(ni.getInetAddresses())) {

                if (!privateAddress(a) || a.getHostAddress().equals(publicAddr)) {
                    continue;
                }

                JSONObject o = new JSONObject();

                o.put("url", "http://" + a.getHostAddress() + ":" + port);
                o.put("net", "VPN");
                o.put("allowed", allowVpn);
                out.put(o);
            }
        }
    }

    // The addresses other devices can reach the page on, on the hotspot or
    // on a Wi-Fi. IPv4 only, never the mobile data side or the VPN
    static List<String> addresses(int port) {

        List<String> out = new ArrayList<>();

        try {

            java.util.Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();

            if (all == null) {
                return out;
            }

            for (NetworkInterface ni : Collections.list(all)) {

                if (!usable(ni)) {
                    continue;
                }

                for (InetAddress a : Collections.list(ni.getInetAddresses())) {

                    if (a instanceof Inet4Address && !a.isLinkLocalAddress()) {
                        out.add("http://" + a.getHostAddress() + ":" + port);
                    }
                }
            }
        } catch (IOException e) {
            // No interfaces to list
        }

        return out;
    }
}
