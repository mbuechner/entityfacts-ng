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
| `GET /version` | Release-ID, UTC-Startzeit des Exports und Anzahl der Datensätze im Dump der antwortenden Replik. Standardmäßig gilt der Medientyp `application/ld+json`. Mit `Accept: application/json` erhält der Client dasselbe JSON-LD-Dokument als `application/json`. |
| `GET /dumps` oder `GET /dumps/` | JSON-LD-Katalog der Downloads mit Dateinamen, UTC-Zeitstempel, Dateigröße in Bytes und Datensatzanzahl je Dump. Ein explizites `Accept: text/html` liefert die HTML-Tabelle. |
| `GET /context/v1/entityfacts.jsonld` | Mitgelieferter Entity-Facts-Kontext als `application/ld+json`. |
| `GET /dumps/{name}` | Datei als Download. `HEAD` liefert die Größe, `Range: bytes=-8` die letzten acht Bytes mit `206`. |
| `GET /health/live` | Spring Boot Actuator meldet, ob die Anwendung läuft. |
| `GET /health/ready` | Actuator prüft zusätzlich einen Schlüssel im geöffneten Index. Beim Start prüft der Dienst, ob Index und Datendatei zusammengehören. |

```sh
curl -i --compressed http://localhost:8080/118577166
curl http://localhost:8080/version
curl http://localhost:8080/dumps/
curl -H 'Accept: text/html' http://localhost:8080/dumps/
```

## Welcher Dump antwortet?

Das Beispiel zeigt eine erfolgreiche Antwort auf `GET /version` mit ihrem vollständigen JSON-LD-Kontext.

```json
{
  "@context": {
    "dcat": "http://www.w3.org/ns/dcat#",
    "dct": "http://purl.org/dc/terms/",
    "hydra": "http://www.w3.org/ns/hydra/core#",
    "xsd": "http://www.w3.org/2001/XMLSchema#",
    "version": "dcat:version",
    "timestamp": {"@id": "dct:created", "@type": "xsd:dateTime"},
    "recordCount": {"@id": "hydra:totalItems", "@type": "xsd:integer"}
  },
  "@id": "#release-20261204-145429-e01ab74d041c",
  "@type": ["dcat:Dataset", "hydra:Collection"],
  "version": "20261204-145429-e01ab74d041c",
  "timestamp": "2026-12-04T14:54:29Z",
  "recordCount": 5
}
```

Der Zeitstempel bezeichnet den Start des Exportlaufs. Der Zufallsanteil am Ende der Release-ID unterscheidet Läufe, die in derselben Sekunde starten. Eine OpenShift-Buildnummer zählt Image-Builds innerhalb einer BuildConfig. Bei einem Rollback liefert die Replik wieder die Release-ID und den Zeitstempel des aktivierten Dumps.

`recordCount` zählt exportierte Datensätze. Kommt eine GND-ID zweimal im Dump vor, zählen beide Einträge. Während eines Rollouts kann der öffentlich verlinkte Dump noch zum vorherigen Release gehören. Die Anzahl unter `/dumps/` bezieht sich auf die jeweilige Datei, die unter `/version` auf den Dump des geladenen Index.

Jede Antwort eines konfigurierten Dienstes trägt `EntityFacts-Dump-Version` und `EntityFacts-Dump-Timestamp`, auch bei `HEAD`, `304` und HTTP-Fehlern. Sie beschreiben den Index der antwortenden Replik. Der Zeitstempel einer einzelnen Download-Datei steht im Listing. So lassen sich beide auch während eines Rolling Updates zuordnen.

OpenShift übergibt die Release-ID automatisch. Beim lokalen Start die zum Index gehörende ID als `ENTITYFACTS_NG_DUMP_VERSION` setzen. Fehlt diese Angabe, meldet `/version` HTTP 503. Das Problem-JSON enthält auch dann die bekannte Datensatzanzahl in `recordCount`. Die übrigen Endpunkte arbeiten in diesem Fall ohne die beiden Metadatenheader.

## Im Browser

Alle Origins dürfen über `@CrossOrigin` lesen. Der Browser kann beide Dump-Header sowie `ETag`, `Accept-Ranges` und `Content-Range` auswerten. `GET`, `HEAD` und ihre Preflights funktionieren ohne Cookies.

```js
const response = await fetch("http://localhost:8080/118577166");
if (!response.ok) throw new Error((await response.json()).detail);
console.log((await response.json())["@id"], response.headers.get("EntityFacts-Dump-Version"));
```

Der ETag ist ein schwacher Validator für dieselben JSON-LD-Bytes mit und ohne HTTP-gzip. `HEAD` und erfolgreiche Revalidierungen brauchen nur den ETag aus dem Index. Der Dienst liefert den JSON-LD-Kontext direkt aus dem JAR. Damit Dokument- und Kontext-URLs auf die eigene Installation verweisen, beim Export `BASE_URL` im JSON-LD-Profil setzen. [Originalkontext der DNB](https://hub.culturegraph.org/entityfacts/context/v1/entityfacts.jsonld) · [Jobprofil](../jobs/jsonld/.env.example)

## Downloads und Fehler

Der JSON-LD-Katalog verwendet DCAT 3. Jeder Eintrag in `datasets` beschreibt einen Datenbestand mit seiner `distribution`. Deren `downloadURL` lässt sich relativ zur angefragten Katalog-URL auflösen. Bei veröffentlichten Dumps stammt der Zeitstempel aus dem Dateinamen, bei manuell abgelegten Dateien ohne diesen Zeitstempel aus der Änderungszeit. Die Datensatzanzahl steht unter `datasets[].recordCount` und entspricht `hydra:totalItems`. [DCAT 3](https://www.w3.org/TR/vocab-dcat-3/) · [Hydra Core Vocabulary](https://www.hydra-cg.com/spec/latest/core/)

Mit `jq` lässt sich für jeden Download der Dateiname mit der Datensatzanzahl ausgeben. Bei unbekannter Anzahl erscheint `null`.

```sh
curl -fsS http://localhost:8080/dumps/ | jq -c '.datasets[] | {name: .distribution.name, recordCount}'
```

Das Listing berücksichtigt sichtbare, reguläre Dateien mit `.jsonld` oder `.ndjson`, jeweils auch mit `.gz`. Unterverzeichnisse, versteckte Dateien und Symlinks bleiben privat. Für den von der Replik bedienten Release-Dump kommt die Anzahl direkt aus dem Sparkey-Header. Andere Dateien zählt der Dienst beim ersten Abruf und speichert das Ergebnis für weitere Anfragen im Arbeitsspeicher. Ist eine Datei beschädigt, fehlt `recordCount` in ihrem Katalogeintrag und die Tabelle zeigt „Unknown“. Ein gestarteter Download liest bis zum Ende aus derselben geöffneten Datei. [Mustache-Vorlage](src/main/resources/templates/dumps.mustache)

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

## Zugriffe in Grafana auswerten

Der Dienst schreibt pro abgeschlossenem HTTP-Zugriff eine JSON-Zeile im Elastic Common Schema (ECS) auf die Standardausgabe. Ein Log-Collector kann die Containerlogs an Loki weiterleiten. Zugriffsereignisse tragen `event.dataset=entityfacts.access`. Sie enthalten Zeitstempel, Client-IP, User-Agent, HTTP-Methode, URL-Pfad, Statuscode, übertragene Antwortbytes und Dauer in Nanosekunden. Queryparameter, Pfadparameter wie `jsessionid`, Cookies und Authorization-Header sind vom Zugriffslog ausgenommen. [Strukturiertes Logging in Spring Boot](https://docs.spring.io/spring-boot/reference/features/logging.html#features.logging.structured)

Bei direkten Verbindungen enthält `client.ip` die Adresse der Gegenstelle. Hinter einem Reverse Proxy kann Tomcat die weitergereichte Client-IP übernehmen. Dafür muss der Proxy die Forwarding-Header kontrollieren und in Tomcats Vertrauensbereich liegen. [Proxy-Konfiguration für Spring Boot und Tomcat](https://docs.spring.io/spring-boot/how-to/webserver.html#howto.webserver.use-behind-a-proxy-server)

Diese LogQL-Abfrage gruppiert die Zahl der Zugriffe in fünf Minuten nach HTTP-Status. Das Stream-Label `container="service"` setzt voraus, dass der Collector den Kubernetes-Containernamen unter `container` an Loki sendet. Für die Suche nach einzelnen Abrufen lassen sich ebenso `url.path` und `client.ip` auslesen. [LogQL-Parser](https://grafana.com/docs/loki/latest/query/log_queries/#parser-expression)

```logql
sum by (status) (
  count_over_time({container="service"} | json dataset="event.dataset", status="http.response.status_code"
    | dataset="entityfacts.access" [5m])
)
```
