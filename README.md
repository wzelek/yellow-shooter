# Yellow Shooter

Społecznościowa strzelanka AR na Androida: telefon jest **wirtualnym pistoletem**,
a zamiast pocisków służy kamera. Gracze noszą papierowe **kamizelki**
(żółta = wróg, czerwona = sojusznik), a trafienie rozpoznaje przetwarzanie obrazu
na żywo — wyłącznie w obszarze celownika.

Lokalna komunikacja między telefonami działa przez **WebRTC**
(szyfrowane kanały danych, mesh P2P bez serwera).

## Rozgrywka

Tryby:

- **Deathmatch** — wszyscy gracze noszą żółte kamizelki; walka każdym z każdym.
- **Drużyny** — automatyczny podział na żółtych i czerwonych; trafiasz
  wyłącznie przeciwników (ogień sojuszniczy jest zablokowany).
- **Trening solo** — bez sieci: ruchome cele na ekranie oraz detekcja
  prawdziwych kamizelek przez kamerę (można testować na wydrukowanej kamizelce).

Zasady:

1. Celujesz **aparatem** (telefon trzymasz jak pistolet); celownik jest na środku ekranu.
2. Gdy celownik "łapie" kamizelkę (indicator **LOCK**), strzał kończy się eliminacją.
3. Strzał: przycisk **ODPAL**, stuknięcie w ekran, klawisze głośności +/−
   albo gwałtowny ruch telefonem (opcja "strzelanie ruchem" w menu).
4. Eliminacja = 3 sekundy odrodzenia. Mecz do 10 punktów (zabrań).

## Jak zagrać ze znajomymi

1. Wszyscy gracze muszą być w tej samej sieci Wi-Fi.
   Najlepiej sprawdza się hotspot telefonu — routery z funkcją
   "AP isolation" blokują bezpośredni ruch między klientami.
2. Każdy instaluje aplikację i wybiera tryb **Drużyny** lub **Deathmatch**.
3. Aplikacja sama wyszuka pozostałych graczy w sieci (rozgłoszenie UDP
   + wymiana sygnalizacji WebRTC) i połączy je szyfrowanymi kanałami danych.
4. Kolor kamizelki zależy od trybu: w DM wszyscy są żółci,
   w drużynach jedna drużyna jest żółta, druga czerwona.
   Wystarczy wydrukować kartki A4 z żółtym lub czerwonym prostokątem.

## Budowanie

Wymagania: JDK 17+, Android SDK (platform 35, build-tools 35), NDK 27,
CMake 3.22.1, dołączony Gradle wrapper.

```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Testy silnika detekcji (host, bez Androida):

```bash
g++ -std=c++17 -O2 -Iapp/src/main/cpp \
    app/src/main/cpp/vest_detect.cpp app/src/main/cpp/test/test_vest_detect.cpp \
    -o /tmp/vest_test && /tmp/vest_test
```

Testy jednostkowe logiki gry i protokołu sieci (JVM):

```bash
./gradlew test
```

## Architektura

| Plik | Rola |
|---|---|
| `app/src/main/cpp/vest_detect.{h,cpp}` | Czysty silnik detekcji w C++17 (bez zależności od Androida): wycinek YUV → RGB → HSV → progi kolorów → flood fill → dominująca kamizelka. Testowalny na hoście. |
| `app/src/main/cpp/jni_bridge.cpp` | Mostek JNI (pakiety wycinka, zera-copy tam, gdzie się da). |
| `VestDetector.kt` | Pakowanie plane'ów YUV_420_888 (planar / NV12 / NV21) + pierścień ostatnich trafień. |
| `CameraController.kt` | CameraX (podgląd + analiza 640x480), mapowanie celownik-sensor w każdej orientacji. |
| `NetManager.kt` | Transport LAN: plane UDP (discovery + sygnalizacja) oraz WebRTC (ruch gry), elekcja hosta, protokół `YS1|...`. |
| `WebRtcMesh.kt` | Mesh WebRTC: kanały danych (bez audio/wideo), SDP w chunkach przez UDP, deterministyczny inicjator (mniejsze id), automatyczne ponawianie łącza. |
| `GameModel.kt` | Czysty model gry (tryby, punkty, walidacja zabójstw) — bez Androida. |
| `HudView.kt` | Celownik, pistolet (recoil/muzzle flash), kill feed, overlaye, cele treningowe. |
| `MainActivity.kt` | Orkiestracja: sesja, sieć, strzelanie, odrodzenia, menu. |

### Przepływ trafienia (tryb sieciowy)

```
strzał + detekcja kamizelki w celowniku (C++/JNI, tylko wycinek!)
  -> SHOT(kolor, area)        [WebRTC, do wszystkich]
  -> pasująca ofiara: ACK     [WebRTC; pierwszy ACK wygrywa]
  -> strzelec: KILLREQ do hosta
  -> host waliduje (żywy, timery, drużyny) i rozgłasza KILL
  -> ofiara: ekran eliminacji + 3 s odrodzenia (RESPAWN)
```

### Komunikacja lokalna (WebRTC)

- **Plane sygnalizacji** (UDP, port 4711): HELLO (discovery/heartbeat),
  SIG (chunki base64 SDP offer/answer), BYE. To jedyne użycie UDP —
 kilka bajtów na start sesji.
- **Plane gry** (WebRTC data channels, DTLS/SCTP): ROSTER, SHOT, ACK,
  KILLREQ, KILL, RESPAWN, RESTART. Bez STUN/TURN — w sieci LAN wystarczy
  kandydaci host/candidate. Mesh: każdy gracz łączy się z każdym;
  inicjuje z nim zawsze gracz z mniejszym id (deterministycznie, bez kolizji offer).
- Host (najniższe id wśród żyjących graczy) prowadzi roster i rozstrzyga
  trafienia; po jego rozłączeniu elekcja powtarza się automatycznie.

### Wydajność

- Analiza **tylko wycinka pod celownikiem** (~10-15% klatki 640x480),
  downsampling do siatki <=80 px; pełna klatka nigdy nie jest przetwarzana.
- Detekcja: ~0,28 ms/klatka na desktopowym x86 dla wycinka 200x160
  (na mobile rzędy sub-milisekund) — duży zapas poniżej budżetu 30 fps.
- Brak alokacji w pętli analizy (pule tablic), jeden wątek JNI.
- To **nie jest sieć neuronowa** — HSV + blob wystarczy do kamizelek i jest
  rząd szybkości szybszy. Interfejs `detectVests()` pozwala podmienić
  algorytm na np. TFLite bez zmian w reszcie gry.

## Grywalizacja

- **Killstreaki** — seria zabójstw bez śmierci: DOUBLE KILL (2), TRIPLE KILL (3),
  KILLING SPREE (5), RAMPAGE (7), UNSTOPPABLE (10+). Śmierć zeruje serię.
- **Bonusy** — LONG RANGE (mały cel = daleki strzał, +1 pkt i więcej XP),
  FIRST BLOOD (pierwsze zabójstwo meczu).
- **Punkty vs zabójstwa** — do wygranej liczy się `score` (zabójstwa z bonusami),
  a nie sama liczba fragów; baner końcowy pokazuje punktację.
- **POZIOMY i rangi** — XP za zabójstwa (bonusy powiększają XP), poziomy
  (500 XP/poziom) i tytuły: Rekrut → Celny → Strzelec → Weteran → Elita → Legenda.
  Statystyki live (XP, zabójstwa, najlepsza seria) trzymane w SharedPreferences.
- **Combo w treningu** — co 5. trafienie z rzędu bez pudła: +1 pkt i baner COMBO;
  pasek statusu pokazuje combo i trafność.

## Radar sojuszników

W trybie **Drużyny** kamera dodatkowo skanuje cały kadr (rzadziej niż celownik,
niską rozdzielczością — siatka ≤80 px) w poszukiwaniu **czerwonych kamizelek
sojuszników**. Każdy wykryty kontakt (kierunek + szacowany dystans z wielkości
bloba, model pinhole przy założonej szerokości kamizelki 0,5 m) trafia na
**radar w lewym dolnym rogu**: strzałka = Ty (góra = kierunek celowania),
czerwone kropki = sojusznicy, łuk = stożek widzenia.

- Śledzenie kontaktów z EMA i wygaśnięciem po 2,5 s bez wykrycia.
- Zasięg radaru: ~12 m (powyżej — blob za mały, by go różnić od szumu).
- Przełącznik w menu (domyślnie WŁ; działa tylko w trybie Drużyny).
- Matematyka (kierunek/dystans) w czystym obiekcie `RadarMath` — testy JVM.

## Znane ograniczenia

- Brak autorytatywnego serwera — sieć LAN opiera się na zaufaniu
  (impreza, nie e-sport).
- "Pierwszy ACK wygrywa" — przy dwóch pasujących kamizelkach w celowniku
  ofiara wybiera losowo (kto pierwszy się zgłosi).
- Rozgłoszenie UDP bywa blokowane przez "AP isolation" na routerach;
  wtedy trzeba łączyć urządzenia przez hotspot telefonu.
- Dystans "do zabicia" nie jest limitowany (blob tylko musi przekroczyć
  minimalny area).
- APK jest duże (~30 MB) przez biblioteki natywne WebRTC dla wszystkich ABI.

## Pomysły na później

- Dźwięki (strzał, trafienie), animowany pistolet 3D.
- Tryb "szpieg" — jedna czerwona kamizelka wśród żółtych.
- Statystyki sesji, historia meczów, eksport wyników.
- Signaling przez serwer (poza sieć LAN) z wykorzystaniem gotowego mesh.
