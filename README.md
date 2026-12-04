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
    src["Java-Quellen"] -->|mvn verify| jars["Exporter-, Runner- und Service-JAR"]
    jars -->|BuildConfig für die Software| runner["Runner-Image"]
    runner -->|CronJob| jobs["download → jsonld → sparkey"]
    jobs --> dump["Laufbezogener NDJSON-Dump auf dem PVC"]
    jobs --> index["records.spi + records.spl"]
    index --> build["Binary Build mit Service-JAR und Containerfile"]
    jars --> build
    build -->|Digest| probe["Test-Pod"]
    dump -->|JSON-LD und ETag vergleichen| probe
    probe -->|bestanden| rollout["Rolling Update"]
    rollout -->|alle Replikate bereit| public["Dump atomar unter /dumps/entityfacts.ndjson.gz freigeben"]
```

Maven baut die Software einmal pro Version. Beim täglichen Lauf baut OpenShift ein Service-Image mit dem frischen Index. Der Java-Runner koordiniert Build, Probe, Rollout und Dateiaustausch.

| Vorhaben | Einstieg |
|---|---|
| Datenfluss, Aktualität und Ausfallsicherheit verstehen | [Konzept](KONZEPT.md) |
| Eigene Daten exportieren, anreichern und indexieren | [Exporter und drei Jobprofile](dump-tool/README.md) |
| HTTP-Aufrufe, Downloads, CORS und Fehlerformat nachschlagen | [HTTP-Dienst](service/README.md) |
| Service-Image lokal bauen | [Podman](deploy/container/README.md) |
| Helm-Chart beziehen, installieren oder veröffentlichen | [Chart und Betrieb auf OpenShift](deploy/helm/entityfacts-ng/README.md) |

## Helm-Release manuell starten

Unter **Actions → Publish Helm chart → Run workflow** den Branch `main` wählen und bei `chart_tag` den vorhandenen Release-Tag eintragen, etwa `chart-v0.4.0`. Der Workflow liest das Chart vom Tag. Existiert das Archiv bereits auf `gh-pages`, prüft er den Inhalt und verwendet es bei Übereinstimmung erneut. Anschließend veröffentlicht er den Index und alle Chart-Archive auf GitHub Pages.

```sh
gh workflow run publish-chart.yml --ref main -f chart_tag=chart-v0.4.0
```

Der Projektcode steht unter der Apache-Lizenz 2.0. Hinweise zu den Mapping-Urhebern und Beispieldaten finden sich im Projektvermerk. [Lizenz](LICENSE) · [Urheber und Datenquellen](NOTICE)
