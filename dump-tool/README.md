<!--
SPDX-License-Identifier: Apache-2.0
Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
Project development assisted by OpenAI Codex (GPT-6).
-->
# GND exportieren

Ein Java-25-JAR übernimmt alle drei Jobs. Der Download filtert PICA+ nach Personen und Familien (`Tp`), Geografika (`Tg`), Körperschaften (`Tb`) und Veranstaltungen (`Tf`). Der Indexer speichert jede ausgegebene JSON-LD-Zeile unter ihrer GND-ID.

Standardmäßig überspringen Download und JSON-LD-Export einen Satz, sobald `008@ $a` eine vorgesehene Umlenkung (`u`) oder Löschung (`d`) kennzeichnet. Nach der Verarbeitung durch den GND-Änderungsdienst tragen die verkürzten Sätze `zu` oder `zd` und fallen ebenfalls heraus. So wird bei der Umlenkung von `1198704225` auf `1137329416` der Quellsatz vor dem Namensmapping ausgefiltert. Der Zielsatz durchläuft die reguläre Auswahl. [GND-Erfassungsleitfaden zur Änderungscodierung, S. 2](https://wiki.dnb.de/download/attachments/50759357/010.pdf#page=2)

## Schnellprobe

Im Projektstamm bauen und mit dem mitgelieferten Bestand starten. Die fünf Treffer landen auf stdout, das Protokoll auf stderr.

```sh
mvn -pl dump-tool clean verify
java -jar dump-tool/target/entityfacts-ng-dump-tool.jar --input data/examples/gnd.pica --offline --format ndjson --output - --gzip=false
```

## Drei Profile, ein Tagesstand

| Job | Liest | Schreibt |
|---|---|---|
| [download](../jobs/download/.env.example) | expandierten CATMIR-Records-Endpunkt | `data/gnd-auswahl.pica.gz` |
| [jsonld](../jobs/jsonld/.env.example) | PICA+-Datei, optional MySQL und Wikimedia Commons | `data/entityfacts.ndjson.gz` |
| [sparkey](../jobs/sparkey/.env.example) | genau diesen NDJSON-Dump | `data/entityfacts.sparkey/{records.spi,records.spl}` |

Die Pfade in der Tabelle gelten für die lokalen Jobprofile. In OpenShift veröffentlicht der Runner den fertigen Dump unter `/dumps/authorities-gnd_entityfacts_<yyyyMMdd-HHmmss>.ndjson.gz`. Der Zeitstempel bezeichnet den Start des Laufs in UTC.

Für einen neuen Checkout die drei Vorlagen in ihre Jobverzeichnisse kopieren. Die folgenden Bash-Befehle erhalten vorhandene Profile.

```sh
umask 077
for job in download jsonld sparkey; do
  test -f "jobs/$job/.env" || cp "jobs/$job/.env.example" "jobs/$job/.env"
done
```

Im Downloadprofil die eigene CATMIR-URL eintragen. Das JSON-LD-Profil liest `DATABASE_URL`, `DATABASE_USERNAME` und `DATABASE_PASSWORD`. Der Datenbanknutzer braucht Leserechte auf `facts` und `sources`. Für einen Offline-Dump `OFFLINE=true` setzen.

`BASE_URL` im JSON-LD-Profil legt die öffentliche Adresse für neue Dumps fest. Standard ist `https://hub.culturegraph.org/entityfacts/`. Bei `BASE_URL=https://daten.example.org/entityfacts/` erzeugt der Exporter für die IDN `102488177` folgende Werte.

| JSON-LD-Feld | Wert |
|---|---|
| `describedBy.@id` | `https://daten.example.org/entityfacts/102488177` |
| `@context` | `https://daten.example.org/entityfacts/context/v1/entityfacts.jsonld` |
| `@id` der GND-Entität | `https://d-nb.info/gnd/102488177` |

Bei einem Pfadpräfix wie `/entityfacts/` muss der Dienst unter diesem Präfix erreichbar sein. Anschließend alle drei Jobs aus dem Projektstamm starten.

```sh
(cd jobs/download && java -jar ../../dump-tool/target/entityfacts-ng-dump-tool.jar) &&
(cd jobs/jsonld   && java -jar ../../dump-tool/target/entityfacts-ng-dump-tool.jar) &&
(cd jobs/sparkey  && java -jar ../../dump-tool/target/entityfacts-ng-dump-tool.jar)
```

In PowerShell führt dieselbe Schleife die Schritte aus.

```powershell
foreach ($job in 'download', 'jsonld', 'sparkey') {
    Push-Location "jobs/$job" -ErrorAction Stop
    try {
        java -jar ../../dump-tool/target/entityfacts-ng-dump-tool.jar
        if ($LASTEXITCODE) { throw "Job $job failed with exit code $LASTEXITCODE" }
    } finally { Pop-Location }
}
```

Der Exporter liest `.env` aus dem Arbeitsverzeichnis und löst dort auch relative Pfade auf. PICA- und NDJSON-Dateien werden nach Erfolg atomar ersetzt. Sparkey verlangt für jeden Lauf ein **neues** Zielverzeichnis in einem vorhandenen Elternverzeichnis. Beim Wiederholen z. B. aus `jobs/sparkey` den Parameter `--output ../../data/zweiter-stand.sparkey` übergeben.

**Der Job sucht den Dump im falschen Verzeichnis?** Beim Start aus `jobs/jsonld` sollte im Log `INPUT=../../data/gnd-auswahl.pica.gz (.env)` stehen. Bei `INPUT=gnd-auswahl.pica.gz (environment)` kommt der Dateiname aus dem Terminal. Ein geerbtes `INPUT` kann auch die CATMIR-Quelle des Downloads oder den NDJSON-Pfad des Indexers überschreiben.

| Terminal | `INPUT` für die aktuelle Sitzung entfernen |
|---|---|
| Windows-Eingabeaufforderung (`cmd.exe`) | `set "INPUT="` |
| PowerShell | `Remove-Item Env:INPUT -ErrorAction SilentlyContinue` |
| Bash | `unset INPUT` |

Danach denselben JAR-Befehl erneut starten. Soll die Variable für andere Programme gesetzt bleiben, verwende aus `jobs/jsonld` für diesen einen Lauf `java -jar ../../dump-tool/target/entityfacts-ng-dump-tool.jar --input ../../data/gnd-auswahl.pica.gz`.

## Die Schalter, die zählen

| Einstellung | Verhalten |
|---|---|
| `NUM_RECORDS=-1` oder `-n -1` | Alle passenden Datensätze. `0` schreibt keinen, `-n 500` die ersten 500 Treffer in Eingabereihenfolge. Die Jobprofile verwenden `-1`. |
| `PICA_EXCLUDE_STATUS` | Ausschlussliste für `008@ $a` bei `FORMAT=pica`. Ohne Eintrag gilt `u,d,zu,zd`. Eine eigene kommagetrennte Liste ersetzt den Standard, etwa `PICA_EXCLUDE_STATUS=zu,zd` in `jobs/download/.env` oder `--pica-exclude-status zu,zd` beim Aufruf. Mit `PICA_EXCLUDE_STATUS=` entfällt der Statusfilter für den PICA-Dump. Der JSON-LD-Export prüft weiterhin alle vier Standardcodes. |
| `INPUT` oder `CATMIR_URL` | Genau eine Quelle auf der höchsten gesetzten Konfigurationsebene. Die URL gehört ins Downloadprofil. |
| `FORMAT=pica`, `ndjson`, `array`, `sparkey` | Rohdaten, ein Objekt pro Zeile, JSON-Array oder lokaler Schlüsselindex. `OUTPUT=-` schreibt einen Datenstrom auf stdout. |
| `GZIP`, `GZIP_LEVEL`, `SPARKEY_SNAPPY` | `.gz` wählt gzip für Dateien. `--gzip` aktiviert es auch auf stdout. Sparkey komprimiert seine Daten unabhängig davon in 8-KiB-Snappy-Blöcken. |
| `STRICT_JSON_VALIDATION` | Standard `true` erkennt doppelte Feldnamen. `false` lässt sie bei Nutzdaten zu. Für den Index bleibt eine eindeutige GND-ID erforderlich. |
| `LANGUAGE`, `DUMP_PROGRESS_INTERVAL_SECONDS` | `de` steuert sprachabhängige Mapping-Felder. Fortschritt erscheint standardmäßig alle 30 Sekunden, bei `0` nur die Abschlussbilanz. Hilfe, Fehler und Protokoll sind auf Englisch. |

Die Kommandozeile hat Vorrang, danach folgen direkte Prozessvariablen, die unterstützten Präfixvarianten, `.env` und die Programmstandards. Einträge in `.env` haben die Form `SCHLÜSSEL=Wert` in UTF-8. `--help` zeigt die CLI-Optionen. Die Jobvorlagen erklären die Einstellungen am Einsatzort.

## Vom Datensatz zum ETag

Der Splitter wählt anhand von PICA `002@` das Metamorph-Mapping. MySQL ergänzt LOD-Links, SQLite speichert Antworten von Wikimedia Commons inklusive Negativtreffern über mehrere Läufe. Der nächste Job kann nach einem Abbruch mit demselben Cache weiterarbeiten. `--offline` verwendet leere Anreicherungsantworten. [Splitter](src/main/resources/gnd_type_splitter.xml) · [Mapping-Regeln](src/main/resources/v1)

Mit leerem Cache fragt der erste Online-Export alle benötigten Commons-Titel ab. Für jedes gefundene Bild bestimmt der kanonische Dateititel per CRC32 einen festen UTC-Tag im Zyklus von `COMMONS_CACHE_TTL_DAYS` Tagen. Bei den voreingestellten 30 Tagen wird so täglich im Mittel rund ein Dreißigstel der Bildmetadaten fällig.

Wird `File:Beispiel.jpg` am 5. Dezember 2026 erstmals geladen, ist es am 21. Dezember ab 00:00 UTC wieder fällig. Bestätigt Commons es an diesem Tag, folgt der nächste Termin am 20. Januar 2027. Ein zweiter Lauf am 21. Dezember verwendet die bestätigte Antwort aus dem Cache.

Vor dem ersten PICA-Block löscht der Online-Export fällige Einträge. Nach ausgefallenen Läufen können mehrere Tage zusammenkommen. Die konfigurierte Frist begrenzt zugleich das Höchstalter seit der letzten Bestätigung. Bei einer Bild-TTL von einem Tag gilt eine Frist von genau 24 Stunden. Für ausdrücklich fehlende Dateien gilt immer die separate Frist `COMMONS_CACHE_MISSING_TTL_DAYS` (Standard 24 Stunden). Eine Löschung bei Commons wird bei der nächsten Abfrage sichtbar.

Läuft die Frist während des Exports ab, fragt der Export den Titel beim nächsten Vorkommen erneut ab. Fehlt der Titel in einer erfolgreichen API-Antwort, entfällt das Bild für diesen Datensatz. Der Zeitstempel bleibt unverändert, beim nächsten Vorkommen folgt eine neue Abfrage. Ein endgültiger API-Fehler bricht den Lauf ab.

Ein PICA-Block umfasst bis zu 1.024 ausgewählte Datensätze (`BATCH_SIZE`). Er endet früher, sobald die Rohdaten zusammen 1.048.576 Zeichen erreichen oder die Eingabe endet. Der letzte Datensatz bleibt vollständig.

Pro Block bündelt der Export die noch abzufragenden Dateititel. Bei `COMMONS_BATCH_SIZE=50` ergeben 53 verschiedene offene Titel zwei Anfragen mit 50 und 3 Titeln. Auch ein einzelner Titel wird im selben Block abgefragt. Für Anfragen gilt der konfigurierte Mindestabstand, bei Wiederholungen zusätzlich die jeweilige Wartezeit. [Cache- und HTTP-Einstellungen](../jobs/jsonld/.env.example)

Bei mehreren Fotos pro GND-ID prüft der Exporter nur die erste nichtleere Bild-URL in der Sortierreihenfolge der LOD-Datenbank. Liefert Wikimedia Commons dafür einen nichtleeren Lizenzcode (`extmetadata.License`), erscheint das Foto als einzelnes `depiction`-Objekt. Fehlt der Code, entfällt `depiction` auch dann, wenn eine `LicenseUrl` vorliegt oder ein späteres Foto einen Code hat.

Wiederholbare Felder sind bei jedem Vorkommen Arrays. Eine einzelne Wirkungszeit steht als `"periodOfActivity": ["2018"]` im Dump. `dateOfBirthAndDeath` enthält ein Array von Strings, `location` ein Array von Feature-Objekten. Die Reihenfolge folgt den PICA-Feldern. Fehlt die Angabe, entfällt das Feld. Das gilt auch für Beziehungsangaben in `relationship` und Filmportal-Einträge in `sameAs`.

Der Indexer übernimmt die UTF-8-Zeile ohne Zeilentrenner. Pro Zeile stehen bis zu einem Achtel des maximalen JVM-Heaps zur Verfügung. Bei Überschreitung nennt der Abbruch die Zeilennummer. Mit `java -Xmx…` lässt sich der Heap für große Einzelsätze anpassen. Unter `<GND-ID>` liegt das JSON-LD, unter `etag:<GND-ID>` dessen SHA-256. Bei mehrfacher ID gewinnt die letzte passende Zeile. Für das aktuelle Ausgabeformat und die Bereinigung um Umlenkungen und Löschungen den JSON-LD-Export aus PICA und anschließend den Indexaufbau erneut ausführen. [HTTP-Semantik](../service/README.md)

Das Index-Zielverzeichnis erst vom Export anlegen lassen. Die fertigen Dateien erscheinen zusammen durch ein atomares Umbenennen. Manche Dateisysteme ersetzen dabei ein leeres Verzeichnis, das zeitgleich unter demselben Namen angelegt wurde.

## Mapping-Änderungen in v0.4.4

Der Code-Review für `v0.4.4` führte zu fünf Änderungen gegenüber `v0.4.3`. Die Beispiele zeigen, was ein neuer Export aus denselben PICA-Daten erzeugt.

| Regel | Änderung im JSON-LD |
|---|---|
| [Geografika](src/main/resources/v1/place.xml) | In `060R` mit `$4=dats` ergibt ein einzelnes `$a1900` den Wert `1900–`, ein einzelnes `$b1931` den Wert `–1931`. Zuvor brauchte ein Zeitraum beide Endpunkte. Auch der offene Zeitraum hat Vorrang vor `$c` und `$d` desselben Feldes. |
| [Personen](src/main/resources/v1/person.xml) | Für das genaue Geburtsdatum aus `datx` genügt jetzt eine Todesangabe (`$b`) in einem beliebigen `060R` mit `$4=datl` oder `datx` desselben Datensatzes. Zuvor musste sie im selben `datx`-Feld stehen. So wird im Test aus `1901` der Wert `3. April 1901`. Fehlt die Todesangabe, greift weiterhin das Geburtsdatum aus `datl`, sofern vorhanden. |
| [Datumsformat](src/main/resources/v1/constants.xml) | Einstellige Jahreszahlen werden mitformatiert. Auf Deutsch wird aus `01.02.7` der Wert `1. Februar 7`. Tag `0` oder `00` bleibt als Originalangabe erhalten, etwa `00.02.1910`. |
| [Ländercodes](src/main/resources/v1/maps.xml) | Für `XA-MK` wechselt die deutsche Bezeichnung von `Makedonien` zu `Nordmazedonien`. |
| [Zeitstempel](src/main/resources/v1/header.xml) | `describedBy.valid` verwendet explizit den gregorianischen Kalender und UTC. Damit passt die Uhrzeit auch bei abweichenden JVM-Einstellungen zum abschließenden `Z`. |

Die Regressionstests verwenden synthetische PICA-Datensätze. [Testfälle](src/test/java/io/github/mbuechner/entityfacts/ng/mapping/MappingDatesTest.java) · [Diff der Mapping-Änderungen](https://github.com/mbuechner/entityfacts-ng/commit/c35702a55f5edcf7108099504b7a8cadd2aefebc)
