#!/usr/bin/env python3
"""
One-time Garmin Connect login, run on the PC.

Kept as its own file rather than a heredoc on purpose: piping a program into `python -`
makes stdin the program text, so input() hits EOF and the login dies before it can ask
anything.

Writes garmin-watch.json — the three OAuth2 fields the watch needs to upload by itself.
"""

import getpass
import sys
from pathlib import Path

from garminconnect import Garmin


def main():
    store = Path(sys.argv[1]).expanduser()
    out = Path(sys.argv[2]) if len(sys.argv) > 2 else Path("garmin-watch.json")

    api = None
    if store.exists():
        try:
            api = Garmin()
            api.login(str(store))
            print("reused saved tokens")
        except Exception as e:
            print(f"saved tokens unusable ({type(e).__name__}: {e}) — logging in again")
            api = None

    if api is None:
        email = input("Garmin Connect email: ").strip()
        password = getpass.getpass("Garmin Connect password: ")
        api = Garmin(
            email=email,
            password=password,
            prompt_mfa=lambda: input("MFA code: ").strip(),
        )
        api.login()
        api.client.dump(str(store))
        print(f"tokens saved to {store}")

    payload = api.client.dumps()
    out.write_text(payload)

    # Sanity-check what we're about to push; an empty field means a silent failure later.
    import json
    data = json.loads(payload)
    missing = [k for k in ("di_token", "di_refresh_token", "di_client_id") if not data.get(k)]
    if missing:
        raise SystemExit(f"login produced no {', '.join(missing)} — refusing to push a broken file")

    print(f"wrote {out} (di_token {len(data['di_token'])} chars)")


if __name__ == "__main__":
    main()
