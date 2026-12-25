/*
 * Mureka Player - load and play all Mureka songs of an account
 * Android host, WireGuard on or off for each Bluetooth device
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
import android.os.Handler;
import android.os.Looper;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

// WireGuard's tunnel on or off while a chosen Bluetooth device is
// connected. A device not chosen changes nothing, the tunnel then follows
// the settings as always: down for the public address, up again when that
// goes. While a device says On, the public address stays away, since
// Android runs one VPN at a time. While one says Off, the tunnel is not
// turned on when the public address goes. With devices of both kinds
// connected, Off counts. It is switched as a device comes, and not held
// there, so the tunnel can still be switched by hand meanwhile. When the
// device has gone the tunnel goes to where the settings would have it.
// Main thread only, but for what is read
final class BtTunnel {

    static final String ON = "on";
    static final String OFF = "off";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    // A device coming is acted on once its profiles have settled, one gone
    // only after a while, so a short drop switches nothing. Reconnect
    // Bluetooth drops the device for longer than that
    private static final long COME_MS = 1500;
    private static final long GONE_MS = 15000;
    private static final long RECONNECT_HOLD_MS = 45000;

    private static final Runnable LOOK = BtTunnel::look;

    private static Context ctx;
    private static long holdUntil = 0;

    // What the devices connected now ask for and has been carried out: on,
    // off, or empty when none asks
    private static volatile String rule = "";

    private BtTunnel() {
    }

    // The devices connected as the service starts are known
    static void ready(Context c) {

        ctx = c.getApplicationContext();

        // A device that has gone while the app was not running still gets
        // its tunnel put back
        if (!wanted().equals(rule) || rule.isEmpty() && !owed().isEmpty()) {
            soon(COME_MS);
        }
    }

    static void stop() {
        MAIN.removeCallbacks(LOOK);
    }

    // A Bluetooth device came or went
    static void changed() {

        if (ctx == null) {
            return;
        }

        String now = wanted();

        // Back within the wait, or a device that asks for the same
        if (now.equals(rule)) {

            MAIN.removeCallbacks(LOOK);
            return;
        }

        soon(now.isEmpty() ? Math.max(GONE_MS, holdUntil - System.currentTimeMillis()) : COME_MS);
    }

    // The choices or the tunnel's name changed in the settings
    static void settingsChanged(Context c) {

        MAIN.post(() -> {

            ctx = c.getApplicationContext();

            if (!wanted().equals(rule)) {
                soon(COME_MS);
            }
        });
    }

    // Reconnect Bluetooth starts, the device going away for it counts for
    // nothing
    static void hold() {

        MAIN.post(() -> {

            holdUntil = System.currentTimeMillis() + RECONNECT_HOLD_MS;

            if (ctx != null) {
                changed();
            }
        });
    }

    private static void soon(long ms) {

        MAIN.removeCallbacks(LOOK);
        MAIN.postDelayed(LOOK, ms);
    }

    // What the devices connected now ask for
    private static String wanted() {

        if (WebViewSettings.wgTunnel(ctx).isEmpty()) {
            return "";
        }

        Set<String> on = new HashSet<>();
        Set<String> off = new HashSet<>();

        for (Map.Entry<String, String> e : WebViewSettings.wgBtDevices(ctx).entrySet()) {
            (OFF.equals(e.getValue()) ? off : on).add(e.getKey());
        }

        if (BtWatch.anyConnected(off)) {
            return OFF;
        }

        return BtWatch.anyConnected(on) ? ON : "";
    }

    private static void look() {

        if (ctx == null) {
            return;
        }

        String now = wanted();

        if (now.equals(rule) && !(now.isEmpty() && !owed().isEmpty())) {
            return;
        }

        String was = rule;

        rule = now;

        if (now.isEmpty()) {

            putBack();
            return;
        }

        // Where the tunnel stood is kept for when the device has gone, also
        // over a restart of the app
        if (was.isEmpty() && owed().isEmpty()) {
            owe(WireGuard.upOrComing(ctx));
        }

        Hub.note("WireGuard", "a Bluetooth device set to have it " + now + " is connected");

        if (ON.equals(now)) {

            // The public address steps aside, which turns the tunnel on
            // once it has gone
            if (CarVpn.activeAddress() != null) {
                PlayerService.settingsChanged();
            } else if (!WireGuard.tunnelUp(ctx) || WireGuard.goingDown()) {
                WireGuard.turn(ctx, true);
            }

            return;
        }

        // The public address comes by itself, WireGuard off before it
        if (PlayerService.publicComing()) {
            PlayerService.settingsChanged();
        } else if (WireGuard.upOrComing(ctx)) {
            WireGuard.turn(ctx, false);
        }
    }

    // No device asks for anything any more: the public address if it is
    // due, else the tunnel as it would have been without the device
    private static void putBack() {

        String back = owed();

        WebViewSettings.prefs(ctx).edit().remove(WebViewSettings.WG_BT_OWED).apply();
        Hub.note("WireGuard", "no Bluetooth device with a choice of its own is connected, as the settings say again");

        if (WebViewSettings.wgTunnel(ctx).isEmpty() || PlayerService.publicComing()) {

            PlayerService.settingsChanged();
            return;
        }

        if (CarVpn.activeAddress() != null) {
            return;
        }

        if (ON.equals(back) && !WireGuard.tunnelUp(ctx)) {
            WireGuard.turn(ctx, true);
        } else if (OFF.equals(back) && WireGuard.upOrComing(ctx)) {
            WireGuard.turn(ctx, false);
        }

        // The status that says a device keeps the public address away
        PlayerService.settingsChanged();
    }

    private static String owed() {
        return WebViewSettings.prefs(ctx).getString(WebViewSettings.WG_BT_OWED, "");
    }

    private static void owe(boolean up) {
        WebViewSettings.prefs(ctx).edit().putString(WebViewSettings.WG_BT_OWED, up ? ON : OFF).apply();
    }

    // Whether a connected device keeps the public address away
    static boolean keepsOn() {
        return ON.equals(rule);
    }

    // What a connected device asks for, for the settings: on, off or empty
    static String asked() {
        return rule;
    }

    // The settings would turn the tunnel on now, the public address having
    // gone. Remembered while a device has a say, and whether to leave it
    static boolean leaveDown() {

        if (rule.isEmpty() || ctx == null) {
            return false;
        }

        owe(true);

        if (OFF.equals(rule)) {

            Hub.note("WireGuard", "stays off, a Bluetooth device set to have it off is connected");
            return true;
        }

        return false;
    }

    // Switched by hand while a device has a say: so it stays after it too
    static void byHand(boolean up) {

        if (!rule.isEmpty() && ctx != null) {
            owe(up);
        }
    }
}
