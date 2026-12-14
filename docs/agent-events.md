# Agent event bridge

Background-display lifecycle and take-over requests, pushed to an agent
(Muse or similar) over the same webhook as notifications, so the
agent does not have to poll `phone_status`. This is Mika's
message/take-over-request idea, addressed to an agent instead of the
person.

Set up under **Settings → Notification webhook** (URL + optional
signing secret, shared with notification deliveries) and
**Settings → Agent 事件桥** (master switch, default off, plus a switch
per event type).

## Events

| `type` | When |
| --- | --- |
| `bg_display_dropped` | Wireless debugging dropped; auto-reenable in progress |
| `bg_display_recovered` | Wireless debugging reconnected; background display reopening |
| `bg_display_recovery_failed` | Auto-recovery refused/timed out; a human must re-enable wireless debugging |
| `bg_takeover_needed` | Background app shows a login / captcha / payment / password screen (accessibility keyword scan, ~30 s cadence, one event per app+category per 10 min) |
| `bg_task_status` | Reserved for background task status changes |
| `bg_user_message` | The person typed a message for the agent in the floating capsule; carries `message` text (see below) |

## Payload

```http
POST /hook HTTP/1.1
Content-Type: application/json
User-Agent: DroidPod/0.7.1
X-DroidPod-Event: agent
X-DroidPod-Signature: sha256=...  (only when a signing secret is set)

{"event":"agent","type":"bg_takeover_needed","timestamp":1800000123,"display":6,"package":"com.example.app","detail":"background app shows a captcha screen; human take-over may be needed"}
```

`detail` is a short fixed description. Screen and notification content
never leave the phone in an agent event; the take-over scan reports
only the category (login/captcha/payment/password).

The one exception is `bg_user_message`: `message` holds text the
person typed in the floating capsule for the agent on purpose
(max 2000 chars). tsfunnel strips `message` from every other type.

## Messages from the capsule (queue + ack)

Tapping the floating capsule expands it with a status area (current
background app, working/recovering/disconnected, last agent action,
run time) and a message input. A sent message always lands in an
on-phone queue, bridge or no bridge:

- `phone_status.user_messages`: unread messages, oldest first,
  `[{id, ts, text}]`. Reading status does **not** mark them read.
- `phone_ack_messages`: mark read after acting. Pass `ids` to ack
  only those, or omit to ack all unread. Returns `acked` and the
  remaining `user_messages`.

When the bridge is on, the same message is also pushed at once as a
`bg_user_message` event so the agent need not poll; the queue remains
the source of truth if a delivery is lost.

Signature verification, target rules (no loopback, no redirects,
tailnet URLs work), pause behaviour and delivery limits are exactly
the notification webhook's; see [webhook.md](webhook.md). Nothing is
sent while paused or while the master switch / event type is off.

## Receiving on the Muse side

Any HTTP receiver works. Minimal example (Python stdlib only; put it
behind your tailnet or a tunnel, verify the signature when a secret is
set, and forward to chat/QQ from there):

```python
import hashlib, hmac, json
from http.server import BaseHTTPRequestHandler, HTTPServer

SECRET = ""  # the signing secret from DroidPod settings, if set

class Hook(BaseHTTPRequestHandler):
    def do_POST(self):
        raw = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        if SECRET:
            expected = "sha256=" + hmac.new(
                SECRET.encode(), raw, hashlib.sha256).hexdigest()
            if not hmac.compare_digest(
                    expected, self.headers.get("X-DroidPod-Signature", "")):
                self.send_response(401); self.end_headers(); return
        event = json.loads(raw or b"{}")
        if event.get("event") == "agent":
            print("agent event:", event.get("type"),
                  event.get("package", ""), event.get("detail", ""))
            # forward to chat / QQ / a hook file here
        self.send_response(200); self.end_headers()

HTTPServer(("0.0.0.0", 8080), Hook).serve_forever()
```

Point the DroidPod webhook URL at this receiver (a tailnet address
works without the Tailscale app on the phone). No real address or
secret belongs in this repository.
