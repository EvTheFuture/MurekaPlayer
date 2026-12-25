#!/usr/bin/env node
/*
 * Checks that the player can read its saved settings
 *
 * A fault while the settings are read is caught by the player, which then
 * runs with the defaults, so it neither stops nor says so. The usual cause is
 * a const or let that loadSettings() needs and that stands further down in
 * the file than the line that calls it. That parses, and with nothing saved
 * it runs as well, so only a start with saved settings shows it.
 *
 * The player's own code runs here as far as that line, in a browser, on an
 * iPhone and in the Android app. Each time with nothing saved, with every
 * setting at its default, and with every on and off setting turned round,
 * which has to come back as it was saved.
 */
"use strict";

const fs = require("fs");
const path = require("path");
const vm = require("vm");

const FILE = process.argv[2] || path.join(__dirname, "..", "src", "player.js");
const LINE = "    let settings = loadSettings();\n";
const KEY = "mureka_player_settings";

// Marks that an old setting was brought over once, set at every read and
// never switched by anyone
const MARKERS = ["startFeedV2", "webControlsV2"];

const PLACES = [
    { name: "browser", agent: "Mozilla/5.0 (X11; Linux x86_64) Firefox/140.0", platform: "Linux x86_64", touch: 0, host: "" },
    { name: "iPhone", agent: "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) Version/27.0 Safari/605.1.15", platform: "iPhone", touch: 5, host: "" },
    { name: "Android app", agent: "Mozilla/5.0 (Linux; Android 16) Chrome/140.0 Mobile", platform: "Linux armv8l", touch: 5, host: "apk" }
];

const source = fs.readFileSync(FILE, "utf8");

if (source.split(LINE).length !== 2) {

    console.error("check-settings: the line that reads the settings was not found once in " + FILE);
    process.exit(1);
}

// The code stops right after the settings are read. What stands further down
// is then as it is in the browser at that moment: functions are there, a
// const or let is not
const code = source.replace(LINE, LINE + "    __read(settings, settingsReadFailed);\n    return;\n");

// Anything of the page the first lines may ask for
function anything() {

    const self = new Proxy(function () {}, {
        get: function (t, k) {
            return k === Symbol.toPrimitive ? function () { return ""; } : self;
        },
        apply: function () {
            return self;
        },
        construct: function () {
            return self;
        }
    });

    return self;
}

// The settings as the player reads them with this saved, and its own word
// on a fault
function read(place, saved) {

    const store = saved === null ? {} : { [KEY]: JSON.stringify(saved) };
    const root = {
        getAttribute: function (name) { return name === "data-mureka-host" ? place.host || null : null; },
        dataset: { murekaHost: place.host },
        style: {}
    };
    let out = null;
    const page = {
        __read: function (settings, failed) {
            out = { settings: JSON.parse(JSON.stringify(settings)), failed: failed };
        },
        console: console,
        document: new Proxy({ documentElement: root, hidden: false, body: null, addEventListener: function () {}, getElementById: function () { return null; },
            querySelector: function () { return null; }, querySelectorAll: function () { return []; } }, {
            get: function (t, k) { return k in t ? t[k] : anything(); }
        }),
        localStorage: {
            getItem: function (k) { return k in store ? store[k] : null; },
            setItem: function (k, v) { store[k] = String(v); },
            removeItem: function (k) { delete store[k]; }
        },
        location: { href: "https://www.mureka.ai/", hostname: "www.mureka.ai", origin: "https://www.mureka.ai", search: "", hash: "" },
        navigator: { userAgent: place.agent, platform: place.platform, maxTouchPoints: place.touch, language: "en" },
        performance: { now: function () { return 0; } },
        matchMedia: function () { return { matches: false, addEventListener: function () {} }; },
        addEventListener: function () {},
        setTimeout: function () { return 0; },
        clearTimeout: function () {},
        setInterval: function () { return 0; },
        clearInterval: function () {}
    };

    page.window = page;
    page.self = page;

    if (place.host) {
        page.MurekaHost = anything();
    }

    vm.runInNewContext(code, page, { filename: FILE });

    if (!out) {
        throw new Error("the settings were not reached");
    }

    return out;
}

const faults = [];

for (const place of PLACES) {

    try {

        const bare = read(place, null);
        const kept = read(place, bare.settings);
        const turned = {};

        for (const key of Object.keys(bare.settings)) {
            turned[key] = typeof bare.settings[key] === "boolean" ? !bare.settings[key] : bare.settings[key];
        }

        const back = read(place, turned);

        for (const got of [bare, kept, back]) {

            if (got.failed) {
                faults.push(place.name + ": the settings cannot be read, " + got.failed);
            }
        }

        if (!kept.failed && !back.failed) {

            for (const key of Object.keys(bare.settings)) {

                if (MARKERS.indexOf(key) < 0 && typeof turned[key] === "boolean" && back.settings[key] !== turned[key]) {
                    faults.push(place.name + ": " + key + " saved as " + turned[key] + " comes back as " + back.settings[key]);
                }
            }
        }
    } catch (e) {
        faults.push(place.name + ": " + (e && e.message || e));
    }
}

if (faults.length > 0) {

    console.error(Array.from(new Set(faults)).join("\n"));
    console.error("check-settings: the saved settings would be lost, not to be released");
    process.exit(1);
}

console.log("Saved settings are read back");
