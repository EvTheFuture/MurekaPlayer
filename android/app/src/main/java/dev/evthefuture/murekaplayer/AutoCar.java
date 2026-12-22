/*
 * Mureka Player - load and play all Mureka songs of an account
 * Android host, the connection to a car with Android Auto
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

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

// Whether the device is connected to a car's screen with Android Auto now,
// as Android Auto itself tells it. What is only right on such a screen, the
// extra buttons and no cover sent twice, goes by this, so a car or a speaker
// on Bluetooth alone gets everything as it always did
final class AutoCar {

    // Android Auto's own answer, as the androidx.car.app library reads it
    private static final Uri STATE = Uri.parse("content://androidx.car.app.connection");
    private static final String STATE_COLUMN = "CarConnectionState";
    private static final String CHANGED = "androidx.car.app.connection.action.CAR_CONNECTION_UPDATED";

    // 0 not connected, 1 a car running Android itself, 2 Android Auto
    private static final int PROJECTION = 2;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORK = Executors.newSingleThreadExecutor();

    private static volatile boolean connected = false;
    private static boolean watching = false;

    private AutoCar() {
    }

    static boolean connected() {
        return connected;
    }

    // Followed for as long as the process lives. Main thread
    static void watch(Context c) {

        final Context app = c.getApplicationContext();

        if (!watching) {

            watching = true;

            BroadcastReceiver changed = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    look(app);
                }
            };

            try {

                if (Build.VERSION.SDK_INT >= 33) {
                    app.registerReceiver(changed, new IntentFilter(CHANGED), Context.RECEIVER_EXPORTED);
                } else {
                    app.registerReceiver(changed, new IntentFilter(CHANGED));
                }
            } catch (RuntimeException e) {
                Hub.note("Auto", "Android Auto's connection cannot be followed, " + e.getMessage());
            }
        }

        look(app);
    }

    // Asked anew, off the main thread, since another app answers
    static void look(Context c) {

        final Context app = c.getApplicationContext();

        WORK.execute(() -> {

            final int said = ask(app);

            // No answer this time, not a word of a car that went
            if (said < 0) {
                return;
            }

            final boolean now = said == PROJECTION;

            MAIN.post(() -> {

                if (now == connected) {
                    return;
                }

                connected = now;
                Hub.note("Auto", now ? "connected to a car with Android Auto" : "Android Auto disconnected");
                PlayerService.autoChanged(now);
            });
        });
    }

    // One of the states above, -1 when nothing answers
    private static int ask(Context app) {

        try (Cursor cur = app.getContentResolver().query(STATE, new String[] { STATE_COLUMN }, null, null, null)) {

            if (cur == null || !cur.moveToNext()) {
                return -1;
            }

            int at = cur.getColumnIndex(STATE_COLUMN);

            return at < 0 ? -1 : cur.getInt(at);
        } catch (RuntimeException e) {

            // No Android Auto on the device, or it is being updated
            return -1;
        }
    }
}
