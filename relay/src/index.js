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

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    const parts = url.pathname.split("/").filter(Boolean);
    if (parts.length === 0 || parts[0] === "health") return new Response("SK relay ok");
    const [kind, id, ch] = parts;
    if (!["h", "p", "a", "s", "g"].includes(kind) || !ID.test(id || "")) return new Response("Not found", { status: 404 });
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
    const url = new URL(req.url);
    const [kind, , ch] = url.pathname.split("/").filter(Boolean);
    const hosts = this.ctx.getWebSockets("host");

    if (kind === "s") return Response.json({ online: hosts.length > 0 });

    if (kind === "h") {
      if (!(await this.checkKey(url))) return new Response("Wrong key", { status: 403 });
      for (const old of hosts) { try { old.close(4000, "replaced"); } catch (e) {} }
      const { client } = this.accept(["host"]);
      return new Response(null, { status: 101, webSocket: client });
    }

    if (kind === "p") {
      if (!hosts.length) return new Response("Computer offline", { status: 404 });
      if (this.ctx.getWebSockets("phone").length >= 8) return new Response("Busy", { status: 429 });
      const c = [...crypto.getRandomValues(new Uint8Array(8))].map((b) => b.toString(16).padStart(2, "0")).join("");
      const { client } = this.accept(["phone", "p:" + c]);
      hosts[0].send(JSON.stringify({ t: "open", ch: c }));
      await this.ctx.storage.setAlarm(Date.now() + 20000); // phone not taken by then: close it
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
    return new Response("Not found", { status: 404 });
  }

  partner(ws) {
    for (const t of this.ctx.getTags(ws)) {
      if (t.startsWith("p:")) return this.ctx.getWebSockets("a:" + t.slice(2))[0];
      if (t.startsWith("a:")) return this.ctx.getWebSockets("p:" + t.slice(2))[0];
    }
    return null;
  }

  webSocketMessage(ws, msg) {
    if (this.ctx.getTags(ws).includes("grp")) { // group member: fan out to every other member
      for (const o of this.ctx.getWebSockets("grp")) if (o !== ws) { try { o.send(msg); } catch (e) {} }
      return;
    }
    if (typeof msg === "string") return; // only the computer's control line uses text (pings)
    const other = this.partner(ws);
    if (other) { try { other.send(msg); } catch (e) { try { ws.close(1011, "partner gone"); } catch (x) {} } }
  }

  webSocketClose(ws, code, reason) {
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
