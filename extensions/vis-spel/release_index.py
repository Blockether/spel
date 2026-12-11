"""Index all six native extension archives for this release tag."""

import hashlib
import json
import os
from pathlib import Path
from urllib.parse import quote

DIST = Path("dist")
TARGETS = (
    "darwin-arm64",
    "darwin-x64",
    "linux-arm64",
    "linux-x64",
    "windows-arm64",
    "windows-x64",
)
manifest = json.loads(
    (Path(__file__).parent / "vis-extension.json").read_text(encoding="utf-8")
)
tag = os.environ["GITHUB_REF_NAME"]
if tag != f"vis-spel/v{manifest['version']}":
    raise SystemExit("Release tag does not match the extension version")
base = f"https://github.com/{os.environ['GITHUB_REPOSITORY']}/releases/download"
packages = []
for target in TARGETS:
    archive_format = "zip" if target.startswith("windows-") else "tar.gz"
    archive = DIST / f"vis-spel-{target}.{archive_format}"
    digest = hashlib.sha256()
    with archive.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    packages.append(
        dict(
            target=target,
            url=f"{base}/{quote(tag, safe='')}/{archive.name}",
            format=archive_format,
            sha256=digest.hexdigest(),
            size=archive.stat().st_size,
        )
    )
index = dict(
    id=manifest["name"],
    version=manifest["version"],
    protocol=manifest["implementations"]["native"]["protocol"],
    packages=packages,
)
(DIST / "vis-extension-release.json").write_text(
    json.dumps(index, indent=2) + "\n", encoding="utf-8"
)
