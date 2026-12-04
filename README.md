<!--
SPDX-License-Identifier: Apache-2.0
Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
Project development assisted by OpenAI Codex (GPT-6).
-->
# entityfacts-ng

**Entity Facts Next Generation** erzeugt aus GND-Daten einen JSON-LD-Dump und einen Index für den Abruf per GND-ID. Beide enthalten dieselben UTF-8-Datensätze. `GET /118577166` liest einen davon aus dem Index. `GET /dumps/` zeigt die Downloads. Ohne IDN liefert `GET /` einen HTTP-400-Fehler.

## In fünf Datensätzen ausprobieren

Java 25 und Maven genügen. Diese Befehle laufen in einer Shell im Projektstamm. Das Beispiel enthält sechs PICA+-Sätze, darunter einen Sachbegriff, den der Export ausfiltert.

```sh
mvn clean verify
demo=$(mktemp -d)
exporter=dump-tool/target/entityfacts-ng-dump-tool.jar
java -jar "$exporter" --input data/examples/gnd.pica --offline --format ndjson -n -1 --base-url http://localhost:8080/ --output "$demo/entityfacts.ndjson.gz"
java -jar "$exporter" --input "$demo/entityfacts.ndjson.gz" --format sparkey --gzip=false --output "$demo/index"
java -jar service/target/entityfacts-ng-service.jar --entityfacts-ng.snapshot="$demo/index" --entityfacts-ng.dumps="$demo"
```

Im zweiten Terminal lassen sich Datensatz und Dump sofort abrufen.

```sh
curl -i http://localhost:8080/118577166
curl http://localhost:8080/context/v1/entityfacts.jsonld
curl http://localhost:8080/dumps/
curl -I http://localhost:8080/dumps/entityfacts.ndjson.gz
```

## Was wird wann gebaut?

```mermaid
flowchart TD
    src["Git-Tag vX.Y.Z"] -->|Commit im Chart verankern| chart["Helm-Chart auf GitHub Pages"]
    chart -->|Install oder Upgrade| gitbuild["Git-Build in OpenShift: Maven baut drei JARs"]
    gitbuild --> runner["Runner-Image in der Projekt-Registry"]
    runner -->|CronJob| jobs["download → jsonld → sparkey"]
    jobs --> dump["Laufbezogener NDJSON-Dump auf dem PVC"]
    jobs --> index["records.spi + records.spl"]
    index --> build["Binary Build mit Service-JAR und Containerfile"]
    runner -->|Service-JAR| build
    build -->|Digest| probe["Test-Pod"]
    dump -->|JSON-LD und ETag vergleichen| probe
    probe -->|bestanden| rollout["Rolling Update"]
    rollout -->|alle Replikate bereit| public["Dump atomar unter /dumps/entityfacts.ndjson.gz freigeben"]
```

Das Chart legt die Softwareversion fest. OpenShift baut den Runner beim ersten Einsatz dieser Version. Im Tageslauf erzeugt der Runner den Dump und beauftragt OpenShift mit dem Bau eines Service-Images mit frischem Index. Nach erfolgreicher Probe und erfolgreichem Rollout gibt er den Dump frei.

| Vorhaben | Einstieg |
|---|---|
| Datenfluss, Aktualität und Ausfallsicherheit verstehen | [Konzept](KONZEPT.md) |
| Eigene Daten exportieren, anreichern und indexieren | [Exporter und drei Jobprofile](dump-tool/README.md) |
| HTTP-Aufrufe, Downloads, CORS und Fehlerformat nachschlagen | [HTTP-Dienst](service/README.md) |
| Service-Image lokal bauen | [Podman](deploy/container/README.md) |
| Auf OpenShift installieren | [Secrets, Runner und erster Dump in der Webkonsole](deploy/helm/entityfacts-ng/README.md#installation-in-der-webkonsole) · [Dieselben Schritte per CLI](deploy/helm/entityfacts-ng/README.md#dieselbe-installation-per-cli) |

## Software und Chart veröffentlichen

1. **Software taggen.** Den gewünschten Quellstand inklusive `deploy/runner/Containerfile.source` als stabilen Git-Tag veröffentlichen, etwa `v6.0.0`. GitHub Actions prüft die JARs und startet das Runner-Image probeweise im CI-Job.
2. **Chart taggen.** In `Chart.yaml` die Softwareversion als `appVersion: "6.0.0"` und die Chart-Version als `version: 0.4.1` eintragen. Der Tag `chart-v0.4.1` startet die Veröffentlichung auf GitHub Pages. Beim Packen löst die CI den Software-Tag zum Git-Commit auf und schreibt ihn ins Chart. Für reine Chart-Änderungen genügt eine neue Chart-Version mit derselben `appVersion`.
3. **In OpenShift aktualisieren.** Beim Helm-Release **Upgrade** wählen. OpenShift baut aus dem im Chart angegebenen Commit. Nach erfolgreichem Build und Starttest verwendet der nächste Job den neuen Runner. Für den sofortigen Lauf am CronJob **Actions → Start Job** wählen.

## Helm-Release manuell starten

Unter **Actions → Publish Helm chart → Run workflow** den Branch `main` wählen und bei `chart_tag` den vorhandenen Chart-Tag eintragen. Existiert das Archiv bereits auf `gh-pages`, prüft der Workflow den Inhalt und verwendet es bei Übereinstimmung erneut. Anschließend veröffentlicht er den Index und alle Chart-Archive auf GitHub Pages.

```sh
gh workflow run publish-chart.yml --ref main -f chart_tag=chart-v0.4.1
```

Der Projektcode steht unter der Apache-Lizenz 2.0. Hinweise zu den Mapping-Urhebern und Beispieldaten finden sich im Projektvermerk. [Lizenz](LICENSE) · [Urheber und Datenquellen](NOTICE)
