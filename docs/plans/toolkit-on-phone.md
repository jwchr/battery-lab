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
2. **cloudflared on the Mac.** It checks the signed Access token itself before passing a request on. If
   Access is removed or misconfigured by mistake, requests without a valid token stop here. We write no
   signature code. The tunnel is locally managed (`cloudflared tunnel create`), because one made in the
   Cloudflare dashboard ignores the Mac's config file. The check (`originRequest.access` with
   `required: true`, the bare team name and this application's audience tag) sits inside the host's own
   ingress rule, never only at the top of the file. The last ingress rule is `http_status:404`.
3. **The page.** It still listens on 127.0.0.1 only. It accepts one extra host name, read from a
   settings file on the Mac, and for that name also requires `Cf-Access-Authenticated-User-Email` to be
   the one address in that file (spaces trimmed, upper and lower case treated alike). The host must be a
   plain name: no scheme, port, path, space or `*`. With no file, a broken file or a bad value, only
   localhost works, as today.

Lock 3 is no protection from programs already running on the Mac: they can use localhost today.

## Changes in `tools/mac_dashboard.py`
- **Hosts:** each allowed host has one exact expected origin: `http://` for localhost, `https://` for
  the outside name. `do_POST` compares `Origin` with that. One-time form tokens stay as they are.
- **Headers on the outside name:** `Host`, `Sec-Fetch-Site` and the email header must each be there
  exactly once, and `Origin` too on a POST. Missing or doubled means 403. Today a missing
  `Sec-Fetch-Site` is let through; that stays for localhost only.
- **Who may open what (GET, outside name):**

  | `Sec-Fetch-Site` | Answer |
  |---|---|
  | `none` or `same-origin` | the page asked for |
  | `cross-site` or `same-site`, opening a whole page (`Sec-Fetch-Mode: navigate`, `Sec-Fetch-Dest: document`) | `/toolkit` gives the menu (200); every other known page redirects to `/toolkit` |
  | anything else | 403 |

  The second row is how the browser arrives after sign-in or from his private apps menu, and it keeps
  that label through redirects, so the menu itself has to answer it. The menu reads nothing. So a link
  on another website can't start a phone read. POST needs `same-origin`.
- **Slow reads:** the server becomes `ThreadingHTTPServer`, so a slow read can't block Stop or another
  page. One lock guards the form tokens and the one-time notice. A second lock allows one phone read at
  a time; another one says "The phone is busy with another reading" instead of waiting. Changes and
  copies keep the lock they have. Connections get a 30-second socket timeout.
- **Time limit:** Cloudflare gives up on a request after 125 seconds, and today's separate adb limits
  can add up to about that. Each page read gets one total limit of 90 seconds, then says the phone took
  too long. Copies already run in the background.
- **adb not running:** `phone.find()` lets `adb devices` start a server today. It will stop first and
  say the adb helper isn't running on the Mac.
- **Always the newest version** (Jeff, Dec 27, 2026: "all our apps should auto update"): when a page that
  was left open is looked at again, a few lines of script ask the Mac which version is running. If it
  changed, or the sign-in ran out, the page goes to the menu, freshly loaded. The menu, because reloading
  a tool would read the phone with no button pressed. If the Mac can't be reached, the page stays as it
  is. The content policy allows that one script by its hash and nothing else.
- Every page keeps `no-store` and the version stamp. Nothing visible is added except the outside address
  working.

## Starting by itself
A Mac restart stops the page today. Two launchd jobs, `install` and `remove` like the history backup:
the page, and a tunnel of its own. The tunnel is separate from the one another app uses, so neither can
break the other. Neither job starts adb. After a Mac restart a chat still has to start adb and reconnect
the phone; until then the page opens and says so.
- Like the history backup, the page job runs an installed copy, so switching branches can't break it.
  The installer writes the version stamp into that copy, since it has no git.
- Both jobs name every program by its full path. launchd doesn't look in Homebrew's folder.
- cloudflared runs at `--loglevel warn`. The page never logs a header or an address.
- To check on the Mac before relying on it: a page started by launchd can still reach adb and the photo
  folder (macOS has privacy prompts for programs started that way).

## Where private files live
The page's settings, the tunnel config, the tunnel's credentials file and the logs go in
`~/Library/Application Support/Battery Lab/`, next to the toolkit's other private files: folder 0700,
files 0600, outside git and every synced folder. The installer sets this and stops if it can't.

## What stays out of git
The host name, the email, the team name, the audience tag, the tunnel ID and its credentials file. The
repo is public. Tests use `toolkit.example.com` and `john@example.com`.

## Order of going live
1. Code merged, tests passing, both reviewers done.
2. Jeff's OK for the address and the sign-in rule.
3. Create the Access application and its rule **before** any DNS record, as Cloudflare advises.
4. Create the tunnel and write `web.json`, the one settings file for the page and the tunnel. The
   installer writes the tunnel's config with lock 2 from it and runs `cloudflared tunnel ingress validate`.
5. Point the tunnel at a stand-in page that only says "hello" and counts requests. Start the tunnel job
   and add the DNS record. cloudflared reads its config only when it starts, so every change below is made
   with `web.py install tunnel`, which writes the config and restarts the job. Then check from outside:
   - signed out, or with a made-up token: refused, count stays 0
   - **lock 2 by itself:** with a wrong audience tag in the config, a real signed-in session is refused
     by cloudflared and the count stays 0. Cloudflare's own check passes that session, so only this
     shows that lock 2 works.
   - with the right tag, the same session gets through
6. Install and start the page job, in place of the stand-in on the same port. The page
   reads `web.json` only when it starts, so run `web.py install page` again after each change to it. Check:
   - signed out: every path shows the sign-in, no page content
   - another email in the settings file: refused by the page
   - Jeff signs in on his phone and opens a read-only tool
7. Add the address to his private apps menu.

**Off switch:** `remove` stops the running tunnel and page and deletes both jobs, then checks that they
are gone. The address stops working at once. The DNS record and the Access application stay on
Cloudflare until deleted there. The page can still be started by hand on localhost.

## Tests (each shown to fail on a planted wrong result)
- Settings: no file, a broken one, an empty value, or a host with a scheme, port, path or `*`: the
  outside name gets 403 and localhost works. `John@Example.com` matches `john@example.com`.
- Outside name with no email header or another email: 403, and no phone command runs.
- Outside name with `Host`, `Origin`, `Sec-Fetch-Site` or the email header missing or doubled: 403.
- Outside name with an `http://` origin or a localhost origin: POST refused.
- Opening a whole page, `cross-site` and `same-site`: `/toolkit` answers 200 with no redirect; a tool, a
  change page and `/` redirect to it, and no phone command runs.
- `cross-site` image, script or iframe requests to `/toolkit` and to a tool: 403.
- Localhost: same answers as before, apart from the busy, time-limit and adb messages.
- During a slow read, Stop and the menu still answer, a second read says busy, and a form token used by
  two requests at once works once.
- No adb server: the page says so and none is started.
- A page left open goes to the menu after a new version or an ended sign-in, stays put otherwise, and
  reads nothing from the phone (also tried in a real browser).
- Tunnel config, read back as data: the check is inside the host's ingress rule with `required` true, a
  bare team name and a non-empty audience tag, and the last rule is 404. The installer refuses to write
  it if any of these is missing.
- Installed jobs: full program paths, private file permissions, and `remove` leaves nothing running.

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
