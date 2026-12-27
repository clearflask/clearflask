#!/bin/bash
# Installs a Connect build on the host this runs on, as root.
#
# Browsers hold on to pages of earlier builds, up to a week through the caching of their main script. The scripts and
# styles those pages load later are therefore kept until they have not been part of the installed build for that long.
set -e

# Read whole before it runs: it is piped to the shell, and no command may consume the rest of it
main() {
ARCHIVE="$1"
DIR="$2"
KEEP_DAYS=8
# Everything in the static folder that is newer belongs to the installed build
MARKER="$DIR/.deployed"

test -f "$ARCHIVE" && test -d "$DIR"
tar -tzf "$ARCHIVE" > /dev/null

if [ -d "$DIR/public/static" ]; then
  if [ -e "$MARKER" ]; then
    find "$DIR/public/static" -type f -newer "$MARKER" -exec touch {} +
  else
    find "$DIR/public/static" -type f -exec touch {} +
  fi
  find "$DIR/public/static" -type f \( -name '*.map' -o -mtime "+$KEEP_DAYS" \) -delete
fi
# File timestamps are too coarse to tell the steps apart otherwise
sleep 1

service connect stop
find "$DIR" -mindepth 1 -maxdepth 1 ! -name public ! -path "$MARKER" -exec rm -fr {} +
if [ -d "$DIR/public" ]; then
  find "$DIR/public" -mindepth 1 -maxdepth 1 ! -name static -exec rm -fr {} +
fi
touch "$MARKER"
sleep 1
tar -xzmf "$ARCHIVE" -C "$DIR"
chmod -R go-rwx "$DIR"
chown -R connect:connect "$DIR"
service connect start
}

main "$@" < /dev/null
