"""Builds blocklist.txt (one site per line) for the SK browsers from the StevenBlack hosts list (MIT licence):
ads, trackers and malware sites. Run at build time so every release has a fresh list.

    python tools/make_blocklist.py OUT [OUT ...]
"""
import sys
import urllib.request

URL = "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts"
# never block these (the apps themselves need them)
KEEP = {"archive.org", "commons.wikimedia.org", "upload.wikimedia.org", "workers.dev", "github.com",
        "githubusercontent.com", "youtube.com", "www.youtube.com", "m.youtube.com", "googlevideo.com",
        "accounts.google.com", "google.com", "www.google.com", "duckduckgo.com"}


def main(outs):
    req = urllib.request.Request(URL, headers={"User-Agent": "SK-build"})
    text = urllib.request.urlopen(req, timeout=60).read().decode("utf-8", "ignore")  # noqa: S310 - fixed URL
    sites = set()
    for line in text.splitlines():
        parts = line.split("#", 1)[0].split()
        if len(parts) >= 2 and parts[0] in ("0.0.0.0", "127.0.0.1"):
            d = parts[1].strip().lower().rstrip(".")
            if d and d not in ("localhost", "0.0.0.0", "local", "broadcasthost") and "." in d and d not in KEEP:
                sites.add(d)
    if len(sites) < 20000:
        raise SystemExit(f"blocklist looks wrong: only {len(sites)} sites")
    body = "# SK browser blocklist — from StevenBlack/hosts (MIT licence)\n" + "\n".join(sorted(sites)) + "\n"
    for out in outs:
        with open(out, "w", encoding="utf-8", newline="\n") as f:
            f.write(body)
    print(f"blocklist: {len(sites)} sites -> {', '.join(outs)}")


if __name__ == "__main__":
    main(sys.argv[1:] or ["blocklist.txt"])
