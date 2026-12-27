/*
 * Mureka Player - load and play all Mureka songs of an account
 * Android host, a song's MP3 file frame by frame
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

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

// A song's file as it comes in, and where each of its frames begins. The
// encoder's note in the first frame says how much of the start and the end
// is not music, as a browser reads it too, so a place here is the same
// place there. Plain Java. Guarded by its own lock
final class Mp3Song {

    private static final int MAX_BYTES = 80 * 1024 * 1024;

    // Frames that have to follow the first for it to be one
    private static final int FOLLOWING = 4;

    // What a decoder needs to get going adds this much to the start
    static final int DECODER_LEAD = 529;

    private static final int[] RATES_1 = {
        0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320
    };
    private static final int[] RATES_2 = {
        0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160
    };
    private static final int[] HZ = { 44100, 48000, 32000 };

    final String url;

    private byte[] data = new byte[1 << 20];
    private int size;
    private boolean done;
    private String failed = "";

    private int[] starts = new int[16384];
    private int frames;
    private int scanAt = -1;
    private int hz;
    private int channels;
    private int perFrame;
    private int skipStart;
    private int skipEnd;
    private boolean tagged;
    private long learned = -1;

    Mp3Song(String url) {
        this.url = url;
    }

    // Read the whole file. Waits for the network, on a thread of its own
    void load(InputStream in) throws IOException {

        byte[] buf = new byte[32768];
        int n;

        // Room for all of it at once where the length is known
        synchronized (this) {

            int known = in.available();

            if (known > data.length && known <= MAX_BYTES) {
                data = new byte[known];
            }
        }

        while ((n = in.read(buf)) != -1) {

            synchronized (this) {

                if (size + n > MAX_BYTES) {
                    throw new IOException("the file is too large");
                }

                if (size + n > data.length) {
                    data = Arrays.copyOf(data, Math.min(MAX_BYTES, Math.max(size + n, data.length * 2)));
                }

                System.arraycopy(buf, 0, data, size, n);
                size += n;
                scan();
                notifyAll();
            }
        }
    }

    // The file is all here, or will not come
    synchronized void end(String why) {

        failed = why == null ? "" : why;
        done = true;
        scan();

        // A tag that tells its own size wrong would have all of the file
        // passed over, so without a frame after it all of it is looked at
        if (frames == 0 && failed.isEmpty() && tagged) {

            tagged = false;
            hz = 0;
            scanAt = 1;
            scan();
        }

        if (size == 0 && failed.isEmpty()) {
            failed = "the file is empty";
        }

        notifyAll();
    }

    // The whole file, once it is all here
    synchronized byte[] bytes() {
        return data;
    }

    synchronized int size() {
        return size;
    }

    // How long the song turned out to be, for one that is not MP3
    synchronized void learned(long samples, int rate) {

        if (frames == 0) {

            learned = samples;
            hz = rate;
        }
    }

    // No good after all, to be read anew the next time
    synchronized void spoil(String why) {

        failed = why;
        done = true;
        notifyAll();
    }

    // What the file is, for the log
    synchronized String about() {

        StringBuilder out = new StringBuilder();

        out.append(size).append(" bytes, ");

        if (frames > 0) {

            return out.append("MP3, ").append(frames).append(" frames, ").append(hz).append(" Hz, ")
                .append(channels == 1 ? "mono" : "stereo").toString();
        }

        out.append("no MP3 frames, begins with");

        for (int i = 0; i < Math.min(16, size); i++) {
            out.append(i % 4 == 0 ? " " : "").append(Character.forDigit(data[i] >> 4 & 15, 16))
                .append(Character.forDigit(data[i] & 15, 16));
        }

        return out.toString();
    }

    synchronized boolean broken() {
        return done && !failed.isEmpty();
    }

    synchronized String why() {
        return failed;
    }

    synchronized boolean complete() {
        return done && failed.isEmpty();
    }

    synchronized int hz() {
        return hz;
    }

    synchronized int channels() {
        return channels;
    }

    synchronized int perFrame() {
        return perFrame;
    }

    // Encoded samples before the music starts
    synchronized int skip() {
        return skipStart;
    }

    // Samples of music, or -1 while the file is not all here
    synchronized long samples() {
        return done && frames > 0 ? Math.max(0, (long) frames * perFrame - skipStart - skipEnd) : learned;
    }

    // Wait up to this long for frame number n. 1 when it is here, -1 when
    // the song has no such frame, 0 when it has not come yet
    synchronized int waitFrame(int n, long ms) throws InterruptedException {

        if (n >= frames && !done) {
            wait(ms);
        }

        return n < frames ? 1 : done ? -1 : 0;
    }

    // Wait up to this long for all of the file. 1 when it is here, 0 when
    // it is still coming
    synchronized int waitWhole(long ms) throws InterruptedException {

        if (!done) {
            wait(ms);
        }

        return done ? 1 : 0;
    }

    // The bytes of one frame, which has to be here
    synchronized byte[] frame(int n) {

        int from = starts[n];

        return Arrays.copyOfRange(data, from, from + length(from));
    }

    private int length(int at) {

        int[] h = header(at);

        return h == null ? 0 : h[0];
    }

    // The frame's length, sample rate, channels, samples and the bytes of
    // side information, or null when no frame begins here
    private int[] header(int at) {

        if (at < 0 || at + 4 > size || (data[at] & 0xff) != 0xff || (data[at + 1] & 0xe6) != 0xe2) {
            return null;
        }

        int version = data[at + 1] >> 3 & 3;
        int rate = data[at + 2] >> 4 & 15;
        int freq = data[at + 2] >> 2 & 3;

        if (version == 1 || rate == 0 || rate == 15 || freq == 3) {
            return null;
        }

        boolean one = version == 3;
        int kbps = one ? RATES_1[rate] : RATES_2[rate];
        int hertz = HZ[freq] >> (one ? 0 : version == 2 ? 1 : 2);
        boolean mono = (data[at + 3] >> 6 & 3) == 3;

        return new int[] {
            (one ? 144000 : 72000) * kbps / hertz + (data[at + 2] >> 1 & 1),
            hertz,
            mono ? 1 : 2,
            one ? 1152 : 576,
            one ? (mono ? 17 : 32) : (mono ? 9 : 17)
        };
    }

    // Frames that are all here now, from where the last look ended
    private void scan() {

        if (scanAt < 0) {

            if (size < 10 && !done) {
                return;
            }

            scanAt = 0;

            // A tag with title and cover may come first
            if (size >= 10 && data[0] == 'I' && data[1] == 'D' && data[2] == '3') {

                tagged = true;
                scanAt = 10 + ((data[6] & 0x7f) << 21 | (data[7] & 0x7f) << 14 | (data[8] & 0x7f) << 7 | data[9] & 0x7f);
            }
        }

        while (scanAt + 4 <= size) {

            int[] h = header(scanAt);

            if (h == null || frames > 0 && h[1] != hz) {

                scanAt++;
                continue;
            }

            if (scanAt + h[0] > size) {

                // Cut off at the end of the file
                return;
            }

            // Any bytes can look like a frame. The first one is believed when
            // others of the same kind follow it
            if (hz == 0) {

                int next = scanAt + h[0];
                boolean real = true;

                for (int i = 0; real && i < FOLLOWING && (next + 4 <= size || !done); i++) {

                    if (next + 4 > size) {
                        return;
                    }

                    int[] n = header(next);

                    real = n != null && n[1] == h[1] && n[3] == h[3];
                    next += n != null ? n[0] : 0;
                }

                if (!real) {

                    scanAt++;
                    continue;
                }

                hz = h[1];
                channels = h[2];
                perFrame = h[3];

                if (note(scanAt, h)) {

                    scanAt += h[0];
                    continue;
                }
            }

            if (frames == starts.length) {
                starts = Arrays.copyOf(starts, frames * 2);
            }

            starts[frames++] = scanAt;
            scanAt += h[0];
        }
    }

    // The encoder's note, a frame without music. True when this is one
    private boolean note(int at, int[] h) {

        int o = at + 4 + h[4];

        if (o + 8 > at + h[0]) {
            return false;
        }

        String tag = "" + (char) data[o] + (char) data[o + 1] + (char) data[o + 2] + (char) data[o + 3];

        if (!"Xing".equals(tag) && !"Info".equals(tag)) {
            return false;
        }

        int flags = data[o + 7];
        int p = o + 8 + ((flags & 1) != 0 ? 4 : 0) + ((flags & 2) != 0 ? 4 : 0) + ((flags & 4) != 0 ? 100 : 0)
            + ((flags & 8) != 0 ? 4 : 0);

        if (p + 24 <= at + h[0] && data[p] != 0) {

            skipStart = ((data[p + 21] & 0xff) << 4 | (data[p + 22] & 0xff) >> 4) + DECODER_LEAD;
            skipEnd = Math.max(0, ((data[p + 22] & 15) << 8 | data[p + 23] & 0xff) - DECODER_LEAD);
        }

        return true;
    }
}
