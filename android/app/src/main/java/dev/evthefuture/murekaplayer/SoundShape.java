/*
 * Mureka Player - load and play all Mureka songs of an account
 * Android host, a sound profile on the sound sent to a speaker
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

import java.util.Arrays;

// A sound profile put on the sound that is sent to an AirPlay speaker: the
// bass cut, the nine bands, the compressor, the volume and the limiter, in
// the order and with the sums of the browser's sound engine, so a profile
// sounds the same here as over Bluetooth. Without a profile, or with one
// that changes nothing, the sound goes out as it is, sample for sample.
// Plain Java, used by the sending thread, the profile set by any
final class SoundShape {

    // The bands as SOUND_BANDS has them in src/player.js: the first a low
    // shelf, the last a high one, those between peaks
    static final double[] BANDS_HZ = { 63, 125, 250, 500, 1000, 2000, 4000, 8000, 16000 };
    private static final double PEAK_Q = 1.4;

    // The bass cut's Q, in dB as the browser has it, and where it is while
    // off, under all that is heard
    private static final double CUT_Q_DB = 0.7;
    private static final double CUT_OFF_HZ = 10;

    // How fast a change goes in, as in the player
    private static final double GLIDE_SEC = 0.05;

    // The limiter and the soft bend after it, FX_LIMIT_DB and the rest in
    // src/player.js
    private static final double LIMIT_DB = -1;
    private static final double LIMIT_RATIO = 20;
    private static final double BEND_FROM = 0.95;

    // What a profile asks for
    static final class Want {

        final double[] bands = new double[BANDS_HZ.length];
        double gain;
        double cut;
        double threshold;
        double ratio = 1;
        double knee;

        boolean flat() {

            for (double b : bands) {

                if (b != 0) {
                    return false;
                }
            }

            return gain == 0 && cut <= 0 && ratio <= 1;
        }

        // Turned up anywhere, the loud parts could go past full scale
        boolean boosts() {

            double most = 0;

            for (double b : bands) {
                most = Math.max(most, b);
            }

            return gain + most > 0;
        }
    }

    private static final Want FLAT = new Want();

    private final double rate;
    private volatile Want want = FLAT;
    private volatile boolean fresh = true;

    // Where the changes have got to
    private final double[] bands = new double[BANDS_HZ.length];
    private double gain;
    private double cut = CUT_OFF_HZ;
    private final Squeeze comp;
    private final Squeeze limit;
    private final Filter[] filters = new Filter[BANDS_HZ.length + 1];

    // Whether the sound goes through all this now
    private boolean on;
    private boolean settled;

    SoundShape(int rate) {

        this.rate = rate;
        comp = new Squeeze(rate, 0.003, 0.25);
        limit = new Squeeze(rate, 0.001, 0.1);

        for (int i = 0; i < filters.length; i++) {
            filters[i] = new Filter();
        }
    }

    // The profile from now on, null for none
    void want(Want w) {
        want = w == null ? FLAT : w;
    }

    // A new start: nothing of the sound before is left in it, and the
    // profile is there from the first sample
    void fresh() {
        fresh = true;
    }

    // One block of stereo in 16 bits, the low byte first, changed in place
    void block(byte[] pcm, int frames) {

        Want w = want;
        boolean start = fresh;

        if (start) {

            fresh = false;
            on = false;
            clear();
        }

        if (!on && w.flat()) {
            return;
        }

        // In or out over a block, as the way through takes a moment longer
        double mix = 1;
        double step = 0;

        if (!on) {

            on = true;

            if (start) {
                glide(w, 1);
            } else {

                clear();
                still();
                mix = 0;
                step = 1.0 / frames;
            }
        }

        if (!start) {
            glide(w, 1 - Math.exp(-frames / rate / GLIDE_SEC));
        }

        if (settled && w.flat()) {

            on = false;
            mix = 1;
            step = -1.0 / frames;
        }

        double out = Math.pow(10, gain / 20);

        for (int i = 0; i < frames; i++) {

            int at = i * 4;
            double dryL = (short) (pcm[at] & 255 | pcm[at + 1] << 8) / 32768.0;
            double dryR = (short) (pcm[at + 2] & 255 | pcm[at + 3] << 8) / 32768.0;
            double l = dryL;
            double r = dryR;

            for (Filter f : filters) {

                l = f.left(l);
                r = f.right(r);
            }

            comp.put(l, r);
            limit.put(comp.left * out, comp.right * out);
            l = bend(limit.left);
            r = bend(limit.right);

            if (step != 0) {

                mix += step;
                l = dryL + (l - dryL) * mix;
                r = dryR + (r - dryR) * mix;
            }

            store(pcm, at, l);
            store(pcm, at + 2, r);
        }
    }

    private static void store(byte[] pcm, int at, double v) {

        int n = (int) Math.max(-32768, Math.min(32767, Math.round(v * 32768)));

        pcm[at] = (byte) n;
        pcm[at + 1] = (byte) (n >> 8);
    }

    // Straight up to 0.95, never past 1
    private static double bend(double v) {

        double a = Math.abs(v);

        if (a <= BEND_FROM) {
            return v;
        }

        double rest = 1 - BEND_FROM;

        return Math.signum(v) * (BEND_FROM + rest * Math.tanh((a - BEND_FROM) / rest));
    }

    private void clear() {

        for (Filter f : filters) {
            f.clear();
        }

        comp.clear();
        limit.clear();
    }

    // As if nothing was asked for, to glide in from
    private void still() {

        Arrays.fill(bands, 0);
        gain = 0;
        cut = CUT_OFF_HZ;
        comp.set(0, 1, 0);
        limit.set(0, 1, 0);
    }

    // A share of the way to what is asked for, all of it with 1
    private void glide(Want w, double share) {

        double off = 0;

        for (int i = 0; i < bands.length; i++) {

            bands[i] = near(bands[i], w.bands[i], share);
            off = Math.max(off, Math.abs(bands[i] - w.bands[i]));
        }

        double cutTo = w.cut > 0 ? w.cut : CUT_OFF_HZ;
        boolean guard = w.boosts();

        gain = near(gain, w.gain, share);
        cut = near(cut, cutTo, share);
        off = Math.max(off, Math.max(Math.abs(gain - w.gain), Math.abs(cut - cutTo)));

        double threshold = w.ratio > 1 ? w.threshold : 0;
        double ratio = Math.max(1, w.ratio);
        double knee = w.ratio > 1 ? w.knee : 0;

        comp.set(near(comp.threshold, threshold, share), near(comp.ratio, ratio, share), near(comp.knee, knee, share));
        off = Math.max(off, Math.abs(comp.threshold - threshold) + Math.abs(comp.ratio - ratio) + Math.abs(comp.knee - knee));
        limit.set(near(limit.threshold, guard ? LIMIT_DB : 0, share), near(limit.ratio, guard ? LIMIT_RATIO : 1, share), 0);
        off = Math.max(off, Math.abs(limit.threshold - (guard ? LIMIT_DB : 0)) + Math.abs(limit.ratio - (guard ? LIMIT_RATIO : 1)));

        // What the limiter's own turning up adds is taken back
        limit.back = Math.pow(10, 0.6 * (limit.threshold - limit.threshold / limit.ratio) / 20);
        settled = off == 0;
        filters[0].highPass(cut, CUT_Q_DB, rate);

        for (int i = 0; i < bands.length; i++) {

            if (i == 0 || i == bands.length - 1) {
                filters[i + 1].shelf(BANDS_HZ[i], bands[i], i > 0, rate);
            } else {
                filters[i + 1].peak(BANDS_HZ[i], PEAK_Q, bands[i], rate);
            }
        }
    }

    private static double near(double from, double to, double share) {

        double v = from + (to - from) * share;

        return share >= 1 || Math.abs(to - v) < 0.005 ? to : v;
    }

    // A filter of two poles for each side, with the sums the browser uses
    private static final class Filter {

        private double b0 = 1;
        private double b1;
        private double b2;
        private double a1;
        private double a2;
        private final double[] l = new double[4];
        private final double[] r = new double[4];

        double left(double x) {
            return run(l, x);
        }

        double right(double x) {
            return run(r, x);
        }

        private double run(double[] z, double x) {

            double y = b0 * x + b1 * z[0] + b2 * z[1] - a1 * z[2] - a2 * z[3];

            z[1] = z[0];
            z[0] = x;
            z[3] = z[2];

            // Next to nothing left of it is nothing, which is quick to sum
            z[2] = Math.abs(y) < 1e-20 ? 0 : y;
            return y;
        }

        void clear() {

            Arrays.fill(l, 0);
            Arrays.fill(r, 0);
        }

        private void set(double b0, double b1, double b2, double a0, double a1, double a2) {

            this.b0 = b0 / a0;
            this.b1 = b1 / a0;
            this.b2 = b2 / a0;
            this.a1 = a1 / a0;
            this.a2 = a2 / a0;
        }

        void highPass(double hz, double qDb, double rate) {

            double w = 2 * Math.PI * hz / rate;
            double c = Math.cos(w);
            double alpha = Math.sin(w) / (2 * Math.pow(10, qDb / 20));

            set((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + alpha, -2 * c, 1 - alpha);
        }

        void peak(double hz, double q, double db, double rate) {

            double a = Math.pow(10, db / 40);
            double w = 2 * Math.PI * hz / rate;
            double c = Math.cos(w);
            double alpha = Math.sin(w) / (2 * q);

            set(1 + alpha * a, -2 * c, 1 - alpha * a, 1 + alpha / a, -2 * c, 1 - alpha / a);
        }

        void shelf(double hz, double db, boolean high, double rate) {

            double a = Math.pow(10, db / 40);
            double w = 2 * Math.PI * hz / rate;
            double c = high ? -Math.cos(w) : Math.cos(w);
            double alpha = Math.sin(w) / 2 * Math.sqrt(2);
            double k = 2 * Math.sqrt(a) * alpha;
            double turn = high ? -1 : 1;

            set(a * (a + 1 - (a - 1) * c + k), turn * 2 * a * (a - 1 - (a + 1) * c), a * (a + 1 - (a - 1) * c - k),
                a + 1 + (a - 1) * c + k, turn * -2 * (a - 1 + (a + 1) * c), a + 1 + (a - 1) * c - k);
        }
    }

    // The browser's compressor: it looks 6 ms ahead, lets go slower the
    // longer it has held on, and turns the whole up by 0.6 of what it takes
    // from full scale
    private static final class Squeeze {

        private static final int PART = 32;
        private static final double AHEAD_SEC = 0.006;
        private static final double SPACING_DB = 5;
        private static final double LET_GO_SEC = 0.0025;

        double threshold;
        double ratio = 1;
        double knee;

        // Put on all that comes out
        double back = 1;
        double left;
        double right;

        private final double[] waitL;
        private final double[] waitR;
        private final double attack;
        private final double letGo;
        private final double k0;
        private final double k1;
        private final double k2;
        private final double k3;
        private final double k4;
        private int at;
        private int part;
        private double seen;
        private double held;
        private double most;
        private double pace;
        private double goal;

        // The curve worked out from the three above
        private boolean plain = true;
        private double bendK = 1;
        private double low = 1;
        private double kneeDb;
        private double kneeOutDb;
        private double kneeEnd = 1;
        private double up = 1;

        Squeeze(double rate, double attackSec, double releaseSec) {

            int n = (int) (AHEAD_SEC * rate);
            double y = releaseSec * rate;
            double y1 = y * 0.09;
            double y2 = y * 0.16;
            double y3 = y * 0.42;
            double y4 = y * 0.98;

            waitL = new double[n];
            waitR = new double[n];
            attack = Math.max(0.001, attackSec) * rate;
            letGo = LET_GO_SEC * rate;

            // A curve of the fourth degree through those four
            k0 = 0.9999999999999998 * y1 + 1.8432219684323923e-16 * y2 - 1.9373394351676423e-16 * y3 + 8.824516011816245e-18 * y4;
            k1 = -1.5788320352845888 * y1 + 2.3305837032074286 * y2 - 0.9141194204840429 * y3 + 0.1623677525612032 * y4;
            k2 = 0.5334142869106424 * y1 - 1.272736789213631 * y2 + 0.9258856042207512 * y3 - 0.18656310191776226 * y4;
            k3 = 0.08783463138207234 * y1 - 0.1694162967925622 * y2 + 0.08588057951595272 * y3 - 0.00429891410546283 * y4;
            k4 = -0.042416883008123074 * y1 + 0.1115693827987602 * y2 - 0.09764676325265872 * y3 + 0.028494263462021576 * y4;
            clear();
        }

        void clear() {

            Arrays.fill(waitL, 0);
            Arrays.fill(waitR, 0);
            at = 0;
            part = 0;
            seen = 0;
            held = 1;
            most = -1;
        }

        void set(double threshold, double ratio, double knee) {

            if (this.threshold == threshold && this.ratio == ratio && this.knee == knee) {
                return;
            }

            this.threshold = threshold;
            this.ratio = ratio;
            this.knee = knee;
            plain = threshold >= 0 && ratio <= 1;
            low = lin(threshold);
            kneeDb = threshold + knee;
            kneeEnd = lin(kneeDb);

            // The bend whose slope at the knee's end is the ratio's
            double least = 0.1;
            double top = 10000;
            double k = 5;

            for (int i = 0; i < 15; i++) {

                if (slope(kneeEnd, k) < 1 / ratio) {
                    top = k;
                } else {
                    least = k;
                }

                k = Math.sqrt(least * top);
            }

            bendK = k;
            kneeOutDb = db(curve(kneeEnd, k));
            up = Math.pow(1 / shaped(1), 0.6);
        }

        private double curve(double x, double k) {
            return x < low ? x : low + (1 - Math.exp(-k * (x - low))) / k;
        }

        private double slope(double x, double k) {

            if (x < low) {
                return 1;
            }

            double x2 = x * 1.001;

            return (db(curve(x2, k)) - db(curve(x, k))) / (db(x2) - db(x));
        }

        private double shaped(double x) {
            return x < kneeEnd ? curve(x, bendK) : lin(kneeOutDb + (db(x) - kneeDb) / ratio);
        }

        void put(double l, double r) {

            if (part == 0) {
                next();
            }

            part = part + 1 == PART ? 0 : part + 1;

            double x = Math.max(Math.abs(l), Math.abs(r));
            double now = plain || x <= 0.0001 || x < low ? 1 : shaped(x) / x;

            if (now > seen) {

                double go = Math.max(2, -db(now)) / letGo;

                seen += (now - seen) * (lin(go) - 1);
            } else {
                seen = now;
            }

            seen = Math.min(1, seen);

            if (pace < 1) {
                held += (goal - held) * pace;
            } else {
                held = Math.min(1, held * pace);
            }

            double g = back * up * Math.sin(Math.PI / 2 * held);

            left = waitL[at] * g;
            right = waitR[at] * g;
            waitL[at] = l;
            waitR[at] = r;
            at = at + 1 == waitL.length ? 0 : at + 1;
        }

        // How fast to go, and where, for the next few samples
        private void next() {

            goal = Math.asin(Math.max(0, Math.min(1, seen))) / (Math.PI / 2);

            boolean letting = goal > held;
            double apart = goal <= 0 ? (letting ? -1 : 1) : db(held / goal);

            if (letting) {

                most = -1;

                double x = 0.25 * (Math.max(-12, Math.min(0, apart)) + 12);
                double frames = k0 + k1 * x + k2 * x * x + k3 * x * x * x + k4 * x * x * x * x;

                pace = lin(SPACING_DB / frames);
            } else {

                if (most == -1 || most < apart) {
                    most = apart;
                }

                pace = 1 - Math.pow(0.25 / Math.max(0.5, most), 1 / attack);
            }
        }

        private static double db(double v) {
            return v > 0 ? 20 * Math.log10(v) : -1000;
        }

        private static double lin(double db) {
            return Math.pow(10, db / 20);
        }
    }
}
