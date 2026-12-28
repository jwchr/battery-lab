# Plan: open the Phone Toolkit in the phone's browser, with Google sign-in

Status: plan for review. Risky (privacy, security, a page that can change the phone gets an internet
address), so it is reviewed before any code. Jeff asked for it on Dec 27, 2026: "make it load in my
phone's browser. Just use my Google sign-in." Creating the address and the sign-in rule waits for his
OK on a clear summary.

## What it is
The page and the 12 tools stay on the Mac. The phone's browser reaches them through a Cloudflare
Tunnel (an outgoing link from the Mac, so no router port is opened). Cloudflare Access stands in front
and asks for Google sign-in. Only Jeff's own Google account gets through. Two of his other apps already
use this sign-in.

The Mac must be on and awake. The page opens from anywhere, but a tool that reads or changes the phone
still needs the phone on the home Wi-Fi with Wireless debugging on, and says so if it isn't.
Cloudflare decrypts the traffic on its way through, so it could technically see what the pages show.

## Three locks
1. **Cloudflare Access.** Allow rule: one exact email, Google as the only sign-in method, 24-hour
   session. Everyone else is refused. No bypass or "everyone" rule. The application has a plain name
   that says nothing about what is behind it.
2. **cloudflared on the Mac.** The ingress rule sets `originRequest.access` (`required: true`, the team
   name and this application's audience tag), so it checks the signed Access token itself before
   passing a request on. If Access is removed or misconfigured by mistake, requests without a valid
   token stop here. We write no signature code. The last ingress rule is `http_status:404`.
3. **The page.** It still listens on 127.0.0.1 only. It accepts one extra host name, read from a
   settings file on the Mac, and for that name also requires `Cf-Access-Authenticated-User-Email` to be
   the one address in that file. With no file, a broken file or an empty value, only localhost works,
   as today.

Lock 3 is no protection from programs already running on the Mac: they can use localhost today.

## Changes in `tools/mac_dashboard.py`
- **Hosts:** each allowed host has one exact expected origin: `http://` for localhost, `https://` for
  the outside name. `do_POST` compares `Origin` with that. One-time form tokens stay as they are.
- **Coming back from sign-in:** the browser then arrives with `Sec-Fetch-Site: cross-site`, which the
  page refuses today, so the first visit after every sign-in would fail. On the outside name such a GET
  gets a redirect to `/toolkit`, the menu, which reads nothing. Only the menu itself may be opened that
  way. So a link on another website still can't start a phone read. POST stays same-origin only.
- **Slow reads:** Cloudflare gives up on a request after 125 seconds. The builder times each of
  the tools on the outside address. One that can come near that gets the "working" page the photo copy
  already has.
- **One visitor at a time:** the server handles one request at a time, so a stuck connection could
  block it. Requests get a socket timeout.
- Every page keeps `no-store`, the same content policy and the version stamp. Nothing visible is added
  except the outside address working.

## Starting by itself
A Mac restart stops the page today. Two launchd jobs, `install` and `remove` like the history backup:
the page, and a tunnel of its own. The tunnel is separate from the one another app uses, so neither can
break the other. Neither job starts adb. If the adb server isn't running, the page says so.
To check on the Mac before relying on it: a page started by launchd can still reach adb and the photo
folder (macOS has privacy prompts for programs started that way).

## What stays out of git
The host name, the email, the team name, the audience tag, the tunnel ID and its credentials file. The
repo is public. Tests use `toolkit.example.com` and `john@example.com`.

## Order of going live
1. Code merged, tests passing, both reviewers done.
2. Jeff's OK for the address and the sign-in rule.
3. Create the Access application and its rule **before** any DNS record, as Cloudflare advises.
4. Create the tunnel, write its config with lock 2, run `cloudflared tunnel ingress validate`.
5. Add the DNS record, then check from outside:
   - signed out: every path shows the sign-in, no page content
   - a request that skips the sign-in, or carries a made-up token: refused
   - a wrong email in the settings file: refused by the page
   - Jeff signs in on his phone and opens a read-only tool
6. Add the address to his private apps menu.

**Off switch:** `remove` stops the tunnel, and the address stops working at once. The localhost page
stays.

## Tests (each shown to fail on a planted wrong result)
- No settings file, a broken one, an empty host or an empty email: the outside name gets 403.
- Outside name with no email header, another email, or two email headers: 403, and no phone command runs.
- Outside name with an `http://` origin, a localhost origin or none: POST refused.
- Cross-site GET to a tool, to a change page or to `/`: redirect to the menu, and no phone command runs.
- Localhost behaves exactly as before.
- Generated tunnel config: contains `required: true`, a non-empty audience tag and team name, and ends
  in the 404 rule. The installer refuses to write it if any of them is missing.

## Not included
A page of its own on Cloudflare, sharing with other people, a password of our own, notifications, or
opening adb to the internet.

## Checked before building (Dec 27, 2026)
- [Cloudflare Tunnel](https://github.com/cloudflare/cloudflared): Apache-2.0, active, already installed
  and running on this Mac for another app. Used.
- [Cloudflare Access](https://developers.cloudflare.com/cloudflare-one/): on the account Jeff already
  has, no new sign-up. Used, including cloudflared's own
  [token check](https://developers.cloudflare.com/cloudflare-one/access-controls/applications/http-apps/authorization-cookie/validating-json/).
- Tailscale: not used: Jeff decided against it on Dec 2, 2026.
- Google sign-in written into the page itself: not used. It needs its own Google app registration, a
  secret on the Mac and session code we would have to maintain.
