# AudioLink – PC-Systemton aufs Android-Handy (AudioRelay-Alternative)

- `pc/` – Windows-Tray-App (.NET 8, WASAPI-Loopback). Startet automatisch mit Windows (beim 1. Start aktiviert), Rechtsklick auf das Tray-Icon: Status / Autostart / Beenden.
- `android/` – Android-App (Kotlin, AudioTrack LOW_LATENCY). Foreground-Service, startet nach Boot, findet den PC selbst per Broadcast.

## Funktionsweise
PC sendet alle 2 s einen Beacon (UDP 49200). Das Handy sieht ihn, meldet sich per UDP 49201 an und bekommt den Systemton
als Opus (48 kHz Stereo, 10-ms-Pakete, 160 kbit/s VBR, jedes Paket zusätzlich redundant im nächsten → ca. 300 kbit/s). Der PC fragt den Systemton alle 10 ms ab (NAudio-Standard wären 50 ms), Opus läuft im Low-Delay-Modus. Das Handy misst die tatsächliche Paket-Verspätung und puffert nur so viel wie nötig (gutes WLAN ~20–30 ms), merkt sich wiederkehrende WLAN-Hänger und gleicht Uhr-Drift unhörbar aus. Latenz-Modus in der App: Minimal / Ausgewogen / Stabil. Findet das Handy keinen Beacon, scannt es aktiv das WLAN-Subnetz.
Die PC-Aufnahme läuft nur, solange ein Handy angemeldet ist. Lag-Schutz: läuft der Puffer über (>40 ms), werden alte Pakete verworfen.
"Nur bei eingeschaltetem Display" = Verbindung nur, wenn du am Handy bist.

## Bauen
GitHub Actions (`.github/workflows/build.yml`) baut `AudioLink.exe` und `app-debug.apk`.
Lokal: `dotnet publish pc -c Release` bzw. `gradle -p android assembleDebug`.

## Hinweise
- Windows-Firewall-Dialog beim ersten Start mit "Zulassen" bestätigen (privates Netz).
- Android: APK-Installation aus unbekannter Quelle erlauben, Akku-Optimierung für die App ausschalten.

## Tests
- `dotnet run --project tests/pc -c Release` – PC-Kette (Resampler + Opus) mit 44,1/48/96 kHz, Sinus-Analyse pro 10-ms-Fenster.
- `gradle -p android testDebugUnitTest` – simuliert schlechtes WLAN (Jitter, Hänger, 1 % Verlust, Uhr-Abweichung, Pause) und vergleicht mit dem alten Verfahren.
