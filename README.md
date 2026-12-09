# SK Video Downloader

YouTube، Facebook، TikTok، Instagram، X، Vimeo اور 1000+ ویب سائٹس سے ویڈیو اور آڈیو ڈاؤن لوڈ کرنے کا پرائیویٹ سافٹ ویئر — پاس ورڈ یا Gmail سے محفوظ لاگ ان۔
Windows، Mac، Android، iPhone/iPad — ہر جگہ چلتا ہے، اور فون یا کمپیوٹر پر "ایپ" کی طرح انسٹال ہو جاتا ہے۔

---

## ⭐ Sab se asaan: tayyar App (Roman Urdu)

Har dafa `main` par push hone par GitHub khud dono apps banata hai:
**Repo → Releases → Latest** (repo private hai, is liye pehle GitHub par login hona zaroori hai).

| Device | File | Kaise install karein |
|---|---|---|
| 💻 Laptop / PC (Windows) | `SK-Downloader-Setup.exe` | File chalaein → Next → Install. Desktop par "SK Downloader" ka icon ban jaye ga. Windows "unknown publisher" kahe to **More info → Run anyway**. |
| 📱 Mobile (Android) | `SK-Downloader.apk` | Phone par download karein → kholein → "Install unknown apps" ki ijazat dein → Install. |

**Mobile app:**
- Link paste karein, ya YouTube / Facebook / TikTok / Instagram mein **Share → SK Downloader** dabaein.
- Video (4K tak), Audio (MP3, M4A, OPUS, WAV, FLAC) ya dono.
- Download ke baad app **poochti hai kahan save karna hai** (folder aur naam aap chunein). Settings mein "Save automatically" chunein to seedha `Download/SK Downloader` mein jaye gi.
- Sab kuch phone par hi chalta hai — computer ya server ki zaroorat nahi. Agar koi site kaam karna chhor de: **⚙️ Settings → Update engine**.
- Optional PIN lock (Settings).

**Laptop app:**
- Install ke baad SK Downloader browser mein khulta hai (account bana kar login karein).
- Kisi file par **Save** dabaein → Windows ka "Save As" khulta hai: folder aur naam khud chunein (Chrome / Edge).
- Chhoti window mein **Change folder…** se default download folder badal sakte hain.
- "Allow my phone" tick karein to usi Wi-Fi par phone se bhi chala sakte hain.

**Kaunsi sites?** YouTube, Facebook, Instagram, TikTok, X/Twitter, Vimeo, Dailymotion, Reddit, SoundCloud aur 1000+ doosri. Sirf private / login wali videos nahi chaltin. Sirf woh videos download karein jin ka aap ko haq ho.

---

## کہاں چلائیں؟ (اپنی ضرورت کے مطابق ایک چنیں)

| آپ کیا چاہتے ہیں | طریقہ |
|---|---|
| صرف اپنے Windows کمپیوٹر پر | **A** |
| کمپیوٹر + گھر کے Wi-Fi پر فون (Android / iPhone) سے بھی | **B** |
| صرف Android فون پر (کمپیوٹر کے بغیر) | **C** |
| کہیں سے بھی، کسی بھی فون سے (انٹرنیٹ سرور / کلاؤڈ) | **D** |
| Mac یا Linux | **E** |

### پہلے یہ دو چیزیں انسٹال کریں (A، B کے لیے)
1. **Python** — https://www.python.org — انسٹال کرتے وقت **Add python.exe to PATH** پر ضرور ٹک لگائیں۔
2. **FFmpeg** — Command Prompt میں `winget install ffmpeg` لکھیں (HD ویڈیو اور تمام آڈیو فارمیٹس کے لیے ضروری)۔

### A) صرف اس کمپیوٹر پر — Windows
`start-windows.bat` پر ڈبل کلک کریں۔ براؤزر میں http://localhost:5000 کھل جائے گا۔

### B) کمپیوٹر + فون (ایک ہی Wi-Fi پر)
1. `start-windows-with-phone.bat` پر ڈبل کلک کریں۔ Windows Firewall پوچھے تو **Allow** (Private networks) دبائیں۔
2. کالی ونڈو میں ایک ایڈریس لکھا آئے گا، جیسے `http://192.168.1.5:5000` — یہی ایڈریس فون کے براؤزر میں کھولیں۔
3. جب تک کمپیوٹر پر یہ ونڈو کھلی ہے، فون سے ڈاؤن لوڈ ہوتا رہے گا۔ فائل **Save** دبا کر فون میں آ جاتی ہے۔

### C) صرف Android فون پر
1. F-Droid سے مفت **Termux** ایپ انسٹال کریں (Play Store والا پرانا ہے)۔
2. یہ `video-downloader` فولڈر فون میں کاپی کریں، Termux میں اس فولڈر میں جا کر لکھیں: `bash start-android-termux.sh`
3. Chrome میں http://localhost:5000 کھولیں۔ ویڈیوز فون کے **Download/SK-Video-Downloader** فولڈر میں محفوظ ہوں گی۔

> iPhone/iPad پر یہ سافٹ ویئر خود نہیں چل سکتا (Apple اجازت نہیں دیتا) — iPhone کے لیے طریقہ **B** یا **D** استعمال کریں۔

### D) انٹرنیٹ سرور / کلاؤڈ (کہیں سے بھی استعمال)
کسی بھی VPS یا Docker سرور پر: `docker compose up -d` — پھر `http://SERVER-IP:5000`۔
- `data` فولڈر ضرور محفوظ رکھیں، اس میں اکاؤنٹس ہیں۔
- اپنا ڈومین + https لگائیں (Caddy، nginx یا Cloudflare Tunnel) اور `docker-compose.yml` میں `HTTPS=1`، `TRUST_PROXY=1`، `PUBLIC_URL` سیٹ کریں۔
- ⚠️ YouTube اکثر کلاؤڈ سرورز کو بلاک کر دیتا ہے ("Sign in to confirm you're not a bot")۔ گھر کا کمپیوٹر (طریقہ B) سب سے بہتر چلتا ہے۔

### E) Mac / Linux
`./start-mac-linux.sh` (صرف یہ کمپیوٹر) یا `./start-mac-linux.sh phone` (فون بھی)۔ FFmpeg: `brew install ffmpeg` یا `sudo apt install ffmpeg`۔

---

## فون / کمپیوٹر پر ایپ کی طرح انسٹال کریں
- **iPhone / iPad (Safari):** Share بٹن ⬆️ → **Add to Home Screen**
- **Android (Chrome):** ⋮ مینو → **Add to Home screen** / **Install app**
- **Windows / Mac (Chrome یا Edge):** ایڈریس بار میں ⊕ **Install** آئیکن

---

## لاگ ان
- **پہلی بار:** جو اکاؤنٹ سب سے پہلے بنے گا وہ **مالک (Owner)** ہوگا۔
- **دو طریقے:** یوزر نیم + پاس ورڈ، یا **Continue with Google (Gmail)**۔ ایک ہی اکاؤنٹ میں دونوں بھی جوڑ سکتے ہیں (👤 اکاؤنٹ پیج → Connect Gmail)۔
- **ہمیشہ لاگ ان:** ایک بار لاگ ان کریں، جب تک خود **Logout** نہ دبائیں، لاگ ان رہیں گے — کمپیوٹر یا سرور بند/چالو ہونے پر بھی۔
- **👁 آئیکن:** پاس ورڈ لکھتے وقت دیکھنے/چھپانے کے لیے۔
- **پاس ورڈ hash میں محفوظ:** پاس ورڈ کبھی سادہ لکھا ہوا محفوظ نہیں ہوتا، کوئی بھی (مالک بھی) اسے پڑھ نہیں سکتا۔
- **نئے لوگ:** ⚙ Settings میں مالک خود یوزر بنا سکتا ہے (پاس ورڈ یا Gmail کے ساتھ)، یا "Allow anyone to create an account" آن کر سکتا ہے۔ ہر یوزر کی فائلیں الگ ہیں۔

### Gmail لاگ ان آن کرنا (ایک بار، 5 منٹ)
1. https://console.cloud.google.com پر جائیں → نیا پروجیکٹ بنائیں۔
2. **APIs & Services → OAuth consent screen** → External → ایپ کا نام اور اپنی ای میل لکھیں → Save۔
3. **Credentials → Create credentials → OAuth client ID** → Type: **Web application**۔
4. **Authorized redirect URIs** میں وہ ایڈریس ڈالیں جو ایپ کے ⚙ Settings صفحے پر لکھا ہے (جیسے `http://localhost:5000/auth/google/callback`)۔
5. Client ID اور Client secret کاپی کر کے ⚙ Settings میں پیسٹ کریں → Save۔

> Google صرف `localhost` یا https ڈومین پر Gmail لاگ ان کی اجازت دیتا ہے۔ اس لیے Wi-Fi والے ایڈریس (`192.168...`) پر فون سے یوزر نیم/پاس ورڈ سے لاگ ان کریں؛ Gmail لاگ ان کمپیوٹر پر (localhost) اور https سرور (طریقہ D) پر چلتا ہے۔

---

## ڈاؤن لوڈ
- **🌐 Sites** — YouTube، Facebook، TikTok، Instagram کے علاوہ X، Vimeo، Dailymotion، Reddit، SoundCloud اور 1000+ دوسری سائٹس
- **🎬 Video** — کوالٹی: Best، 4K، 2K، 1080p، 720p، 480p، 360p — فارمیٹ: MP4، MKV، WEBM، MOV
- **🎵 Audio only** — MP3، M4A، OPUS، OGG، WAV، FLAC، Original — کوالٹی 64 سے 320 kbps
- **🎬+🎵 Video + Audio** — ایک ساتھ ویڈیو اور اس کی الگ آڈیو فائل

## سیکیورٹی
- پاس ورڈ scrypt hash میں، 5 غلط کوششوں پر 15 منٹ کا لاک۔
- ہر ڈیوائس کا الگ لاگ ان؛ Logout پر وہ لاگ ان سرور سے بھی ختم۔ پاس ورڈ بدلنے پر باقی سب ڈیوائسز لاگ آؤٹ۔ "Log out all other devices" بٹن بھی موجود۔
- CSRF ٹوکن، HttpOnly کوکیز، Gmail لاگ ان میں PKCE + state + nonce۔
- صرف YouTube / Facebook / TikTok / Instagram کے لنک قبول۔
- پاس ورڈ بھول جائیں: مالک ⚙ Settings سے نیا یوزر بنا دے، یا اگر مالک خود بھول جائے اور Gmail جڑا ہو تو Gmail سے لاگ ان کر کے نیا پاس ورڈ بنائیں۔ آخری حل: `data` فولڈر ڈیلیٹ کریں (سب اکاؤنٹس ختم، ویڈیوز محفوظ)۔

## اگر کوئی ویڈیو ڈاؤن لوڈ نہ ہو
- پلیٹ فارم اکثر تبدیلیاں کرتے ہیں — start فائل دوبارہ چلائیں، yt-dlp خود اپڈیٹ ہو جاتا ہے۔
- پرائیویٹ ویڈیوز (جو صرف لاگ ان کر کے نظر آتی ہیں) ڈاؤن لوڈ نہیں ہوں گی۔

## اہم
صرف اپنی ویڈیوز یا وہ ویڈیوز ڈاؤن لوڈ کریں جن کی اجازت ہو۔ دوسروں کی ویڈیوز دوبارہ اپلوڈ کرنا کاپی رائٹ کی خلاف ورزی ہو سکتی ہے۔

## Advanced settings (environment variables)
`HOST` (0.0.0.0 = allow other devices) · `PORT` · `DATA_DIR` · `DOWNLOAD_DIR` · `HTTPS=1` · `TRUST_PROXY=1` · `PUBLIC_URL` · `GOOGLE_CLIENT_ID` / `GOOGLE_CLIENT_SECRET`

> Repo home (apps): shahmzjkhan3-max/Sk-tech-apps — signed release build verification.
