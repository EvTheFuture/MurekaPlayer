/*
 * Mureka Player - load and play all Mureka songs of an account
 * Android host, the web view settings and what counts as a valid value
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
import android.content.pm.ApplicationInfo;
import android.webkit.WebView;

// The app's own settings for the web view, stored apart from the player's.
// The player's settings panel reads and writes them through the bridge, and
// every value is checked here, so a typo can never break the web view
final class WebViewSettings {

    static final String PREFS = "car";

    static final String ALLOW_HOTSPOT = "allowHotspot";
    static final String ALLOW_WIFI = "allowWifi";

    // Browsers reaching the phone through a VPN, such as WireGuard, from a
    // private address only. Off unless switched on
    static final String ALLOW_VPN = "allowVpn";

    // The public address only while the phone's hotspot is on, so another
    // VPN can run the rest of the time, and the WireGuard tunnel that takes
    // over then, by its name. Empty for none
    static final String VPN_HOTSPOT_ONLY = "vpnHotspotOnly";
    static final String WG_TUNNEL = "wgTunnel";

    // WireGuard on or off while a Bluetooth device is connected, each as
    // its address, = and on or off, with commas. A device not there changes
    // nothing. What the tunnel is to go back to once the device has gone is
    // the app's own note, not a setting
    static final String WG_BT = "wgBtDevices";
    static final String WG_BT_OWED = "wgBtOwed";

    // The phone kept awake while WireGuard holds the tunnel, so its
    // keepalives go out with the screen off too. Off unless switched on
    static final String WG_AWAKE = "wgKeepAwake";

    // A host pinged again and again while WireGuard holds the tunnel, so
    // traffic goes through it all the time, and how often. Empty for none
    static final String WG_PING = "wgPingHost";
    static final String WG_PING_SEC = "wgPingSeconds";
    static final int WG_PING_DEFAULT = 20;

    // WireGuard turned off and on again after this many seconds without a
    // single answer to the pings, 0 for never, which it is unless changed
    static final String WG_RESTART_SEC = "wgRestartSeconds";

    // When the phone is kept awake for the pings: only on a charger, where
    // it costs no battery, always, or never, the pings then pausing while
    // the phone sleeps
    static final String WG_PING_AWAKE = "wgPingAwake";
    static final String PING_AWAKE_CHARGER = "charger";
    static final String PING_AWAKE_ALWAYS = "always";
    static final String PING_AWAKE_NEVER = "never";
    static final String VPN = "carVpn";

    // The public address given to the phone by another VPN, WireGuard say,
    // that has it among its own addresses. The app then runs no VPN of its
    // own and leaves that VPN alone. Off unless switched on
    static final String VPN_EXTERNAL = "vpnExternal";
    static final String VPN_ADDRESS = "vpnAddress";
    static final String MDNS_NAME = "mdnsName";
    static final String FULLSCREEN = "appFullscreen";

    // Whether a tablet shows the web view as the app's screen, with the
    // Mureka page a tap away, rather than the Mureka page with the player
    static final String TABLET_VIEW = "tabletView";

    // Screens at least this wide on their short side count as a tablet
    static final int TABLET_DP = 600;

    // What happens when the charger is pulled out and plugged in again, a
    // phone left somewhere warm stays cooler with less running. Quiet idle
    // stops the background work only once nothing is in use: the hotspot
    // off, no browser connected and no music playing
    static final String CHARGE_SAVE = "chargeSave";
    static final String CHARGE_GRACE = "chargeGrace";
    static final String UNPLUG_PAUSE = "unplugPause";
    static final String UNPLUG_HOTSPOT = "unplugHotspot";
    static final String UNPLUG_QUIET = "unplugQuiet";
    static final String UNPLUG_QUIET_IDLE = "unplugQuietIdle";
    static final String PLUG_HOTSPOT = "plugHotspot";

    // The same for the chosen Bluetooth devices disconnecting and
    // connecting again, set apart from the charger's
    static final String BT_SAVE = "btSave";
    static final String BT_GRACE = "btGrace";
    static final String BT_PAUSE = "btPause";
    static final String BT_HOTSPOT = "btHotspot";
    static final String BT_QUIET = "btQuiet";
    static final String BT_QUIET_IDLE = "btQuietIdle";
    static final String BT_PLUG_HOTSPOT = "btPlugHotspot";

    // When the hotspot is to go off and browsers of the web view are on it:
    // off anyway, or once they have all gone
    static final String HOTSPOT_OFF_MODE = "hotspotOffMode";
    static final String HOTSPOT_OFF_FORCE = "force";
    static final String HOTSPOT_OFF_WAIT = "wait";

    // The chosen Bluetooth devices, stored as their addresses with commas.
    // SAVE_TRIGGER is from when only one of the two could start the power
    // saving, read once to carry its settings over
    static final String SAVE_TRIGGER = "saveTrigger";
    static final String SAVE_BT = "saveBtDevices";
    static final String TRIGGER_CHARGER = "charger";
    static final String TRIGGER_BLUETOOTH = "bluetooth";

    // Up to 32 Bluetooth addresses, upper case, separated by commas
    private static final String BT_LIST = "([0-9A-F]{2}(:[0-9A-F]{2}){5})(,[0-9A-F]{2}(:[0-9A-F]{2}){5}){0,31}";

    // The same with =on or =off after each
    private static final String BT_CHOICES = "([0-9A-F]{2}(:[0-9A-F]{2}){5}=(on|off))"
        + "(,[0-9A-F]{2}(:[0-9A-F]{2}){5}=(on|off)){0,31}";

    // Settings no longer used. The hotspot helper uses the phone's own
    // hotspot name and password, so the ones typed for Shizuku are removed
    private static final String[] RETIRED = {"hotspotSsid", "hotspotPass", "hotspotBand"};

    // Tesla's browser refuses private addresses, 3.3.3.3 is the one the
    // Android Auto in the browser apps have used for years
    static final String DEFAULT_ADDRESS = "3.3.3.3";
    static final String DEFAULT_NAME = "murekaplayer";

    private WebViewSettings() {
    }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // Whether chrome://inspect on a computer may look into the app's pages:
    // always in a debug build, in a release build only while the player's
    // Debug mode is on
    static final String WEB_DEBUGGING = "webDebugging";

    // Main thread only
    static void applyDebugging(Context c) {

        boolean debugBuild = (c.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;

        WebView.setWebContentsDebuggingEnabled(debugBuild || "1".equals(prefs(c).getString(WEB_DEBUGGING, "0")));
    }

    // Whether the app hides Android's bars while it is on screen
    static boolean fullscreen(Context c) {
        return !"0".equals(prefs(c).getString(FULLSCREEN, "1"));
    }

    static boolean tabletView(Context c) {
        return !"0".equals(prefs(c).getString(TABLET_VIEW, "1"));
    }

    static boolean vpnEnabled(Context c) {
        return "1".equals(prefs(c).getString(VPN, "0"));
    }

    static boolean vpnExternal(Context c) {
        return "1".equals(prefs(c).getString(VPN_EXTERNAL, "0"));
    }

    static boolean vpnHotspotOnly(Context c) {
        return "1".equals(prefs(c).getString(VPN_HOTSPOT_ONLY, "0"));
    }

    static boolean allowVpn(Context c) {
        return "1".equals(prefs(c).getString(ALLOW_VPN, "0"));
    }

    static String wgTunnel(Context c) {
        return prefs(c).getString(WG_TUNNEL, "");
    }

    static boolean wgKeepAwake(Context c) {
        return "1".equals(prefs(c).getString(WG_AWAKE, "0"));
    }

    static String wgPingHost(Context c) {
        return prefs(c).getString(WG_PING, "");
    }

    static String wgPingAwake(Context c) {
        return prefs(c).getString(WG_PING_AWAKE, PING_AWAKE_CHARGER);
    }

    // Seconds between the pings, 5 to 600, 20 unless changed
    static int wgPingSeconds(Context c) {

        try {
            return Math.max(5, Math.min(600, Integer.parseInt(prefs(c).getString(WG_PING_SEC, String.valueOf(WG_PING_DEFAULT)))));
        } catch (NumberFormatException e) {
            return WG_PING_DEFAULT;
        }
    }

    // Seconds without an answer before WireGuard is restarted, 0 for never,
    // else 30 to 3600
    static int wgRestartSeconds(Context c) {

        try {

            int v = Integer.parseInt(prefs(c).getString(WG_RESTART_SEC, "0"));

            return v <= 0 ? 0 : Math.max(30, Math.min(3600, v));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static String vpnAddress(Context c) {

        String clean = cleanAddress(prefs(c).getString(VPN_ADDRESS, ""));

        return clean.isEmpty() ? DEFAULT_ADDRESS : clean;
    }

    // The name other devices find the phone by, always ending in .local
    static String mdnsName(Context c) {

        String clean = cleanName(prefs(c).getString(MDNS_NAME, ""));

        return (clean.isEmpty() ? DEFAULT_NAME : clean) + ".local";
    }

    static boolean on(Context c, String key) {
        return "1".equals(prefs(c).getString(key, "0"));
    }

    // Settings left from earlier versions removed, the hotspot password
    // first of all, so it is not kept on the phone for nothing
    static void dropRetired(Context c) {

        SharedPreferences p = prefs(c);
        SharedPreferences.Editor edit = null;

        // Power saving started by Bluetooth before it had settings of its
        // own: the charger's settings were its settings, so they move over
        // and the charger's master switch goes off, as it never counted
        if (p.contains(SAVE_TRIGGER)) {

            edit = p.edit();

            if (TRIGGER_BLUETOOTH.equals(p.getString(SAVE_TRIGGER, TRIGGER_CHARGER))) {

                String[][] moves = {
                    {CHARGE_SAVE, BT_SAVE}, {CHARGE_GRACE, BT_GRACE}, {UNPLUG_PAUSE, BT_PAUSE},
                    {UNPLUG_HOTSPOT, BT_HOTSPOT}, {UNPLUG_QUIET, BT_QUIET}, {PLUG_HOTSPOT, BT_PLUG_HOTSPOT}
                };

                for (String[] m : moves) {

                    if (p.contains(m[0])) {
                        edit.putString(m[1], p.getString(m[0], ""));
                    }
                }

                edit.putString(CHARGE_SAVE, "0");
                Hub.note("Power", "the Bluetooth power saving got settings of its own, the charger's are off");
            }

            edit.remove(SAVE_TRIGGER);
        }

        for (String key : RETIRED) {

            if (p.contains(key)) {

                edit = edit == null ? p.edit() : edit;
                edit.remove(key);
            }
        }

        if (edit != null) {
            edit.apply();
        }
    }

    // Whether turning the hotspot off waits for the browsers on it
    static boolean hotspotWaits(Context c) {
        return HOTSPOT_OFF_WAIT.equals(prefs(c).getString(HOTSPOT_OFF_MODE, HOTSPOT_OFF_FORCE));
    }

    // Whether any power saving may switch the hotspot, for the helper
    static boolean hotspotWanted(Context c) {

        return on(c, CHARGE_SAVE) && (on(c, UNPLUG_HOTSPOT) || on(c, PLUG_HOTSPOT))
            || on(c, BT_SAVE) && (on(c, BT_HOTSPOT) || on(c, BT_PLUG_HOTSPOT));
    }

    // The addresses of the Bluetooth devices chosen for the power saving
    static java.util.Set<String> btDevices(Context c) {

        java.util.Set<String> out = new java.util.HashSet<>();
        String v = prefs(c).getString(SAVE_BT, "");

        for (String a : v.split(",")) {

            if (!a.trim().isEmpty()) {
                out.add(a.trim().toUpperCase(java.util.Locale.ROOT));
            }
        }

        return out;
    }

    // The Bluetooth devices WireGuard is on or off for, by address
    static java.util.Map<String, String> wgBtDevices(Context c) {

        java.util.Map<String, String> out = new java.util.HashMap<>();

        for (String one : prefs(c).getString(WG_BT, "").split(",")) {

            int at = one.indexOf('=');

            if (at > 0) {
                out.put(one.substring(0, at), one.substring(at + 1));
            }
        }

        return out;
    }

    // Seconds to wait after the charger is pulled out, or the last device
    // has gone, by the key of either, 60 unless changed
    static int grace(Context c, String key) {

        try {
            return Math.max(0, Math.min(3600, Integer.parseInt(prefs(c).getString(key, "60"))));
        } catch (NumberFormatException e) {
            return 60;
        }
    }

    // Store a value from the settings panel. A value that does not pass is
    // not stored, so the last good one stays, and false tells the caller
    static boolean store(Context c, String key, String value) {

        String v = value == null ? "" : value.trim();

        // The chosen devices may be none at all, the only value that can
        // be empty
        if (SAVE_BT.equals(key)) {

            v = v.toUpperCase(java.util.Locale.ROOT).replace(" ", "");

            if (!v.isEmpty() && !v.matches(BT_LIST)) {
                return false;
            }

            prefs(c).edit().putString(key, v).apply();

            return true;
        }

        // WireGuard for each Bluetooth device, may be none too
        if (WG_BT.equals(key)) {

            if (!v.isEmpty() && !v.matches(BT_CHOICES)) {
                return false;
            }

            prefs(c).edit().putString(key, v).apply();

            return true;
        }

        // A host name or an address to ping, or none. Only letters, digits,
        // dots, dashes and colons, it goes to the ping command as it is
        if (WG_PING.equals(key)) {

            if (!v.isEmpty() && (!v.matches("[a-zA-Z0-9.:-]{1,253}") || v.startsWith("-"))) {
                return false;
            }

            prefs(c).edit().putString(key, v).apply();

            return true;
        }

        // A WireGuard tunnel's name as WireGuard allows it, or none
        if (WG_TUNNEL.equals(key)) {

            if (!v.isEmpty() && !v.matches("[a-zA-Z0-9_=+.-]{1,15}")) {
                return false;
            }

            prefs(c).edit().putString(key, v).apply();

            return true;
        }

        if (VPN_ADDRESS.equals(key)) {

            v = v.isEmpty() ? DEFAULT_ADDRESS : cleanAddress(v);
        } else if (MDNS_NAME.equals(key)) {

            v = v.isEmpty() ? DEFAULT_NAME : cleanName(v);
        } else if (VPN.equals(key) || ALLOW_HOTSPOT.equals(key) || ALLOW_WIFI.equals(key)
            || ALLOW_VPN.equals(key) || VPN_HOTSPOT_ONLY.equals(key) || WG_AWAKE.equals(key) || VPN_EXTERNAL.equals(key)
            || FULLSCREEN.equals(key) || TABLET_VIEW.equals(key) || CHARGE_SAVE.equals(key) || UNPLUG_PAUSE.equals(key) || UNPLUG_HOTSPOT.equals(key)
            || UNPLUG_QUIET.equals(key) || UNPLUG_QUIET_IDLE.equals(key) || PLUG_HOTSPOT.equals(key) || WEB_DEBUGGING.equals(key)
            || BT_SAVE.equals(key) || BT_PAUSE.equals(key) || BT_HOTSPOT.equals(key) || BT_QUIET.equals(key)
            || BT_QUIET_IDLE.equals(key) || BT_PLUG_HOTSPOT.equals(key)) {

            v = "1".equals(v) ? "1" : "0";
        } else if (WG_PING_AWAKE.equals(key)) {

            v = PING_AWAKE_ALWAYS.equals(v) || PING_AWAKE_NEVER.equals(v) ? v : PING_AWAKE_CHARGER;
        } else if (HOTSPOT_OFF_MODE.equals(key)) {

            v = HOTSPOT_OFF_WAIT.equals(v) ? HOTSPOT_OFF_WAIT : HOTSPOT_OFF_FORCE;
        } else if (CHARGE_GRACE.equals(key) || BT_GRACE.equals(key)) {

            if (!v.matches("[0-9]{1,4}") || Integer.parseInt(v) > 3600) {
                return false;
            }
        } else if (WG_PING_SEC.equals(key)) {

            if (!v.matches("[0-9]{1,3}") || Integer.parseInt(v) < 5 || Integer.parseInt(v) > 600) {
                return false;
            }
        } else if (WG_RESTART_SEC.equals(key)) {

            if (!v.matches("[0-9]{1,4}") || Integer.parseInt(v) > 3600) {
                return false;
            }
        } else {
            return false;
        }

        if (v.isEmpty()) {
            return false;
        }

        prefs(c).edit().putString(key, v).apply();

        return true;
    }

    // A plain IPv4 address a browser will open and the phone may take as its
    // own. Private, loopback, link local, carrier grade NAT and multicast
    // ranges are refused, an empty string means not usable
    static String cleanAddress(String text) {

        String[] parts = text == null ? new String[0] : text.trim().split("\\.", -1);

        if (parts.length != 4) {
            return "";
        }

        int[] o = new int[4];

        for (int i = 0; i < 4; i++) {

            if (!parts[i].matches("[0-9]{1,3}")) {
                return "";
            }

            o[i] = Integer.parseInt(parts[i]);

            if (o[i] > 255) {
                return "";
            }
        }

        boolean refused = o[0] == 0
            || o[0] == 10
            || o[0] == 127
            || (o[0] == 100 && o[1] >= 64 && o[1] <= 127)
            || (o[0] == 169 && o[1] == 254)
            || (o[0] == 172 && o[1] >= 16 && o[1] <= 31)
            || (o[0] == 192 && o[1] == 168)
            || (o[0] >= 224 && o[0] <= 239)
            || o[0] == 255;

        if (refused) {
            return "";
        }

        return o[0] + "." + o[1] + "." + o[2] + "." + o[3];
    }

    // One DNS label: letters, digits and dashes, not starting or ending with
    // a dash. A typed .local at the end is taken off, it is added again later
    static String cleanName(String text) {

        String v = text == null ? "" : text.trim().toLowerCase(java.util.Locale.ROOT);

        if (v.endsWith(".")) {
            v = v.substring(0, v.length() - 1);
        }

        if (v.endsWith(".local")) {
            v = v.substring(0, v.length() - ".local".length());
        }

        if (!v.matches("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")) {
            return "";
        }

        return v;
    }
}
