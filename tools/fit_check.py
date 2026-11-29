#!/usr/bin/env python3
"""
ktop test-ride check: reads a Karoo FIT file and reports what ktop wrote.

Usage:  pip install fitdecode
        python3 tools/fit_check.py ride.fit [more.fit ...]

Checks (the standard checks after every ktop test ride):
- teeth per rear gear in the FIT gear-change events (Karoo writes them from
  ktop's gearing; 0 = gear without teeth in the ktop gearing editor)
- shift count: cog steps from the gear-change events vs. ktop_shifts in the
  session. Equal since 0.1.8 (RideShiftCounter, ride 2026-11-25). A
  difference of 1-2 can come from the first shift: the gear before it is
  not in the FIT, the script counts it as 1 step. Before 0.1.8 the total
  missed shifts before the first FIT tick (2026-11-14: -7).
- ktop developer fields once a minute: gaps > 75 s (pauses skip samples)
- RD battery % / V trend (30-min mode/median; single low values right after
  a shift are voltage sag), shifter voltages (constant within a ride)
- Karoo's own battery (device_info) and pauses
"""
import bisect
import collections
import statistics
import sys

import fitdecode


def load(path):
    rec, ev, dev, sess = [], [], [], {}
    with fitdecode.FitReader(path) as fit:
        for fr in fit:
            if not isinstance(fr, fitdecode.FitDataMessage):
                continue
            f = {x.name: x.value for x in fr.fields}
            if fr.name == "record":
                rec.append(f)
            elif fr.name == "event":
                ev.append(f)
            elif fr.name == "device_info":
                dev.append(f)
            elif fr.name == "session":
                sess = f
    return rec, ev, dev, sess


def report(path):
    rec, ev, dev, sess = load(path)
    print(f"===== {path}")
    if not rec:
        print("  no records")
        return
    t0 = rec[0]["timestamp"]

    print(f"  {sess.get('start_time')}  {sess.get('total_distance', 0) / 1000:.1f} km  "
          f"timer {sess.get('total_timer_time', 0) / 3600:.2f} h  +{sess.get('total_ascent')} m  "
          f"avg {sess.get('avg_power')} W  NP {sess.get('normalized_power')} W  "
          f"{sess.get('avg_temperature')} degC")
    ktop_sess = {k: v for k, v in sess.items() if str(k).startswith("ktop")}
    print(f"  session: {ktop_sess}")

    # gears / teeth
    ge = [e for e in ev if e.get("event") == "rear_gear_change"]
    teeth = collections.defaultdict(collections.Counter)
    for e in ge:
        teeth[e.get("rear_gear_num")][e.get("rear_gear")] += 1
    gears = sorted(g for g in teeth if g is not None)
    print("  teeth per gear: " + "  ".join(f"{g}:{'/'.join(str(t) for t in teeth[g])}" for g in gears))
    zero = [g for g in gears if 0 in teeth[g]]
    if zero:
        print(f"  !! gears with 0 teeth: {zero} (gearing incomplete in ktop)")
    print(f"  chainring: {sorted(set(e.get('front_gear') for e in ge))}")

    # shift count
    jumps = [abs(b["rear_gear_num"] - a["rear_gear_num"]) for a, b in zip(ge, ge[1:])]
    steps = (1 if ge else 0) + sum(jumps)
    ks = sess.get("ktop_shifts")
    ok = "OK" if ks == steps else f"DIFF {None if ks is None else ks - steps:+}"
    print(f"  shifts: {len(ge)} events, {steps} cog steps, ktop_shifts={ks} -> {ok}; "
          f"jumps {dict(sorted(collections.Counter(jumps).items()))}")

    # ktop samples
    idx = [i for i, r in enumerate(rec) if r.get("ktop_rd_battery_v") is not None]
    if not idx:
        print("  !! no ktop record fields")
    else:
        gaps = [f"{rec[a]['timestamp'].time()}-{rec[b]['timestamp'].time()} ({b - a} s)"
                for a, b in zip(idx, idx[1:]) if b - a > 75]
        print(f"  ktop samples: {len(idx)}, first after {idx[0]} s, gaps > 75 s: {gaps or 'none'}")
        for k in ("ktop_left_shifter_v", "ktop_right_shifter_v", "ktop_rd_battery_v", "ktop_rd_battery"):
            v = [r[k] for r in rec if r.get(k) is not None]
            if v:
                print(f"    {k}: {v[0]:.2f} -> {v[-1]:.2f}  (min {min(v):.2f}, max {max(v):.2f})")
        pts = [(r["timestamp"], r["ktop_rd_battery"], r["ktop_rd_battery_v"]) for r in rec
               if r.get("ktop_rd_battery") is not None and r.get("ktop_rd_battery_v") is not None]
        bk = collections.defaultdict(list)
        for ts, p, v in pts:
            bk[int((ts - t0).total_seconds() // 1800)].append((p, v))
        trend = [f"{b * 30}': {statistics.mode([p for p, _ in bk[b]])}% "
                 f"{statistics.median([v for _, v in bk[b]]):.2f}V" for b in sorted(bk)]
        print("    RD per 30 min (mode %, median V): " + ", ".join(trend))

    # time per gear
    if ge:
        ts = [e["timestamp"] for e in ge]
        cnt = collections.Counter()
        for r in rec:
            i = bisect.bisect_right(ts, r["timestamp"]) - 1
            if i >= 0:
                cnt[ge[i]["rear_gear_num"]] += 1
        tot = sum(cnt.values()) or 1
        print("  time per gear %: " + " ".join(f"{k}:{100 * v / tot:.0f}" for k, v in sorted(cnt.items())))

    # pauses
    starts = [e["timestamp"] for e in ev if e.get("event") == "timer" and e.get("event_type") == "start"]
    stops = [e["timestamp"] for e in ev if e.get("event") == "timer" and e.get("event_type") == "stop_all"]
    pauses = []
    for s in stops:
        nxt = [t for t in starts if t > s]
        if nxt:
            pauses.append(f"{s.time()} {int((nxt[0] - s).total_seconds())}s")
    print(f"  pauses: {pauses or 'none'}")

    # Karoo battery
    k = [d for d in dev if d.get("manufacturer") == "hammerhead" and d.get("charge") is not None]
    if len(k) >= 2:
        h = (k[-1]["timestamp"] - k[0]["timestamp"]).total_seconds() / 3600
        print(f"  Karoo battery: {k[0]['charge']}% -> {k[-1]['charge']}% in {h:.2f} h "
              f"= {(k[0]['charge'] - k[-1]['charge']) / h:.1f} %/h")
    print()


if __name__ == "__main__":
    if len(sys.argv) < 2:
        sys.exit(__doc__)
    for p in sys.argv[1:]:
        report(p)
