"""Read-only APK comparison. Requires Android SDK build-tools and Java."""

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path
from zipfile import BadZipFile, ZipFile


def sdk_tools():
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not sdk:
        raise FileNotFoundError("Set ANDROID_HOME or ANDROID_SDK_ROOT")
    home = os.environ.get("JAVA_HOME")
    java = shutil.which("java", path=str(Path(home) / "bin") if home else None)
    if not java:
        raise FileNotFoundError("Java runtime not found")
    versions = [p for p in (Path(sdk) / "build-tools").iterdir()
                if re.fullmatch(r"\d+\.\d+\.\d+", p.name)]
    for folder in sorted(versions, key=lambda p: tuple(map(int, p.name.split("."))), reverse=True):
        aapt = folder / ("aapt.exe" if os.name == "nt" else "aapt")
        signer = folder / "lib" / "apksigner.jar"
        if aapt.is_file() and signer.is_file():
            return aapt, java, signer
    raise FileNotFoundError("Android build-tools with aapt and apksigner.jar not found")


def inspect_apk(path, tools):
    aapt, java, signer = tools
    with path.open("rb") as apk:
        digest = hashlib.file_digest(apk, "sha256").hexdigest()
    with ZipFile(path) as archive:
        arm64 = any(entry.filename == "lib/arm64-v8a/libadb.so" and entry.file_size > 0
                    for entry in archive.infolist())
    badging = subprocess.check_output([aapt, "dump", "badging", path], timeout=60)
    package = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']*)'",
                        badging.decode("utf-8"), re.MULTILINE)
    if not package:
        raise ValueError("Unrecognized APK package metadata")
    verified = subprocess.check_output(
        [java, "-jar", signer, "verify", "--verbose", "--print-certs", path], timeout=60
    ).decode("utf-8", errors="replace")
    certs = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})\s*$",
                       verified, re.MULTILINE)
    if not certs:
        raise ValueError("Signer digest missing")
    return dict(applicationId=package[1], versionCode=int(package[2]), versionName=package[3],
                apkSha256=digest, certificatesSha256=sorted(c.lower() for c in certs),
                v2=bool(re.search(r"^Verified using v2 scheme .*: true\s*$", verified, re.MULTILINE)),
                arm64LibAdb=arm64)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("existing", type=Path)
    parser.add_argument("candidate", type=Path)
    args = parser.parse_args()
    try:
        tools = sdk_tools()
    except FileNotFoundError as error:
        print(f"TOOL_MISSING: {error}", file=sys.stderr)
        return 2
    try:
        old, new = (inspect_apk(path.resolve(strict=True), tools)
                    for path in (args.existing, args.candidate))
    except (OSError, ValueError, BadZipFile, subprocess.SubprocessError) as error:
        print(f"VERIFICATION_FAILED: {error}", file=sys.stderr)
        return 1
    checks = dict(packageMatches=old["applicationId"] == new["applicationId"],
                  certificatesMatch=old["certificatesSha256"] == new["certificatesSha256"],
                  versionIncreased=new["versionCode"] > old["versionCode"],
                  bothV2=old["v2"] and new["v2"], candidateArm64=new["arm64LibAdb"])
    print(json.dumps(dict(existing=old, candidate=new, checks=checks), indent=2))
    return 0 if all(checks.values()) else 1


if __name__ == "__main__":
    sys.exit(main())
