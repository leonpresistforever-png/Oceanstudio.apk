#!/usr/bin/env python3
"""Consume the pinned ocean-fix-shebangs helper from Oceanstudio-packages without editing ocean-packages/."""
import argparse
import hashlib
import pathlib
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parents[1]
COMMIT = "b9be965db6515600a2faa7ab7982216bd8a84593"
REL_PATH = "packages/ocean-tools/data/data/studio.ocean.app/files/usr/bin/ocean-fix-shebangs"
EXPECTED_SHA256 = "df9222ccfda1baf368d2c651286dc760e8efa0a3e2a108b9ab5eca5d2ce6bc6c"
DEFAULT_TARGET = ROOT / "android/app/build/generated/forgeAssets/ocean/forge/tools/ocean-fix-shebangs"


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=pathlib.Path, default=DEFAULT_TARGET)
    args = parser.parse_args()
    target = args.output
    if not target.exists() or hashlib.sha256(target.read_bytes()).hexdigest() != EXPECTED_SHA256:
        url = f"https://raw.githubusercontent.com/leonpresistforever-png/Oceanstudio-packages/{COMMIT}/{REL_PATH}"
        with urllib.request.urlopen(url, timeout=60) as response:
            payload = response.read()
        actual = hashlib.sha256(payload).hexdigest()
        if actual != EXPECTED_SHA256:
            raise SystemExit(
                f"Canonical ocean-fix-shebangs integrity check failed: expected {EXPECTED_SHA256}, got {actual}"
            )
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(payload)
        target.chmod(0o755)
    print(f"Verified canonical ocean-fix-shebangs: {COMMIT}")


if __name__ == "__main__":
    main()
