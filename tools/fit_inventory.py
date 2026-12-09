"""List what the band's downloaded files contain.

Usage: python -I fit_inventory.py <folder of band files>

Decodes each file with Garmin's FIT SDK and prints, per file, its FIT file type and message
counts, then a summary per message type: count, files, time range and field names.
"""
import sys
from collections import defaultdict
from datetime import datetime
from pathlib import Path

from garmin_fit_sdk import Decoder, Stream


def times(msgs):
    """All timestamp-like datetimes in a list of messages."""
    out = []
    for m in msgs:
        for k, v in m.items():
            if isinstance(v, datetime) and "time" in str(k):
                out.append(v)
    return out


def main(folder):
    summary = defaultdict(lambda: {"count": 0, "files": set(), "fields": set(), "times": []})
    for path in sorted(Path(folder).iterdir()):
        stream = Stream.from_file(str(path))
        decoder = Decoder(stream)
        if not decoder.is_fit():
            print(f"{path.name}: not a FIT file ({path.stat().st_size} bytes)")
            continue
        messages, errors = decoder.read(convert_datetimes_to_dates=True)
        file_id = (messages.get("file_id_mesgs") or [{}])[0]
        counts = ", ".join(f"{k.removesuffix('_mesgs')}={len(v)}" for k, v in messages.items())
        err = f" ERRORS: {errors}" if errors else ""
        print(f"{path.name}: type={file_id.get('type')} product={file_id.get('garmin_product', file_id.get('product'))}: {counts}{err}")
        for k, v in messages.items():
            s = summary[k.removesuffix("_mesgs")]
            s["count"] += len(v)
            s["files"].add(str(file_id.get("type")))
            for m in v:
                s["fields"].update(str(f) for f in m.keys())
            s["times"].extend(times(v))

    print("\n=== Summary per message type ===")
    for name, s in sorted(summary.items(), key=lambda kv: -kv[1]["count"]):
        span = ""
        if s["times"]:
            span = f" {min(s['times']):%Y-%m-%d} .. {max(s['times']):%Y-%m-%d}"
        print(f"\n{name}: {s['count']} messages in file types {sorted(s['files'])}{span}")
        print("  fields: " + ", ".join(sorted(s["fields"])))


if __name__ == "__main__":
    main(sys.argv[1])
