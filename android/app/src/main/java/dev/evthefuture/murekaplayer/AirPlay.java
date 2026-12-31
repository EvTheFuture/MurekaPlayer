/*
 * Mureka Player - load and play all Mureka songs of an account
 * Android host, the music on an AirPlay speaker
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
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaDataSource;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

// The music on an AirPlay speaker instead of here. The player goes on
// silently as the clock and says what it plays, the songs are read and
// decoded here and sent, so nothing of the screen or the other sound is
// taken along. One speaker at a time
final class AirPlay {

    private static final String PREFS = "airplay";
    private static final String KEPT = "speakers";
    private static final int MAX_KEPT = 20;
    private static final int DEFAULT_PORT = 5000;
    private static final int FIND_MS = 2500;
    private static final long FIND_AGAIN_MS = 8000;
    private static final long TICK_MS = 10000;
    private static final int PIECE = 256 * 1024;

    // The delay asked of the speaker. Shairport-sync writing to a pipe, as
    // for Snapcast, wants more than a second to ask for lost packets again
    private static final int DELAY_MS = 1500;
    private static final int DELAY_MIN_MS = 500;
    private static final int DELAY_MAX_MS = 2500;

    // What Snapcast holds after that by default
    private static final int SNAPCAST_LATE_MS = 1000;
    private static final int LATE_MAX_MS = 5000;

    // How many presses of a volume button it takes from silence to full,
    // for a speaker without a number of its own
    private static final int STEPS = 50;
    private static final int STEPS_MIN = 5;
    private static final int STEPS_MAX = 100;

    // A speaker known by its key: found on the network, or typed
    private static final class Speaker {

        String key = "";
        String name = "";
        String host = "";
        int port = DEFAULT_PORT;
        int delay = DELAY_MS;
        int late;
        float volume = 50;
        int steps = STEPS;
        boolean typed;
        boolean used;

        // Only while the app runs
        boolean found;
        boolean plain = true;
        boolean password;
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORK = Executors.newSingleThreadExecutor();
    private static final Object LOCK = new Object();
    private static final Map<String, Speaker> SPEAKERS = new LinkedHashMap<>();

    private static Context context;
    private static boolean read;
    private static boolean finding;
    private static long foundAt;
    private static Speaker chosen;
    private static boolean connecting;
    private static int round;
    private static String trouble = "";
    private static volatile AirPlayOut out;

    // The sound profile the player last told, null for none
    private static volatile SoundShape.Want shape;
    private static volatile float level = -1;
    private static volatile int steps = STEPS;
    private static long[] lastCounts = new long[3];

    private static final Runnable TICK = AirPlay::tick;

    private AirPlay() {
    }

    // Whether the music goes to a speaker now
    static boolean on() {
        return out != null;
    }

    // The speaker's volume in percent
    static float volume() {
        return Math.max(0, level);
    }

    private static void prepare(Context c) {

        synchronized (LOCK) {

            if (read || c == null) {
                return;
            }

            context = c.getApplicationContext();
            read = true;

            try {

                JSONArray all = new JSONArray(prefs().getString(KEPT, "[]"));

                for (int i = 0; i < all.length() && i < MAX_KEPT; i++) {

                    JSONObject o = all.getJSONObject(i);
                    Speaker s = new Speaker();

                    s.key = o.getString("key");
                    s.name = o.optString("name", s.key);
                    s.host = o.optString("host", "");
                    s.port = o.optInt("port", DEFAULT_PORT);
                    s.delay = between(o.optInt("delay", DELAY_MS), DELAY_MIN_MS, DELAY_MAX_MS);
                    s.late = between(o.optInt("late", 0), 0, LATE_MAX_MS);
                    s.volume = between(o.optInt("volume", 50), 0, 100);
                    s.steps = between(o.optInt("steps", STEPS), STEPS_MIN, STEPS_MAX);
                    s.typed = o.optBoolean("typed", false);
                    s.used = true;
                    SPEAKERS.put(s.key, s);
                }
            } catch (JSONException e) {
                // What was read before stays
            }
        }
    }

    private static SharedPreferences prefs() {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static double within(double v, double low, double high) {
        return Math.max(low, Math.min(high, v));
    }

    private static int between(int v, int low, int high) {
        return Math.max(low, Math.min(high, v));
    }

    // Those used or typed are kept, the ones only seen are not. With LOCK
    private static void keep() {

        JSONArray all = new JSONArray();

        try {

            for (Speaker s : SPEAKERS.values()) {

                if (!s.used && !s.typed) {
                    continue;
                }

                JSONObject o = new JSONObject();

                o.put("key", s.key);
                o.put("name", s.name);
                o.put("host", s.host);
                o.put("port", s.port);
                o.put("delay", s.delay);
                o.put("late", s.late);
                o.put("volume", Math.round(s.volume));
                o.put("steps", s.steps);
                o.put("typed", s.typed);
                all.put(o);
            }
        } catch (JSONException e) {
            return;
        }

        prefs().edit().putString(KEPT, all.toString()).apply();
    }

    // The speakers and what is going on, as JSON. Looking at them has the
    // network asked again
    static String view(Context c, boolean look) {

        prepare(c);

        JSONObject o = new JSONObject();

        synchronized (LOCK) {

            if (look && !finding && System.currentTimeMillis() - foundAt > FIND_AGAIN_MS) {
                find();
            }

            try {

                o.put("on", out != null);
                o.put("connecting", connecting);
                o.put("finding", finding);
                o.put("trouble", trouble);
                o.put("key", chosen != null ? chosen.key : "");
                o.put("name", chosen != null ? chosen.name : "");

                JSONArray all = new JSONArray();

                for (Speaker s : SPEAKERS.values()) {

                    JSONObject one = new JSONObject();

                    one.put("key", s.key);
                    one.put("name", s.name);
                    one.put("host", s.host + (s.port != DEFAULT_PORT ? ":" + s.port : ""));
                    one.put("on", s == chosen && out != null);
                    one.put("delay", s.delay);
                    one.put("late", s.late);
                    one.put("steps", s.steps);
                    one.put("typed", s.typed);
                    one.put("kept", s.used || s.typed);
                    one.put("found", s.found);
                    one.put("fits", s.plain && !s.password);
                    one.put("password", s.password);
                    all.put(one);
                }

                o.put("speakers", all);
            } catch (JSONException e) {
                return "{}";
            }
        }

        return o.toString();
    }

    // With LOCK
    private static void find() {

        finding = true;

        Thread t = new Thread(() -> {

            List<AirPlayFind.Speaker> all = new ArrayList<>();
            String why = "";

            try {
                all = AirPlayFind.find(FIND_MS);
            } catch (IOException | RuntimeException e) {
                why = String.valueOf(e.getMessage());
            }

            if (!why.isEmpty()) {
                Hub.note("AirPlay", "the network could not be asked for speakers, " + why);
            }

            take(all);
        }, "airplay-find");

        t.setDaemon(true);
        t.start();
    }

    // What the network answered
    private static void take(List<AirPlayFind.Speaker> all) {

        synchronized (LOCK) {

            finding = false;
            foundAt = System.currentTimeMillis();

            for (Speaker s : SPEAKERS.values()) {
                s.found = false;
            }

            boolean changed = false;

            for (AirPlayFind.Speaker f : all) {

                Speaker s = SPEAKERS.get(f.key);

                if (s == null) {

                    s = new Speaker();
                    s.key = f.key;
                    s.late = f.name.toLowerCase(Locale.ROOT).contains("snap") ? SNAPCAST_LATE_MS : 0;
                    SPEAKERS.put(s.key, s);
                    Hub.note("AirPlay", "found " + f.name + " at " + f.host + ":" + f.port
                        + (f.model.isEmpty() ? "" : ", " + f.model) + (f.plain ? "" : ", wants the sound encrypted")
                        + (f.password ? ", wants a password" : ""));
                }

                changed = changed || s.used && (!s.host.equals(f.host) || s.port != f.port || !s.name.equals(f.name));
                s.name = f.name;
                s.host = f.host;
                s.port = f.port;
                s.plain = f.plain;
                s.password = f.password;
                s.found = true;
            }

            // Gone from the network and never used
            SPEAKERS.values().removeIf(s -> !s.found && !s.used && !s.typed && s != chosen);

            if (changed) {
                keep();
            }
        }
    }

    // Something asked for from the player or a web view. The answer is the
    // view as it is then
    static String act(Context c, JSONObject a) {

        prepare(c);

        String what = a.optString("what", "");
        String key = a.optString("key", "");

        if ("use".equals(what)) {
            use(key);
        } else if ("off".equals(what)) {
            off("");
        } else if ("add".equals(what)) {
            add(a.optString("host", ""), a.optString("name", ""));
        } else if ("forget".equals(what)) {
            forget(key);
        } else if ("set".equals(what)) {
            set(key, a);
        }

        return view(c, false);
    }

    private static void use(String key) {

        Speaker s;
        int mine;

        synchronized (LOCK) {

            s = SPEAKERS.get(key);

            if (s == null || s == chosen && (connecting || out != null)) {
                return;
            }

            mine = ++round;
            chosen = s;
            connecting = true;
            trouble = "";
        }

        // Playing at another speaker until now: should this one not answer,
        // the music is not to start here for all to hear
        boolean had = drop();

        WORK.execute(() -> connect(s, mine, had));
    }

    // The speaker before let go of, without a word to the player. Answers
    // whether there was one
    private static boolean drop() {

        AirPlayOut old = out;

        out = null;

        if (old != null) {
            old.close();
        }

        return old != null;
    }

    private static void connect(Speaker s, int mine, boolean had) {

        AirPlayOut made = null;
        String why = "";

        for (int i = 0; i < 2 && made == null; i++) {

            String host;
            int port;
            int delay;

            synchronized (LOCK) {

                if (mine != round) {
                    return;
                }

                host = s.host;
                port = s.port;
                delay = s.delay;
            }

            AirPlayOut o = null;

            try {

                o = new AirPlayOut(owner(mine), InetAddress.getByName(host), port, RaopSession.RATE / 100 * delay / 10);
                o.shape(shape);
                o.open(s.volume);
                made = o;
            } catch (IOException | RuntimeException e) {

                why = String.valueOf(e.getMessage());

                if (o != null) {
                    o.close();
                }
            }

            // It may have got another address since it was last used
            if (made == null && i == 0) {

                if (s.typed) {
                    break;
                }

                try {
                    take(AirPlayFind.find(FIND_MS));
                } catch (IOException | RuntimeException e) {
                    break;
                }

                synchronized (LOCK) {

                    if (s.host.equals(host) && s.port == port) {
                        break;
                    }
                }
            }
        }

        synchronized (LOCK) {

            if (mine != round) {

                if (made != null) {
                    made.close();
                }

                return;
            }

            connecting = false;

            if (made == null) {

                trouble = s.name + " could not be reached, " + why;
                chosen = null;
            } else {

                out = made;
                level = s.volume;
                steps = s.steps;
                s.used = true;
                keep();
            }
        }

        if (made == null) {

            Hub.note("AirPlay", s.name + " at " + s.host + ":" + s.port + " could not be reached, " + why);
            shown();
            tell(false, s.name, s.name + " could not be reached, " + why, had);
            return;
        }

        Hub.note("AirPlay", "connected to " + s.name + " at " + s.host + ":" + s.port + ", " + s.delay + " ms delay, "
            + Math.round(s.volume) + "%");
        lastCounts = new long[3];
        shown();
        made.shape(shape);
        tell(true, s.name, "", false);
        MAIN.removeCallbacks(TICK);
        MAIN.postDelayed(TICK, TICK_MS);
    }

    private static String chosenKey() {

        synchronized (LOCK) {
            return chosen != null ? chosen.key : "";
        }
    }

    // The sound profile for the speaker in use, as JSON: gain, cut, bands,
    // and the compressor's threshold, ratio and knee. {} for none
    static void sound(String json) {

        SoundShape.Want w = null;

        try {

            JSONObject a = new JSONObject(json);

            if (a.length() > 0) {

                JSONArray bands = a.optJSONArray("bands");

                w = new SoundShape.Want();
                w.gain = within(a.optDouble("gain", 0), -40, 12);
                w.cut = within(a.optDouble("cut", 0), 0, 1000);
                w.threshold = within(a.optDouble("threshold", 0), -100, 0);
                w.ratio = within(a.optDouble("ratio", 1), 1, 20);
                w.knee = within(a.optDouble("knee", 0), 0, 40);

                for (int i = 0; i < w.bands.length && bands != null; i++) {
                    w.bands[i] = within(bands.optDouble(i, 0), -12, 12);
                }
            }
        } catch (JSONException e) {
            return;
        }

        shape = w;

        AirPlayOut o = out;

        if (o != null) {
            o.shape(w);
        }
    }

    // The player told where the music goes now
    private static void tell(boolean on, String name, String why, boolean lost) {

        JSONObject o = new JSONObject();

        try {

            o.put("on", on);
            o.put("name", name);
            o.put("key", on ? chosenKey() : "");
            o.put("why", why);
            o.put("lost", lost);
        } catch (JSONException e) {
            return;
        }

        Hub.command("airPlay", o);
    }

    // The volume shown and the buttons follow the speaker, or what they did
    // before it
    private static void shown() {

        Hub.setAirPlay(out != null ? level : -1);
        PlayerService.volumeKeys();
    }

    // Back to the device itself. With a reason it was not asked for
    static void off(String why) {

        String name;

        synchronized (LOCK) {

            if (chosen == null) {
                return;
            }

            round++;
            name = chosen.name;
            chosen = null;
            connecting = false;
            trouble = why;
        }

        drop();
        shown();
        MAIN.removeCallbacks(TICK);
        Hub.note("AirPlay", why.isEmpty() ? "off" : name + " lost, " + why);
        tell(false, name, why.isEmpty() ? "" : name + " is gone, " + why, !why.isEmpty());
    }

    // A speaker the network does not tell of, over a VPN say
    private static void add(String text, String name) {

        String host = text.trim();
        int port = DEFAULT_PORT;
        int cut = host.lastIndexOf(':');

        if (cut > 0 && host.indexOf(':') == cut) {

            try {
                port = Integer.parseInt(host.substring(cut + 1));
            } catch (NumberFormatException e) {
                port = 0;
            }

            host = host.substring(0, cut);
        }

        synchronized (LOCK) {

            if (!host.matches("[A-Za-z0-9.:_-]{1,253}") || port < 1 || port > 65535) {

                trouble = "That is not an address";
                return;
            }

            if (SPEAKERS.size() >= MAX_KEPT) {

                trouble = "There are too many speakers, forget one first";
                return;
            }

            Speaker s = new Speaker();

            s.host = host;
            s.port = port;
            s.key = "typed " + host + ":" + port;
            s.name = name.trim().isEmpty() ? host : name.trim().substring(0, Math.min(60, name.trim().length()));
            s.late = s.name.toLowerCase(Locale.ROOT).contains("snap") ? SNAPCAST_LATE_MS : 0;
            s.typed = true;
            trouble = "";
            SPEAKERS.put(s.key, s);
            keep();
        }
    }

    private static void forget(String key) {

        boolean mine;

        synchronized (LOCK) {
            mine = chosen != null && chosen.key.equals(key);
        }

        if (mine) {
            off("");
        }

        synchronized (LOCK) {

            SPEAKERS.remove(key);
            keep();
        }
    }

    // A speaker's delay, taken at the next connection, and how much later
    // than told it is heard and its volume steps, taken at once
    private static void set(String key, JSONObject a) {

        boolean again = false;

        synchronized (LOCK) {

            Speaker s = SPEAKERS.get(key);

            if (s == null) {
                return;
            }

            if (a.has("late")) {
                s.late = between(a.optInt("late", 0), 0, LATE_MAX_MS);
            }

            if (a.has("steps")) {

                s.steps = between(a.optInt("steps", STEPS), STEPS_MIN, STEPS_MAX);

                if (s == chosen) {
                    steps = s.steps;
                }
            }

            if (a.has("delay")) {

                int delay = between(a.optInt("delay", DELAY_MS), DELAY_MIN_MS, DELAY_MAX_MS);

                again = delay != s.delay && s == chosen && out != null;
                s.delay = delay;
            }

            s.used = true;
            keep();

            if (again) {
                chosen = null;
            }
        }

        if (again) {
            use(key);
        } else {
            shown();
        }
    }

    // Loudness from 0 to 100. Answers whether the speaker has it
    static boolean volume(float pct) {

        AirPlayOut o = out;

        if (o == null) {
            return false;
        }

        float v = Math.max(0, Math.min(100, Math.round(pct)));

        synchronized (LOCK) {

            level = v;

            if (chosen != null) {

                chosen.volume = v;
                keep();
            }
        }

        o.volume(v);
        shown();
        return true;
    }

    // A press of a volume button
    static boolean nudge(int dir) {
        return volume(next(volume(), dir));
    }

    // The level one of the speaker's steps up or down, in whole percents.
    // Between two steps, where a slider left it, on to the nearest that way
    static int next(float pct, int dir) {
        return next(pct, dir, steps);
    }

    static int next(float pct, int dir, int count) {

        int k = Math.round(pct * count / 100f);

        // On the step, or as near as whole percents come
        if (Math.round(100f * k / count) == Math.round(pct)) {
            k += dir;
        } else {
            k = dir > 0 ? (int) Math.ceil(pct * count / 100f) : (int) Math.floor(pct * count / 100f);
        }

        return Math.round(100f * between(k, 0, count) / count);
    }

    // The player plays a song from a place, as JSON
    static void play(String json) {

        AirPlayOut o = out;

        if (o == null) {
            return;
        }

        try {

            JSONObject a = new JSONObject(json);
            String url = a.getString("url");

            if (Mureka.isUrl(url)) {
                o.play(url, a.optString("title", ""), a.optString("artist", ""), a.optDouble("at", 0),
                    a.optBoolean("follows", false), a.optLong("id", 0), a.optDouble("rise", 0));
            }
        } catch (JSONException e) {
            // Nothing that can be played
        }
    }

    // A piece of a song for the trimmer, as JSON: from where to where in
    // seconds, and how many of the last ones fade out
    static void piece(String json) {

        AirPlayOut o = out;

        if (o == null) {
            return;
        }

        try {

            JSONObject a = new JSONObject(json);
            String url = a.getString("url");

            if (Mureka.isUrl(url)) {
                o.piece(url, a.optString("title", ""), a.optDouble("from", 0), a.optDouble("to", 0), a.optDouble("fade", 0));
            }
        } catch (JSONException e) {
            // Nothing that can be played
        }
    }

    static void ready(String url) {

        AirPlayOut o = out;

        if (o != null && Mureka.isUrl(url)) {
            o.ready(url);
        }
    }

    // What is sent from now on faded out over some seconds. Which play ends
    // then and where in it, as JSON, {} with nothing to fade
    static String fade(double seconds) {

        AirPlayOut o = out;
        AirPlayOut.Now n = o != null ? o.fade(within(seconds, 0, 60)) : null;
        JSONObject a = new JSONObject();

        if (n == null) {
            return "{}";
        }

        try {

            a.put("id", n.id);
            a.put("at", n.at);
        } catch (JSONException e) {
            return "{}";
        }

        return a.toString();
    }

    // Quiet, and the place heard last
    static double pause() {

        AirPlayOut o = out;

        return o != null ? o.pause() : -1;
    }

    // Where the speaker is, as JSON, how much later it is really heard
    // taken off
    static String now() {

        AirPlayOut o = out;

        if (o == null) {
            return "{}";
        }

        AirPlayOut.Now n = o.now();
        JSONObject a = new JSONObject();

        try {

            int late;

            synchronized (LOCK) {
                late = chosen != null ? chosen.late : 0;
            }

            long[] counts = o.counts();

            a.put("url", n.url);
            a.put("id", n.id);
            a.put("at", n.at - (n.waiting ? 0 : late / 1000.0));
            a.put("from", n.from);
            a.put("going", n.going);
            a.put("waiting", n.waiting);
            a.put("ahead", o.ahead());
            a.put("sent", counts[0]);
            a.put("again", counts[1]);
            a.put("silent", counts[2]);
        } catch (JSONException e) {
            return "{}";
        }

        return a.toString();
    }

    // Now and then: a paused speaker let go, and trouble on the way told
    private static void tick() {

        AirPlayOut o = out;

        if (o == null) {
            return;
        }

        o.idle();

        long[] c = o.counts();

        if (c[1] > lastCounts[1] || c[2] > lastCounts[2]) {

            Hub.note("AirPlay", "of " + c[0] + " packets " + c[1] + " were sent again and " + c[2] + " were silent");

            // Nothing but silence since the last look
            if (c[2] - lastCounts[2] >= c[0] - lastCounts[0]) {
                Hub.note("AirPlay", "nothing is heard: " + o.state());
            }
        }

        lastCounts = c;
        MAIN.postDelayed(TICK, TICK_MS);
    }

    private static AirPlayOut.Owner owner(int mine) {

        return new AirPlayOut.Owner() {

            @Override
            public InputStream open(String url) throws IOException {
                return file(url);
            }

            @Override
            public AirPlayOut.Decoder decoder(int hz, int channels) throws IOException {
                return new Mp3(hz, channels);
            }

            @Override
            public void soundThread() {

                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
                } catch (RuntimeException e) {
                    // At the usual priority then
                }
            }

            @Override
            public void note(String text) {
                Hub.note("AirPlay", text);
            }

            @Override
            public AirPlayOut.Whole whole(byte[] data, int size, long fromUs) throws IOException {
                return new AnyKind(data, size, fromUs);
            }

            @Override
            public void mute(String title, String why) {
                quietSong(title, why);
            }

            @Override
            public void lost(String why) {

                synchronized (LOCK) {

                    if (mine != round) {
                        return;
                    }
                }

                off(why);
            }
        };
    }

    // Said on the screen, a silent speaker tells nothing by itself
    private static void quietSong(String title, String why) {

        JSONObject o = new JSONObject();

        try {

            o.put("text", "AirPlay could not play " + (title.isEmpty() ? "the song" : title) + ", " + why);
            o.put("ok", false);
        } catch (JSONException e) {
            return;
        }

        Hub.command("appToast", o);
    }

    // A song's file, the stored copy first, so it plays without internet
    private static InputStream file(String url) throws IOException {

        String info = Hub.requestLater("__murekaHostStoredInfo", JSONObject.quote(url), 8000);

        try {

            long size = info.isEmpty() ? 0 : (long) new JSONObject(info).optDouble("size", 0);

            if (size > 0) {

                Hub.note("AirPlay", "the song is read from the stored copy, " + size + " bytes");
                return new Stored(url, size);
            }
        } catch (JSONException e) {
            // Not stored
        }

        HttpURLConnection c = CoverCache.openMureka(url, 10000, 30000);

        if (c.getResponseCode() != 200) {

            int code = c.getResponseCode();

            c.disconnect();
            throw new IOException("Mureka answered " + code);
        }

        Hub.note("AirPlay", "the song is read from Mureka, " + c.getContentType() + ", " + c.getContentLengthLong()
            + " bytes");

        return new FilterInputStream(c.getInputStream()) {

            @Override
            public void close() throws IOException {

                super.close();
                c.disconnect();
            }
        };
    }

    // A song in the player's store, read a piece at a time
    private static final class Stored extends InputStream {

        private final String url;
        private final long size;
        private long at;
        private byte[] piece = new byte[0];
        private int used;

        Stored(String url, long size) {

            this.url = url;
            this.size = size;
        }

        @Override
        public int read() throws IOException {

            byte[] one = new byte[1];

            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        // What is left of the song
        @Override
        public int available() {
            return (int) Math.min(Integer.MAX_VALUE, size - at + piece.length - used);
        }

        @Override
        public int read(byte[] b, int from, int count) throws IOException {

            if (used == piece.length) {

                if (at >= size) {
                    return -1;
                }

                JSONObject ask = new JSONObject();

                try {

                    ask.put("u", url);
                    ask.put("start", at);
                    ask.put("len", Math.min(PIECE, size - at));
                } catch (JSONException e) {
                    throw new IOException("the stored song could not be asked for");
                }

                String b64 = Hub.requestLater("__murekaHostSongPart", ask.toString(), 8000);

                try {
                    piece = Base64.getDecoder().decode(b64);
                } catch (IllegalArgumentException e) {
                    piece = new byte[0];
                }

                if (piece.length == 0) {
                    throw new IOException("the stored song could not be read at " + at + " of " + size);
                }

                at += piece.length;
                used = 0;
            }

            int n = Math.min(count, piece.length - used);

            System.arraycopy(piece, used, b, from, n);
            used += n;
            return n;
        }
    }

    // What a decoder gives, gathered as 16 bits in stereo whatever it was
    private static final class Pcm {

        private int channels = 2;
        private boolean floats;
        private short[] got = new short[8192];
        private int count;

        void format(MediaFormat f) {

            channels = f.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : channels;
            floats = f.containsKey(MediaFormat.KEY_PCM_ENCODING)
                && f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT;
        }

        void take(ByteBuffer b, MediaCodec.BufferInfo info) {

            b.position(info.offset);
            b.limit(info.offset + info.size);
            b = b.slice().order(ByteOrder.nativeOrder());

            int samples = b.remaining() / (floats ? 4 : 2);
            int frames = samples / Math.max(1, channels);

            if (count + frames * 2 > got.length) {
                got = Arrays.copyOf(got, Math.max(got.length * 2, count + frames * 2));
            }

            ShortBuffer s = floats ? null : b.asShortBuffer();

            for (int i = 0; i < frames; i++) {

                for (int c = 0; c < 2; c++) {

                    int at = i * channels + Math.min(c, channels - 1);

                    got[count++] = s != null ? s.get(at)
                        : (short) Math.max(-32768, Math.min(32767, Math.round(b.getFloat(at * 4) * 32767)));
                }
            }
        }

        short[] out() {

            short[] all = Arrays.copyOf(got, count);

            count = 0;
            return all;
        }
    }

    // A file of any kind Android can read, whole in memory, through its own
    // reader and decoder
    private static final class AnyKind implements AirPlayOut.Whole {

        private static final int WAIT_US = 10000;
        private static final int NOTHING_MOST = 500;

        private final MediaExtractor reader = new MediaExtractor();
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private final Pcm pcm = new Pcm();
        private MediaCodec codec;
        private int hz;
        private long firstUs = -1;
        private boolean fedAll;
        private boolean ended;
        private int nothing;

        AnyKind(byte[] data, int size, long fromUs) throws IOException {

            boolean ok = false;

            try {

                reader.setDataSource(new MediaDataSource() {

                    @Override
                    public int readAt(long position, byte[] buffer, int offset, int count) {

                        if (position >= size) {
                            return -1;
                        }

                        int n = (int) Math.min(count, size - position);

                        System.arraycopy(data, (int) position, buffer, offset, n);
                        return n;
                    }

                    @Override
                    public long getSize() {
                        return size;
                    }

                    @Override
                    public void close() {
                    }
                });

                MediaFormat format = null;
                String type = "";

                for (int i = 0; format == null && i < reader.getTrackCount(); i++) {

                    MediaFormat f = reader.getTrackFormat(i);
                    String t = f.getString(MediaFormat.KEY_MIME);

                    if (t != null && t.startsWith("audio/")) {

                        reader.selectTrack(i);
                        format = f;
                        type = t;
                    }
                }

                if (format == null) {
                    throw new IOException("Android knows no sound in the file");
                }

                Hub.note("AirPlay", "Android reads the file as " + format);
                hz = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                pcm.format(format);
                reader.seekTo(fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                codec = MediaCodec.createDecoderByType(type);
                codec.configure(format, null, null, 0);
                codec.start();
                ok = true;
            } catch (IllegalArgumentException | IllegalStateException e) {
                throw new IOException("Android could not read the file, " + e.getMessage());
            } finally {

                if (!ok) {
                    close();
                }
            }
        }

        @Override
        public int hz() {
            return hz;
        }

        @Override
        public long firstUs() {
            return Math.max(0, firstUs);
        }

        @Override
        public short[] next() throws IOException {

            if (ended) {
                return null;
            }

            try {

                int in = fedAll ? -1 : codec.dequeueInputBuffer(0);

                if (in >= 0) {

                    ByteBuffer b = codec.getInputBuffer(in);
                    int n = b == null ? -1 : reader.readSampleData(b, 0);

                    if (n < 0) {

                        fedAll = true;
                        codec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    } else {

                        codec.queueInputBuffer(in, 0, n, Math.max(0, reader.getSampleTime()), 0);
                        reader.advance();
                    }
                }

                int at = codec.dequeueOutputBuffer(info, WAIT_US);

                if (at == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {

                    MediaFormat f = codec.getOutputFormat();

                    hz = f.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    pcm.format(f);
                    return new short[0];
                }

                if (at < 0) {

                    nothing += in >= 0 ? 0 : 1;

                    if (nothing > NOTHING_MOST) {
                        throw new IOException("the decoder gives nothing");
                    }

                    return new short[0];
                }

                nothing = 0;

                ByteBuffer b = codec.getOutputBuffer(at);

                if (b != null && info.size > 0) {

                    if (firstUs < 0) {
                        firstUs = info.presentationTimeUs;
                    }

                    pcm.take(b, info);
                }

                ended = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                codec.releaseOutputBuffer(at, false);
                return pcm.out();
            } catch (IllegalStateException e) {
                throw new IOException("the decoder gave up, " + e.getMessage());
            }
        }

        @Override
        public void close() {

            if (codec != null) {

                try {
                    codec.stop();
                } catch (IllegalStateException e) {
                    // It had stopped by itself
                }

                codec.release();
            }

            reader.release();
        }
    }

    // Android's own MP3 decoder
    private static final class Mp3 implements AirPlayOut.Decoder {

        private static final String TYPE = "audio/mpeg";
        private static final int WAIT_US = 10000;
        private static final int END_TRIES = 200;

        private final MediaCodec codec;
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private final boolean known;
        private final int hz;
        private final Pcm pcm = new Pcm();
        private long fed;
        private boolean ended;

        Mp3(int hz, int channels) throws IOException {

            this.hz = hz;
            pcm.channels = channels;

            MediaCodec c;

            // Android's software one, whose start is known, where it is there
            try {
                c = MediaCodec.createByCodecName("c2.android.mp3.decoder");
            } catch (IOException | IllegalArgumentException e) {
                c = MediaCodec.createDecoderByType(TYPE);
            }

            codec = c;

            try {

                String name = codec.getName();

                known = name.contains("android") || name.contains("google");
                codec.configure(MediaFormat.createAudioFormat(TYPE, hz, channels), null, null, 0);
                codec.start();
            } catch (RuntimeException e) {

                codec.release();
                throw new IOException("the decoder did not start, " + e.getMessage());
            }
        }

        // The software decoders leave their own delay out at the start
        @Override
        public int leaves() {
            return known ? Mp3Song.DECODER_LEAD : 0;
        }

        @Override
        public short[] feed(byte[] frame) throws IOException {

            try {

                boolean in = false;

                for (int i = 0; !in && i < END_TRIES; i++) {

                    int at = codec.dequeueInputBuffer(WAIT_US);

                    if (at >= 0) {

                        ByteBuffer b = codec.getInputBuffer(at);
                        int size = 0;

                        if (frame != null && b != null) {

                            b.clear();
                            b.put(frame);
                            size = frame.length;
                        }

                        codec.queueInputBuffer(at, 0, size, fed * 1000000L * 1152 / hz,
                            frame == null ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                        fed++;
                        in = true;
                    }

                    drain(0);
                }

                if (!in) {
                    throw new IOException("the decoder takes no more");
                }

                for (int i = 0; frame == null && !ended && i < END_TRIES; i++) {
                    drain(WAIT_US);
                }
            } catch (IllegalStateException e) {
                throw new IOException("the decoder gave up, " + e.getMessage());
            }

            return pcm.out();
        }

        // Everything that is decoded now
        private void drain(int waitUs) {

            while (!ended) {

                int at = codec.dequeueOutputBuffer(info, waitUs);

                if (at == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {

                    pcm.format(codec.getOutputFormat());
                    continue;
                }

                if (at < 0) {
                    return;
                }

                ByteBuffer b = codec.getOutputBuffer(at);

                if (b != null && info.size > 0) {
                    pcm.take(b, info);
                }

                ended = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                codec.releaseOutputBuffer(at, false);
            }
        }

        @Override
        public void close() {

            try {
                codec.stop();
            } catch (IllegalStateException e) {
                // It had stopped by itself
            }

            codec.release();
        }
    }
}
