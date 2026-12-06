<!--
SPDX-License-Identifier: Apache-2.0
Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
Project development assisted by OpenAI Codex (GPT-6).
-->
# Entity Facts – vom Dump zum Datendienst

Michael Büchner, Deutsche Digitale Bibliothek

## Die Idee

Wir nutzen ein Dump-Tool für zwei Zugänge zu Entity Facts: einen JSON-LD-Dump zum Herunterladen im NDJSON-Format und einen schlanken Datendienst für einzelne GND-IDs. Für schnelle ID-Abfragen verpacken wir eine Sparkey-Datenbank (siehe https://github.com/spotify/sparkey) zusammen mit einem HTTP-Dienst in ein versioniertes Docker-Container-Image. OpenShift betreibt daraus austauschbare, stateless und wenn nötig auch parallel laufende Instanzen.

**Die aufwendige Arbeit passiert bei der Datenaufbereitung. Bei einer Anfrage wird nur noch lokal nachgeschlagen.**

## Der tägliche Ablauf

Ein OpenShift-CronJob startet mindestens einmal täglich die Erstellung des JSON-LD-Dumps. Dazu rufen wir die DNB-Daten über CATMIR ab und speichern die ausgewählten GND-Sätze im PICA-Format. Bei der Konvertierung zu JSON-LD ergänzen wir Links aus MySQL und Bildmetadaten von Wikimedia Commons. Der fertige JSON-LD-Dump ist die Grundlage für beide Zugänge. Wir bieten ihn zum Download an und bauen daraus die Sparkey-Datenbank für den Datendienst. Dump und Container-Image tragen dieselbe Datenversion.

```mermaid
flowchart TD
    catmir["CATMIR-Vollabzug"] --> pica["GND-Auswahl speichern (PICA)"]
    cron["OpenShift-CronJob"] -. startet täglich .-> pica
    pica --> export["In JSON-LD umwandeln und anreichern"]
    mysql[("MySQL")] -->|LOD-Links und Bildverweise| export
    commons["Wikimedia Commons (mit SQLite-Cache)"] -->|Bildmetadaten| export
    export --> dump["JSON-LD-Dump (entityfacts.ndjson.gz)"]
    dump -->|Nach GND-ID indexieren| sparkey[("Sparkey-Datenbank")]
    sparkey --> image["Container-Image mit HTTP-Dienst und Daten"]
    dump --> release["Dump und Image gemeinsam prüfen und freigeben"]
    image --> release
    release --> rollout["HTTP-Dienst auf OpenShift ausrollen"]
    rollout -->|alle neuen Replikate bereit| download["Dump veröffentlichen"]
```

Ein Abruf wie `GET /118577166` liest den vorbereiteten JSON-LD-Datensatz lokal aus Sparkey. `GET /version` und die HTTP-Antwortheader geben die Release-ID und den UTC-Startzeitpunkt des verwendeten Exports an. Unter `GET /dumps/` führt der Dienst die veröffentlichten Dateien mit Zeitstempel und Größe auf. Unter `GET /context/v1/entityfacts.jsonld` liefert er den JSON-LD-Kontext. Nach dem erfolgreichen Rollout erhält der öffentliche Vollabzug einen Namen wie `authorities-gnd_entityfacts_20261204-145429.ndjson.gz`. Der bisherige Link `/dumps/entityfacts.ndjson.gz` führt zum aktuellen Dump. Auch ein erneuter Indexaufbau für denselben Dump benötigt nur die fertige Datei.

## Was wir gewinnen

- **Schlanker Livebetrieb:** Lokale Schlüsselabfragen ersetzen die Aufbereitung bei jeder Anfrage. Ein zusätzlicher Datenbankserver für den Lesezugriff entfällt.
- **Einfach skalieren:** Bei mehr Last starten wir weitere identische Instanzen. Die Daten bleiben schreibgeschützt; die Instanzen müssen keine Änderungen untereinander abstimmen.
- **Robuster ausliefern:** Bereits laufende Instanzen benötigen die Quellsysteme nicht. Scheitert die nächste Datenaufbereitung, bleibt der letzte freigegebene Stand erreichbar.
- **Nachvollziehbar aktualisieren:** Versionierte Images verbinden Anwendung und Datenstand. Frühere Versionen bleiben für Fehleranalyse und Rollback verfügbar.
- **Ohne geplante Ausfallzeit aktualisieren:** Neue Instanzen übernehmen erst nach erfolgreicher Bereitschaftsprüfung Anfragen. Alte Instanzen schließen laufende Anfragen ab. Dafür planen wir ausreichende Kapazität während des Wechsels ein.

## Nachteil der täglichen Bereitstellung

**Der Datendienst ist nicht mehr minutenaktuell.** Eine GND-Korrektur kurz nach dem täglichen Abzug wird erst sichtbar, wenn ein späterer Abzug sie enthält und der neue Stand freigegeben und ausgerollt ist. Bei einem fehlgeschlagenen Lauf kann der ausgelieferte Stand älter als einen Tag werden. Bildmetadaten können älter sein, weil die Aufbereitung gültige Einträge aus dem Commons-Cache übernimmt.

Die Deployment-Annotation `mbuechner.github.io/release` kennzeichnet den Datenstand. Der CronJob meldet den letzten erfolgreichen Lauf in `status.lastSuccessfulTime`. Betreiber können darauf einen Alarm für überfällige Läufe setzen. Während eines Rolling-Updates können vorübergehend zwei Versionen antworten. [Monitoring und Rollback](deploy/helm/entityfacts-ng/README.md)
