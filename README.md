<!--
SPDX-License-Identifier: Apache-2.0
Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
Project development assisted by OpenAI Codex (GPT-6).
-->
# entityfacts-ng

**Entity Facts Next Generation** erzeugt aus GND-Daten einen JSON-LD-Dump und einen Index für den Abruf per GND-ID. Beide enthalten dieselben UTF-8-Datensätze. `GET /118577166` liest einen davon aus dem Index. `GET /version` liefert den Datenstand und die Anzahl der Datensätze im zugehörigen Dump standardmäßig als JSON-LD. `GET /dumps/` liefert einen JSON-LD-Katalog mit Downloadlinks, Datensatzanzahl, Zeitstempel und Dateigröße. Mit `Accept: text/html` lässt sich der Katalog als Tabelle abrufen. Ohne IDN liefert `GET /` einen HTTP-400-Fehler.

## In fünf Datensätzen ausprobieren

Java 25 und Maven genügen. Diese Befehle laufen in einer Shell im Projektstamm. Das Beispiel enthält sechs PICA+-Sätze, darunter einen Sachbegriff, den der Export ausfiltert.

```sh
mvn clean verify
demo=$(mktemp -d)
exporter=dump-tool/target/entityfacts-ng-dump-tool.jar
stamp=$(date -u +%Y%m%d-%H%M%S)
export ENTITYFACTS_NG_DUMP_VERSION="$stamp-$(od -An -N6 -tx1 /dev/urandom | tr -d ' \n')"
dump="$demo/authorities-gnd_entityfacts_${stamp}.ndjson.gz"
java -jar "$exporter" --input data/examples/gnd.pica --offline --format ndjson -n -1 --base-url http://localhost:8080/ --output "$dump"
java -jar "$exporter" --input "$dump" --format sparkey --gzip=false --output "$demo/index"
java -jar service/target/entityfacts-ng-service.jar --entityfacts-ng.snapshot="$demo/index" --entityfacts-ng.dumps="$demo"
```

Im zweiten Terminal lassen sich Datensatz und Dump sofort abrufen.

```sh
curl -i http://localhost:8080/118577166
curl http://localhost:8080/context/v1/entityfacts.jsonld
curl http://localhost:8080/dumps/
curl http://localhost:8080/version
```

## Was wird wann gebaut?

```mermaid
flowchart TD
    src["Release-Tag vX.Y.Z"] --> ci["GitHub Actions prüft drei JARs und Runner-Image"]
    ci -->|bestanden| chart["Helm-Chart mit geprüftem Commit auf GitHub Pages"]
    chart -->|Install oder Upgrade| gitbuild["Git-Build in OpenShift: Maven baut drei JARs"]
    gitbuild --> runner["Runner-Image in der Projekt-Registry"]
    runner -->|CronJob| jobs["download → jsonld → sparkey"]
    jobs --> dump["Laufbezogener NDJSON-Dump auf dem PVC"]
    jobs --> index["records.spi + records.spl"]
    index --> build["Binary Build mit Service-JAR und Containerfile"]
    runner -->|Service-JAR| build
    build -->|Digest| probe["Test-Pod"]
    dump -->|JSON-LD, ETag und Datenversion prüfen| probe
    probe -->|bestanden| rollout["Rolling Update"]
    rollout -->|alle Replikate bereit| public["Dump mit UTC-Zeitstempel unter /dumps/ freigeben"]
```

Das Chart legt den Git-Commit fest. OpenShift baut den Runner beim ersten Einsatz dieses Quellstands. Im Tageslauf erzeugt der Runner den Dump und beauftragt OpenShift mit dem Bau eines Service-Images mit frischem Index. Nach erfolgreicher Probe und erfolgreichem Rollout gibt er den Dump frei.

| Vorhaben | Einstieg |
|---|---|
| Datenfluss, Aktualität und Ausfallsicherheit verstehen | [Konzept](KONZEPT.md) |
| Eigene Daten exportieren, anreichern und indexieren | [Exporter und drei Jobprofile](dump-tool/README.md) |
| HTTP-Aufrufe, Downloads, CORS und Fehlerformat nachschlagen | [HTTP-Dienst](service/README.md) |
| Service-Image lokal bauen | [Podman](deploy/container/README.md) |
| Auf OpenShift installieren | [Secrets, Runner und erster Dump in der Webkonsole](deploy/helm/entityfacts-ng/README.md#installation-in-der-webkonsole) · [Dieselben Schritte per CLI](deploy/helm/entityfacts-ng/README.md#dieselbe-installation-per-cli) |

## Software und Chart veröffentlichen

1. **Version festlegen.** In `deploy/helm/entityfacts-ng/Chart.yaml` bestimmt `version` die Release-Nummer. `appVersion` bezeichnet die enthaltene Softwareversion. Zum Beispiel gehört `version: 0.4.13` zum Git-Tag `v0.4.13` und enthält die Softwareversion `6.2.1`.
2. **Einen Tag pushen.** Den Commit mit Software und Chart als `vX.Y.Z` taggen und pushen, etwa mit `git tag v0.4.13` und `git push origin v0.4.13`. Unter **Actions → Verify software release** laufen Maven, die Prüfung des täglichen Refreshs und der Starttest für das Runner-Image. Bei Erfolg startet **Publish Helm chart** auf `main`, verankert den geprüften Commit im Chart und veröffentlicht es auf GitHub Pages.
3. **In OpenShift aktualisieren.** Beim Helm-Release **Upgrade** wählen. OpenShift baut aus dem im Chart angegebenen Commit. Nach erfolgreichem Build und Starttest verwendet der nächste Job den neuen Runner. Für den sofortigen Lauf am CronJob **Actions → Start Job** wählen.

## Helm-Release manuell starten

Unter **Actions → Publish Helm chart → Run workflow** den Branch `main` wählen und bei `chart_tag` den vorhandenen Release-Tag eintragen. Der Workflow sucht den erfolgreichen Software-Build für genau diesen Tag und Commit. Damit lässt sich nach einem Packaging- oder Pages-Fehler gezielt die Veröffentlichung wiederholen. Existiert das Archiv bereits auf `gh-pages`, vergleicht der Workflow den Inhalt. Für das historische `v0.4.0` lässt sich ausschließlich das identische, bereits veröffentlichte Archiv erneut ausliefern.

```sh
gh workflow run publish-chart.yml --ref main -f chart_tag=v0.4.13
```

Der Projektcode steht unter der Apache-Lizenz 2.0. Hinweise zu den Mapping-Urhebern und Beispieldaten finden sich im Projektvermerk. [Lizenz](LICENSE) · [Urheber und Datenquellen](NOTICE)
