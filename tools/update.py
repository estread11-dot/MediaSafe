"""Описание выпуска, по которому установленные программы узнают о новой версии.

    python tools/update.py что-нового.txt MediaSafe-Setup.exe MediaSafe.apk update.json

В первом файле каждая строка — отдельный пункт. Номер версии берётся из windows/Directory.Build.props и
android/app/build.gradle.kts, они должны совпадать. Описание подписывается ключом android/keystore/update.pem (P-256). Без
него выпуск не подписать, а неподписанный программы не примут. Нужен openssl, он идёт вместе с Git.

Готовый update.json кладётся на страницу выпуска рядом с программами.

Свой ключ для своей копии программы:

    openssl ecparam -name prime256v1 -genkey -noout -out android/keystore/update.pem
    openssl ec -in android/keystore/update.pem -pubout -outform DER | openssl base64 -A

Вторая команда печатает открытую половину. Она вписывается в Updates.cs и Updates.kt вместо прежней.
"""
import base64
import datetime
import hashlib
import json
import pathlib
import re
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
KEY = ROOT / "android" / "keystore" / "update.pem"


def found(path, pattern):
    return re.search(pattern, (ROOT / path).read_text(encoding="utf-8")).group(1)


def about(path):
    data = pathlib.Path(path).read_bytes()
    return {"file": pathlib.Path(path).name, "size": len(data), "sha256": hashlib.sha256(data).hexdigest()}


def openssl(*args, data=None):
    return subprocess.run(["openssl", *args], input=data, stdout=subprocess.PIPE, check=True).stdout


def check_key():
    """Открытая половина ключа зашита в обе программы. Если она не от этого ключа, обновление они не примут."""
    own = base64.b64encode(openssl("ec", "-in", str(KEY), "-pubout", "-outform", "DER")).decode()
    for path in ("windows/src/MediaSafe/Work/Updates.cs", "android/app/src/main/java/com/mediasafe/app/work/Updates.kt"):
        if own not in (ROOT / path).read_text(encoding="utf-8"):
            sys.exit(f"В {path} другой ключ")


def main(notes, windows, android, target):
    check_key()
    version = found("windows/Directory.Build.props", r"<Version>([\d.]+)</Version>")
    phone, code = found("android/app/build.gradle.kts", r'versionName = "([\d.]+)"'), int(found("android/app/build.gradle.kts", r"versionCode = (\d+)"))
    if version.removesuffix(".0") != phone:
        sys.exit(f"Версии разные: {version} и {phone}")
    release = {
        "version": version,
        "date": datetime.datetime.now(datetime.timezone.utc).date().isoformat(),
        "notes": [line.strip() for line in pathlib.Path(notes).read_text(encoding="utf-8").splitlines() if line.strip()],
        "windows": about(windows),
        "android": {**about(android), "code": code},
    }
    text = json.dumps(release, ensure_ascii=False).encode("utf-8")
    signature = openssl("dgst", "-sha256", "-sign", str(KEY), data=text)
    pathlib.Path(target).write_text(json.dumps({"release": base64.b64encode(text).decode(), "signature": base64.b64encode(signature).decode()}, indent=2) + "\n", encoding="utf-8", newline="\n")
    print(json.dumps(release, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    if len(sys.argv) != 5:
        sys.exit(__doc__)
    sys.stdout.reconfigure(encoding="utf-8")
    main(*sys.argv[1:])
