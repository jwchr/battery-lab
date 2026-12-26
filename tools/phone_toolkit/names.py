"""Plain names for apps. Android gives adb only package names, so well-known ones are listed here."""

KNOWN = {
    "com.google.android.gms": "Google Play services", "com.android.vending": "Google Play Store",
    "com.google.android.gm": "Gmail", "com.google.android.apps.maps": "Google Maps",
    "com.google.android.youtube": "YouTube", "com.google.android.apps.photos": "Google Photos",
    "com.google.android.apps.messaging": "Google Messages", "com.google.android.calendar": "Google Calendar",
    "com.google.android.googlequicksearchbox": "Google app", "com.google.android.apps.docs": "Google Drive",
    "com.google.android.dialer": "Phone by Google", "com.google.android.contacts": "Google Contacts",
    "com.google.android.apps.walletnfcrel": "Google Wallet", "com.google.android.keep": "Google Keep",
    "com.google.android.apps.chromecast.app": "Google Home", "com.google.android.projection.gearhead": "Android Auto",
    "com.android.chrome": "Chrome", "com.google.android.webview": "Android web view",
    "com.whatsapp": "WhatsApp", "com.facebook.katana": "Facebook", "com.facebook.orca": "Messenger",
    "com.instagram.android": "Instagram", "com.spotify.music": "Spotify", "com.netflix.mediaclient": "Netflix",
    "com.amazon.mShop.android.shopping": "Amazon Shopping", "com.microsoft.office.outlook": "Outlook",
    "com.openai.chatgpt": "ChatGPT", "com.anthropic.claude": "Claude", "com.samsung.android.app.aodservice":
    "Samsung Always On Display", "com.samsung.android.messaging": "Samsung Messages",
    "com.sec.android.app.launcher": "Samsung home screen", "com.sec.android.app.camera": "Samsung Camera",
    "com.sec.android.gallery3d": "Samsung Gallery", "com.android.systemui": "Status bar and lock screen",
    "com.android.phone": "Phone calls", "com.android.settings": "Settings", "android": "Android system",
    "com.batterylab.personal": "Battery Lab",
}
SYSTEM = {0: "Android core", 1000: "Android system", 1001: "Phone and mobile data", 1002: "Bluetooth",
          1013: "Sound and video", 1010: "Wi-Fi", 1021: "GPS", 1027: "NFC", 1041: "Sound", 1047: "Camera",
          1073: "Network", 2000: "Connected computer (adb)"}


def app(package):
    """(plain name, package). The plain name is the package itself when it isn't a well-known app."""
    return KNOWN.get(package, package), package


def owner(uid, by_uid):
    """The same for a uid, given {uid: [packages]}. Apps that share a uid are named together, three at most."""
    if uid in SYSTEM:
        return SYSTEM[uid], ""
    packages = sorted(by_uid.get(uid, []), key=lambda p: (p not in KNOWN, len(p)))
    if not packages:
        # Android's ranges for ad code (20000 up) and for processes it walls off (90000 up). Neither is an app.
        apart = 20_000 <= uid < 30_000 or uid >= 90_000
        return (f"Android part {uid}" if uid < 10_000 else
                "Part of an app, run separately" if apart else "An app that was removed"), ""
    shown, more = packages[:3], len(packages) - 3
    return (", ".join(app(p)[0] for p in shown) + (f" and {more} more" if more > 0 else ""),
            ", ".join(p for p in shown if p in KNOWN))
