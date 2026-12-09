#!/usr/bin/env python3
"""Build a SQLite database from the saved site pages in web/, plus the performer and studio
video lists that scripts/fetch_lists.py saves in web/_lists/.

Usage: python3 scripts/build_db.py [web_dir] [db_path]
The source HTML is only read, never modified. The DB is rebuilt from scratch each run.
"""
import html
import json
import re
import sqlite3
import sys
from pathlib import Path

from bs4 import BeautifulSoup

ROOT = Path(__file__).resolve().parent.parent
WEB = Path(sys.argv[1]) if len(sys.argv) > 1 else ROOT / "web"
DB = Path(sys.argv[2]) if len(sys.argv) > 2 else ROOT / "data" / "adu.db"

SCHEMA = """
CREATE TABLE videos (
    eid            TEXT PRIMARY KEY,      -- short id used in URLs (video-<eid>/...)
    numeric_id     INTEGER,
    title          TEXT,
    url_path       TEXT,
    duration_sec   INTEGER,
    resolution     TEXT,
    views          INTEGER,
    rating_pct     REAL,
    votes_up       INTEGER,
    votes_down     INTEGER,
    comments       INTEGER,
    upload_date    TEXT,
    thumbnail_url  TEXT,
    studio_slug    TEXT REFERENCES studios(slug),
    has_detail_page INTEGER NOT NULL DEFAULT 0,
    local_file     TEXT                    -- saved detail page, if any
);
CREATE TABLE performers (
    slug        TEXT PRIMARY KEY,
    name        TEXT,
    total_views INTEGER,                   -- from their profile page, if saved
    site_video_count INTEGER,              -- from the performer directory
    directory_rank INTEGER,                -- position in the performer directory
    thumbnail_url TEXT,
    local_file  TEXT,
    gender      TEXT,                      -- Female / Male / Trans / Unknown (see gender_basis)
    gender_basis TEXT,                     -- 'site', 'videos', 'first name', 'co-stars' or 'set by you'
    site_sex    TEXT,                      -- as their profile page gives it: Woman, Man, Lesbian woman, ...
    site_main_cat TEXT                     -- their profile's main category: straight, gay, shemale
);
CREATE TABLE studios (
    slug       TEXT PRIMARY KEY,
    name       TEXT,
    local_file TEXT
);
CREATE TABLE tags (
    slug        TEXT PRIMARY KEY,
    name        TEXT,
    site_count  INTEGER                    -- count shown in the site's tag index
);
CREATE TABLE video_tags (
    eid  TEXT REFERENCES videos(eid),
    tag  TEXT REFERENCES tags(slug),
    PRIMARY KEY (eid, tag)
);
CREATE TABLE video_performers (
    eid       TEXT REFERENCES videos(eid),
    performer TEXT REFERENCES performers(slug),
    source    TEXT NOT NULL DEFAULT 'video page',  -- 'video page' / 'directory' / 'profile list' (site's own data) or 'title' (name found in title)
    PRIMARY KEY (eid, performer)
);
CREATE TABLE appearances (
    eid         TEXT REFERENCES videos(eid),
    page_kind   TEXT,    -- search, pornstar, porn-maker, hits, best, home, ...
    page_key    TEXT,    -- e.g. the search term, performer slug, page number
    position    INTEGER, -- 1-based order on that page
    local_file  TEXT,
    PRIMARY KEY (eid, local_file)
);
CREATE TABLE categories (
    slug  TEXT PRIMARY KEY,
    name  TEXT,
    grp   TEXT                             -- 'Orientation' or 'Content'
);
CREATE TABLE video_categories (            -- from the video's tags, the search pages it is on, and its title
    eid      TEXT REFERENCES videos(eid),
    category TEXT REFERENCES categories(slug),
    PRIMARY KEY (eid, category)
);
CREATE TABLE performer_categories (
    performer TEXT REFERENCES performers(slug),
    category  TEXT REFERENCES categories(slug),
    videos    INTEGER,                     -- how many of the performer's videos are in the category
    share     REAL,                        -- that count / all of the performer's videos
    PRIMARY KEY (performer, category)
);
CREATE TABLE IF NOT EXISTS performer_overrides (   -- your own corrections, kept across rebuilds
    slug   TEXT PRIMARY KEY,
    gender TEXT
);
CREATE INDEX idx_vt_tag ON video_tags(tag);
CREATE INDEX idx_pc_cat ON performer_categories(category);
CREATE INDEX idx_vp_perf ON video_performers(performer);
CREATE INDEX idx_app_kind ON appearances(page_kind, page_key);
CREATE VIEW video_overview AS
SELECT v.eid, v.title, v.duration_sec, v.resolution, v.views, v.rating_pct,
       v.upload_date, s.name AS studio,
       (SELECT group_concat(p.name, ', ') FROM video_performers vp
          JOIN performers p ON p.slug = vp.performer WHERE vp.eid = v.eid) AS performers,
       (SELECT group_concat(vt.tag, ', ') FROM video_tags vt WHERE vt.eid = v.eid) AS tags,
       (SELECT count(*) FROM appearances a WHERE a.eid = v.eid) AS times_listed
FROM videos v LEFT JOIN studios s ON s.slug = v.studio_slug;
"""


# Category -> regex matched against tags, search terms and titles (words separated by - + _ or spaces).
# 'straight' is not matched: it is every video that is not gay, lesbian or trans.
CATEGORIES = [
    ("Orientation", "straight", "Straight", None),
    ("Orientation", "gay", "Gay", r"gay\w*|twinks?|male on male|homo"),
    ("Orientation", "lesbian", "Lesbian", r"lesbians?|lesbo\w*|girl on girl"),
    ("Orientation", "bisexual", "Bisexual", r"bi ?sex\w*"),
    ("Orientation", "trans", "Trans", r"trans|transsexual\w*|transgender|transexual|shemales?|tranny|ladyboys?|tgirls?"),
    ("Content", "anal", "Anal", r"anal\w*|ass ?fuck\w*|butt ?fuck\w*|anus"),
    ("Content", "blowjob", "Blowjob", r"blow ?jobs?|bj|deep ?throat\w*|sucking|sucks?"),
    ("Content", "threesome", "Threesome", r"threesomes?|3some|ffm|mmf|3 on 1|4some|foursome"),
    ("Content", "group", "Group / orgy", r"orgy|orgies|group|gangbang\w*|gang bang"),
    ("Content", "interracial", "Interracial", r"interracial|bbc|ir"),
    ("Content", "milf", "MILF", r"milfs?|cougars?|step ?moms?|mature"),
    ("Content", "teen", "Teen (18+)", r"teens?|18 ?yo|18 year old|18yearsold|barely legal"),
    ("Content", "amateur", "Amateur", r"amateur\w*|amatuer|homemade"),
    ("Content", "bdsm", "BDSM", r"bdsm|bondage|domination|femdom|maledom|submissive|slave|spanking"),
    ("Content", "creampie", "Creampie", r"creampies?"),
    ("Content", "pov", "POV", r"pov"),
    ("Content", "big-tits", "Big tits", r"big ?(tits|boobs|breasts?)|busty"),
    ("Content", "big-ass", "Big ass", r"big ?(ass|butt|booty)|pawg"),
    ("Content", "big-dick", "Big dick", r"big ?(dick|cock)"),
    ("Content", "solo", "Solo", r"solo|masturbat\w*"),
    ("Content", "squirt", "Squirting", r"squirt\w*"),
    ("Content", "cumshot", "Cumshot / facial", r"cum ?shots?|facials?|cum in mouth"),
    ("Content", "step-family", "Step family", r"step ?(mom|mother|moms|sis|sister|sisters|dad|daddy|bro|brother|son|daughter|aunt|family|fantasy)|familial relations|taboo|family"),
    ("Content", "ebony", "Ebony", r"ebony|black woman"),
    ("Content", "asian", "Asian", r"asian\w*|japanese|chinese|korean|thai"),
    ("Content", "latina", "Latina", r"latinas?"),
    ("Content", "hardcore", "Hardcore / rough", r"hardcore|rough"),
]
NOT_STRAIGHT = ("gay", "lesbian", "trans")


def parse_count(text):
    """'4.8M' -> 4800000, '173,533' -> 173533."""
    if not text:
        return None
    t = text.strip().replace(",", "")
    m = re.match(r"([\d.]+)\s*([kKmMbB]?)", t)
    if not m:
        return None
    mult = {"": 1, "k": 1e3, "m": 1e6, "b": 1e9}[m.group(2).lower()]
    return int(float(m.group(1)) * mult)


def parse_short_duration(text):
    """'1h 5min' / '10min' / '45sec' -> seconds."""
    total, found = 0, False
    for num, unit in re.findall(r"(\d+)\s*(h|min|sec)", text or ""):
        total += int(num) * {"h": 3600, "min": 60, "sec": 1}[unit]
        found = True
    return total if found else None


def parse_iso_duration(text):
    m = re.match(r"PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?", text or "")
    if not m:
        return None
    h, mi, s = (int(x or 0) for x in m.groups())
    return h * 3600 + mi * 60 + s


class Builder:
    def __init__(self, conn):
        self.c = conn
        self.dir_links = []        # (performer slug, numeric video id) from the performer directory

    def link_performers_from_directory(self):
        """The directory lists ids of each performer's top videos; link those we have."""
        by_id = dict(self.c.execute("SELECT numeric_id, eid FROM videos WHERE numeric_id IS NOT NULL"))
        n = 0
        for slug, vid in self.dir_links:
            if vid in by_id:
                n += self.c.execute("INSERT OR IGNORE INTO video_performers VALUES (?,?,'directory')",
                                    (by_id[vid], slug)).rowcount
        return n

    def derive_categories(self):
        """Fill video_categories, performer_categories and performers.gender."""
        c = self.c
        c.executemany("INSERT INTO categories VALUES (?,?,?)", [(s, n, g) for g, s, n, _ in CATEGORIES])
        rx = [(slug, re.compile(r"(?<![a-z0-9])(?:" + pat + r")(?![a-z0-9])"))
              for _, slug, _, pat in CATEGORIES if pat]

        def norm(t):
            t = re.sub(r"^\d+(-\d+)?min\+?/", "", t or "")      # '10-20min/milf' -> 'milf'
            t = t.split("?")[0]
            return re.sub(r"[-+_/.,!:;()\[\]|]+", " ", t.lower())

        cache = {}
        def cats(text):
            if text not in cache:
                n = norm(text)
                cache[text] = [slug for slug, r in rx if r.search(n)]
            return cache[text]

        found = {}
        for eid, term in c.execute("SELECT DISTINCT eid, page_key FROM appearances WHERE page_kind='search'"):
            found.setdefault(eid, set()).update(cats(term))
        for eid, tag in c.execute("SELECT eid, tag FROM video_tags"):
            found.setdefault(eid, set()).update(cats(tag))
        for eid, title in c.execute("SELECT eid, title FROM videos"):
            s = found.setdefault(eid, set())
            s.update(slug for slug, r in rx if r.search(norm(title)))
            if not s.intersection(NOT_STRAIGHT):
                s.add("straight")
        c.executemany("INSERT INTO video_categories VALUES (?,?)",
                      [(e, cat) for e, cs in found.items() for cat in cs])
        c.execute("""
            INSERT INTO performer_categories
            SELECT vp.performer, vc.category, count(*), 1.0 * count(*) / t.n
              FROM video_performers vp
              JOIN video_categories vc ON vc.eid = vp.eid
              JOIN (SELECT performer, count(*) n FROM video_performers GROUP BY performer) t
                ON t.performer = vp.performer
             GROUP BY vp.performer, vc.category""")

        self.derive_gender()
        return len(found)

    def derive_gender(self):
        """performers.gender: from their profile page on the site, else from videos (mostly
        gay/trans/lesbian), else the first name, else who they appear with; a manual choice in
        performer_overrides always wins."""
        c = self.c
        try:
            import gender_guesser.detector as gg
            guess = gg.Detector(case_sensitive=False).get_gender
        except ImportError:
            print("  (pip install gender-guesser to guess gender from first names)")
            guess = lambda name: "unknown"
        share = {}
        for p, cat, sh in c.execute("SELECT performer, category, share FROM performer_categories"):
            share.setdefault(p, {})[cat] = sh
        rows = []
        site_sex = {"woman": "Female", "lesbian woman": "Female", "man": "Male", "gay man": "Male"}
        for slug, name, sex, main_cat in c.execute(
                "SELECT slug, name, site_sex, site_main_cat FROM performers").fetchall():
            sh = share.get(slug, {})
            g = guess((name or "").split()[0]) if name else "unknown"
            if main_cat in ("shemale", "trans") or (sex or "").lower() in ("trans", "shemale", "transgender"):
                rows.append(("Trans", "site", slug))
            elif (sex or "").lower() in site_sex:
                rows.append((site_sex[sex.lower()], "site", slug))
            elif sh.get("trans", 0) >= 0.4:
                rows.append(("Trans", "videos", slug))
            elif sh.get("gay", 0) >= 0.5:
                rows.append(("Male", "videos", slug))
            elif g in ("female", "mostly_female"):
                rows.append(("Female", "first name", slug))
            elif g in ("male", "mostly_male"):
                rows.append(("Male", "first name", slug))
            elif sh.get("lesbian", 0) >= 0.3:
                rows.append(("Female", "videos", slug))
            else:
                rows.append(("Unknown", None, slug))
        c.executemany("UPDATE performers SET gender=?, gender_basis=? WHERE slug=?", rows)

        # Unknown: in straight scenes, someone who mostly appears with men is likely a woman and vice versa
        rows = []
        for slug, f, m in c.execute("""
                SELECT a.performer,
                       sum(o.gender='Female' AND o.gender_basis IN ('site', 'first name')),
                       sum(o.gender='Male' AND o.gender_basis IN ('site', 'first name'))
                  FROM performers p
                  JOIN video_performers a ON a.performer = p.slug
                  JOIN video_categories vc ON vc.eid = a.eid AND vc.category = 'straight'
                  JOIN video_performers b ON b.eid = a.eid AND b.performer <> a.performer
                  JOIN performers o ON o.slug = b.performer
                 -- only two-person scenes: lesbian, threesome and group scenes say nothing about gender
                  JOIN (SELECT eid FROM video_performers GROUP BY eid HAVING count(*) = 2) two ON two.eid = a.eid
                 WHERE p.gender = 'Unknown'
                   AND NOT EXISTS (SELECT 1 FROM video_categories x WHERE x.eid = a.eid
                                    AND x.category IN ('lesbian', 'threesome', 'group', 'gay', 'trans'))
                 GROUP BY a.performer""").fetchall():
            if m >= 2 and m >= 3 * f:
                rows.append(("Female", "co-stars", slug))
            elif f >= 2 and f >= 3 * m:
                rows.append(("Male", "co-stars", slug))
        c.executemany("UPDATE performers SET gender=?, gender_basis=? WHERE slug=?", rows)
        c.execute("""UPDATE performers SET gender = (SELECT o.gender FROM performer_overrides o
                                                     WHERE o.slug = performers.slug), gender_basis = 'set by you'
                     WHERE slug IN (SELECT slug FROM performer_overrides WHERE gender IS NOT NULL)""")

    # ---- upserts: keep existing non-null values, fill in blanks -------------
    def upsert(self, table, key_col, row, fill_blanks_only=False):
        """Insert, or update an existing row. New non-null values win, unless fill_blanks_only:
        then existing values are kept and only empty ones are filled (for less precise sources)."""
        cols = list(row)
        self.c.execute(
            f"INSERT INTO {table} ({','.join(cols)}) VALUES ({','.join('?' * len(cols))}) "
            f"ON CONFLICT({key_col}) DO UPDATE SET "
            + ",".join(
                (f"{k}=COALESCE({table}.{k},excluded.{k})" if fill_blanks_only
                 else f"{k}=COALESCE(excluded.{k},{table}.{k})") if k != "has_detail_page"
                else f"{k}=MAX(excluded.{k},{table}.{k})"
                for k in cols if k != key_col
            ),
            [row[k] for k in cols],
        )

    def link(self, table, a, b):
        cols = {"video_tags": "eid, tag", "video_performers": "eid, performer"}[table]
        self.c.execute(f"INSERT OR IGNORE INTO {table} ({cols}) VALUES (?,?)", (a, b))

    def link_performers_from_titles(self):
        """Infer video<->performer links from performer names that appear in video titles.

        Only full names of 2+ words and 7+ characters are matched, as whole words, to keep
        false positives down. Links from the site's own data are never overwritten."""
        names = [(slug, name) for slug, name in
                 self.c.execute("SELECT slug, name FROM performers WHERE name IS NOT NULL")
                 if len(name.split()) >= 2 and len(name) >= 7]
        # a single combined regex (longest names first) keeps this fast
        by_name = {name.lower(): slug for slug, name in names}
        pattern = re.compile(r"(?<!\w)(" + "|".join(
            re.escape(n) for n in sorted(by_name, key=len, reverse=True)) + r")(?!\w)", re.I)
        n = 0
        for eid, title in self.c.execute("SELECT eid, title FROM videos").fetchall():
            for m in pattern.finditer(title or ""):
                slug = by_name[m.group(1).lower()]
                cur = self.c.execute("INSERT OR IGNORE INTO video_performers VALUES (?,?,'title')", (eid, slug))
                n += cur.rowcount
        return n

    # ---- listing pages (grids of thumbnails) --------------------------------
    def parse_thumbs(self, soup, rel, kind, key):
        # two thumbnail layouts: older (data-eid attr) and newer (data-video JSON)
        blocks = soup.select("div.thumb-block[data-eid], div.thumb-block[data-video]")
        for pos, b in enumerate(blocks, 1):
            eid = b.get("data-eid") or json.loads(b["data-video"])["id"]
            a = b.select_one(".thumb-under a[title]") or b.select_one(".thumb a")
            img = b.select_one("img[data-src]")
            meta = b.select_one("p.metadata, div.metadata")
            meta_txt = meta.get_text(" ", strip=True) if meta else ""
            right = meta.select_one("span.right") if meta else None
            views = rating = None
            if right:
                parts = right.get_text(" ", strip=True).split()
                views = parse_count(parts[0]) if parts else None
                pct = re.search(r"([\d.]+)%", right.get_text())
                rating = float(pct.group(1)) if pct else None
            res = re.search(r"\b(\d{3,4}p)\b", meta_txt)
            studio = None
            up = b.select_one(".uploader a[href^='/porn-maker/']")
            if up:
                studio = up["href"].split("/porn-maker/")[1].strip("/")
                self.upsert("studios", "slug", {"slug": studio, "name": up.get_text(strip=True)})
            self.upsert("videos", "eid", {
                "eid": eid,
                "numeric_id": int(b["data-id"]) if b.get("data-id", "").isdigit() else None,
                "title": html.unescape(a.get("title") or a.get_text(strip=True)) if a else None,
                "url_path": a["href"].replace("/THUMBNUM/", "/") if a else None,
                "duration_sec": parse_short_duration(meta_txt),
                "resolution": res.group(1) if res else None,
                "views": views,
                "rating_pct": rating,
                "thumbnail_url": img["data-src"] if img else None,
                "studio_slug": studio,
            })
            self.c.execute("INSERT OR IGNORE INTO appearances VALUES (?,?,?,?,?)",
                           (eid, kind, key, pos, rel))
            if kind == "pornstar":
                self.link("video_performers", eid, key)
            elif kind == "porn-maker" and not studio:
                self.c.execute("UPDATE videos SET studio_slug=COALESCE(studio_slug,?) WHERE eid=?",
                               (key, eid))
        return len(blocks)

    # ---- single video page ---------------------------------------------------
    def parse_video_page(self, raw, soup, rel):
        eid = rel.split("/")[0].removeprefix("video-")
        row = {"eid": eid, "has_detail_page": 1, "local_file": rel, "url_path": "/" + rel}
        ld = soup.find("script", type="application/ld+json")
        if ld:
            try:
                d = json.loads(ld.string)
                row["title"] = html.unescape(d.get("name", "")) or None
                row["upload_date"] = d.get("uploadDate")
                row["duration_sec"] = parse_iso_duration(d.get("duration"))
                row["views"] = (d.get("interactionStatistic") or {}).get("userInteractionCount")
                thumbs = d.get("thumbnailUrl") or []
                row["thumbnail_url"] = thumbs[0] if thumbs else None
            except (json.JSONDecodeError, TypeError):
                pass
        m = re.search(r'"id_video":(\d+)', raw)
        if m:
            row["numeric_id"] = int(m.group(1))
        meta = soup.select_one(".video-title-container .metadata")
        if meta:
            r = re.search(r"\b(\d{3,4}p)\b", meta.get_text())
            row["resolution"] = r.group(1) if r else None
        rb = soup.select_one(".rating-box")
        if rb:
            row["rating_pct"] = float(rb.get_text().strip("% \n"))
        up = soup.select_one(".vote-action-good .value")
        down = soup.select_one(".vote-action-bad .value")
        row["votes_up"] = parse_count(up.get_text()) if up else None
        row["votes_down"] = parse_count(down.get_text()) if down else None
        nc = soup.select_one(".nb-video-comments")
        row["comments"] = parse_count(nc.get_text()) if nc else None

        m = re.search(r'"uploader":"([^"]*)","uploader_url"', raw)
        if m and m.group(1):
            slug = m.group(1)
            plate = soup.select_one(".video-title-container a[href^='/porn-maker/']")
            self.upsert("studios", "slug",
                        {"slug": slug, "name": plate.get_text(strip=True) if plate else None})
            row["studio_slug"] = slug
        self.upsert("videos", "eid", row)

        m = re.search(r'"video_tags":(\[[^\]]*\])', raw)
        if m:
            for t in json.loads(m.group(1)):
                self.c.execute("INSERT OR IGNORE INTO tags (slug, name) VALUES (?,?)",
                               (t, t.replace("-", " ")))
                self.link("video_tags", eid, t)
        m = re.search(r'"video_models":(\{.*?\}\})', raw)
        if m:
            try:
                for p in json.loads(m.group(1)).values():
                    self.upsert("performers", "slug", {"slug": p["profile"], "name": p["name"]})
                    self.link("video_performers", eid, p["profile"])
            except (json.JSONDecodeError, KeyError):
                pass

    # ---- performer directory (pornstars/N) ---------------------------------
    def parse_performer_directory(self, soup, page_no):
        blocks = soup.select("div.thumb-block[id^='profile_']")
        for pos, b in enumerate(blocks, 1):
            slug = b["id"].removeprefix("profile_")
            name = b.select_one("p.title a")
            cnt = b.select_one(".free-plate")
            img = re.search(r'<img src="([^"]+)"', str(b))
            vids = re.search(r"data-videos=\\?'(\[.*?\])\\?'", str(b), re.S)
            if vids:
                try:
                    for v in json.loads(vids.group(1).replace("\\/", "/")):
                        self.dir_links.append((slug, v["id"]))
                except (json.JSONDecodeError, KeyError, TypeError):
                    pass
            rank = (page_no - 1) * len(blocks) + pos if page_no else None
            self.upsert("performers", "slug", {
                "slug": slug, "name": name.get_text(strip=True) if name else None,
                "site_video_count": parse_count(cnt.get_text()) if cnt else None,
                "directory_rank": rank, "thumbnail_url": img.group(1) if img else None})
        return len(blocks)

    # ---- performer / studio video lists (scripts/fetch_lists.py) -------------
    def parse_video_list(self, path, rel):
        """web/_lists/<pornstar|porn-maker>/<slug>/<page>.json: one page of the site's JSON list."""
        _, kind, slug, name = rel.split("/")
        page_no = int(name.removesuffix(".json"))
        data = json.loads(path.read_text(encoding="utf-8"))
        videos = data.get("videos") or []
        per = data.get("nb_per_page") or 50
        for pos, v in enumerate(videos, page_no * per + 1):
            eid = v.get("eid")
            if not eid:
                continue
            studio = v.get("p") or None
            if studio:
                self.upsert("studios", "slug", {"slug": studio, "name": html.unescape(v.get("pn") or "") or None},
                            fill_blanks_only=True)
            pct = re.search(r"([\d.]+)", v.get("r") or "")
            title_slug = (v.get("u") or "").rstrip("/").rsplit("/", 1)[-1]
            # Only "HD" flags are given: hp = 1080p or better, h = 720p. Exact values from HTML pages win.
            res = "1080p" if v.get("hp") else "720p" if v.get("h") else None
            self.upsert("videos", "eid", {
                "eid": eid,
                "numeric_id": v.get("id") if isinstance(v.get("id"), int) else None,
                "title": html.unescape(v.get("tf") or v.get("t") or "") or None,
                "url_path": f"/video-{eid}/{title_slug}" if title_slug else None,
                "duration_sec": parse_short_duration(v.get("d")),
                "resolution": res,
                "views": parse_count(v.get("n")),
                "rating_pct": float(pct.group(1)) if pct else None,
                "thumbnail_url": v.get("i") or None,
                "studio_slug": studio or (slug if kind == "porn-maker" else None),
            }, fill_blanks_only=True)
            self.c.execute("INSERT OR IGNORE INTO appearances VALUES (?,?,?,?,?)", (eid, kind, slug, pos, rel))
            if kind == "pornstar":
                self.c.execute("INSERT OR IGNORE INTO video_performers VALUES (?,?,'profile list')", (eid, slug))
        if kind == "pornstar" and page_no == 0 and data.get("nb_videos"):
            self.c.execute("UPDATE performers SET site_video_count=COALESCE(site_video_count,?) WHERE slug=?",
                           (data["nb_videos"], slug))
        return len(videos)

    def parse_profile_conf(self, raw):
        """Sex and main category from the profile page's embedded config (window.xv.conf)."""
        m = re.search(r"window\.xv\.conf=(\{.*?\});", raw)
        try:
            d = json.loads(m.group(1))["data"] if m else {}
        except (json.JSONDecodeError, KeyError):
            return {}
        return {"site_sex": (d.get("user") or {}).get("sex") or None,
                "site_main_cat": d.get("real_main_cat") or d.get("main_cat") or None}

    # ---- tag index -----------------------------------------------------------
    def parse_tag_index(self, soup):
        n = 0
        for li in soup.select("#tags li"):
            a, cnt = li.find("a"), li.find("strong")
            if not a or "/search/" not in a.get("href", ""):
                continue
            slug = a["href"].split("/search/")[1].strip("/")
            self.c.execute(
                "INSERT INTO tags VALUES (?,?,?) ON CONFLICT(slug) DO UPDATE SET "
                "site_count=excluded.site_count, name=excluded.name",
                (slug, a.get_text(strip=True), parse_count(cnt.get_text()) if cnt else None))
            n += 1
        return n


def classify(rel):
    """Map a file path to (page_kind, page_key)."""
    parts = rel.split("/")
    top = parts[0]
    if len(parts) == 1:
        base = re.sub(r"\.\d+$", "", top)          # pornstars.1 -> pornstars
        return ("home" if base == "index.html" else base), None
    return top, "/".join(parts[1:])


def main():
    sys.stdout.reconfigure(errors="replace")   # names the Windows console can't show become '?'
    DB.parent.mkdir(parents=True, exist_ok=True)
    # Downloaded thumbnails (scripts/fetch_thumbnails.py) are kept across rebuilds.
    old = DB.with_suffix(".db.old")
    if DB.exists():
        DB.replace(old)
    conn = sqlite3.connect(DB)
    conn.execute("PRAGMA journal_mode=WAL")    # lets the viewer read while scripts write
    conn.executescript(SCHEMA)
    if old.exists():
        conn.execute("ATTACH ? AS old", (str(old),))
        has = conn.execute("SELECT sql FROM old.sqlite_master WHERE name='thumbnails'").fetchone()
        if has:
            conn.execute(has[0])
            conn.execute("INSERT INTO thumbnails SELECT * FROM old.thumbnails")
        if conn.execute("SELECT 1 FROM old.sqlite_master WHERE name='performer_overrides'").fetchone():
            conn.execute("INSERT INTO performer_overrides SELECT * FROM old.performer_overrides")
        conn.commit()
        conn.execute("DETACH old")
        old.unlink()
    b = Builder(conn)
    stats, skipped, no_grid = {}, [], {}

    files = sorted(p for p in WEB.rglob("*") if p.is_file())
    # video detail pages last so their richer data wins over listing data
    files.sort(key=lambda p: p.relative_to(WEB).parts[0].startswith("video-"))
    for p in files:
        rel = p.relative_to(WEB).as_posix()
        if rel.startswith("_lists/"):
            if rel.endswith(".json") and rel.count("/") == 3:
                stats["performer/studio list pages"] = stats.get("performer/studio list pages", 0) + 1
                stats["videos in those lists"] = stats.get("videos in those lists", 0) + b.parse_video_list(p, rel)
            continue
        raw = p.read_text(encoding="utf-8", errors="replace")   # not the Windows default code page
        if not raw.lstrip().lower().startswith("<!doctype html") and "<html" not in raw[:500]:
            skipped.append(rel)
            continue
        soup = BeautifulSoup(raw, "lxml")
        kind, key = classify(rel)
        if kind.startswith("video-"):
            b.parse_video_page(raw, soup, rel)
            stats["video pages"] = stats.get("video pages", 0) + 1
            continue
        if kind == "tags":
            stats["tags indexed"] = stats.get("tags indexed", 0) + b.parse_tag_index(soup)
            continue
        if kind == "pornstar" and key:
            name = soup.select_one(".profile-username")
            tv = soup.select_one(".profile-info-views .views")
            b.upsert("performers", "slug", {
                "slug": key.split("/")[0], "name": name.get_text(strip=True) if name else None,
                "total_views": parse_count(tv.get_text()) if tv else None, "local_file": rel,
                **b.parse_profile_conf(raw)})
        if kind == "porn-maker" and key:
            t = soup.title.get_text() if soup.title else ""
            b.upsert("studios", "slug", {"slug": key,
                     "name": t.split(" - Porn Maker")[0].strip() or None, "local_file": rel})
        if kind == "pornstars":
            page_no = int(key) if key and key.isdigit() else None
            n = b.parse_performer_directory(soup, page_no if page_no and page_no < 100 else None)
            stats["performer directory pages"] = stats.get("performer directory pages", 0) + 1
            if n == 0:
                skipped.append(rel)
            continue
        n = b.parse_thumbs(soup, rel, kind, key)
        if n:
            stats[f"video listings: {kind}"] = stats.get(f"video listings: {kind}", 0) + 1
        else:
            # grid is filled in by JavaScript on the live site, so nothing was saved
            no_grid.setdefault(kind, []).append(rel)

    stats["performer links from directory"] = b.link_performers_from_directory()
    stats["performer links from titles"] = b.link_performers_from_titles()
    stats["videos categorised"] = b.derive_categories()
    conn.commit()
    print(f"Database written to {DB}\n")
    for k, v in sorted(stats.items()):
        print(f"  {k:28} {v}")
    print()
    for t in ["videos", "performers", "studios", "tags", "video_tags",
              "video_performers", "appearances", "video_categories", "performer_categories"]:
        print(f"  {t:28} {conn.execute(f'SELECT count(*) FROM {t}').fetchone()[0]:>7} rows")
    if no_grid:
        print("\nPages saved without their video grid (loaded by JS on the live site;"
              " scripts/fetch_lists.py gets performer and studio lists):")
        for k, v in sorted(no_grid.items()):
            print(f"  {k:28} {len(v)} pages")
    if skipped:
        print(f"\nNon-HTML or empty files skipped ({len(skipped)}):")
        for s in skipped:
            print("  ", s)
    conn.close()


if __name__ == "__main__":
    main()
