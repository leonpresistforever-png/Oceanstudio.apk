#!/usr/bin/env python3
"""Consume the pinned command from the canonical package repository, without editing its snapshot."""
import hashlib
import pathlib
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parents[1]
COMMIT = 'b9be965db6515600a2faa7ab7982216bd8a84593'
FILES = {'ocean-gateway': 'cd1bc91dd0086224ed23653c77561851b874760f32db7359849aa8b639220d8a', 'connect.mjs': '3d9743333851032874f82c37feefb7c0cdad4d5773a0a6998d7784d064e7e43d', 'oauth.mjs': '7e4d8cc839c0d3a2f0e47e880cd932e10ca491acfbc1e6ff97f63f3b8cf008fc', 'prepare-runtime.mjs': 'b2f1cb59d52cabaa27cd4d515f4eeb56092fb2a358a4edf7565b3f70534ea95f', 'providers.mjs': '7a3da01c9ddc78553b3dc2b04b8d8480cdc42aa8d892db832582efda3da5913e', 'registrations.mjs': '55e654d35edcdee3fa212e85d605a486a057f416ed09f94385ccc27aae1dd9de', 'server.mjs': 'a42e76e878299e3116c88b830fe5adcd1089138f4aecbe69d2b96472e43f8a56', 'store.mjs': '5223bd718c50679585b3195fc3d917a149b3f53d7e34751d117ffe5137813b54', 'transport.mjs': 'c2ea4de2ece0273b131a1f7795d2fd195d27b857fdfc3cc363e477d22b4b7d84'}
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
