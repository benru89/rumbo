#!/usr/bin/env python3
"""
Push a run recorded by Rumbo to Strava, without a Strava API key.

    watch GPX  ->  TCX  ->  Garmin Connect  ->  (Garmin's own integration)  ->  Strava

Strava now gates its upload API behind a paid tier, and returns
403 Application/Status/Inactive to everyone else. Garmin Connect accepts activity
files for free and, once you've linked Strava in Garmin's account settings, forwards
new activities to Strava automatically. So Garmin does the part Strava charges for.

Why TCX rather than uploading the GPX as-is: in GPX, heart rate lives in the Garmin
TrackPointExtension namespace, and Garmin Connect's importer frequently drops it. In
TCX, HeartRateBpm is a first-class schema element and survives reliably.

Caveat worth knowing: garminconnect talks to Garmin's *private* web endpoints, not a
public developer API. It works well and is widely used, but Garmin can change it
without notice. Nothing here is officially supported.
"""

import argparse
import json
import math
import os
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

TOKEN_DIR = Path.home() / ".config" / "gnss-diag" / "garmin-tokens"
CRED_FILE = Path.home() / ".config" / "gnss-diag" / "garmin.json"

TRKPT = re.compile(r'<trkpt lat="([-\d.]+)" lon="([-\d.]+)"')
ELE = re.compile(r"<ele>([-\d.]+)</ele>")
TIME = re.compile(r"<time>([^<]+)</time>")
HR = re.compile(r"<gpxtpx:hr>(\d+)</gpxtpx:hr>")


# ----------------------------------------------------------------- GPX -> TCX

def parse_gpx(path):
    points = []
    for line in Path(path).read_text().splitlines():
        m = TRKPT.search(line)
        if not m:
            continue
        t = TIME.search(line)
        e = ELE.search(line)
        h = HR.search(line)
        points.append({
            "lat": float(m.group(1)),
            "lon": float(m.group(2)),
            "time": t.group(1) if t else None,
            "ele": float(e.group(1)) if e else None,
            "hr": int(h.group(1)) if h else None,
        })
    return points


def haversine(a, b):
    r = 6371000.0
    dlat = math.radians(b["lat"] - a["lat"])
    dlon = math.radians(b["lon"] - a["lon"])
    h = (math.sin(dlat / 2) ** 2
         + math.cos(math.radians(a["lat"])) * math.cos(math.radians(b["lat"]))
         * math.sin(dlon / 2) ** 2)
    return 2 * r * math.atan2(math.sqrt(h), math.sqrt(1 - h))


def to_tcx(points, out_path, sport="Running"):
    if not points:
        raise SystemExit("no track points in that file")

    distance = 0.0
    cumulative = [0.0]
    for i in range(1, len(points)):
        distance += haversine(points[i - 1], points[i])
        cumulative.append(distance)

    start = points[0]["time"]
    end = points[-1]["time"]
    seconds = 0
    if start and end:
        fmt = "%Y-%m-%dT%H:%M:%SZ"
        seconds = int((datetime.strptime(end, fmt) - datetime.strptime(start, fmt)).total_seconds())

    hrs = [p["hr"] for p in points if p["hr"]]

    out = []
    out.append('<?xml version="1.0" encoding="UTF-8"?>')
    out.append(
        '<TrainingCenterDatabase '
        'xmlns="http://www.garmin.com/xmlschemas/TrainingCenterDatabase/v2" '
        'xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" '
        'xsi:schemaLocation="http://www.garmin.com/xmlschemas/TrainingCenterDatabase/v2 '
        'http://www.garmin.com/xmlschemas/TrainingCenterDatabasev2.xsd">'
    )
    out.append(" <Activities>")
    out.append(f'  <Activity Sport="{sport}">')
    out.append(f"   <Id>{start}</Id>")
    out.append(f'   <Lap StartTime="{start}">')
    out.append(f"    <TotalTimeSeconds>{seconds}</TotalTimeSeconds>")
    out.append(f"    <DistanceMeters>{distance:.1f}</DistanceMeters>")
    if hrs:
        out.append("    <AverageHeartRateBpm><Value>"
                   f"{round(sum(hrs) / len(hrs))}</Value></AverageHeartRateBpm>")
        out.append(f"    <MaximumHeartRateBpm><Value>{max(hrs)}</Value></MaximumHeartRateBpm>")
    out.append("    <Intensity>Active</Intensity>")
    out.append("    <TriggerMethod>Manual</TriggerMethod>")
    out.append("    <Track>")
    for i, p in enumerate(points):
        out.append("     <Trackpoint>")
        if p["time"]:
            out.append(f"      <Time>{p['time']}</Time>")
        out.append("      <Position>")
        out.append(f"       <LatitudeDegrees>{p['lat']:.7f}</LatitudeDegrees>")
        out.append(f"       <LongitudeDegrees>{p['lon']:.7f}</LongitudeDegrees>")
        out.append("      </Position>")
        if p["ele"] is not None:
            out.append(f"      <AltitudeMeters>{p['ele']:.1f}</AltitudeMeters>")
        out.append(f"      <DistanceMeters>{cumulative[i]:.1f}</DistanceMeters>")
        # Schema order matters: Time, Position, Altitude, Distance, HeartRateBpm.
        if p["hr"]:
            out.append(f"      <HeartRateBpm><Value>{p['hr']}</Value></HeartRateBpm>")
        out.append("     </Trackpoint>")
    out.append("    </Track>")
    out.append("   </Lap>")
    out.append("  </Activity>")
    out.append(" </Activities>")
    out.append("</TrainingCenterDatabase>")

    Path(out_path).write_text("\n".join(out) + "\n")
    return {"points": len(points), "distance": distance, "seconds": seconds,
            "hr_points": len(hrs)}


# ----------------------------------------------------------------- GPX -> FIT

def to_fit(points, out_path, sport="Running"):
    """
    Write a real Garmin FIT activity file.

    FIT is Garmin's native format, so Garmin Connect ingests it without reinterpreting
    anything — which is why it's the default here. A FIT activity needs more than the
    track: Connect wants file_id, then records, then a lap, a session and an activity
    message, and it will reject or mis-file the upload if the session summary is missing.
    """
    from fit_tool.fit_file_builder import FitFileBuilder
    from fit_tool.profile.messages.activity_message import ActivityMessage
    from fit_tool.profile.messages.file_id_message import FileIdMessage
    from fit_tool.profile.messages.lap_message import LapMessage
    from fit_tool.profile.messages.record_message import RecordMessage
    from fit_tool.profile.messages.session_message import SessionMessage
    from fit_tool.profile.profile_type import (
        Activity, Event, EventType, FileType, Manufacturer, Sport,
    )

    if not points:
        raise SystemExit("no track points in that file")

    sport_enum = {
        "running": Sport.RUNNING,
        "biking": Sport.CYCLING,
        "cycling": Sport.CYCLING,
        "walking": Sport.WALKING,
        "hiking": Sport.HIKING,
    }.get(sport.lower(), Sport.RUNNING)

    def ms(iso):
        return int(datetime.strptime(iso, "%Y-%m-%dT%H:%M:%SZ")
                   .replace(tzinfo=timezone.utc).timestamp() * 1000)

    times = [ms(p["time"]) for p in points if p["time"]]
    if not times:
        raise SystemExit("track has no timestamps — FIT needs them, try --format tcx")
    start_ms, end_ms = times[0], times[-1]

    builder = FitFileBuilder(auto_define=True, min_string_size=50)

    fid = FileIdMessage()
    fid.type = FileType.ACTIVITY
    fid.manufacturer = Manufacturer.DEVELOPMENT.value
    fid.product = 0
    fid.serial_number = 0x12345678
    fid.time_created = start_ms
    builder.add(fid)

    distance = 0.0
    hrs = []
    prev = None
    prev_ms = None
    for p in points:
        if not p["time"]:
            continue
        t = ms(p["time"])
        if prev is not None:
            distance += haversine(prev, p)

        rec = RecordMessage()
        rec.timestamp = t
        rec.position_lat = p["lat"]
        rec.position_long = p["lon"]
        if p["ele"] is not None:
            rec.altitude = p["ele"]
        if p["hr"]:
            rec.heart_rate = p["hr"]
            hrs.append(p["hr"])
        rec.distance = distance
        # Speed isn't in the GPX, so derive it from consecutive fixes; Connect shows
        # a flat pace trace without it.
        if prev is not None and prev_ms is not None and t > prev_ms:
            rec.speed = haversine(prev, p) / ((t - prev_ms) / 1000.0)
        builder.add(rec)
        prev, prev_ms = p, t

    elapsed = (end_ms - start_ms) / 1000.0

    lap = LapMessage()
    lap.message_index = 0
    lap.timestamp = end_ms
    lap.start_time = start_ms
    lap.total_elapsed_time = elapsed
    lap.total_timer_time = elapsed
    lap.total_distance = distance
    lap.event = Event.LAP
    lap.event_type = EventType.STOP
    builder.add(lap)

    session = SessionMessage()
    session.message_index = 0
    session.timestamp = end_ms
    session.start_time = start_ms
    session.total_elapsed_time = elapsed
    session.total_timer_time = elapsed
    session.total_distance = distance
    session.sport = sport_enum
    session.first_lap_index = 0
    session.num_laps = 1
    if hrs:
        session.avg_heart_rate = round(sum(hrs) / len(hrs))
        session.max_heart_rate = max(hrs)
    session.event = Event.SESSION
    session.event_type = EventType.STOP
    builder.add(session)

    act = ActivityMessage()
    act.timestamp = end_ms
    act.total_timer_time = elapsed
    act.num_sessions = 1
    act.type = Activity.MANUAL
    act.event = Event.ACTIVITY
    act.event_type = EventType.STOP
    builder.add(act)

    builder.build().to_file(str(out_path))
    return {"points": len(times), "distance": distance,
            "seconds": int(elapsed), "hr_points": len(hrs)}


# ----------------------------------------------------------------- watch fetch

def fetch_latest_from_watch(host, dest_dir):
    """Grab the newest run straight off the companion server."""
    index = urllib.request.urlopen(f"http://{host}/", timeout=20).read().decode()
    names = re.findall(r'/gpx\?f=([^"]+\.gpx)', index)
    if not names:
        raise SystemExit(f"no runs listed at http://{host}/ "
                         "(is the companion server switched on?)")
    name = names[0]  # the index is newest-first
    data = urllib.request.urlopen(f"http://{host}/gpx?f={name}", timeout=60).read()
    dest = Path(dest_dir) / name
    dest.write_bytes(data)
    print(f"fetched {name} ({len(data) // 1024} kB) from the watch")
    return dest


# ----------------------------------------------------------------- garmin

def garmin_login():
    from garminconnect import Garmin

    TOKEN_DIR.parent.mkdir(parents=True, exist_ok=True)

    # Reuse saved tokens when we have them; they last far longer than a session.
    if TOKEN_DIR.exists():
        try:
            api = Garmin()
            api.login(str(TOKEN_DIR))
            return api
        except Exception as e:
            print(f"saved Garmin tokens unusable ({type(e).__name__}), logging in again")

    if CRED_FILE.exists():
        cfg = json.loads(CRED_FILE.read_text())
        email, password = cfg["email"], cfg["password"]
    else:
        import getpass
        email = input("Garmin Connect email: ").strip()
        password = getpass.getpass("Garmin Connect password: ")

    api = Garmin(email=email, password=password, prompt_mfa=lambda: input("MFA code: ").strip())
    api.login()
    api.garth.dump(str(TOKEN_DIR))
    print(f"Garmin tokens saved to {TOKEN_DIR}")
    return api


def main():
    ap = argparse.ArgumentParser(description="Upload a gnss-diag run to Strava via Garmin Connect")
    ap.add_argument("gpx", nargs="?", help="GPX file (omit with --latest)")
    ap.add_argument("--latest", metavar="HOST",
                    help="fetch the newest run from the watch, e.g. --latest 192.168.1.50:8080")
    ap.add_argument("--sport", default="Running", help="Running, Biking, Walking…")
    ap.add_argument("--format", choices=["fit", "tcx"], default="fit",
                    help="fit (Garmin native, default) or tcx")
    ap.add_argument("--keep-tcx", "--keep", action="store_true", dest="keep_tcx",
                    help="don't delete the converted file")
    ap.add_argument("--dry-run", action="store_true", help="convert only, don't upload")
    args = ap.parse_args()

    if args.latest:
        src = fetch_latest_from_watch(args.latest, Path.cwd())
    elif args.gpx:
        src = Path(args.gpx)
    else:
        ap.error("give a GPX file, or --latest to pull one off the watch")

    if not src.exists():
        raise SystemExit(f"{src}: no such file")

    out = src.with_suffix("." + args.format)
    points = parse_gpx(src)
    stats = (to_fit if args.format == "fit" else to_tcx)(points, out, sport=args.sport)
    print(f"converted -> {out.name}: {stats['points']} points, "
          f"{stats['distance'] / 1000:.2f} km, {stats['seconds'] // 60}:{stats['seconds'] % 60:02d}, "
          f"{stats['hr_points']} with heart rate")

    if stats["hr_points"] == 0:
        print("note: no heart rate in this file")

    if args.dry_run:
        print("dry run — not uploading")
        return

    api = garmin_login()
    print("uploading to Garmin Connect…")
    result = api.upload_activity(str(out))

    # The reply shape has changed across versions; report whatever identifies it.
    try:
        body = result.json() if hasattr(result, "json") else result
        print("Garmin replied:", json.dumps(body)[:400])
    except Exception:
        print("Garmin replied:", str(result)[:400])

    if not args.keep_tcx:
        out.unlink(missing_ok=True)

    print()
    print("Now check Garmin Connect. If Strava is linked there "
          "(Garmin Connect -> Settings -> Connected Apps -> Strava),")
    print("the activity forwards to Strava on its own within a few minutes.")


if __name__ == "__main__":
    main()
