    // The trimmer's working parts: decoding, peaks, edges, fades and gain.
    // Shared by the player and the web view's page, src/shared/trim.js,
    // inlined into both by embed-webview.sh

    function trimAnimate() {

        const step = function () {

            if (!tr || !tr.src) {
                return;
            }

            trimPaint();
            requestAnimationFrame(step);
        };

        requestAnimationFrame(step);
    }

    // Decode with the callback form as well, older Safari has no promise
    function trimDecode(ctx, bytes) {

        return new Promise(function (resolve, reject) {

            const p = ctx.decodeAudioData(bytes, resolve, reject);

            if (p && typeof p.then === "function") {
                p.then(resolve, reject);
            }
        });
    }

    // The end repeating is heard again soon after it moved
    function trimEndMoved(which) {

        if (!tr || !tr.loop || which !== "end") {
            return;
        }

        clearTimeout(tr.loopTimer);
        tr.loopTimer = setTimeout(function () {

            if (tr && tr.loop) {
                trimPlayEnd();
            }
        }, 350);
    }

    // The last two seconds with the fade worked into the samples, as a short
    // buffer of its own. Played right after the rest, it fades whatever
    // the browser does with volume changes over time. Kept while the end
    // stays put, so repeating the end does not work it out again
    function trimFadeTail(from, to) {

        const key = from.toFixed(4) + ":" + to.toFixed(4);

        if (tr.tail && tr.tail.key === key) {
            return tr.tail.buffer;
        }

        const rate = tr.buffer.sampleRate;
        const a = Math.max(0, Math.round(from * rate));
        const b = Math.min(tr.buffer.length, Math.round(to * rate));
        const n = Math.max(1, b - a);
        const tail = trimCtx.createBuffer(tr.buffer.numberOfChannels, n, rate);

        for (let c = 0; c < tr.buffer.numberOfChannels; c++) {

            const src = tr.buffer.getChannelData(c);
            const dst = tail.getChannelData(c);

            for (let i = 0; i < n; i++) {

                const t = (a + i) / rate;

                dst[i] = src[a + i] * Math.max(0, Math.min(1, (tr.end - t) / TRIM_FADE));
            }
        }

        tr.tail = { key: key, buffer: tail };

        return tail;
    }

    // Size a canvas to its box, returns the drawing context and the size in
    // canvas pixels
    function trimFit(canvas) {

        const dpr = window.devicePixelRatio || 1;
        const w = Math.max(1, Math.round(canvas.clientWidth * dpr));
        const h = Math.max(1, Math.round(canvas.clientHeight * dpr));

        if (canvas.width !== w || canvas.height !== h) {
            canvas.width = w;
            canvas.height = h;
        }

        return { g: canvas.getContext("2d"), w: w, h: h, dpr: dpr };
    }

    function trimGainText() {

        const g = tr ? tr.waveGain : 1;

        return "Gain " + (g < 10 ? g.toFixed(1) : String(Math.round(g))) + "\u00d7";
    }

    function trimLine(g, x, h, color, width) {

        g.fillStyle = color;
        g.fillRect(Math.round(x - width / 2), 0, width, h);
    }

    // The ring and its text in place of the waveforms, or the waveforms
    // back when the text is empty
    function trimLoading(text) {

        if (!trimUi) {
            return;
        }

        trimUi.loadingText.textContent = text;
        trimUi.loading.style.display = text ? "flex" : "none";
        trimUi.overview.style.display = text ? "none" : "block";
        trimUi.detail.style.display = text ? "none" : "block";

        if (!text) {
            trimPaint();
        }
    }

    // A new sound engine in place of one that does not move. The song read
    // into the old one plays on the new one as well
    function trimNewCtx() {

        const Ctx = window.AudioContext || window.webkitAudioContext;
        const old = trimCtx;

        trimCtx = Ctx ? new Ctx() : null;
        trimCtxStuck = false;

        if (tr) {
            tr.tail = null;
        }

        if (old) {

            try {
                old.close();
            } catch (e) {
                // Gone already
            }
        }

        trimWake();
    }

    function trimNudge(step) {

        if (!tr || !tr.buffer) {
            return;
        }

        trimSetEdge(tr.edge, tr[tr.edge] + step);
        tr.viewC = tr[tr.edge];
        trimPaint();
    }

    // The chosen end moved to the quiet spot on one side, dir -1 left or 1
    // right: the quietest place before the sound rises again, within what
    // the close up shows, and there the sample nearest zero where the wave
    // crosses it. With nothing clearly quieter there, the nearest crossing
    // of zero. Looked for from a millisecond along, so a tap again goes on
    // to the next one
    function trimQuiet(dir) {

        if (!tr || !tr.mono || !tr.rate) {

            trimStatus("The sound is not loaded yet");
            return;
        }

        const from = tr[tr.edge];
        const limit = Math.min(10, Math.max(0.05, TRIM_ZOOMS[tr.zoom]));
        const begin = Math.max(0, Math.min(tr.duration, from + dir * 0.001));
        const spot = quietSpot(tr.mono, tr.rate, begin, dir, limit);
        const side = dir < 0 ? "left" : "right";

        if (!spot) {

            trimStatus("No quiet spot to the " + side);
            return;
        }

        // No place clearly quieter than where the end is: the nearest
        // crossing of zero that way instead, not a far one just as loud
        const here = trimLevelAt(begin, dir);
        const at = spot.level > here * 0.5 ? trimZeroNear(begin, dir) : spot.at;

        if (at === null) {

            trimStatus("No crossing of zero to the " + side);
            return;
        }

        trimSetEdge(tr.edge, at);

        const moved = tr[tr.edge] - from;

        tr.viewC = tr[tr.edge];
        trimPaint();
        trimStatus(Math.abs(moved) < 0.0005 ? "No quiet spot further to the " + side
            : "At a crossing of zero, " + Math.round(Math.abs(moved) * 1000) + " ms to the " + side);
    }

    // The loudest sample in the 2 ms from a time toward one side
    function trimLevelAt(t, dir) {

        const n = Math.max(8, Math.round(tr.rate * 0.002));
        const at = Math.round(t * tr.rate);
        const a = Math.max(0, dir > 0 ? at : at - n);
        const b = Math.min(tr.mono.length, dir > 0 ? at + n : at);
        let top = 0;

        for (let i = a; i < b; i++) {
            top = Math.max(top, Math.abs(tr.mono[i]));
        }

        return top;
    }

    // From a time toward one side, the first place the wave crosses zero,
    // the one of the two samples there nearest it. Null with none in a
    // second
    function trimZeroNear(t, dir) {

        const mono = tr.mono;
        const at = Math.round(t * tr.rate);
        const most = Math.round(tr.rate);

        for (let k = 0; k < most; k++) {

            const i = dir > 0 ? at + k : at - k - 1;

            if (i < 0 || i + 1 >= mono.length) {
                return null;
            }

            if ((mono[i] <= 0 && mono[i + 1] >= 0) || (mono[i] >= 0 && mono[i + 1] <= 0)) {
                return (Math.abs(mono[i]) <= Math.abs(mono[i + 1]) ? i : i + 1) / tr.rate;
            }
        }

        return null;
    }

    // Read a typed time: 1:05.25, 65.25 or 65. Null when it is not a time
    function trimParseTime(text) {

        const t = String(text || "").trim();

        // Minutes, seconds and parts typed with dots or commas only, as the
        // number pad on a phone has no colon: 1.23.456 is 1:23.456
        const dots = t.match(/^(\d+)[.,](\d{1,2})[.,](\d+)$/);

        if (dots) {
            return Number(dots[1]) * 60 + Number(dots[2] + "." + dots[3]);
        }

        const m = t.match(/^(?:(\d+):)?(\d+(?:[.,]\d+)?)$/);

        if (!m) {
            return null;
        }

        return (m[1] ? Number(m[1]) * 60 : 0) + Number(m[2].replace(",", "."));
    }

    // The lowest and highest sample in each column across a stretch of time
    function trimPeaks(from, to, cols) {

        const mono = tr.mono;
        const rate = tr.rate;
        const lo = new Float32Array(cols);
        const hi = new Float32Array(cols);
        const per = (to - from) * rate / cols;

        for (let c = 0; c < cols; c++) {

            let a = Math.floor((from * rate) + c * per);
            let b = Math.floor((from * rate) + (c + 1) * per);

            if (b <= a) {
                b = a + 1;
            }

            let mn = 0;
            let mx = 0;

            a = Math.max(0, a);
            b = Math.min(mono.length, b);

            for (let i = a; i < b; i++) {

                const v = mono[i];

                if (v < mn) {
                    mn = v;
                }

                if (v > mx) {
                    mx = v;
                }
            }

            lo[c] = mn;
            hi[c] = mx;
        }

        return { lo: lo, hi: hi };
    }

    function trimPlayEnd() {

        if (tr) {
            trimPlay(Math.max(tr.start, tr.end - trimPreviewLen()), tr.end, "end");
        }
    }

    // How much Play start, Play end and Repeat the end play: what the close
    // up shows on one side of the end, so zooming in plays a shorter piece
    function trimPreviewLen() {
        return Math.max(TRIM_PREVIEW_MIN, TRIM_ZOOMS[tr.zoom] / 2);
    }

    // Move one end, kept inside the song and at least a second apart
    function trimSetEdge(which, t) {

        if (!tr) {
            return;
        }

        // The reminder to move an end is answered
        if (trimUi && trimUi.status.textContent === "Move the start or the end first") {
            trimStatus("");
        }

        if (which === "start") {
            tr.start = Math.max(0, Math.min(t, tr.end - TRIM_MIN_LEN));
        } else {
            tr.end = Math.min(tr.duration, Math.max(t, tr.start + TRIM_MIN_LEN));
        }

        trimEndMoved(which);
    }

    // Magnify the close up's height, kept between none and the most
    function trimSetGain(g) {

        if (!tr) {
            return;
        }

        tr.waveGain = Math.max(1, Math.min(TRIM_GAIN_MAX, g));
        trimPaint();
    }

    function trimStatus(text) {

        if (trimUi) {
            trimUi.status.textContent = text;
            trimUi.status.style.display = text ? "block" : "none";
        }
    }

    // Minutes, seconds and milliseconds, 1:05.250
    function trimTimeText(t) {

        const ms = Math.max(0, Math.round(t * 1000));
        const m = Math.floor(ms / 60000);
        const s = Math.floor((ms % 60000) / 1000);
        const rest = ms % 1000;

        return m + ":" + (s < 10 ? "0" : "") + s + "." + String(rest).padStart(3, "0");
    }

    // The question before trimming, a line each: the song, the part kept,
    // the new length against the old and what goes from either end. The
    // new song keeps the title, unless it was changed in the Title field
    function trimAskPaint() {

        const el = trimUi.askText;
        const was = (tr.song.title || "").trim() || "Untitled";
        const typed = trimUi.titleInput ? String(trimUi.titleInput.value || "").trim() : "";
        const rows = [
            ["Keeps", trimTimeText(tr.start) + " to " + trimTimeText(tr.end)],
            ["New length", trimTimeText(tr.end - tr.start)],
            ["Was", trimTimeText(tr.duration)]
        ];
        const head = document.createElement("div");
        const grid = document.createElement("div");

        if (tr.start >= 0.001) {
            rows.push(["Cut at the start", trimTimeText(tr.start)]);
        }

        if (tr.end <= tr.duration - 0.001) {
            rows.push(["Cut at the end", trimTimeText(tr.duration - tr.end)]);
        }

        if (typed && typed !== was) {
            rows.push(["Renamed to", typed]);
        }

        el.textContent = "";
        head.textContent = "Trim \"" + was + "\"?";
        head.style.cssText = "font-weight:600;font-size:16px;margin-bottom:10px;overflow-wrap:anywhere";
        grid.style.cssText = "display:grid;grid-template-columns:auto 1fr;gap:5px 14px;align-items:baseline";

        for (const r of rows) {

            const label = document.createElement("span");
            const value = document.createElement("span");

            label.textContent = r[0];
            label.style.cssText = "opacity:0.65;white-space:nowrap";
            value.textContent = r[1];
            value.style.cssText = "font-variant-numeric:tabular-nums;overflow-wrap:anywhere"
                + (r[0] === "New length" ? ";font-weight:600" : "");
            grid.appendChild(label);
            grid.appendChild(value);
        }

        el.appendChild(head);
        el.appendChild(grid);
    }

    // Wake the sound engine. Safari also has an interrupted state, after
    // another sound took over the phone's audio, which a resume ends too
    function trimWake() {

        if (!trimCtx || trimCtx.state === "running" || trimCtx.state === "closed") {
            return;
        }

        try {

            const woke = trimCtx.resume();

            if (woke && woke.catch) {
                woke.catch(function () {
                    // Still asleep, the check after starting finds that
                });
            }
        } catch (e) {
            // Still asleep, the check after starting finds that
        }
    }

    // The color of the wave at a time: lit inside the kept part, darker in
    // the second that fades out, grey outside
    function trimWaveColor(t) {

        if (t < tr.start || t > tr.end) {
            return "#4a4a52";
        }

        if (trimFades() && t > tr.end - TRIM_FADE) {
            return "#2b8f96";
        }

        return ACCENT;
    }

    // The dimmed page with the turning ring, or away when the text is empty
    function trimWorking(text) {

        if (!trimUi) {
            return;
        }

        trimUi.workingText.textContent = text;
        trimUi.working.style.display = text ? "flex" : "none";
    }

    // Pause the preview where it is, or go on from there
    function trimPauseResume() {

        if (!tr) {
            return;
        }

        if (tr.src) {

            const at = trimPlayhead();
            const to = tr.playTo;
            const mode = tr.playMode;

            trimStop();
            tr.paused = { at: at, to: to, mode: mode };
            trimPaint();
            return;
        }

        if (tr.paused) {

            const p = tr.paused;

            // The end moved before the paused place, the end is played then
            if (p.at >= tr.end - 0.02) {
                trimPlayEnd();
            } else {
                trimPlay(p.at, Math.min(p.to, tr.end), p.mode);
            }
        }
    }

    // Draw columns of peaks, or a line through the samples once they are
    // further apart than a column
    function trimDrawWave(g, w, h, from, to, peaks, gain) {

        const mid = h / 2;
        const spanPerCol = (to - from) / w;
        const k = mid * 0.95 * (gain || 1);

        // A sample magnified past the edge is drawn at the edge
        const y = function (v) {
            return Math.max(0, Math.min(h, mid - v * k));
        };

        if (spanPerCol * tr.rate < 1) {

            // Few enough samples to show each one, joined by a line
            const a = Math.max(0, Math.floor(from * tr.rate));
            const b = Math.min(tr.mono.length - 1, Math.ceil(to * tr.rate));

            g.lineWidth = Math.max(1, Math.round(w / 400));

            for (let i = a; i < b; i++) {

                const t0 = i / tr.rate;
                const t1 = (i + 1) / tr.rate;

                g.strokeStyle = trimWaveColor(t0);
                g.beginPath();
                g.moveTo((t0 - from) / (to - from) * w, y(tr.mono[i]));
                g.lineTo((t1 - from) / (to - from) * w, y(tr.mono[i + 1]));
                g.stroke();
            }

            return;
        }

        for (let c = 0; c < w; c++) {

            const t = from + (c + 0.5) * spanPerCol;
            const top = y(peaks.hi[c]);
            const bottom = y(peaks.lo[c]);

            g.fillStyle = trimWaveColor(t);
            g.fillRect(c, top, 1, Math.max(1, bottom - top));
        }
    }

    // How far off an end a finger may land on the whole song and still
    // pick it up, and how far a drag in the close up goes before it is
    // known to be sideways or up or down
    const TRIM_TOUCH_REACH = 32;
    const TRIM_DECIDE_PX = 8;

    // Play a stretch of the song. Past the end of the kept part it never
    // goes, and with the fade on the last two seconds fade out as Mureka's
    // trimmed song will
    // What started it, for the button that is ringed while it plays: start,
    // end, all, or kept for Play and a tap on a waveform
    function trimPlay(from, to, mode, retried) {

        trimStop();

        if (tr) {
            tr.paused = null;
        }

        if (!tr || !tr.buffer || !trimCtx || to - from < 0.02) {
            return;
        }

        // Heard somewhere else, the web view's preview on the phone say
        if (trimPlayElsewhere(from, to, mode)) {
            return;
        }

        // The engine stopped moving last time, or Safari interrupted it for
        // other sound, a new one is made while the tap still allows sound
        if (trimCtxStuck || trimCtx.state === "interrupted") {

            trimNewCtx();

            if (!trimCtx) {
                return;
            }
        }

        trimWake();

        if (trimStuckShown) {

            trimStuckShown = false;
            trimStatus("");
        }

        const at = trimCtx.currentTime + 0.05;
        const fade = trimFades() && to >= tr.end - 0.0005;
        const fadeFrom = fade ? Math.max(from, tr.end - TRIM_FADE) : to;
        const pieces = [];

        // The part before the fade, straight from the song
        if (fadeFrom - from > 0.001) {

            const main = trimCtx.createBufferSource();

            main.buffer = tr.buffer;
            main.connect(trimCtx.destination);
            main.start(at, from, fadeFrom - from);
            main.stop(at + (fadeFrom - from));
            pieces.push(main);
        }

        // The fading second, starting on the sample where the rest ends
        if (fade) {

            const tail = trimCtx.createBufferSource();

            tail.buffer = trimFadeTail(fadeFrom, tr.end);
            tail.connect(trimCtx.destination);
            tail.start(at + (fadeFrom - from));
            tail.stop(at + (tr.end - from));
            pieces.push(tail);
        }

        const last = pieces[pieces.length - 1];

        last.onended = function () {

            if (!tr || tr.src !== last) {
                return;
            }

            tr.src = null;
            tr.pieces = [];

            if (tr.loop) {
                trimPlayEnd();
            } else {
                trimPaint();
            }
        };

        tr.src = last;
        tr.pieces = pieces;
        tr.playFrom = from;
        tr.playTo = to;
        tr.playAt = at;
        tr.playMode = mode || "kept";
        trimAnimate();
        trimPaint();

        // Safari can leave the engine standing still, the button lit and
        // nothing heard, until the page is left and opened again. Its clock
        // not moving gives that away: it is made again and the piece played
        // once more, and should that not help either, the next tap makes it
        const ctx = trimCtx;
        const clock = ctx.currentTime;

        setTimeout(function () {

            if (!tr || tr.src !== last || trimCtx !== ctx || ctx.currentTime - clock > 0.1) {
                return;
            }

            dbgLog("Trim", "the sound did not start, the engine was " + ctx.state + ", made again");
            trimStop();
            trimCtxStuck = true;

            if (!retried) {

                trimPlay(from, to, mode, true);
                return;
            }

            trimStuckShown = true;
            trimStatus("The sound did not start, tap play again");
        }, 700);
    }

    // Dragging and tapping on the two waveforms
    function installTrimPointers() {

        const overview = trimUi.overview;
        const detail = trimUi.detail;

        // The time under a pointer on the whole song
        const overviewTime = function (ev) {

            const r = overview.getBoundingClientRect();

            return Math.max(0, Math.min(1, (ev.clientX - r.left) / r.width)) * tr.duration;
        };

        overview.addEventListener("pointerdown", function (ev) {

            if (!tr || !tr.mono) {
                return;
            }

            const r = overview.getBoundingClientRect();
            const px = function (t) {
                return r.left + t / tr.duration * r.width;
            };
            const nearStart = Math.abs(ev.clientX - px(tr.start));
            const nearEnd = Math.abs(ev.clientX - px(tr.end));

            // A finger is wider than a mouse, so it may land further off
            const reach = ev.pointerType === "mouse" ? 18 : TRIM_TOUCH_REACH;
            const grab = Math.min(nearStart, nearEnd) <= reach ? (nearStart < nearEnd ? "start" : "end") : null;

            dbgLog("Trim", "press on the whole song, " + (grab ? "the " + grab + " picked up" : "away from the ends, "
                + Math.round(Math.min(nearStart, nearEnd)) + " px off"));

            tr.drag = { where: "overview", edge: grab, x: ev.clientX, moved: false };

            if (grab) {

                tr.edge = grab;
                trimUi.edgeRow.paint();
            }

            overview.setPointerCapture(ev.pointerId);
            ev.preventDefault();
        });

        overview.addEventListener("pointermove", function (ev) {

            if (!tr || !tr.drag || tr.drag.where !== "overview") {
                return;
            }

            if (Math.abs(ev.clientX - tr.drag.x) > 4) {
                tr.drag.moved = true;
            }

            if (tr.drag.edge && tr.drag.moved) {

                trimSetEdge(tr.drag.edge, overviewTime(ev));
                tr.viewC = tr[tr.drag.edge];
                trimPaint();
            }
        });

        const overviewUp = function (ev) {

            if (!tr || !tr.drag || tr.drag.where !== "overview") {
                return;
            }

            const drag = tr.drag;

            tr.drag = null;

            // A tap away from the ends plays from there to the end
            if (!drag.moved) {

                const t = overviewTime(ev);

                if (t < tr.end - 0.05) {
                    trimPlay(Math.max(t, 0), tr.end, "kept");
                }
            }
        };

        overview.addEventListener("pointerup", overviewUp);
        overview.addEventListener("pointercancel", function () {

            if (tr) {
                tr.drag = null;
            }
        });

        // In the close up the chosen end follows the finger, as finely as
        // the zoom allows, and the view centres on it again when let go
        detail.addEventListener("pointerdown", function (ev) {

            if (!tr || !tr.mono) {
                return;
            }

            tr.drag = { where: "detail", x: ev.clientX, y: ev.clientY, from: tr[tr.edge], gain: tr.waveGain, moved: false, mode: "" };
            detail.setPointerCapture(ev.pointerId);
            ev.preventDefault();
        });

        detail.addEventListener("pointermove", function (ev) {

            if (!tr || !tr.drag || tr.drag.where !== "detail") {
                return;
            }

            const r = detail.getBoundingClientRect();
            const perPx = TRIM_ZOOMS[tr.zoom] / r.width;
            const moveX = ev.clientX - tr.drag.x;
            const moveY = ev.clientY - tr.drag.y;

            // The first clear move decides: sideways moves the end, clearly
            // up or down magnifies the height. A finger wobbles, so only a
            // move mostly up or down counts as one
            if (!tr.drag.moved && Math.max(Math.abs(moveX), Math.abs(moveY)) > TRIM_DECIDE_PX) {

                tr.drag.moved = true;
                tr.drag.mode = Math.abs(moveY) > 2 * Math.abs(moveX) ? "gain" : "edge";
                dbgLog("Trim", tr.drag.mode === "gain" ? "dragged up or down in the close up, the height" : "dragged sideways in the close up, the " + tr.edge);
            }

            if (tr.drag.mode === "gain") {
                trimSetGain(tr.drag.gain * Math.pow(2, -moveY / TRIM_GAIN_PX));
            } else if (tr.drag.mode === "edge") {

                trimSetEdge(tr.edge, tr.drag.from + moveX * perPx);
                trimPaint();
            }
        });

        detail.addEventListener("pointerup", function (ev) {

            if (!tr || !tr.drag || tr.drag.where !== "detail") {
                return;
            }

            const drag = tr.drag;

            tr.drag = null;

            if (drag.moved) {

                if (drag.mode === "edge") {

                    tr.viewC = tr[tr.edge];
                    trimPaint();
                }

                return;
            }

            // A tap plays from the time tapped to the end
            const r = detail.getBoundingClientRect();
            const t = tr.viewC - TRIM_ZOOMS[tr.zoom] / 2 + (ev.clientX - r.left) / r.width * TRIM_ZOOMS[tr.zoom];

            if (t < tr.end - 0.02) {
                trimPlay(Math.max(tr.start, Math.max(0, t)), tr.end, "kept");
            }
        });

        detail.addEventListener("pointercancel", function () {

            if (tr) {
                tr.drag = null;
            }
        });

        // A wheel or a touch pad zooms the close up
        detail.addEventListener("wheel", function (ev) {

            if (!tr) {
                return;
            }

            ev.preventDefault();

            // With Shift held the wheel magnifies the height, some browsers
            // then turn the wheel sideways
            if (ev.shiftKey) {

                const d = ev.deltaY || ev.deltaX;

                if (d) {
                    trimSetGain(tr.waveGain * (d < 0 ? 2 : 0.5));
                }

                return;
            }

            trimUi.zoomBy(ev.deltaY < 0 ? 1 : -1);
        }, { passive: false });

        // Two fingers on the close up pinch it: apart zooms in, together
        // zooms out, a step each time their distance grows or shrinks by a
        // third. An end the first finger was already dragging goes back to
        // where it was, since a pinch was meant
        const fingers = new Map();
        let pinchBase = 0;

        const fingerGap = function () {

            const pts = Array.from(fingers.values());

            return Math.hypot(pts[0].x - pts[1].x, pts[0].y - pts[1].y);
        };

        detail.addEventListener("pointerdown", function (ev) {

            if (!tr || ev.pointerType !== "touch") {
                return;
            }

            fingers.set(ev.pointerId, { x: ev.clientX, y: ev.clientY });

            if (fingers.size !== 2) {
                return;
            }

            if (tr.drag && tr.drag.where === "detail" && tr.drag.moved) {

                if (tr.drag.mode === "gain") {
                    trimSetGain(tr.drag.gain);
                } else {

                    trimSetEdge(tr.edge, tr.drag.from);
                    trimPaint();
                }
            }

            tr.drag = null;
            pinchBase = fingerGap();
        });

        detail.addEventListener("pointermove", function (ev) {

            if (!fingers.has(ev.pointerId)) {
                return;
            }

            fingers.set(ev.pointerId, { x: ev.clientX, y: ev.clientY });

            if (!tr || fingers.size !== 2 || pinchBase <= 0) {
                return;
            }

            const gap = fingerGap();

            if (gap > pinchBase * TRIM_PINCH_STEP) {

                trimUi.zoomBy(1);
                pinchBase = gap;
            } else if (gap < pinchBase / TRIM_PINCH_STEP) {

                trimUi.zoomBy(-1);
                pinchBase = gap;
            }
        });

        const fingerUp = function (ev) {

            fingers.delete(ev.pointerId);

            if (fingers.size < 2) {
                pinchBase = 0;
            }
        };

        detail.addEventListener("pointerup", fingerUp);
        detail.addEventListener("pointercancel", fingerUp);
    }
