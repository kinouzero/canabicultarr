"""Expand the shared web vectors into an Xcode asset catalog for Apple builds."""
import json
from pathlib import Path
import re
import sys


def populate(catalog):
    vectors = json.loads(Path(__file__).with_name("web.json").read_text())
    info = {"version": 1, "author": "xcode"}
    catalog.mkdir(parents=True, exist_ok=True)
    (catalog / "Contents.json").write_text(json.dumps({"info": info}))
    for name, svg in vectors.items():
        if not re.fullmatch(r"[a-zA-Z0-9]+", name):
            raise ValueError(f"Invalid asset name: {name}")
        directory = catalog / f"web-{name}.imageset"
        directory.mkdir(exist_ok=True)
        (directory / "icon.svg").write_text(svg)
        (directory / "Contents.json").write_text(json.dumps({
            "images": [{"filename": "icon.svg", "idiom": "universal"}],
            "info": info,
            "properties": {"preserves-vector-representation": True, "template-rendering-intent": "template"},
        }))


if __name__ == "__main__":
    populate(Path(sys.argv[1]))
