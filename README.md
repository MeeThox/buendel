# Bündel

Mehrere Android-Handys und Windows-PCs rechnen zusammen an einer KI. Alles läuft auf den Geräten, ohne Cloud. Je mehr Geräte, desto größer darf das Modell sein.

Texte rechnet [llama.cpp](https://github.com/ggml-org/llama.cpp), Bilder [stable-diffusion.cpp](https://github.com/leejet/stable-diffusion.cpp).

## So arbeiten die Geräte zusammen

| | Wann | Was passiert |
|---|---|---|
| **Verteilt** | Das Modell ist zu groß für ein Gerät | Jedes Gerät hält einen Teil der Schichten und rechnet nur diesen Teil. |
| **Team** | Das Modell passt auf mehrere Geräte ganz | Jedes davon schreibt einen eigenen Entwurf, eines macht daraus die Antwort. |

Die App wählt selbst. Unter Modelle, dann Modell antippen, lässt es sich auch von Hand wählen.

Ist ein PC dabei, bekommt er beim Verteilen zuerst so viele Schichten, wie hineinpassen, denn er rechnet deutlich schneller. Die Handys übernehmen den Rest.

Hat der PC eine Grafikkarte mit eigenem Speicher, rechnet sie mit. Sie zählt zum Speicher dazu und ist mehrmals so schnell wie der Prozessor. Unter Einstellungen lässt sie sich ausschalten, etwa zum Spielen. Macht sie Probleme, geht es von selbst ohne sie weiter.

Verteilen bringt **Platz für größere, klügere Modelle**, nicht mehr Tempo: Pro Wort wandern Daten durchs WLAN. 5 GHz oder WLAN 6 und kurze Wege zum Router helfen.

Fällt ein Gerät aus, merkt das Bündel es nach etwa zehn Sekunden und verteilt sich neu auf die übrigen.

## Wann gerechnet wird

Nur solange Bündel offen ist.

- **Handy:** Andere App davor oder Bildschirm aus: Es rechnet weiter, oben steht eine Benachrichtigung. App aus der Liste gewischt, zweimal Zurück oder **Beenden** in der Benachrichtigung: Alles stoppt, der Speicher ist frei.
- **PC:** Fenster verkleinert: Er rechnet weiter und schläft nicht ein. Fenster geschlossen: Alles stoppt.

## Bilder

Im Chat auf **Bild** tippen und beschreiben, was zu sehen sein soll. Deutsch reicht.

| | Auf dem PC | Auf dem Handy |
|---|---|---|
| **Größe** | 1024 × 1024, 832 × 1216 oder 1216 × 832 | halb so breit und hoch |
| **Dauer** | mit einer Radeon RX 5500 XT (8 GB) 40 bis 50 Sekunden, mit Vorlage 1 bis 2 Minuten, nur mit dem Prozessor knapp 7 Minuten. Belegt ein Spiel die Karte mit, dauert es länger | einige Minuten, auf einem echten Handy noch nicht gemessen |
| **Voraussetzung** | `Buendel.exe` ist offen | etwa 12 GB Arbeitsspeicher, davon 3 GB frei, und ein Prozessor ab etwa 2022 |

- **Einmal laden:** Das Bildmodell FLUX.2 klein ist 5,2 GB groß. Es reicht auf einem Gerät im Bündel, geladen wird es im Chat oder unter Modelle.
- **Wer rechnet:** Wer das Modell hat. Haben es mehrere, nimmt Bündel den PC, und das Handy springt ein, wenn er aus ist. Geräte ohne Bildmodell lassen ein anderes für sich rechnen.
- **Vorlage:** Mit einem Foto aus der Kamera, aus den Fotos oder aus einer Datei zeigst du, wie es aussehen soll. Dazu schreibst du, was daraus werden soll. **Ändern** nimmt ein fertiges Bild als Vorlage. Das Foto bleibt im Bündel.
- **Sprachmodell:** Am PC rechnet ein kleines daneben weiter. Fehlt der Platz auf der Grafikkarte, macht es Pause und startet nach dem Bild von selbst wieder. Am Handy macht es immer Pause.
- **Speichern** legt das Bild am Handy in die Fotos (ab Android 10), am PC in die Downloads. Sonst liegt es nur auf dem Gerät, das gefragt hat, und verschwindet mit dem Gespräch.

## Einrichten

1. **Handy:** `dist/Buendel.apk` darauf kopieren, antippen und die Installation aus dieser Quelle erlauben. Es braucht Android 9 und einen 64-Bit-Prozessor.
   **PC:** `dist/Buendel.exe` starten. Es braucht Windows 10 oder 11 mit 64 Bit. Beim ersten Start richtet sie sich unter `%LOCALAPPDATA%\Buendel` ein.
2. Auf dem ersten Gerät **Neues Bündel anlegen**, dann **Gerät hinzufügen**. Dort steht der Code.
3. Auf jedem weiteren Gerät **Einem Bündel beitreten** und den Code eingeben. Alle müssen im selben Netz sein.
4. Unter **Modelle** eines laden und starten. Beim Team holen sich die anderen Geräte die Datei direkt vom ersten.

Auf allen Geräten sollte dieselbe Fassung von Bündel laufen.

**Updates:** Auf dem Handy sieht Bündel beim Start und danach alle sechs Stunden selbst nach, ob es eine neuere Fassung gibt, und zeigt sie auf der Seite Bündel an. Installiert wird erst nach einem Tippen auf **Aktualisieren**, und Android fragt noch einmal nach. Bündel, Einstellungen und Modelle bleiben erhalten. Von Hand geht es unter Einstellungen, **Updates**. `Buendel.exe` wird von Hand ausgetauscht.

**Geladene Modelle** bleiben bei jedem Update erhalten, auch halbe Downloads gehen dort weiter, wo sie waren. Wird die App gelöscht, löscht Android ihre Modelle mit. Wer das nicht will, schaltet unter Modelle **Modelle auch nach einer Neuinstallation behalten** ein (ab Android 11). Android nennt das „Zugriff auf alle Dateien“. Die Modelle liegen dann im Ordner `Buendel` auf dem Handy, und eine neu installierte App prüft und übernimmt sie, sobald die Erlaubnis wieder an ist.

**Xiaomi:** HyperOS bremst Apps sehr streng, sobald eine andere davor liegt. In den Einstellungen der App die Akku-Beschränkung ausschalten, auf jedem Handy.

**Windows-Firewall:** Sperrt sie die anderen Geräte aus, steht das im Fenster, mit dem Knopf **Freigeben** daneben. Die Regel gilt nur für Bündel und nur für das eigene Netz.

## In IntelliJ und anderen Programmen

Bündel spricht zwei Sprachen, die fast jedes KI-Programm versteht:

| | Was es bringt | Adresse |
|---|---|---|
| **Als Modell** | Das Programm arbeitet mit deinem Bündel statt mit der Cloud. | `http://127.0.0.1:8765/v1` |
| **Über MCP** | Das Programm behält sein Modell und gibt Aufgaben an dein Bündel ab. | `http://127.0.0.1:8765/mcp` |

Am PC steht unter Einstellungen **In IntelliJ und anderen Programmen** für IntelliJ, Codex, Claude Code, Cursor und VS Code, was wo hineingehört, fertig zum Kopieren und mit dem Schlüssel.

- Bündel muss offen sein. Läuft noch kein Modell, startet bei der ersten Frage das zuletzt benutzte. Hast du es von Hand beendet, bleibt es aus.
- Als Modell gehen `/v1/chat/completions`, `/v1/responses` und `/v1/messages`, mit Werkzeugen, eigenen Anweisungen und Antworten im Strom.
- MCP hat die Werkzeuge `buendel_fragen`, `buendel_bild`, `buendel_status`, `buendel_modelle`, `buendel_starten` und `buendel_beenden`.
- Bilder gibt es über `buendel_bild` und über `/v1/images/generations`, bisher nur nach Beschreibung, ohne Vorlage. Bündel hebt sie 30 Tage auf und nennt den Ort der Datei.
- Hängt man im Team-Modus `-team` an den Modellnamen, antworten alle Geräte gemeinsam.
- Programmier-Agenten schicken schon mit der ersten Frage 10.000 bis 25.000 Token mit. Die muss das Modell erst lesen, danach merkt es sie sich. Kleine Modelle kommen mit den vielen Werkzeugen nicht zurecht, dafür sollte es mindestens gpt-oss 20B sein.
- Programme auf anderen Geräten erreichen Bündel erst, wenn der Zugriff aus dem Netz eingeschaltet ist, siehe unten.

## Im Browser

Geräte ohne Bündel können im Browser mitbenutzen, was läuft: in der App unter Einstellungen **Im Browser benutzen** einschalten und die angezeigte Adresse öffnen. Die PIN steht daneben.

## Sicherheit

- Zwischen den Geräten ist alles verschlüsselt (AES-GCM, Schlüssel aus dem Code). Wer den Code nicht kennt, kommt nicht hinein.
- Die Rechendienste von llama.cpp hören nur auf dem Gerät selbst. Ins Netz führt nur der verschlüsselte Tunnel.
- Der Zugriff aus dem Netz ist anfangs aus und **nicht** verschlüsselt. Nur im eigenen Netz einschalten.
- Programme brauchen immer den Schlüssel, auch auf demselben Gerät.
- Updates kommen über HTTPS, werden gegen die Prüfsumme vom Server geprüft, und Android nimmt sie nur mit derselben Signatur an. Zum Server geht dabei nur die Nummer der eigenen Fassung.
- Jede Modelldatei wird nach dem Laden gegen eine feste Prüfsumme geprüft.

## Ordner

| Ordner | Inhalt |
|---|---|
| `android/core` | Die ganze Logik in Kotlin, ohne Android. Läuft auch am PC und ist dort getestet. |
| `android/app` | Die Android-App: Dienst, Fenster und die fertigen Dateien von llama.cpp und stable-diffusion.cpp. |
| `web` | Die Oberfläche (React). Landet beim Bauen in der App und in der EXE. |
| `desktop` | `Buendel.exe`: das Fenster (C#, WebView2). Es startet den Kern und beendet ihn wieder. |
| `desktop/kern` | Verbindet `android/core` mit Windows. Gehört zum Gradle-Projekt in `android`. |
| `desktop/engine` | Die fertigen llama.cpp-Dateien für Windows. |
| `desktop/bilder` | Die fertigen stable-diffusion.cpp-Dateien für Windows. |
| `desktop/paket` | Hier entsteht `kern.zip`, das in der EXE steckt. |

## Bauen

```bash
# Oberfläche, nur nach Änderungen in web/
cd web && npm install && npm run build

# App. Gradle braucht Java 21, zum Beispiel das aus Android Studio:
# JAVA_HOME="C:/Program Files/Android/Android Studio/jbr"
cd android && ./gradlew :core:test :app:assembleDebug
cp app/build/outputs/apk/debug/app-debug.apk ../dist/Buendel.apk

# PC-Programm: erst der Kern, dann die EXE. Braucht .NET 9 und ein JDK 21 oder neuer mit jlink,
# dessen Ordner in android/gradle.properties als buendel.jdk steht.
cd android && ./gradlew :pc:kern
cd ../desktop && dotnet publish Buendel.csproj -c Release -o ../dist
```

**Neue Fassung verteilen:** `versionCode` und `versionName` in `android/app/build.gradle.kts` erhöhen, bauen und `dist/Buendel.apk` auf cdn.mcaffen.de unter Dateien als `apk/Buendel.apk` hochladen. Mehr ist nicht nötig: Die Seite `buendel.php` dort liest die Fassung aus der APK, und die Handys melden das Update von selbst. Datei, Größe und Prüfsumme eines Modells in `Catalog.kt` dabei nie ändern, sonst müssen es alle neu laden. Die APK muss immer mit demselben Schlüssel signiert sein, hier dem Debug-Schlüssel dieses PCs (`~/.android/debug.keystore`). Geht er verloren, lässt sich nichts mehr darüber installieren.

Ein „Handy“ am PC starten, zum Ausprobieren ohne echtes Gerät: `./gradlew :core:devNode`, danach `de.buendel.core.DevNodeKt` mit Name, Port, Datenordner, llama.cpp-Ordner, Arbeitsspeicher in GB und Webordner aufrufen. Mit der Umgebungsvariablen `BUENDEL_KARTE=1` spielt es einen PC mit Grafikkarte. Bilder rechnet es, wenn `BUENDEL_BILDER` (als PC) oder `BUENDEL_HANDYBILDER` (als Handy) auf den Ordner `desktop/bilder` zeigt.

## llama.cpp erneuern

Die Dateien in `android/app/src/main/jniLibs/arm64-v8a` stammen aus der offiziellen Android-Ausgabe **b13368** (`arm64`, SHA-256 `a0c7515f835dcc79ee53e67d4153fe90c7737539ef4d77ecacbe7ed3233f8c84`), mit `llvm-strip` verkleinert.

- Android startet Programme nur aus diesem Ordner und nur mit Namen der Form `lib….so`. Darum heißt `llama-server` hier `libllama-server.so` und `ggml-rpc-server` heißt `libbuendel-rpc.so`.
- Die Dateien in `desktop/engine` stammen aus der Windows-Ausgabe derselben Fassung (`cpu-x64`, SHA-256 `6ddc1b22f4d41c191097cb1474e6ccc64d76f006c2b178cb04c61e64cddc103f`). Für die Grafikkarte kommt aus der Ausgabe `vulkan-x64` nur `ggml-vulkan.dll` dazu (SHA-256 der ZIP-Datei `77549767d85ad0fa04d8c5823394baad7b24ee032e2f444b065c65d51e125a07`).
- Alle Geräte im Bündel brauchen dieselbe Fassung. Deshalb immer beide Ordner und `ENGINE_VERSION` in `Engine.kt` zusammen erneuern. Bündel prüft das und sagt es, wenn eine nicht passt.

## stable-diffusion.cpp erneuern

Beide Seiten kommen aus derselben Fassung, **master-1300-43c763e**.

- `desktop/bilder` stammt aus der Windows-Ausgabe mit Vulkan (SHA-256 der ZIP-Datei `cf6b9b5a947d8f718fa1a1473ebadcc82658d300082cb5eceb071ca72f06d3a5`), ohne `sd-cli.exe`.
- `libbuendel-bild.so` in `jniLibs` ist `sd-server`, selbst gebaut mit dem Android-NDK r28c, denn eine Android-Ausgabe gibt es nicht. Im Quellordner reicht `git submodule update --init ggml`, dann:

```bash
cmake -S . -B arm -G Ninja -DCMAKE_TOOLCHAIN_FILE=$NDK/build/cmake/android.toolchain.cmake \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-28 -DANDROID_STL=c++_static -DCMAKE_BUILD_TYPE=Release \
  -DSD_OPENSSL=OFF -DSD_WEBP=OFF -DSD_WEBM=OFF -DSD_SERVER_BUILD_FRONTEND=OFF -DSD_BUILD_PCH=OFF \
  -DGGML_NATIVE=OFF -DGGML_OPENMP=OFF -DGGML_CPU_ARM_ARCH=armv8.2-a+dotprod+fp16+i8mm
cmake --build arm --target sd-server
llvm-strip --strip-all -o libbuendel-bild.so arm/bin/sd-server
```

Es braucht einen Prozessor mit i8mm. `AndroidPlatform.kt` sieht vorher nach und bietet Bilder sonst nicht an.

Eine Vorlage läuft über ein eigenes Rezept in `Studio.kt`, weil der Server sie sonst auf ein Megapixel vergrößert und eine Karte mit 8 GB dann vier Minuten rechnet. Nach einem Wechsel der Fassung beides prüfen: ein Bild ohne und eines mit Vorlage.
