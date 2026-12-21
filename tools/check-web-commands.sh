#!/bin/sh
#
# Checks that every command the web view page sends to /cmd is on the
# server's allow list, WEB_COMMANDS in WebViewServer.java. A command the
# page sends but the list lacks is refused by the server, so the web view
# feature behind it would stop working without a word.
#
#   sh tools/check-web-commands.sh
#
# The page's command names are read from send("name", ...), from both
# names of send(x ? "a" : "b", ...), and from the first argument of the
# helpers that pass a name on to send: panelAction and filterTap

set -eu

page=android/app/src/main/assets/webview.html
java=android/app/src/main/java/dev/evthefuture/murekaplayer/WebViewServer.java

for f in "$page" "$java"; do

    if [ ! -f "$f" ]; then
        echo "Missing $f" >&2
        exit 1
    fi
done

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

# What the page sends: the quoted names in a send( call's first argument,
# up to its first comma or closing parenthesis
{
    grep -o 'send([^,)]*' "$page" | grep -o '"[A-Za-z0-9_]*"'
    grep -o '\(panelAction\|filterTap\)("[A-Za-z0-9_]*"' "$page" | grep -o '"[A-Za-z0-9_]*"'
} | tr -d '"' | sort -u > "$tmp/sent"

# The allow list, between its markers
sed -n '/BEGIN WEB_COMMANDS/,/END WEB_COMMANDS/p' "$java" \
    | grep -o '"[A-Za-z0-9_]*"' | tr -d '"' | sort -u > "$tmp/allowed"

missing=$(comm -23 "$tmp/sent" "$tmp/allowed")

if [ -n "$missing" ]; then
    echo "The web view page sends commands WEB_COMMANDS in WebViewServer.java does not allow:"
    echo "$missing" | sed 's/^/    /'
    exit 1
fi

echo "web view commands: $(wc -l < "$tmp/sent" | tr -d ' ') sent, all on the server's allow list"
