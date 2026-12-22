package dev.evthefuture.murekaplayer;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;

import java.io.IOException;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Songs downloaded in the app, written to Downloads/Mureka through
 * Android's media store, where the Files app and music apps find them. No
 * storage permission is needed for files the app adds there itself.
 *
 * The page hands a song over in base64 pieces through the bridge: start
 * makes the file, hidden from other apps while it is written, chunk adds
 * to it and end shows it, or takes it away when the song did not come
 * whole. Only audio files, a few at a time and of a song's size.
 */
final class SongSave {

    // The folder under Downloads, as the extension saves to
    private static final String FOLDER = Environment.DIRECTORY_DOWNLOADS + "/Mureka/";

    // More than a song is, even a long one as WAV
    private static final long MAX_BYTES = 200L * 1024 * 1024;

    // Downloads at once; one is usual, a batch goes one after another
    private static final int MAX_OPEN = 4;

    private static final Map<Integer, Open> OPEN = new HashMap<>();
    private static int nextId = 1;

    private static final class Open {

        final Uri uri;
        final OutputStream out;
        final String name;
        long written;

        Open(Uri uri, OutputStream out, String name) {

            this.uri = uri;
            this.out = out;
            this.name = name;
        }
    }

    private SongSave() {
    }

    // The kind of audio by the name's ending, null for anything else
    static String mimeFor(String name) {

        String n = name.toLowerCase(Locale.ROOT);

        if (n.endsWith(".mp3")) {
            return "audio/mpeg";
        }

        if (n.endsWith(".m4a")) {
            return "audio/mp4";
        }

        if (n.endsWith(".wav")) {
            return "audio/wav";
        }

        if (n.endsWith(".flac")) {
            return "audio/flac";
        }

        return null;
    }

    // A name for the file: no folders, nothing a file system refuses, and
    // not too long. Empty when nothing is left
    static String cleanName(String name) {

        if (name == null) {
            return "";
        }

        String n = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();

        while (n.startsWith(".")) {
            n = n.substring(1);
        }

        return n.length() > 200 ? "" : n;
    }

    // A new file for a song, its id, or -1 when it cannot be made
    static synchronized int start(Context c, String name) {

        String clean = cleanName(name);
        String mime = clean.isEmpty() ? null : mimeFor(clean);

        if (c == null || mime == null) {

            Hub.note("Download", "not saved, not a song's name: " + (name == null ? "none" : name));
            return -1;
        }

        if (OPEN.size() >= MAX_OPEN) {

            Hub.note("Download", "not saved, " + MAX_OPEN + " downloads already open: " + clean);
            return -1;
        }

        ContentResolver resolver = c.getContentResolver();
        ContentValues values = new ContentValues();

        values.put(MediaStore.Downloads.DISPLAY_NAME, clean);
        values.put(MediaStore.Downloads.MIME_TYPE, mime);
        values.put(MediaStore.Downloads.RELATIVE_PATH, FOLDER);
        values.put(MediaStore.Downloads.IS_PENDING, 1);

        Uri uri = null;

        try {

            uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);

            if (uri == null) {

                Hub.note("Download", "not saved, Android gave no place for " + clean);
                return -1;
            }

            OutputStream out = resolver.openOutputStream(uri);

            if (out == null) {

                resolver.delete(uri, null, null);
                Hub.note("Download", "not saved, could not write " + clean);
                return -1;
            }

            int id = nextId++;

            OPEN.put(id, new Open(uri, out, clean));
            return id;
        } catch (IOException | SecurityException | IllegalArgumentException | IllegalStateException e) {

            if (uri != null) {
                drop(resolver, uri);
            }

            Hub.note("Download", "not saved, " + clean + ": " + e.getMessage());
            return -1;
        }
    }

    // The next piece of the song
    static synchronized boolean chunk(int id, String base64) {

        Open o = OPEN.get(id);

        if (o == null || base64 == null) {
            return false;
        }

        try {

            byte[] data = Base64.decode(base64, Base64.DEFAULT);

            if (o.written + data.length > MAX_BYTES) {

                Hub.note("Download", "not saved, " + o.name + " is larger than " + (MAX_BYTES >> 20) + " MB");
                return false;
            }

            o.out.write(data);
            o.written += data.length;
            return true;
        } catch (IOException | IllegalArgumentException e) {

            Hub.note("Download", "writing " + o.name + " failed: " + e.getMessage());
            return false;
        }
    }

    // The song done: shown in Downloads/Mureka when it came whole, taken
    // away when not. Where it went in words, or "" when it was not kept
    static synchronized String end(Context c, int id, boolean ok) {

        Open o = OPEN.remove(id);

        if (o == null || c == null) {
            return "";
        }

        ContentResolver resolver = c.getContentResolver();
        boolean closed = true;

        try {
            o.out.close();
        } catch (IOException e) {
            closed = false;
        }

        if (!ok || !closed || o.written == 0) {

            drop(resolver, o.uri);
            Hub.note("Download", o.name + " not kept" + (o.written == 0 ? ", nothing came" : ""));
            return "";
        }

        try {

            ContentValues done = new ContentValues();

            done.put(MediaStore.Downloads.IS_PENDING, 0);
            resolver.update(o.uri, done, null, null);
        } catch (SecurityException | IllegalArgumentException | IllegalStateException e) {

            drop(resolver, o.uri);
            Hub.note("Download", o.name + " not kept: " + e.getMessage());
            return "";
        }

        Hub.note("Download", "saved " + o.name + ", " + Math.round(o.written / 1024.0) + " kB, in Downloads/Mureka");
        return "Downloads/Mureka/" + o.name;
    }

    private static void drop(ContentResolver resolver, Uri uri) {

        try {
            resolver.delete(uri, null, null);
        } catch (SecurityException | IllegalArgumentException | IllegalStateException e) {
            // Left hidden, Android clears pending files after a week
        }
    }
}
