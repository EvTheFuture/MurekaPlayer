/*
 * Mureka Player - load and play all Mureka songs of an account
 * Android host, the songs sent to an AirPlay speaker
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
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

// Songs decoded one after the other into one unbroken stream to an AirPlay
// speaker, and where in which song the speaker is. Plain Java, the files
// and the decoder come from the owner
final class AirPlayOut {

    // The files, the decoder and who is told
    interface Owner {

        InputStream open(String url) throws IOException;

        Decoder decoder(int hz, int channels) throws IOException;

        // A whole file of a kind other than MP3, from this many
        // microseconds in
        Whole whole(byte[] data, int size, long fromUs) throws IOException;

        // First on the threads the sound depends on
        void soundThread();

        // A song that gives no sound, and why
        void mute(String title, String why);

        void note(String text);

        // The speaker is gone for good, nothing more is sent
        void lost(String why);
    }

    // MP3 frames in, sound in stereo out, 16 bits
    interface Decoder {

        // Samples it leaves out at the start
        int leaves();

        // One frame in, or null for no more. What came out, perhaps nothing
        short[] feed(byte[] frame) throws IOException;

        void close();
    }

    // A whole file decoded, 16 bits in stereo
    interface Whole {

        // What comes next, perhaps nothing yet, or null at the end
        short[] next() throws IOException;

        // Of what came last
        int hz();

        // Where the first sound that came is in the song, in microseconds
        long firstUs();

        void close();
    }

    // Where the speaker is
    static final class Now {

        String url = "";

        // Which play it is, as numbered by who asked for it
        long id;

        // Seconds into the song. Before from, the song has not begun to be
        // heard yet. It moves on by itself when going
        double at;
        double from;
        boolean going;
        boolean waiting;
    }

    private static final int RATE = RaopSession.RATE;

    // A song called off before any of it was heard fades out this fast
    private static final double FADE_UNHEARD_SEC = 0.1;

    // Sound decoded ahead, and how much there has to be to begin
    private static final int AHEAD = RATE * 8;
    private static final int BEGIN = RATE / 4;

    // Frames decoded before the place asked for, which the sound of an MP3
    // frame may lean on
    private static final int RUN_UP = 10;

    // The rest of a song longer than this is not waited for
    private static final int REST_MAX = RATE * 4;

    // What a receiver has already handed on is played before the new start,
    // up to this much, which would make everything after it late. The new
    // start waits for it
    private static final long DRAIN_NS = 400000000L;

    private static final int KEEP_SONGS = 3;
    private static final long KEEP_BYTES = 48L * 1024 * 1024;
    private static final long IDLE_MS = 60000;
    private static final int TRIES = 3;

    // One song on its way
    private static final class Item {

        volatile Mp3Song song;
        final long from;

        // Where a piece of a song ends, -1 for all of it, and how many of
        // its last frames fade out
        final long to;
        final int fade;
        final String title;
        final String artist;
        boolean decoded;

        // Frames of it decoded, and whether it was read a second time
        volatile long given;
        boolean again;

        // Which play it is, how many of its first frames fade in, and
        // whether it was faded out before its end, with no more to come
        long id;
        int rise;
        boolean cut;

        Item(Mp3Song song, long from, long to, int fade, String title, String artist) {

            this.song = song;
            this.from = from;
            this.to = to;
            this.fade = fade;
            this.title = title;
            this.artist = artist;
        }
    }

    // From this frame of the stream on, this song from this place, or a
    // silence that stands still there
    private static final class Mark {

        long frame;
        Item item;
        long place;
        boolean still;
    }

    private final Owner owner;
    private final InetAddress host;
    private final int port;
    private final int latency;

    // Requests to the speaker, one after the other
    private final ExecutorService work = Executors.newSingleThreadExecutor(r -> {

        Thread t = new Thread(r, "airplay-work");

        t.setDaemon(true);
        return t;
    });

    private final Object lock = new Object();
    private final Map<String, Mp3Song> songs = new LinkedHashMap<>();
    private final List<Item> items = new ArrayList<>();
    private final List<Mark> marks = new ArrayList<>();
    private final short[] ring = new short[(AHEAD + RATE) * 2];
    private long ringIn;
    private long ringOut;

    // Which item each part of the ring belongs to, and its first place
    private final List<Mark> ringMarks = new ArrayList<>();

    private volatile RaopSession session;

    // When what was sent before the last start is played. Used on the work
    // thread
    private long drained;
    private int round;
    private boolean playing;
    private boolean begun;
    private boolean closed;
    private Item wanted;
    private float volume = 50;
    private long pausedAt;
    private double heldAt;

    // The frame of the stream the next block has, and where in the ring a
    // fade out ends
    private long headFrame;
    private long fadeEnd;

    // The sound profile, put on each block as it is sent, so a change is
    // heard as soon as what is on its way already has been
    private final SoundShape shape = new SoundShape(RATE);

    AirPlayOut(Owner owner, InetAddress host, int port, int latencyFrames) {

        this.owner = owner;
        this.host = host;
        this.port = port;
        this.latency = latencyFrames;

        Thread t = new Thread(this::decodeAll, "airplay-decode");

        t.setDaemon(true);
        t.start();
    }

    // The sound profile from now on, null for none
    void shape(SoundShape.Want want) {
        shape.want(want);
    }

    // Reach the speaker. Waits for the network
    void open(float pct) throws IOException {

        synchronized (lock) {
            volume = pct;
        }

        connect();
    }

    private void connect() throws IOException {

        RaopSession[] mine = new RaopSession[1];

        RaopSession s = new RaopSession(host, port, latency, new RaopSession.Source() {

            @Override
            public boolean read(long frame, byte[] pcm) {
                return give(mine[0], frame, pcm);
            }

            @Override
            public void silent(long frame) {
                quiet(mine[0], frame);
            }
        }, new RaopSession.Listener() {

            @Override
            public void sending() {
                owner.soundThread();
            }

            @Override
            public void lost(String why, boolean hungUp) {
                gone(mine[0], why, hungUp);
            }
        });

        mine[0] = s;
        s.open();

        float pct;

        synchronized (lock) {

            if (closed) {

                s.close();
                throw new IOException("closed meanwhile");
            }

            session = s;
            pct = volume;
        }

        s.volume(pct);
    }

    private void later(Runnable r) {

        try {
            work.execute(r);
        } catch (RejectedExecutionException e) {
            // Closed
        }
    }

    // Fetch a song that is about to be played
    void ready(String url) {
        song(url);
    }

    private Mp3Song song(String url) {

        Mp3Song s;

        synchronized (lock) {

            s = songs.remove(url);

            if (s != null && !s.broken()) {

                songs.put(url, s);
                return s;
            }

            s = new Mp3Song(url);
            songs.put(url, s);

            // The latest ones, and fewer when they are large
            long room = KEEP_BYTES;

            for (Mp3Song one : songs.values()) {
                room -= one.size();
            }

            while (songs.size() > KEEP_SONGS || songs.size() > 1 && room < 0) {

                Mp3Song oldest = songs.remove(songs.keySet().iterator().next());

                room += oldest.size();
            }
        }

        final Mp3Song mine = s;
        Thread t = new Thread(() -> {

            String why = null;

            try (InputStream in = owner.open(url)) {
                mine.load(in);
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                why = String.valueOf(e.getMessage());
            }

            mine.end(why);

            if (why != null) {
                owner.note("the song could not be read, " + why);
            }

            synchronized (lock) {
                lock.notifyAll();
            }
        }, "airplay-load");

        t.setDaemon(true);
        t.start();
        return s;
    }

    // Play a song from a place in it. When it follows the one before, that
    // one is heard to its end first, or to the end of its fade, otherwise
    // the speaker goes quiet at once and starts here
    void play(String url, String title, String artist, double at, boolean follows) {
        play(url, title, artist, at, follows, 0, 0);
    }

    // The same with a number of its own, told back in now, and faded in
    // over this many seconds
    void play(String url, String title, String artist, double at, boolean follows, long id, double rise) {

        Item item = new Item(song(url), Math.max(0, Math.round(at * RATE)), -1, 0, title, artist);

        item.id = id;
        item.rise = (int) Math.round(Math.max(0, Math.min(60, rise)) * RATE);
        play(item, at, follows);
    }

    // What is sent from now on fades out over this many seconds, and then
    // no more of it comes. What is on its way is heard first as it is. A
    // song told to follow is heard as the fade ends. Answers which play
    // ends then and at which place in it, or null with nothing to fade
    Now fade(double seconds) {

        synchronized (lock) {

            if (closed || !playing || !begun || wanted == null || wanted.to >= 0 || marks.isEmpty()) {
                return null;
            }

            // One that is on already goes on to its end, with what was to
            // follow it left out
            boolean on = fadeEnd > ringOut;
            Mark last = marks.get(marks.size() - 1);
            RaopSession s = session;
            boolean unheard = s != null && s.frameHeard() < last.frame;
            double sec = Math.max(0, unheard ? Math.min(FADE_UNHEARD_SEC, seconds) : seconds);
            long want = on ? fadeEnd - ringOut : Math.round(sec * RATE);
            long count = Math.min(want, ringIn - ringOut) / RaopSession.FRAMES * RaopSession.FRAMES;
            long end = ringOut + count;

            for (long i = 0; i < count && !on; i++) {

                int at = (int) ((ringOut + i) % (ring.length / 2)) * 2;
                double share = (count - i) / (double) count;

                ring[at] = (short) Math.round(ring[at] * share);
                ring[at + 1] = (short) Math.round(ring[at + 1] * share);
            }

            Item item = last.item;
            long place = last.place + (last.still ? 0 : headFrame - last.frame) + count;

            for (Mark r : ringMarks) {

                if (r.frame < end) {

                    item = r.item;
                    place = r.place + end - r.frame;
                }
            }

            ringMarks.removeIf(r -> r.frame >= end);
            ringIn = end;
            fadeEnd = end;
            items.clear();
            wanted.cut = true;
            lock.notifyAll();

            Now n = new Now();

            n.id = item.id;
            n.url = item.song.url;
            n.at = place / (double) RATE;
            return n;
        }
    }

    // A piece of a song, from one place in it to another and then quiet,
    // its last seconds faded out as many as said. At once, whatever plays
    void piece(String url, String title, double from, double to, double fade) {

        long first = Math.max(0, Math.round(from * RATE));

        play(new Item(song(url), first, Math.max(first, Math.round(to * RATE)),
            (int) Math.round(Math.max(0, Math.min(60, fade)) * RATE), title, ""), from, false);
    }

    private void play(Item item, double at, boolean follows) {

        int mine;

        synchronized (lock) {

            if (closed) {
                return;
            }

            // Nothing is joined to a piece, which has an end of its own
            if (follows && playing && begun && wanted != null && wanted.to < 0 && restOf(wanted) <= REST_MAX) {

                wanted = item;
                items.add(item);
                lock.notifyAll();
                later(() -> name(item));
                return;
            }

            mine = ++round;
            wanted = item;
            playing = true;
            begun = false;
            heldAt = at;
            clear();
            items.add(item);
            lock.notifyAll();
        }

        later(() -> begin(item, mine));
    }

    // What is left of a song that is on its way, in frames. Called with lock
    private long restOf(Item item) {

        if (item.cut) {
            return 0;
        }

        long total = item.song.samples();

        if (total < 0) {
            return Long.MAX_VALUE;
        }

        long end = total * RATE / Math.max(1, item.song.hz());

        for (int i = marks.size() - 1; i >= 0; i--) {

            Mark m = marks.get(i);

            if (m.item == item) {

                RaopSession s = session;

                return end - (m.still || s == null ? m.place : m.place + Math.max(0, s.frameNow() - m.frame));
            }
        }

        return end - item.from;
    }

    // Nothing decoded and nothing to decode. Called with lock
    private void clear() {

        items.clear();
        marks.clear();
        ringMarks.clear();
        ringOut = ringIn;
        fadeEnd = ringIn;
        lock.notifyAll();
    }

    private void begin(Item item, int mine) {

        try {

            RaopSession s = session;

            if (s != null && s.isOpen()) {

                if (s.running()) {

                    s.flush();
                    drained = System.nanoTime() + DRAIN_NS;
                }
            } else {
                connect();
            }

            // Enough decoded before the first of it goes, so the start has
            // no holes
            synchronized (lock) {

                while (!closed && mine == round && (ringIn - ringOut < BEGIN && !item.decoded
                    || System.nanoTime() < drained)) {

                    lock.wait(Math.max(1, Math.min(500, (drained - System.nanoTime()) / 1000000 + 1)));
                }

                if (closed || mine != round || !playing) {
                    return;
                }

                shape.fresh();
                begun = true;
                s = session;
            }

            if (s != null) {
                s.start();
            }

            name(item);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {

            synchronized (lock) {

                if (closed || mine != round) {
                    return;
                }
            }

            again(String.valueOf(e.getMessage()), mine);
        }
    }

    private void name(Item item) {

        RaopSession s = session;

        if (s == null || !s.isOpen()) {
            return;
        }

        try {
            s.title(item.title, item.artist, "");
        } catch (IOException e) {
            owner.note("the song's name was not taken, " + e.getMessage());
        }
    }

    // Quiet at once. Answers with the place that was heard last
    double pause() {

        double at;

        synchronized (lock) {

            at = now().at;

            if (!playing) {
                return at;
            }

            round++;
            playing = false;
            begun = false;
            heldAt = at;
            pausedAt = System.nanoTime();
            clear();
        }

        later(() -> {

            RaopSession s = session;

            synchronized (lock) {

                if (playing) {
                    return;
                }
            }

            try {

                if (s != null && s.running()) {

                    s.flush();
                    drained = System.nanoTime() + DRAIN_NS;
                }
            } catch (IOException e) {
                owner.note("the pause was not taken, " + e.getMessage());
            }
        });
        return at;
    }

    // Let the speaker go after a while without music, so others can have it
    void idle() {

        RaopSession s = session;

        synchronized (lock) {

            if (playing || s == null || pausedAt == 0 || System.nanoTime() - pausedAt < IDLE_MS * 1000000L) {
                return;
            }
        }

        later(() -> {

            synchronized (lock) {

                if (playing || session == null) {
                    return;
                }

                session = null;
            }

            s.close();
            owner.note("the speaker is let go until the music plays again");
        });
    }

    void volume(float pct) {

        synchronized (lock) {

            volume = pct;
        }

        later(() -> {

            RaopSession s = session;
            float v;

            synchronized (lock) {
                v = volume;
            }

            // Several moves in a row send the last one only
            if (v != pct || s == null || !s.isOpen()) {
                return;
            }

            try {
                s.volume(v);
            } catch (IOException e) {
                owner.note("the volume was not taken, " + e.getMessage());
            }
        });
    }

    // End it all
    void close() {

        RaopSession s;

        synchronized (lock) {

            closed = true;
            playing = false;
            round++;
            clear();
            s = session;
            session = null;
        }

        later(() -> {

            if (s != null) {
                s.close();
            }
        });
        work.shutdown();
    }

    // The session ended by itself
    private void gone(RaopSession s, String why, boolean hungUp) {

        int mine;
        boolean on;

        synchronized (lock) {

            if (closed || s != session) {
                return;
            }

            // The place it got to, for going on there
            Now n = now();

            if (!n.waiting) {
                heldAt = wanted != null && wanted.song.url.equals(n.url) ? n.at : 0;
            }

            begun = false;
            session = null;
            on = playing;
            mine = round;
        }

        // A speaker that hangs up was taken by somebody else or stopped, and
        // is not taken back. Without music it is reached at the next Play
        if (!on) {

            owner.note(why + ", reached again at the next play");
            return;
        }

        if (hungUp) {

            end(why);
            return;
        }

        later(() -> again(why, mine));
    }

    private void again(String why, int mine) {

        String last = why;

        for (int i = 0; i < TRIES; i++) {

            Now at;
            Item item;

            synchronized (lock) {

                if (closed || mine != round || !playing) {
                    return;
                }

                at = now();
                item = wanted;
            }

            // Nothing more to try with a speaker that says no
            if (last.contains("password") || last.contains("something else")) {
                break;
            }

            owner.note(last + ", trying again");
            Io.sleep(1000L << i);

            try {

                connect();
            } catch (IOException e) {

                last = String.valueOf(e.getMessage());
                continue;
            }

            // One faded out is over, what comes after it is still to come
            if (item != null && !item.cut) {
                play(item.song.url, item.title, item.artist, Math.max(0, at.url.equals(item.song.url) ? at.at : 0), false,
                    item.id, 0);
            }

            return;
        }

        end(last);
    }

    private void end(String why) {

        synchronized (lock) {

            if (closed) {
                return;
            }
        }

        close();
        owner.lost(why);
    }

    // One block for the stream, from what is decoded
    private boolean give(RaopSession s, long frame, byte[] pcm) {

        synchronized (lock) {

            if (s != session || !begun) {
                return false;
            }

            if (ringIn - ringOut < RaopSession.FRAMES) {

                Item end = items.isEmpty() ? null : items.get(items.size() - 1);

                if (end == null || end.to < 0 || !end.decoded) {
                    return false;
                }

                // After a piece nothing more comes, so its silence goes out
                // on time rather than waited for: a speaker that was just
                // connected lost the last of a short one in that wait
                Arrays.fill(pcm, (byte) 0);
                shape.block(pcm, RaopSession.FRAMES);
                quiet(s, frame);
                return true;
            }

            Mark last = marks.isEmpty() ? null : marks.get(marks.size() - 1);

            // Every song that begins in this block gets its mark
            while (!ringMarks.isEmpty() && ringMarks.get(0).frame < ringOut + RaopSession.FRAMES) {

                Mark r = ringMarks.remove(0);

                last = mark(frame + (r.frame - ringOut), r.item, r.place, false);
            }

            if (last != null && last.still) {
                mark(frame, last.item, last.place, false);
            }

            int at = (int) (ringOut % (ring.length / 2)) * 2;

            for (int i = 0; i < RaopSession.FRAMES * 2; i++) {

                short v = ring[at];

                pcm[i * 2] = (byte) v;
                pcm[i * 2 + 1] = (byte) (v >> 8);
                at = at + 1 == ring.length ? 0 : at + 1;
            }

            ringOut += RaopSession.FRAMES;
            headFrame = frame + RaopSession.FRAMES;
            lock.notifyAll();
            shape.block(pcm, RaopSession.FRAMES);
            return true;
        }
    }

    // Called with lock
    private Mark mark(long frame, Item item, long place, boolean still) {

        Mark m = new Mark();

        m.frame = frame;
        m.item = item;
        m.place = place;
        m.still = still;
        marks.add(m);

        while (marks.size() > 64) {
            marks.remove(0);
        }

        return m;
    }

    // A silent block went out: the place stands still from here
    private void quiet(RaopSession s, long frame) {

        synchronized (lock) {

            if (s != session) {
                return;
            }

            // Too little for a block and no song after it: the last
            // hundredth of a second of a song is let go
            Item end = items.isEmpty() ? null : items.get(items.size() - 1);

            if (end == null || end.decoded) {

                ringOut = ringIn;
                ringMarks.clear();
            }

            Mark last = marks.isEmpty() ? null : marks.get(marks.size() - 1);

            if (last != null && !last.still) {
                mark(frame, last.item, last.place + frame - last.frame, true);
            }
        }
    }

    // Where the speaker is now
    Now now() {

        Now n = new Now();
        RaopSession s = session;

        synchronized (lock) {

            Item item = wanted;

            if (item == null) {
                return n;
            }

            n.url = item.song.url;
            n.id = item.id;
            n.at = heldAt;
            n.from = heldAt;

            if (!playing) {
                return n;
            }

            if (!begun || s == null || marks.isEmpty()) {

                n.waiting = true;
                return n;
            }

            long heard = s.frameHeard();
            Mark m = marks.get(0);

            for (Mark x : marks) {

                if (x.frame <= heard) {
                    m = x;
                }
            }

            n.url = m.item.song.url;
            n.id = m.item.id;
            n.from = m.item.from / (double) RATE;
            n.at = (m.place + (m.still ? 0 : heard - m.frame)) / (double) RATE;
            n.going = !m.still;
            return n;
        }
    }

    // All that decides whether a sound goes out, for the log when none does
    String state() {

        RaopSession s = session;

        synchronized (lock) {

            Item item = wanted;
            StringBuilder out = new StringBuilder();

            out.append(playing ? "playing" : "paused").append(begun ? ", begun" : ", not begun")
                .append(s == null ? ", no session" : s.running() ? ", stream runs" : ", stream stands")
                .append(", ").append(ringIn - ringOut).append(" frames ready, ").append(items.size()).append(" songs");

            if (item != null) {

                out.append(", this one ").append(items.contains(item) ? "" : "not ").append("in line, ")
                    .append(item.decoded ? "done" : "being decoded").append(", ").append(item.given)
                    .append(" frames given, ").append(item.song.about())
                    .append(item.song.broken() ? ", " + item.song.why() : item.song.complete() ? ", whole" : ", still coming");
            }

            return out.toString();
        }
    }

    // Seconds decoded and not sent yet
    double ahead() {

        synchronized (lock) {
            return (ringIn - ringOut) / (double) RATE;
        }
    }

    // Packets sent, sent again, and sent silent
    long[] counts() {

        RaopSession s = session;

        return s == null ? new long[3] : new long[] { s.sentCount(), s.resentCount(), s.silentCount() };
    }

    // The decoding thread, one song after the other
    private void decodeAll() {

        owner.soundThread();

        while (true) {

            Item item = null;

            try {

                synchronized (lock) {

                    while (!closed && item == null) {

                        for (Item i : items) {

                            if (!i.decoded && item == null) {
                                item = i;
                            }
                        }

                        if (item == null) {
                            lock.wait();
                        }
                    }

                    if (closed) {
                        return;
                    }
                }

                decode(item);
            } catch (InterruptedException e) {
                return;
            } catch (IOException | RuntimeException e) {

                owner.note("the song could not be decoded, " + e.getMessage() + ", " + item.song.about());

                // Read anew once, from the start of it all, before the
                // song is given up
                item.song.spoil(String.valueOf(e.getMessage()));

                if (item.given == 0 && !item.again) {

                    item.again = true;
                    item.song = song(item.song.url);
                    owner.note("the song is read once more");
                    continue;
                }

                owner.mute(item.title, String.valueOf(e.getMessage()));
            }

            synchronized (lock) {

                if (item != null) {
                    item.decoded = true;
                }

                lock.notifyAll();
            }
        }
    }

    // Called with lock
    private boolean dropped(Item item) {
        return closed || !items.contains(item);
    }

    private void decode(Item item) throws IOException, InterruptedException {

        Mp3Song song = item.song;
        int got;

        while ((got = song.waitFrame(0, 500)) == 0) {

            synchronized (lock) {

                if (dropped(item)) {
                    return;
                }
            }
        }

        if (song.broken()) {
            throw new IOException(song.why());
        }

        boolean sound = false;

        if (got > 0) {

            try {
                sound = decodeMp3(item);
            } catch (IOException e) {

                // In the middle of a song there is nothing to begin again
                if (item.given > 0) {
                    throw e;
                }

                owner.note("not decoded as MP3, " + e.getMessage());
            }
        }

        // Not one MP3 frame in it, or none that gave a sound. The reader for
        // any kind wants all of the file
        if (!sound) {

            while (song.waitWhole(500) == 0) {

                synchronized (lock) {

                    if (dropped(item)) {
                        return;
                    }
                }
            }

            decodeWhole(item);
        }
    }

    // A file read whole by a reader that knows more kinds than MP3
    private void decodeWhole(Item item) throws IOException, InterruptedException {

        Mp3Song song = item.song;

        owner.note("read another way, " + song.about());

        long fromUs = item.from * 1000000L / RATE;
        Whole whole = owner.whole(song.bytes(), song.size(), fromUs);
        Resample resample = null;
        long given = 0;
        long drop = -1;
        long total = 0;

        try {

            short[] out;

            while ((out = whole.next()) != null) {

                synchronized (lock) {

                    if (dropped(item)) {
                        return;
                    }
                }

                int count = out.length / 2;
                int from = 0;

                if (count == 0) {
                    continue;
                }

                // It begins a little before the place asked for
                if (drop < 0) {

                    drop = Math.max(0, (fromUs - whole.firstUs()) * whole.hz() / 1000000L);
                    total = whole.firstUs() * whole.hz() / 1000000L;
                    resample = whole.hz() == RATE ? null : new Resample(whole.hz(), RATE);
                }

                total += count;
                from = (int) Math.min(drop, count);
                drop -= from;
                count -= from;

                if (count == 0) {
                    continue;
                }

                if (resample != null) {

                    out = resample.go(out, from, count);
                    from = 0;
                    count = out.length / 2;
                }

                if (!put(item, out, from, count, given == 0 && count > 0)) {
                    return;
                }

                given += count;
            }

            if (total > 0) {
                song.learned(total, whole.hz());
            }
        } finally {
            whole.close();
        }

        if (given == 0) {
            throw new IOException("nothing in its file could be played");
        }
    }

    // Answers false when nothing at all came out of a song that has more
    private boolean decodeMp3(Item item) throws IOException, InterruptedException {

        Mp3Song song = item.song;
        int got;
        int hz = song.hz();
        int per = song.perFrame();
        long target = item.from * hz / RATE + song.skip();
        int first = (int) Math.max(0, target / per - RUN_UP);
        Decoder decoder = owner.decoder(hz, song.channels());
        Resample resample = hz == RATE ? null : new Resample(hz, RATE);

        try {

            long drop = target - (long) first * per - decoder.leaves();
            long place = target - song.skip();
            long began = place;
            boolean marked = false;

            for (int n = first; ; n++) {

                while ((got = song.waitFrame(n, 500)) == 0) {

                    synchronized (lock) {

                        if (dropped(item)) {
                            return true;
                        }
                    }
                }

                short[] out = decoder.feed(got > 0 ? song.frame(n) : null);
                int from = 0;
                int count = out.length / 2;

                if (drop > 0) {

                    from = (int) Math.min(drop, count);
                    drop -= from;
                }

                long total = song.samples();

                // What the encoder added at the end is not music
                if (total >= 0 && place + (count - from) > total) {
                    count = from + (int) Math.max(0, total - place);
                }

                if (count > from) {

                    place += count - from;

                    short[] part = out;
                    int partFrom = from;
                    int partCount = count - from;

                    if (resample != null) {

                        part = resample.go(out, from, count - from);
                        partFrom = 0;
                        partCount = part.length / 2;
                    }

                    if (!put(item, part, partFrom, partCount, !marked)) {
                        return true;
                    }

                    if (!marked && partCount > 0) {

                        marked = true;
                        owner.note("decoded as " + song.about());
                    }
                }

                if (got < 0) {
                    return marked || total - began < hz;
                }
            }
        } finally {
            decoder.close();
        }
    }

    // Decoded sound into the ring, waiting for room. False when the item is
    // not wanted any more, or a piece is all there
    private boolean put(Item item, short[] pcm, int from, int all, boolean first) throws InterruptedException {

        long left = item.to < 0 ? Long.MAX_VALUE : Math.max(0, item.to - item.from - item.given);
        boolean last = all >= left;
        int count = (int) Math.min(all, left);

        synchronized (lock) {

            while (!dropped(item) && ringIn - ringOut + count > AHEAD) {
                lock.wait();
            }

            if (dropped(item)) {
                return false;
            }

            if (first && count > 0) {

                Mark m = new Mark();

                m.frame = ringIn;
                m.item = item;
                m.place = item.from;
                ringMarks.add(m);
            }

            int at = (int) (ringIn % (ring.length / 2)) * 2;

            for (int i = from * 2; i < (from + count) * 2; i++) {

                long k = item.given + i / 2 - from;
                short v = k < item.rise ? (short) Math.round(pcm[i] * (double) k / item.rise) : pcm[i];

                ring[at] = item.fade > 0 ? faded(v, left - (i / 2 - from), item.fade) : v;
                at = at + 1 == ring.length ? 0 : at + 1;
            }

            ringIn += count;
            item.given += count;

            // Blocks go out whole, so a piece that is over is filled up
            // with silence for its last hundredth of a second to be heard
            while (last && (ringIn - ringOut) % RaopSession.FRAMES != 0) {

                ring[at] = 0;
                ring[at + 1] = 0;
                at = at + 2 == ring.length ? 0 : at + 2;
                ringIn++;
            }

            lock.notifyAll();
            return !last;
        }
    }

    // A sample this many frames before the end of a piece that fades out
    private static short faded(short v, long left, int fade) {
        return left >= fade ? v : (short) Math.round(v * (double) left / fade);
    }

    // From one sample rate to another, in stereo, with a filter that keeps
    // what the new rate cannot hold out of it
    static final class Resample {

        private static final int TAPS = 32;

        private final int up;
        private final int down;
        private final float[][] filter;
        private float[] hold = new float[TAPS * 2];
        private int held = TAPS / 2;
        private long phase;

        Resample(int from, int to) {

            int a = from;
            int b = to;

            while (b != 0) {

                int t = a % b;

                a = b;
                b = t;
            }

            up = to / a;
            down = from / a;
            filter = new float[up][TAPS];

            double cut = Math.min(1, to / (double) from) * 0.94;

            for (int p = 0; p < up; p++) {

                double sum = 0;

                for (int i = 0; i < TAPS; i++) {

                    double x = i - TAPS / 2 + 1 - p / (double) up;
                    double w = 0.5 + 0.5 * Math.cos(Math.PI * Math.max(-1, Math.min(1, x / (TAPS / 2.0))));
                    double v = Math.abs(x) < 1e-9 ? cut : Math.sin(Math.PI * x * cut) / (Math.PI * x);

                    filter[p][i] = (float) (v * w);
                    sum += v * w;
                }

                for (int i = 0; i < TAPS; i++) {
                    filter[p][i] /= (float) sum;
                }
            }
        }

        short[] go(short[] pcm, int from, int count) {

            float[] all = new float[(held + count) * 2];

            System.arraycopy(hold, 0, all, 0, held * 2);

            for (int i = 0; i < count * 2; i++) {
                all[held * 2 + i] = pcm[from * 2 + i];
            }

            int have = held + count;
            short[] out = new short[(int) ((long) count * up / down + 2) * 2];
            int n = 0;
            int at = 0;

            while (at + TAPS <= have && n + 2 <= out.length) {

                float[] f = filter[(int) phase];
                float l = 0;
                float r = 0;

                for (int i = 0; i < TAPS; i++) {

                    l += all[(at + i) * 2] * f[i];
                    r += all[(at + i) * 2 + 1] * f[i];
                }

                out[n++] = (short) Math.max(-32768, Math.min(32767, Math.round(l)));
                out[n++] = (short) Math.max(-32768, Math.min(32767, Math.round(r)));
                phase += down;
                at += (int) (phase / up);
                phase %= up;
            }

            held = have - at;
            hold = new float[Math.max(TAPS, held) * 2];
            System.arraycopy(all, at * 2, hold, 0, held * 2);

            short[] exact = new short[n];

            System.arraycopy(out, 0, exact, 0, n);
            return exact;
        }
    }
}
