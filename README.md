# Recloudstream — SubIndo

Extension CloudStream 3 (v4.9.x) berisi 7 provider film & series Sub Indo.

## Provider

| Provider | Situs |
|---|---|
| Layarkaca21 | `https://layarkaca21.pro` |
| CGVINDO | `http://178.62.62.73` |
| BioskopKeren | `https://bioskopkeren.top` |
| iQ.com | `https://www.iq.com` |
| Dutamovie21 | `https://dutamovie21.stream` |
| Indomax21 | `https://akses19.indomax21.xyz` |
| Pusatfilm21 | `https://new3.pusatfilm21info.com` |

Extractor bawaan: Putarin, Kotakajaib, AbyssPlayer/Superplayer, Vidhide.org.

## Cara pasang di CloudStream

1. Buka CloudStream → **Settings** → **Extensions** (atau **Pengaturan → Ekstensi**).
2. **Add repository**, isi:

```
https://raw.githubusercontent.com/alfamanz/recloudstream/main/repository.json
```

3. Simpan, lalu install plugin **SubIndo** dari daftar.

## Build lokal

```bash
export ANDROID_HOME=/opt/android-sdk
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
./gradlew make makePluginsJson
```

Hasil:
- `SubIndo/build/SubIndo.cs3` — paket plugin
- `build/plugins.json` — manifest repo

Build otomatis juga jalan di GitHub Actions setiap push ke `master`; hasilnya didorong ke branch `builds`.

## Struktur

```
SubIndo/src/main/kotlin/com/recloudstream/
  SubIndoPlugin.kt        @CloudstreamPlugin, daftar provider + extractor
  Providers.kt            Layarkaca21, CGVINDO, BioskopKeren
  MuviproProvider.kt      Dutamovie21, Indomax21 (satu adapter)
  Pusatfilm21Provider.kt  Next.js App Router + RSC flight
  IqcomProvider.kt        pcw-api.iq.com
  Extractors.kt           Putarin, Kotakajaib, AbyssPlayer, Vidhide
  LinkResolver.kt         embed -> tautan playable
  Utils.kt                helper parsing/HTTP/crypto
```

## Catatan

- iQ.com: banyak judul dibatasi DRM (Widevine), jadi embed diteruskan apa adanya dan mungkin tidak bisa diputar.
- Vidhide.org kadang membalas "Not found" untuk sumber tertentu.
- Streamtape dan Vikingfile dilewati (mati / butuh proof-of-work Cap).
