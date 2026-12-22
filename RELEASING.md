# Making a release

Step by step, here for 2.1.0. Built on Ubuntu with openjdk-21-jdk and the
Android SDK, as the Makefile expects. `gh` is GitHub's command line, every
step with it can be done on the website too.

The version is in one place, `VERSION` in `src/player.js`. A release has
three numbers, 2.1.0, a test build four, 2.1.0.5. Only releases get a `v`
tag: F-Droid builds every one it finds.

## 1. The version and the texts

    git checkout master && git pull
    make version embed check

In the commit that will be tagged there must be:

- the version's own heading and summary in `CHANGELOG.md`
- `fastlane/metadata/android/en-US/changelogs/<version code>.txt`, at most
  500 characters. The code is in `android/version.properties`
- the current `privacy.html`

`git status` must say there is nothing to commit.

## 2. The APK, tested before the tag

    make release

The signer's SHA-256 it prints must be
`0e98be50f56804d94dd0398dd32d62e52969e0f157a499ba09c42c0c8cee95ec`, the key
F-Droid is told to accept.

A release must not carry the installer of the test builds. This prints
nothing when it is right:

    /usr/lib/android-sdk/build-tools/36.0.0/aapt2 dump permissions mureka-player-2.1.0.apk | grep REQUEST_INSTALL

Copy the APK to the device and open it from the Files app, not with adb,
which Play Protect may treat differently. Then try:

- no warning from Play Protect
- sign in to Mureka, and a payment page. A host missing from `FRAME_HOSTS`
  shows as "frame refused" in the debug log
- a song downloaded, and Download list with its Stop
- the volume steps with a compressor in the sound profile, and the end of a
  volume training
- the web view from another device, with and without a password
- the cover in the notification, and one `mureka-cmd` command

Something wrong: fix it, commit, and start again from `make release`. The
version stays, nothing is published yet.

## 3. The tag

From the very commit the APK was built from:

    git tag v2.1.0
    git push origin master v2.1.0

## 4. The GitHub release, right after the tag

F-Droid compares its own build with this APK, so it has to be there.

    make manifest CHANNEL=stable NOTES="Create songs, sets, comments and sound profiles"
    awk '/^## /{n++} n==1' CHANGELOG.md | sed '1d; /^### Everything/,$d' > /tmp/notes.md
    gh release create v2.1.0 --title "Mureka Player 2.1.0" --notes-file /tmp/notes.md \
        mureka-player-2.1.0.apk mureka-player-2.1.0.apk.sha256 latest.json

Only those three files. The keystore and `android/keystore.properties`
never leave the machine. Check what the app will read:

    curl -sL https://github.com/EvTheFuture/MurekaPlayer/releases/latest/download/latest.json

An APK that is published is never replaced: a mistake becomes 2.1.1.

## 5. The bookmarklet and the F-Droid recipe

    make bookmarklet fdroid
    git add README.md web fdroid
    git commit -m "Bookmarklet and F-Droid recipe for 2.1.0"
    git push

`make bookmarklet` pins the bookmarklet to the tag with the player's hash.
Installed ones keep their version, a new one is added from the README.

## 6. F-Droid

Look at https://f-droid.org/packages/dev.evthefuture.murekaplayer/

**The app is listed.** Nothing to send in. F-Droid looks for new tags by
itself, reads `android/version.properties`, builds the tag, compares it with
the APK from step 4 and publishes that APK, usually within some days. Do not
copy `fdroid/dev.evthefuture.murekaplayer.yml` over the one in fdroiddata: it
names only the newest build.

**The first merge request is still open**, !54549. Bring its recipe to the
new version, in the clone of the fdroiddata fork, on the request's own branch:

    git checkout dev.evthefuture.murekaplayer && git pull
    cp ~/MurekaPlayer/fdroid/dev.evthefuture.murekaplayer.yml metadata/
    git add metadata/dev.evthefuture.murekaplayer.yml
    git commit -m "Mureka Player 2.1.0"
    git push

Then wait for the pipeline on the merge request to turn green.

**The build does not match the APK.** Almost always the APK was not built
from the tagged commit, or with another JDK. Build it again from a clean
checkout of the tag and compare. If it differs from the published one, make
2.1.1 rather than replace it.

## 7. The add-ons

    make addons

- `mureka-player-firefox.zip` to https://addons.mozilla.org/developers/. Say
  yes to the question about source code, since a script writes the shared
  code into `src/player.js`, and upload the source of the same commit:

      git archive --format=zip -o /tmp/mureka-player-source.zip HEAD

  The notes to the reviewer need a Mureka account to test with, made for
  this and nothing else. `data_collection_permissions` in `manifest.json`
  has to name every kind of data sent, to Mureka included
- `mureka-player-chromium.zip` to the Chrome Web Store's developer dashboard

## 8. The relay, when server/murekasync changed

    make server
    server/murekasync/install.sh -u 10.0.0.1

## 9. After the release

The next build is a test build: `VERSION` to 2.1.0.1, then
`make version embed check`.
