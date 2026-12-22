/*
 * Mureka Player - load and play all Mureka songs of an account
 * Android host, the lists Android Auto shows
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

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

// The player asked for a list to show in a car, or to play something picked
// there. The page may still be loading, a car often connects as the app
// starts, so a question is asked again until the player answers. Each list
// is kept in a file as well, to have something to show at once meanwhile.
// Everything here waits, so never on the main thread
final class AutoLists {

    // How long one question may take, how long to go on asking a player
    // that is still starting, and the pause between
    private static final long ASK_MS = 12000;
    private static final long PLAY_ASK_MS = 25000;
    private static final long START_MS = 30000;
    private static final long KEPT_MS = 2500;
    private static final long PAUSE_MS = 500;

    private static final int KEPT_MAX = 2 * 1024 * 1024;

    private AutoLists() {
    }

    // A list: ready, items and note. The kept one when the player does not
    // answer soon, marked old, null with neither
    static JSONObject list(Context c, String list) {

        JSONObject kept = readKept(c, list);
        JSONObject ask = new JSONObject();

        try {
            ask.put("list", list);
        } catch (JSONException e) {
            return kept;
        }

        JSONObject got = ask(ask, kept != null && !Hub.running() ? KEPT_MS : START_MS);

        if (got == null) {

            if (kept != null) {
                put(kept, "old", true);
            }

            return kept;
        }

        JSONArray items = got.optJSONArray("items");

        if (items != null && items.length() > 0) {
            keep(c, list, got);
        }

        return got;
    }

    // The playing song's timed lyrics: id and rows, null with no answer
    static JSONObject lines() {

        try {
            return ask(new JSONObject().put("lines", true), KEPT_MS);
        } catch (JSONException e) {
            return null;
        }
    }

    // Something to play: {play: id} or {search: words}. What went wrong in
    // words, or empty when it plays
    static String play(JSONObject what) {

        JSONObject got = ask(what, START_MS);

        if (got == null) {
            return "The player has not started yet, try again in a moment";
        }

        return got.optBoolean("ok", false) ? "" : got.optString("said", "");
    }

    // Asked once the player runs, and again while it says that it is not
    // ready, null when no answer came within the time. A question to play
    // something the player took but did not answer in time is not asked
    // twice, or the song would start twice
    private static JSONObject ask(JSONObject what, long within) {

        boolean plays = what.has("play") || what.has("search");
        long wait = plays ? PLAY_ASK_MS : ASK_MS;
        long until = System.currentTimeMillis() + within;

        while (true) {

            if (Hub.running()) {

                // Started from here, a song needs the page awake
                if (plays) {
                    Hub.wake();
                }

                long at = System.currentTimeMillis();
                String text = Hub.requestLater("__murekaHostAuto", what.toString(), wait);

                if (text.isEmpty() && plays && System.currentTimeMillis() - at >= wait) {
                    return null;
                }

                if (!text.isEmpty()) {

                    try {

                        JSONObject o = new JSONObject(text);

                        if (o.optBoolean("ready", false)) {
                            return o;
                        }
                    } catch (JSONException e) {

                        Hub.note("Auto", "an answer that is not JSON");
                        return null;
                    }
                }
            }

            if (System.currentTimeMillis() + PAUSE_MS >= until) {
                return null;
            }

            try {
                Thread.sleep(PAUSE_MS);
            } catch (InterruptedException e) {

                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    // ---- The lists kept

    private static File fileOf(Context c, String list) {
        return new File(new File(c.getFilesDir(), "auto"), list.replaceAll("[^A-Za-z0-9]", "_") + ".json");
    }

    private static synchronized void keep(Context c, String list, JSONObject o) {

        File f = fileOf(c, list);
        File dir = f.getParentFile();

        if (dir == null || (!dir.isDirectory() && !dir.mkdirs())) {
            return;
        }

        File part = new File(dir, f.getName() + ".part");

        try {

            try (OutputStream out = new FileOutputStream(part)) {
                out.write(o.toString().getBytes(StandardCharsets.UTF_8));
            }

            if (!part.renameTo(f)) {
                Hub.note("Auto", "the list " + list + " could not be kept");
            }
        } catch (IOException e) {
            Hub.note("Auto", "the list " + list + " could not be kept, " + e.getMessage());
        }
    }

    private static synchronized JSONObject readKept(Context c, String list) {

        File f = fileOf(c, list);

        if (!f.isFile() || f.length() <= 0 || f.length() > KEPT_MAX) {
            return null;
        }

        byte[] data = new byte[(int) f.length()];

        try (InputStream in = new FileInputStream(f)) {

            int at = 0;

            while (at < data.length) {

                int n = in.read(data, at, data.length - at);

                if (n < 0) {
                    return null;
                }

                at += n;
            }

            return new JSONObject(new String(data, StandardCharsets.UTF_8));
        } catch (IOException | JSONException e) {
            return null;
        }
    }

    private static void put(JSONObject o, String key, Object value) {

        try {
            o.put(key, value);
        } catch (JSONException e) {
            // A plain key and value never fail
        }
    }
}
