#!/system/bin/sh
# Keeps the modem attached as a data-centric device (3GPP CS/PS mode 2), like a
# tablet or hotspot. Voice-centric (the modem's default here) makes T-Mobile and
# its MVNOs (Mint) detach the R1 about two minutes after attach, after which the
# modem leaves LTE and stays stuck until the radio is power-cycled. See
# rom/cell/README.md. Started by init on boot_completed (service r1cell).

ATCI=/dev/radio/atci1

log -t r1cell "start"

i=0
until [ -e "$ATCI" ]; do
    i=$((i + 1))
    if [ "$i" -ge 60 ]; then
        log -t r1cell "no $ATCI; giving up"
        exit 1
    fi
    sleep 2
done

# rild answers ATCI commands in the radio log, not on the pty.
cemode() {
    printf 'AT+CEMODE?\r' > "$ATCI"
    sleep 2
    logcat -b radio -d 2>/dev/null | grep -oE '\+CEMODE: [0-9]' | tail -n 1 | grep -oE '[0-9]$'
}

cur=$(cemode)
if [ "$cur" = "2" ]; then
    log -t r1cell "already data-centric (CEMODE 2)"
    exit 0
fi

printf 'AT+CEMODE=2\r' > "$ATCI"
sleep 2
now=$(cemode)
log -t r1cell "CEMODE $cur -> $now"
if [ "$now" != "2" ]; then
    exit 1
fi

# Re-attach so the new mode takes effect (and any forbidden tracking areas from a
# voice-centric attach are cleared), unless the user has airplane mode on.
if [ "$(settings get global airplane_mode_on)" = "0" ]; then
    cmd connectivity airplane-mode enable
    sleep 4
    cmd connectivity airplane-mode disable
    log -t r1cell "radio re-attached"
fi
