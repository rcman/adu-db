#!/usr/bin/env python3
"""One-command setup on Windows, macOS and Linux:

    python setup_all.py            (Windows: py setup_all.py)

1. Creates .venv/ and installs requirements.txt into it (leaves your system Python alone).
2. Saves the site's pages into web/ with wget (skipped if web/ already has pages).
3. Saves every performer's and studio's full video list with scripts/fetch_lists.py (resumable).
4. Builds data/adu.db with scripts/build_db.py.
5. Downloads thumbnails with scripts/fetch_thumbnails.py (resumable).
6. Gets the viewer: builds dist/AduViewer.jar if a JDK is installed, otherwise downloads it
   from the latest GitHub release.

Every step can be re-run safely. Options:
    --refresh-pages   save the pages again even if web/ already has some
    --skip-pages      don't save pages (use what is in web/)
    --skip-lists      don't fetch performer and studio video lists
    --list-pages N    fetch at most N list pages (50 videos each) per performer or studio
    --skip-thumbs     don't download thumbnails
    --skip-viewer     don't build or download the viewer
    --run             open the viewer when done
"""
import argparse
import os
import platform
import shutil
import subprocess
import sys
import urllib.request
import venv
from pathlib import Path

ROOT = Path(__file__).resolve().parent
WEB = ROOT / "web"
DB = ROOT / "data" / "adu.db"
JAR = ROOT / "dist" / "AduViewer.jar"
VENV = ROOT / ".venv"
UNFINISHED = ROOT / "data" / ".pages-unfinished"   # present while a page save is in progress
START_URL = "https://www.xnxx.com/pornstars"
RELEASE_JAR = "https://github.com/rcman/adu-db/releases/latest/download/AduViewer.jar"
WINDOWS = os.name == "nt"


def step(msg):
    print(f"\n=== {msg} ===", flush=True)


def run(cmd, **kw):
    print("  $", " ".join(str(c) for c in cmd), flush=True)
    subprocess.run([str(c) for c in cmd], check=True, cwd=ROOT, **kw)


def venv_python():
    return VENV / ("Scripts/python.exe" if WINDOWS else "bin/python")


def setup_python():
    step("1/6  Python packages")
    py = venv_python()
    if not py.exists():
        print(f"  Creating {VENV.name}/")
        venv.create(VENV, with_pip=True)
    run([py, "-m", "pip", "install", "--quiet", "--upgrade", "pip"])
    run([py, "-m", "pip", "install", "--quiet", "-r", ROOT / "requirements.txt"])
    return py


def wget_hint():
    system = platform.system()
    if system == "Windows":
        return "Install it with:  winget install JernejSimoncic.Wget   (then open a new terminal)"
    if system == "Darwin":
        return "Install it with:  brew install wget"
    return "Install it with your package manager, e.g.  sudo apt install wget  or  sudo dnf install wget"


def save_pages(refresh):
    step("2/6  Save the site's pages into web/")
    have_pages = WEB.is_dir() and any(WEB.iterdir())
    if have_pages and not refresh and not UNFINISHED.exists():
        print("  web/ already has pages; skipping (use --refresh-pages to save them again).")
        return
    wget = shutil.which("wget") or shutil.which("wget2")
    if not wget:
        sys.exit(f"  wget is needed to save the pages and wasn't found.\n  {wget_hint()}")
    print("  This takes hours: wget waits 2 seconds between requests. If you stop it (Ctrl+C),\n"
          "  running this script again starts the page save over; the other steps keep their work.")
    UNFINISHED.parent.mkdir(parents=True, exist_ok=True)
    UNFINISHED.touch()
    # Same command as scrape_commands.txt, saved straight into web/ without the host folder.
    try:
        run([wget, "-r", "-p", "-k", "--wait=2", "-nH", "-P", WEB, START_URL])
    except subprocess.CalledProcessError as e:
        if e.returncode != 8:   # 8 = some files got an error response (404 etc.): normal for a mirror
            raise
        print("  Some files couldn't be fetched (normal for a mirror); continuing.")
    UNFINISHED.unlink()


def fetch_lists(py, max_pages):
    step("3/6  Save performer and studio video lists")
    print("  This takes hours the first time (2 seconds between requests). Ctrl+C is safe:\n"
          "  running this script again carries on where it stopped.")
    run([py, ROOT / "scripts" / "fetch_lists.py", WEB] + (["--max-pages", max_pages] if max_pages else []))


def build_db(py):
    step("4/6  Build data/adu.db")
    run([py, ROOT / "scripts" / "build_db.py", WEB, DB])


def fetch_thumbs(py):
    step("5/6  Download thumbnails")
    run([py, ROOT / "scripts" / "fetch_thumbnails.py", DB])


def get_viewer():
    step("6/6  Viewer")
    if JAR.exists():
        print(f"  {JAR.relative_to(ROOT)} is already there.")
        return
    if shutil.which("javac") and shutil.which("jar"):
        script = ROOT / "viewer" / ("build.bat" if WINDOWS else "build.sh")
        run(["cmd", "/c", script] if WINDOWS else ["bash", script])
        return
    print("  No JDK found, so downloading the ready-made jar from the latest release.")
    JAR.parent.mkdir(parents=True, exist_ok=True)
    tmp = JAR.with_suffix(".part")
    urllib.request.urlretrieve(RELEASE_JAR, tmp)
    tmp.replace(JAR)
    print(f"  Saved {JAR.relative_to(ROOT)}")


def launch_hint():
    jar = JAR.relative_to(ROOT)
    if not shutil.which("java"):
        return ("Java 21+ is needed to run the viewer: https://adoptium.net\n"
                "Or download the version for your system that includes Java (Windows, macOS or Linux)\n"
                "from https://github.com/rcman/adu-db/releases/latest")
    if WINDOWS:
        return "Open the viewer: double-click AduViewer.bat"
    return f"Open the viewer:  java --enable-native-access=ALL-UNNAMED -jar {jar}"


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--refresh-pages", action="store_true")
    ap.add_argument("--skip-pages", action="store_true")
    ap.add_argument("--skip-lists", action="store_true")
    ap.add_argument("--list-pages", type=int, default=0, metavar="N")
    ap.add_argument("--skip-thumbs", action="store_true")
    ap.add_argument("--skip-viewer", action="store_true")
    ap.add_argument("--run", action="store_true")
    args = ap.parse_args()
    if sys.version_info < (3, 10):
        sys.exit("Python 3.10 or newer is needed.")

    try:
        py = setup_python()
        if not args.skip_pages:
            save_pages(args.refresh_pages)
        if not WEB.is_dir() or not any(WEB.iterdir()):
            sys.exit("web/ has no pages, so there is nothing to build from.")
        if not args.skip_lists:
            fetch_lists(py, args.list_pages)
        build_db(py)
        if not args.skip_thumbs:
            fetch_thumbs(py)
        if not args.skip_viewer:
            get_viewer()
    except subprocess.CalledProcessError as e:
        sys.exit(f"\nStopped: a step failed (exit code {e.returncode}). Fix the error above and "
                 "run this script again; finished work is kept.")
    except KeyboardInterrupt:
        sys.exit("\nStopped. Run this script again to carry on; finished work is kept.")

    print("\nDone. Database:", DB.relative_to(ROOT))
    if args.run and JAR.exists() and shutil.which("java"):
        subprocess.Popen(["java", "--enable-native-access=ALL-UNNAMED", "-jar", str(JAR), str(DB)], cwd=ROOT)
    else:
        print(launch_hint())


if __name__ == "__main__":
    main()
