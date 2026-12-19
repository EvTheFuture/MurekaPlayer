    // Small helpers: the debug log's values, a percent as shown, toast times, the cover editor, the kinds of notifications, the credits, a bar for a song heard before it is taken, a slot under a row eased open and shut, the trimmer's quiet spot, the Wi-Fi panel's words.
    // Shared by the player and the web view's page, src/shared/misc.js,
    // inlined into both by embed-webview.sh

    // What came with a media action, the seek step or the position
    function dbgDetails(d) {

        if (!d) {
            return "";
        }

        const parts = [];

        if (typeof d.seekOffset === "number") {
            parts.push("offset " + d.seekOffset);
        }

        if (typeof d.seekTime === "number") {
            parts.push("time " + dbgNum(d.seekTime));
        }

        if (d.fastSeek) {
            parts.push("fast");
        }

        return parts.length ? " (" + parts.join(", ") + ")" : "";
    }

    // Round to one decimal, and show a dash for a missing value
    function dbgNum(v) {

        if (typeof v !== "number" || !isFinite(v)) {
            return "-";
        }

        return String(Math.round(v * 10) / 10);
    }

    // A short description of an element, enough to tell what a tap hit.
    // A tap on an icon inside a button names the button
    function dbgTarget(el) {

        if (!el || !el.tagName) {
            return "-";
        }

        if (el.closest) {
            el = el.closest("button, a, input, select, textarea, label, [role=button], [title], [aria-label], [id]") || el;
        }

        let text = el.tagName.toLowerCase();

        if (el.id) {
            text += "#" + el.id;
        }

        const label = el.getAttribute("aria-label") || el.getAttribute("title");

        if (label) {
            text += " \"" + label.slice(0, 30) + "\"";
        } else if (el.textContent && el.textContent.trim()) {
            text += " \"" + el.textContent.trim().replace(/\s+/g, " ").slice(0, 30) + "\"";
        }

        return text;
    }

    // A level in percent as it is shown: whole, or with one decimal under
    // the first step where the levels lie closer
    function pctText(p) {

        const v = Math.round((Number(p) || 0) * 10) / 10;

        return Number.isInteger(v) ? String(v) : v.toFixed(1);
    }

    // How long a note stays up: long enough to read its words, a little
    // longer for what did not work
    function toastShowMs(text, kind) {

        const ms = Math.max(2800, Math.min(8000, 2200 + String(text).length * 45));

        return kind === "bad" ? ms + 1500 : ms;
    }

    // The cover editor: the picture in a square, moved by dragging and
    // zoomed with two fingers, the mouse wheel or the slider. Nothing is
    // drawn on a canvas, which a browser guarding against fingerprinting
    // hands back scrambled. The picture itself is shown moved and scaled,
    // and the square is answered in the picture's own pixels, x, y and
    // size, for Mureka's storage to cut out. done hears the square, or null
    // when it was cancelled, and a reason when the picture could not be read
    function openCoverEditor(file, title, host, big, done) {

        const url = URL.createObjectURL(file);
        const img = new Image();

        img.onload = function () {
            buildCoverEditor(img, url, title, host, big, done);
        };

        img.onerror = function () {

            URL.revokeObjectURL(url);
            done(null, "this browser cannot read the picture");
        };

        img.src = url;
    }

    function dbgFlag(v) {

        return v ? "y" : "n";
    }

    // The kinds of Mureka's notifications, by biz_code: a name, the colour
    // of the disc in the list and its glyph, 24 units square with round
    // strokes as the other icons. A like, a comment, a playlist add, a
    // shared song looked at and a follow; anything else gets the bell
    const MSG_KINDS = {
        "1001": {
            name: "Like",
            color: "#ff6b9a",
            shapes: [
                ["path", { d: "M20.84 4.61a5.5 5.5 0 0 0-7.78 0L12 5.67l-1.06-1.06a5.5 5.5 0 0 0-7.78 7.78l1.06 1.06L12 21.23l7.78-7.78 1.06-1.06a5.5 5.5 0 0 0 0-7.78z" }]
            ]
        },
        "1002": {
            name: "Comment",
            color: "#ffb454",
            shapes: [
                ["path", { d: "M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z" }]
            ]
        },
        "1003": {
            name: "Playlist",
            color: "#b388ff",
            shapes: [
                ["line", { x1: "8", y1: "6", x2: "21", y2: "6" }],
                ["line", { x1: "8", y1: "12", x2: "21", y2: "12" }],
                ["line", { x1: "8", y1: "18", x2: "14", y2: "18" }],
                ["line", { x1: "3", y1: "6", x2: "3.01", y2: "6" }],
                ["line", { x1: "3", y1: "12", x2: "3.01", y2: "12" }],
                ["line", { x1: "3", y1: "18", x2: "3.01", y2: "18" }],
                ["line", { x1: "19", y1: "15", x2: "19", y2: "21" }],
                ["line", { x1: "16", y1: "18", x2: "22", y2: "18" }]
            ]
        },
        "1004": {
            name: "Shared song",
            color: "#64b5f6",
            shapes: [
                ["path", { d: "M1 12s4-8 11-8 11 8 11 8-4 8-11 8-11-8-11-8z" }],
                ["circle", { cx: "12", cy: "12", r: "3" }]
            ]
        },
        "2004": {
            name: "Mention",
            color: "#4dd0e1",
            shapes: [
                ["circle", { cx: "12", cy: "12", r: "4" }],
                ["path", { d: "M16 8v5a3 3 0 0 0 6 0v-1a10 10 0 1 0-3.92 7.94" }]
            ]
        },
        "2001": {
            name: "Follow",
            color: "#5fd38d",
            shapes: [
                ["path", { d: "M16 21v-2a4 4 0 0 0-4-4H5a4 4 0 0 0-4 4v2" }],
                ["circle", { cx: "8.5", cy: "7", r: "4" }],
                ["line", { x1: "20", y1: "8", x2: "20", y2: "14" }],
                ["line", { x1: "23", y1: "11", x2: "17", y2: "11" }]
            ]
        }
    };

    function msgKind(code) {

        // A mention comes as 2003 as well as 2004, the same to show
        return MSG_KINDS[String(code) === "2003" ? "2004" : String(code)] || {
            name: "Notification",
            color: "#9aa0a6",
            shapes: [
                ["path", { d: "M18 8a6 6 0 0 0-12 0c0 7-3 9-3 9h18s-3-2-3-9" }],
                ["path", { d: "M13.73 21a2 2 0 0 1-3.46 0" }]
            ]
        };
    }

    // ---- Credits ----

    // A count of credits as shown, with the digits grouped
    function creditsNum(n) {
        return typeof n === "number" && isFinite(n) ? n.toLocaleString() : "-";
    }

    // A day, 11 Dec
    function creditsDay(ms) {
        return new Date(ms).toLocaleDateString([], { day: "numeric", month: "short" });
    }

    // A clock, 01:10
    function creditsClock(ms) {
        return new Date(ms).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", hourCycle: "h23" });
    }

    // How long until a time, in minutes, hours or days
    function creditsUntil(ms, now) {

        const left = ms - now;

        if (left <= 0) {
            return "now";
        }

        if (left < 3600000) {
            return "in " + Math.max(1, Math.round(left / 60000)) + " min";
        }

        if (left < 48 * 3600000) {
            return "in " + Math.round(left / 3600000) + " h";
        }

        return "in " + Math.round(left / 86400000) + " days";
    }

    // The packs still in use, the one that ends first first
    function creditsLivePacks(c, now) {

        return (c && Array.isArray(c.packs) ? c.packs : []).filter(function (p) {
            return !p.until || p.until > now;
        }).sort(function (a, b) {
            return (a.until || Infinity) - (b.until || Infinity);
        });
    }

    // One line about the credits, for the top of the form
    function creditsLine(c, now) {

        if (!c) {
            return "Credits: looking them up";
        }

        if (typeof c.gold !== "number") {
            return "Credits: " + (c.why || "not known");
        }

        const parts = [creditsNum(c.gold) + " credits left"];
        const packs = creditsLivePacks(c, now);

        if (c.day && c.day.total) {
            parts.push(creditsNum(c.day.left) + "/" + creditsNum(c.day.total) + " free today");
        }

        // Two packs at once: the new one came before the old one ends
        if (packs.length > 1 && packs[0].until) {
            parts.push("the old pack ends " + creditsUntil(packs[0].until, now) + " with " + creditsNum(packs[0].left) + " unused");
        } else if (packs.length && packs[0].until) {
            parts.push("the pack ends " + creditsUntil(packs[0].until, now));
        }

        return parts.join(", ");
    }

    // The details, as label and value rows. sub: a row that belongs to the
    // one above it
    function creditsRows(c, now) {

        const rows = [];

        if (!c) {
            return rows;
        }

        if (typeof c.gold === "number") {
            rows.push({ label: "Credits left", value: creditsNum(c.gold) });
        }

        if (c.month && c.month.total) {
            rows.push({ label: "Monthly", value: creditsNum(c.month.left) + " / " + creditsNum(c.month.total) });
        }

        if (c.day && c.day.total) {
            rows.push({ label: "Free, daily", value: creditsNum(c.day.left) + " / " + creditsNum(c.day.total) });
        }

        for (const p of creditsLivePacks(c, now)) {

            rows.push({
                label: "Pack" + (p.from ? " from " + creditsDay(p.from) : ""),
                value: creditsNum(p.left) + " of " + creditsNum(p.size) + " left"
            });

            if (p.until) {
                rows.push({ label: "Ends", value: creditsDay(p.until) + " " + creditsClock(p.until) + ", " + creditsUntil(p.until, now), sub: true });
            }
        }

        if (c.can === false) {
            rows.push({ label: "Making songs", value: "Mureka says not now" });
        }

        if (c.why) {
            rows.push({ label: "Last look", value: "Did not work, " + c.why });
        } else if (c.at) {
            rows.push({ label: "Looked up", value: creditsClock(c.at) });
        }

        return rows;
    }

    // A bar for a song heard before it is taken, a template's: how far it has
    // played and how long it is, and a tap or a drag on it moves there. The
    // row it sits in never hears the tap
    function hearBar(el, color) {

        const bar = document.createElement("div");
        const hit = document.createElement("div");
        const track = document.createElement("div");
        const fill = document.createElement("div");
        const time = document.createElement("div");
        let dragging = false;

        bar.style.cssText = "display:flex;align-items:center;gap:8px;padding:2px 4px 0;flex-shrink:0";
        hit.style.cssText = "position:relative;flex:1 1 auto;height:24px;cursor:pointer;touch-action:none";
        track.style.cssText = "position:absolute;left:0;right:0;top:10px;height:4px;border-radius:2px;overflow:hidden;"
            + "background:rgba(128,128,128,0.35);pointer-events:none";
        fill.style.cssText = "height:100%;width:0;background:" + color;
        time.style.cssText = "flex:0 0 auto;font-size:11px;color:#999;font-variant-numeric:tabular-nums";
        track.appendChild(fill);
        hit.appendChild(track);
        bar.appendChild(hit);
        bar.appendChild(time);

        const clock = function (s) {

            const n = Math.max(0, Math.floor(Number(s) || 0));

            return Math.floor(n / 60) + ":" + String(n % 60).padStart(2, "0");
        };

        const paint = function () {

            const d = el.duration;
            const known = isFinite(d) && d > 0;

            fill.style.width = (known ? Math.min(100, el.currentTime / d * 100) : 0) + "%";
            time.textContent = clock(el.currentTime) + (known ? " / " + clock(d) : "");
        };

        const moveTo = function (ev) {

            const r = hit.getBoundingClientRect();
            const d = el.duration;

            if (!(isFinite(d) && d > 0) || r.width <= 0) {
                return;
            }

            try {
                el.currentTime = Math.max(0, Math.min(1, (ev.clientX - r.left) / r.width)) * d;
            } catch (e) {
                // Not seekable yet
            }

            paint();
        };

        hit.addEventListener("pointerdown", function (ev) {

            ev.preventDefault();
            ev.stopPropagation();
            dragging = true;

            try {
                hit.setPointerCapture(ev.pointerId);
            } catch (e) {
                // Followed without it
            }

            moveTo(ev);
        });
        hit.addEventListener("pointermove", function (ev) {

            if (dragging) {
                moveTo(ev);
            }
        });
        hit.addEventListener("pointerup", function () {
            dragging = false;
        });
        hit.addEventListener("pointercancel", function () {
            dragging = false;
        });
        bar.addEventListener("click", function (ev) {
            ev.stopPropagation();
        });
        el.addEventListener("timeupdate", paint);
        el.addEventListener("loadedmetadata", paint);
        el.addEventListener("durationchange", paint);
        paint();

        return bar;
    }

    // A slot under a row opened with what it shows, its height eased from
    // nothing and its content faded up, so the rows under it move smoothly
    function slotOpen(slot, child) {

        const seq = String((Number(slot.dataset.slotSeq) || 0) + 1);

        slot.dataset.slotSeq = seq;
        slot.dataset.slotOpen = "1";
        slot.textContent = "";
        slot.appendChild(child);
        slot.style.overflow = "hidden";
        slot.style.transition = "none";
        slot.style.display = "";
        slot.style.height = "0px";
        slot.style.opacity = "0";

        const h = slot.scrollHeight;

        // The start drawn before the move, else it jumps to its end
        void slot.offsetHeight;
        slot.style.transition = "height 0.22s ease-in-out, opacity 0.22s ease-in-out";
        slot.style.height = h + "px";
        slot.style.opacity = "1";

        // Its own height again once there, so it follows what it shows
        setTimeout(function () {

            if (slot.dataset.slotSeq === seq) {

                slot.style.transition = "none";
                slot.style.height = "";
                slot.style.overflow = "";
            }
        }, 260);
    }

    // The slot closed the same way, emptied once it is
    function slotClose(slot) {

        if (slot.style.display === "none" || slot.dataset.slotOpen !== "1") {

            slot.textContent = "";
            slot.style.display = "none";
            return;
        }

        const seq = String((Number(slot.dataset.slotSeq) || 0) + 1);

        slot.dataset.slotSeq = seq;
        slot.dataset.slotOpen = "";
        slot.style.overflow = "hidden";
        slot.style.transition = "none";
        slot.style.height = slot.offsetHeight + "px";
        void slot.offsetHeight;
        slot.style.transition = "height 0.2s ease-in-out, opacity 0.16s ease-in-out";
        slot.style.height = "0px";
        slot.style.opacity = "0";

        setTimeout(function () {

            if (slot.dataset.slotSeq === seq) {

                slot.textContent = "";
                slot.style.display = "none";
                slot.style.transition = "none";
                slot.style.height = "";
                slot.style.opacity = "";
            }
        }, 240);
    }

    // The trimmer's quiet spot: from a time, toward one side, the quietest
    // place before the sound rises again, as near that rise as it is quiet,
    // and there the nearest crossing of zero. A glitch at the end: the end
    // put a little before it, the search goes right and stops at the
    // glitch, never past it. mono: the samples, rate: per second, dir: 1
    // to the right, -1 to the left, limit: seconds looked through at most.
    // Answers { at, level, moved } or null with nothing to look through
    const QUIET_WIN_SEC = 0.002;
    const QUIET_RISE = 4;
    const QUIET_RISE_ABS = 0.02;
    const QUIET_NEAR = 1.3;

    function quietSpot(mono, rate, from, dir, limit) {

        if (!mono || !rate || !(mono.length > 0)) {
            return null;
        }

        const win = Math.max(8, Math.round(rate * QUIET_WIN_SEC));
        const start = Math.max(0, Math.min(mono.length - 1, Math.round(from * rate)));
        const count = Math.floor(Math.max(0, limit) * rate / win);

        // The loudest sample of the window k steps along
        const level = function (k) {

            const a = dir > 0 ? start + k * win : start - (k + 1) * win;
            const b = a + win;

            if (a < 0 || b > mono.length) {
                return -1;
            }

            let top = 0;

            for (let i = a; i < b; i++) {

                const v = Math.abs(mono[i]);

                if (v > top) {
                    top = v;
                }
            }

            return top;
        };

        let floor = Infinity;
        let best = -1;
        let bestLevel = 0;
        let risen = 0;

        for (let k = 0; k < count; k++) {

            const v = level(k);

            if (v < 0) {
                break;
            }

            if (v < floor) {
                floor = v;
            }

            // Two windows running well above the quietest so far: the
            // sound rises, a peak begins, and the search ends before it
            if (v > floor * QUIET_RISE && v > floor + QUIET_RISE_ABS) {

                risen += 1;

                if (risen >= 2) {
                    break;
                }

                continue;
            }

            risen = 0;

            // As quiet as the quietest, the one nearest the rise kept
            if (v <= floor * QUIET_NEAR + 0.0005) {

                best = k;
                bestLevel = v;
            }
        }

        if (best < 0) {
            return null;
        }

        // Within the window chosen, the crossing of zero nearest the side
        // looked toward, else the smallest sample
        const a = dir > 0 ? start + best * win : start - (best + 1) * win;
        const b = Math.min(mono.length - 1, a + win);
        let at = -1;

        if (dir > 0) {

            for (let i = b - 1; i >= a; i--) {

                if ((mono[i] <= 0 && mono[i + 1] >= 0) || (mono[i] >= 0 && mono[i + 1] <= 0)) {

                    at = Math.abs(mono[i]) <= Math.abs(mono[i + 1]) ? i : i + 1;
                    break;
                }
            }
        } else {

            for (let i = a; i < b; i++) {

                if ((mono[i] <= 0 && mono[i + 1] >= 0) || (mono[i] >= 0 && mono[i + 1] <= 0)) {

                    at = Math.abs(mono[i]) <= Math.abs(mono[i + 1]) ? i : i + 1;
                    break;
                }
            }
        }

        if (at < 0) {

            let small = Infinity;

            for (let i = a; i <= b; i++) {

                if (Math.abs(mono[i]) < small) {

                    small = Math.abs(mono[i]);
                    at = i;
                }
            }
        }

        return { at: at / rate, level: bestLevel, moved: at / rate - from };
    }

    // A count as it is shown in small places: as it is under a thousand, then
    // 1.0k, 1.3k, 12k, and 1.2M for millions
    function compactCount(n) {

        if (typeof n !== "number" || !isFinite(n)) {
            return "";
        }

        if (n < 1000) {
            return String(n);
        }

        if (n < 1000000) {
            return (n < 10000 ? (Math.floor(n / 100) / 10).toFixed(1) : String(Math.floor(n / 1000))) + "k";
        }

        return (Math.floor(n / 100000) / 10).toFixed(1) + "M";
    }

    // What a tap on a song the filters leave out asks about, the same words
    // in the player and the web view. more: how many left out songs follow
    // it in the list
    // The name of the choice that puts a left out song and the left out
    // songs after it next, with how many they are, so it is not taken for
    // Play after this song said twice
    function leftOutAllLabel(more) {
        return "Play all " + (more + 1) + " after this song";
    }

    function leftOutText(title, more) {

        const after = more === 1 ? "the song after it" : "the " + more + " songs after it";

        return "\"" + title + "\" is not one the filters let through. Play now plays only it,"
            + " then the queue goes on as it was. Play from here plays on down the list from it"
            + (more > 0 ? ", " + after + " the filters leave out too." : ".")
            + " Play after this song puts it right after the song playing"
            + (more > 0 ? ", " + leftOutAllLabel(more) + " it and " + after + "." : ".");
    }

    // The same for a song of the Sets view, where the set goes on from it
    function setLeftOutText(title) {

        return "\"" + title + "\" is not one the filters let through. Play now plays it at once,"
            + " then the queue goes on as it was. Play the set from here plays it and every other song of the set, then the"
            + " queue goes on. Play after this song puts it right after the song playing.";
    }

    // The Wi-Fi band from its frequency in MHz
    function wifiBand(freq) {

        const f = Number(freq) || 0;

        if (f >= 5925) {
            return "6 GHz";
        }

        if (f >= 4900) {
            return "5 GHz";
        }

        return f >= 2400 ? "2.4 GHz" : "";
    }

    // How strong a Wi-Fi is heard, in a word, from its dBm
    function wifiStrength(rssi) {

        const r = Number(rssi);

        if (!isFinite(r)) {
            return "";
        }

        if (r >= -55) {
            return "Excellent";
        }

        if (r >= -67) {
            return "Good";
        }

        return r >= -75 ? "Fair" : "Weak";
    }

    // Android's Wi-Fi standard by its number, as Wi-Fi itself names it
    function wifiStandardName(n) {

        const names = { 1: "Older Wi-Fi", 4: "Wi-Fi 4", 5: "Wi-Fi 5", 6: "Wi-Fi 6", 7: "Wi-Fi 802.11ad", 8: "Wi-Fi 7" };

        return names[Number(n)] || "";
    }

    // The arcs lit in the Wi-Fi icon, 0 to 3, from Android's level 0 to 4
    function wifiArcs(level) {

        const l = Math.max(0, Math.min(4, Number(level) || 0));

        return Math.round(l * 3 / 4);
    }

    // The Wi-Fi icon's shapes: the dot and three arcs, as many lit as given
    // and the others faint, struck through when Wi-Fi is off
    function wifiIconParts(lit, off) {

        const arcs = ["M8.53 16.11a6 6 0 0 1 6.95 0", "M5 12.55a11 11 0 0 1 14.08 0", "M1.42 9a16 16 0 0 1 21.16 0"];
        const parts = [["line", { x1: "12", y1: "20", x2: "12.01", y2: "20" }]];

        arcs.forEach(function (d, i) {
            parts.push(["path", i < lit ? { d: d } : { d: d, opacity: "0.3" }]);
        });

        if (off) {
            parts.push(["line", { x1: "3", y1: "3", x2: "21", y2: "21" }]);
        }

        return parts;
    }

    // The saved networks once each. Android hands a network saved for both
    // WPA2 and WPA3 over as one per kind of security, with the same id, so
    // those are made one again, their securities joined: WPA2/WPA3
    function wifiMerged(list) {

        const byId = {};
        const out = [];

        for (const n of Array.isArray(list) ? list : []) {

            const seen = byId[n.id];

            if (!seen) {

                byId[n.id] = Object.assign({}, n);
                out.push(byId[n.id]);
                continue;
            }

            if (n.sec && String(seen.sec || "").split("/").indexOf(n.sec) === -1) {
                seen.sec = seen.sec ? seen.sec + "/" + n.sec : n.sec;
            }

            if (typeof n.rssi === "number" && !(seen.rssi >= n.rssi)) {

                seen.rssi = n.rssi;
                seen.freq = n.freq;
            }
        }

        return out;
    }

    // The saved networks in the order shown, each once: the one joined,
    // those heard strongest first, then the others by name
    function wifiSorted(list, joinedId) {

        return wifiMerged(list).sort(function (a, b) {

            const ja = a.id === joinedId ? 1 : 0;
            const jb = b.id === joinedId ? 1 : 0;
            const ha = typeof a.rssi === "number" ? a.rssi : -999;
            const hb = typeof b.rssi === "number" ? b.rssi : -999;

            if (ja !== jb) {
                return jb - ja;
            }

            if (ha !== hb) {
                return hb - ha;
            }

            return String(a.ssid).localeCompare(String(b.ssid));
        });
    }

    // The line under a saved network: joined, heard or not, how strong, the
    // band and how it is locked
    function wifiNetLine(n, joinedId) {

        const parts = [];
        const heard = typeof n.rssi === "number";

        parts.push(n.id === joinedId ? "Joined" : (heard ? "In range" : "Not in range"));

        if (heard) {

            parts.push(wifiStrength(n.rssi) + ", " + n.rssi + " dBm");

            if (wifiBand(n.freq)) {
                parts.push(wifiBand(n.freq));
            }
        }

        if (n.sec) {
            parts.push(n.sec);
        }

        return parts.join(", ");
    }

    // What is known of the Wi-Fi joined, as label and value pairs. now is
    // the phone's own reading, cur the helper's, either may be missing
    function wifiFacts(now, cur) {

        const facts = [];
        const n = now || {};
        const c = cur || {};
        const rssi = typeof c.rssi === "number" ? c.rssi : n.rssi;
        const freq = c.freq || n.freq;
        const speed = c.speed || n.speed;

        if (c.ssid || n.ssid) {
            facts.push(["Network", c.ssid || n.ssid]);
        }

        if (typeof rssi === "number") {
            facts.push(["Signal", wifiStrength(rssi) + ", " + rssi + " dBm"]);
        }

        if (freq) {
            facts.push(["Band", wifiBand(freq) + ", " + freq + " MHz"]);
        }

        if (speed > 0) {
            facts.push(["Link speed", speed + " Mbps"]);
        }

        if (wifiStandardName(c.standard)) {
            facts.push(["Standard", wifiStandardName(c.standard)]);
        }

        if (c.ip) {
            facts.push(["Address", c.ip]);
        }

        if (c.bssid && c.bssid !== "02:00:00:00:00:00") {
            facts.push(["Access point", c.bssid]);
        }

        return facts;
    }

    // What the last scan heard, a line for the Wi-Fi panel
    function wifiHeardLine(list) {

        const n = Number(list && list.heard) || 0;
        const found = n === 0 ? "No networks heard in the last scan" : n === 1 ? "1 network heard in the last scan"
            : n + " networks heard in the last scan";

        return found + (list && list.scanning ? ", a new scan is on its way." : ".");
    }

    // The channel a frequency in MHz is on, 0 when not known
    function wifiChannel(freq) {

        const f = Number(freq) || 0;

        if (f === 2484) {
            return 14;
        }

        if (f >= 2412 && f < 2500) {
            return Math.round((f - 2407) / 5);
        }

        if (f >= 5925 && f < 7200) {
            return Math.round((f - 5950) / 5);
        }

        return f >= 4900 && f < 5925 ? Math.round((f - 5000) / 5) : 0;
    }

    // A network's access points heard in the last scan, strongest first
    function wifiAps(n) {

        return (Array.isArray(n && n.aps) ? n.aps.slice() : []).sort(function (a, b) {
            return (b.rssi || -200) - (a.rssi || -200);
        });
    }

    // One access point in a line: joined, how strong, the band and channel,
    // its width, its standard and how long ago it was heard
    function wifiApLine(ap, joinedBssid) {

        const parts = [];
        const band = wifiBand(ap.freq);
        const ch = wifiChannel(ap.freq);

        if (joinedBssid && ap.bssid === String(joinedBssid).toLowerCase()) {
            parts.push("Joined");
        }

        if (typeof ap.rssi === "number") {
            parts.push(wifiStrength(ap.rssi) + ", " + ap.rssi + " dBm");
        }

        if (band) {
            parts.push(band + (ch ? " channel " + ch : ""));
        }

        if (ap.width) {
            parts.push(ap.width + " MHz wide");
        }

        if (wifiStandardName(ap.standard)) {
            parts.push(wifiStandardName(ap.standard));
        }

        if (typeof ap.age === "number") {
            parts.push(ap.age < 2 ? "heard just now" : "heard " + ap.age + " s ago");
        }

        return parts.join(", ");
    }

    // The question before joining another saved network
    function wifiSwitchText(fromName, toName) {

        return (fromName ? "The Android device is joined to " + fromName + ". Switch from " + fromName + " to " + toName + "?"
            : "Join " + toName + "?") + " Android drops the network it is on and joins " + toName
            + ", as choosing it in its Wi-Fi settings does.";
    }

    // Said for a network without access points listed: not heard, or heard
    // by a hotspot helper from before they were listed
    function wifiNoApsText(n) {

        return typeof n.rssi === "number"
            ? "Heard in the last scan. Its access points are listed once the hotspot helper is started again."
            : "Not heard in the last scan.";
    }

    // The time of a debug log line as the clock on the wall says it, the
    // month and day first: 12-05 03:14:07.25
    // Now, or the time given in milliseconds, for a line that happened
    // before it reached the log
    function logStamp(at) {

        const d = typeof at === "number" && isFinite(at) ? new Date(at) : new Date();
        const two = function (n) {
            return String(n).padStart(2, "0");
        };

        return two(d.getMonth() + 1) + "-" + two(d.getDate()) + " " + two(d.getHours()) + ":" + two(d.getMinutes()) + ":"
            + two(d.getSeconds()) + "." + two(Math.floor(d.getMilliseconds() / 10));
    }
