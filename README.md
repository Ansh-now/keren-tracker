<p align="center">
  <img src="assets/logo.svg" alt="KEREN Tracker logo" width="120">
</p>

<h1 align="center">KEREN Tracker</h1>

<p align="center">
  <b>Your own live location tracker — no third-party tracking service.</b><br>
  An Android app reports GPS to a tiny Python server you host yourself.
  Family opens one private link and sees the live map, place name,
  postcode, battery level and location history.
</p>

<p align="center">
  <img alt="License: MIT" src="https://img.shields.io/badge/license-MIT-green">
  <img alt="Server: Python 3.9+" src="https://img.shields.io/badge/server-Python%203.9%2B-blue">
  <img alt="App: Android" src="https://img.shields.io/badge/app-Android-3DDC84">
  <img alt="Self-hosted" src="https://img.shields.io/badge/self--hosted-yes-orange">
</p>

## Watch it in real life

I built this tracker with AI help and used it on a solo trip — family
followed my live location the whole way. Watch the story:

<p align="center">
  <a href="https://youtu.be/ClHh5kPIRBM">
    <img src="https://img.youtube.com/vi/ClHh5kPIRBM/maxresdefault.jpg" alt="A Day with Muse & My KEREN Tracker — Ghaziabad Vlog" width="640">
  </a>
  <br>
  <a href="https://youtu.be/ClHh5kPIRBM"><b>▶ A Day with Muse &amp; My KEREN Tracker | Ghaziabad Vlog</b></a>
</p>

## Why I built it

People use AI to make PDFs and photos. I used it to solve a real problem:
travelling alone, with family worried at home. KEREN Tracker runs on a
small 1 GB RAM server, costs almost nothing, and keeps location data on
**my** server — not on a company's cloud.

- 📍 **Live map for family** — place, postcode, coordinates, battery, history log
- 🔋 **Battery friendly** — update every 75 m while moving, every 10 min while still
- 📩 **SMS trigger** — family texts a keyword + PIN, phone replies with location and rings
- 🏠 **Home zone** — the map labels when you are home
- 🔒 **Private by design** — token-protected links, data only on your server

## How it works

```
Android phone (app)  --HTTPS-->  Your server (server/tracker.py)
                                      |
Family browser  <--- private link ----+  live map + location history
```

- **Battery friendly:** while moving, an update is sent every 75 metres;
  while stationary, every 10 minutes. Points are queued on the phone while
  offline and sent when internet returns.
- **SMS trigger (optional):** family can text a keyword + PIN to the phone;
  it replies with its location, rings, and switches to fast emergency
  updates until someone texts `STOP`.
- **Home zone:** mark the current place as Home from the app; the map page
  then labels that zone.

## 1. Run the server

Requirements: Python 3.9+ (standard library only, nothing to install).

```bash
cd server
cp tokens.example.txt tokens.txt
# Edit tokens.txt: set REPORT_TOKEN and VIEW_TOKEN to long random values.
# Generate one with:  python3 -c "import secrets; print(secrets.token_urlsafe(32))"
chmod 600 tokens.txt
python3 tracker.py
```

The server listens on `127.0.0.1:8095` by default (set `TRACKER_PORT` to
change it). Put it behind your own HTTPS reverse proxy (Caddy, nginx, a
Cloudflare/Tailscale tunnel, ...) so it is reachable from the phone, for
example at `https://example.com/tracker`.

### How I actually run it (my setup)

This is the exact setup running in the video — a small cloud VM plus
Tailscale Funnel, so I never had to buy a domain or open ports:

1. **A small Google Cloud VM** — an `e2-micro` instance (1 GB RAM) on
   Google Cloud's free tier is more than enough; the server is a single
   Python file using only the standard library. Any small Linux VPS or a
   home server works the same way. To create the same VM I use:

   1. Open [Google Cloud Console](https://console.cloud.google.com/) and
      create a project (a billing account is required even for the free
      tier; the `e2-micro` in an eligible US region is free).
   2. Go to **Compute Engine → VM instances → Create instance**.
   3. Name it anything (for example `keren-core`).
   4. Region: choose a free-tier eligible region such as `us-central1`,
      `us-east1` or `us-west1`.
   5. Machine configuration: **E2** series, machine type **e2-micro**
      (2 vCPU shared, **1 GB RAM**).
   6. Boot disk: **Ubuntu 24.04 LTS**, disk type **Standard persistent
      disk** (`pd-standard`), **30 GB**. ⚠️ The console defaults to
      *Balanced* disk — Balanced and SSD disks are **not** free and
      bill from day one. Change it to Standard.
   7. Leave the firewall HTTP/HTTPS boxes **unchecked**, and under
      **Advanced options → Networking**, set the external IPv4 address
      to **None** if you will use Tailscale — an external IPv4 address
      is billed hourly and is the most common surprise charge on a
      "free" VM. Tailscale Funnel below exposes the tracker, so no
      public ports or public IP are needed.
   8. Click **Create**, then connect with the **SSH** button in the
      console (or your own SSH key).

   That 1 GB is plenty: the tracker server uses only a few tens of MB,
   and the location history database stays small (hundreds of points
   are well under 1 MB).

   **Why is it free, and what exactly is free?** Google Cloud's
   *Always Free* tier includes one `e2-micro` VM per month in eligible
   US regions (`us-central1`, `us-east1`, `us-west1`), plus 30 GB of
   standard persistent disk and a limited amount of outbound data
   transfer. Google offers this so developers can learn and run small
   projects on Google Cloud. It is free only inside those limits:
   a bigger machine, a non-eligible region, a larger/premium disk or
   heavy outbound traffic will be billed. So select exactly:
   **e2-micro (1 GB RAM) + Ubuntu 24.04 + 30 GB standard disk + an
   eligible US region**, set a billing budget alert in the console,
   and the tracker itself costs ₹0/month. Tailscale's personal plan
   and Funnel are also free for this use.
2. **Run the tracker as a service** so it restarts on boot:

   ```bash
   sudo tee /etc/systemd/system/keren-tracker.service > /dev/null <<'EOF'
   [Unit]
   Description=KEREN Tracker server
   After=network.target

   [Service]
   WorkingDirectory=/home/YOUR_USER/tracker
   ExecStart=/usr/bin/python3 /home/YOUR_USER/tracker/tracker.py
   Restart=always

   [Install]
   WantedBy=multi-user.target
   EOF
   sudo systemctl enable --now keren-tracker
   ```

3. **Install Tailscale on the VM** and sign in:

   ```bash
   curl -fsSL https://tailscale.com/install.sh | sh
   sudo tailscale up
   ```

4. **Expose it with Tailscale Funnel** — this gives you a public HTTPS
   URL like `https://your-machine.your-tailnet.ts.net` with a valid
   certificate, no domain or port-forwarding needed:

   ```bash
   sudo tailscale funnel --bg --set-path /tracker 8095
   ```

   (Enable Funnel for your tailnet first in the Tailscale admin console:
   *DNS → HTTPS Certificates*, and allow Funnel in your ACLs.)

5. **Use that URL in the app:** Server URL =
   `https://your-machine.your-tailnet.ts.net/tracker`, and share the
   family link `.../tracker/view?t=VIEW_TOKEN` privately.

That is the whole infrastructure: one tiny VM, one Python file, one
Funnel URL. Location history stays in `tracker.db` on that VM.

Tokens can also be supplied as environment variables instead of the file:
`REPORT_TOKEN`, `VIEW_TOKEN`, and optionally `STATUS_TOKEN`.

### Server links

| Link | Who uses it |
| --- | --- |
| `https://example.com/tracker/view?t=VIEW_TOKEN` | Family — live map + history. Share this link privately. |
| `https://example.com/tracker/report?t=REPORT_TOKEN` | Optional browser-based reporter (no app needed). |
| `GET /tracker/api/status?t=STATUS_TOKEN` | Optional JSON status for your own automation. |

Never publish these links or tokens. Anyone with the view link can see the
live location.

## 2. Build and install the Android app

Requirements: Android Studio, or JDK 17 + Android SDK (compile SDK 34).

```bash
cd android-reporter
# If the Gradle wrapper is missing in your copy, generate it once:
gradle wrapper --gradle-version 8.7
./gradlew assembleRelease
# APK: app/build/outputs/apk/release/app-release-unsigned.apk
```

Sign the APK with your own keystore before installing it on a phone
(Android Studio: *Build → Generate Signed App Bundle / APK*). Keep your
keystore and its password out of git — `.gitignore` already excludes them.

### Installing the APK: Play Protect will warn you — here is why

This app is **not on the Google Play Store**, so you install the APK
directly (sideloading). When you do, Google Play Protect will very
likely block or warn about the install, for two honest reasons:

1. **Unknown source / unknown developer.** Play Protect trusts apps
   from the Play Store. An APK you built and signed yourself is not in
   Google's database, so Android treats it as unrecognised.
2. **Sensitive permissions.** The app asks for background location
   ("Allow all the time") and optionally SMS — exactly the permissions
   spyware abuses. Play Protect is right to be suspicious of any app
   asking for them outside the Play Store.

That warning does not mean this app is malware — the full source code
is in this repository, and you built the APK from it yourself. But
never take that on faith from any project, including this one: read
the code (it is small), or give it to your AI agent to audit first.

To install your own build:

1. Copy the APK to the phone and tap it.
2. If Android says installs from this source are blocked, allow
   **Install unknown apps** for your file manager/browser
   (*Settings → Apps → Special access → Install unknown apps*).
3. If Play Protect blocks it ("Blocked by Play Protect" /
   "Unsafe app blocked"), tap **More details → Install anyway** if
   shown. On some phones there is no "Install anyway" until you
   temporarily turn Play Protect scanning off:
   *Play Store → profile icon → Play Protect → ⚙️ Settings →
   turn off "Scan apps with Play Protect"*, install the APK, then
   **turn Play Protect back on immediately**.
4. Grant permissions inside the app: Location → **Allow all the
   time**, Notifications, and SMS only if you use the SMS trigger.

⚠️ Turn Play Protect back on after installing, and only ever do this
for APKs you built yourself from source you have checked. Disabling
Play Protect for random APKs from the internet is how phones get
compromised.

## 3. Set up the app

Open the app and tap the **?** (Tips) button at the top right for the same
guide inside the app.

| Field | What to enter |
| --- | --- |
| **Server URL** | Address of your tracker server, e.g. `https://example.com/tracker`. Replace the `YOUR_SERVER_URL` placeholder with your real address. |
| **Report token** | The `REPORT_TOKEN` value from your server `tokens.txt`. Keep it secret. |
| **SMS trigger keyword** | Optional. A word family can text you, e.g. `TRACKME`. |
| **SMS PIN** | Optional. 4–6 digit PIN sent with the keyword, e.g. `TRACKME 1234`. |

Then:

1. Tap **Grant permissions** and allow Location → **Allow all the time**,
   Notifications, and SMS (only needed for the SMS trigger).
2. Tap **Save settings**, then **Start sharing**.
3. At home, tap **Set current place as Home** once.
4. In Android app settings, set **Battery → Unrestricted** so sharing is
   not stopped in the background.

## Privacy and safety

- Location data is stored only in `server/tracker.db` on your server.
- The map page and history are protected by `VIEW_TOKEN`; the phone reports
  with `REPORT_TOKEN`. Use long random tokens and HTTPS.
- Reverse geocoding (place name / postcode) uses OpenStreetMap Nominatim;
  coordinates are sent there to look up the place name.
- Only track a phone whose owner knows and agrees. This project is meant
  for family safety with consent — for example, a solo trip where family
  can check in without repeated phone calls.

## Set it up with your AI agent

This whole project was built by describing the problem to an AI agent
(Muse) and testing on a real phone and server. You can do the same:
clone this repository, give it to your agent, and ask it to follow the
setup guide above — create the free VM, install Tailscale, enable
Funnel, generate tokens, build the app and test the family link with
you. Every step in this guide is written so an agent (or a human) can
follow it end to end.

Built with Muse — if you want to try it, my referral code is
**QUT3ZG**.

## Project layout

```
android-reporter/   Android app (Kotlin, no Google Play services needed)
server/tracker.py   Server: API + live map/history page + browser reporter
assets/logo.svg     App logo
```
