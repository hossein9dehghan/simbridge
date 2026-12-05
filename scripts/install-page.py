"""install-page.py <folder> <base url> <version> <build> [files url]: the source that SideStore and AltStore read, and a page that leads through the installation."""
import datetime
import html
import json
import pathlib
import sys
import urllib.parse

folder, base, version, build = pathlib.Path(sys.argv[1]), sys.argv[2].rstrip("/"), sys.argv[3], sys.argv[4]
# Where the IPA, APK and checksums lie: beside the page, or a release.
files = (sys.argv[5] if len(sys.argv) > 5 else base).rstrip("/")
ipa, apk = next(folder.glob("*.ipa")), next(folder.glob("*.apk"))
source = {
    "name": "SimBridge",
    "identifier": "dev.simbridge.source",
    "sourceURL": f"{base}/source.json",
    "apps": [{
        "name": "SimBridge",
        "bundleIdentifier": "dev.simbridge.ios",
        "developerName": "SimBridge",
        "subtitle": "Your Android number, on your iPhone",
        "localizedDescription": "Texts and calls of the SIM in your Android phone, over Bluetooth and Wi-Fi. No server, no account. Needs SimBridge on the Android phone.",
        "iconURL": f"{base}/icon.png",
        "tintColor": "#000000",
        "versions": [{
            "version": version, "buildVersion": build, "date": datetime.date.today().isoformat(), "localizedDescription": f"Build {build}",
            "downloadURL": f"{files}/{ipa.name}", "size": ipa.stat().st_size, "minOSVersion": "26.0",
        }],
        "appPermissions": {
            "entitlements": ["com.apple.security.application-groups"],
            "privacy": {
                "NSBluetoothAlwaysUsageDescription": "Connects to your Android phone.",
                "NSCameraUsageDescription": "Scans the pairing code.",
                "NSMicrophoneUsageDescription": "Your voice during calls.",
                "NSLocalNetworkUsageDescription": "Connects over Wi-Fi.",
                "NSContactsUsageDescription": "Names on calls and texts; read on this iPhone only.",
                "NSPhotoLibraryAddUsageDescription": "Saves pictures you choose.",
            },
        },
    }],
    "news": [],
}
(folder / "source.json").write_text(json.dumps(source, indent=2) + "\n")

add = urllib.parse.quote(f"{base}/source.json", safe="")
e = html.escape
TEXT = {
    "en": ("ltr", "Install SimBridge", "The number of one Android phone on another phone: an iPhone, or a second Android phone.", [
        ("Android phone with the SIM", [
            "Download, install, choose This phone has the SIM, and follow the setup.",
        ], f'<a class="b" href="{e(files)}/{e(apk.name)}">Download for Android</a>'),
        ("iPhone", [
            "Needs SideStore (<a href=\"sidestore.html\">how to set it up</a>). Then tap the button and scan the code on the Android phone.",
        ], f'<a class="b" href="sidestore://source?url={add}">Add to SideStore</a>'),
        ("Or a second Android phone", [
            "No iPhone needed: install the same Android file, choose This is the second phone, and scan the code on the phone with the SIM.",
        ], f'<a class="b" href="{e(files)}/{e(apk.name)}">Download for Android</a>'),
    ], f'Also: <a href="{e(files)}/{e(ipa.name)}">IPA file</a> · <a href="altstore://source?url={add}">AltStore</a> · <a href="{e(files)}/SHA256SUMS.txt">checksums</a>. Emergency calls: use the phone itself.'),
    "fa": ("rtl", "نصب SimBridge", "شماره‌ی یک گوشی اندرویدی روی گوشی دیگر: آیفون، یا یک گوشی اندرویدی دوم.", [
        ("گوشی اندروید سیم‌کارت‌دار", [
            "دانلود و نصب کنید، «این گوشی سیم‌کارت دارد» را بزنید و راه‌اندازی را دنبال کنید.",
        ], f'<a class="b" href="{e(files)}/{e(apk.name)}">دریافت برای اندروید</a>'),
        ("آیفون", [
            "SideStore لازم است (<a href=\"sidestore.html\">آموزش راه‌اندازی</a>). بعد دکمه را بزنید و کد روی گوشی اندروید را اسکن کنید.",
        ], f'<a class="b" href="sidestore://source?url={add}">افزودن به SideStore</a>'),
        ("یا یک گوشی اندرویدی دوم", [
            "آیفون لازم نیست: همان فایل اندروید را نصب کنید، «این گوشی دوم است» را بزنید و کد گوشی سیم‌کارت‌دار را اسکن کنید.",
        ], f'<a class="b" href="{e(files)}/{e(apk.name)}">دریافت برای اندروید</a>'),
    ], f'همچنین: <a href="{e(files)}/{e(ipa.name)}">فایل IPA</a> · <a href="altstore://source?url={add}">AltStore</a> · <a href="{e(files)}/SHA256SUMS.txt">checksum</a>. تماس اضطراری را از خود گوشی بگیرید.'),
}
CSS = """:root{color-scheme:light dark;--bg:#fff;--fg:#111;--card:#f3f3f5;--dim:#666}@media(prefers-color-scheme:dark){:root{--bg:#000;--fg:#f5f5f7;--card:#1c1c1e;--dim:#999}}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--fg);font:17px/1.55 -apple-system,system-ui,sans-serif}main{max-width:640px;margin:0 auto;padding:32px 16px}
h1{font-size:30px;margin:0 0 4px}h2{font-size:20px;margin:0 0 8px}section{background:var(--card);border-radius:20px;padding:20px;margin:16px 0}ol{margin:0 0 12px;padding-inline-start:22px}li{margin:6px 0}
.b{display:inline-block;background:var(--fg);color:var(--bg);border-radius:999px;padding:10px 18px;margin:4px 0;text-decoration:none;font-weight:600}.d{color:var(--dim);margin:0;font-size:15px}.d a,section p a{color:inherit}section p{margin:0 0 12px}article+article{margin-top:48px}"""
body = ""
for lang, (direction, title, lead, parts, more) in TEXT.items():
    body += f'<article lang="{lang}" dir="{direction}"><h1>{title}</h1><p>{e(lead)}</p><p class="d">{e(version)} ({e(build)})</p>'
    for head, steps, links in parts:
        body += f"<section><h2>{head}</h2>" + "".join(f"<p>{s}</p>" for s in steps) + f"{links}</section>"
    body += f'<p class="d">{more}</p></article>'
(folder / "index.html").write_text(f'<!doctype html><html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Install SimBridge</title><link rel="icon" href="icon.png"><style>{CSS}</style><main>{body}</main></html>\n')
# The guide to SideStore, with this source's link.
(folder / "sidestore.html").write_text((pathlib.Path(__file__).parent / "sidestore.html").read_text().replace("{{ADD}}", add))
