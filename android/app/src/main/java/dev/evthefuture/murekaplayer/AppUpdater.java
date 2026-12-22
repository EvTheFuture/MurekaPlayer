/*
 * Mureka Player - load and play all Mureka songs of an account
 * Android host, finds, downloads, checks and installs new versions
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

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.InstallSourceInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import androidx.core.content.FileProvider;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

// New versions of the app from one of three channels: stable from the
// GitHub releases, rc and devel from manifests on valitron.se. Checked on
// a background thread. A test build downloads it into the app's cache,
// checks its size and SHA-256 against the manifest, its package, version
// and signing key against the app installed, and hands it to Android's
// installer, which asks. A release has no leave to install apps, see
// src/installer/AndroidManifest.xml, and opens the APK in the browser.
// Where it stands is told to the player for the About page
final class AppUpdater {

    static final String STABLE = "stable";
    static final String RC = "rc";
    static final String DEVEL = "devel";

    // Stable: a manifest of a fixed name on the latest release, which no
    // rate limit applies to, else the release as GitHub's API tells it
    private static final String LATEST_JSON =
        "https://github.com/EvTheFuture/MurekaPlayer/releases/latest/download/latest.json";
    private static final String LATEST_API =
        "https://api.github.com/repos/EvTheFuture/MurekaPlayer/releases/latest";
    private static final String RC_JSON = "https://www.valitron.se/murekaplayer/rc.json";
    private static final String DEVEL_JSON = "https://www.valitron.se/murekaplayer/devel.json";

    // The published APKs' names, which F-Droid depends on, and a checksum
    private static final Pattern APK_NAME = Pattern.compile("mureka-player-[0-9][0-9.]*\\.apk");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    // The only hosts an APK may come from, its redirects included
    private static final List<String> APK_HOSTS = Arrays.asList(
        "www.valitron.se", "github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com");

    // Looked for by itself at most this often, timeouts and the most a
    // manifest or an APK may be
    private static final long CHECK_EVERY_MS = 6L * 60 * 60 * 1000;
    private static final int CONNECT_MS = 15000;
    private static final int READ_MS = 30000;
    private static final int MANIFEST_MAX = 512 * 1024;
    private static final long APK_MAX = 200L * 1024 * 1024;

    // The download's folder in the cache, which the FileProvider serves,
    // and its two names: while it comes, and once checked
    static final String DIR = "updates";
    private static final String PART = "update.apk.part";
    private static final String DONE = "update.apk";
    private static final String AUTHORITY_END = ".updateprovider";

    private static final String PREFS = "updater";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORK = Executors.newSingleThreadExecutor();

    // Where it stands: idle, checking, uptodate, available, downloading,
    // verifying, ready, installing or error, with a line of text, the bytes
    // downloaded of the total, and the release found
    private static volatile String phase = "idle";
    private static volatile String message = "";
    private static volatile long bytes = 0;
    private static volatile long total = 0;
    private static volatile boolean downgrade = false;
    private static volatile boolean foundByItself = false;
    private static long toldAt = 0;
    private static boolean scheduled = false;

    private AppUpdater() {
    }

    // One version as a manifest tells it
    static final class Release {

        String channel = "";
        String versionName = "";
        long versionCode = 0;
        String apkUrl = "";
        String sha256 = "";
        long size = 0;
        String publishedAt = "";
        String commit = "";
        String notes = "";

        JSONObject toJson() throws JSONException {

            return new JSONObject()
                .put("channel", channel)
                .put("versionName", versionName)
                .put("versionCode", versionCode)
                .put("apkUrl", apkUrl)
                .put("sha256", sha256)
                .put("size", size)
                .put("publishedAt", publishedAt)
                .put("commit", commit)
                .put("notes", notes);
        }

        static Release fromJson(JSONObject o) {

            Release r = new Release();

            r.channel = o.optString("channel", "");
            r.versionName = o.optString("versionName", "").trim();
            r.versionCode = o.optLong("versionCode", 0);
            r.apkUrl = o.optString("apkUrl", "").trim();
            r.sha256 = o.optString("sha256", "").trim().toLowerCase(Locale.ROOT);
            r.size = o.optLong("size", 0);
            r.publishedAt = o.optString("publishedAt", "");
            r.commit = o.optString("commit", "");
            r.notes = firstLine(o.optString("notes", ""));

            return r;
        }
    }

    // A manifest or an answer that does not hold what it must
    static final class BadManifest extends IOException {

        BadManifest(String why) {
            super(why);
        }
    }

    // An address that answered 404
    private static final class NotFound extends IOException {

        NotFound(String url) {
            super("not found: " + url);
        }
    }

    // ---- The version number and the manifests

    // The version name as one increasing number, the way
    // android/app/build.gradle makes it: 100, 100, 100 and 10000 for the
    // four parts, so 2.0.1.449 becomes 200010449. Anything but digits and
    // dots is left out. -1 for a part too large for its digits or a number
    // past what Android takes
    static long versionCode(String name) {

        String clean = name == null ? "" : name.replaceAll("[^0-9.]", "");
        String[] raw = clean.split("\\.");
        long[] widths = { 100, 100, 100, 10000 };
        long code = 0;
        int at = 0;

        for (int i = 0; i < 4; i++) {

            // Empty parts skipped, as the build's tokenize does
            while (at < raw.length && raw[at].isEmpty()) {
                at++;
            }

            long part = 0;

            if (at < raw.length) {

                try {
                    part = Long.parseLong(raw[at]);
                } catch (NumberFormatException e) {
                    return -1;
                }

                at++;
            }

            if (part >= widths[i]) {
                return -1;
            }

            code = code * widths[i] + part;
        }

        return code > 2100000000L ? -1 : code;
    }

    // A manifest read and checked. channel: the one asked for, which the
    // manifest has to name
    static Release parseManifest(String text, String channel) throws IOException {

        try {

            Release r = Release.fromJson(new JSONObject(text));

            if (!channel.equals(r.channel)) {
                throw new BadManifest("it is for the " + (r.channel.isEmpty() ? "no" : r.channel) + " channel, not " + channel);
            }

            return checked(r);
        } catch (JSONException e) {
            throw new BadManifest("not JSON");
        }
    }

    // What every release must hold, whichever way it came, before anything
    // is downloaded
    static Release checked(Release r) throws IOException {

        if (r.versionName.isEmpty() || r.versionCode <= 0) {
            throw new BadManifest("no versionName or versionCode");
        }

        // The number has to be the one the name makes, as the build has it
        if (versionCode(r.versionName) != r.versionCode) {
            throw new BadManifest("versionCode " + r.versionCode + " is not the one " + r.versionName + " makes");
        }

        if (!apkUrlOk(r.apkUrl)) {
            throw new BadManifest("the APK's address is not https on an allowed host, named mureka-player-*.apk");
        }

        if (!SHA256.matcher(r.sha256).matches()) {
            throw new BadManifest("no SHA-256 of 64 hex digits");
        }

        if (r.size < 0 || r.size > APK_MAX) {
            throw new BadManifest("size " + r.size + " is not taken");
        }

        return r;
    }

    // https, on one of the allowed hosts, ending in the APKs' name
    static boolean apkUrlOk(String url) {

        try {

            URL u = new URL(url);
            String path = u.getPath();
            String last = path.substring(path.lastIndexOf('/') + 1);

            return "https".equals(u.getProtocol()) && hostOk(u.getHost()) && APK_NAME.matcher(last).matches();
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    static boolean hostOk(String host) {
        return host != null && APK_HOSTS.contains(host.toLowerCase(Locale.ROOT));
    }

    // GitHub's latest release as its API tells it, made a release: the tag
    // the version, the APK asset, its SHA-256 from the asset's digest or
    // from the .sha256 asset next to it
    static Release fromGitHub(String text) throws IOException {

        JSONObject o;

        try {
            o = new JSONObject(text);
        } catch (JSONException e) {
            throw new BadManifest("GitHub's answer is not JSON");
        }

        Release r = new Release();
        String tag = o.optString("tag_name", "").trim();

        r.channel = STABLE;
        r.versionName = tag.startsWith("v") || tag.startsWith("V") ? tag.substring(1) : tag;
        r.versionCode = versionCode(r.versionName);
        r.publishedAt = o.optString("published_at", "");
        r.notes = firstLine(o.optString("name", ""));

        JSONArray assets = o.optJSONArray("assets");
        JSONObject apk = null;

        for (int i = 0; assets != null && i < assets.length(); i++) {

            JSONObject a = assets.optJSONObject(i);

            if (a != null && APK_NAME.matcher(a.optString("name", "")).matches()) {

                apk = a;
                break;
            }
        }

        if (apk == null) {
            throw new BadManifest("the latest release has no mureka-player-*.apk");
        }

        r.apkUrl = apk.optString("browser_download_url", "");
        r.size = apk.optLong("size", 0);

        String digest = apk.optString("digest", "").trim().toLowerCase(Locale.ROOT);

        if (digest.startsWith("sha256:")) {
            r.sha256 = digest.substring(7);
        }

        // Without a digest, the checksum file next to the APK
        if (r.sha256.isEmpty()) {

            String sumName = apk.optString("name", "") + ".sha256";

            for (int i = 0; assets != null && i < assets.length(); i++) {

                JSONObject a = assets.optJSONObject(i);

                if (a != null && sumName.equals(a.optString("name", ""))) {

                    r.sha256 = sha256Of(fetch(a.optString("browser_download_url", ""), "text/plain, */*"));
                    break;
                }
            }
        }

        return checked(r);
    }

    // The first 64 hex digits in a checksum file, the way sha256sum
    // writes one: the sum, two spaces, the name
    static String sha256Of(String text) {

        Matcher m = Pattern.compile("[0-9a-fA-F]{64}").matcher(text == null ? "" : text);

        return m.find() ? m.group().toLowerCase(Locale.ROOT) : "";
    }

    static String firstLine(String text) {

        String t = text == null ? "" : text.trim();
        int nl = t.indexOf('\n');

        if (nl >= 0) {
            t = t.substring(0, nl).trim();
        }

        return t.length() > 300 ? t.substring(0, 300) : t;
    }

    // ---- Over the network, as TlsFetch does it

    private static HttpURLConnection open(String url, String accept) throws IOException {

        if (!url.startsWith("https://")) {
            throw new IOException("not https: " + url);
        }

        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();

        con.setConnectTimeout(CONNECT_MS);
        con.setReadTimeout(READ_MS);
        con.setInstanceFollowRedirects(true);
        con.setUseCaches(false);

        // Never a manifest from a cache
        con.setRequestProperty("Cache-Control", "no-cache");
        con.setRequestProperty("Pragma", "no-cache");
        con.setRequestProperty("Accept", accept);
        con.setRequestProperty("User-Agent", "MurekaPlayer");

        return con;
    }

    // A text over https. NotFound for a 404
    private static String fetch(String url, String accept) throws IOException {

        HttpURLConnection con = open(url, accept);

        try {

            int code = con.getResponseCode();

            if (code == 404) {
                throw new NotFound(url);
            }

            if (code != 200) {
                throw new IOException("HTTP " + code + " from " + new URL(url).getHost());
            }

            // Followed within https only, checked anyway
            if (!"https".equals(con.getURL().getProtocol())) {
                throw new IOException("led away from https");
            }

            try (InputStream in = con.getInputStream()) {

                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;

                while ((n = in.read(buf)) > 0) {

                    out.write(buf, 0, n);

                    if (out.size() > MANIFEST_MAX) {
                        throw new IOException("answer larger than " + MANIFEST_MAX + " bytes");
                    }
                }

                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            con.disconnect();
        }
    }

    // The latest release on a channel
    static Release latest(String channel) throws IOException {

        if (RC.equals(channel)) {
            return parseManifest(fetch(RC_JSON, "application/json"), RC);
        }

        if (DEVEL.equals(channel)) {
            return parseManifest(fetch(DEVEL_JSON, "application/json"), DEVEL);
        }

        try {
            return parseManifest(fetch(LATEST_JSON, "application/json"), STABLE);
        } catch (NotFound e) {
            return fromGitHub(fetch(LATEST_API, "application/vnd.github+json"));
        }
    }

    // ---- Settings

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String channel(Context c) {

        String ch = prefs(c).getString("channel", STABLE);

        return RC.equals(ch) || DEVEL.equals(ch) ? ch : STABLE;
    }

    static void setChannel(Context c, String channel) {

        String ch = RC.equals(channel) || DEVEL.equals(channel) ? channel : STABLE;

        if (ch.equals(channel(c))) {
            return;
        }

        prefs(c).edit().putString("channel", ch).remove("found").remove("pendingInstall").apply();
        Hub.note("Update", "channel " + ch);
        downgrade = false;
        foundByItself = false;
        to(c, "idle", "Channel " + ch + ", press Check now");
    }

    // On unless the app came from F-Droid, which updates it itself: there
    // off until switched on, Check now works either way
    static boolean autoCheck(Context c) {
        return prefs(c).getBoolean("auto", !fromFdroid(c));
    }

    // The app store that installed the app, empty for adb or a file
    static String installer(Context c) {

        try {

            PackageManager pm = c.getPackageManager();

            if (Build.VERSION.SDK_INT >= 30) {

                InstallSourceInfo info = pm.getInstallSourceInfo(c.getPackageName());
                String name = info.getInstallingPackageName();

                return name == null ? "" : name;
            }

            String name = pm.getInstallerPackageName(c.getPackageName());

            return name == null ? "" : name;
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return "";
        }
    }

    // F-Droid's own client, its privileged extension and its basic client
    // all name themselves org.fdroid
    static boolean fromFdroid(Context c) {
        return installer(c).startsWith("org.fdroid.");
    }

    static void setAuto(Context c, boolean on) {

        prefs(c).edit().putBoolean("auto", on).apply();
        Hub.note("Update", "check for updates automatically " + (on ? "on" : "off"));
        tell(c);
    }

    // Whether this build may ask Android to install an update itself: its
    // manifest names the permission. Android throws when an app without it
    // even asks whether it may
    static boolean installs(Context c) {

        try {

            String[] asked = c.getPackageManager()
                .getPackageInfo(c.getPackageName(), PackageManager.GET_PERMISSIONS).requestedPermissions;

            return asked != null && Arrays.asList(asked).contains(Manifest.permission.REQUEST_INSTALL_PACKAGES);
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return false;
        }
    }

    static long installedCode(Context c) {

        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).getLongVersionCode();
        } catch (PackageManager.NameNotFoundException e) {
            return 0;
        }
    }

    private static String installedName(Context c) {

        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "";
        }
    }

    private static Release found(Context c) {

        String f = prefs(c).getString("found", "");

        if (f.isEmpty()) {
            return null;
        }

        try {
            return Release.fromJson(new JSONObject(f));
        } catch (JSONException e) {
            return null;
        }
    }

    // ---- Where it stands

    // Where it stands, for the About page
    static String state(Context c) {

        JSONObject o = new JSONObject();

        try {

            Release r = found(c);

            o.put("phase", phase);
            o.put("message", message);
            o.put("channel", channel(c));
            o.put("auto", autoCheck(c));
            o.put("fdroid", fromFdroid(c));
            o.put("installed", installedName(c));
            o.put("installedCode", installedCode(c));
            o.put("bytes", bytes);
            o.put("total", total);
            o.put("percent", total > 0 ? (int) Math.min(100, bytes * 100 / total) : -1);
            o.put("downgrade", downgrade);
            o.put("byItself", foundByItself);
            o.put("installs", installs(c));
            o.put("lastCheck", prefs(c).getLong("lastCheck", 0));

            // Only a version newer than the one installed is offered
            if (r != null && r.versionCode > installedCode(c)) {
                o.put("release", r.toJson());
            }
        } catch (JSONException e) {
            Hub.note("Update", "the state could not be told, " + e.getMessage());
        }

        return o.toString();
    }

    // A new phase, told to the player and the log
    private static void to(Context c, String newPhase, String text) {

        phase = newPhase;
        message = text;

        if (!"downloading".equals(newPhase)) {
            Hub.note("Update", newPhase + (text.isEmpty() ? "" : ", " + text));
        }

        tell(c);
    }

    // Where it stands, pushed to the player; while downloading at most
    // four times a second
    private static void tell(Context c) {

        long now = System.currentTimeMillis();

        if ("downloading".equals(phase) && now - toldAt < 250) {
            return;
        }

        toldAt = now;

        try {
            Hub.command("updateState", new JSONObject(state(c.getApplicationContext())));
        } catch (JSONException e) {
            Hub.note("Update", "the state could not be sent, " + e.getMessage());
        }
    }

    private static boolean busy() {

        return "checking".equals(phase) || "downloading".equals(phase) || "verifying".equals(phase);
    }

    // ---- Checking

    // Once the app runs: old downloads cleared, an update just made said in
    // the log, and a check now when automatic checks are on and the last
    // one is at least six hours ago, and every six hours after while it
    // runs. Main thread
    static void start(Context c) {

        final Context app = c.getApplicationContext();

        if (scheduled) {
            return;
        }

        scheduled = true;
        WORK.execute(() -> {

            clearDownloads(app);
            afterUpdate(app);
        });
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {

                long last = prefs(app).getLong("lastCheck", 0);

                if (autoCheck(app) && System.currentTimeMillis() - last >= CHECK_EVERY_MS) {
                    check(app, false);
                }

                MAIN.postDelayed(this, CHECK_EVERY_MS);
            }
        }, 30000);
    }

    // After the app was updated: the version it was updated to, now
    // running, said once in the log, and the offer gone
    private static void afterUpdate(Context app) {

        long was = prefs(app).getLong("installing", 0);

        if (was == 0) {
            return;
        }

        prefs(app).edit().remove("installing").remove("found").remove("pendingInstall").apply();
        Hub.note("Update", installedCode(app) >= was ? "now running " + installedName(app) : "the update to " + was + " was not installed");
    }

    // Looks for a newer version on the channel. byHand: from Check now
    static void check(Context c, final boolean byHand) {

        final Context app = c.getApplicationContext();

        if (busy()) {
            return;
        }

        to(app, "checking", "Looking on " + channel(app));
        WORK.execute(() -> {

            try {

                String ch = channel(app);
                Release r = latest(ch);
                long have = installedCode(app);

                prefs(app).edit().putLong("lastCheck", System.currentTimeMillis()).apply();
                downgrade = false;

                if (r.versionCode > have) {

                    prefs(app).edit().putString("found", r.toJson().toString()).apply();
                    foundByItself = !byHand;
                    to(app, "available", r.versionName + " on " + ch + (r.notes.isEmpty() ? "" : ": " + r.notes));
                    return;
                }

                prefs(app).edit().remove("found").apply();
                foundByItself = false;

                // A channel behind the version installed, back on stable
                // after devel say: Android takes no older version over a
                // newer one
                if (r.versionCode < have) {

                    downgrade = true;
                    to(app, "uptodate", "The installed " + installedName(app) + " is newer than " + r.versionName + ", the newest on "
                        + ch + ". Android does not allow downgrades: wait for a newer " + ch
                        + " release, or uninstall the app first to install " + r.versionName + ".");
                    return;
                }

                to(app, "uptodate", "Up to date, " + r.versionName + " is the newest on " + ch);
            } catch (IOException | JSONException | RuntimeException e) {
                to(app, "error", "Could not check: " + e.getMessage());
            }
        });
    }

    // ---- Downloading and installing

    private static File dir(Context c) {
        return new File(c.getCacheDir(), DIR);
    }

    // Every old download gone, on start and before each new one
    private static void clearDownloads(Context c) {

        File[] old = dir(c).listFiles();

        for (int i = 0; old != null && i < old.length; i++) {

            if (!old[i].delete()) {
                Hub.note("Update", "an old download could not be removed");
            }
        }
    }

    // The version found downloaded, checked and handed to Android's
    // installer
    static void downloadAndInstall(Context c) {

        final Context app = c.getApplicationContext();

        if (busy()) {
            return;
        }

        final Release r = found(app);

        if (r == null || r.versionCode <= installedCode(app)) {

            to(app, "error", "No newer version found yet, press Check now");
            return;
        }

        to(app, "downloading", "Downloading " + r.versionName);
        WORK.execute(() -> {

            try {

                File apk = download(app, checked(r));

                to(app, "verifying", "Checking " + r.versionName);
                verify(app, apk, r);
                to(app, "ready", r.versionName + " is downloaded and checked");
                MAIN.post(() -> install(app));
            } catch (IOException | RuntimeException e) {

                clearDownloads(app);
                to(app, "error", "Not installed: " + e.getMessage());
            } finally {
                bytes = 0;
                total = 0;
            }
        });
    }

    // Into cache/updates/update.apk.part, its SHA-256 worked out on the
    // way, its size and sum checked against the manifest, then renamed to
    // update.apk. On a mismatch the file is deleted
    private static File download(Context app, Release r) throws IOException {

        File d = dir(app);

        if (!d.isDirectory() && !d.mkdirs()) {
            throw new IOException("no room for the download");
        }

        clearDownloads(app);

        File part = new File(d, PART);
        File done = new File(d, DONE);
        HttpURLConnection con = open(r.apkUrl, "application/vnd.android.package-archive, application/octet-stream, */*");
        boolean good = false;

        try {

            int code = con.getResponseCode();

            if (code != 200) {
                throw new IOException("HTTP " + code + " for the APK");
            }

            // Its redirects too stay on https and the allowed hosts
            if (!"https".equals(con.getURL().getProtocol()) || !hostOk(con.getURL().getHost())) {
                throw new IOException("the APK was sent from " + con.getURL().getHost() + ", not an allowed host");
            }

            MessageDigest md;

            try {
                md = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IOException("no SHA-256 here");
            }

            total = r.size > 0 ? r.size : Math.max(0, con.getContentLengthLong());
            bytes = 0;

            try (InputStream in = con.getInputStream(); OutputStream out = new FileOutputStream(part)) {

                byte[] buf = new byte[65536];
                int n;

                while ((n = in.read(buf)) > 0) {

                    bytes += n;

                    if (bytes > APK_MAX || (r.size > 0 && bytes > r.size)) {
                        throw new IOException("the APK is larger than the manifest says");
                    }

                    md.update(buf, 0, n);
                    out.write(buf, 0, n);
                    message = "Downloading " + r.versionName;
                    tell(app);
                }
            }

            if (r.size > 0 && bytes != r.size) {
                throw new IOException("the APK is " + bytes + " bytes, the manifest says " + r.size);
            }

            if (!hex(md.digest()).equals(r.sha256)) {
                throw new IOException("the APK's SHA-256 is not the one in the manifest, it was deleted");
            }

            if (!part.renameTo(done)) {
                throw new IOException("the download could not be renamed");
            }

            good = true;
            Hub.note("Update", "downloaded " + r.versionName + ", " + bytes + " bytes, its SHA-256 as in the manifest");

            return done;
        } finally {

            con.disconnect();

            if (!good && part.exists() && !part.delete()) {
                Hub.note("Update", "a broken download could not be removed");
            }
        }
    }

    // The APK is this app, the version the manifest says, newer than the
    // one installed, and signed with the same key, which Android's
    // installer would refuse otherwise with a less clear word
    private static void verify(Context app, File apk, Release r) throws IOException {

        PackageManager pm = app.getPackageManager();
        PackageInfo got = pm.getPackageArchiveInfo(apk.getPath(), PackageManager.GET_SIGNING_CERTIFICATES);

        if (got == null) {
            throw new IOException("the download is not an APK Android can read");
        }

        if (!app.getPackageName().equals(got.packageName)) {
            throw new IOException("the APK is " + got.packageName + ", not this app");
        }

        if (got.getLongVersionCode() != r.versionCode) {
            throw new IOException("the APK is version " + got.getLongVersionCode() + ", the manifest says " + r.versionCode);
        }

        if (got.getLongVersionCode() <= installedCode(app)) {
            throw new IOException("the APK is not newer than the app installed");
        }

        PackageInfo have;

        try {
            have = pm.getPackageInfo(app.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
        } catch (PackageManager.NameNotFoundException e) {
            throw new IOException("the app installed cannot be read");
        }

        Set<String> want = signers(have.signingInfo);

        if (want.isEmpty() || !want.equals(signers(got.signingInfo))) {
            throw new IOException("the APK is signed with another key than the app installed");
        }

        Hub.note("Update", "the APK is " + r.versionName + ", signed with the app's own key");
    }

    // The SHA-256 of each certificate an app is signed with now
    private static Set<String> signers(SigningInfo si) throws IOException {

        Set<String> out = new HashSet<>();

        if (si == null) {
            return out;
        }

        Signature[] sigs;

        if (si.hasMultipleSigners()) {
            sigs = si.getApkContentsSigners();
        } else {

            Signature[] history = si.getSigningCertificateHistory();

            sigs = history == null || history.length == 0 ? new Signature[0] : new Signature[] { history[history.length - 1] };
        }

        try {

            MessageDigest md = MessageDigest.getInstance("SHA-256");

            for (Signature s : sigs) {
                out.add(hex(md.digest(s.toByteArray())));
            }
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("no SHA-256 here");
        }

        return out;
    }

    static String hex(byte[] b) {

        StringBuilder sb = new StringBuilder(b.length * 2);

        for (byte x : b) {
            sb.append(String.format(Locale.ROOT, "%02x", x & 0xff));
        }

        return sb.toString();
    }

    // The checked update.apk to Android's installer. Without leave to
    // install apps, Android's page for it first, and the install again once
    // the app is back in front. Main thread
    static void install(Context c) {

        Context app = c.getApplicationContext();
        File apk = new File(dir(app), DONE);
        Release r = found(app);

        if (!apk.isFile() || r == null) {

            to(app, "error", "Nothing downloaded to install, press Download & install");
            return;
        }

        if (!app.getPackageManager().canRequestPackageInstalls()) {

            prefs(app).edit().putBoolean("pendingInstall", true).apply();
            to(app, "ready", "Allow Mureka Player to install apps, the update goes on when you are back");

            try {
                app.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + app.getPackageName())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (RuntimeException e) {
                to(app, "error", "Android's page to allow installing could not be opened, " + e.getMessage());
            }

            return;
        }

        prefs(app).edit().remove("pendingInstall").putLong("installing", r.versionCode).apply();

        try {

            Uri uri = FileProvider.getUriForFile(app, app.getPackageName() + AUTHORITY_END, apk);
            Intent i = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);

            app.startActivity(i);
            to(app, "installing", "Android's installer asks to update to " + r.versionName);
        } catch (RuntimeException e) {

            prefs(app).edit().remove("installing").apply();
            to(app, "error", "Android's installer could not be opened, " + e.getMessage());
        }
    }

    // The version found opened in the browser, which downloads it. The
    // address is checked as for a download here, and Android takes the APK
    // only when it is signed with the app's own key
    private static void openInBrowser(Context app) {

        Release r = found(app);

        if (r == null || r.versionCode <= installedCode(app)) {

            to(app, "error", "No newer version found yet, press Check now");
            return;
        }

        try {

            checked(r);
            app.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(r.apkUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            to(app, "available", r.versionName + " opened in the browser, open the download there to update");
        } catch (IOException | RuntimeException e) {
            to(app, "error", "Could not open the download: " + e.getMessage());
        }
    }

    // Download & install: the APK already downloaded and checked goes to
    // the installer again, after it was turned down say, else it is
    // downloaded first. A build that cannot install opens it in the browser
    static void installOrDownload(Context c) {

        final Context app = c.getApplicationContext();

        if (!installs(app)) {

            MAIN.post(() -> openInBrowser(app));
            return;
        }

        if (("ready".equals(phase) || "installing".equals(phase)) && new File(dir(app), DONE).isFile()) {

            MAIN.post(() -> install(app));
            return;
        }

        downloadAndInstall(app);
    }

    // The app back in front: an install waiting for leave to install apps
    // goes on, once the leave is given. Back from Android's installer
    // without the update, it can be tried again. Main thread
    static void resume(Context c) {

        Context app = c.getApplicationContext();

        // Nothing waits in a build that cannot install, whatever a test
        // build before it left behind
        if (!installs(app)) {
            return;
        }

        if (!prefs(app).getBoolean("pendingInstall", false)) {

            if ("installing".equals(phase)) {

                prefs(app).edit().remove("installing").apply();
                to(app, "ready", "Not installed yet, press Download & install to open the installer again");
            }

            return;
        }

        if (!app.getPackageManager().canRequestPackageInstalls()) {

            prefs(app).edit().remove("pendingInstall").apply();
            to(app, "ready", "Installing apps is not allowed for Mureka Player, press Download & install to try again");
            return;
        }

        install(app);
    }
}
