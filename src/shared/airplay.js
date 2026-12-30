    // The AirPlay speakers as the player and the web view both show them:
    // each with its place on the network and what it is doing, a button to
    // play there or stop, and under Set up its volume steps and delays.
    // Below, a speaker added by its address. Shared by the player and the
    // web view's page, src/shared/airplay.js, inlined into both by
    // embed-webview.sh
    //
    // box: the element to fill. host: { view(), the speakers read as a
    // promise, act(o), something done with one, answering the same, and
    // sound(key), its sound profiles opened, where they are offered }.
    // Answers { start(), stop() }, read again while started
    const AP_READ_MS = 1500;
    const AP_DELAYS = [500, 1000, 1500, 2000, 2500];
    const AP_LATE_STEP = 50;
    const AP_LATE_MOST = 5000;
    const AP_STEPS = [10, 15, 20, 25, 30, 40, 50, 75, 100];
    const AP_CSS = ""
        + ".mp-ap{display:flex;flex-direction:column;gap:6px;text-align:left}"
        + ".mp-ap-row{display:flex;flex-wrap:wrap;align-items:center;gap:8px;padding:8px 10px;border-radius:10px;"
        + "background:rgba(255,255,255,0.05)}"
        + ".mp-ap-row.on{box-shadow:inset 0 0 0 2px " + ACCENT + "}"
        + ".mp-ap-text{flex:1 1 9em;min-width:0}"
        + ".mp-ap-name{font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}"
        + ".mp-ap-sub{font-size:12px;color:#999;overflow-wrap:anywhere}"
        + ".mp-ap-acts{display:flex;gap:6px;flex:0 0 auto}"
        + ".mp-ap-more{flex:1 1 100%;display:flex;flex-direction:column;gap:8px;padding-top:4px}"
        + ".mp-ap-line{display:flex;flex-wrap:wrap;align-items:center;gap:6px;font-size:13px}"
        + ".mp-ap-line span{flex:1 1 8em}"
        + ".mp-ap-line b{min-width:64px;text-align:center;font-weight:600}"
        + ".mp-ap-line select{background:#26262c;color:#fff;border:1px solid #3a3a42;border-radius:6px;padding:7px 8px;font-size:16px}"
        + ".mp-ap-add{display:flex;gap:6px}"
        + ".mp-ap-add input{flex:1 1 auto;min-width:0;background:#26262c;color:#fff;border:1px solid #3a3a42;border-radius:6px;"
        + "padding:7px 8px;font-size:16px}"
        + ".mp-ap-note{font-size:12px;color:#999;line-height:1.45}"
        + ".mp-ap-note.bad{color:" + DANGER + "}";

    function apView(box, host) {

        if (!document.getElementById("mp-ap-style")) {

            const style = document.createElement("style");

            style.id = "mp-ap-style";
            style.textContent = AP_CSS;
            (document.head || document.documentElement).appendChild(style);
        }

        const note = document.createElement("div");
        const rows = document.createElement("div");
        const add = document.createElement("div");
        const field = document.createElement("input");
        let timer = 0;
        let going = false;
        let shown = "";
        let opened = "";
        let round = 0;

        rows.className = "mp-ap";
        box.classList.add("mp-ap");
        note.className = "mp-ap-note";
        add.className = "mp-ap-add";
        field.type = "text";
        field.placeholder = "Address, such as 10.0.0.1";
        field.setAttribute("aria-label", "A speaker's address");
        field.autocapitalize = "off";
        field.autocomplete = "off";
        field.spellcheck = false;
        add.appendChild(field);
        add.appendChild(uiBtn("Add", function () {

            const host_ = field.value.trim();

            if (host_) {

                act({ what: "add", host: host_ });
                field.value = "";
            }
        }, true));
        field.addEventListener("keydown", function (ev) {

            ev.stopPropagation();

            if (ev.key === "Enter") {
                add.lastChild.click();
            }
        });
        box.textContent = "";
        box.appendChild(rows);
        box.appendChild(note);
        box.appendChild(add);

        // What was asked for, shown at once. An answer to an earlier read
        // still on its way is passed over
        function act(o) {

            const mine = ++round;

            Promise.resolve(host.act(o)).then(function (data) {

                if (mine === round && data) {
                    paint(data);
                }

                later(300);
            }, function () {
                later(300);
            });
        }

        function read() {

            const mine = ++round;

            Promise.resolve(host.view()).then(function (data) {

                if (going && mine === round) {
                    paint(data || {});
                }
            }, function () {

                if (going && mine === round && !shown) {
                    say("The Android device did not answer", true);
                }
            }).then(function () {

                if (mine === round) {
                    later(AP_READ_MS);
                }
            });
        }

        function later(ms) {

            clearTimeout(timer);

            if (going) {
                timer = setTimeout(read, ms);
            }
        }

        function say(text, bad) {

            note.textContent = text;
            note.style.display = text ? "" : "none";
            note.classList.toggle("bad", !!bad);
        }

        function paint(data) {

            const key = JSON.stringify(data) + "|" + opened;

            // Left alone with a list open under the finger
            if (key === shown || rows.contains(document.activeElement) && document.activeElement.tagName === "SELECT") {
                return;
            }

            shown = key;

            const list = Array.isArray(data.speakers) ? data.speakers : [];

            rows.textContent = "";

            for (const s of list) {
                rows.appendChild(row(s, data));
            }

            if (data.trouble) {
                say(data.trouble, true);
            } else if (data.finding && list.length === 0) {
                say("Looking for speakers...");
            } else if (list.length === 0) {
                say("No AirPlay speakers were found on the network. One reached another way, over a VPN say, is added by its address.");
            } else {
                say("");
            }
        }

        function row(s, data) {

            const el = document.createElement("div");
            const text = document.createElement("div");
            const name = document.createElement("div");
            const sub = document.createElement("div");
            const acts = document.createElement("div");
            const coming = data.connecting && s.key === data.key;
            let how = s.found ? "On the network" : (s.typed ? "Added by its address" : "Not seen now");

            if (s.on) {
                how = "The music plays here";
            } else if (coming) {
                how = "Connecting...";
            } else if (s.password) {
                how = "Wants a password, which is not supported";
            } else if (!s.fits) {
                how = "Wants the sound encrypted, which is not supported";
            }

            el.className = "mp-ap-row" + (s.on ? " on" : "");
            text.className = "mp-ap-text";
            name.className = "mp-ap-name";
            sub.className = "mp-ap-sub";
            acts.className = "mp-ap-acts";
            name.textContent = s.name;
            sub.textContent = how + " \u00b7 " + s.host;
            text.appendChild(name);
            text.appendChild(sub);
            el.appendChild(text);
            el.appendChild(acts);

            const main = uiBtn(s.on ? "Stop" : (coming ? "Cancel" : "Play here"), function () {
                act(s.on || coming ? { what: "off" } : { what: "use", key: s.key });
            }, s.on);

            main.disabled = !s.on && !coming && !s.fits;

            if (!s.on && !coming) {
                main.classList.add("ring");
            }

            acts.appendChild(uiBtn(opened === s.key ? "Done" : "Set up", function () {

                opened = opened === s.key ? "" : s.key;
                paint(data);
            }, true));
            acts.appendChild(main);

            if (opened === s.key) {
                el.appendChild(more(s));
            }

            return el;
        }

        // A speaker's volume steps and delays, and forgetting it
        function more(s) {

            const el = document.createElement("div");
            const late = document.createElement("div");
            const lateName = document.createElement("span");
            const lateNow = document.createElement("b");
            const delay = document.createElement("div");
            const delayName = document.createElement("span");
            const pick = document.createElement("select");
            const why = document.createElement("div");
            const steps = document.createElement("div");
            const stepsName = document.createElement("span");
            const count = document.createElement("select");
            const move = function (by) {

                const to = Math.max(0, Math.min(AP_LATE_MOST, (Number(s.late) || 0) + by));

                s.late = to;
                lateNow.textContent = to + " ms";
                act({ what: "set", key: s.key, late: to });
            };

            el.className = "mp-ap-more";
            late.className = "mp-ap-line";
            delay.className = "mp-ap-line";
            why.className = "mp-ap-note";
            lateName.textContent = "Extra delay";
            lateNow.textContent = (Number(s.late) || 0) + " ms";
            late.appendChild(lateName);
            late.appendChild(uiBtn("-", function () {
                move(-AP_LATE_STEP);
            }, true));
            late.appendChild(lateNow);
            late.appendChild(uiBtn("+", function () {
                move(AP_LATE_STEP);
            }, true));
            delayName.textContent = "Sent ahead";
            pick.setAttribute("aria-label", "Sent ahead");

            for (const ms of AP_DELAYS) {

                const o = document.createElement("option");

                o.value = String(ms);
                o.textContent = ms / 1000 + " s";
                pick.appendChild(o);
            }

            pick.value = String(s.delay);
            pick.addEventListener("change", function () {

                pick.blur();
                act({ what: "set", key: s.key, delay: Number(pick.value) });
            });
            delay.appendChild(delayName);
            delay.appendChild(pick);
            steps.className = "mp-ap-line";
            stepsName.textContent = "Volume steps";
            count.setAttribute("aria-label", "Volume steps");

            for (const n of AP_STEPS.concat(AP_STEPS.indexOf(s.steps) < 0 && s.steps > 0 ? [s.steps] : [])) {

                const o = document.createElement("option");

                o.value = String(n);
                o.textContent = String(n);
                count.appendChild(o);
            }

            count.value = String(s.steps);
            count.addEventListener("change", function () {

                count.blur();
                act({ what: "set", key: s.key, steps: Number(count.value) });
            });
            steps.appendChild(stepsName);
            steps.appendChild(count);

            why.textContent = "Volume steps is how many presses of a volume button it takes from silence to full volume. Extra delay moves the waveform and the lyrics later, to where the sound is. Snapcast adds its own buffer, 1000 ms unless changed there. "
                + "Sent ahead is how long the sound is on its way: longer survives a worse network, shorter answers Play and a skip sooner. "
                + "Snapcast needs 1.5 s or more to have lost sound sent again.";

            // An app from before has no such number
            if (s.steps > 0) {
                el.appendChild(steps);
            }

            el.appendChild(late);
            el.appendChild(delay);

            if (host.sound) {

                const prof = document.createElement("div");
                const profName = document.createElement("span");

                prof.className = "mp-ap-line";
                profName.textContent = "Sound profiles";
                prof.appendChild(profName);
                prof.appendChild(uiBtn("Choose", function () {
                    host.sound(s.key);
                }, true));
                el.appendChild(prof);
            }

            el.appendChild(why);

            if (s.kept) {

                const foot = document.createElement("div");

                foot.className = "mp-ap-line";
                foot.appendChild(uiBtn("Forget", function () {

                    opened = "";
                    act({ what: "forget", key: s.key });
                }, true));
                el.appendChild(foot);
            }

            return el;
        }

        return {
            start: function () {

                going = true;
                shown = "";
                say("Looking for speakers...");
                read();
            },
            stop: function () {

                going = false;
                round++;
                clearTimeout(timer);
            }
        };
    }
