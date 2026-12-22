#!/system/bin/sh
# AirDrop Wonder Gate: keep wonder_enable=1 (Xiaomi 18 / venice)
GATE=/proc/sys/net/wonder/wonder_enable
LOG=/data/adb/wonder_gate.log

log() { echo "$(date '+%F %T') $*" >> "$LOG"; }

# Wait for boot to complete (max ~3 min), then keep the gate open.
(
  i=0
  while [ "$(getprop sys.boot_completed)" != "1" ] && [ $i -lt 60 ]; do
    sleep 3
    i=$((i + 1))
  done
  log "boot_completed, guard started"
  while true; do
    if [ -e "$GATE" ]; then
      cur=$(cat "$GATE" 2>/dev/null)
      if [ "$cur" != "1" ]; then
        if echo 1 > "$GATE" 2>/dev/null; then
          log "wonder_enable $cur -> 1"
        else
          log "write failed (cur=$cur)"
        fi
      fi
    fi
    sleep 60
  done
) &
