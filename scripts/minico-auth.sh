#!/bin/bash
# Sets the minico login password or creates the bot token.
# Secrets are never shown, logged or passed as command arguments. No restart is needed.
#   scripts/minico-auth.sh password    asks for the new password; signs out every session
#   scripts/minico-auth.sh bot-token   writes a new random token; the old one stops working
set +x
set -euo pipefail
umask 077

# Writes standard input to $1 in one step, readable by the owner only.
save() {
  mkdir -p "$(dirname "$1")"
  tmp=$(mktemp "$1.XXXXXX")
  trap 'rm -f "$tmp"' EXIT
  cat > "$tmp"
  [ -s "$tmp" ] || { echo "Nothing was written." >&2; exit 1; }
  mv -f "$tmp" "$1"
  echo "Saved $1"
}

case "${1:-}" in
  password)
    file=${MINICO_AUTH_PASSWORDFILE:-$HOME/.config/minico/ui-password.bcrypt}
    read -rsp 'New password (12 to 72 bytes): ' password; echo
    read -rsp 'Repeat password: ' repeated; echo
    [ "$password" = "$repeated" ] || { echo 'The passwords differ.' >&2; exit 1; }
    LC_ALL=C
    if [ ${#password} -lt 12 ] || [ ${#password} -gt 72 ]; then
      echo 'The password must have 12 to 72 bytes.' >&2; exit 1
    fi
    hash=$(printf '%s\n' "$password" | /usr/sbin/htpasswd -niBC 12 owner)
    printf '%s\n' "${hash#owner:}" | save "$file"
    ;;
  bot-token)
    token=$(/usr/bin/openssl rand -hex 32)
    printf '%s\n' "$token" | save "${MINICO_AUTH_BOTTOKENFILE:-$HOME/.config/minico/bot-token}"
    ;;
  *)
    echo "Usage: $0 password|bot-token" >&2; exit 2
    ;;
esac
