<!--
SPDX-License-Identifier: Apache-2.0
Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
Project development assisted by OpenAI Codex (GPT-6).
-->
# Service-Image lokal bauen

Ins Image kommen Amazon Corretto 25 Headless, das gebaute Service-JAR und ein veröffentlichtes Sparkey-Dateipaar. Das Downloadverzeichnis wird zur Laufzeit eingebunden. Der folgende Aufruf erwartet `data/entityfacts.sparkey/{records.spi,records.spl}`. [Index erzeugen](../../dump-tool/README.md)

```sh
mvn -pl service clean verify
podman build --layers=false -f deploy/container/Containerfile -t localhost/entityfacts-ng-service:dev .
podman run --rm --read-only --read-only-tmpfs=false \
  --tmpfs /tmp:rw,exec,nosuid,nodev,mode=1777 \
  --env ENTITYFACTS_NG_DUMP_VERSION \
  --volume "$(pwd)/data:/dumps:ro,Z" --cap-drop=ALL --security-opt=no-new-privileges \
  --publish 127.0.0.1:8080:8080 localhost/entityfacts-ng-service:dev
```

`--env ENTITYFACTS_NG_DUMP_VERSION` übernimmt die zur Indexerstellung festgehaltene Release-ID aus der Shell. Damit liefern `/version` und die HTTP-Header den Datenstand. In OpenShift setzt das Helm-Chart diesen Wert.

`ro` bindet das Verzeichnis schreibgeschützt ein. Mit aktivem SELinux vergibt `Z` für `data/` und seinen Inhalt ein privates Label für diesen Container. Teilen sich mehrere Container das Verzeichnis, `:ro,z` verwenden. Ohne SELinux genügt `:ro`. [Podman-Volume-Optionen](https://docs.podman.io/en/latest/markdown/podman-run.1.html#volume-v-source-volume-host-dir-container-dir-options)

Im zweiten Terminal Bereitschaft, Listing und Download prüfen.

```sh
curl -i http://localhost:8080/health/ready
curl http://localhost:8080/dumps/
curl -I http://localhost:8080/dumps/entityfacts.ndjson.gz
```

Das Image startet mit UID 1001. Unter OpenShift funktioniert auch die vom Projekt zugewiesene UID. Nur `/tmp` ist beschreibbar. Dort entpackt Snappy seine native Bibliothek und benötigt `exec`. In OpenShift übernimmt die BuildConfig den täglichen Imagebau. [Containerfile](Containerfile) · [Build-Kontext](../../.dockerignore) · [OpenShift-Betrieb](../helm/entityfacts-ng/README.md)
