#!/bin/bash
# Install on the single-host SaaS server after a deployment.
set -euo pipefail

# Read the whole piped script before running commands on the host.
main() {
    local watchdog=/usr/local/sbin/clearflask-tomcat-watchdog
    local nightly_restart=/etc/cron.daily/tomcat_restart

    cat > "$watchdog" <<'WATCHDOG'
#!/bin/bash
set -euo pipefail
state=/run/clearflask-tomcat-watchdog.failures

# Leave a stopped or transitioning Tomcat alone. systemd handles process exits.
if ! systemctl is-active --quiet tomcat.service; then
    rm -f "$state"
    exit 0
fi

code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 \
    -H 'Host: clearflask.com' http://127.0.0.1:8080/api/health) || code=000
if [[ "$code" == 200 ]]; then
    rm -f "$state"
    exit 0
fi

failures=$(( $(cat "$state" 2>/dev/null || echo 0) + 1 ))
echo "$failures" > "$state"
logger -t clearflask-tomcat-watchdog "Tomcat health check failed (HTTP $code), attempt $failures"
if (( failures >= 3 )) && systemctl is-active --quiet tomcat.service; then
    rm -f "$state"
    logger -t clearflask-tomcat-watchdog 'Restarting Tomcat after consecutive health check failures'
    systemctl try-restart tomcat.service
fi
WATCHDOG
    chmod 755 "$watchdog"

    cat > /etc/systemd/system/clearflask-tomcat-watchdog.service <<EOF_SERVICE
[Unit]
Description=Check the ClearFlask Tomcat backend

[Service]
Type=oneshot
ExecStart=$watchdog
EOF_SERVICE

    cat > /etc/systemd/system/clearflask-tomcat-watchdog.timer <<'EOF_TIMER'
[Unit]
Description=Probe the ClearFlask Tomcat backend

[Timer]
OnActiveSec=30s
OnUnitInactiveSec=30s
AccuracySec=5s

[Install]
WantedBy=timers.target
EOF_TIMER

    systemctl daemon-reload
    systemctl enable --now clearflask-tomcat-watchdog.timer
    systemctl is-active --quiet clearflask-tomcat-watchdog.timer

    # Preserve the legacy script for rollback while excluding it from run-parts.
    if [[ -x "$nightly_restart" ]]; then
        chmod a-x "$nightly_restart"
    fi
}

main < /dev/null
