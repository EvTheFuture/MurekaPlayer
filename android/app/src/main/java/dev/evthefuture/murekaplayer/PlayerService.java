/*
 * Mureka Player - load and play all Mureka songs of an account
 * Android host, keeps playing in the background and owns the media controls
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

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.AudioTrack;
import android.media.MediaDescription;
import android.media.MediaMetadata;
import android.media.VolumeProvider;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.VpnService;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.KeyEvent;

import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

// A foreground service, so Android keeps the app and its WebView running with
// the screen off. It owns the media session, which is what the lock screen,
// Bluetooth, the steering wheel buttons and the web view's now playing talk to,
// and it runs the small web server the browser showing the web view connects to
public class PlayerService extends Service implements Hub.Listener {

    static final int PORT = 8080;

    private static final String CHANNEL = "playback";
    private static final String CHANNEL_SIGNIN = "signin";
    private static final String CHANNEL_CHAT = "chat";
    private static final int NOTIFICATION_ID = 1;
    private static final int SIGNIN_ID = 2;
    private static final int CHAT_ID = 3;

    // Started by BootReceiver, the phone just started or the app was updated
    static final String ACTION_BOOT = "boot";

    private static final String ACTION_TOGGLE = "toggle";
    private static final String ACTION_NEXT = "next";
    private static final String ACTION_PREV = "prev";
    private static final String ACTION_QUIT = "quit";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    // The running service, for the settings panel and the VPN to reach
    private static PlayerService instance;

    // Held for a while after each request from a web view, so a phone left
    // left alone and gone to sleep wakes up for the web view and stays up
    // while it is in use, even with the music paused
    private PowerManager.WakeLock clientLock;

    private final Handler main = MAIN;
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private MediaSession session;

    // The volume buttons outside the app: while more steps and the
    // buttons are on, the session takes the volume itself, 0 to 100, so
    // Android sends the buttons here even with the screen off
    private VolumeProvider keysProvider;
    private WebViewServer server;

    // Android's word on each hotspot change, for the public address that
    // follows the hotspot, and the state it last gave: on, off, or empty
    // before it has said anything
    private BroadcastReceiver hotspotWatcher;
    private volatile String apState = "";
    private MdnsResponder mdns;
    private WifiManager.MulticastLock multicastLock;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    // What is showing now, so the notification and the metadata are only
    // rebuilt when something the user can see has changed
    private String title = "";
    private String subtitle = "";
    private long durationMs = 0;
    // Read by the web view's bridge thread too, for Reconnect Bluetooth
    private volatile boolean playing = false;
    private String shownKey = "";
    private String metaKey = "";

    // Whether the player was playing at the last state, and whether it asks
    // for the cover to be sent again when it picks up
    private boolean wasPlaying = false;
    private boolean artOnResume = false;

    // The cover sent again a moment after a Bluetooth output connects. A
    // head unit fetches the cover by itself as it connects, and one was
    // seen to grey the cover out and let go of its cover connection when
    // the loading cover and the real one followed right after
    private boolean artOnConnect = false;

    // When a Bluetooth output last connected, and for how long after it a
    // resume sends no cover again: the head unit is fetching it just then.
    // The app starting counts as one, after an update a head unit that
    // stayed connected gets the song from a new media session
    private long btConnectedAt = System.currentTimeMillis();
    private static final long CONNECT_QUIET_MS = 15000;

    // Pause when the Bluetooth output the music plays on goes away, and
    // whether the music plays in a browser rather than on the phone
    private boolean pauseOnDisconnect = false;
    private volatile boolean soundInBrowser = false;

    // Start playing when a Bluetooth output connects: never, if it was
    // playing when the last one went away, or always. Android reports the
    // outputs already there as soon as the watcher is set up, which is not
    // a connection, so that first report is skipped
    private String playOnConnect = "never";

    // Playing when a reconnect of the Bluetooth output was asked for, so it
    // plays on when the output is back whatever the setting above says
    private boolean resumeAfterReconnect = false;
    private static final long RESUME_AFTER_RECONNECT_MS = 1500;

    // How the head unit's cover connection was when last looked at, null
    // for not yet since Bluetooth connected, and how long a head unit gets
    // to open it or to fetch a cover before it is looked at
    private static final Object COVER_LOCK = new Object();
    private static final long COVER_FETCH_MS = 2500;
    private static final long COVER_OPEN_MS = 12000;
    private String coverClients = null;

    // What the cover connection did, newest last, with Bluetooth coming and
    // going between, for the settings to show whether the car ever opens
    // it. Guarded by COVER_LOCK
    private final ArrayDeque<String> coverHistory = new ArrayDeque<>();
    private static final int COVER_HISTORY_KEEP = 60;
    private long coverCheckedAt = 0;

    // While a Bluetooth output is connected the connection is looked at
    // this often, so a car that opens it late, or never, shows. Also after
    // an update with the car connected, which no connection event tells
    private static final long COVER_WATCH_MS = 30000;
    private boolean firstDeviceReport = true;

    // Android's warning before loud music, kept away while the setting is
    // on: Android is told it was confirmed, as its OK does, through the
    // hotspot helper. When the setting is switched on, when a Bluetooth
    // output connects and every half hour while the music plays, sooner
    // after a try that did not work. Android asks again only after about 20
    // hours of loud music, so most tries change nothing
    private static final long LOUD_EVERY_MS = 30 * 60 * 1000L;
    private static final long LOUD_RETRY_MS = 2 * 60 * 1000L;
    private boolean noLoudWarning = false;
    private boolean loudKnown = false;
    private long loudTriedAt = 0;
    private volatile boolean loudOk = false;
    private final ExecutorService loud = Executors.newSingleThreadExecutor();

    // Whether the music played as the last Bluetooth output went away, kept
    // on disk so a restart of the app in between does not lose it
    private static final String BT_PREFS = "bluetooth";
    private static final String BT_WAS_PLAYING = "wasPlaying";
    private AudioDeviceCallback deviceWatcher;

    // Android sends Bluetooth and headset buttons to the app that last
    // played sound. A voice assistant or another app speaking in the car
    // takes them over, and they stay there until this app plays again. So
    // once such a short sound is over, or a Bluetooth output connects, a
    // fraction of a second of silence is played to take them back
    private AudioManager.AudioPlaybackCallback soundWatcher;
    private int othersSounding = 0;
    private long othersSince = 0;
    private long ownChange = 0;
    private long lastClaim = 0;
    private long claimUntil = 0;
    private static final long CLAIM_AFTER_MAX_MS = 3 * 60 * 1000L;
    private static final long CLAIM_GAP_MS = 10 * 1000L;
    private static final long OWN_CHANGE_MS = 3000;
    private static final int CLAIM_SILENCE_MS = 300;

    // The cover of the playing song, fetched once per song. The address is
    // read on the cover thread too, to drop a fetch a newer song made stale
    private volatile String artUrl = "";
    private Bitmap art;

    // A new song is sent once its cover and length are here, or when this
    // runs out: sent first without them, the cover came as a change to a
    // song already sent, which a head unit may skip as the same song
    private long artWaitUntil = 0;
    private static final long ART_WAIT_MS = 1500;

    // While the loading cover is out and the real one is waiting to follow:
    // nothing else is sent meanwhile, the real cover takes what changed
    private boolean artSwapping = false;

    // Set as the service ends: a late cover, or a real cover still waiting
    // to follow the loading one, sends nothing to the released session
    private boolean destroyed = false;

    // A picture sent in between when the cover is sent again, so the real
    // cover after it is a change a head unit cannot skip. Drawn once, when
    // first needed
    private Bitmap loadingArt;

    // Counts the covers sent, so a newer send cancels a real cover still
    // waiting to follow the loading one
    private int artRound = 0;

    // Counts the songs sent to the media session, part of what tells the
    // notification is due again
    private int metaSent = 0;

    // How long the loading cover stays before the real one follows, time
    // for the head unit to fetch it
    private static final long ART_SWAP_MS = 2000;

    // How the cover is sent again, the player's setting under Developer:
    // "art" changes only the picture, "id" sends the loading cover as if it
    // were another song and the real cover as the song again, "title" also
    // adds a space to the title with the loading cover. Android only tells
    // the head unit about a new cover when the song's text changes, and in
    // a car tried only "title" brought a new cover, so it is the default.
    // And the playing song's id, for the song's identity
    private String coverResend = "title";
    private String songId = "";

    // Whether the foreground state has been claimed, and with which types
    private int foregroundTypes = 0;

    // Whether the sign in notification is showing
    private boolean signinShown = false;

    // The web view addresses, looked up again now and then since the hotspot
    // may be switched on after the app started
    private List<String> addresses;
    private long addressesAt = 0;

    @Override
    @SuppressWarnings("deprecation")
    public void onCreate() {

        super.onCreate();
        CarVpn.init(this);
        main.postDelayed(this::watchCover, 20000);

        // Old downloads cleared, an update just made said in the log, and
        // new versions looked for at most every six hours
        AppUpdater.start(this);

        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL, "Playback", NotificationManager.IMPORTANCE_LOW);

        channel.setShowBadge(false);
        nm.createNotificationChannel(channel);

        // Asking to sign in is worth a sound and a heads up, playback is not
        NotificationChannel signin = new NotificationChannel(CHANNEL_SIGNIN, "Sign in",
            NotificationManager.IMPORTANCE_HIGH);

        nm.createNotificationChannel(signin);

        // Being mentioned in the room's chat, a heads up as well
        nm.createNotificationChannel(new NotificationChannel(CHANNEL_CHAT, "Chat mentions",
            NotificationManager.IMPORTANCE_HIGH));

        // The phone's media volume, so the web view can show and move it
        SysVolume.start(this);

        // Bluetooth coming back wants the song and its cover again
        watchAudioDevices();
        watchOtherSound();
        watchA2dp();

        session = new MediaSession(this, "MurekaPlayer");
        // Play, skips and seeks from here first take the sound back from a
        // browser: they come from Bluetooth, a steering wheel or the lock
        // screen, so the music is wanted from the phone. Pause does not, a
        // car pausing the phone as it switches to a browser must not undo
        // the switch
        session.setCallback(new MediaSession.Callback() {

            // A hardware button, from Bluetooth, a headset or a steering
            // wheel, before Android turns it into one of the calls below.
            // Only noted for the debug overlay, Android still handles it
            @Override
            public boolean onMediaButtonEvent(Intent intent) {

                KeyEvent key = keyOf(intent);

                if (key != null) {
                    Hub.note("Media", "Media button " + KeyEvent.keyCodeToString(key.getKeyCode())
                        + (key.getAction() == KeyEvent.ACTION_DOWN ? " down" : " up")
                        + (key.getRepeatCount() > 0 ? " repeat " + key.getRepeatCount() : ""));
                }

                return super.onMediaButtonEvent(intent);
            }

            @Override
            public void onPlay() {

                Hub.note("Media", "Media session: play");

                // From a car, whose connection may have started the app:
                // played once the player has loaded and has a song
                if (AutoCar.connected()) {

                    autoReady();

                    if (!Hub.running() || title.isEmpty()) {

                        autoPlay("search", "");
                        return;
                    }
                }

                Hub.command("takeSound", null);
                Hub.command("play", null);
            }

            @Override
            public void onPause() {

                Hub.note("Media", "Media session: pause");
                Hub.command("pause", null);
            }

            @Override
            public void onStop() {

                Hub.note("Media", "Media session: stop");
                Hub.command("pause", null);
            }

            @Override
            public void onSkipToNext() {

                Hub.note("Media", "Media session: next");
                Hub.command("takeSound", null);
                Hub.command("next", null);
            }

            @Override
            public void onSkipToPrevious() {

                Hub.note("Media", "Media session: previous");
                Hub.command("takeSound", null);
                Hub.command("prev", null);
            }

            @Override
            public void onSeekTo(long pos) {

                Hub.note("Media", "Media session: seek to " + pos + " ms");
                Hub.command("takeSound", null);
                Hub.command("seek", pos / 1000.0);
            }

            // A song or a list picked on a car's screen
            @Override
            public void onPlayFromMediaId(String mediaId, Bundle extras) {

                Hub.note("Media", "Media session: play " + mediaId);

                if (mediaId != null && !AUTO_NOTHING.equals(mediaId)) {
                    autoPlay("play", mediaId);
                }
            }

            // Asked for by voice, with no words for just music
            @Override
            public void onPlayFromSearch(String query, Bundle extras) {

                Hub.note("Media", "Media session: play \"" + query + "\"");
                autoPlay("search", query == null ? "" : query);
            }

            // The extra buttons on a car's screen
            @Override
            public void onCustomAction(String action, Bundle extras) {

                Hub.note("Media", "Media session: " + action);

                if (AUTO_LIKE.equals(action)) {
                    Hub.command("like", null);
                } else if (AUTO_SHUFFLE.equals(action)) {
                    Hub.command("shuffle", null);
                } else if (AUTO_REPEAT.equals(action)) {
                    Hub.command("repeat", null);
                } else if (AUTO_NIGHT.equals(action)) {
                    Hub.command("nightNow", null);
                }
            }

            // A song picked in the queue beside the playing song
            @Override
            public void onSkipToQueueItem(long id) {

                Hub.note("Media", "Media session: queue item " + id);

                for (MediaSession.QueueItem q : autoQueue) {

                    if (q.getQueueId() == id && q.getDescription().getMediaId() != null) {

                        autoPlay("play", q.getDescription().getMediaId());
                        return;
                    }
                }
            }

            // Not used for anything yet, noted so the debug overlay shows
            // what a car or headset sends
            @Override
            public void onFastForward() {
                Hub.note("Media", "Media session: fast forward, not used");
            }

            @Override
            public void onRewind() {
                Hub.note("Media", "Media session: rewind, not used");
            }
        });
        session.setSessionActivity(openAppIntent());
        session.setActive(true);

        // The same session for Android Auto, waiting for it when a car
        // started this service
        AutoService.session(session.getSessionToken());

        // The volume buttons already moving more steps from before
        applyVolumeKeys();

        PowerManager pm = getSystemService(PowerManager.class);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MurekaPlayer:playback");
        wakeLock.setReferenceCounted(false);
        clientLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MurekaPlayer:webview");
        clientLock.setReferenceCounted(false);

        WifiManager wm = getApplicationContext().getSystemService(WifiManager.class);
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "MurekaPlayer:stream");
        wifiLock.setReferenceCounted(false);

        // Multicast has to be allowed through before the name can be
        // answered on Wi-Fi, a hotspot does not need it but it does no harm
        multicastLock = wm.createMulticastLock("MurekaPlayer:mdns");
        multicastLock.setReferenceCounted(false);

        try {
            multicastLock.acquire();
        } catch (RuntimeException e) {
            // Without it the name only works on the hotspot
        }

        server = new WebViewServer(this, PORT);
        server.start();

        instance = this;

        // Whether a car's screen shows the player
        AutoCar.watch(this);

        if (AutoCar.connected()) {
            autoReady();
        }

        // Power saving, following the charger or chosen Bluetooth devices
        ChargeWatch.start(this);

        // The hotspot name and password once typed for Shizuku, not needed
        // any more
        WebViewSettings.dropRetired(this);

        // The hotspot helper started through wireless debugging when the
        // hotspot settings need it, after a restart of the phone too
        HelperStart.atStart(this);

        // The public address can follow the hotspot, so each change to it
        // brings the settings in line again
        hotspotWatcher = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {

                // A hotspot going off with a tunnel named, but the public
                // address set to stay on, says so, else nothing happens
                // and nothing says why. Not for the last state Android
                // hands over when the watch starts
                int st = intent.getIntExtra("wifi_state", -1);

                // The state from Android's own word, taken as it is. Asked
                // for again later, the hotspot's network can still look up
                // while it is being switched off, which took switching it
                // off for switching it on. Switching on counts as on,
                // switching off as off
                if (st == 12 || st == 13) {
                    apState = "on";
                } else if (st == 10 || st == 11 || st == 14) {
                    apState = "off";
                }

                Hub.note("Hotspot", "Android says the hotspot is " + apWord(st));

                // Failed just after the player switched it on, tried again
                if (st == 14 && !isInitialStickyBroadcast()) {
                    Hotspot.failed(context);
                }

                // The hotspot changing takes the internet away for a moment,
                // which the player does not need to announce
                if (!isInitialStickyBroadcast()) {
                    WireGuard.quiet();
                }

                if (st == 11 && !isInitialStickyBroadcast() && !WebViewSettings.wgTunnel(context).isEmpty()
                    && WebViewSettings.vpnEnabled(context) && !WebViewSettings.vpnHotspotOnly(context)) {

                    WireGuard.tell(context, "The hotspot is off, but the public address stays on, so WireGuard"
                        + " stays off. Switch on Only while the hotspot is on in the settings", false);
                }

                // Off with the public address down already, it never came
                // or went some other way, WireGuard still comes back
                if (st == 11 && !isInitialStickyBroadcast() && WebViewSettings.vpnHotspotOnly(context)
                    && !WebViewSettings.vpnExternal(context) && CarVpn.activeAddress() == null) {
                    WireGuard.upSoon(context);
                }

                applySettings();
            }
        };

        try {

            IntentFilter filter = new IntentFilter("android.net.wifi.WIFI_AP_STATE_CHANGED");

            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(hotspotWatcher, filter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(hotspotWatcher, filter);
            }
        } catch (RuntimeException e) {
            hotspotWatcher = null;
        }

        // The local name for other devices and the web view's fixed address
        applySettings();

        Hub.addListener(this);
    }

    // The key inside a media button intent. Android 13 has a typed way to
    // read it, older versions only the untyped one
    @SuppressWarnings("deprecation")
    private static KeyEvent keyOf(Intent intent) {

        if (intent == null) {
            return null;
        }

        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent.class);
        }

        return intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
    }

    // The background work stopped by the power saving: the covers fetched
    // ahead, the player's own background reading and caching, and the locks
    // keeping the CPU and Wi-Fi awake. The web view's server keeps running,
    // so a browser can still connect, at home on a computer say, and while
    // one is connected nothing is stopped. The music, playing or not, keeps
    // its own lock. quietWanted is what the power saving asks for, quiet
    // what is in force. With quietIdle it waits until nothing is in use:
    // no music playing and the hotspot off, looked at with the player's
    // states and every few seconds
    private boolean quietWanted = false;
    private boolean quietIdle = false;
    private boolean quiet = false;
    private long quietLookAt = 0;
    private static final long QUIET_LOOK_MS = 5000;

    static void setQuiet(boolean on, boolean idleOnly) {

        MAIN.post(() -> {

            if (instance != null) {

                instance.quietWanted = on;
                instance.quietIdle = on && idleOnly;
                instance.applyQuiet();
            }
        });
    }

    // Whether the background work is stopped right now
    static boolean quietNow() {
        return instance != null && instance.quiet;
    }

    // A browser of the web view came or went
    static void clientsChanged() {

        MAIN.post(() -> {

            if (instance != null && instance.quietWanted) {
                instance.applyQuiet();
            }
        });
    }

    private void applyQuiet() {

        int browsers = Hub.clients();
        boolean hotspotOn = false;

        quietLookAt = System.currentTimeMillis();

        // The hotspot only asked about when it matters, it is a broadcast
        // looked up each time
        if (quietWanted && quietIdle && browsers == 0 && !playing) {
            hotspotOn = "on".equals(Hotspot.liveState(this));
        }

        boolean busy = quietIdle && (playing || hotspotOn);
        boolean on = quietWanted && browsers == 0 && !busy;

        if (on == quiet) {
            return;
        }

        if (quietWanted) {

            String why = browsers > 0 ? "a browser connected" : playing ? "the music plays" : "the hotspot is on";

            Hub.note("Power", on ? (quietIdle ? "nothing in use" : "no browser connected") + ", the background work stops"
                : why + ", the background work goes on");
        }

        quiet = on;
        CoverCache.setPaused(on);
        Hub.command("quiet", on);

        if (on) {

            if (!playing) {

                wakeLock.release();
                wifiLock.release();
            }

            if (clientLock != null) {
                clientLock.release();
            }
        }

        updateNotification();
    }

    // A web view setting changed in the player's settings panel
    static void settingsChanged() {

        MAIN.post(() -> {

            if (instance != null) {
                instance.applySettings();
            }
        });
    }

    // The VPN came up, went down or changed, show it in the notification.
    // The phone stays awake for WireGuard only while the tunnel is its
    static void carChanged() {

        MAIN.post(() -> {

            if (instance != null) {

                WireGuard.keepReachable(instance);
                instance.updateNotification();
            }
        });
    }

    // A web view asked for something. The CPU stays awake for a minute and
    // a half after the last request, the web view asks at least every half
    // minute while it is open, so it is awake exactly while one is in use
    // A command for the player, from a Bluetooth button, the steering wheel,
    // the lock screen or a web view. With the music paused the phone holds
    // nothing awake, and a phone that has gone to sleep hands the command to
    // the page and sleeps again before the page gets to run it. It then ran
    // only once the screen was unlocked. Held for a while, the page gets the
    // time to start the music, and playing holds the phone awake by itself
    // The session's volume as more steps and the buttons are now
    static void volumeKeys() {

        MAIN.post(() -> {

            PlayerService s = instance;

            if (s != null && s.session != null) {
                s.applyVolumeKeys();
            }
        });
    }

    private void applyVolumeKeys() {

        // Not with Android Auto, which takes a volume of the session's own
        // for music played on another device, and says so on the screen.
        // The car has its own volume there
        if (!SysVolume.buttonsOn() || AutoCar.connected()) {

            if (keysProvider != null) {

                keysProvider = null;
                session.setPlaybackToLocal(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build());
                Hub.note("Volume", "the volume buttons outside the app go back to Android");
            }

            return;
        }

        int pct = Math.max(0, Math.min(100, Math.round(SysVolume.finePct())));

        if (keysProvider != null) {

            if (keysProvider.getCurrentVolume() != pct) {
                keysProvider.setCurrentVolume(pct);
            }

            return;
        }

        keysProvider = new VolumeProvider(VolumeProvider.VOLUME_CONTROL_ABSOLUTE, 100, pct) {

            @Override
            public void onAdjustVolume(int direction) {

                if (direction == AudioManager.ADJUST_RAISE || direction == AudioManager.ADJUST_LOWER) {
                    SysVolume.nudge(direction == AudioManager.ADJUST_RAISE ? 1 : -1, false);
                }
            }

            // Android's slider has whole percents only: the level it shows,
            // handed back, leaves a finer level under the first step as it is
            @Override
            public void onSetVolumeTo(int volume) {

                if (volume == Math.round(SysVolume.finePct())) {
                    return;
                }

                SysVolume.setFine(true, Math.max(0, Math.min(100, volume)));
            }
        };
        session.setPlaybackToRemote(keysProvider);
        Hub.note("Volume", "the volume buttons outside the app move more steps, at " + pct + "%");
    }

    static void commandArrived() {

        PlayerService s = instance;

        if (s != null && s.clientLock != null) {
            s.clientLock.acquire(90 * 1000L);
        }
    }

    static void webViewActive() {

        PlayerService s = instance;

        // Even with the power saving on: a browser connecting ends it, and
        // the phone must stay awake long enough to see that
        if (s != null && s.clientLock != null) {
            s.clientLock.acquire(90 * 1000L);
        }
    }

    // Where other devices can open the web view, for the About page
    static JSONArray webAddresses() {

        PlayerService s = instance;

        return s != null && s.server != null ? s.server.describeAddresses(PORT) : new JSONArray();
    }

    static String mdnsStatus() {

        PlayerService s = instance;

        return s != null && s.mdns != null ? s.mdns.status() : "off";
    }

    // Android's hotspot states in words, for the debug log
    private static String apWord(int st) {

        switch (st) {
            case 10:
                return "switching off";
            case 11:
                return "off";
            case 12:
                return "switching on";
            case 13:
                return "on";
            case 14:
                return "failed";
            default:
                return "in state " + st;
        }
    }

    // Whether the app's own VPN is to hold the public address: all the time
    // or only while the hotspot is on, and never while a Bluetooth device
    // set to have WireGuard on is connected
    private boolean publicWanted() {

        if (!WebViewSettings.vpnEnabled(this) || BtTunnel.keepsOn()) {
            return false;
        }

        String ap = apState.isEmpty() ? Hotspot.liveState(this) : apState;

        return !WebViewSettings.vpnHotspotOnly(this) || "on".equals(ap);
    }

    // Whether the public address is due and not up yet, and can come. Main
    // thread only
    static boolean publicComing() {

        return instance != null && !WebViewSettings.vpnExternal(instance) && CarVpn.activeAddress() == null
            && instance.publicWanted() && VpnService.prepare(instance) == null;
    }

    // Bring the name and the VPN in line with the settings. Only what
    // changed is restarted
    private void applySettings() {

        String name = WebViewSettings.mdnsName(this);

        if (mdns == null || !mdns.name().equals(name)) {

            if (mdns != null) {
                mdns.stop();
            }

            mdns = new MdnsResponder(name);
            mdns.start();
        }

        // The public address from another VPN: this app runs none of its
        // own and leaves that VPN, WireGuard or other, alone
        if (WebViewSettings.vpnExternal(this)) {

            if (CarVpn.activeAddress() != null) {

                Hub.note("Web view", "the public address now comes from another VPN, the app's own VPN stops");
                startCarVpn(CarVpn.ACTION_STOP);

                // The WireGuard tunnel named, taken down for the app's own
                // VPN before, comes back
                WireGuard.upSoon(this);
            }

            CarVpn.setStatus(CarVpn.publicAddress() != null ? "from another VPN"
                : "waiting for another VPN to have the address");
            WireGuard.keepReachable(this);
            updateNotification();
            return;
        }

        // The public address, all the time or only while the hotspot is on
        boolean hotspotOnly = WebViewSettings.vpnHotspotOnly(this);
        String ap = apState.isEmpty() ? Hotspot.liveState(this) : apState;
        boolean wanted = publicWanted();

        if (hotspotOnly && WebViewSettings.vpnEnabled(this)) {
            Hub.note("WireGuard", "the hotspot is " + (ap.isEmpty() ? "unknown" : ap) + ", the public address is "
                + (CarVpn.activeAddress() != null ? "up" : "down") + (wanted ? " and wanted" : " and not wanted"));
        }

        if (wanted) {

            // Without the permission the settings panel asks for it, a
            // service cannot show the question itself
            if (VpnService.prepare(this) == null) {

                // WireGuard is asked to step aside first, and the public
                // address starts once its VPN has gone. Already up, the
                // address is only moved when it changed
                if (CarVpn.activeAddress() == null) {
                    WireGuard.downThen(this, () -> startCarVpn(CarVpn.ACTION_START));
                } else {
                    startCarVpn(CarVpn.ACTION_START);
                }
            } else if (CarVpn.activeAddress() == null) {
                CarVpn.setStatus("needs permission, switch it off and on in the settings");
            }
        } else if (CarVpn.activeAddress() != null) {

            // Gone, so the WireGuard tunnel comes back
            Hub.note("WireGuard", BtTunnel.keepsOn() ? "the public address goes, for a Bluetooth device"
                : hotspotOnly ? "the hotspot is off, the public address goes"
                : "the public address is switched off");
            startCarVpn(CarVpn.ACTION_STOP);
            WireGuard.upSoon(this);
        } else if (WebViewSettings.vpnEnabled(this) && BtTunnel.keepsOn()) {

            if (!CarVpn.BT_WAIT.equals(CarVpn.status())) {
                CarVpn.setStatus(CarVpn.BT_WAIT);
            }
        } else if (WebViewSettings.vpnEnabled(this) && hotspotOnly) {

            if (!"waiting for the hotspot".equals(CarVpn.status())) {
                CarVpn.setStatus("waiting for the hotspot");
            }
        } else if (!"off".equals(CarVpn.status())) {
            CarVpn.setStatus("off");
        }

        WireGuard.keepReachable(this);
        updateNotification();
    }

    private void startCarVpn(String action) {

        try {
            startService(new Intent(this, CarVpn.class).setAction(action));
        } catch (RuntimeException e) {
            CarVpn.setStatus("could not start: " + e.getMessage());
        }
    }

    // The player's WebView. Built after the service is safely in the
    // foreground, and never allowed to take the service down with it, since
    // the web view has to work even if the page itself will not start
    private void ensurePlayer() {

        if (PlayerWeb.exists()) {
            return;
        }

        try {
            PlayerWeb.get(this);
        } catch (Throwable t) {

            main.postDelayed(this::ensurePlayer, 5000);
        }
    }

    // Claim the foreground state, or widen it. Android 15 does not let a boot
    // start claim media playback, so a boot start is a special use service
    // until the app is opened, which then adds media playback. The music
    // plays either way, the type only tells Android what the service is for
    private void goForeground(boolean fromBoot) {

        int types = fromBoot
            ? ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            : ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK | ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;

        // A boot start after the app already claimed more keeps what it has
        if (foregroundTypes != 0 && (foregroundTypes | types) == foregroundTypes) {
            return;
        }

        foregroundTypes |= types;

        try {
            startForeground(NOTIFICATION_ID, buildNotification(), foregroundTypes);
        } catch (RuntimeException e) {

            // Refused, most likely media playback from the background. Fall
            // back to what is always allowed rather than crashing
            foregroundTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
            startForeground(NOTIFICATION_ID, buildNotification(), foregroundTypes);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {

        String action = intent != null ? intent.getAction() : null;

        // Every start must reach startForeground in time, the notification
        // buttons included, so this comes first
        goForeground(ACTION_BOOT.equals(action));
        ensurePlayer();

        if (ACTION_TOGGLE.equals(action)) {
            Hub.command("toggle", null);
        } else if (ACTION_NEXT.equals(action)) {
            Hub.command("next", null);
        } else if (ACTION_PREV.equals(action)) {
            Hub.command("prev", null);
        } else if (ACTION_QUIT.equals(action)) {

            Hub.command("pause", null);
            Hub.quit();
            stopSelf();
        }

        // Brought back by Android if it ever has to stop the service
        return START_STICKY;
    }

    @Override
    public void onDestroy() {

        // Callbacks still waiting on the main thread find it ended and send
        // nothing, a real cover waiting to follow the loading one included
        destroyed = true;
        artRound++;
        Hub.removeListener(this);
        loud.shutdownNow();
        ChargeWatch.stop();
        AirPlay.off("");
        SysVolume.stop();

        if (deviceWatcher != null) {

            AudioManager am = getSystemService(AudioManager.class);

            if (am != null) {
                am.unregisterAudioDeviceCallback(deviceWatcher);
            }

            deviceWatcher = null;
        }

        if (soundWatcher != null) {

            AudioManager am = getSystemService(AudioManager.class);

            if (am != null) {
                am.unregisterAudioPlaybackCallback(soundWatcher);
            }

            soundWatcher = null;
        }

        if (a2dpWatcher != null) {

            try {
                unregisterReceiver(a2dpWatcher);
            } catch (RuntimeException e) {
                // Gone already
            }

            a2dpWatcher = null;
        }

        instance = null;
        AutoService.sessionEnded();
        autoWork.shutdownNow();
        autoQueueWork.shutdownNow();

        if (hotspotWatcher != null) {

            try {
                unregisterReceiver(hotspotWatcher);
            } catch (RuntimeException e) {
                // Not registered after all
            }

            hotspotWatcher = null;
        }

        // The app ends, WireGuard gets the phone's VPN back
        if (CarVpn.activeAddress() != null) {

            startCarVpn(CarVpn.ACTION_STOP);
            WireGuard.upSoon(this);
        }

        if (server != null) {
            server.stop();
        }

        if (mdns != null) {
            mdns.stop();
        }

        if (multicastLock != null && multicastLock.isHeld()) {
            multicastLock.release();
        }

        getSystemService(NotificationManager.class).cancel(SIGNIN_ID);
        session.setActive(false);
        session.release();
        wakeLock.release();
        wifiLock.release();

        if (clientLock != null) {
            clientLock.release();
        }

        io.shutdownNow();
        stopForeground(STOP_FOREGROUND_REMOVE);

        super.onDestroy();
    }

    // Bound only by AutoService, in the same process, to keep this service
    // and its media session while a car is connected
    @Override
    public IBinder onBind(Intent intent) {
        return new Binder();
    }

    // ---- Android Auto

    // The row that only says why a list is empty, and the extra buttons
    static final String AUTO_NOTHING = "nothing";
    private static final String AUTO_LIKE = "like";
    private static final String AUTO_SHUFFLE = "shuffle";
    private static final String AUTO_REPEAT = "repeat";
    private static final String AUTO_NIGHT = "night";

    // How long a word about something that did not work is shown in the car
    private static final long AUTO_SAY_MS = 6000;

    private final ExecutorService autoWork = Executors.newSingleThreadExecutor();
    private String autoText = "";
    private long autoTextUntil = 0;
    private int autoAsking = 0;
    private long lastPositionMs = 0;
    private long lastPositionAt = 0;
    private boolean liked = false;
    private boolean shuffled = false;
    private String repeats = "none";
    private boolean nightOffered = false;
    private boolean night = false;
    private boolean signedOut = false;

    // The queue handed to the car, what the player's went by then, and what
    // it goes by now. Read at most this often, and no longer than this
    private static final long AUTO_QUEUE_EVERY_MS = 2000;
    private static final int AUTO_QUEUE_MAX = 100;
    private final ExecutorService autoQueueWork = Executors.newSingleThreadExecutor();
    private List<MediaSession.QueueItem> autoQueue = new ArrayList<>();
    private String autoQueueSig = "";
    private String autoQueueNow = "";
    private long autoQueueAt = 0;
    private boolean autoQueueGoing = false;

    // The car's own second line, and the sung line in its place when that
    // is on: the song's lines, what they went by then and now, and how much
    // later than the player's clock the song is heard. A line comes up this
    // much before it is sung, to be there in time
    private static final long AUTO_LINE_EARLY_MS = 300;
    private final Runnable autoLineTick = this::showLine;
    private String autoSub = "";
    private boolean autoLyricsOn = false;
    private AutoLyrics autoLyrics = null;
    private String autoLyricsKey = "";
    private String autoLyricsNow = "";
    private boolean autoLyricsGoing = false;
    private long autoHeardMs = 0;
    private String autoLine = "";

    // A car's screen came or went, see AutoCar. Main thread
    static void autoChanged(boolean connected) {

        PlayerService s = instance;

        if (s == null || s.destroyed) {
            return;
        }

        if (connected) {
            s.autoReady();
        } else if (s.playing && !s.soundInBrowser) {

            // The music went out through the car, it is not to go on from
            // the device's own speaker
            Hub.note("Auto", "paused, the car is gone");
            Hub.command("pause", null);
        }

        // Only for the car, a Bluetooth stereo is not to get a queue
        if (!connected) {

            s.autoQueueSig = "";
            s.autoQueue = new ArrayList<>();
            s.session.setQueue(null);
        }

        s.applyVolumeKeys();
        s.updateMetadata();
        s.sendPlaybackState(s.positionNow());
        s.followQueue();
        s.followLyrics();
    }

    // The song's timed lines read when they are wanted and changed, then
    // the sung one shown. Main thread
    private void followLyrics() {

        if (destroyed) {
            return;
        }

        if (!AutoCar.connected() || !autoLyricsOn) {

            autoLyrics = null;
            autoLyricsKey = "";
            showLine();
            return;
        }

        if (!autoLyricsGoing && Hub.running() && !title.isEmpty() && !autoLyricsNow.equals(autoLyricsKey)) {

            autoLyricsGoing = true;
            autoLyricsKey = autoLyricsNow;
            autoQueueWork.execute(() -> {

                final JSONObject got = AutoLists.lines();

                main.post(() -> {

                    autoLyricsGoing = false;

                    if (destroyed) {
                        return;
                    }

                    // Read again with the next state when the song changed
                    // meanwhile or no answer came
                    if (got == null || !got.optString("id", "").equals(songId)) {

                        autoLyricsKey = "";
                        return;
                    }

                    autoLyrics = new AutoLyrics(got);
                    showLine();
                });
            });
        }

        showLine();
    }

    // The line sung now put on the car's screen, and the next one waited for
    private void showLine() {

        main.removeCallbacks(autoLineTick);

        if (destroyed) {
            return;
        }

        String line = "";

        if (autoLyrics != null && autoLyricsOn && AutoCar.connected() && autoLyrics.song.equals(songId)) {

            long at = positionNow() - autoHeardMs + AUTO_LINE_EARLY_MS;
            long next = autoLyrics.nextAfter(at);

            line = autoLyrics.at(at);

            if (playing && next >= 0) {
                main.postDelayed(autoLineTick, Math.max(20, next - at));
            }
        }

        if (line.equals(autoLine)) {
            return;
        }

        autoLine = line;

        // Only the text of what is out already. A song still waiting for its
        // cover takes the line along when it goes out
        if (!artSwapping && metaKey.equals(metaKeyNow())) {
            session.setMetadata(metadataOf(art, false));
        }
    }

    // The second line without the lyrics, the car's own while it is there
    private String secondLine() {
        return AutoCar.connected() && !autoSub.isEmpty() ? autoSub : subtitle;
    }

    // The queue from the playing song on, for the button beside it on the
    // car's screen, read again when the player's changed. Main thread
    private void followQueue() {

        if (destroyed || autoQueueGoing || !AutoCar.connected() || !Hub.running() || title.isEmpty()
            || autoQueueNow.equals(autoQueueSig)) {
            return;
        }

        long wait = autoQueueAt + AUTO_QUEUE_EVERY_MS - SystemClock.elapsedRealtime();

        autoQueueGoing = true;
        main.postDelayed(() -> {

            if (destroyed) {
                return;
            }

            autoQueueSig = autoQueueNow;
            autoQueueAt = SystemClock.elapsedRealtime();

            autoQueueWork.execute(() -> {

                final JSONObject got = AutoLists.list(getApplicationContext(), "queue");

                main.post(() -> {

                    autoQueueGoing = false;
                    takeQueue(got);
                    followQueue();
                });
            });
        }, Math.max(0, wait));
    }

    private void takeQueue(JSONObject got) {

        JSONArray rows = got == null || got.optBoolean("old", false) ? null : got.optJSONArray("items");

        if (destroyed || rows == null || !AutoCar.connected()) {
            return;
        }

        List<MediaSession.QueueItem> items = new ArrayList<>();

        for (int i = 0; i < rows.length() && items.size() < AUTO_QUEUE_MAX; i++) {

            JSONObject o = rows.optJSONObject(i);

            if (o == null) {
                continue;
            }

            items.add(new MediaSession.QueueItem(new MediaDescription.Builder()
                .setMediaId(o.optString("id", ""))
                .setTitle(o.optString("title", ""))
                .setSubtitle(o.optString("sub", ""))
                .setIconUri(AutoCovers.uriOf(this, o.optString("cover", "")))
                .build(), i));
        }

        autoQueue = items;
        session.setQueueTitle("Queue");
        session.setQueue(items);
        sendPlaybackState(positionNow());
    }

    // The playing song's place in the queue handed over, for its mark
    private long autoQueueItem() {

        for (MediaSession.QueueItem q : autoQueue) {

            String id = q.getDescription().getMediaId();

            if (id != null && !songId.isEmpty() && id.endsWith("/" + songId)) {
                return q.getQueueId();
            }
        }

        return MediaSession.QueueItem.UNKNOWN_ID;
    }

    // Where the song is by now, moved on from the last word of it
    private long positionNow() {
        return Math.max(0, lastPositionMs + (playing ? SystemClock.elapsedRealtime() - lastPositionAt : 0));
    }

    // The player there and the service in front, so the music may play with
    // nothing of the app on the device's screen
    private void autoReady() {

        ensurePlayer();

        if (foregroundTypes != 0) {
            return;
        }

        try {
            startForegroundService(new Intent(this, PlayerService.class));
        } catch (RuntimeException e) {

            // Android may refuse it from the background. The car's own
            // connection keeps the app running meanwhile, and Play asks again
            Hub.note("Auto", "the service could not go to the foreground, " + e.getClass().getSimpleName());
        }
    }

    // Something picked or asked for in the car, played by the player as
    // soon as it runs. What went wrong is shown there
    private void autoPlay(final String how, final String what) {

        autoReady();
        Hub.command("takeSound", null);

        // Nothing to show yet, the car says that it is loading meanwhile
        autoAsking++;
        sendPlaybackState(positionNow());

        try {

            autoWork.execute(() -> {

                String wrong;

                try {
                    wrong = AutoLists.play(new JSONObject().put(how, what));
                } catch (JSONException e) {
                    wrong = "";
                }

                final String say = wrong;

                main.post(() -> {

                    autoAsking--;
                    autoSay(say);
                });
            });
        } catch (RejectedExecutionException e) {

            autoAsking--;
            Hub.note("Auto", "the player's service is ending");
        }
    }

    private void autoSay(String text) {

        if (destroyed) {
            return;
        }

        autoText = text;
        autoTextUntil = System.currentTimeMillis() + AUTO_SAY_MS;
        sendPlaybackState(positionNow());

        if (text.isEmpty()) {
            return;
        }

        Hub.note("Auto", "said in the car: " + text);
        main.postDelayed(() -> {

            if (!destroyed && System.currentTimeMillis() >= autoTextUntil) {

                autoText = "";
                sendPlaybackState(positionNow());
            }
        }, AUTO_SAY_MS + 100);
    }

    // What only a car's screen gets with the playback state: heart and
    // shuffle as buttons, and a word about something that did not work
    private void addAuto(PlaybackState.Builder b) {

        if (!AutoCar.connected()) {
            return;
        }

        if (!title.isEmpty()) {

            b.addCustomAction(new PlaybackState.CustomAction.Builder(AUTO_LIKE, liked ? "Remove like" : "Like",
                liked ? R.drawable.ic_auto_heart : R.drawable.ic_auto_heart_off).build());
            b.addCustomAction(new PlaybackState.CustomAction.Builder(AUTO_SHUFFLE, shuffled ? "Shuffle off" : "Shuffle on",
                shuffled ? R.drawable.ic_auto_shuffle : R.drawable.ic_auto_shuffle_off).build());

            boolean one = "one".equals(repeats);
            boolean all = "all".equals(repeats);

            b.addCustomAction(new PlaybackState.CustomAction.Builder(AUTO_REPEAT,
                one ? "Repeat one" : (all ? "Repeat all" : "Repeat off"),
                one ? R.drawable.ic_auto_repeat_one : (all ? R.drawable.ic_auto_repeat : R.drawable.ic_auto_repeat_off)).build());

            if (nightOffered) {
                b.addCustomAction(new PlaybackState.CustomAction.Builder(AUTO_NIGHT, night ? "Night mode off" : "Night mode",
                    night ? R.drawable.ic_auto_night : R.drawable.ic_auto_night_off).build());
            }

            b.setActiveQueueItemId(autoQueueItem());
        }

        if (!autoText.isEmpty()) {
            b.setErrorMessage(autoText);
        } else if (title.isEmpty() && signedOut) {
            b.setErrorMessage("Sign in to Mureka in the app first");
        }
    }

    // A new state from the player, about once a second
    @Override
    public void onState(JSONObject s) {

        title = s.optString("title", "");
        subtitle = s.optString("subtitle", "");
        boolean playedBefore = playing;

        playing = s.optBoolean("playing", false);

        // Waiting for nothing to be in use: the music starting or stopping
        // at once, the hotspot every few seconds
        if (quietWanted && quietIdle
            && (playing != playedBefore || System.currentTimeMillis() - quietLookAt > QUIET_LOOK_MS)) {
            applyQuiet();
        }

        liked = s.optBoolean("liked", false);
        shuffled = s.optBoolean("shuffle", false);
        repeats = s.optString("repeat", "none");
        autoSub = s.optString("autoSub", "");
        autoLyricsOn = s.optBoolean("autoLyrics", false);
        autoLyricsNow = s.optString("partsKey", "");
        autoHeardMs = s.optLong("heardMs", 0);
        nightOffered = s.optBoolean("autoNight", false);
        night = s.optBoolean("nightOn", false);
        autoQueueNow = s.optString("queueSig", "");
        signedOut = "no".equals(s.optString("signedIn", "unknown"));
        artOnResume = s.optBoolean("artOnResume", false);
        artOnConnect = s.optBoolean("artOnConnect", false);
        coverResend = s.optString("coverResend", "title");

        String songBefore = songId;

        songId = s.optString("id", "");

        // The song before's lyrics are not to go out with this one
        if (!songId.equals(songBefore)) {

            autoLyrics = null;
            autoLyricsKey = "";
            autoLine = "";
        }

        pauseOnDisconnect = s.optBoolean("pauseOnDisconnect", false);
        playOnConnect = s.optString("playOnConnect", "never");

        boolean wasNoLoud = noLoudWarning;

        noLoudWarning = s.optBoolean("noLoudWarning", false);

        // Switched on just now, the helper is started for it if need be.
        // On already as the app starts, the helper is waited for
        if (noLoudWarning && !wasNoLoud) {
            quietLoudWarning(loudKnown ? "the setting is on" : "the app started", loudKnown);
        } else if (noLoudWarning && playing
            && System.currentTimeMillis() - loudTriedAt > (loudOk ? LOUD_EVERY_MS : LOUD_RETRY_MS)) {
            quietLoudWarning("as the music plays", false);
        }

        loudKnown = true;
        // Heard in a browser and on the phone at once counts as the phone's
        soundInBrowser = s.optBoolean("carAudio", false) && !s.optBoolean("dual", false);
        durationMs = (long) (s.optDouble("duration", 0) * 1000);

        long positionMs = (long) (s.optDouble("position", 0) * 1000);
        String cover = s.optString("cover", "");

        // The route can also change without a device coming or going, for
        // a call or an output picked by hand, so it is looked at again now
        // and then as the player reports
        if (System.currentTimeMillis() - lastBtCheck > 5000) {
            reportBluetooth();
        }

        // Hold the CPU and the Wi-Fi awake while music plays, let them sleep
        // when it is paused
        if (playing) {

            wakeLock.acquire(6 * 60 * 60 * 1000L);
            wifiLock.acquire();
        } else {

            wakeLock.release();
            wifiLock.release();
        }

        boolean newSong = !cover.equals(artUrl) || !songId.equals(songBefore);

        if (newSong) {

            // A real cover still waiting to follow a loading one is for the
            // song before, it goes no further
            artRound++;
            artSwapping = false;
            artWaitUntil = System.currentTimeMillis() + ART_WAIT_MS;
            main.postDelayed(this::updateMetadata, ART_WAIT_MS + 50);
        }

        if (!cover.equals(artUrl)) {

            artUrl = cover;
            art = null;
            fetchArt(cover);
        }

        updateMetadata();

        // Picking up again after a pause is where a head unit loses the
        // cover, and the metadata is the same as before, so nothing would be
        // sent without this. Not for another song started from a pause, that
        // is news to the head unit already, and not before the cover is here
        if (playing && !wasPlaying && artOnResume && !newSong) {

            if (System.currentTimeMillis() - btConnectedAt < CONNECT_QUIET_MS) {
                Hub.note("Cover", "not sent again for this resume, Bluetooth connected or the app started a moment ago");
            } else {
                resendMetadata();
            }
        }

        // The state after the song, so a car hears of a new song first and
        // then that it plays, from its start
        sendPlaybackState(positionMs);
        followQueue();
        followLyrics();

        // A sound stopping right after this app's own play or pause is
        // most likely its own, so no buttons are taken back for it
        if (playing != wasPlaying) {
            ownChange = System.currentTimeMillis();
        }

        wasPlaying = playing;
        updateNotification();
        updateSignin("no".equals(s.optString("signedIn", "unknown")),
            "yes".equals(s.optString("signedIn", "unknown")));
    }

    // The internet is back: the playing song's cover, when it could not be
    // had, is tried again. Main thread
    static void networkBack() {

        PlayerService s = instance;

        if (s == null || s.destroyed || s.art != null || s.artUrl.isEmpty()) {
            return;
        }

        Hub.note("Cover", "the internet is back, the cover is tried again");
        s.fetchArt(s.artUrl);
    }

    // Mureka turned the session down. An app in the background may not open
    // its own screen, so a notification asks, and a tap opens the app on the
    // sign in page. It goes away by itself once the player is signed in
    private void updateSignin(boolean signedOut, boolean signedIn) {

        NotificationManager nm = getSystemService(NotificationManager.class);

        if (signedOut && !signinShown) {

            signinShown = true;
            nm.notify(SIGNIN_ID, new Notification.Builder(this, CHANNEL_SIGNIN)
                .setSmallIcon(R.drawable.ic_note)
                .setContentTitle("Sign in to Mureka")
                .setContentText("The player is not signed in. Tap to open it and sign in.")
                .setContentIntent(openAppIntent())
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_REMINDER)
                .build());
        } else if (signedIn && signinShown) {

            signinShown = false;
            nm.cancel(SIGNIN_ID);
        }
    }

    // Mentioned in the room's chat while the chat is not open: who and what,
    // a tap opens the app. A newer mention takes the place of the last
    static void chatMention(String who, String text) {

        MAIN.post(() -> {

            PlayerService self = instance;

            if (self == null) {
                return;
            }

            String name = who == null || who.isEmpty() ? "Someone" : who.length() > 40 ? who.substring(0, 40) : who;
            String said = text == null ? "" : text.length() > 300 ? text.substring(0, 300) : text;

            try {

                self.getSystemService(NotificationManager.class).notify(CHAT_ID, new Notification.Builder(self, CHANNEL_CHAT)
                    .setSmallIcon(R.drawable.ic_note)
                    .setContentTitle(name + " mentioned you")
                    .setContentText(said)
                    .setStyle(new Notification.BigTextStyle().bigText(said))
                    .setContentIntent(self.openAppIntent())
                    .setAutoCancel(true)
                    .setCategory(Notification.CATEGORY_MESSAGE)
                    .build());
            } catch (RuntimeException e) {
                Hub.note("Chat", "the mention could not be shown: " + e.getClass().getSimpleName());
            }
        });
    }

    // Send the song when something about it changed
    private void updateMetadata() {

        if (destroyed || artSwapping) {
            return;
        }

        // The cover and the length on their way: sent together once here
        boolean missing = (art == null && !artUrl.isEmpty()) || durationMs <= 0;

        if (missing && System.currentTimeMillis() < artWaitUntil) {
            return;
        }

        String key = metaKeyNow();

        if (key.equals(metaKey)) {
            return;
        }

        metaKey = key;
        pushMetadata(art, false);
    }

    // What the song sent last was, to tell a change from the same again
    private String metaKeyNow() {

        return songId + "|" + artUrl + "|" + title + "|" + secondLine() + "|" + durationMs + "|" + (art != null);
    }

    // Hand the song to the media session with the given picture as its
    // cover, or none. Sent as another song, for the loading cover when the
    // setting asks for it, the song gets another id, and with "title" a
    // space after its title too, so the head unit takes it for a new song
    // and fetches its cover. Only while the setting is not "art" does the
    // song carry an id at all, so that way sends what it always did
    private void pushMetadata(Bitmap picture, boolean asOther) {

        if (destroyed) {
            return;
        }

        session.setMetadata(metadataOf(picture, asOther));

        // Android's own player, in the notification shade and on the lock
        // screen, reads the song and its cover only when the notification
        // is posted, not when the session gets another one. So it is posted
        // again for each song sent, or a loading cover that was out when
        // the notification was last posted stays there after the real one
        metaSent++;
        updateNotification();
    }

    private MediaMetadata metadataOf(Bitmap picture, boolean asOther) {

        String second = autoLine.isEmpty() ? secondLine() : autoLine;
        boolean withId = !"art".equals(coverResend) && !songId.isEmpty();
        String shown = asOther && "title".equals(coverResend) ? title + " " : title;

        MediaMetadata.Builder b = new MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, shown)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, second)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, shown)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, second)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs);

        if (withId) {
            b.putString(MediaMetadata.METADATA_KEY_MEDIA_ID, asOther ? songId + ":cover" : songId);
        }

        if (picture != null) {
            b.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, picture);
        }

        return b.build();
    }

    // Send the song again even though nothing about it changed. A head unit
    // ignores metadata it already has, and some also ignore a song sent
    // without a cover, so sending it first without one changed nothing. A
    // real picture that is not the cover goes out first, the loading ring,
    // and the real cover follows once the head unit has had time to fetch
    // it. Both are pictures it has not shown yet
    private void resendMetadata() {

        if (title.isEmpty()) {
            return;
        }

        // Android Auto reads the cover from the session itself, a loading
        // one before it would only flash on the car's screen
        if (AutoCar.connected()) {
            return;
        }

        // Without the cover the real one would go out empty after the
        // loading one, and the cover when it came be a change to the same
        // song again
        if (art == null) {

            Hub.note("Cover", "not sent again, the cover has not loaded");
            return;
        }

        final int round = ++artRound;

        artSwapping = true;
        pushMetadata(loadingArt(), true);

        // Counted as sent, so a state arriving meanwhile does not send the
        // real cover early and cut the loading one short
        metaKey = metaKeyNow();
        Hub.note("Cover", "loading cover sent" + resendWay() + ", the real one follows in " + (ART_SWAP_MS / 1000) + " s");

        main.postDelayed(() -> {

            if (round != artRound || destroyed) {
                return;
            }

            artSwapping = false;
            pushMetadata(art, false);
            metaKey = metaKeyNow();
            Hub.note("Cover", art != null ? "real cover sent" : "the real cover has not loaded yet");
            noteCoverClients(COVER_FETCH_MS);
        }, ART_SWAP_MS);
    }

    // The debug buttons: "loading" sends only the loading cover, to see
    // whether the head unit shows a new picture at all, "real" sends the
    // song's own cover again. Either cancels a real cover still waiting
    static void testArt(final String which) {

        MAIN.post(() -> {

            if (instance != null) {
                instance.sendTestArt(which);
            }
        });
    }

    private void sendTestArt(String which) {

        artRound++;
        artSwapping = false;

        if (title.isEmpty()) {

            Hub.note("Cover", "nothing is playing");
            return;
        }

        boolean loading = "loading".equals(which);

        pushMetadata(loading ? loadingArt() : art, loading);

        // Stays until the song or its cover changes, so it can be looked at
        metaKey = metaKeyNow();

        if (loading) {
            Hub.note("Cover", "loading cover sent" + resendWay());
        } else {
            Hub.note("Cover", art != null ? "real cover sent" : "the real cover has not loaded, sent without one");
        }

        noteCoverArtState();
    }

    // What Android's Bluetooth says about sending covers, read through the
    // hotspot helper a moment after a cover went out, so the head unit has
    // had time to ask for it. A head unit fetches a cover over a connection
    // of its own beside the music's; this shows whether it is there
    private void noteCoverArtState() {

        final android.content.Context c = getApplicationContext();

        new Thread(() -> {

            try {
                Thread.sleep(2500);
            } catch (InterruptedException e) {
                return;
            }

            String said = Hotspot.coverArtState(c);

            if (said == null) {
                Hub.note("Cover", "Android's cover art state cannot be read, the hotspot helper is not running");
                return;
            }

            for (String line : said.split("\n")) {
                Hub.note("Cover", "Android: " + line.trim());
            }
        }, "cover-art-state").start();
    }

    // Whether the head unit has its cover connection open, one line in the
    // log when that changed since the last look, so the log shows when in a
    // drive it went away. Looked at after each cover sent again and a while
    // after Bluetooth connects
    private void noteCoverClients(final long waitMs) {
        noteCoverClients(waitMs, 3);
    }

    // As above, with the times the helper is waited for when it is not
    // running yet
    private void noteCoverClients(final long waitMs, final int retries) {

        final android.content.Context c = getApplicationContext();

        new Thread(() -> {

            try {
                Thread.sleep(waitMs);
            } catch (InterruptedException e) {
                return;
            }

            String said = Hotspot.coverArtState(c);

            // After an update the helper starts some seconds after the app
            for (int i = 0; said == null && i < retries; i++) {

                try {
                    Thread.sleep(10000);
                } catch (InterruptedException e) {
                    return;
                }

                said = Hotspot.coverArtState(c);
            }

            String now = "cannot be read, the hotspot helper is not running";

            if (said != null) {

                now = "not told by this Android";

                for (String line : said.split("\n")) {

                    int at = line.indexOf("clients =");

                    if (at >= 0) {

                        String who = line.substring(at + 9).trim();

                        now = who.isEmpty() || "[]".equals(who)
                            ? "not open, the head unit cannot fetch a cover"
                            : "open for " + who;
                        break;
                    }
                }
            }

            synchronized (COVER_LOCK) {

                coverCheckedAt = System.currentTimeMillis();

                if (now.equals(coverClients)) {
                    return;
                }

                coverClients = now;
                coverEvent("cover connection " + now);
            }

            Hub.note("Cover", "the head unit's cover connection: " + now);
        }, "cover-clients").start();
    }

    // A line in the cover connection's history, with the time
    private void coverEvent(String what) {

        String line = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT).format(new Date()) + "  " + what;

        synchronized (COVER_LOCK) {

            coverHistory.addLast(line);

            while (coverHistory.size() > COVER_HISTORY_KEEP) {
                coverHistory.removeFirst();
            }
        }
    }

    // Every half minute while a Bluetooth output is connected, the cover
    // connection is looked at once, the helper not waited for. Main thread
    private void watchCover() {

        if (destroyed) {
            return;
        }

        AudioManager am = getSystemService(AudioManager.class);
        boolean bluetooth = false;

        for (AudioDeviceInfo info : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {

            if (isBluetoothOutput(info)) {
                bluetooth = true;
            }
        }

        if (bluetooth) {
            noteCoverClients(0, 0);
        }

        main.postDelayed(this::watchCover, COVER_WATCH_MS);
    }

    // For the settings: the cover connection now, when it was last looked
    // at and its history, newest first. Any thread
    static String coverConnection() {

        PlayerService s = instance;
        JSONObject o = new JSONObject();

        if (s == null) {
            return o.toString();
        }

        try {

            synchronized (COVER_LOCK) {

                o.put("now", s.coverClients == null ? "" : s.coverClients);
                o.put("checked", s.coverCheckedAt);

                JSONArray lines = new JSONArray();
                java.util.Iterator<String> it = s.coverHistory.descendingIterator();

                while (it.hasNext()) {
                    lines.put(it.next());
                }

                o.put("history", lines);
            }
        } catch (org.json.JSONException e) {
            Hub.note("Cover", "the cover connection could not be told, " + e.getMessage());
        }

        return o.toString();
    }

    // The settings' Check now: looked at at once, logged even unchanged
    static void checkCoverConnection() {

        PlayerService s = instance;

        if (s == null || s.destroyed) {
            return;
        }

        synchronized (COVER_LOCK) {
            s.coverClients = null;
        }

        s.noteCoverClients(0, 0);
    }

    // The Bluetooth output the music goes to is disconnected and connected
    // again, for a car that shows no covers any more. The music is paused
    // first and plays on when the device is back. Empty when it started,
    // else why it did not
    static String reconnectBluetooth() {

        final PlayerService s = instance;

        if (s == null) {
            return "The player is not running";
        }

        String found = "";
        AudioManager am = s.getSystemService(AudioManager.class);

        for (AudioDeviceInfo info : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {

            String address = info.getAddress();

            if (isBluetoothOutput(info) && address != null && !address.isEmpty()) {
                found = address;
            }
        }

        if (found.isEmpty()) {
            return "No Bluetooth output";
        }

        final String address = found;
        final boolean wasPlaying = s.playing && !s.soundInBrowser;

        boolean taken = BtAudio.reconnect(s, address, connected -> MAIN.post(() -> {

            // Connected again, the head unit is fetching the cover itself
            // now: the quiet time for resends and the look at its cover
            // connection, also when Android does not tell of the device
            if (connected) {

                s.coverEvent("Bluetooth connected again by Reconnect Bluetooth");
                s.btConnectedAt = System.currentTimeMillis();

                synchronized (COVER_LOCK) {
                    s.coverClients = null;
                }

                s.noteCoverClients(COVER_OPEN_MS);
            }

            if (!s.resumeAfterReconnect) {
                return;
            }

            s.resumeAfterReconnect = false;

            if (!connected) {

                Hub.note("Bluetooth", "It did not connect again, the music stays paused");
                return;
            }

            // Connected, and Android's audio device callback has not played
            // on: it did not tell of the device coming back, or told before
            // the reconnect was asked for. Played on here instead, once the
            // sound has had a moment to move over
            Hub.note("Bluetooth", "Connected again without Android telling of the audio device, playing on in a moment");
            MAIN.postDelayed(s::playForBluetooth, RESUME_AFTER_RECONNECT_MS);
        }));

        if (!taken) {
            return "Busy with it already";
        }

        MAIN.post(() -> {

            s.resumeAfterReconnect = wasPlaying;

            if (wasPlaying) {

                Hub.note("Bluetooth", "Pausing while it connects again, plays on when it is back");
                Hub.command("pause", null);
            } else {
                Hub.note("Bluetooth", "Not playing, so it stays paused after the reconnect"
                    + (s.soundInBrowser ? ", the sound is in a browser" : ""));
            }
        });

        return "";
    }

    // How the loading cover went out, for the debug overlay
    private String resendWay() {

        if ("id".equals(coverResend)) {
            return " as another song";
        }

        if ("title".equals(coverResend)) {
            return " as another song with a touched title";
        }

        return "";
    }

    // A dark square with a loading ring, the player's colors. Plainly not
    // a song's cover, and a picture of its own for the head unit
    private Bitmap loadingArt() {

        if (loadingArt != null) {
            return loadingArt;
        }

        final int size = 512;
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        RectF box = new RectF(156, 156, 356, 356);

        canvas.drawColor(Color.rgb(29, 29, 34));
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(40);
        ring.setStrokeCap(Paint.Cap.ROUND);

        // The track of the ring, then the turning part over it
        ring.setColor(Color.rgb(58, 58, 66));
        canvas.drawArc(box, 0, 360, false, ring);
        ring.setColor(Color.rgb(72, 225, 235));
        canvas.drawArc(box, -90, 100, false, ring);

        loadingArt = bmp;

        return loadingArt;
    }

    // A car stereo or headphones that has just connected asks for the song
    // over AVRCP, and some ask too early, so it is sent again a moment after
    private void watchAudioDevices() {

        AudioManager am = getSystemService(AudioManager.class);

        if (am == null) {
            return;
        }

        deviceWatcher = new AudioDeviceCallback() {

            @Override
            public void onAudioDevicesAdded(AudioDeviceInfo[] added) {

                boolean bluetooth = false;
                boolean first = firstDeviceReport;

                // Android moves the sound over a moment after a device
                // connects, so it is looked at again once it has
                reportBluetooth();
                main.postDelayed(PlayerService.this::reportBluetooth, 1500);

                firstDeviceReport = false;

                for (AudioDeviceInfo info : added) {

                    if (isBluetoothOutput(info)) {
                        bluetooth = true;
                    }
                }

                if (!bluetooth || first) {
                    return;
                }

                Hub.note("Bluetooth", "Bluetooth audio connected");
                coverEvent("Bluetooth audio connected");
                quietLoudWarning("Bluetooth connected", false);

                btConnectedAt = System.currentTimeMillis();

                if (artOnConnect && !title.isEmpty()) {
                    main.postDelayed(PlayerService.this::resendMetadata, 1500);
                } else {
                    Hub.note("Cover", "not sent again for this connection, the head unit fetches it itself");
                }

                // A moment for Android to move the sound over before it starts
                boolean again = resumeAfterReconnect;

                resumeAfterReconnect = false;

                // Told anew for each connection, with time for the head
                // unit to open its cover connection
                synchronized (COVER_LOCK) {
                    coverClients = null;
                }

                noteCoverClients(COVER_OPEN_MS);

                if (again) {
                    Hub.note("Bluetooth", "Back after the reconnect, playing on in a moment");
                }

                boolean start = again || "always".equals(playOnConnect)
                    || ("resume".equals(playOnConnect) && wasPlayingAtDisconnect());

                if (start) {
                    main.postDelayed(PlayerService.this::playForBluetooth, 2000);
                } else {

                    if ("resume".equals(playOnConnect)) {
                        Hub.note("Bluetooth", "Not playing, it was not playing when Bluetooth went away");
                    }

                    // Not playing, so the buttons are taken back for when
                    // they are pressed, once Android has moved the sound
                    main.postDelayed(() -> claimButtons("Bluetooth connected"), 2500);
                }
            }

            // A Bluetooth output went away. With the setting on and the
            // music playing on the phone, it is paused, unless another
            // Bluetooth output is still there and takes the sound over
            @Override
            public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {

                boolean bluetooth = false;

                reportBluetooth();

                for (AudioDeviceInfo info : removed) {

                    if (isBluetoothOutput(info)) {
                        bluetooth = true;
                    }
                }

                if (!bluetooth) {
                    return;
                }

                Hub.note("Bluetooth", "Bluetooth audio disconnected");
                coverEvent("Bluetooth audio disconnected");

                // Read again when it is back, so that look is in the history
                synchronized (COVER_LOCK) {
                    coverClients = null;
                }

                for (AudioDeviceInfo info : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {

                    if (isBluetoothOutput(info)) {

                        Hub.note("Bluetooth", "Another Bluetooth output is still there, playing on");
                        return;
                    }
                }

                // The last one is gone. Remembered before any pause below,
                // for If it was playing on the next connection
                rememberPlaying(playing && !soundInBrowser);

                if (!pauseOnDisconnect || !playing || soundInBrowser || AirPlay.on()) {
                    return;
                }

                Hub.note("Bluetooth", "Pausing, the Bluetooth output went away");
                Hub.command("pause", null);
            }
        };

        am.registerAudioDeviceCallback(deviceWatcher, main);
    }

    // Watches other apps' sound, noted for the debug overlay. When a short
    // one is over while this app is paused, the buttons are taken back
    private void watchOtherSound() {

        AudioManager am = getSystemService(AudioManager.class);

        if (am == null) {
            return;
        }

        soundWatcher = new AudioManager.AudioPlaybackCallback() {

            @Override
            public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
                otherSoundChanged(configs);
            }
        };

        am.registerAudioPlaybackCallback(soundWatcher, main);
    }

    // The sounds cannot be told apart by app, and the web view's own may
    // linger a while after a pause, so a sound starting is any rise in their
    // number and one stopping any drop. A drop while paused, not just after
    // this app's own play or pause and within a few minutes of the last
    // rise, is taken as a voice assistant or a call being over
    private void otherSoundChanged(List<AudioPlaybackConfiguration> configs) {

        int count = 0;
        StringBuilder kinds = new StringBuilder();

        for (AudioPlaybackConfiguration config : configs) {

            String kind = usageName(config.getAudioAttributes());

            if (kind == null) {
                continue;
            }

            count++;

            if (kinds.indexOf(kind) < 0) {
                kinds.append(kinds.length() == 0 ? "" : ", ").append(kind);
            }
        }

        int before = othersSounding;
        long now = System.currentTimeMillis();

        othersSounding = count;
        notePlayers(configs);

        // The silence played here to take the buttons back
        if (now < claimUntil) {
            return;
        }

        if (count > before) {

            othersSince = now;

            if (!playing && now - ownChange >= OWN_CHANGE_MS) {
                Hub.note("Media", "Sound from another app started (" + kinds + ")");
            }

            return;
        }

        if (count == before || playing || now - ownChange < OWN_CHANGE_MS) {
            return;
        }

        long lasted = now - othersSince;

        Hub.note("Media", "Sound from another app stopped after " + Math.round(lasted / 1000.0) + " s");

        // Something long like another music app may keep the buttons
        if (lasted > CLAIM_AFTER_MAX_MS) {
            return;
        }

        claimButtons("another app's sound is over");
    }

    // All sound playing on the phone, this app's included, with where it
    // goes, noted when it changes. A car's buttons follow the app Android
    // takes as the one playing
    private String playersSaid = "";

    private void notePlayers(List<AudioPlaybackConfiguration> configs) {

        List<String> parts = new ArrayList<>();

        for (AudioPlaybackConfiguration config : configs) {

            AudioAttributes attrs = config.getAudioAttributes();
            String kind = usageName(attrs);

            if (kind == null) {
                kind = attrs != null ? "usage " + attrs.getUsage() : "unknown";
            }

            String to = "";

            if (Build.VERSION.SDK_INT >= 30) {

                AudioDeviceInfo dev = config.getAudioDeviceInfo();

                // The device by name, and none at all said too: a sound
                // with nowhere to go is not heard, as after a quick change
                // from one speaker to another
                if (dev == null) {
                    to = " to nowhere";
                } else {

                    CharSequence name = dev.getProductName();

                    to = (isBluetoothOutput(dev) ? " to Bluetooth" : " to the device")
                        + (name != null && name.length() > 0 ? " " + name : "");
                }
            }

            parts.add(kind + to);
        }

        // In the same order each time, so only a real change is noted
        Collections.sort(parts);

        String said = parts.isEmpty() ? "none" : String.join(", ", parts);

        if (said.equals(playersSaid)) {
            return;
        }

        playersSaid = said;
        Hub.note("Media", "Sound playing on the phone: " + said + (playing ? ", this app playing" : ""));
    }

    // The kinds of sound that can take the buttons from this app, null for
    // the rest such as alarms, notifications and navigation
    private static String usageName(AudioAttributes attrs) {

        if (attrs == null) {
            return null;
        }

        switch (attrs.getUsage()) {
            case AudioAttributes.USAGE_MEDIA:
                return "media";
            case AudioAttributes.USAGE_GAME:
                return "game";
            case AudioAttributes.USAGE_UNKNOWN:
                return "unknown";
            case AudioAttributes.USAGE_ASSISTANT:
                return "assistant";
            case AudioAttributes.USAGE_VOICE_COMMUNICATION:
                return "call";
            default:
                return null;
        }
    }

    // Plays a fraction of a second of silence, so Android counts this app
    // as the last one that played and sends the media buttons here again.
    // Only while paused with a song, and not too often
    private void claimButtons(String why) {

        long now = System.currentTimeMillis();

        if (playing || title.isEmpty() || now - lastClaim < CLAIM_GAP_MS) {
            return;
        }

        lastClaim = now;
        claimUntil = now + CLAIM_SILENCE_MS + 1500;

        try {

            int rate = 48000;
            int frames = rate * CLAIM_SILENCE_MS / 1000;
            AudioTrack track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build())
                .setAudioFormat(new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(frames * 2)
                .build();

            track.write(new short[frames], 0, frames);
            track.play();
            session.setActive(true);
            Hub.note("Media", "Media buttons taken back, " + why);

            main.postDelayed(() -> {

                try {

                    track.stop();
                    track.release();
                } catch (RuntimeException e) {
                    track.release();
                }
            }, CLAIM_SILENCE_MS + 300);
        } catch (RuntimeException e) {
            Hub.note("Media", "Could not take the media buttons back: " + e.getMessage());
        }
    }

    // What the media session last told Bluetooth, the lock screen and the
    // car, -1 before anything
    private int toldState = -1;

    // Every change told as it comes, the short pause between one song
    // ending and the next starting too: a car takes the music as playing
    // again from it. Held back, a car was left showing the music paused
    private void sendPlaybackState(long positionMs) {

        int state = title.isEmpty() ? PlaybackState.STATE_NONE
            : (playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED);

        if (title.isEmpty() && autoAsking > 0 && AutoCar.connected()) {
            state = PlaybackState.STATE_BUFFERING;
        }

        putPlaybackState(state, positionMs);
    }

    private void putPlaybackState(int state, long positionMs) {

        PlaybackState.Builder b = new PlaybackState.Builder()
            .setActions((AutoCar.connected() ? PlaybackState.ACTION_SKIP_TO_QUEUE_ITEM : 0)
                | PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_STOP
                | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                | PlaybackState.ACTION_SEEK_TO | PlaybackState.ACTION_PLAY_FROM_MEDIA_ID
                | PlaybackState.ACTION_PLAY_FROM_SEARCH)
            .setState(state, positionMs, state == PlaybackState.STATE_PLAYING ? 1f : 0f);

        lastPositionMs = positionMs;
        lastPositionAt = SystemClock.elapsedRealtime();
        addAuto(b);
        session.setPlaybackState(b.build());

        // Each change in the debug log, to lay beside the buttons that did
        // or did not come from a car
        if (state != toldState) {

            toldState = state;
            Hub.note("Media", "Media session says " + (state == PlaybackState.STATE_PLAYING ? "playing"
                : (state == PlaybackState.STATE_PAUSED ? "paused" : "nothing")) + " at " + (positionMs / 1000) + " s"
                + (session.isActive() ? "" : ", but the session is not active"));
        }
    }

    // The A2DP stream to a Bluetooth device starting and stopping, and the
    // device connecting, in the debug log. A car that stops sending its
    // buttons can be laid beside them
    private BroadcastReceiver a2dpWatcher;

    @SuppressLint("MissingPermission")
    private void watchA2dp() {

        a2dpWatcher = new BroadcastReceiver() {

            @Override
            public void onReceive(Context c, Intent intent) {

                String name = "a device";

                try {

                    BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);

                    if (d != null && BtWatch.permitted(c) && d.getName() != null) {
                        name = d.getName();
                    }
                } catch (RuntimeException e) {
                    name = "a device";
                }

                int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1);

                if (BluetoothA2dp.ACTION_PLAYING_STATE_CHANGED.equals(intent.getAction())) {

                    Hub.note("Bluetooth", "Sound stream to " + name + (state == BluetoothA2dp.STATE_PLAYING
                        ? " started" : " stopped"));
                    return;
                }

                String what = state == BluetoothProfile.STATE_CONNECTED ? "connected"
                    : (state == BluetoothProfile.STATE_DISCONNECTED ? "disconnected"
                    : (state == BluetoothProfile.STATE_CONNECTING ? "connecting" : "disconnecting"));

                Hub.note("Bluetooth", "Sound link to " + name + " " + what);
            }
        };

        IntentFilter filter = new IntentFilter();

        filter.addAction(BluetoothA2dp.ACTION_PLAYING_STATE_CHANGED);
        filter.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);

        // Sent by the Bluetooth stack's own process, so taken from outside
        try {

            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(a2dpWatcher, filter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(a2dpWatcher, filter);
            }
        } catch (RuntimeException e) {

            a2dpWatcher = null;
            Hub.note("Bluetooth", "The sound stream cannot be followed: " + e.getMessage());
        }
    }

    private void rememberPlaying(boolean was) {

        getSharedPreferences(BT_PREFS, MODE_PRIVATE).edit().putBoolean(BT_WAS_PLAYING, was).apply();
    }

    private boolean wasPlayingAtDisconnect() {

        return getSharedPreferences(BT_PREFS, MODE_PRIVATE).getBoolean(BT_WAS_PLAYING, false);
    }

    // Android's loud volume warning taken as confirmed, in the background.
    // viaDebugging: started over wireless debugging when the helper is not
    // running, only when the setting was just switched on
    private void quietLoudWarning(String why, boolean viaDebugging) {

        if (!noLoudWarning) {
            return;
        }

        final Context app = getApplicationContext();

        loudTriedAt = System.currentTimeMillis();
        loud.execute(() -> {

            String answer;

            try {
                answer = Hotspot.safeVolumeOff(app, viaDebugging);
            } catch (RuntimeException e) {
                answer = "failed " + e;
            }

            loudOk = "ok".equals(answer);
            Hub.note("Volume", "the loud volume warning confirmed for Android, " + why + ": "
                + (loudOk ? "done" : answer));
        });
    }

    // Play on the Bluetooth output that just connected, unless the music
    // already plays. The sound is taken back from a browser first, or it
    // would play there and not be heard in the car or the headphones
    private void playForBluetooth() {

        if (playing) {

            Hub.note("Bluetooth", "Not started, the player says it is playing already");
            return;
        }

        Hub.note("Bluetooth", "Playing, Bluetooth connected");
        Hub.command("takeSound", null);
        Hub.command("play", null);
    }

    // Bluetooth outputs: classic audio and, from Android 12, LE Audio
    // Tell the web view whether the music goes out over Bluetooth. From
    // Android 13 the phone says where media is routed right now, so a
    // Bluetooth device that is connected but not playing, say during a call
    // or with the sound switched to the phone, is not counted. Before that,
    // or if the phone will not say, a connected Bluetooth audio device is
    // taken as where the music goes, which is what Android does by itself
    private long lastBtCheck = 0;

    private void reportBluetooth() {

        AudioManager am = getSystemService(AudioManager.class);

        lastBtCheck = System.currentTimeMillis();

        if (am == null) {
            return;
        }

        AudioDeviceInfo out = null;
        boolean known = false;

        if (Build.VERSION.SDK_INT >= 33) {

            try {

                AudioAttributes media = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();

                for (AudioDeviceInfo info : am.getAudioDevicesForAttributes(media)) {

                    if (out == null && isBluetoothOutput(info)) {
                        out = info;
                    }
                }

                known = true;
            } catch (RuntimeException e) {
                known = false;
            }
        }

        if (!known) {

            for (AudioDeviceInfo info : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {

                if (out == null && isBluetoothOutput(info)) {
                    out = info;
                }
            }
        }

        String name = "";

        if (out != null) {

            try {

                CharSequence product = out.getProductName();

                name = product != null ? product.toString().trim() : "";
            } catch (RuntimeException e) {
                name = "";
            }
        }

        Hub.setBluetooth(out != null, name);
    }

    private static boolean isBluetoothOutput(AudioDeviceInfo info) {

        if (!info.isSink()) {
            return false;
        }

        int type = info.getType();

        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
            return true;
        }

        return Build.VERSION.SDK_INT >= 31
            && (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER);
    }

    private void updateNotification() {

        String key = title + "|" + subtitle + "|" + playing + "|" + (art != null) + "|" + carText() + "|" + metaSent;

        if (destroyed || key.equals(shownKey) || foregroundTypes == 0) {
            return;
        }

        shownKey = key;
        getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, buildNotification());
    }

    // Where a browser finds the player: the fixed public address when the
    // VPN is up, then the name and the addresses for other devices
    private String carText() {

        long now = System.currentTimeMillis();

        if (addresses == null || now - addressesAt > 10000) {

            addresses = WebViewServer.addresses(PORT);
            addressesAt = now;
        }

        if (server != null && !server.listening()) {
            return "Web view not running: " + server.status();
        }

        String publicAddr = CarVpn.publicAddress();

        if (addresses.isEmpty() && publicAddr == null) {
            return "Web view: switch on the hotspot or Wi-Fi";
        }

        String name = "http://" + WebViewSettings.mdnsName(this) + ":" + PORT;
        String local = name + (addresses.isEmpty() ? "" : "  or  " + String.join("  ", addresses));

        if (publicAddr != null) {
            return "Web view: http://" + publicAddr + ":" + PORT + "  Local: " + local;
        }

        if (WebViewSettings.vpnEnabled(this)) {
            return "Public address " + CarVpn.status() + "  Local: " + local;
        }

        return "Web view: " + local;
    }

    private Notification buildNotification() {

        Notification.Builder b = new Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_note)
            .setContentTitle(title.isEmpty() ? getString(R.string.app_name) : title)
            .setContentText(subtitle.isEmpty() ? carText() : subtitle)
            .setSubText(subtitle.isEmpty() ? null : carText())
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setStyle(new Notification.MediaStyle()
                .setMediaSession(session.getSessionToken())
                .setShowActionsInCompactView(0, 1, 2))
            .addAction(action(android.R.drawable.ic_media_previous, "Previous", ACTION_PREV, 1))
            .addAction(playing
                ? action(android.R.drawable.ic_media_pause, "Pause", ACTION_TOGGLE, 2)
                : action(android.R.drawable.ic_media_play, "Play", ACTION_TOGGLE, 2))
            .addAction(action(android.R.drawable.ic_media_next, "Next", ACTION_NEXT, 3))
            .addAction(action(android.R.drawable.ic_menu_close_clear_cancel, "Quit", ACTION_QUIT, 4));

        if (art != null) {
            b.setLargeIcon(art);
        }

        return b.build();
    }

    private Notification.Action action(int icon, String label, String act, int request) {

        Intent i = new Intent(this, PlayerService.class).setAction(act);
        PendingIntent pi = PendingIntent.getService(this, request, i,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        return new Notification.Action.Builder(Icon.createWithResource(this, icon), label, pi).build();
    }

    private PendingIntent openAppIntent() {

        Intent i = new Intent(this, MainActivity.class)
            .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);

        return PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    // The largest cover file taken, far more than any real cover
    private static final int MAX_ART_BYTES = 16 * 1024 * 1024;

    // A picture decoded no larger than needed. Its size is read first, and
    // a huge one is decoded at a fraction of it, so it never needs the
    // memory of the full picture
    private static Bitmap decodeSmall(byte[] data, int side) {

        BitmapFactory.Options bounds = new BitmapFactory.Options();

        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, bounds);

        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null;
        }

        int sample = 1;

        while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= side) {
            sample *= 2;
        }

        BitmapFactory.Options opts = new BitmapFactory.Options();

        opts.inSampleSize = sample;

        return BitmapFactory.decodeByteArray(data, 0, data.length, opts);
    }

    // Download and shrink the cover off the main thread. A newer song that
    // arrives meanwhile wins, the late one is dropped. Offline, or with
    // Mureka not answering, the cover stored on the phone goes out instead,
    // the one the web view shows, so a car still gets a picture
    private void fetchArt(final String url) {

        if (url.isEmpty()) {
            return;
        }

        io.execute(() -> {

            // Another song came while this one waited its turn: skipping on
            // a weak connection piled up downloads for songs long gone
            if (!url.equals(artUrl)) {
                return;
            }

            // Mureka's covers through the phone's store, filled ahead of
            // time: from there, else downloaded once into it, else the
            // player's own copy. Others downloaded straight
            Bitmap bmp;

            if (Mureka.isUrl(url)) {
                bmp = storedArt(url);
            } else {

                Hub.note("Cover", "not loaded, not on Mureka");
                bmp = null;
            }

            final Bitmap done = bmp;

            main.post(() -> {

                if (destroyed || !url.equals(artUrl)) {
                    return;
                }

                // Had or not, the song waits for it no longer
                artWaitUntil = 0;

                if (done != null) {
                    art = done;
                }

                updateMetadata();
                updateNotification();
            });
        });
    }

    // The cover kept on the phone, or the player's own copy of it, null
    // when there is neither
    private Bitmap storedArt(String url) {

        CoverCache.init(this);

        java.io.File file = CoverCache.get(url);

        if (file == null) {

            Hub.note("Cover", "could not be had, from the phone's store, Mureka or the player's copy");
            return null;
        }

        try (InputStream in = new java.io.FileInputStream(file)) {

            byte[] data = Io.readAll(in, MAX_ART_BYTES);
            Bitmap bmp = data == null ? null : decodeSmall(data, 512);

            if (bmp == null) {
                Hub.note("Cover", "the stored copy could not be read");
            } else {
                Hub.note("Cover", "loaded " + bmp.getWidth() + "x" + bmp.getHeight() + " from the phone's store");
            }

            return fitArt(bmp);
        } catch (Exception | OutOfMemoryError e) {

            Hub.note("Cover", "the stored copy could not be read, " + e.getClass().getSimpleName());
            return null;
        }
    }

    // At most 512 pixels on its longer side
    private static Bitmap fitArt(Bitmap bmp) {

        if (bmp == null || Math.max(bmp.getWidth(), bmp.getHeight()) <= 512) {
            return bmp;
        }

        float f = 512f / Math.max(bmp.getWidth(), bmp.getHeight());

        return Bitmap.createScaledBitmap(bmp, Math.round(bmp.getWidth() * f), Math.round(bmp.getHeight() * f), true);
    }
}
