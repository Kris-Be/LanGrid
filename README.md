# LanGrid

A live wall of every device on your Wi-Fi network, for Android.

LanGrid finds every device in your local IP range, then pings all of them
several times per second and shows each one as a coloured tile:

| Colour | Meaning |
|---|---|
| green | answering, faster than the threshold, no recent loss |
| orange | slow, some recent packet loss, or 1–2 missed pings |
| red | 3 or more missed pings in a row |
| grey | no answer for more than 15 s |

Each tile shows the IP, the device name (from your router's DNS), the last ping
time, loss over the last 25 pings, and a graph of the last 60 pings.

## Buttons

* **Rescan subnet**: looks for new devices. Devices already on the wall stay,
  even when they're grey.
* **IP range**: the range to watch. Empty means it's taken from the Wi-Fi
  connection. Accepts `192.168.1.0/24`, `192.168.1.x` and the like (up to /20).
* **Portscan** (off by default): checks each device for 28 common ports (web
  pages, Home Assistant, Node-RED, Grafana, InfluxDB, ESPHome, MQTT, RTSP,
  VNC, SSH, Modbus, …) and adds chips to the tiles. **Solid chip** = has a web
  page, tap to open it in your browser. **Outline chip** = port open but no web
  page (tap says what it is, or opens rtsp/vnc/ssh in an installed app). Tap a
  tile for the full list.
* **⚙**: ping interval and the orange threshold.

> Only port-scan networks you own or are allowed to test. On office, school or
> hotel networks a port scan can trigger security monitoring.

Pinging pauses when the app is in the background; the screen stays on while
it's open. No accounts, no analytics, no internet access beyond your own
network.

## How it works

* Pings use Android's unprivileged ICMP "ping socket" (`SOCK_DGRAM` /
  `IPPROTO_ICMP`), so no root is needed. One sender thread schedules all pings,
  one receiver thread matches replies by source IP and sequence number, and
  timestamps are taken outside any lock so drawing can't distort RTTs.
* The wall is one custom-drawn view, redrawn at 20 fps.
* Port check: TCP connect to each port, then `GET /` on web ports. A port counts
  as a web page if it answers with HTML, a redirect or a login prompt.
  Self-signed HTTPS certificates are accepted for this probe only.

Plain Kotlin and the Android framework, no third-party libraries. Minimum
Android 8.0.

## Install

Download `langrid.apk` from the latest
[release](../../releases/latest) and open it on your phone (allow installs
from your browser or file manager when asked).

## Build

```
./gradlew assembleDebug
```

Release builds are made by GitHub Actions and signed with a key stored in the
repository's secrets (`SIGNING_KEYSTORE_B64`, `SIGNING_PASSWORD`).

## License

MIT
