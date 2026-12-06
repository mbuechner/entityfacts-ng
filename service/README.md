<!--
SPDX-License-Identifier: Apache-2.0
Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
Project development assisted by OpenAI Codex (GPT-6).
-->
# JSON-LD per HTTP

`GET /118577166` liefert ein Entity-Facts-Objekt als `application/ld+json`. Spring MVC liest die fertigen UTF-8-Bytes und den ETag aus dem lokalen Sparkey-Index. Für einen Abruf braucht der Dienst weder MySQL noch Wikimedia Commons.

## Starten

Java 25 und einen fertigen Index mit `records.spi` und `records.spl` bereitstellen. Der Schnellstart erzeugt einen mit fünf GND-IDs. Einen vorhandenen Standardbestand öffnet der folgende Aufruf im Projektstamm. [Schnellstart](../README.md#in-fünf-datensätzen-ausprobieren)

```sh
mvn -pl service clean verify
java -Xmx128m -jar service/target/entityfacts-ng-service.jar --entityfacts-ng.snapshot=data/entityfacts.sparkey
```

| Anfrage an Port 8080 | Ergebnis |
|---|---|
| `GET /{gnd-id}` | Originalzeile aus dem Dump. `If-None-Match` mit passendem ETag ergibt `304`. |
| `GET /` | `400 Bad Request` als RFC-9457-Problem mit einem Hinweis auf die fehlende IDN. |
| `GET /version` | Datenversion und UTC-Zeitstempel des Index, aus dem diese Replik antwortet. |
| `GET /dumps/` | Sortiertes Verzeichnis mit Dateinamen, Zeitstempel in UTC und Dateigröße. Bei manuell abgelegten Dateien ohne Zeitstempel im Namen zeigt es die Änderungszeit an. |
| `GET /context/v1/entityfacts.jsonld` | Mitgelieferter Entity-Facts-Kontext als `application/ld+json`. |
| `GET /dumps/{name}` | Datei als Download. `HEAD` liefert die Größe, `Range: bytes=-8` die letzten acht Bytes mit `206`. |
| `GET /health/live` | Spring Boot Actuator meldet, ob die Anwendung läuft. |
| `GET /health/ready` | Actuator prüft zusätzlich einen Schlüssel im geöffneten Index. Beim Start prüft der Dienst, ob Index und Datendatei zusammengehören. |

```sh
curl -i --compressed http://localhost:8080/118577166
curl http://localhost:8080/version
curl http://localhost:8080/dumps/
```

## Welcher Dump antwortet?

```json
{"version":"20261204-145429-e01ab74d041c","timestamp":"2026-12-04T14:54:29Z"}
```

Der Zeitstempel bezeichnet den Start des Exportlaufs. Der Zufallsanteil am Ende der Release-ID unterscheidet Läufe, die in derselben Sekunde starten. Eine OpenShift-Buildnummer zählt Image-Builds innerhalb einer BuildConfig. Bei einem Rollback liefert die Replik wieder die Release-ID und den Zeitstempel des aktivierten Dumps.

Jede Antwort eines konfigurierten Dienstes trägt `EntityFacts-Dump-Version` und `EntityFacts-Dump-Timestamp`, auch bei `HEAD`, `304` und HTTP-Fehlern. Sie beschreiben den Index der antwortenden Replik. Der Zeitstempel einer einzelnen Download-Datei steht im Listing. So lassen sich beide auch während eines Rolling Updates zuordnen.

OpenShift übergibt die Release-ID automatisch. Beim lokalen Start die zum Index gehörende ID als `ENTITYFACTS_NG_DUMP_VERSION` setzen. Fehlt diese Angabe, meldet `/version` HTTP 503 als Problem-JSON. Die übrigen Endpunkte arbeiten dann ohne die beiden Metadatenheader.

## Im Browser

Alle Origins dürfen über `@CrossOrigin` lesen. Der Browser kann beide Dump-Header sowie `ETag`, `Accept-Ranges` und `Content-Range` auswerten. `GET`, `HEAD` und ihre Preflights funktionieren ohne Cookies.

```js
const response = await fetch("http://localhost:8080/118577166");
if (!response.ok) throw new Error((await response.json()).detail);
console.log((await response.json())["@id"], response.headers.get("EntityFacts-Dump-Version"));
```

Der ETag ist ein schwacher Validator für dieselben JSON-LD-Bytes mit und ohne HTTP-gzip. `HEAD` und erfolgreiche Revalidierungen brauchen nur den ETag aus dem Index. Der Dienst liefert den JSON-LD-Kontext direkt aus dem JAR. Damit Dokument- und Kontext-URLs auf die eigene Installation verweisen, beim Export `BASE_URL` im JSON-LD-Profil setzen. [Originalkontext der DNB](https://hub.culturegraph.org/entityfacts/context/v1/entityfacts.jsonld) · [Jobprofil](../jobs/jsonld/.env.example)

## Downloads und Fehler

Das Listing berücksichtigt sichtbare, reguläre Dateien mit `.jsonld` oder `.ndjson`, jeweils auch mit `.gz`. Unterverzeichnisse, versteckte Dateien und Symlinks bleiben privat. Ein gestarteter Download liest bis zum Ende aus derselben geöffneten Datei. Der nächste Abruf sieht einen inzwischen atomar veröffentlichten Dump. [Mustache-Vorlage](src/main/resources/templates/dumps.mustache)

Fehler kommen als `application/problem+json` mit `Content-Language: en` und `Cache-Control: no-store`. Unbekannte ID → `404`, unzulässige Methode → `405`, ungültiger Bytebereich → `416`, ausgefallene Readiness → `503`. `HEAD` transportiert nur Status und Header. [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457.html)

```json
{"type":"about:blank","title":"Not Found","status":404,"detail":"No resource was found at this path."}
```

| Einstellung | Standard beim JAR-Start |
|---|---|
| `ENTITYFACTS_NG_SNAPSHOT` / `--entityfacts-ng.snapshot` | `./data/entityfacts.sparkey` |
| `ENTITYFACTS_NG_DUMPS` / `--entityfacts-ng.dumps` | `./data`, im Container `/dumps` |
| `ENTITYFACTS_NG_DUMP_VERSION` / `--entityfacts-ng.dump-version` | Lokal optional. Format `yyyyMMdd-HHmmss-<12 Hexziffern>`, Uhrzeit in UTC. |
| `ENTITYFACTS_NG_MAX_AGE_SECONDS` / `--entityfacts-ng.max-age-seconds` | `300` Sekunden für erfolgreiche Datensatzantworten |

Tomcat verhandelt HTTP-gzip unabhängig von der Snappy-Kompression im Index. `--server.compression.enabled=false` schaltet es ab. [Spring-Konfiguration](src/main/resources/application.properties) · [Container starten](../deploy/container/README.md)
