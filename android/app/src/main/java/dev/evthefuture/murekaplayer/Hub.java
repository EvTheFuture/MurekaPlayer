/*
 * Mureka Player - load and play all Mureka songs of an account
 * Android host, the meeting point of the WebView, the service and the web view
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

import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.WebView;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

// The player in the WebView publishes its now playing state here, and the
// media session, the notification and the web view read it from here. Their
// commands go the other way, into the player, through the same place
final class Hub {

    // Told on the main thread whenever the player publishes a new state
    interface Listener {
        void onState(JSONObject state);
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();

    // The last state as the player sent it, and parsed. What the app knows
    // by itself, the phone's media volume, is added to it on the way out
    private static volatile String playerJson = "{}";
    private static volatile String stateJson = "{}";
    private static volatile JSONObject state = new JSONObject();
    private static int volLevel = -1;
    private static int volMax = 0;

    // The level in percent with more steps on, -1 while off
    private static float volFine = -1;
    private static float volUp = -1;
    private static float volDown = -1;

    // The volume buttons moving more steps, the step's level and the
    // player's share in dB, and a count of button presses with the app on
    // screen, for the web view shown there to open its volume popup
    private static boolean volButtons = false;
    private static float volStepDb = Float.NaN;
    private static float volGainDb = 0;
    private static int volKeys = 0;

    // The volume of an AirPlay speaker in percent while the music is on
    // one, shown in place of this device's own. -1 without
    private static float volAirPlay = -1;
    private static int clients = 0;

    // Whether the music goes out over Bluetooth, and the device's name, so
    // the web view shows a Bluetooth or a phone icon for where it plays
    private static boolean btOut = false;
    private static String btName = "";

    // Counts the states published, so the web view can wait for the next
    // one instead of asking again and again. Guarded by LOCK
    private static final Object LOCK = new Object();
    private static long seq = 0;

    // Log lines not yet taken by the page, each with the time it happened:
    // while it starts, reloads or updates nothing listens, and a line sent
    // then was lost. Kept until the page answers that it has them, the
    // oldest dropped past the limit. Guarded by NOTE_LOCK, sent from the
    // main thread one batch at a time
    private static final Object NOTE_LOCK = new Object();
    private static final ArrayDeque<String> NOTES = new ArrayDeque<>();
    private static final int NOTES_KEEP = 600;
    private static final long NOTES_RETRY_MS = 2000;
    private static boolean notesGoing = false;
    private static int notesDropped = 0;

    // The WebView the player runs in, while the activity is alive
    private static WeakReference<WebView> webRef = new WeakReference<>(null);

    // Whether the page there now has published a state yet, so it answers
    private static volatile boolean running = false;

    // Run when the notification asks the whole app to quit
    private static WeakReference<Runnable> quitRef = new WeakReference<>(null);

    private Hub() {
    }

    static void attach(WebView web, Runnable quit) {

        running = false;
        webRef = new WeakReference<>(web);
        quitRef = new WeakReference<>(quit);
    }

    static void detach() {

        running = false;
        webRef = new WeakReference<>(null);
        quitRef = new WeakReference<>(null);
    }

    static void addListener(Listener l) {
        LISTENERS.add(l);
    }

    static void removeListener(Listener l) {
        LISTENERS.remove(l);
    }

    static String stateJson() {
        return stateJson;
    }

    static JSONObject state() {
        return state;
    }

    static boolean running() {
        return running;
    }

    // The state with its number, as soon as there is one newer than the one
    // the web view already has, or after the timeout with what there is. A
    // number from before the app restarted is answered at once
    static String awaitState(long since, long timeoutMs) {

        synchronized (LOCK) {

            long end = System.currentTimeMillis() + timeoutMs;

            while (seq == since) {

                long left = end - System.currentTimeMillis();

                if (left <= 0) {
                    break;
                }

                try {
                    LOCK.wait(left);
                } catch (InterruptedException e) {

                    Thread.currentThread().interrupt();
                    break;
                }
            }

            String json = stateJson.trim();
            String rest = json.startsWith("{") ? json.substring(1).trim() : "}";

            return "{\"seq\":" + seq + (rest.equals("}") ? "" : ",") + rest;
        }
    }

    // Called from the JavaScript bridge thread, handed over to the main one
    static void publish(String json) {

        // Read once, here, so a state that does not parse leaves the last
        // good one in place, and the same reading builds the merged state
        JSONObject fresh;

        try {
            fresh = new JSONObject(json);
        } catch (JSONException e) {
            return;
        }

        final JSONObject parsed;

        running = true;

        synchronized (LOCK) {

            playerJson = json;
            parsed = rebuild(fresh);
            seq += 1;
            LOCK.notifyAll();
        }

        MAIN.post(() -> {

            for (Listener l : LISTENERS) {
                l.onState(parsed);
            }
        });
    }

    // The phone's media volume, as one of Android's steps and how many
    // steps there are. A change counts as a new state, so a web view waiting
    // for one sees it at once
    static void setVolume(int level, int max) {

        synchronized (LOCK) {

            if (level == volLevel && max == volMax) {
                return;
            }

            volLevel = level;
            volMax = max;
            rebuild();
            seq += 1;
            LOCK.notifyAll();
        }
    }

    // More steps' level in percent, or -1 for off. A change is a new state
    static void setFine(float pct) {

        synchronized (LOCK) {

            if (pct == volFine) {
                return;
            }

            volFine = pct;
            rebuild();
            seq += 1;
            LOCK.notifyAll();
        }
    }

    // The volume of the AirPlay speaker the music is on, -1 for none
    static void setAirPlay(float pct) {

        synchronized (LOCK) {

            if (pct == volAirPlay) {
                return;
            }

            volAirPlay = pct;
            rebuild();
            seq += 1;
            LOCK.notifyAll();
        }
    }

    static void setVolButtons(boolean on) {

        synchronized (LOCK) {

            if (on == volButtons) {
                return;
            }

            volButtons = on;
            rebuild();
            seq += 1;
            LOCK.notifyAll();
        }
    }

    // The levels one up and one down from where the volume is, worked out
    // by SysVolume alone, so a browser shows the next level at once and
    // never counts the levels a way of its own
    static void setFineSteps(float up, float down) {

        synchronized (LOCK) {

            if (up == volUp && down == volDown) {
                return;
            }

            volUp = up;
            volDown = down;
            rebuild();
            seq += 1;
            LOCK.notifyAll();
        }
    }

    static void setFineInfo(float stepDb, float gainDb) {

        synchronized (LOCK) {

            boolean same = (Float.isNaN(stepDb) ? Float.isNaN(volStepDb) : stepDb == volStepDb) && gainDb == volGainDb;

            if (same) {
                return;
            }

            volStepDb = stepDb;
            volGainDb = gainDb;
            rebuild();
            seq += 1;
            LOCK.notifyAll();
        }
    }

    // A volume button pressed with the app on screen: the player and the
    // web view shown there open their volume popup a moment
    static void volKey() {

        synchronized (LOCK) {

            volKeys += 1;
            rebuild();
            seq += 1;
            LOCK.notifyAll();
        }

        command("volKey", volKeys);
    }

    // Where the phone's music goes: out over Bluetooth, to the named
    // device, or the phone itself. A change is a new state
    static void setBluetooth(boolean out, String name) {

        String clean = name == null ? "" : name;

        synchronized (LOCK) {

            if (out == btOut && clean.equals(btName)) {
                return;
            }

            btOut = out;
            btName = clean;
            rebuild();
            seq += 1;
            LOCK.notifyAll();
        }
    }

    // How many browsers are showing the web view right now. A change is a
    // new state, so each of them learns it is no longer alone
    static void setClients(int count) {

        synchronized (LOCK) {

            if (count == clients) {
                return;
            }

            clients = count;
            rebuild();
            seq += 1;
            LOCK.notifyAll();
        }

        // With a browser connected the power saving leaves the background
        // work running
        PlayerService.clientsChanged();
    }

    // How many browsers of the web view are connected now
    static int clients() {

        synchronized (LOCK) {
            return clients;
        }
    }

    // The player's state with the app's own fields in it. Called with LOCK
    private static JSONObject rebuild() {

        JSONObject o;

        try {
            o = new JSONObject(playerJson);
        } catch (JSONException e) {
            o = new JSONObject();
        }

        return rebuild(o);
    }

    // The player's state with the app's own parts put in, from a reading of
    // the player's JSON the caller made, which is changed in place
    private static JSONObject rebuild(JSONObject o) {

        try {

            o.put("vol", volLevel);
            o.put("volMax", volMax);
            o.put("volFine", volFine >= 0 ? Math.round(volFine * 100) / 100.0 : -1);
            o.put("volButtons", volButtons);
            o.put("volKey", volKeys);

            // On an AirPlay speaker the volume is its own, in whole percents
            if (volAirPlay >= 0) {

                o.put("vol", Math.round(volAirPlay));
                o.put("volMax", 100);
                o.put("volFine", Math.round(volAirPlay));
                o.put("volButtons", true);
                o.put("volUp", Math.min(100, Math.round(volAirPlay) + AirPlay.VOLUME_STEP));
                o.put("volDown", Math.max(0, Math.round(volAirPlay) - AirPlay.VOLUME_STEP));
            } else if (volFine >= 0) {

                if (!Float.isNaN(volStepDb) && !Float.isInfinite(volStepDb)) {
                    o.put("volStepDb", Math.round(volStepDb * 10) / 10.0);
                }

                o.put("volGainDb", Math.round(Math.max(-200, volGainDb) * 10) / 10.0);
                o.put("volUp", Math.round(volUp * 100) / 100.0);
                o.put("volDown", Math.round(volDown * 100) / 100.0);
            }
            o.put("clients", clients);
            o.put("btOut", btOut);
            o.put("btName", btName);
        } catch (JSONException e) {
            o = new JSONObject();
        }

        state = o;
        stateJson = o.toString();

        return o;
    }

    // Send a command to the player. Safe from any thread
    static void command(String cmd, Object arg) {

        final String js = "window.__murekaHostCommand && window.__murekaHostCommand("
            + JSONObject.quote(cmd) + "," + toJs(arg) + ")";

        // Keep the phone awake long enough for the page to act on it
        PlayerService.commandArrived();

        MAIN.post(() -> {

            WebView web = webRef.get();

            if (web != null) {

                // Timers are shared by every WebView in the app, and a paused
                // set would leave the command waiting in the page
                web.resumeTimers();

                // With the screen off the page has to count as on screen for
                // a moment, or a paused song does not start again
                PlayerWeb.wake();
                web.evaluateJavascript(js, null);
            }
        });
    }

    // The page made ready to start a song, as before a command, for a
    // question whose answer plays one. Safe from any thread
    static void wake() {

        PlayerService.commandArrived();

        MAIN.post(() -> {

            WebView web = webRef.get();

            if (web != null) {

                web.resumeTimers();
                PlayerWeb.wake();
            }
        });
    }

    // A line for the player's debug overlay, telling what reached the app
    // and from where. Safe from any thread. The page drops it while the
    // overlay is off
    static void note(String kind, String text) {

        // The hotspot helper's lines also go to Android's log, so adb
        // logcat shows them with the adb library's own
        if ("Helper".equals(kind) || "Hotspot".equals(kind)) {
            Log.i("MurekaPlayer", kind + ": " + text);
        }

        String call = "window.__murekaDebugNote(" + JSONObject.quote(text) + ", "
            + JSONObject.quote(kind) + ", " + System.currentTimeMillis() + ");";

        synchronized (NOTE_LOCK) {

            NOTES.addLast(call);

            while (NOTES.size() > NOTES_KEEP) {

                NOTES.removeFirst();
                notesDropped++;
            }
        }

        MAIN.post(Hub::sendNotes);
    }

    // The lines waiting, to the page in one go. Taken off the list only
    // once the page answers that its log took them, else tried again in a
    // moment. On the main thread
    private static void sendNotes() {

        final WebView web = webRef.get();
        final String[] batch;
        final int dropped;

        synchronized (NOTE_LOCK) {

            if (notesGoing || NOTES.isEmpty()) {
                return;
            }

            if (web == null) {

                MAIN.postDelayed(Hub::sendNotes, NOTES_RETRY_MS);
                return;
            }

            notesGoing = true;
            batch = NOTES.toArray(new String[0]);
            dropped = notesDropped;
        }

        StringBuilder js = new StringBuilder("(function () { if (!window.__murekaDebugNote) { return false; } ");

        if (dropped > 0) {
            js.append("window.__murekaDebugNote(").append(JSONObject.quote(dropped
                + " of Android's log lines were lost, more came while the page was not there to take them"))
                .append(", \"App\");");
        }

        for (String call : batch) {
            js.append(call);
        }

        js.append(" return true; })()");

        web.evaluateJavascript(js.toString(), result -> {

            boolean taken = "true".equals(result);

            synchronized (NOTE_LOCK) {

                notesGoing = false;

                if (taken) {

                    // Only the lines sent, new ones may have come meanwhile
                    for (int i = 0; i < batch.length && !NOTES.isEmpty(); i++) {
                        NOTES.removeFirst();
                    }

                    notesDropped -= dropped;
                }
            }

            if (taken) {
                sendNotes();
            } else {
                MAIN.postDelayed(Hub::sendNotes, NOTES_RETRY_MS);
            }
        });
    }

    // The app's own screen came to the front. The player takes its black
    // cover away as a tap would, since the page is kept counting as shown
    // in the background and would not notice by itself
    static void appShown() {

        MAIN.post(() -> {

            WebView web = webRef.get();

            if (web != null) {
                web.evaluateJavascript("window.__murekaAppShown && window.__murekaAppShown()", null);
            }
        });
    }

    // Ask the player for a page of its song list
    static String requestList(String argJson, long timeoutMs) {
        return request("__murekaHostList", argJson, timeoutMs);
    }

    // Call one of the player's host functions and wait for what it returns,
    // as JSON. Called from a web server thread, which waits here, and gives
    // up rather than holding the connection open if the player does not
    // come back. The function name is fixed by the caller, never by the page
    static String request(String function, String argJson, long timeoutMs) {

        final BlockingQueue<String> answer = new ArrayBlockingQueue<>(1);
        final String js = "JSON.stringify(window." + function + " ? window." + function + "("
            + argJson + ") : null)";

        MAIN.post(() -> {

            WebView web = webRef.get();

            if (web == null) {

                answer.offer("");
                return;
            }

            web.evaluateJavascript(js, value -> {

                // evaluateJavascript hands back a JSON encoded value, so the
                // string the player built is still quoted at this point
                String json = "";

                try {

                    Object parsed = new JSONTokener(value == null ? "" : value).nextValue();

                    if (parsed instanceof String) {
                        json = (String) parsed;
                    }
                } catch (JSONException e) {
                    json = "";
                }

                answer.offer(json);
            });
        });

        try {

            String json = answer.poll(timeoutMs, TimeUnit.MILLISECONDS);

            return json == null ? "" : json;
        } catch (InterruptedException e) {

            Thread.currentThread().interrupt();
            return "";
        }
    }

    // The answers of the player's slower host functions, by request, the
    // ones that read a file and come back through the bridge when done
    private static final java.util.concurrent.ConcurrentHashMap<String, BlockingQueue<String>> REPLIES =
        new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicLong REPLY_SEQ = new java.util.concurrent.atomic.AtomicLong();

    // Call one of the player's host functions that answers later, with the
    // request's name first, and wait for its answer through the bridge. An
    // empty answer when the player is not there, does not have the
    // function, or takes longer than the timeout
    static String requestLater(String function, String argJson, long timeoutMs) {

        final String id = "r" + REPLY_SEQ.incrementAndGet();
        final BlockingQueue<String> answer = new ArrayBlockingQueue<>(1);
        final String js = "window." + function + " ? window." + function + "(" + JSONObject.quote(id) + ", "
            + argJson + ") : (window.MurekaHost && window.MurekaHost.reply(" + JSONObject.quote(id) + ", \"\"))";

        REPLIES.put(id, answer);

        MAIN.post(() -> {

            WebView web = webRef.get();

            if (web == null) {

                answer.offer("");
                return;
            }

            web.evaluateJavascript(js, null);
        });

        try {

            String value = answer.poll(timeoutMs, TimeUnit.MILLISECONDS);

            return value == null ? "" : value;
        } catch (InterruptedException e) {

            Thread.currentThread().interrupt();
            return "";
        } finally {
            REPLIES.remove(id);
        }
    }

    // The player's answer to a request made with requestLater
    static void reply(String id, String value) {

        BlockingQueue<String> answer = id == null ? null : REPLIES.get(id);

        if (answer != null) {
            answer.offer(value == null ? "" : value);
        }
    }

    static void quit() {

        MAIN.post(() -> {

            Runnable r = quitRef.get();

            if (r != null) {
                r.run();
            }
        });
    }

    // A command argument written as a JavaScript literal
    private static String toJs(Object arg) {

        if (arg instanceof Number || arg instanceof Boolean) {
            return String.valueOf(arg);
        }

        if (arg instanceof String) {
            return JSONObject.quote((String) arg);
        }

        // Objects and lists from the web view are already valid JavaScript
        if (arg instanceof JSONObject || arg instanceof org.json.JSONArray) {
            return arg.toString();
        }

        return "null";
    }
}
