/*
 * Mureka Player - load and play all Mureka songs of an account
 * Android host, the player in a car with Android Auto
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

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.media.browse.MediaBrowser;
import android.media.MediaDescription;
import android.media.session.MediaSession;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.service.media.MediaBrowserService;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.json.JSONArray;
import org.json.JSONObject;

// What Android Auto connects to: the lists it shows, songs, playlists, the
// liked songs and more to browse, the queue and genres among them, and the media session it plays and pauses
// with, which is PlayerService's own. Android Auto draws the screen itself.
//
// Only Android Auto and Google's assistant are answered. Android's Bluetooth
// asks every app with such a service for its lists too, to hand them to a
// car over Bluetooth, and is turned down, so a car on Bluetooth alone gets
// the song and its cover just as without this service
public class AutoService extends MediaBrowserService implements Hub.Listener {

    private static final List<String> TRUSTED = Arrays.asList(
        "com.google.android.projection.gearhead", "com.google.android.googlequicksearchbox");

    private static final String ROOT = "root";

    // The tabs, the most a car shows, in order: the list's name, what it is
    // called and its icon
    private static final String[] TABS = { "songs", "playlists", "liked", "more" };
    private static final String[] TAB_NAMES = { "Songs", "Playlists", "Liked", "Browse" };
    private static final int[] TAB_ICONS = {
        R.drawable.ic_note, R.drawable.ic_auto_playlists, R.drawable.ic_auto_heart, R.drawable.ic_auto_browse
    };

    // Android Auto's own names for how a list is drawn, as the
    // androidx.media library has them: rows, or a grid of covers
    private static final String STYLE_ON = "android.media.browse.CONTENT_STYLE_SUPPORTED";
    private static final String STYLE_PLAY = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT";
    private static final String STYLE_BROWSE = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT";
    private static final String ROOT_LIMIT = "androidx.media.MediaBrowserCompat.Extras.KEY_ROOT_CHILDREN_LIMIT";
    private static final int ROWS = 1;
    private static final int GRID = 2;

    // A list on the screen is read again at most this often, since it goes
    // back to its top then
    private static final long QUEUE_EVERY_MS = 5000;
    private static final long LIST_EVERY_MS = 60000;

    // How long to look for the player to have started, for a list that was
    // shown as it was kept
    private static final long START_LOOK_MS = 60000;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORK = Executors.newFixedThreadPool(4);

    private static AutoService self;
    private static MediaSession.Token token;

    private boolean bound = false;
    private MediaSession.Token given = null;
    private int tabs = TABS.length;

    // The lists shown, each with what it went by then and when
    private final Map<String, String> shown = new HashMap<>();
    private final Map<String, Long> shownAt = new HashMap<>();

    // Keeps PlayerService, and with it the media session, for as long as
    // the car is connected
    private final ServiceConnection link = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            AutoCar.look(AutoService.this);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            // In the same process, gone only together with this
        }
    };

    // ---- From PlayerService, on the main thread

    // The media session there is, handed to whoever waits for it
    static void session(MediaSession.Token t) {

        token = t;

        if (self != null && self.bound) {
            self.giveToken();
        }
    }

    // The media session ended with its service
    static void sessionEnded() {
        token = null;
    }

    // Quit from the notification: the player's service is let go, or it
    // would live on for as long as a car is connected
    static void quit() {

        if (self != null) {
            self.unlink();
        }
    }

    // ---- The service

    @Override
    public void onCreate() {

        super.onCreate();
        self = this;
        Hub.addListener(this);
    }

    @Override
    public void onDestroy() {

        Hub.removeListener(this);
        unlink();

        if (self == this) {
            self = null;
        }

        super.onDestroy();
    }

    private void link() {

        if (bound) {
            return;
        }

        try {
            bound = bindService(new Intent(this, PlayerService.class), link, Context.BIND_AUTO_CREATE);
        } catch (RuntimeException e) {
            Hub.note("Auto", "the player's service could not be reached, " + e.getMessage());
        }
    }

    private void unlink() {

        if (!bound) {
            return;
        }

        bound = false;

        try {
            unbindService(link);
        } catch (RuntimeException e) {
            // Let go already
        }
    }

    // Only the first one is taken, by Android's own rule
    private void giveToken() {

        if (given != null || token == null) {
            return;
        }

        given = token;
        setSessionToken(token);
    }

    // Whether an app may read the lists and the covers: Android Auto or the
    // assistant, as they came with the device, or this app itself. The name
    // alone could be taken by any app where they are not installed
    static boolean trusted(Context c, String pkg, int uid) {

        if (uid == Process.myUid()) {
            return true;
        }

        if (pkg == null || !TRUSTED.contains(pkg)) {
            return false;
        }

        PackageManager pm = c.getPackageManager();
        String[] own = pm.getPackagesForUid(uid);

        if (own == null || !Arrays.asList(own).contains(pkg)) {
            return false;
        }

        try {

            int flags = pm.getApplicationInfo(pkg, 0).flags;

            return (flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    @Override
    public BrowserRoot onGetRoot(String client, int uid, Bundle hints) {

        if (!trusted(this, client, uid)) {

            Hub.note("Auto", "the lists asked for by " + client + ", not given");
            return null;
        }

        // Its session ended with a quit, and Android takes no other one
        // from the same service. Turned down, the car lets go of it and
        // gets a fresh one the next time
        if (given != null && given != token) {

            Hub.note("Auto", "asked by " + client + " after the app was quit, a new connection is needed");
            return null;
        }

        Hub.note("Auto", "connected to by " + client);
        tabs = hints == null ? TABS.length : Math.max(1, Math.min(TABS.length, hints.getInt(ROOT_LIMIT, TABS.length)));

        // The answer goes out once the session is there, which the player's
        // service makes as it starts
        link();
        giveToken();
        AutoCar.look(this);

        Bundle extras = new Bundle();

        extras.putBoolean(STYLE_ON, true);
        extras.putInt(STYLE_PLAY, ROWS);
        extras.putInt(STYLE_BROWSE, ROWS);

        return new BrowserRoot(ROOT, extras);
    }

    @Override
    public void onLoadChildren(final String parent, final Result<List<MediaBrowser.MediaItem>> result) {

        if (ROOT.equals(parent)) {

            result.sendResult(tabItems());
            return;
        }

        shown.put(parent, markOf(parent, Hub.state()));
        shownAt.put(parent, System.currentTimeMillis());
        result.detach();
        WORK.execute(() -> {

            final JSONObject got = AutoLists.list(getApplicationContext(), parent);
            final List<MediaBrowser.MediaItem> items = itemsOf(got);

            MAIN.post(() -> {

                result.sendResult(items);
                Hub.note("Auto", "list " + parent + ": " + items.size() + " rows"
                    + (got == null ? ", the player did not answer" : got.optBoolean("old", false) ? ", as kept from before" : ""));

                if (got == null || got.optBoolean("old", false)) {
                    againOnceStarted(parent, System.currentTimeMillis() + START_LOOK_MS);
                }
            });
        });
    }

    // A list shown as it was kept, or not at all, is asked for again once
    // the player runs
    private void againOnceStarted(final String parent, final long until) {

        if (self != this || System.currentTimeMillis() > until) {
            return;
        }

        if (Hub.running()) {

            notifyChildrenChanged(parent);
            return;
        }

        MAIN.postDelayed(() -> againOnceStarted(parent, until), 1000);
    }

    private List<MediaBrowser.MediaItem> tabItems() {

        List<MediaBrowser.MediaItem> out = new ArrayList<>();

        for (int i = 0; i < tabs; i++) {

            MediaDescription.Builder d = new MediaDescription.Builder()
                .setMediaId(TABS[i])
                .setTitle(TAB_NAMES[i])
                .setIconUri(Uri.parse("android.resource://" + getPackageName() + "/drawable/"
                    + getResources().getResourceEntryName(TAB_ICONS[i])));

            if ("playlists".equals(TABS[i])) {

                Bundle grid = new Bundle();

                grid.putInt(STYLE_BROWSE, GRID);
                d.setExtras(grid);
            }

            out.add(new MediaBrowser.MediaItem(d.build(), MediaBrowser.MediaItem.FLAG_BROWSABLE));
        }

        return out;
    }

    // The player's answer as Android's rows. An empty list has one row that
    // says why
    private List<MediaBrowser.MediaItem> itemsOf(JSONObject got) {

        List<MediaBrowser.MediaItem> out = new ArrayList<>();
        JSONArray rows = got == null ? null : got.optJSONArray("items");

        for (int i = 0; rows != null && i < rows.length(); i++) {

            JSONObject o = rows.optJSONObject(i);
            String id = o == null ? "" : o.optString("id", "");

            if (id.isEmpty()) {
                continue;
            }

            MediaDescription.Builder d = new MediaDescription.Builder()
                .setMediaId(id)
                .setTitle(o.optString("title", ""))
                .setSubtitle(o.optString("sub", ""));
            Uri cover = AutoCovers.uriOf(this, o.optString("cover", ""));

            if (cover != null) {
                d.setIconUri(cover);
            }

            out.add(new MediaBrowser.MediaItem(d.build(), o.optBoolean("browse", false)
                ? MediaBrowser.MediaItem.FLAG_BROWSABLE : MediaBrowser.MediaItem.FLAG_PLAYABLE));
        }

        if (out.isEmpty()) {

            String why = got == null ? "The player is starting, try again in a moment" : got.optString("note", "");

            out.add(new MediaBrowser.MediaItem(new MediaDescription.Builder()
                .setMediaId(PlayerService.AUTO_NOTHING)
                .setTitle(why.isEmpty() ? "No songs here" : why)
                .build(), MediaBrowser.MediaItem.FLAG_PLAYABLE));
        }

        return out;
    }

    // ---- The lists kept fresh

    // What a list goes by, as the player's state tells it
    private static String markOf(String list, JSONObject s) {

        if ("queue".equals(list)) {
            return s.optString("queueSig", "");
        }

        if ("playlists".equals(list)) {

            JSONArray all = s.optJSONArray("playlistsAll");

            return s.optBoolean("playlistsRead", false) + "|" + (all == null ? 0 : all.length());
        }

        return s.optString("listSig", "") + ("liked".equals(list) ? "|" + s.optString("id", "") + s.optBoolean("liked", false) : "");
    }

    @Override
    public void onState(JSONObject s) {

        if (!AutoCar.connected()) {
            return;
        }

        long now = System.currentTimeMillis();

        for (Map.Entry<String, String> e : shown.entrySet()) {

            String list = e.getKey();
            String mark = markOf(list, s);
            Long at = shownAt.get(list);
            long every = "queue".equals(list) ? QUEUE_EVERY_MS : LIST_EVERY_MS;

            if (mark.equals(e.getValue()) || (at != null && now - at < every)) {
                continue;
            }

            e.setValue(mark);
            shownAt.put(list, now);
            notifyChildrenChanged(list);
        }
    }
}
