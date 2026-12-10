# README screenshots

The images under `screenshots/` are captured from the current app on a
phone-sized emulator, against a throwaway demo server. Nothing in them is a
real machine: every connection, host, key and file is mock data.

## The mock data

Saved connections (the first is the only live one):

| Name | User@host |
|---|---|
| demo-vps | demo@localhost:2222 |
| dgx-spark | dev@192.0.2.15 |
| home-nas | admin@192.0.2.10 |
| media-box | media@192.0.2.30 |
| pi-lab | pi@192.0.2.21 |

`192.0.2.0/24` is the RFC 5737 documentation range, so the three fake servers
can never be dialled by accident.

The live server is a throwaway `lscr.io/linuxserver/openssh-server` container
with a `demo` account (home `/home/demo`), GNU Screen sessions `api-server`
and `docs`, an SFTP start folder `/home/demo/workspace`, and a throwaway
passphrase-protected Ed25519 key imported through the app's **Add SSH key**
form. Rough setup:

```bash
docker run -d --name screenlink-demo -p 2222:2222 \
  -e PUID=1000 -e PGID=1000 -e USER_NAME=demo -e PASSWORD_ACCESS=false \
  lscr.io/linuxserver/openssh-server:latest
docker exec screenlink-demo apk add --no-cache screen
# create /home/demo/workspace (api-server/, backups/, logs/, deploy.sh,
# notes.md), point the demo user's home at /home/demo, add the imported
# key's public half to ~/.ssh/authorized_keys, create the Screen sessions
# with SCREENDIR=$HOME/.screen, and set
#   Subsystem sftp internal-sftp -d /home/demo/workspace
# in the container's active sshd config (/config/sshd/sshd_config), then
# restart its s6 service.
```

## Capturing

1. A phone AVD at 1080×2404 / 390 dpi (`adb shell wm size` / `wm density`),
   dark mode (`adb shell cmd uimode night yes`), and SystemUI demo mode for a
   clean status bar (9:41, full Wi-Fi, 100% battery, notifications hidden).
2. `adb reverse tcp:2222 tcp:2222` so the app's `demo@localhost:2222` reaches
   the container.
3. Capture at 1080×2404, then scale to 864×1923 (`-resize 80%`). The
   full-size captures live in `screenshots/raw/` (git-ignored); the committed
   images are flattened to RGB.

## The five screens

- `01-home-connections.png` — Home with the five saved connections and the
  live-tab **Open terminal** card.
- `02-connection-overview-screen-sessions.png` — the overview after the
  first-contact host-key confirmation: the pinned fingerprint,
  `SSH · port 2222`, and the two Screen sessions.
- `03-terminal-in-app-keyboard-with-mic.png` — the attached `api-server`
  session scrolled into server-side history (the History/Live strip), with the
  in-app keyboard and its **Dictate** key.
- `04-files-send-to-server.png` — Files in Send-to-server mode, the remote
  folder `/home/demo/workspace` browsed by breadcrumb, nothing selected yet.
- `05-add-ssh-key.png` — Add SSH key with the throwaway PEM and a masked
  passphrase.
