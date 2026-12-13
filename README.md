# WiZ Screen Sync

Make your smart bulbs follow whatever is on your screen. Pick a monitor, pick your bulbs, press **Start**.
Everything is controlled from a local WebUI, and every command goes to the bulbs **directly over your LAN**. No cloud, no accounts while it runs.

Works with **Philips WiZ** bulbs (local UDP) and **Wipro / Tuya** colour bulbs (local Tuya protocol), including both at the same time.

![Dashboard](docs/screenshots/dashboard.png)

> Screenshots use the built-in demo mode (fake screen, fake bulbs), so no real desktop or network details are shown.

## Features

- **Multi-monitor.** Choose which display to sync, with a live preview, and switch while it runs.
- **Several bulbs at once, mixed brands.** WiZ and Wipro/Tuya together, each with its own on/off tick.
- **Screen zones per bulb.** Whole screen, left, right, top, bottom or centre. Put one lamp on each side of the TV and each follows its half.
- **Four colour modes.** *Average*, *Dominant* (most populous colour, ignoring near-black), *Brightest* (brightest 5% of pixels) and *Saturated* (most vivid 5%).
- **Ignore black bars.** Letterbox/pillarbox bars are trimmed before colour is picked, so movies don't go dim.
- **Presets.** One click for *Movie*, *Gaming*, *Ambient* and *Party*.
- **Low latency.** Up to 30 updates/s, rate-independent smoothing, and **latency compensation** that predicts where the colour is heading to cancel the bulb's own response time.
- **Brightness control.** Follow the screen (with a minimum floor) or hold a fixed level, plus a saturation boost.
- **Real white for whites and greys.** Near-neutral colours switch the bulbs to their white LEDs (2700 to 6500 K, following the screen's tint) instead of mixing RGB, which looks purple. Whites, greys and blacks dim with the screen (black goes down to 1%, close to off) even when the minimum floor is 100%; the floor still applies to colours.
- **When I press Stop.** Leave the bulbs alone, set warm white, or turn them off.
- **Discovery.** One button finds WiZ and Tuya bulbs on your network.
- **Health check and re-find.** *Check bulbs* asks every bulb if it is there. When the router gives a bulb a new address, it is found again (WiZ by MAC address, Wipro/Tuya by device ID) and moved, instead of silently going dark. This also runs before every Start.
- **Music mode.** *Follow: Music* drives the bulbs from sound instead of the screen: bass is red, mids green, treble blue, and loudness sets brightness. See [Music mode](#music-mode).
- **Install as an app.** In Chrome or Edge, use *Install WiZ Screen Sync* in the address bar to give it its own window and Dock icon.
- **Secrets stay local.** Tuya local keys live only in `config.json` (mode 600) and are never sent back to the browser.
- **Demo mode.** `WIZSYNC_DEMO=1` runs the whole UI against a synthetic screen and fake bulbs, so you can try it with no hardware.

## Quick start

```bash
git clone https://github.com/shreyaskothakonda/wiz-connected-screen-sync.git
cd wiz-connected-screen-sync
./start.command   # sets itself up on first run, starts the server and opens it in your browser
```

On macOS you can also just **double-click `start.command`** in Finder. Close its window or press Ctrl-C to stop.
`./run.sh` starts the server without opening a browser. `PORT=8001 ./start.command` uses another port.

1. Open <http://127.0.0.1:8000> and press **Discover**, then add your bulbs.
2. Tick the bulbs to include, choose a monitor, press **Start**.
3. **macOS:** grant *Screen Recording* to the terminal (or app) that runs the server, in System Settings → Privacy & Security.

Try it without any hardware:

```bash
WIZSYNC_DEMO=1 .venv/bin/uvicorn app.main:app --port 8001
```

## Bulb setup

### Philips WiZ
Uses the bulb's local UDP API (port 38899). In the WiZ app enable **Settings → Security → Allow local communication**. Nothing else is needed. Discover adds the bulb in one click.

### Wipro / Tuya
Wipro smart bulbs are Tuya devices, controlled locally with [`tinytuya`](https://github.com/jasonacox/tinytuya). Each bulb has a unique **local key** that only your Tuya account holds, so you fetch it once:

1. Create a free project at [iot.tuya.com](https://iot.tuya.com) (*Cloud → Development*) in your region's data centre, and enable the **IoT Core** and **Authorization Token Management** APIs.
2. Under the project's **Devices** tab choose *Link App Account* and scan the QR code with the Wipro Next / Smart Life app.
3. Run the wizard and give it the project's Access ID, Access Secret, any Device ID, and your region:
   ```bash
   .venv/bin/python -m tinytuya wizard
   ```
4. Discover finds the bulb's IP, device ID and protocol version for you. Paste the **local key** from the wizard's output into the add-bulb form.

![Add a Wipro bulb](docs/screenshots/add-wipro-bulb.png)

Notes: the bulb must be a colour (RGB) model. If commands time out, close the Wipro app on your phone, since some firmware allows one controller at a time. Re-pairing the bulb in the app generates a new key.

## Tuning for speed

The bulb itself takes roughly 100-150 ms to apply a command, which no software can remove. What the app can do:

| Setting | Effect |
| --- | --- |
| Updates per second (30) | Fresher colour; WiZ bulbs handle 30/s without queuing |
| Smoothing (0.1) | Lower is snappier; higher hides flicker on fast cuts |
| Latency compensation (100 ms) | Sends where the colour will be after the bulb's delay; try 0-200 |

## How it works

```
screen (mss) or HDMI capture (OpenCV) ─▶ crop black bars ─▶ per-zone colour extraction ─▶ saturation ─▶ smoothing
                                                                         │
                       WiZ: UDP setPilot ◀──────── bulbs ◀──── lead prediction
                       Tuya: tinytuya (worker thread, latest frame wins)
```

- `app/capture.py` multi-monitor capture (`mss`), the camera / HDMI-capture source (`WIZSYNC_SOURCE=camera`) and the demo capturer
- `app/color.py` extraction modes, black-bar and zone crops, smoothing
- `app/engine.py` settings, presets and the sync loop (one pipeline per zone)
- `app/bulb.py` WiZ UDP client, Tuya client, discovery
- `app/main.py` FastAPI app and API; `app/static/index.html` is the whole UI (no build step)

## Raspberry Pi HDMI sync box

The same app runs headless on a Raspberry Pi 4 as a sync box for anything plugged into the TV (consoles, Apple TV, Fire Stick).
The Pi has no HDMI *input*, so an HDMI splitter feeds a copy of the picture to a cheap HDMI-to-USB capture dongle, which the app reads like a webcam.

```
HDMI source ─▶ 1×2 HDMI splitter ─┬─▶ TV (4K / HDR untouched)
                                  └─▶ HDMI-to-USB dongle ─▶ Pi 4 (this app) ─▶ WiZ / Tuya bulbs over Wi-Fi
```

**Parts**

| Part | Notes |
| --- | --- |
| Raspberry Pi 4 (2 GB is fine) | Raspberry Pi OS Lite 64-bit, on your Wi-Fi/LAN with the bulbs |
| HDMI splitter **with downscaling** | Must pass 4K60 HDR to the TV while putting out 1080p on the second port (EZCoo / OREI "4K to 1080p scaler" splitters). A plain mirror splitter forces the TV down to 1080p or fails HDCP. |
| HDMI-to-USB capture dongle | Any MacroSilicon MS2109 stick (~$10). Shows up as `/dev/video0`; 640×480 MJPEG is all the app needs. Plug it into a blue USB 3 port. |
| Two short HDMI cables | Source → splitter, splitter → dongle |

**Install** (on the Pi, once)

```bash
git clone https://github.com/shreyaskothakonda/wiz-connected-screen-sync.git
cd wiz-connected-screen-sync
bash pi/install.sh
```

The script installs the system packages, creates the virtualenv, adds you to the `video` group and installs a
`wiz-screen-sync` systemd service that starts on boot with `WIZSYNC_SOURCE=camera` and listens on the LAN.
Then open `http://<pi-hostname>.local:8000` from your phone or laptop, press **Discover**, tick the bulb, pick **Input 1** and press **Start**.
Settings persist in `config.json` on the Pi, so it keeps syncing after a reboot with no browser open.

```bash
journalctl -u wiz-screen-sync -f          # logs
sudo systemctl restart wiz-screen-sync    # after git pull
v4l2-ctl --list-devices                   # is the dongle seen?
```

**Camera-mode knobs** (environment, set in the service file)

| Variable | Default | Use |
| --- | --- | --- |
| `WIZSYNC_SOURCE=camera` | screen | Read a V4L2/USB device instead of this machine's displays. Also works on a laptop with a webcam pointed at the TV. |
| `WIZSYNC_CAMERA_SIZE` | `640x480` | Frame size requested from the dongle. Higher buys nothing for colour and costs CPU. |
| `WIZSYNC_CAMERA_FOURCC` | `MJPG` | Pixel format. Dongles only do 30 fps over USB 2 in MJPEG; use `YUYV` to skip JPEG decoding on a real webcam. |
| `WIZSYNC_CAMERA_PROBE` | `8` | How many `/dev/videoN` nodes to try. Dongles expose a second metadata-only node, which is skipped automatically. |

**Expectations**

- Latency is the bulb's own 100-150 ms plus about 50 ms for splitter + capture; the *Latency compensation* slider hides most of it.
- HDR sources come out of the splitter slightly washed out; nudge *Saturation* up (1.5-1.8) to compensate.
- Dolby Vision often fails through cheap splitters; HDR10 is the safe target.
- A dongle with no signal shows a blue "No Signal" frame, so the bulb goes blue when the source sleeps. Set *When I press Stop* and stop the sync, or turn the source off last.

## Music mode

Pick *Follow: Music* and the input to listen to. A microphone works out of the box (macOS asks for microphone access the first time). To follow the Mac's own sound with no microphone:

1. Install the free [BlackHole 2ch](https://existential.audio/blackhole/) driver (`brew install blackhole-2ch`).
2. In *Audio MIDI Setup*, create a *Multi-Output Device* that ticks both your speakers and BlackHole 2ch, and choose it as the Mac's sound output.
3. In WiZ Screen Sync, pick *BlackHole 2ch* under *Listen to*.

## Configuration & tests

Settings persist in `config.json` (git-ignored, because it holds Tuya keys). See `config.example.json` for the shape. `WIZSYNC_CONFIG=/path/to/file.json` points the app at another file.

```bash
.venv/bin/pytest      # unit + engine tests, no hardware needed
```

## Fire TV app

A standalone Kotlin app for the Fire TV Stick syncs WiZ bulbs to the TV screen with no PC involved. Build, sideload and usage instructions are in [`firetv/README.md`](firetv/README.md).

## Security

By default the server binds to `127.0.0.1` and only answers requests addressed to this computer, which blocks DNS-rebinding tricks from web pages. Requests that come from another website in your browser are refused.

To use it from other devices (`HOST=0.0.0.0 ./run.sh`, which is what the Pi service does), also set `WIZSYNC_PIN=<digits>`. `run.sh` refuses to listen on the network without one. Each browser asks for the PIN once. Five wrong guesses lock that device out, for longer each time; guesses spread over many devices slow every login to one every 2 seconds. The Pi installer generates an 8-digit PIN, prints it, and keeps it in `/etc/wiz-screen-sync.env` (mode 600). Keep the box off guest or public networks anyway. Keep `config.json`, `tinytuya.json`, `devices.json` and `snapshot.json` private; they're in `.gitignore`.
