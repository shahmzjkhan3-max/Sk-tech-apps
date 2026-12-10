// SK Remote relay (Cloudflare Worker + one Durable Object "room" per computer).
//
//   <id> is the computer's 9-digit SK ID
//   computer:  wss://…/h/<id>?k=<key>        control line, kept open; gets {"t":"open","ch":…} per phone
//   phone:     wss://…/p/<id>                waits for the text "ready", then sends/receives bytes
//   computer:  wss://…/a/<id>/<ch>?k=<key>   the data line for that phone; bytes are passed both ways
//   anyone:    GET  …/s/<id>                 {"online": true|false}
//
// The first computer that registers an id sets its key (only a hash is stored); others are refused.
// Everything sent through is already encrypted end to end (AES-GCM keys from ECDH between the phone
// and the computer, with the computer's key pinned on the phone), so the relay only sees noise.
const ID = /^[0-9]{9}$/; // the computer's SK ID (shown in its window)
const KEY = /^[0-9a-f]{64}$/;
const CH = /^[0-9a-f]{16}$/;
const HANDLE = /^[a-z0-9_.]{3,24}$/; // a person's chosen SK Call ID (username), lower-cased
const VERIFIER = /^[0-9a-f]{64}$/;

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    const parts = url.pathname.split("/").filter(Boolean);
    if (parts.length === 0 || parts[0] === "health") return new Response("SK relay ok");
    const [kind, id, ch] = parts;
    // SK Call accounts: /acct/<handle>  (POST json {op:...}). The relay stores a password *verifier*
    // (never the password), the owner's public key (public), and an end-to-end-encrypted contacts
    // backup (only the owner's password can open it). This gives every person a unique SK ID and
    // login from any phone, without the relay ever seeing anything private.
    // /dev = SK Downloader device registry (the owner can see every phone running the app and
    // block/unblock it). Lives in the SAME registry object so it shares the one admin key.
    if (kind === "acct" || kind === "admin" || kind === "dev") {
      if (req.method !== "POST") return new Response("POST only", { status: 405 });
      // One registry object holds every account + device, so the admin can see and toggle them all.
      return env.ACCT.get(env.ACCT.idFromName("registry")).fetch(req);
    }
    if (!["h", "p", "a", "s", "g", "vh", "vc"].includes(kind) || !ID.test(id || "")) return new Response("Not found", { status: 404 });
    if (kind === "a" && !CH.test(ch || "")) return new Response("Not found", { status: 404 });
    if (kind !== "s" && req.headers.get("Upgrade") !== "websocket") return new Response("WebSocket only", { status: 426 });
    return env.ROOM.get(env.ROOM.idFromName(id)).fetch(req);
  },
};

async function sha256(text) {
  const d = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return [...new Uint8Array(d)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

export class Room {
  constructor(ctx) {
    this.ctx = ctx;
    // keep-alive pings are answered without waking the room (free while idle)
    ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair("ping", "pong"));
  }

  async checkKey(url) {
    const k = url.searchParams.get("k") || "";
    if (!KEY.test(k)) return false;
    const h = await sha256(k);
    const stored = await this.ctx.storage.get("kh");
    if (!stored) { await this.ctx.storage.put("kh", h); return true; }
    return stored === h;
  }

  accept(tags) {
    const [client, server] = Object.values(new WebSocketPair());
    this.ctx.acceptWebSocket(server, tags);
    return { client, server };
  }

  async fetch(req) {
    // Never let an unexpected throw turn into a raw HTTP 500 on a WebSocket upgrade — the phone shows
    // that as a scary "no internet / server error". Fall back to 503 (caller treats it as "busy, retry").
    try {
      return await this.route(req);
    } catch (e) {
      return new Response("Relay busy", { status: 503 });
    }
  }

  async route(req) {
    const url = new URL(req.url);
    const [kind, , ch] = url.pathname.split("/").filter(Boolean);
    const hosts = this.ctx.getWebSockets("host");

    if (kind === "s") return Response.json({ online: hosts.length > 0 });

    if (kind === "h") {
      if (!(await this.checkKey(url))) return new Response("Wrong key", { status: 403 });
      // A phone reconnecting (network blip) or a fresh login replaces the previous host line. Closing the
      // stale one is what keeps calls landing on the LIVE socket — leaving zombies around made calls
      // connect to a dead line and "ring but no audio". One live host per SK ID.
      for (const old of hosts) { try { old.close(4000, "replaced"); } catch (e) {} }
      const { client, server } = this.accept(["host"]);
      // A caller may already be waiting (ringing) because this phone was briefly asleep / its socket was
      // reconnecting. Hand any still-unanswered invites to this freshly-connected host so the call lands
      // the moment the phone comes back — this is what lets a call reach a phone that was momentarily
      // offline, and it works for OLD app versions too (they receive the very same {t:"open"} message).
      for (const p of this.ctx.getWebSockets("phone")) {
        const tag = this.ctx.getTags(p).find((t) => t.startsWith("p:"));
        if (!tag) continue;
        const c = tag.slice(2);
        if (this.ctx.getWebSockets("a:" + c).length) continue; // already answered by some device
        try { server.send(JSON.stringify({ t: "open", ch: c })); } catch (e) {}
      }
      return new Response(null, { status: 101, webSocket: client });
    }

    if (kind === "p") {
      if (this.ctx.getWebSockets("phone").length >= 8) return new Response("Busy", { status: 429 });
      const c = [...crypto.getRandomValues(new Uint8Array(8))].map((b) => b.toString(16).padStart(2, "0")).join("");
      // Notify a LIVE host first. A host socket can be half-dead (its phone/app went to sleep or the
      // network dropped) but still listed here until the room notices; calling send() on it throws.
      // Try each host, drop the dead ones, and only accept the caller once a live host has the invite —
      // otherwise the caller would get a 500 even though another of the user's phones is reachable.
      // Ring EVERY live device of this SK ID (not just one). Each gets the same invite channel; whichever
      // device the user picks up first grabs the data channel (/a/<ch>) and the rest get 410 "Gone" —
      // i.e. first-to-answer wins, like a normal phone that rings on all your devices.
      for (const host of hosts) {
        try { host.send(JSON.stringify({ t: "open", ch: c })); }
        catch (e) { try { host.close(1011, "dead"); } catch (x) {} }
      }
      // Keep the caller RINGING for a short window even if no host is live this instant: the callee's
      // phone may be waking from sleep or reconnecting its socket, and when it reconnects the /h/ handler
      // hands it this invite. That is what fixes "calling lag rahi, dobara karein" for a phone that was
      // only briefly offline. If nobody answers within the window the alarm closes the caller (→ the app
      // then shows "abhi online nahi" and offers a voice message). A live net on the callee is required —
      // with no internet on their phone the call still won't arrive, which is expected.
      const { client } = this.accept(["phone", "p:" + c]);
      await this.ctx.storage.setAlarm(Date.now() + 30000); // ring window; unanswered caller closed by alarm
      return new Response(null, { status: 101, webSocket: client });
    }

    // group broadcast (SK Find Me live location): every socket in the room gets everyone else's
    // messages. The room id and the payloads are derived from the group's email+password and are
    // end-to-end encrypted, so the relay only ever sees noise and cannot tell who the group is.
    if (kind === "g") {
      if (this.ctx.getWebSockets("grp").length >= 24) return new Response("Busy", { status: 429 });
      const { client } = this.accept(["grp"]);
      return new Response(null, { status: 101, webSocket: client });
    }

    if (kind === "a") {
      if (!(await this.checkKey(url))) return new Response("Wrong key", { status: 403 });
      const phone = this.ctx.getWebSockets("p:" + ch)[0];
      if (!phone || this.ctx.getWebSockets("a:" + ch).length) return new Response("Gone", { status: 410 });
      const { client } = this.accept(["acc", "a:" + ch]);
      try { phone.send("ready"); } catch (e) {}
      return new Response(null, { status: 101, webSocket: client });
    }

    // SK VPN: a plain two-peer byte pipe. The home phone (host) keeps one line open; the away
    // phone (client) connects and every binary frame is relayed to the other side, untouched.
    // The frames are AES-GCM sealed with a key both phones derive from the one-time pairing code,
    // so the relay only ever moves noise — it never sees any site, address or packet.
    if (kind === "vh") {
      if (!(await this.checkKey(url))) return new Response("Wrong key", { status: 403 });
      for (const old of this.ctx.getWebSockets("vhost")) { try { old.close(4000, "replaced"); } catch (e) {} }
      const { client } = this.accept(["vhost"]);
      return new Response(null, { status: 101, webSocket: client });
    }
    if (kind === "vc") {
      if (this.ctx.getWebSockets("vclient").length >= 2) return new Response("Busy", { status: 429 });
      const { client } = this.accept(["vclient"]);
      // tell the host a fresh client arrived so it can reset its flow table for this session
      for (const h of this.ctx.getWebSockets("vhost")) { try { h.send("vopen"); } catch (e) {} }
      return new Response(null, { status: 101, webSocket: client });
    }
    return new Response("Not found", { status: 404 });
  }

  vpnPartner(ws) {
    const tags = this.ctx.getTags(ws);
    if (tags.includes("vhost")) return this.ctx.getWebSockets("vclient")[0];
    if (tags.includes("vclient")) return this.ctx.getWebSockets("vhost")[0];
    return undefined;
  }

  partner(ws) {
    for (const t of this.ctx.getTags(ws)) {
      if (t.startsWith("p:")) return this.ctx.getWebSockets("a:" + t.slice(2))[0];
      if (t.startsWith("a:")) return this.ctx.getWebSockets("p:" + t.slice(2))[0];
    }
    return null;
  }

  webSocketMessage(ws, msg) {
    const tags = this.ctx.getTags(ws);
    if (tags.includes("grp")) { // group member: fan out to every other member
      for (const o of this.ctx.getWebSockets("grp")) if (o !== ws) { try { o.send(msg); } catch (e) {} }
      return;
    }
    if (tags.includes("vhost") || tags.includes("vclient")) { // SK VPN pipe: relay every frame as-is
      const vp = this.vpnPartner(ws);
      if (vp) { try { vp.send(msg); } catch (e) { try { ws.close(1011, "partner gone"); } catch (x) {} } }
      return;
    }
    if (typeof msg === "string") return; // only the computer's control line uses text (pings)
    const other = this.partner(ws);
    if (other) { try { other.send(msg); } catch (e) { try { ws.close(1011, "partner gone"); } catch (x) {} } }
  }

  webSocketClose(ws, code, reason) {
    const tags = this.ctx.getTags(ws);
    if (tags.includes("vhost") || tags.includes("vclient")) {
      // Only drop the client when the pipe breaks. The host line stays up so the away phone can
      // reconnect (network blip) without the home phone having to do anything.
      const vp = this.vpnPartner(ws);
      if (tags.includes("vhost") && vp) { try { vp.close(1000, "host gone"); } catch (e) {} }
      try { ws.close(1000, "bye"); } catch (e) {}
      return;
    }
    const other = this.partner(ws);
    if (other) { try { other.close(1000, "closed"); } catch (e) {} }
    try { ws.close(1000, "bye"); } catch (e) {}
  }

  webSocketError(ws) { this.webSocketClose(ws, 1011, "error"); }

  async alarm() {
    for (const p of this.ctx.getWebSockets("phone")) {
      const tag = this.ctx.getTags(p).find((t) => t.startsWith("p:"));
      if (tag && !this.ctx.getWebSockets("a:" + tag.slice(2)).length) { try { p.close(4408, "computer did not answer"); } catch (e) {} }
    }
  }
}

// The SK Call account registry. One object holds every account so the admin (the app owner) can see
// who is using the app and activate/block anyone. For each account we store only the password
// *verifier* hash (so a dump of the relay still can't log in or recover the password), the owner's
// current public key (public, so a contact can pin it), a display name, an `active` flag the admin
// controls, when it was created, and an end-to-end-encrypted contacts backup that only the owner's
// password can open. The relay never sees any password or the plaintext contacts.
export class Acct {
  constructor(ctx) { this.ctx = ctx; }

  async fetch(req) {
    const url = new URL(req.url);
    const parts = url.pathname.split("/").filter(Boolean);
    let body;
    try { body = await req.json(); } catch (e) { return Response.json({ ok: false, reason: "badjson" }, { status: 400 }); }
    const op = body && typeof body.op === "string" ? body.op : "";
    if (parts[0] === "admin") return this.admin(op, body);
    if (parts[0] === "dev") return this.device(op, body);

    const handle = (parts[1] || "").toLowerCase();
    if (!HANDLE.test(handle)) return Response.json({ ok: false, reason: "badhandle" }, { status: 400 });
    const key = "u:" + handle;
    const rec = await this.ctx.storage.get(key); // { vh, pub, name, enc, active, created } or undefined
    const okV = (v) => VERIFIER.test(v || "");
    const name = (typeof body.name === "string" ? body.name : "").slice(0, 60);
    const pub = typeof body.pub === "string" && /^[0-9a-f]{130}$/.test(body.pub) ? body.pub : "";
    const enc = typeof body.enc === "string" ? body.enc.slice(0, 200000) : "";

    // public lookup — add a contact by their SK ID (no password); never returns the encrypted backup
    // "active" now means "not blocked": accounts work by default; the admin can block (deactivate) anyone.
    if (op === "get") {
      const ls = rec ? (rec.lastSeen || 0) : 0;
      // "online" = this ID stamped lastSeen within the last 75s (presence heartbeat runs ~45s).
      // This is only a coarse recency flag for the contacts green dot; it reveals nothing private
      // (no location, no message content) — just whether that SK ID is reachable right now.
      const online = ls > 0 && (Date.now() - ls) < 75_000;
      return Response.json({ ok: true, taken: !!rec, pub: rec ? rec.pub : "", name: rec ? rec.name : "",
        active: rec ? !rec.blocked : false, lastSeen: ls, online });
    }

    // lightweight "I am online" heartbeat — only stamps lastSeen so the owner's admin panel can show
    // who is online right now. No password needed and it can change nothing else; it is just presence.
    if (op === "seen") {
      if (!rec) return Response.json({ ok: true });
      rec.lastSeen = Date.now();
      // remember which app version this ID is running, so the owner's admin panel can show it next to
      // the SK ID (an older app that doesn't send "ver" simply leaves it blank → shown as "purana").
      if (typeof body.ver === "string" && body.ver) rec.ver = body.ver.slice(0, 32);
      await this.ctx.storage.put(key, rec);
      return Response.json({ ok: true, active: !rec.blocked });
    }

    if (op === "claim") {
      if (rec) return Response.json({ ok: false, taken: true });
      if (!okV(body.verifier) || !pub) return Response.json({ ok: false, reason: "bad" }, { status: 400 });
      // new accounts are active (usable) right away; the admin can block any account later
      await this.ctx.storage.put(key, { vh: await sha256(body.verifier), pub, name, enc, blocked: false, created: Date.now() });
      return Response.json({ ok: true, active: true });
    }

    if (op === "login") {
      if (!rec) return Response.json({ ok: false, reason: "notfound" });
      if (await sha256(body.verifier || "") !== rec.vh) return Response.json({ ok: false, reason: "badpass" });
      return Response.json({ ok: true, enc: rec.enc || "", name: rec.name || "", pub: rec.pub || "", active: !rec.blocked });
    }

    // owner-only updates (publish a new public key on going online, rename, back up contacts)
    if (op === "update") {
      if (!rec) return Response.json({ ok: false, reason: "notfound" });
      if (await sha256(body.verifier || "") !== rec.vh) return Response.json({ ok: false, reason: "badpass" });
      const next = { vh: rec.vh, pub: pub || rec.pub, name: typeof body.name === "string" ? name : rec.name,
        enc: typeof body.enc === "string" ? enc : rec.enc, blocked: rec.blocked, created: rec.created };
      await this.ctx.storage.put(key, next);
      return Response.json({ ok: true, active: !rec.blocked });
    }

    // ---------- voice-note mailbox (store-and-forward, so a note reaches a phone that is offline) ----------
    // The blob is ALREADY end-to-end encrypted to the recipient's public key on the sender's phone,
    // so the relay only ever stores ciphertext and can never open a note. Notes are deleted the
    // moment the recipient fetches them. Small and capped so the mailbox can't be used to flood.
    if (op === "deposit") {
      if (!rec) return Response.json({ ok: false, reason: "notfound" });
      if (rec.blocked) return Response.json({ ok: false, reason: "inactive" });
      const from = (typeof body.from === "string" ? body.from : "").toLowerCase();
      const blob = typeof body.blob === "string" ? body.blob : "";
      if (!HANDLE.test(from) || blob.length < 24 || blob.length > 200000) return Response.json({ ok: false, reason: "bad" }, { status: 400 });
      const existing = await this.ctx.storage.list({ prefix: "m:" + handle + ":" });
      if (existing.size >= 40) { const oldest = existing.keys().next().value; if (oldest) await this.ctx.storage.delete(oldest); }
      const id = Date.now().toString().padStart(14, "0") + "-" + Math.random().toString(16).slice(2, 10);
      await this.ctx.storage.put("m:" + handle + ":" + id, { from, blob, ts: Date.now() });
      return Response.json({ ok: true });
    }

    if (op === "inbox") {
      if (!rec) return Response.json({ ok: false, reason: "notfound" });
      if (await sha256(body.verifier || "") !== rec.vh) return Response.json({ ok: false, reason: "badpass" });
      const map = await this.ctx.storage.list({ prefix: "m:" + handle + ":" });
      const msgs = [], keys = [];
      for (const [k, v] of map) { msgs.push({ from: v.from, blob: v.blob, ts: v.ts }); keys.push(k); }
      for (const k of keys) await this.ctx.storage.delete(k);
      return Response.json({ ok: true, msgs });
    }

    return Response.json({ ok: false, reason: "badop" }, { status: 400 });
  }

  // ---------- SK Downloader devices (each app instance checks in; owner can block one) ----------
  async device(op, body) {
    const devId = (typeof body.devId === "string" ? body.devId : "").slice(0, 64);
    if (!/^[0-9a-zA-Z_-]{8,64}$/.test(devId)) return Response.json({ ok: false, reason: "baddev" }, { status: 400 });
    const key = "d:" + devId;
    const rec = (await this.ctx.storage.get(key)) || { created: Date.now(), blocked: false };
    if (op === "checkin") {
      rec.name = (typeof body.name === "string" ? body.name : rec.name || "").slice(0, 80);
      rec.model = (typeof body.model === "string" ? body.model : rec.model || "").slice(0, 80);
      rec.ver = (typeof body.ver === "string" ? body.ver : rec.ver || "").slice(0, 32);
      rec.lastSeen = Date.now();
      await this.ctx.storage.put(key, rec);
      return Response.json({ ok: true, active: !rec.blocked });
    }
    return Response.json({ ok: false, reason: "badop" }, { status: 400 });
  }

  // ---------- admin (the app owner) ----------
  // The first key presented becomes the admin key (stored only as a hash). After that, every admin
  // call must present the same key. The admin can list all accounts and activate/block any of them.
  async admin(op, body) {
    const sent = typeof body.key === "string" ? body.key : "";
    if (sent.length < 6) return Response.json({ ok: false, reason: "badkey" }, { status: 400 });
    const kh = await sha256("skadmin\n" + sent);
    const stored = await this.ctx.storage.get("adminkh");
    if (!stored) await this.ctx.storage.put("adminkh", kh); // trust on first use (owner sets it once)
    else if (stored !== kh) return Response.json({ ok: false, reason: "badkey" });

    if (op === "list") {
      const map = await this.ctx.storage.list({ prefix: "u:" });
      const users = [];
      for (const [k, v] of map) users.push({ handle: k.slice(2), name: v.name || "", active: !v.blocked, created: v.created || 0, lastSeen: v.lastSeen || 0, ver: v.ver || "" });
      users.sort((a, b) => b.created - a.created);
      return Response.json({ ok: true, users });
    }

    if (op === "setactive") {
      const handle = (typeof body.handle === "string" ? body.handle : "").toLowerCase();
      const rec = await this.ctx.storage.get("u:" + handle);
      if (!rec) return Response.json({ ok: false, reason: "notfound" });
      rec.blocked = !body.active;   // admin "active=false" → block; "active=true" → unblock
      await this.ctx.storage.put("u:" + handle, rec);
      return Response.json({ ok: true });
    }

    // delete an account completely: the account record AND its store-and-forward voice-note mailbox.
    // Only the owner (admin key) can do this. The SK ID becomes free to claim again.
    if (op === "delete") {
      const handle = (typeof body.handle === "string" ? body.handle : "").toLowerCase();
      if (!HANDLE.test(handle)) return Response.json({ ok: false, reason: "badhandle" }, { status: 400 });
      await this.ctx.storage.delete("u:" + handle);
      const mbox = await this.ctx.storage.list({ prefix: "m:" + handle + ":" });
      for (const k of mbox.keys()) await this.ctx.storage.delete(k);
      return Response.json({ ok: true });
    }

    // ---- SK Downloader devices ----
    if (op === "devlist") {
      const map = await this.ctx.storage.list({ prefix: "d:" });
      const devices = [];
      for (const [k, v] of map) devices.push({
        devId: k.slice(2), name: v.name || "", model: v.model || "", ver: v.ver || "",
        active: !v.blocked, created: v.created || 0, lastSeen: v.lastSeen || 0,
      });
      devices.sort((a, b) => b.lastSeen - a.lastSeen);
      return Response.json({ ok: true, devices });
    }

    if (op === "devsetactive") {
      const devId = (typeof body.devId === "string" ? body.devId : "").slice(0, 64);
      const rec = await this.ctx.storage.get("d:" + devId);
      if (!rec) return Response.json({ ok: false, reason: "notfound" });
      rec.blocked = !body.active;
      await this.ctx.storage.put("d:" + devId, rec);
      return Response.json({ ok: true });
    }

    if (op === "devremove") {
      const devId = (typeof body.devId === "string" ? body.devId : "").slice(0, 64);
      await this.ctx.storage.delete("d:" + devId);
      return Response.json({ ok: true });
    }

    return Response.json({ ok: false, reason: "badop" }, { status: 400 });
  }
}
