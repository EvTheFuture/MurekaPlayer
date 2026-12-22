/*
 * Mureka Player - load and play all Mureka songs of an account
 * Android host, the lyrics Android Auto shows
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

import java.util.ArrayList;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;

// The playing song's timed lines, for the line being sung in place of the
// second line on a car's screen. A line stays until the next one, or in a
// break until a moment after it was sung
final class AutoLyrics {

    // From a line's end to the next at least this long is a break, and how
    // long into it the line stays
    private static final long BREAK_MS = 10000;
    private static final long STAY_MS = 3000;

    private static final class Line {

        long from;
        long until;
        String text;
    }

    final String song;
    private final List<Line> lines = new ArrayList<>();

    // From the player's answer: id and rows, each with t, e and text
    AutoLyrics(JSONObject got) {

        JSONArray rows = got.optJSONArray("rows");

        song = got.optString("id", "");

        for (int i = 0; rows != null && i < rows.length(); i++) {

            JSONObject r = rows.optJSONObject(i);

            if (r == null) {
                continue;
            }

            Line l = new Line();

            l.from = r.optLong("t", 0);
            l.until = Math.max(l.from, r.optLong("e", 0));
            l.text = r.optString("text", "").trim();
            lines.add(l);
        }

        for (int i = 0; i < lines.size(); i++) {

            Line l = lines.get(i);
            long next = i + 1 < lines.size() ? lines.get(i + 1).from : Long.MAX_VALUE;

            l.until = next - l.until < BREAK_MS ? next : Math.min(next, l.until + STAY_MS);
        }
    }

    // The line at a time in the song, empty in a break
    String at(long ms) {

        String text = "";

        for (Line l : lines) {

            if (l.from > ms) {
                break;
            }

            text = ms < l.until ? l.text : "";
        }

        return text;
    }

    // When what is shown changes next, -1 for not again
    long nextAfter(long ms) {

        for (Line l : lines) {

            if (l.from > ms) {
                return l.from;
            }

            if (l.until > ms) {
                return l.until;
            }
        }

        return -1;
    }
}
