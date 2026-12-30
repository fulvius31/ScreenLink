# Network and security

Part of the [ScreenLink](../README.md) docs. How ScreenLink behaves when hosts, networks and
tunnels move - and the SSH policy it keeps.

## A server that moves

Editing the host or port of a saved connection drops its pinned
host key, because a key is a statement about an endpoint, not about a row: the next connection
probes the new address and asks you to confirm **that** fingerprint rather than silently
trusting it or falsely crying man-in-the-middle. Everything already running follows the edit -
a copy queue re-dials on its next handshake, the Files browser and the Overview session list
drop a tunnel that points at the old address - so the app never keeps talking to the machine
the host used to mean. A genuinely changed key still fails the handshake before any password
or key leaves the phone, and `Forget saved host key` on the connection is the explicit way
back when the address string stayed the same but the machine behind it did not.

## A phone that moves

Switching Wi-Fi to 5G, or a VPN re-establishing itself over the new
radio, breaks every tunnel the app holds: Android binds a socket to the network it was
created on and never re-tags it, so a connection dialled over the old path - typically the
one address that only answers **through the VPN** - cannot follow the phone. It can only be
dialled again, so ScreenLink watches the network path and does exactly that. On a change it
asks every live tunnel one keepalive: a tunnel that survived the change (two access points
on one network, say) is left untouched, and one that did not is ended immediately instead
of after the keepalive budget, and its tab is dialled again on the new path - back into the
**same** GNU Screen session, which never stopped. A phone with no network at all gets
**Waiting for a network** on the tab rather than a dead end, and the tab is dialled when a
path returns. Re-dials back off and stop after six; a tunnel refused on the host key or on
credentials is never re-dialled, and neither is a session you ended yourself (`exit`, a
logout, a detached Screen window) - that would undo what you just did. AI agent sessions
follow the same rule, and the harness on the server never notices: its transport is probed,
and the app re-attaches to the same running process.

## A new path is new evidence

A tab or an agent session that spent its six re-dials on a path
that was not answering gets a **fresh** set when the path changes again: the VPN coming back up
over 5G is not another try at the old failure. That budget is never reset for an end that was
*answered* - a refused host key or credential, a command that finished, a tab you closed.

## A timeout that says where it died

"Timed out reaching 192.0.2.10:22" reads like a wrong
address, so ScreenLink adds what it actually knows about the path it dialed over: no VPN tunnel
is up (the SYN left over the plain network); a tunnel is up but **not carrying this app** (a
per-app VPN list or split tunnelling - the case where a ping from somewhere else works fine);
the tunnel is carrying this app and the host still did not answer on that port; this phone
**restricts this app's background mobile data** - the setting that explains "Wi-Fi works, another
SSH client works, ping works, ScreenLink times out", since a restricted app's packets are dropped
rather than refused while it is off screen; or the host **took the connection and then went quiet
during the SSH handshake**, which the app resolves by asking that port for its SSH banner, with no
credentials involved - fresh for every failed attempt, because the network moved since the last
one. A banner arriving after 20 seconds means the server is slow to *start* a session, so
ScreenLink waits past that on the next try instead of calling the link dead at 15 seconds while
another SSH app, which simply waits longer, connects fine. A banner arriving in under a second
means the opposite: the address and server are fine and the stall is in the key exchange that
follows - the shape of a tunnel MTU too big for the mobile link, or of a tunnel still
re-establishing when the call went out (which is why an automatic re-dial **waits for the VPN to
actually carry the app** before dialing a private address, instead of burning attempts over the
plain network mid-handover) - and the message names **which network that very attempt left on**,
through the tunnel or around it, because those two need opposite fixes, and it says what to do
about the first: the tunnel carries the small packets and drops the big ones, so lower the
tunnel MTU (1280) or clamp the MSS on the server's tunnel interface. No banner at all means
something between the phone and the host is discarding the session outright. When the app cannot
tell, it says nothing rather than guessing.

## Traffic small enough for the tunnel

VPN paths built for mobile links silently drop
packets above ~1.3 KB, and ScreenLink keeps both the handshake and the data under that line.
The key exchange stays in the few-hundred-byte shape every tunnel carries; the post-quantum
`mlkem768x25519-sha256` - which OpenSSH picks whenever a client offers it - is therefore not
offered on mobile/VPN-safe paths: its 1088-byte pieces turn a 250-byte exchange into 1.3 KB+ and a
"the server answered instantly, then the negotiation never finished" stall is what that looks
like on a 1400-MTU tunnel. On Wi-Fi it *is* offered (see "Network-aware agent SSH" below). Every long-lived SSH channel then advertises a 768-byte max packet,
so terminal output, agent HTTP responses and history pages are segmented below the drop
threshold too. The agent's SSH socket goes further and advertises a TCP MSS the tunnel can
carry (1024, which the kernel turns into ~984), so the server's TCP never sends a 1.4 KiB
segment; its loopback forward also advertises 448-byte SSH packets and an 896-byte channel
window, so TCP cannot coalesce several packets into the dropped size. curve25519 keeps the
sessions fully encrypted on mobile paths; post-quantum is offered on Wi-Fi, where the path
proves it carries the bigger packets. See [privacy.md](privacy.md).

## Network-aware agent SSH

The app chooses the AI agent's transport from the
current network: on Wi-Fi it offers the post-quantum hybrid KEX and normal-sized
packets; on mobile data it uses the MSS clamp and small channel packets that
survive a VPN tunnel.
**Settings > Network-aware SSH** lets you choose **Automatic**, **Always VPN-safe**,
or **Never**, and turn post-quantum SSH off entirely. Changes apply to the next
connection.

## The SSH algorithm policy

JSch's modern defaults are used, but its default MAC list still advertises HMAC-SHA1.
ScreenLink pins the SSH policy in `ssh/SshAlgorithmPolicy.kt`: SHA-2 MACs only, AEAD/CTR
ciphers only, and modern host-key/public-key algorithms only. A server that cannot
negotiate that policy is refused rather than silently downgraded; `ssh-rsa`, SHA-1
key exchange, AES-CBC and 3DES are not offered.

## Why post-quantum KEX waits for a measured path

The policy is kept modern **and small**. `mlkem768x25519-sha256` - the post-quantum hybrid
key exchange OpenSSH 9.x+ happily picks whenever a client offers it, and which jsch's own
defaults do - is deliberately **not offered on mobile/VPN-safe paths**, because its ML-KEM-768 pieces are 1088-byte
keys and ciphertexts: offering it turns a ~250-byte key exchange into 1.3 KB+ packets, and
VPN paths built for mobile links silently drop exactly those. On one real 1400-MTU tunnel
that was the whole failure: ScreenLink's key-exchange segment (1 388 B) was retransmitted
until the handshake gave up, while a client that never offered the hybrid algorithm put
every segment under 700 B and connected over the same tunnel, at the same moment.

The same limit applies to data, not just key exchange. A 1400-MTU tunnel drops the server's
1.4 KiB TCP segments, and JSch's default channel advertises a 16 KiB max packet - so an
OpenCode response or history page could stall the agent's SSH session even though the
handshake had succeeded, and the port forward then disappeared under the app. ScreenLink
advertises 768 bytes on every long-lived channel (terminal, SFTP, agent), and for the agent
it also clamps the client's TCP MSS to 1024 before connect: the server then advertises and
sends segments of ~984 bytes, so no 1.4 KiB segment can be generated at all. The agent's
loopback forward adds 448-byte SSH packets with an 896-byte channel window as a second guard
for kernels that coalesce small writes. The choice is per connection and can be
overridden in **Settings > Network-aware SSH**: Automatic (the default), Always
VPN-safe, or Never. Post-quantum SSH is offered only on Wi-Fi, where its larger
handshake fits; mobile data keeps the smaller classical KEX. Since the
server picks the KEX by **its own** preference, ranking the algorithm lower changes
nothing - it has to be out of the offer. The cost is stated honestly: the global default
uses curve25519 key agreement rather than post-quantum hybrid. A Wi-Fi agent session opts
in per session, where the path has been measured to carry the 1.4 KB handshake; mobile
data keeps the smaller classical KEX. To get PQ back on another path, give it the headroom
first - clamp the tunnel (server tunnel interface MTU 1400, or an MSS clamp) so 1.5 KB
handshake packets survive - then offer it there.

## Forgetting a host key

Host keys are pinned per connection. Editing a connection's host or port clears the pin
automatically, and the connection form has an explicit **Forget saved host key** action for
the case where the address stayed the same but the machine behind it changed (a different
host at the same IP, a rebuilt sshd). Forgetting re-runs first contact, so the next connect
shows the fingerprint and waits for your confirmation before any password or key is sent.
A timeout names the address the app actually dialed, so an edited profile that does not
connect tells you whether the new address is being tried or is simply unreachable.
