# AudioLink – PC-Systemton aufs Android-Handy (AudioRelay-Alternative)

- `pc/` – Windows-Tray-App (.NET 8, WASAPI-Loopback). Startet automatisch mit Windows (beim 1. Start aktiviert), Rechtsklick auf das Tray-Icon: Status / Autostart / Beenden.
- `android/` – Android-App (Kotlin, AudioTrack LOW_LATENCY). Foreground-Service, startet nach Boot, findet den PC selbst per Broadcast.

## Funktionsweise
PC sendet alle 2 s einen Beacon (UDP 49200). Das Handy sieht ihn, meldet sich per UDP 49201 an und bekommt den Systemton
als unkomprimiertes PCM (48 kHz/16 Bit/Stereo, 5-ms-Pakete) → verlustfreie Qualität, ca. 1,5 Mbit/s.
Die PC-Aufnahme läuft nur, solange ein Handy angemeldet ist. Lag-Schutz: läuft der Puffer über (>40 ms), werden alte Pakete verworfen.
"Nur bei eingeschaltetem Display" = Verbindung nur, wenn du am Handy bist.

## Bauen
GitHub Actions (`.github/workflows/build.yml`) baut `AudioLink.exe` und `app-debug.apk`.
Lokal: `dotnet publish pc -c Release` bzw. `gradle -p android assembleDebug`.

## Hinweise
- Windows-Firewall-Dialog beim ersten Start mit "Zulassen" bestätigen (privates Netz).
- Android: APK-Installation aus unbekannter Quelle erlauben, Akku-Optimierung für die App ausschalten.
- Status: NICHT kompiliert/getestet (Build-Umgebung hatte kein .NET/Android-SDK). Erwartet: kleinere Compilerfehler beim ersten Build.
