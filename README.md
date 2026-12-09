# ADU DB

Turns pages saved from an adult video site into a searchable SQLite database, and browses it with
a desktop viewer (Windows, Linux, macOS).

**Adults only.** No data is included in this repository: you build your own database from pages you
save yourself. Images are hidden by default (see *NSFW filter* below).

> **Disclaimer.** This is an independent tool. It isn't affiliated with or endorsed by any website,
> and it doesn't host or share any content. You are responsible for how you use it: follow the
> terms of service and `robots.txt` of any site you save pages from, and the laws where you live.
> All content stays on your own computer; don't publish or share the pages, images or database it
> creates. Performer genders not given by the site are guesses and may be wrong. Provided as-is, with no warranty (see
> [LICENSE](LICENSE)).

## What it does

- `scripts/build_db.py` reads the saved pages in `web/` and writes `data/adu.db`: videos,
  performers, studios, tags, the lists and search pages each video appeared on, and which
  performers are in which video.
  - It also sorts videos into categories (orientation and content) from their tags, titles and search
    pages, and works out each performer's categories from their videos.
  - It takes each performer's gender from their profile page, or guesses it when the page doesn't
    say (see *Performer gender*).
- `scripts/fetch_lists.py` saves each performer's and studio's full video list into `web/_lists/`.
  The site loads these lists with JavaScript, so the saved pages don't have them.
- `scripts/fetch_thumbnails.py` downloads every video and performer thumbnail into the
  database, at one size (320×180 JPEG, about 9 KB each). It can be stopped and re-run at any time.
- The **viewer** has these tabs:
  - **Videos:** search, with resolution, length, orientation and content filters.
  - **People:** build a group of performers and see their shared videos, co-stars and a network graph.
  - **Performers:** filter by gender, orientation and content.
  - **Studios**, **Tags** and **Lists & searches**.
  - **Quick find** (Ctrl+K) searches across all of them.

## Quick start (one command)

With **Python 3.10+** and **wget** installed, run this in the project folder:

```
python setup_all.py        # Windows: py setup_all.py
```

It does every step below for you: installs the Python packages into `.venv/`, saves the pages
into `web/`, fetches the performer and studio video lists, builds `data/adu.db`, downloads the
thumbnails and gets the viewer. If a JDK is
installed it builds the viewer; otherwise it downloads `AduViewer.jar` from the latest release. Add
`--run` to open the viewer at the end. You can re-run it at any time, and it skips work that is
already done. `python setup_all.py --help` lists the options.

Saving the pages and the video lists takes hours, because both wait 2 seconds between requests.
To get a smaller database sooner, use `--list-pages 2`: at most 100 videos per performer or studio. To get wget:
`winget install JernejSimoncic.Wget` on Windows, `brew install wget` on macOS, or your package
manager on Linux.

## Setup (step by step)

You need **Python 3.10+** for the scripts and **Java 21+** for the viewer. On Windows, Java comes
from <https://adoptium.net>: pick a JDK to build the viewer yourself, or use the ready-made Windows
download (see below), which includes its own Java.

```
pip install -r requirements.txt
```

### 1. Save the pages

`scrape_commands.txt` has the `wget` command used to mirror the site into `web/`.

### 2. Build the database

```
python scripts/fetch_lists.py       # performer and studio video lists -> web/_lists/; re-run to resume
python scripts/build_db.py          # web/ -> data/adu.db; safe to re-run, keeps thumbnails
python scripts/fetch_thumbnails.py  # downloads thumbnails; re-run to resume
```

On Windows use `py` instead of `python` if that is how Python is installed.

### 3. Run the viewer

- **Windows:** double-click `AduViewer.bat`. The first run downloads two libraries and builds
  `dist\AduViewer.jar`.
- **Linux / macOS:** `viewer/run.sh`, or build the jar with `viewer/build.sh` and run
  `java -jar dist/AduViewer.jar`.

The viewer looks for `data/adu.db` next to itself. If it isn't there, it asks for the file once
and remembers it. You can also pass the database path, and optionally the `web` folder, as
arguments.

### Ready-made downloads

Each [release](https://github.com/rcman/adu-db/releases/latest) has these downloads. None of them
includes any data: build `data/adu.db` first, as above.

| Download | System | Java needed? | How to run |
|---|---|---|---|
| `AduViewer-windows.zip` | Windows | No | Unzip it in the project folder and run `AduViewer\AduViewer.exe` |
| `AduViewer-macos.zip` | macOS (Apple Silicon) | No | Unzip it and open `AduViewer.app` (see below) |
| `AduViewer-linux.tar.gz` | Linux (x86-64) | No | `tar xzf AduViewer-linux.tar.gz`, then run `AduViewer/bin/AduViewer` |
| `AduViewer.jar` | Any | Java 21+ | `java -jar AduViewer.jar`, or `java -jar AduViewer.jar path/to/adu.db` |

The macOS app isn't signed by Apple, so the first time, right-click `AduViewer.app` and choose
**Open**, or run `xattr -dr com.apple.quarantine AduViewer.app`. If a viewer can't find
`data/adu.db`, it asks for the file once and remembers it.

All of them are built by the **Release build** GitHub Action when a tag such as `v1.2` is pushed.
A manual run (*Actions → Release build → Run workflow*) puts them under the run's *Artifacts*.

## Using the viewer

- **NSFW filter:** the switch at the top right is **on at every start**, so no thumbnails or photos
  are shown until you turn it off.
  - **Esc** turns the filter back on at once.
  - **Shift+Esc** also minimises the window.
- **Performer gender:** taken from the first of these that gives an answer:
  1. Their profile page on the site, for performers whose page was saved: *Woman* or
     *Man*, or *Trans* when the profile's main category is trans.
  2. Their videos (a guess): mostly gay → male, mostly trans → trans.
  3. Their first name (a guess), using the [gender-guesser](https://pypi.org/project/gender-guesser/) package.
  4. Who they appear with in two-person scenes (a guess).

  The *Gender from* column says which one was used. Right-click a performer to set their gender
  yourself. Your setting is kept when the database is rebuilt.
- **Categories:** a performer counts as being in a category when at least 15% of their videos, or
  at least 3 of them, are in it.

## License

MIT; see [LICENSE](LICENSE).

## Libraries

The viewer bundles [sqlite-jdbc](https://github.com/xerial/sqlite-jdbc) and
[FlatLaf](https://github.com/JFormDesigner/FlatLaf), both under the Apache License 2.0. Both are
downloaded by the build scripts and checked by SHA-256.
