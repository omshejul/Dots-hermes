#!/bin/sh
# User-scoped installation. No sudo, new ports, or changes to SSH settings.
set -eu
umask 077
cd "$(dirname "$0")"
app="$HOME/.local/lib/menaka/live-browser"
config="$HOME/.config/menaka-work"
bin="$HOME/.local/bin"
units="$HOME/.config/systemd/user"
chrome=${1:-$(find "$HOME/.t3/tools/chrome-headless-shell" -type f -name chrome-headless-shell | sort -V | tail -1)}
case "$chrome" in /*) test -x "$chrome" ;; *) echo "Provide a sandboxed Chrome executable path" >&2; exit 2 ;; esac
install -d -m 700 "$app" "$app/live-browser" "$config"
mkdir -p "$units" "$bin"
install -m 600 browser.mjs vps.mjs package.json package-lock.json "$app/"
install -m 600 live-browser/*.mjs live-browser/LICENSE-t3 "$app/live-browser/"
(cd "$app" && npm ci --omit=dev --ignore-scripts --no-audit --no-fund)
printf 'MENAKA_CHROME=%s\n' "$chrome" > "$config/chrome.env"
install -m 700 menaka-work "$bin/"
install -m 700 serve-work-browser "$HOME/.local/lib/menaka/"
install -m 600 menaka-browser.service "$units/"
systemctl --user daemon-reload
systemctl --user enable menaka-browser.service
systemctl --user restart menaka-browser.service
systemctl --user is-active menaka-browser.service
