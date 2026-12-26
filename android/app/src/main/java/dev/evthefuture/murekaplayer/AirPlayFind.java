/*
 * Mureka Player - load and play all Mureka songs of an account
 * Android host, finding AirPlay speakers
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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

// Asks the network which AirPlay speakers there are, over multicast DNS.
// Only what takes the older AirPlay answers to this name. Plain Java
final class AirPlayFind {

    static final String KIND = "_raop._tcp.local";

    private static final String GROUP = "224.0.0.251";
    private static final int PORT = 5353;
    private static final int ASK_AGAIN_MS = 700;

    private static final int A = 1;
    private static final int PTR = 12;
    private static final int TXT = 16;
    private static final int SRV = 33;

    // A speaker, as the network told of it
    static final class Speaker {

        // Its name without the numbers in front, and the whole of it, which
        // stays the same when its address changes
        String name = "";
        String key = "";
        String host = "";
        int port;

        // Takes sound that is not encrypted, and wants a password
        boolean plain = true;
        boolean password;
        String model = "";
    }

    // What has been told so far, by the names used in the answers
    static final class Seen {

        final List<String> names = new ArrayList<>();
        final Map<String, String> hosts = new LinkedHashMap<>();
        final Map<String, Integer> ports = new LinkedHashMap<>();
        final Map<String, Map<String, String>> texts = new LinkedHashMap<>();
        final Map<String, String> addresses = new LinkedHashMap<>();
    }

    private AirPlayFind() {
    }

    // The speakers that answered within the time given. Waits, so never on
    // the main thread
    static List<Speaker> find(int ms) throws IOException {

        Seen seen = new Seen();

        try (MulticastSocket s = new MulticastSocket(null)) {

            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(PORT));
            s.setTimeToLive(255);

            InetSocketAddress group = new InetSocketAddress(GROUP, PORT);
            List<NetworkInterface> nets = MdnsResponder.usableInterfaces();

            for (NetworkInterface ni : nets) {

                try {
                    s.joinGroup(group, ni);
                } catch (IOException e) {
                    // This one will not carry multicast
                }
            }

            long until = System.nanoTime() + ms * 1000000L;
            long askAt = 0;
            byte[] buf = new byte[9000];

            while (true) {

                long now = System.nanoTime();

                if (now >= until) {
                    break;
                }

                if (askAt == 0 || now >= askAt) {

                    askAt = now + ASK_AGAIN_MS * 1000000L;

                    for (byte[] q : questions(seen)) {
                        sendAll(s, nets, q);
                    }
                }

                DatagramPacket in = new DatagramPacket(buf, buf.length);

                s.setSoTimeout((int) Math.max(1, Math.min(until - now, askAt - now) / 1000000L));

                try {

                    s.receive(in);

                    int before = missing(seen);
                    int names = seen.names.size();

                    read(buf, in.getLength(), seen);

                    // A new speaker without its address is asked about at
                    // once, not at the next turn
                    if (seen.names.size() != names && missing(seen) > before) {
                        askAt = Math.min(askAt, System.nanoTime() + 50000000L);
                    }
                } catch (SocketTimeoutException e) {
                    // Time to ask again, or to end
                }
            }
        }

        return speakers(seen);
    }

    private static void sendAll(MulticastSocket s, List<NetworkInterface> nets, byte[] q) {

        for (NetworkInterface ni : nets) {

            try {

                s.setNetworkInterface(ni);
                s.send(new DatagramPacket(q, q.length, InetAddress.getByName(GROUP), PORT));
            } catch (IOException e) {
                // This interface cannot send right now
            }
        }
    }

    private static int missing(Seen seen) {

        int n = 0;

        for (String name : seen.names) {

            String host = seen.hosts.get(name);

            if (host == null || !seen.addresses.containsKey(host)) {
                n++;
            }
        }

        return n;
    }

    // Who there is, and what is still not known of those that answered
    static List<byte[]> questions(Seen seen) {

        List<byte[]> out = new ArrayList<>();

        out.add(question(KIND, PTR));

        for (String name : seen.names) {

            String host = seen.hosts.get(name);

            if (host == null) {

                out.add(question(name, SRV));
                out.add(question(name, TXT));
            } else if (!seen.addresses.containsKey(host)) {
                out.add(question(host, A));
            }
        }

        return out;
    }

    // A name's dots inside a label are kept as a backslash and a dot
    private static byte[] question(String name, int type) {

        ByteArrayOutputStream out = new ByteArrayOutputStream();

        for (int b : new int[] { 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0 }) {
            out.write(b);
        }

        for (String label : name.split("(?<!\\\\)\\.")) {

            byte[] raw = label.replace("\\.", ".").getBytes(StandardCharsets.UTF_8);
            int size = Math.min(63, raw.length);

            out.write(size);
            out.write(raw, 0, size);
        }

        out.write(0);
        out.write(type >> 8);
        out.write(type);
        out.write(0);
        out.write(1);
        return out.toByteArray();
    }

    // One answer read into what is known. A packet that breaks off gives
    // what came before
    static void read(byte[] d, int length, Seen seen) {

        if (length < 12 || (d[2] & 0x80) == 0) {
            return;
        }

        try {

            int questions = u16(d, 4);
            int records = u16(d, 6) + u16(d, 8) + u16(d, 10);
            int[] at = { 12 };

            for (int i = 0; i < questions; i++) {

                name(d, length, at);
                at[0] += 4;
            }

            for (int i = 0; i < records; i++) {

                String name = name(d, length, at);

                if (at[0] + 10 > length) {
                    return;
                }

                int type = u16(d, at[0]);
                boolean gone = u16(d, at[0] + 4) == 0 && u16(d, at[0] + 6) == 0;
                int size = u16(d, at[0] + 8);
                int start = at[0] + 10;

                if (start + size > length) {
                    return;
                }

                at[0] = start + size;
                record(d, length, seen, name, type, start, size, gone);
            }
        } catch (IndexOutOfBoundsException e) {
            // Broken off
        }
    }

    private static void record(byte[] d, int length, Seen seen, String name, int type, int start, int size,
        boolean gone) {

        String low = name.toLowerCase(Locale.ROOT);

        if (type == PTR && low.equals(KIND)) {

            String who = name(d, length, new int[] { start });

            if (gone) {
                seen.names.remove(who);
            } else if (!seen.names.contains(who) && seen.names.size() < 64) {
                seen.names.add(who);
            }
        } else if (type == SRV && size > 6 && low.endsWith("." + KIND) && !gone) {

            seen.ports.put(name, u16(d, start + 4));
            seen.hosts.put(name, name(d, length, new int[] { start + 6 }).toLowerCase(Locale.ROOT));
        } else if (type == TXT && low.endsWith("." + KIND) && !gone) {

            Map<String, String> text = new LinkedHashMap<>();
            int at = start;

            while (at < start + size) {

                int n = d[at++] & 0xff;

                if (at + n > start + size) {
                    break;
                }

                String kv = new String(d, at, n, StandardCharsets.UTF_8);
                int cut = kv.indexOf('=');

                if (cut > 0) {
                    text.put(kv.substring(0, cut).toLowerCase(Locale.ROOT), kv.substring(cut + 1));
                }

                at += n;
            }

            seen.texts.put(name, text);
        } else if (type == A && size == 4 && !gone && seen.addresses.size() < 256) {

            // The first address stays, a speaker on two networks answers
            // with both
            String text = (d[start] & 0xff) + "." + (d[start + 1] & 0xff) + "." + (d[start + 2] & 0xff) + "."
                + (d[start + 3] & 0xff);

            if (usable(text)) {
                seen.addresses.putIfAbsent(low, text);
            }
        }
    }

    // An ordinary address, not the machine itself or the whole network
    private static boolean usable(String text) {

        try {

            InetAddress a = InetAddress.getByName(text);

            return a instanceof Inet4Address && !a.isAnyLocalAddress() && !a.isLoopbackAddress()
                && !a.isMulticastAddress();
        } catch (IOException e) {
            return false;
        }
    }

    private static int u16(byte[] d, int at) {
        return (d[at] & 0xff) << 8 | d[at + 1] & 0xff;
    }

    // A name, following the pointers back that names are shortened with
    private static String name(byte[] d, int length, int[] at) {

        StringBuilder out = new StringBuilder();
        int pos = at[0];
        int end = -1;

        for (int hops = 0; hops < 64; hops++) {

            if (pos >= length) {
                throw new IndexOutOfBoundsException();
            }

            int n = d[pos] & 0xff;

            if (n == 0) {

                pos++;
                break;
            }

            if ((n & 0xc0) == 0xc0) {

                if (end < 0) {
                    end = pos + 2;
                }

                pos = (n & 0x3f) << 8 | d[pos + 1] & 0xff;
                continue;
            }

            if (pos + 1 + n > length) {
                throw new IndexOutOfBoundsException();
            }

            if (out.length() > 0) {
                out.append('.');
            }

            out.append(new String(d, pos + 1, n, StandardCharsets.UTF_8).replace(".", "\\."));
            pos += 1 + n;
        }

        at[0] = end >= 0 ? end : pos;
        return out.toString();
    }

    // The speakers whose address is known
    static List<Speaker> speakers(Seen seen) {

        List<Speaker> out = new ArrayList<>();

        for (String full : seen.names) {

            String host = seen.hosts.get(full);
            String address = host == null ? null : seen.addresses.get(host);

            if (address == null) {
                continue;
            }

            Map<String, String> text = seen.texts.get(full);
            Speaker s = new Speaker();
            String label = full.substring(0, Math.max(0, full.length() - KIND.length() - 1)).replace("\\.", ".");
            int cut = label.indexOf('@');

            s.key = label;
            s.name = cut >= 0 ? label.substring(cut + 1) : label;
            s.host = address;
            s.port = seen.ports.get(full);

            if (text != null) {

                String kinds = text.get("et");

                s.plain = kinds == null || ("," + kinds.replace(" ", "") + ",").contains(",0,");
                s.password = "true".equalsIgnoreCase(text.get("pw"));
                s.model = text.get("am") == null ? "" : text.get("am");
            }

            out.add(s);
        }

        return out;
    }
}
