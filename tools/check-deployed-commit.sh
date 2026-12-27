#!/usr/bin/env bash
# Usage: check-deployed-commit.sh check|record <host>
# check: Refuses to replace what runs on a host with an older commit, such as by a deployment that was started earlier
# but took longer to build. Set ALLOW_OLDER=1 to roll back on purpose.
# record: Remembers the commit once it is deployed.
set -euo pipefail

ACTION=$1
HOST=$2
MARKER=/home/ec2-user/clearflask-deployed-commit

COMMIT=$(git rev-parse HEAD)

case "$ACTION" in
  check) ;;
  record)
    ssh "$HOST" "echo $COMMIT > $MARKER"
    exit 0
    ;;
  *)
    echo "ERROR: unknown action '$ACTION'"
    exit 1
    ;;
esac

DEPLOYED=$(ssh "$HOST" "cat $MARKER 2>/dev/null || true")

if [[ -z "$DEPLOYED" ]]; then
  echo "Deployed commit on $HOST is not known yet"
elif [[ ! "$DEPLOYED" =~ ^[0-9a-f]{40}$ ]] || ! git cat-file -e "$DEPLOYED^{commit}" 2>/dev/null; then
  echo "WARNING: deployed commit '$DEPLOYED' on $HOST is not in this checkout, cannot tell which one is newer"
elif [[ "$DEPLOYED" != "$COMMIT" ]] && git merge-base --is-ancestor "$COMMIT" "$DEPLOYED"; then
  if [[ "${ALLOW_OLDER:-}" != 1 && "${ALLOW_OLDER:-}" != true ]]; then
    echo "ERROR: $HOST already runs $DEPLOYED, which is newer than $COMMIT; refusing to deploy. Set ALLOW_OLDER=1 to roll back"
    exit 1
  fi
  echo "Rolling back $HOST from $DEPLOYED to $COMMIT"
fi
