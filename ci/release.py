"""Validate a release and prepare its public metadata. Uses only the Python standard library."""
import argparse
import datetime
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess

TAG = re.compile(r"v(0|[1-9][0-9]{0,5})\.(0|[1-9][0-9]?)\.(0|[1-9][0-9]?)")
PACKAGE = "dev.feiniumusicgo"
ORIGIN = "https://fn-music.787877.xyz"
CERT = "81df4bd01d589d3ca5c1dfdfbe5a7cc4a0e65568fc1166b81d847459f16af42b"


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def code(tag):
    match = TAG.fullmatch(tag)
    require(match, "Expected release tag vX.Y.Z (minor and patch <= 99)")
    major, minor, patch = map(int, match.groups())
    value = major * 10000 + minor * 100 + patch
    require(1 < value <= 2100000000, "Version out of range or already used by 0.1.0")
    return value


def check_history(tag, releases):
    proposed = code(tag)
    for published in releases:
        other = published["tag_name"]
        require(other != tag, "Release already exists (including drafts/pre-releases)")
        if published["draft"] or published["prerelease"] or not TAG.fullmatch(other):
            continue
        previous = 1 if other == "v0.1.0" else code(other)
        require(previous < proposed, "versionCode must increase")


def notes(tag, content):
    parts = re.split(r"^## (.+)$", content, flags=re.M)
    blocks = [body for header, body in zip(parts[1::2], parts[2::2]) if header.strip() == tag[1:]]
    require(len(blocks) == 1, "Expected one matching CHANGELOG.md section")
    lines = [line.strip() for line in blocks[0].splitlines() if line.strip()]
    require(0 < len(lines) <= 50 and all(line.startswith("- ") and 0 < len(line[2:].strip()) <= 500
                                         for line in lines), "Expected 1-50 nonempty changelog bullets")
    return [line[2:].strip() for line in lines]


def verify_apk(path, tag, signed=False):
    tools = Path(os.environ["ANDROID_HOME"]) / "build-tools" / "35.0.0"
    suffix = ".exe" if os.name == "nt" else ""
    output = subprocess.check_output([tools / ("aapt" + suffix), "dump", "badging", path])
    badging = output.decode("utf-8", errors="replace")
    identity = f"package: name='{PACKAGE}' versionCode='{code(tag)}' versionName='{tag[1:]}'"
    require(badging.startswith(identity), "Unexpected APK identity")
    require("\nsdkVersion:'28'" in badging and "application-debuggable" not in badging, "Unexpected SDK/build")
    if signed:
        apksigner = tools / ("apksigner.bat" if os.name == "nt" else "apksigner")
        output = subprocess.check_output([apksigner, "verify", "--print-certs", path], text=True)
        signers = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]+)$", output, re.M)
        require(signers == [CERT], "Unexpected APK signer")


def metadata(apk, tag, changes):
    with apk.open("rb") as source:
        digest = hashlib.file_digest(source, "sha256").hexdigest()
    require(apk.name == f"FeiniuMusicGo-{tag[1:]}.apk" and 0 < apk.stat().st_size <= 536870912,
            "Invalid APK name or size")
    return dict(versionName=tag[1:], versionCode=code(tag), minSdk=28, fileName=apk.name,
                fileSize=apk.stat().st_size, sha256=digest, changelog=changes,
                releaseDate=datetime.datetime.now(datetime.timezone.utc).date().isoformat())


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("stage", choices=("check", "unsigned", "signed"))
    parser.add_argument("tag")
    args = parser.parse_args()
    tag = args.tag
    code(tag)
    out = Path("release-artifacts")
    out.mkdir(exist_ok=True)
    if args.stage == "check":
        gradle = Path("app/build.gradle.kts").read_text(encoding="utf-8")
        require(f'val releaseVersion = "{tag[1:]}"' in gradle, "Tag and Gradle version differ")
        require(CERT in gradle and ORIGIN in gradle, "Unexpected update source")
        changes = notes(tag, Path("CHANGELOG.md").read_text(encoding="utf-8"))
        history = json.loads(Path("releases.json").read_text(encoding="utf-8"))
        check_history(tag, [entry for page in history for entry in page])
        (out / "notes.md").write_text("".join(f"- {line}\n" for line in changes), encoding="utf-8")
    elif args.stage == "unsigned":
        verify_apk(Path("app/build/outputs/apk/release/app-release-unsigned.apk"), tag)
    else:
        path = out / f"FeiniuMusicGo-{tag[1:]}.apk"
        verify_apk(path, tag, signed=True)
        changes = notes(tag, Path("CHANGELOG.md").read_text(encoding="utf-8"))
        manifest = json.dumps(metadata(path, tag, changes), ensure_ascii=False, indent=2) + "\n"
        require(len(manifest.encode()) <= 60000, "update.json too large")
        (out / "update.json").write_text(manifest, encoding="utf-8")


if __name__ == "__main__":
    main()
