#!/usr/bin/env python3
"""Create and sign the fixed-repository release manifest. Private keys stay external."""
import argparse
import datetime
import hashlib
import json
import pathlib
import re
import subprocess
import tarfile
from check_versions import ROOT, versions

REPOSITORY = "geliya23/pi-pocket"


def digest(path):
    value = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            value.update(chunk)
    return value.hexdigest()


def validate_server_archive(path):
    with tarfile.open(path, "r:gz") as archive:
        members = archive.getmembers()
        if len(members) != 1 or members[0].name != "pi-pocket-server" or not members[0].isfile():
            raise ValueError("Server archive must contain only the regular pi-pocket-server binary")
        if members[0].size <= 0 or members[0].size > 128 * 1024 * 1024:
            raise ValueError("Unexpected server binary size")


def make_manifest(directory, root=ROOT, published_at=None):
    version, code = versions(root)
    certificate = (root / "android-signing-cert.sha256").read_text().strip()
    if not re.fullmatch(r"[0-9a-f]{64}", certificate):
        raise ValueError("Invalid Android signing certificate fingerprint")
    assets = []
    for kind, platform, name in [
        ("android-apk", "android", f"pi-pocket-{version}.apk"),
        ("linux-server", "linux-x86_64-musl", f"pi-pocket-server-{version}-linux-x86_64-musl.tar.gz"),
    ]:
        path = directory / name
        if path.is_symlink() or not path.is_file() or path.stat().st_size <= 0:
            raise ValueError("Missing or empty regular release asset: " + name)
        if kind == "linux-server":
            validate_server_archive(path)
        assets.append(dict(kind=kind, platform=platform, name=name,
                           url=f"https://github.com/{REPOSITORY}/releases/download/v{version}/{name}",
                           size=path.stat().st_size, sha256=digest(path)))
    return dict(schemaVersion=1, channel="stable", repository=REPOSITORY,
                version=version, versionCode=code, protocolVersion=1,
                minServerVersion="0.1.0", minPiVersion="1.8.0", minAndroidSdk=26,
                publishedAt=published_at or datetime.datetime.now(datetime.timezone.utc).isoformat().replace("+00:00", "Z"),
                apkSigningCertSha256=certificate, assets=assets)


def sign_release(directory, key, root=ROOT):
    manifest = make_manifest(directory, root)
    manifest_path = directory / "release-manifest.json"
    manifest_path.write_bytes((json.dumps(manifest, ensure_ascii=True, sort_keys=True, separators=(",", ":")) + "\n").encode())
    signature_path = directory / "release-manifest.sig"
    subprocess.run(["openssl", "dgst", "-sha256", "-sign", str(key), "-out", str(signature_path), str(manifest_path)], check=True)
    subprocess.run(["openssl", "dgst", "-sha256", "-verify", str(root / "release-public-key.pem"), "-signature", str(signature_path), str(manifest_path)], check=True)
    names = [asset["name"] for asset in manifest["assets"]] + [manifest_path.name, signature_path.name]
    (directory / "SHA256SUMS.txt").write_text("".join(f"{digest(directory / name)}  {name}\n" for name in names))
    return manifest


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--directory", type=pathlib.Path, required=True)
    parser.add_argument("--key", type=pathlib.Path, required=True)
    args = parser.parse_args()
    sign_release(args.directory, args.key)
