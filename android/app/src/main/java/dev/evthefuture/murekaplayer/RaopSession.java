/*
 * Mureka Player - load and play all Mureka songs of an account
 * Android host, a session with an AirPlay speaker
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

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

// One session with an AirPlay speaker, the older kind that shairport-sync,
// Snapcast's AirPlay source among them, and AirPort Express take: RTSP for
// the control, RTP over UDP for the sound, Apple Lossless in packets of 352
// frames, not encrypted. Plain Java, nothing of Android's
final class RaopSession {

    static final int RATE = 44100;
    static final int FRAMES = 352;
    static final int PCM_BYTES = FRAMES * 4;

    // Packets kept to send again, about eight seconds of them
    private static final int KEEP = 1024;

    // How long before a block is due at the speaker it has to be on its way.
    // Until then the source may still come with it
    private static final int MARGIN_FRAMES = RATE * 3 / 10;

    private static final int CONNECT_MS = 5000;
    private static final int ANSWER_MS = 6000;
    private static final int MAX_BODY = 65536;
    private static final long NTP_OFFSET = 2208988800L;

    // Where the sound comes from
    interface Source {

        // Fill the block that starts at this frame of the stream, 16 bits
        // little endian in stereo. False when there is nothing yet. Called
        // on the sending thread and must not wait
        boolean read(long frame, byte[] pcm);

        // A block of silence went out in this place instead
        void silent(long frame);
    }

    // What the owner is told
    interface Listener {

        // First on the sending thread, for its priority
        void sending();

        // The speaker went away, by hanging up itself or not. Not called
        // after close()
        void lost(String why, boolean hungUp);
    }

    private static final class Answer {

        int code;
        final Map<String, String> headers = new LinkedHashMap<>();
        byte[] body = new byte[0];
    }

    private final InetAddress host;
    private final int port;
    private final int latency;
    private final Source source;
    private final Listener listener;
    private final String sessionId;
    private final String clientId;
    private final int ssrc;

    private Socket rtsp;
    private OutputStream rtspOut;
    private final BlockingQueue<Answer> answers = new LinkedBlockingQueue<>();
    private final Object rtspLock = new Object();
    private int cseq;
    private String session = "";
    private String url = "";

    private DatagramSocket audio;
    private DatagramSocket control;
    private DatagramSocket timing;
    private int audioPort;
    private int controlPort;

    private volatile boolean open;
    private volatile boolean closed;

    // Being closed from here, so the speaker hanging up is no loss
    private volatile boolean closing;

    // The stream's own count of frames. The number in the packets is this
    // plus a random start, cut to 32 bits
    private final long rtpBase;
    private final int seqBase;
    private final Object streamLock = new Object();
    private boolean streaming;
    private boolean firstPacket;
    private long nextFrame;
    private long blocks;
    private long anchorNs;
    private long anchorFrame;
    private long lastSyncNs;

    // Whether the stream runs, when it began and its first frame then
    private volatile long[] clock = new long[3];
    private final byte[][] kept = new byte[KEEP][];

    private volatile long resent;
    private volatile long silentBlocks;
    private volatile long sentBlocks;

    RaopSession(InetAddress host, int port, int latencyFrames, Source source, Listener listener) {

        SecureRandom random = new SecureRandom();

        this.host = host;
        this.port = port;
        this.latency = latencyFrames;
        this.source = source;
        this.listener = listener;
        sessionId = String.valueOf(random.nextInt() & 0xffffffffL);
        clientId = String.format(Locale.ROOT, "%016X", random.nextLong());
        ssrc = random.nextInt();
        rtpBase = random.nextInt() & 0xffffffffL;
        seqBase = random.nextInt() & 0xffff;
    }

    // Connect and get the speaker ready to be sent to. Waits for the
    // network, so never on the main thread
    void open() throws IOException {

        boolean ok = false;

        try {

            rtsp = new Socket();
            rtsp.setTcpNoDelay(true);
            rtsp.connect(new InetSocketAddress(host, port), CONNECT_MS);
            rtspOut = rtsp.getOutputStream();

            String local = plain(rtsp.getLocalAddress());

            url = "rtsp://" + (local.indexOf(':') >= 0 ? "[" + local + "]" : local) + "/" + sessionId;

            audio = new DatagramSocket();
            control = new DatagramSocket();
            timing = new DatagramSocket();
            audio.setSendBufferSize(1 << 19);

            run("airplay-rtsp", this::readAnswers);
            run("airplay-timing", this::answerTiming);
            run("airplay-control", this::answerResends);

            check(ask("OPTIONS", "*", null, null, null), "OPTIONS");
            check(ask("ANNOUNCE", url, "application/sdp", describe(local), null), "ANNOUNCE");

            Answer setup = check(ask("SETUP", url, null, null, new String[] {
                "Transport", "RTP/AVP/UDP;unicast;interleaved=0-1;mode=record;control_port="
                    + control.getLocalPort() + ";timing_port=" + timing.getLocalPort()
            }), "SETUP");

            String transport = header(setup, "transport");

            session = header(setup, "session");
            audioPort = portIn(transport, "server_port");
            controlPort = portIn(transport, "control_port");

            if (audioPort <= 0) {
                throw new IOException("the speaker gave no port for the sound");
            }

            check(ask("RECORD", url, null, null, new String[] {
                "Range", "npt=0-",
                "RTP-Info", "seq=" + (seqBase & 0xffff) + ";rtptime=" + (rtpBase & 0xffffffffL)
            }), "RECORD");

            open = true;
            ok = true;
            run("airplay-send", this::send);
        } finally {

            if (!ok) {
                close();
            }
        }
    }

    // The stream's description. The same shortest and longest delay leaves
    // nothing for the speaker to add
    private byte[] describe(String local) {

        String kind = host.getAddress().length == 16 ? "IP6 " : "IP4 ";
        String text = "v=0\r\n"
            + "o=iTunes " + sessionId + " 0 IN " + kind + local + "\r\n"
            + "s=iTunes\r\n"
            + "c=IN " + kind + plain(host) + "\r\n"
            + "t=0 0\r\n"
            + "m=audio 0 RTP/AVP 96\r\n"
            + "a=rtpmap:96 AppleLossless\r\n"
            + "a=fmtp:96 " + FRAMES + " 0 16 40 10 14 2 255 0 0 " + RATE + "\r\n"
            + "a=min-latency:" + latency + "\r\n"
            + "a=max-latency:" + latency + "\r\n";

        return text.getBytes(StandardCharsets.US_ASCII);
    }

    // An address as text, without the interface a link-local one carries
    private static String plain(InetAddress a) {

        String text = a.getHostAddress();
        int cut = text == null ? -1 : text.indexOf('%');

        return cut >= 0 ? text.substring(0, cut) : String.valueOf(text);
    }

    // The frame that leaves now on the stream's clock. Without the lock, the
    // source is asked with it held
    long frameNow() {

        long[] c = clock;

        return c[0] == 0 ? c[2] : c[2] + Math.round((System.nanoTime() - c[1]) * (double) RATE / 1e9);
    }

    // The frame heard at the speaker now, as far as the speaker says itself
    long frameHeard() {
        return frameNow() - latency;
    }

    private long frameAt(long ns) {
        return anchorFrame + Math.round((ns - anchorNs) * (double) RATE / 1e9);
    }

    boolean isOpen() {
        return open && !closed;
    }

    // Whether the stream is being sent
    boolean running() {
        return isOpen() && clock[0] != 0;
    }

    // Packets the speaker asked for again
    long resentCount() {
        return resent;
    }

    // Blocks that went out silent, nothing having come in time
    long silentCount() {
        return silentBlocks;
    }

    long sentCount() {
        return sentBlocks;
    }

    // Start sending. The first block is due from now
    void start() {

        synchronized (streamLock) {

            if (streaming || !isOpen()) {
                return;
            }

            anchorNs = System.nanoTime();
            anchorFrame = nextFrame;
            clock = new long[] { 1, anchorNs, anchorFrame };
            streaming = true;
            firstPacket = true;
            lastSyncNs = 0;
            streamLock.notifyAll();
        }
    }

    // Stop sending and throw away what the speaker holds, at once
    void flush() throws IOException {

        long frame;
        long block;

        synchronized (streamLock) {

            streaming = false;
            frame = nextFrame;
            block = blocks;
            clock = new long[] { 0, 0, frame };
        }

        check(ask("FLUSH", url, null, null, new String[] {
            "RTP-Info", "seq=" + ((seqBase + block) & 0xffff) + ";rtptime=" + ((rtpBase + frame) & 0xffffffffL)
        }), "FLUSH");
    }

    // Loudness from 0 to 100. The speaker takes -30 to 0 dB, and -144 as mute
    void volume(float pct) throws IOException {

        float db = pct <= 0 ? -144 : -30 + 30 * Math.min(100, pct) / 100;

        ask("SET_PARAMETER", url, "text/parameters",
            String.format(Locale.ROOT, "volume: %.6f\r\n", db).getBytes(StandardCharsets.US_ASCII), null);
    }

    // The song's name and artist, for a speaker that shows them
    void title(String title, String artist, String album) throws IOException {

        ByteArrayOutputStream in = new ByteArrayOutputStream();

        // One song: its kind, name, artist and album
        in.write(new byte[] { 'm', 'i', 'k', 'd', 0, 0, 0, 1, 2 });
        tag(in, "minm", title);
        tag(in, "asar", artist);
        tag(in, "asal", album);

        ByteArrayOutputStream out = new ByteArrayOutputStream();

        tag(out, "mlit", in.toByteArray());
        ask("SET_PARAMETER", url, "application/x-dmap-tagged", out.toByteArray(), new String[] {
            "RTP-Info", "rtptime=" + ((rtpBase + frameNow()) & 0xffffffffL)
        });
    }

    private static void tag(ByteArrayOutputStream out, String name, String text) throws IOException {
        tag(out, name, (text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
    }

    private static void tag(ByteArrayOutputStream out, String name, byte[] data) throws IOException {

        out.write(name.getBytes(StandardCharsets.US_ASCII));
        out.write(new byte[] {
            (byte) (data.length >> 24), (byte) (data.length >> 16), (byte) (data.length >> 8), (byte) data.length
        });
        out.write(data);
    }

    // End the session. The speaker is told when it still listens
    void close() {

        boolean told = open && !closed;

        closing = true;

        synchronized (streamLock) {

            streaming = false;
            streamLock.notifyAll();
        }

        if (told) {

            try {
                ask("TEARDOWN", url, null, null, null, 800);
            } catch (IOException e) {
                // Gone already
            }
        }

        shut();
    }

    private void shut() {

        closed = true;
        open = false;

        synchronized (streamLock) {

            streaming = false;
            streamLock.notifyAll();
        }

        try {

            if (rtsp != null) {
                rtsp.close();
            }
        } catch (IOException e) {
            // Closed as far as it goes
        }

        for (DatagramSocket s : new DatagramSocket[] { audio, control, timing }) {

            if (s != null) {
                s.close();
            }
        }
    }

    private void lose(String why, boolean hungUp) {

        if (closed) {
            return;
        }

        boolean was = open && !closing;

        shut();

        if (was) {
            listener.lost(why, hungUp);
        }
    }

    private void run(String name, Runnable work) {

        Thread t = new Thread(work, name);

        t.setDaemon(true);
        t.start();
    }

    // The sending thread: every block when it is due, a word about the
    // clock every second
    private void send() {

        listener.sending();

        byte[] pcm = new byte[PCM_BYTES];
        int burst = 0;

        try {

            while (!closed) {

                long wait;

                synchronized (streamLock) {

                    while (!streaming && !closed) {
                        streamLock.wait();
                    }

                    if (closed) {
                        return;
                    }

                    long now = System.nanoTime();
                    long due = frameAt(now);

                    if (lastSyncNs == 0 || now - lastSyncNs >= 1000000000L) {

                        sync(now, due, lastSyncNs == 0);
                        lastSyncNs = now;
                    }

                    if (nextFrame <= due) {

                        boolean got = source.read(nextFrame, pcm);

                        // Late is fine as long as the speaker still gets it
                        // in time, so a gap in the source up to then is not
                        // heard at all
                        if (got || due - nextFrame >= latency - MARGIN_FRAMES) {

                            if (!got) {

                                Arrays.fill(pcm, (byte) 0);
                                source.silent(nextFrame);
                                silentBlocks++;
                            }

                            packet(pcm);
                            wait = ++burst % 4 == 0 && nextFrame <= due ? 1 : 0;
                        } else {
                            wait = 5;
                        }
                    } else {

                        burst = 0;
                        wait = Math.max(1, (nextFrame - due) * 1000 / RATE);
                    }
                }

                if (wait > 0) {
                    Thread.sleep(wait);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            lose("sending the sound failed, " + e.getMessage(), false);
        }
    }

    // One block out, and kept in case the speaker misses it
    private void packet(byte[] pcm) throws IOException {

        byte[] p = new byte[12 + ALAC_BYTES];
        int seq = (int) ((seqBase + blocks) & 0xffff);

        p[0] = (byte) 0x80;
        p[1] = (byte) (firstPacket ? 0xe0 : 0x60);
        p[2] = (byte) (seq >> 8);
        p[3] = (byte) seq;
        put32(p, 4, rtpBase + nextFrame);
        put32(p, 8, ssrc);
        alac(pcm, p, 12);

        firstPacket = false;
        kept[seq % KEEP] = p;
        blocks++;
        sentBlocks++;
        nextFrame += FRAMES;

        try {
            audio.send(new DatagramPacket(p, p.length, host, audioPort));
        } catch (IOException e) {

            // A network gone for a moment loses packets, the speaker asks
            // for them again. The control connection tells when it is over
            if (closed || audio.isClosed()) {
                throw e;
            }
        }
    }

    // 23 bits of head, the samples as they are, 3 bits of end
    static final int ALAC_BYTES = (23 + FRAMES * 32 + 3 + 7) / 8;

    // Apple Lossless with its samples not packed, which every decoder takes
    static void alac(byte[] pcm, byte[] out, int at) {

        // Two channels in the first 3 bits, then 19 of nothing, then the bit
        // that says not packed. The 24th bit is the first of the sound
        out[at] = 0x20;
        out[at + 1] = 0;

        int carry = 1;
        int o = at + 2;

        for (int i = 0; i < PCM_BYTES; i += 2) {

            // Big endian here, one bit off the bytes
            int hi = pcm[i + 1] & 0xff;
            int lo = pcm[i] & 0xff;

            out[o++] = (byte) (carry << 1 | hi >> 7);
            carry = hi & 0x7f;
            out[o++] = (byte) (carry << 1 | lo >> 7);
            carry = lo & 0x7f;
        }

        // The last 7 bits of sound and 3 ones for the end
        out[o++] = (byte) (carry << 1 | 1);
        out[o] = (byte) 0xc0;
    }

    // Which frame is heard now, and which leaves now
    private void sync(long now, long due, boolean first) {

        byte[] p = new byte[20];

        p[0] = (byte) (first ? 0x90 : 0x80);
        p[1] = (byte) 0xd4;
        p[3] = 4;
        put32(p, 4, rtpBase + due - latency);
        putNtp(p, 8, now);
        put32(p, 16, rtpBase + due);

        try {
            control.send(new DatagramPacket(p, p.length, host, controlPort));
        } catch (IOException e) {
            // The next one comes in a second
        }
    }

    // The clock in the packets: seconds since 1900 and their fraction, of
    // the clock that never jumps. Only the difference matters
    private static void putNtp(byte[] p, int at, long ns) {

        long sec = Math.floorDiv(ns, 1000000000L);
        long part = Math.floorMod(ns, 1000000000L);

        put32(p, at, sec + NTP_OFFSET);
        put32(p, at + 4, (part << 32) / 1000000000L);
    }

    private static void put32(byte[] p, int at, long v) {

        p[at] = (byte) (v >> 24);
        p[at + 1] = (byte) (v >> 16);
        p[at + 2] = (byte) (v >> 8);
        p[at + 3] = (byte) v;
    }

    // The speaker asks what the clock is, every few seconds
    private void answerTiming() {

        byte[] buf = new byte[256];

        while (!closed) {

            DatagramPacket in = new DatagramPacket(buf, buf.length);

            try {

                timing.receive(in);

                long got = System.nanoTime();

                if (!host.equals(in.getAddress()) || in.getLength() < 32 || (buf[1] & 0x7f) != 0x52) {
                    continue;
                }

                byte[] out = new byte[32];

                out[0] = (byte) 0x80;
                out[1] = (byte) 0xd3;
                out[2] = buf[2];
                out[3] = buf[3];
                System.arraycopy(buf, 24, out, 8, 8);
                putNtp(out, 16, got);
                putNtp(out, 24, System.nanoTime());
                timing.send(new DatagramPacket(out, out.length, in.getSocketAddress()));
            } catch (IOException e) {

                if (timing.isClosed()) {
                    return;
                }

                Io.sleep(20);
            }
        }
    }

    // Packets the speaker missed, sent again
    private void answerResends() {

        byte[] buf = new byte[256];

        while (!closed) {

            DatagramPacket in = new DatagramPacket(buf, buf.length);

            try {

                control.receive(in);

                if (!host.equals(in.getAddress()) || in.getLength() < 8 || (buf[1] & 0x7f) != 0x55) {
                    continue;
                }

                int from = (buf[4] & 0xff) << 8 | buf[5] & 0xff;
                int count = Math.min(KEEP, (buf[6] & 0xff) << 8 | buf[7] & 0xff);

                for (int i = 0; i < count; i++) {

                    int seq = from + i & 0xffff;
                    byte[] p;

                    synchronized (streamLock) {
                        p = kept[seq % KEEP];
                    }

                    if (p == null || ((p[2] & 0xff) << 8 | p[3] & 0xff) != seq) {
                        continue;
                    }

                    byte[] out = new byte[4 + p.length];

                    out[0] = (byte) 0x80;
                    out[1] = (byte) 0xd6;
                    out[3] = 1;
                    System.arraycopy(p, 0, out, 4, p.length);
                    control.send(new DatagramPacket(out, out.length, in.getSocketAddress()));
                    resent++;
                }
            } catch (IOException e) {

                if (control.isClosed()) {
                    return;
                }

                Io.sleep(20);
            }
        }
    }

    // One request, and its answer
    private Answer ask(String method, String uri, String type, byte[] body, String[] extra) throws IOException {
        return ask(method, uri, type, body, extra, ANSWER_MS);
    }

    private Answer ask(String method, String uri, String type, byte[] body, String[] extra, int waitMs)
        throws IOException {

        synchronized (rtspLock) {

            if (closed) {
                throw new IOException("the session has ended");
            }

            StringBuilder head = new StringBuilder();

            head.append(method).append(' ').append(uri).append(" RTSP/1.0\r\n");
            head.append("CSeq: ").append(++cseq).append("\r\n");
            head.append("User-Agent: iTunes/7.6.2 (Windows; N;)\r\n");
            head.append("Client-Instance: ").append(clientId).append("\r\n");
            head.append("DACP-ID: ").append(clientId).append("\r\n");

            if (!session.isEmpty()) {
                head.append("Session: ").append(session).append("\r\n");
            }

            for (int i = 0; extra != null && i + 1 < extra.length; i += 2) {
                head.append(extra[i]).append(": ").append(extra[i + 1]).append("\r\n");
            }

            if (body != null) {

                head.append("Content-Type: ").append(type).append("\r\n");
                head.append("Content-Length: ").append(body.length).append("\r\n");
            }

            head.append("\r\n");

            ByteArrayOutputStream all = new ByteArrayOutputStream();

            all.write(head.toString().getBytes(StandardCharsets.UTF_8));

            if (body != null) {
                all.write(body);
            }

            answers.clear();
            rtspOut.write(all.toByteArray());
            rtspOut.flush();

            try {

                long until = System.nanoTime() + waitMs * 1000000L;

                while (true) {

                    Answer a = answers.poll(Math.max(0, until - System.nanoTime()), TimeUnit.NANOSECONDS);

                    if (a == null) {
                        throw new IOException("no answer to " + method);
                    }

                    if (a.code < 0) {
                        throw new IOException("the speaker hung up at " + method);
                    }

                    // A late answer to an earlier request is passed over
                    String of = header(a, "cseq");

                    if (of.isEmpty() || of.equals(String.valueOf(cseq))) {
                        return a;
                    }
                }
            } catch (InterruptedException e) {

                Thread.currentThread().interrupt();
                throw new IOException("stopped at " + method);
            }
        }
    }

    private static Answer check(Answer a, String method) throws IOException {

        if (a.code >= 200 && a.code < 300) {
            return a;
        }

        if (a.code == 401) {
            throw new IOException("the speaker wants a password, which is not supported");
        }

        if (a.code == 453) {
            throw new IOException("the speaker is playing something else");
        }

        throw new IOException("the speaker answered " + a.code + " to " + method);
    }

    private static String header(Answer a, String name) {

        String v = a.headers.get(name);

        return v == null ? "" : v;
    }

    private static int portIn(String transport, String name) {

        for (String part : transport.split(";")) {

            String[] kv = part.trim().split("=", 2);

            if (kv.length == 2 && kv[0].equalsIgnoreCase(name)) {

                try {

                    int p = Integer.parseInt(kv[1].trim());

                    return p > 0 && p < 65536 ? p : 0;
                } catch (NumberFormatException e) {
                    return 0;
                }
            }
        }

        return 0;
    }

    // Everything the speaker says on the control connection, whose end is
    // the speaker's end
    private void readAnswers() {

        String why = "the speaker closed the connection";
        boolean hungUp = true;

        try {

            InputStream in = new BufferedInputStream(rtsp.getInputStream());

            while (!closed) {

                String first = line(in);

                if (first == null) {
                    break;
                }

                if (first.isEmpty()) {
                    continue;
                }

                Answer a = new Answer();
                String[] parts = first.split(" ", 3);

                try {
                    a.code = parts.length > 1 ? Math.max(0, Integer.parseInt(parts[1])) : 0;
                } catch (NumberFormatException e) {
                    a.code = 0;
                }

                String text;

                while ((text = line(in)) != null && !text.isEmpty()) {

                    int cut = text.indexOf(':');

                    if (cut > 0 && a.headers.size() < 64) {
                        a.headers.put(text.substring(0, cut).trim().toLowerCase(Locale.ROOT),
                            text.substring(cut + 1).trim());
                    }
                }

                int size = 0;

                try {
                    size = Integer.parseInt(header(a, "content-length").isEmpty() ? "0" : header(a, "content-length"));
                } catch (NumberFormatException e) {
                    size = 0;
                }

                if (size < 0 || size > MAX_BODY) {
                    throw new IOException("an answer of " + size + " bytes");
                }

                a.body = new byte[size];

                int got = 0;

                while (got < size) {

                    int n = in.read(a.body, got, size - got);

                    if (n < 0) {
                        break;
                    }

                    got += n;
                }

                if (first.startsWith("RTSP/")) {
                    answers.add(a);
                }
            }
        } catch (IOException e) {

            why = "the connection to the speaker broke, " + e.getMessage();
            hungUp = false;
        }

        Answer end = new Answer();

        end.code = -1;
        answers.add(end);
        lose(why, hungUp);
    }

    private static String line(InputStream in) throws IOException {

        StringBuilder out = new StringBuilder();
        int c;

        while ((c = in.read()) != -1) {

            if (c == '\n') {
                return out.toString();
            }

            if (c != '\r') {
                out.append((char) c);
            }

            if (out.length() > 8192) {
                throw new IOException("a line without an end");
            }
        }

        return out.length() > 0 ? out.toString() : null;
    }
}
