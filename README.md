Chat System
---
Run: ./gradlew bootRun
http://localhost:8080/index.html in multiple browsers.

## Q1: Your current design uses `enableSimpleBroker`. What happens when you scale to multiple servers?

**A:** The simple broker is in-memory and local to a single JVM. If Alice's socket is on Server A and Bob's is on Server B, a message published on Server A's broker never reaches Bob. I'd replace it with `enableStompBrokerRelay` pointing to a real broker like RabbitMQ, or build a relay using **Kafka/Redis Pub-Sub**: every server subscribes to a shared channel, and when a message arrives, each server checks if the target user's socket is local and delivers it if so.

---

## Q2: How do you route a private message to a user when they might be connected to a different server?

**A:** Maintain a **connection registry** — a Redis hash mapping `userId → serverId` (or `userId → serverInstance list` for multi-device). On connect, the server writes this mapping; on disconnect, it removes it. When routing a private message, look up which server holds that user's connection, publish to that server's channel via Kafka/Redis, and that server delivers it to the local socket.

---

## Q3: What happens if the recipient isn't connected at all?

**A:** Fire-and-forget delivery would silently lose the message. Instead: check the connection registry — if the user has no active session, persist the message to a durable store (marked "undelivered") and trigger a push notification (APNs/FCM). When the user reconnects, fetch undelivered messages and mark them delivered.

---

## Q4: How would you store chat history at scale?

**A:** Use a wide-column/time-series-friendly store like **Cassandra or DynamoDB**, partitioned by `conversationId`, clustered/sorted by `timestamp` or a **Snowflake-style message ID** (time-ordered, globally unique, sortable). This gives efficient range queries ("give me the last 50 messages in this conversation") without hot partitions, as long as you don't put all messages for a hugely active room in one partition — you may need bucketing by time window for very large rooms.

---

## Q5: How do you guarantee message ordering and avoid duplicates?

**A:** Assign each message a monotonically increasing ID at write time (Snowflake ID or a per-conversation sequence counter). Clients dedupe by ID and display in ID/timestamp order rather than arrival order, since network delivery order isn't guaranteed with pub-sub fan-out across servers. For delivery guarantees, I'd favor **at-least-once** delivery with idempotent client-side handling over trying to force exactly-once, which adds a lot of coordination overhead.

---

## Q6: How would you implement delivery and read receipts?

**A:** Client sends an ack frame (e.g., `/app/chat.ack`) with the message ID once received, and another for "read" when displayed. Server updates message status in the store and forwards a status update event back to the original sender via their private queue (`/user/{sender}/queue/status`). This needs to be async and shouldn't block the main send path.

---

## Q7: How do you handle group chats with thousands of members differently than 1:1 chats?

**A:** Two fan-out strategies:
- **Fan-out-on-write**: push the message to every member's queue immediately at send time. Good for small/medium groups — low read latency, but expensive at write time for huge groups.
- **Fan-out-on-read**: store the message once per conversation; members pull/subscribe and fetch on demand. Better for very large channels/broadcast lists (e.g., a channel with millions of subscribers) where fan-out-on-write would be prohibitively expensive.

I'd pick based on group size — a threshold (e.g., >500 members) where the system switches strategies.

---

## Q8: How do you authenticate a WebSocket connection, given your handshake currently trusts the client blindly?

**A:** Browsers can't set custom headers on the WS upgrade request, so the common pattern is to pass a JWT in the STOMP `CONNECT` frame's headers (not the URL, to avoid it leaking in logs), and validate it in a `ChannelInterceptor` before allowing the `CONNECT` to succeed. Once authenticated, the `Principal` is attached to the session — so `sender` is derived from the authenticated identity server-side, never trusted from the payload.

---

## Q9: What load balancer concerns are specific to WebSocket at scale?

**A:** WebSocket connections are **stateful and long-lived** — unlike HTTP request/response, you can't load-balance each frame independently. The LB needs **sticky sessions** (consistent hashing on session/user ID) so all frames from one client hit the same backend server for the life of the connection. Health checks also need to account for long-lived connections when draining a server for deploys (graceful connection migration or forced reconnect with backoff).

---

## Q10: How do you handle a server crashing while holding thousands of active connections?

**A:** Clients need reconnect logic with **exponential backoff + jitter**. On reconnect, they resume their subscriptions and optionally request "messages since last seen ID" to backfill anything missed during the outage. Server-side, the connection registry entry for that server should be cleaned up (TTL-based or explicit deregistration) so routing doesn't try to deliver to a dead node.

---

## Q11: What are your back-of-envelope numbers for a chat system at "WhatsApp scale"?

**A (example numbers, adjust to what's asked):**
- ~1B DAU, avg 40 messages/user/day → ~40B messages/day → ~460K messages/sec average, spiky to several million/sec at peak.
- Each message ~100 bytes metadata + content → ~4TB/day raw write volume, needs replication (3x) → ~12TB/day storage growth before compression.
- WebSocket connections: if 20% of DAU concurrently online → 200M concurrent connections. At ~40K connections per server (realistic tuned limit) → **5,000 server instances** needed just for connection handling.

(Numbers aren't memorized facts — the skill being tested is that you can reason through the math live, not recite a number.)

---

## Q12: What's the CAP theorem trade-off for a chat system?

**A:** Favor **Availability + Partition tolerance (AP)** for message delivery — better to accept a message and sync eventually than to reject it during a network partition. But for things like "read receipts" or "user online status," eventual consistency is fine; for **message ordering within a conversation**, you need enough consistency (via sequence IDs) that clients can always reconstruct correct order even if delivery timing varies.

---

## Q13: How would you rate-limit abusive clients?

**A:** Token bucket per user at the gateway/connection-server layer — e.g., max N messages per second sustained, with a burst allowance. Enforce in the `@MessageMapping` handler or an interceptor before it reaches business logic, returning an error frame (via `@MessageExceptionHandler`, which you've already got the pattern for) rather than silently dropping.

---

## Q14: How does your prototype's `@MessageExceptionHandler` pattern relate to production error handling?

**A:** Same idea, needs to scale: route errors to the sender's private error queue (`/user/queue/errors`) so the client can show inline feedback (e.g., "recipient not found," "rate limit exceeded") instead of silently failing — which is exactly the gap I found and fixed in my prototype (`privateChat` throwing `IllegalArgumentException` → caught and routed back to `/queue/errors`).

---

## Q15: What monitoring/observability would you add?

**A:** Track: active connections per server, message send/delivery latency (p50/p95/p99), error rates on `@MessageExceptionHandler` paths, queue depth for undelivered messages, and reconnect rate (spikes indicate instability). Alert on connection registry staleness (server not heartbeating) to trigger failover.

---

### STOMP
---

## Q1: What is STOMP and why not just use raw WebSocket?

**A:** WebSocket is just a bidirectional byte/text pipe — no built-in concept of message routing, destinations, or subscriptions. STOMP (Simple Text Oriented Messaging Protocol) is a lightweight text-based protocol layered on top of WebSocket that adds pub/sub semantics: destinations (`/topic/...`, `/queue/...`), frame types (`CONNECT`, `SUBSCRIBE`, `SEND`, `MESSAGE`), and broker interoperability. Without it, I'd have to hand-roll message routing/framing myself.

---

## Q2: What's the difference between `/app`, `/topic`, and `/queue` prefixes?

**A:** These aren't protocol-mandated — they're just convention, configured explicitly:
- `/app/**` → routed to my `@MessageMapping` controller methods (client → server).
- `/topic/**`, `/queue/**` → owned by the **broker**, not my code. Messages published here go straight to subscribers (server → clients or broker-mediated).
- `/topic` conventionally implies broadcast (many subscribers), `/queue` conventionally implies point-to-point, but the broker itself (`enableSimpleBroker("/topic","/queue")`) treats both the same way in Spring's simple in-memory broker — the distinction is purely developer convention, not enforced by Spring.

---

## Q3: What does `@SendTo` actually do?

**A:** It takes the **return value** of a `@MessageMapping` method and publishes it to the specified destination automatically. It's shorthand for manually calling `SimpMessagingTemplate.convertAndSend(destination, payload)`. Useful when the destination is static/known ahead of time (like broadcasting to `/topic/public`), but not usable when the destination depends on runtime data (e.g., a private message recipient) — that's why `privateChat` calls `messageTemplate.convertAndSendToUser(...)` manually instead.

---

## Q4: How does `convertAndSendToUser` know which physical session to deliver to?

**A:** Spring maintains an internal mapping from **authenticated principal name → session/subscription**, set via `setUserDestinationPrefix("/user")`. When I call `convertAndSendToUser("bob", "/queue/messages", msg)`, Spring rewrites the destination internally to something like `/user/{bob's session-specific queue}` and only Bob's client (which subscribed to `/user/queue/messages`) receives it — it's automatically scoped to that user, not broadcast.

Caveat I should be honest about: this requires the connection to have an authenticated `Principal`. Without real auth wired in (which I haven't done yet), Spring falls back to the WebSocket session ID as the "user," which works for a single session per connection but isn't real identity-based routing.

---

## Q5: What's `SimpMessageHeaderAccessor` and why do you need it in `addUser`?

**A:** It gives access to STOMP frame headers and, more importantly, `sessionAttributes` — a per-WebSocket-session key/value store that persists for the connection's lifetime. I use it to remember which username is tied to this particular socket (`headerAccessor.sessionAttributes?.put("username", sender)`), because later, if the socket disconnects, the disconnect event carries no payload — so this is the only way to know *who* left in order to broadcast a LEAVE message.

---

## Q6: What's the difference between `@MessageMapping` and `@SubscribeMapping`?

**A (this one I should double check/learn if asked):** `@MessageMapping` handles `SEND` frames — a client pushing data to the server. `@SubscribeMapping` handles the moment a client `SUBSCRIBE`s to a destination and lets you return an immediate response right at subscribe-time (e.g., "here's the current state" instead of waiting for the next broadcast). I haven't used this yet, but it's relevant for e.g. sending a "welcome/current online users list" the instant someone subscribes to a room.

---

## Q7: Why does the endpoint use `.withSockJS()`?

**A:** SockJS is a fallback mechanism — some corporate proxies, older browsers, or restrictive networks block raw WebSocket upgrades. SockJS emulates a WebSocket-like API but falls back to techniques like long-polling or XHR streaming under the hood if a real WebSocket connection can't be established, while presenting the same client-side interface (`new SockJS('/ws')` instead of `new WebSocket(...)`). Without it, clients on such networks simply couldn't connect at all.

---

## Q8: What's `enableSimpleBroker` vs `enableStompBrokerRelay`?

**A:** `enableSimpleBroker` is an **in-memory, single-JVM** broker built into Spring — fine for prototypes, but doesn't persist and doesn't work across multiple server instances. `enableStompBrokerRelay` instead forwards STOMP frames to a real external broker (RabbitMQ, ActiveMQ) that supports the STOMP protocol natively — giving durability, clustering, and cross-instance delivery, which is what you'd need in production at scale (ties into the horizontal scaling gap discussed earlier).

---

## Q9: How would a client actually authenticate over STOMP, given the WebSocket handshake itself can't easily carry custom headers from a browser?

**A:** Two common patterns:
1. Pass a JWT as a STOMP header inside the `CONNECT` frame itself (STOMP frames support arbitrary headers, and this happens *after* the WS upgrade, so it's not limited like the raw HTTP upgrade request is). Validate it in a `ChannelInterceptor` on `preSend` for `StompCommand.CONNECT`.
2. Use a short-lived one-time token appended as a query param during the initial HTTP handshake (before the SockJS/WS upgrade), validated server-side before allowing the upgrade to succeed.

I haven't implemented either yet — my current prototype trusts the payload's `sender` field, which I've flagged as a known gap.

---

## Q10: What's a `ChannelInterceptor` and where would it fit in?

**A:** It's a hook into the messaging pipeline (`preSend`, `postSend`, etc.) that runs before/after every STOMP frame is processed — analogous to a servlet filter for HTTP. I'd use one to intercept the `CONNECT` frame, extract and validate a JWT, and attach a real `Principal` to the session so `convertAndSendToUser` and my `@MessageMapping` methods can trust the identity instead of the payload.

---

## Honest self-assessment framing for the interview

If asked "have you worked with STOMP before," the honest and still-strong answer is:

> "I built a small prototype today using Spring's STOMP support — implemented broadcast messaging, per-user private messaging via `convertAndSendToUser`, and session-based join/leave tracking. I know the current in-memory broker doesn't scale past one instance, and I haven't wired in real authentication yet, but I understand where the auth hook (`ChannelInterceptor` on `CONNECT`) and the scaling fix (`enableStompBrokerRelay` or a Kafka/Redis relay) would go."

That shows genuine hands-on exploration plus awareness of the gaps — which is a much stronger signal than reciting theory you haven't touched.