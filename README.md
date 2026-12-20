# Seinapaneel

Androidi kioskirakendus Home Assistanti seinatahvlile (Fully Kiosk asendus).

## Mida see teeb

- Näitab Home Assistanti täisekraanil, Androidi ülemine ja alumine riba on peidus.
- Käivitub tahvli sisselülitamisel ise ja võib olla tahvli avaekraan.
- Laeb lehe ise uuesti, kui WiFi või Home Assistant kaob.
- Esikaamera on liikumisandur: liikumine äratab ekraani ja liikumise olek läheb Home Assistanti.
- Saadab Home Assistanti aku taseme, laadimise, valgustugevuse ja ekraani oleku.
- Täidab Home Assistantist tulevaid käske.

## Seaded tahvlis

Puuduta **7 korda järjest** ekraani vasakut ülanurka. Avaneb seadete aken: avalehe aadress,
liikumisandur, tundlikkus, ekraani väljalülitamise luba ja avaekraani rakenduse valik.

## Home Assistant

Tahvel kasutab neid abiolemeid:

| Olem | Tähendus |
|---|---|
| `input_text.seinapaneel_kask` | käsk tahvlile |
| `input_number.seinapaneel_aku` | aku % |
| `input_number.seinapaneel_valgus` | valgus (lx) |
| `input_boolean.seinapaneel_liikumine` | liikumine kaamera ees |
| `input_boolean.seinapaneel_ekraan` | ekraan sees |
| `input_boolean.seinapaneel_laeb` | laeb |

Käsk kirjutatakse kujul `käsk:väärtus|id` (id teeb iga käsu unikaalseks):

| Käsk | Näide |
|---|---|
| ekraan sisse | `screen_on` |
| ekraan välja | `screen_off` |
| heledus 0–100 | `brightness:50` |
| lae uuesti | `reload` |
| ava leht | `url:/dashboard-tesla/tesla` |
| häälteade | `tts:Värav on lahti` |
| liikumisandur sisse/välja | `motion:on` / `motion:off` |
| liikumine äratab ekraani | `wake_on_motion:on` / `wake_on_motion:off` |
| tundlikkus 1–100 | `sensitivity:60` |
| saada olek kohe | `status` |

## Ehitamine

Iga `main` haru muudatuse peale ehitab GitHub Actions `Seinapaneel.apk` ja paneb selle väljalaske **latest** alla.
