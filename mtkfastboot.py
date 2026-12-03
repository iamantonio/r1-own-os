#!/usr/bin/env python3
"""Send a preloader boot command (e.g. FASTBOOT). Retries past stale/quiet ports."""
import sys, time, serial, serial.tools.list_ports

HWID = "VID:PID=0E8D:2000"
CMD = bytes(sys.argv[1], "ascii")

def find():
    for p in serial.tools.list_ports.comports():
        if HWID in p.hwid:
            return p.device
    return None

while True:
    dev = find()
    if dev:
        try:
            with serial.Serial(dev, 115200, timeout=4) as s:
                r = s.read(5)
                if r == b"READY":
                    s.write(CMD)
                    print("CMD SENT:", CMD.decode(), "on", dev, flush=True)
                    sys.exit(0)
                else:
                    print("quiet port", dev, "got", repr(r), flush=True)
        except Exception as e:
            print("open/err", dev, type(e).__name__, flush=True)
    time.sleep(1)
