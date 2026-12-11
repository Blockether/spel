"""Pack the Windows archive: the declaration names bin/vis-spel.exe."""

import json
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).parent
declaration = json.loads((ROOT / "vis-extension.json").read_text(encoding="utf-8"))
declaration["implementations"]["native"]["entry"] = "bin/vis-spel.exe"
binary = ROOT / "target" / "release" / "vis-spel.exe"
with zipfile.ZipFile(ROOT / sys.argv[1], "w", zipfile.ZIP_DEFLATED) as archive:
    archive.writestr(
        "vis-extension.json", json.dumps(declaration, indent=2, ensure_ascii=False) + "\n"
    )
    archive.write(binary, "bin/vis-spel.exe")
print(binary.stat().st_size, binary)
