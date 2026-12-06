#!/usr/bin/env python3
"""Download every video and performer thumbnail into the `thumbnails` table of data/adu.db.

Usage: python3 scripts/fetch_thumbnails.py [db_path] [--workers N] [--retry-failed]

Resumable: images already stored are skipped, so it can be stopped and re-run at any time.
Failed downloads are recorded with their HTTP status; pass --retry-failed to try them again.

Every image is stored at one size, THUMB_W x THUMB_H (16:9) JPEG, to keep the database small:
wider images are centre-cropped, taller ones (portrait performer photos) keep the top part.
Images already stored at another size are converted at the start of each run.
"""
import argparse
import io
import sqlite3
import sys
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor, as_completed
from datetime import datetime, timezone
from pathlib import Path

from PIL import Image

ROOT = Path(__file__).resolve().parent.parent
UA = "Mozilla/5.0 (X11; Linux x86_64) Gecko/20100101 Firefox/140.0"
# Some listing pages leave the frame number as a placeholder the site fills in with JS.
# Every video has frames 1..30; prefer a mid-video frame.
PLACEHOLDER = "THUMBNUM"
PLACEHOLDER_TRIES = ("15", "1")
THUMB_W, THUMB_H, JPEG_QUALITY = 320, 180, 75

SCHEMA = """
CREATE TABLE IF NOT EXISTS thumbnails (
    kind         TEXT NOT NULL,     -- 'video' (key = videos.eid) or 'performer' (key = performers.slug)
    key          TEXT NOT NULL,
    url          TEXT,              -- URL actually fetched
    image        BLOB,              -- NULL if the download failed
    content_type TEXT,
    status       INTEGER,           -- HTTP status, or 0 for network error
    fetched_at   TEXT,
    PRIMARY KEY (kind, key)
);
"""


def normalize(data):
    """Return the image as a THUMB_W x THUMB_H JPEG, or the original bytes if it can't be decoded."""
    try:
        im = Image.open(io.BytesIO(data))
        im = im.convert("RGB")
    except Exception:
        return data
    w, h = im.size
    target = THUMB_W / THUMB_H
    if w / h > target:                       # too wide: crop the sides evenly
        nw = round(h * target)
        im = im.crop(((w - nw) // 2, 0, (w - nw) // 2 + nw, h))
    else:                                    # too tall: keep the top, where faces usually are
        im = im.crop((0, 0, w, round(w / target)))
    im = im.resize((THUMB_W, THUMB_H), Image.LANCZOS)
    out = io.BytesIO()
    im.save(out, "JPEG", quality=JPEG_QUALITY, optimize=True, progressive=True)
    return out.getvalue()


def is_normalized(data):
    try:
        im = Image.open(io.BytesIO(data))      # reads the header only
        return im.size == (THUMB_W, THUMB_H) and im.format == "JPEG"
    except Exception:
        return True                              # undecodable: leave as is


def normalize_existing(conn):
    """Convert stored images that are not yet at the standard size. Returns (count, bytes saved)."""
    n = saved = 0
    rows = conn.execute("SELECT rowid, image FROM thumbnails WHERE image IS NOT NULL")
    batch = []
    for rowid, data in rows:
        if is_normalized(data):
            continue
        new = normalize(data)
        batch.append((new, rowid))
        n += 1
        saved += len(data) - len(new)
    for i in range(0, len(batch), 1000):
        conn.executemany("UPDATE thumbnails SET image=?, content_type='image/jpeg' WHERE rowid=?",
                         batch[i:i + 1000])
    conn.commit()
    return n, saved


def fetch(url, attempts=3):
    """Return (status, content_type, bytes, url)."""
    candidates = ([url.replace(PLACEHOLDER, n) for n in PLACEHOLDER_TRIES]
                  if PLACEHOLDER in url else [url])
    status, ctype = 0, None
    for cand in candidates:
        for attempt in range(attempts):
            try:
                req = urllib.request.Request(cand, headers={"User-Agent": UA})
                with urllib.request.urlopen(req, timeout=20) as r:
                    data = r.read()
                    ctype = r.headers.get("Content-Type")
                    if ctype and ctype.startswith("image/") and data:
                        return r.status, "image/jpeg", normalize(data), cand
                    status = r.status
                    break                     # got a non-image answer; try next candidate
            except urllib.error.HTTPError as e:
                status = e.code
                if e.code in (404, 410, 403):
                    break                     # permanent: no point retrying this URL
            except (urllib.error.URLError, TimeoutError, ConnectionError, OSError):
                status = 0
            time.sleep(1.5 * (attempt + 1))  # back off before retrying
    return status, ctype, None, candidates[-1]


def main():
    sys.stdout.reconfigure(errors="replace")   # names the Windows console can't show become '?'
    ap = argparse.ArgumentParser()
    ap.add_argument("db", nargs="?", default=str(ROOT / "data" / "adu.db"))
    ap.add_argument("--workers", type=int, default=8)
    ap.add_argument("--retry-failed", action="store_true")
    args = ap.parse_args()

    conn = sqlite3.connect(args.db)
    conn.execute("PRAGMA journal_mode=WAL")    # lets the viewer read while this writes
    conn.executescript(SCHEMA)
    n, saved = normalize_existing(conn)
    if n:
        print(f"Resized {n:,} stored thumbnails to {THUMB_W}x{THUMB_H} "
              f"({saved / 1e6:.1f} MB smaller).", flush=True)
    skip = "image IS NOT NULL" if args.retry_failed else "1"
    todo = conn.execute(f"""
        SELECT 'video', eid, thumbnail_url FROM videos v
         WHERE thumbnail_url IS NOT NULL
           AND NOT EXISTS (SELECT 1 FROM thumbnails t WHERE t.kind='video' AND t.key=v.eid AND {skip})
        UNION ALL
        SELECT 'performer', slug, thumbnail_url FROM performers p
         WHERE thumbnail_url IS NOT NULL
           AND NOT EXISTS (SELECT 1 FROM thumbnails t WHERE t.kind='performer' AND t.key=p.slug AND {skip})
    """).fetchall()
    total = len(todo)
    if not total:
        print("Nothing to download: all thumbnails are already stored.")
        if n:
            vacuum(conn)
        return
    print(f"Downloading {total:,} thumbnails with {args.workers} workers...", flush=True)

    done = ok = failed = nbytes = 0
    start = time.time()
    with ThreadPoolExecutor(args.workers) as pool:
        futures = {pool.submit(fetch, url): (kind, key) for kind, key, url in todo}
        for fut in as_completed(futures):
            kind, key = futures[fut]
            status, ctype, data, used = fut.result()
            conn.execute("INSERT OR REPLACE INTO thumbnails VALUES (?,?,?,?,?,?,?)",
                         (kind, key, used, data, ctype, status,
                          datetime.now(timezone.utc).isoformat(timespec="seconds")))
            done += 1
            if data:
                ok += 1
                nbytes += len(data)
            else:
                failed += 1
            if done % 250 == 0 or done == total:
                conn.commit()
                rate = done / max(time.time() - start, 0.001)
                eta = (total - done) / rate
                print(f"  {done:>6,}/{total:,}  ok {ok:,}  failed {failed:,}  "
                      f"{nbytes / 1e6:6.1f} MB  {rate:5.1f}/s  eta {eta / 60:4.1f} min", flush=True)
    conn.commit()

    print("\nStored thumbnails:")
    for kind, n, have, mb in conn.execute(
            "SELECT kind, count(*), count(image), round(sum(length(image))/1e6,1) FROM thumbnails GROUP BY kind"):
        print(f"  {kind:10} {have:>6,} of {n:,} downloaded  ({mb} MB)")
    fails = conn.execute("SELECT status, count(*) FROM thumbnails WHERE image IS NULL GROUP BY status").fetchall()
    if fails:
        print("Failures by HTTP status (0 = network error): "
              + ", ".join(f"{s}: {n}" for s, n in fails))
        print("Re-run with --retry-failed to try those again.")
    vacuum(conn)
    conn.close()


def vacuum(conn):
    """Give space freed by resized images back to the filesystem."""
    print("Compacting the database...", flush=True)
    conn.commit()
    conn.execute("VACUUM")


if __name__ == "__main__":
    sys.exit(main())
