/*
 * Mureka Player - load and play all Mureka songs of an account
 * Android host, the Wi-Fi the phone has joined, for the Wi-Fi badge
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
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

// The Wi-Fi the phone has joined and how strong it is, for the Wi-Fi badge.
// The app reads the strength itself; the name Android keeps from apps
// without the location permission, so it comes from the hotspot helper,
// asked at most every 30 seconds, and is left out without the helper
final class WifiNow {

    private static final long NAME_EVERY_MS = 30000;

    private static long nameAt = 0;
    private static String name = "";
    private static int nameId = -1;

    private WifiNow() {
    }

    // The helper's last answer, kept for the name of the network joined
    static void noteList(String json) {

        if (json == null || json.isEmpty()) {
            return;
        }

        try {

            JSONObject o = new JSONObject(json);
            JSONObject now = o.optJSONObject("current");

            name = now != null ? now.optString("ssid", "") : "";
            nameId = now != null ? now.optInt("id", -1) : -1;
            nameAt = SystemClock.elapsedRealtime();
        } catch (JSONException e) {
            // Kept as it was
        }
    }

    // How it stands now as a line of JSON: on, joined, the strength in dBm
    // and as a level of 0 to 4, the speed, the band's frequency and the
    // name when known
    @SuppressWarnings("deprecation")
    static String state(Context c) {

        JSONObject o = new JSONObject();

        try {

            WifiManager wm = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);

            if (wm == null) {
                return "{}";
            }

            boolean on = wm.isWifiEnabled();
            WifiInfo info = on ? wm.getConnectionInfo() : null;
            int rssi = info != null ? info.getRssi() : -127;
            boolean joined = info != null && info.getSupplicantState() == android.net.wifi.SupplicantState.COMPLETED
                && rssi > -127;

            o.put("on", on);
            o.put("joined", joined);

            if (!joined) {
                return o.toString();
            }

            o.put("rssi", rssi);
            o.put("level", level(wm, rssi));
            o.put("speed", info.getLinkSpeed());
            o.put("freq", info.getFrequency());

            // The name, from the helper while it runs
            long now = SystemClock.elapsedRealtime();

            if (now - nameAt > NAME_EVERY_MS) {

                nameAt = now;
                noteList(Hotspot.wifiList(c, false));
            }

            if (!name.isEmpty()) {
                o.put("ssid", name);
            }

            o.put("id", nameId);
        } catch (JSONException | RuntimeException e) {
            return "{}";
        }

        return o.toString();
    }

    // The strength as Android's own bars, 0 to 4
    @SuppressWarnings("deprecation")
    private static int level(WifiManager wm, int rssi) {

        if (Build.VERSION.SDK_INT >= 30) {

            int most = Math.max(1, wm.getMaxSignalLevel());

            return Math.round(wm.calculateSignalLevel(rssi) * 4f / most);
        }

        return WifiManager.calculateSignalLevel(rssi, 5);
    }
}
