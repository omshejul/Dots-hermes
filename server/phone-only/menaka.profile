# Login shells rebuild PATH. Restore chat receipts only in Menaka's Hermes session.
if [ "${HERMES_HOME:-}" = "$HOME/.hermes" ] && [ "${CODEX_HOME:-}" = "$HOME/.hermes/codex" ]; then
    export PATH="/usr/local/lib/menaka-phone/bin:$PATH"
fi
