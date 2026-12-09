#!/usr/bin/env python3
"""Save the full video list of every performer and studio whose page is in web/.

Usage: python3 scripts/fetch_lists.py [web_dir] [--max-pages N] [--wait SECONDS] [--only pornstar|porn-maker]

On the live site, a performer's or studio's videos are loaded by JavaScript after the page opens,
so the saved HTML pages have no video list. This script fetches those lists from the same JSON
address the page uses (/pornstar/<slug>/videos/best/<page>, 50 videos per page) and saves each
page unchanged as web/_lists/<pornstar|porn-maker>/<slug>/<page>.json. scripts/build_db.py reads them.

Resumable: pages already saved are skipped, so it can be stopped and re-run at any time.
It waits --wait seconds (default 2) between requests, like the wget command that saved the pages.
"""
import argparse
import json
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SITE = "https://www.xnxx.com"
UA = "Mozilla/5.0 (X11; Linux x86_64) Gecko/20100101 Firefox/140.0"
KINDS = ("pornstar", "porn-maker")


def slugs(web, kind):
    """Performer or studio slugs with a saved page: web/pornstar/<slug> (a file, or a folder)."""
    d = web / kind
    return sorted(p.name for p in d.iterdir() if not p.name.startswith(".")) if d.is_dir() else []


def get_json(url, attempts=4):
    """Return (status, parsed JSON or None)."""
    status = 0
    for attempt in range(attempts):
        try:
            req = urllib.request.Request(url, headers={
                "User-Agent": UA, "Accept": "application/json", "X-Requested-With": "XMLHttpRequest"})
            with urllib.request.urlopen(req, timeout=30) as r:
                return r.status, json.loads(r.read().decode("utf-8", "replace"))
        except urllib.error.HTTPError as e:
            status = e.code
            if e.code in (400, 403, 404, 410):
                return status, None               # permanent: no point retrying
        except (urllib.error.URLError, TimeoutError, ConnectionError, OSError, json.JSONDecodeError):
            status = 0
        time.sleep(10 * (attempt + 1))            # back off: errors here are usually rate limits
    return status, None


def is_last(page_no, data):
    videos = data.get("videos") or []
    per = data.get("nb_per_page") or 50
    total = data.get("nb_videos") or 0
    return len(videos) < per or (page_no + 1) * per >= total


def save(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(".part")
    tmp.write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")
    tmp.replace(path)


def main():
    sys.stdout.reconfigure(errors="replace")
    ap = argparse.ArgumentParser()
    ap.add_argument("web", nargs="?", default=str(ROOT / "web"))
    ap.add_argument("--max-pages", type=int, default=0,
                    help="most list pages (of 50 videos) per performer or studio; 0 = all")
    ap.add_argument("--wait", type=float, default=2.0, help="seconds between requests (default 2)")
    ap.add_argument("--only", choices=KINDS, help="only performers (pornstar) or only studios (porn-maker)")
    args = ap.parse_args()
    web = Path(args.web)
    out = web / "_lists"

    todo = [(k, s) for k in KINDS if args.only in (None, k) for s in slugs(web, k)]
    if not todo:
        sys.exit(f"No saved performer or studio pages in {web}/pornstar or {web}/porn-maker.")
    print(f"{len(todo)} performers and studios; saving their video lists into {out}")
    fetched = failed = 0
    try:
        for i, (kind, slug) in enumerate(todo, 1):
            folder = out / kind / slug
            page = 0
            while not args.max_pages or page < args.max_pages:
                path = folder / f"{page}.json"
                if path.exists():
                    data = json.loads(path.read_text(encoding="utf-8"))
                    if is_last(page, data):
                        break
                    page += 1
                    continue
                time.sleep(args.wait)
                status, data = get_json(f"{SITE}/{kind}/{slug}/videos/best/{page}")
                if data is None:
                    if status in (403, 404, 410):    # gone: save an empty page so it isn't asked again
                        save(path, {"code": status, "videos": [], "nb_videos": 0})
                    else:
                        failed += 1
                        print(f"  {kind}/{slug} page {page}: failed (HTTP {status}); re-run to retry")
                    break
                save(path, data)
                fetched += 1
                if is_last(page, data):
                    break
                page += 1
            if i % 25 == 0 or i == len(todo):
                print(f"  {i}/{len(todo)} done, {fetched} pages fetched this run", flush=True)
    except KeyboardInterrupt:
        print("\nStopped. Run again to carry on; saved pages are kept.")
        sys.exit(1)
    print(f"Fetched {fetched} list pages." + (f" {failed} failed; run again to retry them." if failed else ""))


if __name__ == "__main__":
    main()
