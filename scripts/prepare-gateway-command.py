#!/usr/bin/env python3
"""Consume the pinned command from the canonical package repository, without editing its snapshot."""
import hashlib
import pathlib
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parents[1]
COMMIT = 'decb8efdd27c4a106f0bf9860f985cf9eddb1c80'
FILES = {'ocean-gateway': 'cd1bc91dd0086224ed23653c77561851b874760f32db7359849aa8b639220d8a', 'connect.mjs': '3d9743333851032874f82c37feefb7c0cdad4d5773a0a6998d7784d064e7e43d', 'oauth.mjs': '4c39e209ba69b9fd4c34157d37a61da3999cf0d2cb836007ef278da0ddede0c2', 'prepare-runtime.mjs': 'b2f1cb59d52cabaa27cd4d515f4eeb56092fb2a358a4edf7565b3f70534ea95f', 'providers.mjs': 'c718686d6c40d7b256f079262ce6ae12e9ea089ce7c33c0ecee7d52d78596761', 'registrations.mjs': '55e654d35edcdee3fa212e85d605a486a057f416ed09f94385ccc27aae1dd9de', 'server.mjs': 'f109b863f256dd8c382232f3942ff1106e153bcd989e0265027f5b6a1408ca30', 'store.mjs': '5223bd718c50679585b3195fc3d917a149b3f53d7e34751d117ffe5137813b54', 'transport.mjs': 'f104a07f2c113276779e91007fcefdc881a65d17864709b0728eda38499f2793'}
for name, expected in FILES.items():
    url = f'https://raw.githubusercontent.com/leonpresistforever-png/Oceanstudio-packages/{COMMIT}/packages/ocean-gateway/{name}'
    target = ROOT / 'android/app/src/main/assets/ocean/gateway' / name
    if not target.exists() or hashlib.sha256(target.read_bytes()).hexdigest() != expected:
        with urllib.request.urlopen(url, timeout=60) as response:
            payload = response.read()
        if hashlib.sha256(payload).hexdigest() != expected:
            raise SystemExit('Canonical Ocean gateway integrity check failed: ' + name)
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(payload)
print(f'Verified canonical Ocean gateway command: {COMMIT}')
