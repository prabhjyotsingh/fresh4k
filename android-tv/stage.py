#!/usr/bin/env python3
"""Stage the UI and the portal config into the Android app's assets.

Copies web/ (plus tv/app/transport.js, which is the page's bridge to the app) into
app/src/main/assets/web/, and writes your config.json (merged with the same defaults as
tv/build.py) to app/src/main/assets/config.json. The Gradle build runs this for you
(task stageWeb); you can also run it by hand:

    python3 android-tv/stage.py

assets/ holds your device IDs, so it is gitignored and must never be committed.
"""
import importlib.util
import json
import os
import shutil
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
ASSETS = os.path.join(HERE, "app", "src", "main", "assets")
OUT_WEB = os.path.join(ASSETS, "web")


def load_defaults():
    # Reuse the LG build's defaults so the two builds can't drift apart.
    spec = importlib.util.spec_from_file_location("tv_build", os.path.join(ROOT, "tv", "build.py"))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod.DEFAULTS


def main():
    cfg_path = os.path.join(ROOT, "config.json")
    if not os.path.exists(cfg_path):
        sys.exit("config.json not found in the repo root (see the main README)")
    with open(cfg_path) as f:
        cfg = dict(load_defaults(), **json.load(f))
    cfg["mac"] = cfg["mac"].upper()

    if os.path.exists(OUT_WEB):
        shutil.rmtree(OUT_WEB)
    shutil.copytree(os.path.join(ROOT, "web"), OUT_WEB, ignore=shutil.ignore_patterns("subtest.html"))
    shutil.copy(os.path.join(ROOT, "tv", "app", "transport.js"), OUT_WEB)

    # The same script-tag injection as tv/build.py, minus the webOS library.
    index = os.path.join(OUT_WEB, "index.html")
    with open(index) as f:
        page = f.read()
    anchor = '<script src="app.js"></script>'
    if anchor not in page:
        sys.exit("web/index.html changed: update stage.py's script anchor")
    page = page.replace(anchor, '<script src="transport.js"></script>\n' + anchor)
    with open(index, "w") as f:
        f.write(page)

    with open(os.path.join(ASSETS, "config.json"), "w") as f:
        json.dump(cfg, f, indent=2)
    print("staged", OUT_WEB, "and", os.path.join(ASSETS, "config.json"))


if __name__ == "__main__":
    main()
