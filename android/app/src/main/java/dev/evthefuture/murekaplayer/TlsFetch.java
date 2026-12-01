/*
 * Mureka Player - load and play all Mureka songs of an account
 * Android host, the web view's certificate fetched from an address now and then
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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

// The web view's certificate, signed for the phone's own key, fetched from
// an address of the user's: the full chain as PEM, fullchain.pem as certbot
// writes it, put where the phone can read it. Looked for once a day, and at
// once when asked. Brought in only when it is for the phone's key, signed
// by an authority Android trusts, valid now and lasting longer than the one
// kept, so a wrong or old file there changes nothing. The certificate is no
// secret, so the address needs no password
final class TlsFetch {

    private static final String PREFS = "webview_tls_fetch";
    private static final String URL_KEY = "url";
    private static final String AT_KEY = "at";
    private static final String SAID_KEY = "said";

    private static final long EVERY_MS = 24L * 60 * 60 * 1000;
    private static final long LOOK_MS = 60L * 60 * 1000;
    private static final int MOST_BYTES = 256 * 1024;
    private static final int WAIT_MS = 20000;

    private static ScheduledExecutorService runner;

    private TlsFetch() {
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String url(Context c) {
        return prefs(c).getString(URL_KEY, "");
    }

    // What the last fetch found, with when, for the browser
    static String said(Context c) {
        return prefs(c).getString(SAID_KEY, "");
    }

    // The address, https or http, or empty for none. Fetched at once when set
    static void setUrl(Context c, String url) throws GeneralSecurityException {

        String u = url == null ? "" : url.trim();

        if (!u.isEmpty() && !u.matches("(?i)^https?://[^\\s]+$")) {
            throw new GeneralSecurityException("Not an http or https address: " + u);
        }

        prefs(c).edit().putString(URL_KEY, u).putLong(AT_KEY, 0).putString(SAID_KEY, "").apply();
    }

    // Looks every hour whether a day has gone since the last fetch. changed
    // is told when a new certificate is brought in
    static synchronized void start(Context c, Runnable changed) {

        if (runner != null) {
            return;
        }

        final Context app = c.getApplicationContext();

        runner = Executors.newSingleThreadScheduledExecutor();
        runner.scheduleWithFixedDelay(() -> {

            if (url(app).isEmpty() || System.currentTimeMillis() - prefs(app).getLong(AT_KEY, 0) < EVERY_MS) {
                return;
            }

            if (fetch(app)) {
                changed.run();
            }
        }, 1, LOOK_MS / 60000, TimeUnit.MINUTES);
    }

    static synchronized void stop() {

        if (runner != null) {

            runner.shutdownNow();
            runner = null;
        }
    }

    // Fetches and brings in a newer certificate. true when one was brought
    // in. What came of it is kept for the browser and the debug log
    static boolean fetch(Context c) {

        String u = url(c);
        String says;
        boolean brought = false;

        prefs(c).edit().putLong(AT_KEY, System.currentTimeMillis()).apply();

        if (u.isEmpty()) {
            return false;
        }

        try {

            X509Certificate[] chain = TlsKeys.readChain(new String(get(u), StandardCharsets.UTF_8));
            X509Certificate kept = TlsKeys.kept(c);

            // Only one for the same key has to last longer; one for another
            // key, a certificate made by hand before say, gives way
            boolean sameKey = kept != null
                && Arrays.equals(kept.getPublicKey().getEncoded(), chain[0].getPublicKey().getEncoded());

            if (kept != null && Arrays.equals(digest(kept), digest(chain[0]))) {
                says = "the same certificate as the one kept, until " + day(kept.getNotAfter());
            } else if (sameKey && !chain[0].getNotAfter().after(kept.getNotAfter())) {
                says = "a certificate lasting no longer than the one kept, until " + day(chain[0].getNotAfter()) + ", left";
            } else {

                TlsKeys.checkTrusted(chain);
                TlsKeys.saveChain(c, chain);
                brought = true;
                says = "a new certificate brought in, until " + day(chain[0].getNotAfter());
            }
        } catch (GeneralSecurityException | IOException | RuntimeException e) {
            says = "not brought in: " + e.getMessage();
        }

        prefs(c).edit().putString(SAID_KEY, day(new Date()) + ", " + says).apply();
        Hub.note("Https", "the certificate fetched from " + u + ": " + says);

        return brought;
    }

    private static byte[] get(String u) throws IOException {

        HttpURLConnection con = (HttpURLConnection) new URL(u).openConnection();

        con.setConnectTimeout(WAIT_MS);
        con.setReadTimeout(WAIT_MS);
        con.setInstanceFollowRedirects(true);
        con.setUseCaches(false);

        try {

            int code = con.getResponseCode();

            if (code != 200) {
                throw new IOException("HTTP " + code);
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];

            try (InputStream in = con.getInputStream()) {

                int n;

                while ((n = in.read(buf)) > 0) {

                    out.write(buf, 0, n);

                    if (out.size() > MOST_BYTES) {
                        throw new IOException("more than " + (MOST_BYTES / 1024) + " kB, not a certificate");
                    }
                }
            }

            return out.toByteArray();
        } finally {
            con.disconnect();
        }
    }

    private static byte[] digest(X509Certificate x) throws GeneralSecurityException {
        return MessageDigest.getInstance("SHA-256").digest(x.getEncoded());
    }

    private static String day(Date d) {

        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm 'UTC'", Locale.ROOT);

        f.setTimeZone(TimeZone.getTimeZone("UTC"));

        return f.format(d);
    }
}
