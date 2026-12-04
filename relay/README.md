# SK Relay

Lets the phone reach the computer from anywhere (mobile data, another country) with no VPN, IP or extra app.
A Cloudflare Worker + one Durable Object per computer (keyed by its 9-digit SK ID). It only forwards bytes:
the phone ↔ computer protocol is already end-to-end encrypted (ECDH + AES-GCM, the computer key is pinned on the phone),
so the relay cannot read or change anything. The computer's relay key is stored as a hash (first use wins).

Deploy: `npx wrangler deploy` (needs a Cloudflare API token in `CLOUDFLARE_API_TOKEN`; never commit it).
