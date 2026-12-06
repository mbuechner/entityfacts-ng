<!--
SPDX-License-Identifier: Apache-2.0
Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
Project development assisted by OpenAI Codex (GPT-6).
-->
# entityfacts-ng auf OpenShift

Wir installieren das Helm-Release `daily` im OpenShift-Projekt `entityfacts-ng`. Helm legt dabei einmal den CronJob `ef-daily` an. OpenShift startet daraus täglich um **01:00 UTC** einen Job. Das [OpenShift-Beispielprofil](values-openshift.example.yaml) setzt stattdessen **01:15 Uhr, Europe/Berlin**. Zeitplan und Zeitzone stehen unter `refresh.schedule` und `refresh.timeZone`.

| Was baut OpenShift? | Wann? | Aus welchen Zutaten? |
|---|---|---|
| Runner-Image | Beim Installieren und beim Wechsel des Quellstands | Die Git-BuildConfig holt den im Chart angegebenen Commit. Maven baut Exporter, Runner und Service. Das Image landet im ImageStream des Projekts. |
| Service-Image | Bei jedem Tageslauf | Der Runner übergibt das Service-JAR und den frischen Sparkey-Index an die Binary-BuildConfig `ef-daily` und testet den Kandidaten. |

**Für die Installation genügt die Webkonsole.** OpenShift braucht Builds mit Docker-Strategie und seine integrierte Registry. Der Build braucht Zugriff auf Git, die Maven-Artefakte und die Basis-Images. Der Runner braucht Zugriff auf die Datenquellen, die Cluster-API und Port 8080 des Kandidaten. Neue PVCs erhalten **5 GiB für SQLite** und **20 GiB für die Dumps**.

## Installation in der Webkonsole

1. **Projekt wählen.** Oben in der Konsole `entityfacts-ng` auswählen. Secrets, Helm-Release und Jobs gehören in dieses Projekt.
2. **Drei Secrets anlegen.** Unter **Workloads → Secrets → Create → Key/value secret** für jede Tabellenzeile ein Secret vom Typ `Opaque` anlegen. Unter **Secret name** den Namen aus der Tabelle eintragen. Der **Key** heißt bei allen drei exakt `.env`, mit führendem Punkt. In **Value** kommt der gesamte Text der jeweiligen Vorlage, mit Zeilenumbrüchen. Platzhalter im Formular ersetzen, dann **Create**.

   | Secret name | Vorlage für Value | Was anpassen? |
   |---|---|---|
   | `entityfacts-ng-download` | [download/.env.example](https://github.com/mbuechner/entityfacts-ng/blob/main/jobs/download/.env.example) | `CATMIR_URL` auf euren Records-Endpunkt setzen. `PICA_EXCLUDE_STATUS` ersetzt die Ausschlussliste für `008@ $a` im PICA-Dump (Standard `u,d,zu,zd`). Mit `PICA_EXCLUDE_STATUS=` lässt der Download alle Statuscodes durch. |
   | `entityfacts-ng-jsonld` | [jsonld/.env.example](https://github.com/mbuechner/entityfacts-ng/blob/main/jobs/jsonld/.env.example) | Für die Anreicherung `DATABASE_URL`, `DATABASE_USERNAME` und `DATABASE_PASSWORD` setzen. `OFFLINE=true` überspringt MySQL und Wikimedia. `BASE_URL` bestimmt die öffentlichen Datensatz- und Kontext-URLs. |
   | `entityfacts-ng-sparkey` | [sparkey/.env.example](https://github.com/mbuechner/entityfacts-ng/blob/main/jobs/sparkey/.env.example) | Die Vorlage kann unverändert bleiben. |

   Der CronJob mountet den Key als Datei, etwa unter `/work/jobs/jsonld/.env`. Geänderte Werte liest der nächste Job. Wer eigene Secret-Namen verwendet, trägt sie unter `refresh.secrets.download`, `refresh.secrets.jsonld` und `refresh.secrets.sparkey` ein.
3. **Chart öffnen.** In der Developer-Perspektive unter **+Add → Helm Chart** nach `entityfacts-ng` suchen und **Create** wählen. Fehlt der Eintrag, unter **Helm → Repositories → Create** ein Repository für das Projekt anlegen. Es heißt `entityfacts-ng` und hat die URL `https://mbuechner.github.io/entityfacts-ng/`. Ab OpenShift 4.22 gibt es einen direkten Weg über **Ecosystem → Helm → Helm Releases → Create → Helm chart URL**, etwa mit `https://mbuechner.github.io/entityfacts-ng/entityfacts-ng-0.4.11.tgz`. [Helm in der OpenShift-Konsole](https://docs.redhat.com/en/documentation/openshift_container_platform/4.22/html/building_applications/working-with-helm-charts)
4. **Release installieren.** Als **Release Name** `daily` eintragen. In der **YAML View** die Route einschalten und `refresh.image` leer lassen. Damit folgt der CronJob beim nächsten Helm-Upgrade dem neuen Chart. Bei der Installation per Paket-URL führt **Next** zu diesem Editor. Mit **Create** bzw. **Install** abschließen.

   ```yaml
   route:
     enabled: true
   ```

5. **Runner-Build verfolgen.** Unter **Builds → Builds** den Git-Build des Releases öffnen. Die Logs zeigen Maven und den Imagebau. Nach erfolgreichem Build und Starttest ist das Helm-Release bereit. Das Service-Deployment zeigt bis zum ersten Datenlauf **0 Pods**.
6. **Ersten Dump starten.** Sollen JSON-LD-Links zur eigenen Installation führen, unter **Networking → Routes → ef-daily** den Host ablesen und im JSON-LD-Secret `BASE_URL=https://<route-host>/` setzen. Dann **Workloads → CronJobs → ef-daily → Actions → Start Job** wählen. Im erzeugten Job den Pod öffnen und unter **Logs** mitlesen. Sobald der Job `Complete` meldet, liefert `/health/ready` HTTP 200. Unter `/dumps/` liegt der Download.

## Dieselbe Installation per CLI

Bash im Projekt-Checkout, mit angemeldetem `oc` und Helm. Zuerst das Zielprojekt wählen und die drei Vorlagen privat ablegen.

```bash
oc project entityfacts-ng
umask 077
profiles="$HOME/.config/entityfacts-ng"
mkdir -p "$profiles"
for step in download jsonld sparkey; do
  test -f "$profiles/$step.env" || install -m 600 "jobs/$step/.env.example" "$profiles/$step.env"
done
```

Die drei Dateien wie in Schritt 2 ausfüllen. Links vom Gleichheitszeichen bei `--from-file` steht der **Key im Secret**, rechts der lokale Dateipfad.

```bash
for step in download jsonld sparkey; do
  oc create secret generic "entityfacts-ng-$step" --from-file=".env=$profiles/$step.env" \
    --dry-run=client -o yaml | oc apply --server-side --field-manager=entityfacts-ng-profiles -f -
done
```

Die YAML-Werte aus Schritt 4 als private `release-values.yaml` speichern und das Chart installieren.

```bash
helm upgrade --install daily entityfacts-ng --repo https://mbuechner.github.io/entityfacts-ng/ \
  -n entityfacts-ng -f release-values.yaml --timeout 45m
host=$(oc get route ef-daily -o jsonpath='{.spec.host}')
printf 'https://%s/\n' "$host"
```

Soll diese Route in die Datensätze, ihre URL als `BASE_URL` in `jsonld.env` eintragen und den Secret-Befehl oben wiederholen. Jetzt den ersten Job starten. Sobald er erfolgreich durchgelaufen ist, sind Dienst und Download erreichbar.

```bash
job="ef-manual-$(date -u +%Y%m%d%H%M%S)"
oc create job "$job" --from=cronjob/ef-daily
oc logs -f "job/$job" --pod-running-timeout=10m
oc wait --for=condition=complete --timeout=2m "job/$job"
curl -fsS "https://$host/health/ready"
curl -fsS "https://$host/dumps/"
curl -fsS "https://$host/version"
```

## Runner im Cluster bauen

Das veröffentlichte Chart enthält den geprüften Git-Commit seines Release-Tags. Bei einer Installation direkt aus dem Quellcode verwendet OpenShift den Tag zur Chart-Version, etwa `v0.4.11` für `version: 0.4.11`. Das Feld `appVersion` bezeichnet die enthaltene Softwareversion. Die BuildConfig `ef-daily-rb` baut mit Maven und Java 25 für die Architektur des Build-Knotens. Runner-Pods brauchen dieselbe Architektur. Der ImageStream `ef-daily` erhält einen Runner-Tag für Quelle und Version. Ist er bereits vorhanden, prüft Helm den Start des Images erneut. [Containerfile für den Runner](../../runner/Containerfile.source) · [Git als Build-Quelle in OpenShift](https://docs.redhat.com/en/documentation/openshift_container_platform/4.22/html/builds_using_buildconfig/creating-build-inputs)

**Eigenen Git-Server verwenden.** Unter `refresh.runnerBuild.gitURI` die Clone-URL des Spiegels eintragen. Das Repository muss den Commit des Charts enthalten. Bei einem privaten Repository zusätzlich unter `refresh.runnerBuild.sourceSecret` den Namen eines OpenShift-Clone-Secrets im selben Projekt eintragen. Die drei `.env`-Secrets gehören ausschließlich zum Tageslauf.

**Fertiges Image verwenden.** Wer den Runner zentral im eigenen Haus baut, trägt seine vollständige Image-Adresse unter `refresh.image` ein, vorzugsweise mit `@sha256:…`. Das überspringt den Runner-Build für dieses Release. Mit `image: ""` übernimmt wieder das Chart die Versionswahl.

**Helm meldet ein Timeout.** Unter **Builds → Builds** den Status von `ef-daily-rb` prüfen. Bei `Running` den Build fertiglaufen lassen. Bei `Failed` die Ursache im Build-Log beheben. Sobald der vorherige Helm-Vorgang beendet ist, das Upgrade mit derselben Chart-Version wiederholen. Der Cluster verwendet ein bereits gebautes Image weiter. Per CLI zeigt `oc logs -f bc/ef-daily-rb` den Build. Der Installationsbefehl oben gibt Helm 45 Minuten.

**Build-Pod wegen CPU abgelehnt?** Chart 0.4.1 forderte beim Runner-Build `500m` an. Bei einem Containerlimit von `200m` lehnt OpenShift den Pod einschließlich seiner Init-Container ab. In **Builds → Builds** den betroffenen Build öffnen. Hängt er bei `New` oder `Pending` mit dieser Fehlermeldung, unter **Actions → Cancel Build** abbrechen. Bei `Failed` oder `Error` kann das Upgrade direkt starten. Beim Upgrade alte Ressourcen-Overrides aus `resources`, `refresh.resources`, `refresh.buildResources` und `refresh.runnerBuild.resources` entfernen, wenn die neuen Standardwerte gelten sollen. Das alte OpenShift-Beispiel aktivierte außerdem den HPA mit zwei Repliken. Für eine Replik `autoscaling.enabled: false` und `replicaCount: 1` verwenden. [Build-Ressourcen in OpenShift](https://docs.redhat.com/en/documentation/openshift_container_platform/4.18/html/builds_using_buildconfig/advanced-build-operations)

### CPU für Tagesjob und Builds einstellen

Der Tagesjob für Export und Index sowie die beiden Image-Builds verwenden standardmäßig `limits.cpu: auto`. Helm liest bei Installation und Upgrade die `LimitRange`-Objekte des Projekts und wählt das kleinste geltende `max.cpu` von Container und Pod. Stehen in der Range `default.cpu: 200m` und `max.cpu: 2`, kann der Tagesjob bei freier Kapazität bis zu zwei Kerne nutzen. Bei `max.cpu: 200m` bleiben es 200 Millikerne. Der CPU-Request beginnt bei `100m`. Helm passt ihn an die Mindest- und Höchstwerte an. Verlangt das Projekt ein bestimmtes Verhältnis von Limit zu Request, reserviert Helm gerade genug CPU für das zulässige Maximum. Bei zwei Kernen und Verhältnis vier sind das `500m`. Gibt es ausschließlich ein Verhältnis, ergibt sich das Limit aus Request × Verhältnis. Ohne Obergrenze verwendet Helm einen Kern oder einen höheren Container-Standardwert. [Kubernetes LimitRange](https://kubernetes.io/docs/concepts/policy/limit-range/)

Die Automatik braucht die Berechtigung `list` für `limitranges` im Projekt. Das Leserecht zeigt `oc auth can-i list limitranges`, die Vorgaben zeigt `oc describe limitrange`. Eine `ResourceQuota` gilt für alle Workloads im Projekt zusammen. Während des Service-Builds sind Tagesjob, Build-Pod und die bisherigen Service-Replikate gleichzeitig aktiv. Bei einer Quote für `limits.cpu` oder `requests.cpu` müssen ihre jeweiligen Summen in die verfügbare Projektquote passen. `oc describe resourcequota` zeigt den aktuellen Verbrauch. [Kubernetes ResourceQuota](https://kubernetes.io/docs/concepts/policy/resource-quotas/)

**Feste Limits setzen.** Unter **Helm → Helm Releases → daily → Upgrade → YAML** die gewünschten Werte in den bestehenden `refresh`-Abschnitt übernehmen. Ein fester Wert überspringt die automatische Ermittlung für den jeweiligen Pod. Ohne Leserecht auf `limitranges` für alle drei feste Werte setzen. Seit Chart `0.4.9` gilt die CPU-Automatik auch für den Tagesjob. In Chart `0.4.8` übernimmt der Tagesjob noch das CPU-Standardlimit des Projekts. Für mehr CPU beim Dump in dieser Version genügt `refresh.resources.limits.cpu: "1"`, sofern die Projektvorgaben einen Kern mit dem eingestellten Request erlauben.

```yaml
refresh:
  resources:             # Tagesjob: Dump und Sparkey-Index erzeugen
    limits:
      cpu: "1"
  runnerBuild:           # ef-daily-rb: Maven baut den Runner
    resources:
      limits:
        cpu: "1"
  buildResources:        # ef-daily: Tagesbuild packt Service und Index
    limits:
      cpu: "1"
```

Die Werte gelten für neue Jobs und Builds nach dem Upgrade. Die wirksamen Werte stehen unter **Workloads → Pods → Pod → YAML** in `spec.containers[].resources`. Der Container `refresh` erstellt Dump und Index. Seine Obergrenze für temporären Speicher beträgt `12Gi`. Der separate Container `docker-build` packt den Index ins Service-Image und hat dafür `64Gi`.

## Was wird freigegeben?

1. Das Tagesarchiv entsteht unter `/dumps/releases/<release>/entityfacts.ndjson.gz`. Genau daraus baut der Runner ein neues Paar `records.spi` und `records.spl`.
2. Vier Dateien gehen als tar-Stream an `instantiatebinary` der BuildConfig `ef-daily`. Containerfile, Service-JAR und Indexpaar ergeben ein Image im ImageStream. Der Runner liest den Digest aus dem konkret gestarteten Build im Status `Complete`. Der Kandidatentag löst kein Deployment aus.
3. Der Runner liest die letzte Dump-Zeile und startet den Kandidaten per Digest außerhalb des Service-Selektors. Der HTTP-Test prüft Status 200, `application/ld+json`, identische Bytes, den ETag und die Dump-Version. Kandidat und Produktions-Pods lesen ihre Release-ID beim Start aus der eigenen Pod-Annotation `mbuechner.github.io/release`.
4. Vor dem Deployment-Patch hält `pending.json` den alten und neuen Stand fest. Sobald alle neuen Replikate bereit sind, veröffentlicht der Runner das Archiv unter `/dumps/authorities-gnd_entityfacts_<yyyyMMdd-HHmmss>.ndjson.gz`. Der Dateiname enthält die Startzeit des Exports in UTC. Der bisherige Link `/dumps/entityfacts.ndjson.gz` verweist ebenfalls auf den aktuellen Download. Beide verwenden dieselben Datenblöcke auf dem PVC.

Mit `GET /version` lässt sich die aktive Release-ID samt Zeitstempel abfragen. Während eines Rollouts zeigt der Header `EntityFacts-Dump-Version` den Datenstand der antwortenden Replik. `published.json` und `releases/<release>/release.json` halten Release-ID und Image-Digest für Wiederanlauf und Rollback fest.

Build- und Kandidatenfehler lassen den letzten freigegebenen Stand aktiv. Meldet das Deployment `ProgressDeadlineExceeded` oder läuft die gesamte Rollout-Frist ab, leitet der Runner den Rollback ein. Beim ersten Lauf führt der Rückweg zu null Repliken. Läuft eine einzelne API-Abfrage vor dieser Gesamtfrist in ein Timeout, bleibt das Journal erhalten. Auch nach einem Abbruch zwischen Rollout und Dateiaustausch prüft der nächste Job zuerst den Live-Stand und setzt die offene Veröffentlichung fort.

## Wiederanlauf, Rollback und Upgrade

**Programmversion wechseln.** In der Helm-Ansicht **Upgrade** wählen. Beim Umstieg von einem eigenen Runner unter `refresh` einmal `image: ""` setzen. OpenShift baut die neue Softwareversion und startet das Image zur Probe mit `--help`. Erst wenn das gelingt, stellt Helm den CronJob um. Laufende Jobs beenden ihre Arbeit mit der bisherigen Version. Der nächste Job erzeugt das neue Service-Image und gibt den Dump nach erfolgreichem Rollout frei.

**Programmversion zurücksetzen.** Unter **Upgrade** die frühere Chart-Version wählen. Helm liest beim Rendern den aktiven Service-Digest und die Release-ID aus dem Deployment. OpenShift kann den gepinnten Runner neu bauen. Die Aktion **Rollback** spielt die gespeicherten Manifeste der gewählten Revision ein. Sie kann ein früheres Service-Image mit dem aktuellen Dump kombinieren oder an einer veralteten `resourceVersion` scheitern. [Rollback-Implementierung in Helm 4.3.2](https://github.com/helm/helm/blob/v4.3.2/pkg/action/rollback.go#L174-L195)

**Datenstand zurücksetzen.** Dafür braucht der Runner den archivierten Dump und den pullbaren Service-Digest. Die Release-ID steht im Log des erfolgreichen Jobs. Für reinen Wiederanlauf `["--recover-only"]` als Argumentliste setzen.

```bash
release=20261203-010000-0123456789ab
oc create job "ef-rollback-$(date -u +%Y%m%d%H%M%S)" --from=cronjob/ef-daily \
  --dry-run=client -o json |
  jq --arg id "$release" '.spec.template.spec.containers[0].args=["--rollback",$id]' |
  oc create -f -
```

Für ein Upgrade den Installationsbefehl zwischen zwei Tagesläufen erneut ausführen. Er übernimmt Release-ID, Digest und die aktuelle HPA-Replikazahl aus dem Deployment. Bei Versionskonflikt erneut aufrufen. `helm template` ohne Clusterkontakt zeigt den Bootstrap-Stand. Bei aktivem HPA braucht der Cluster CPU-Metriken. `autoscaling` und `resources.requests.cpu` steuern die Skalierung. [Alle Chart-Werte](values.yaml) · [OpenShift-Profil mit eigener Zeitzone](values-openshift.example.yaml)

## Speicher, Fristen und Monitoring

Ab 0.4.2 laufen Standardinstallation und OpenShift-Beispiel nach der ersten Veröffentlichung mit einer Service-Replik. Ein Request reserviert Kapazität für die Planung. Das Limit begrenzt den Verbrauch. Die Tabelle zeigt die Standardwerte vor Anwendung der Projektgrenzen.

| Workload | CPU Request / Limit | RAM Request / Limit | Temporärer Speicher Request / Limit |
|---|---:|---:|---:|
| HTTP-Dienst und kurzlebiger Test des neuen Service-Images | 50m / Projektvorgabe | 256Mi / 512Mi | Projektvorgabe |
| Maven-Build des Runners | 100m / auto | 256Mi / 1536Mi | 1Gi / 4Gi |
| Starttest des Runner-Images | 10m / Projektvorgabe | 32Mi / 128Mi | Projektvorgabe |
| Tagesjob für Export und Index | 100m / auto | 512Mi / 1536Mi | 8Gi / 12Gi |
| Build des Service-Images mit Index | 100m / auto | 256Mi / 1Gi | 32Gi / 64Gi |

Im lokalen Podman-Test lief der HTTP-Dienst mit dem vollständigen Index bei `200m` CPU und `512Mi` RAM. Nach rund 46 Sekunden war er bereit und lieferte den Testdatensatz. Der gemessene Speicherspitzenwert für Start und Abruf lag bei 241 MiB.

Beim lokalen Vollstand vom 4. Dezember belegten die PICA-Auswahl **1,51 GiB** und der Snappy-Index **5,58 GiB**. Der Runner löscht die PICA-Zwischendatei nach erfolgreichem JSON-LD-Export, bevor er den Index baut. Der gzip-Dump liegt auf dem Dump-PVC.

**Warum kann ein 5,59-GiB-Upload das Speicherlimit des Builds sprengen?** Der Runner streamt vier Dateien. Im Build-Pod können der entpackte Kontext (`/tmp/build`), der Container-Speicher von Buildah (`/var/lib/containers`) und die für die Registry vorbereiteten Blobs (`/var/cache/blobs`) gleichzeitig Platz belegen. OpenShift zählt die lokalen `emptyDir`-Volumes zum selben Pod-Limit. Zwei Vollläufe mit je rund 5,59 GiB Eingabe endeten bei `20Gi` und `32Gi` mit `Evicted`. Das Ereignis gibt die überschrittene Grenze an. Eine Aufteilung nach Verzeichnis oder eine exakte Spitze liefert es nicht. [Lokaler Pod-Speicher in Kubernetes](https://kubernetes.io/docs/concepts/configuration/manage-resources-containers/#local-ephemeral-storage)

Die BuildConfig für das Service-Image verwendet `spec.strategy.dockerStrategy.imageOptimizationPolicy: SkipLayers`. Dadurch schreibt Buildah Service-JAR und Indexpaar gemeinsam in einen neuen Layer über dem Java-Basisimage. Im Containerfile steht das große `COPY` zuletzt. Der Tagesjob fordert `8Gi` temporären Speicher an, der Service-Build `32Gi`. Solange beide Pods laufen, benötigen sie zusammen `40Gi` an Requests. Bei einer Projektquote für Limits zählen für diese beiden Pods zusammen `76Gi`. [Build-Strategie in OpenShift](https://docs.redhat.com/en/documentation/openshift_container_platform/4.19/html/builds_using_buildconfig/build-strategies)

**Auf Chart `0.4.9` direkt anwenden.** Unter **Builds → BuildConfigs → ef-<Release> → YAML** im vorhandenen Block `spec.strategy.dockerStrategy` die Zeile `imageOptimizationPolicy: SkipLayers` ergänzen. Unter `spec.resources` nur die beiden Werte für `ephemeral-storage` setzen, bei `requests` auf `32Gi`, bei `limits` auf `64Gi`. Speichern. Der nächste Tagesjob lädt den binären Build-Kontext erneut hoch. Für eine Messung während des Builds im Terminal des Containers `docker-build` mit `du -sh /tmp/build /var/lib/containers/storage /var/cache/blobs` die drei Verzeichnisse vergleichen.

| Ressource | Richtwert und Voraussetzung |
|---|---|
| SQLite-PVC | 5 GiB, RWO. Das ganze Verzeichnis inklusive `-wal` und `-shm` sichern. Das Dateisystem muss SQLite-WAL unterstützen. |
| Dump-PVC | 20 GiB, RWX bei mehreren Nodes. Hardlinks, atomares Rename, Verzeichnis-fsync und nodeübergreifende Dateisperren sind erforderlich. Der Runner braucht Schreibrechte, der Dienst Leserechte über die Volume-Gruppe. |
| Zeitbudget | Runner-Build 30 min (`refresh.runnerBuild.timeoutSeconds`). Im Tageslauf gelten 90 min für den Upload, 120 min für den Service-Build, 20 min für den Kandidaten und 30 min für den Rollout. Der gesamte Job hat 22 h. |
| Aufbewahrung | `refresh.retentionDays` löscht standardmäßig nach 7 Tagen inaktive Archive. `0` schaltet das Aufräumen aus. Die Registry muss Rollback-Digests mindestens ebenso lange halten. Für längere Aufbewahrung Dump sichern und Digest markieren, etwa mit `oc tag ef-daily@sha256:<digest> ef-daily:keep-<release>`. |

**PVCs für eine Neuinstallation.** Beim Vollstand vom 3. Dezember 2026 belegte ein gzip-Dump **1,29 GiB**, der SQLite-Cache nach dem Lauf **0,91 GiB**. Bei einem Lauf pro Tag und sieben Tagen Aufbewahrung sind sieben Archive plus ein laufender Export rund **10,3 GiB**. Der öffentliche Download ist ein Hardlink. Zusätzliche Läufe innerhalb der Frist brauchen Platz für weitere Dumps. Der Sparkey-Index (5,61 GiB) entsteht im temporären Pod-Speicher und landet im Service-Image.

Mit den neuen Standardwerten bleiben rund 10 GiB für weitere Dumps und rund 4 GiB für Cachewachstum und die SQLite-WAL-Datei. Deren Spitze ist noch nicht gemessen.

**Upgrade von 0.4.0.** Bei einem Helm-Upgrade mit Clusterzugriff behält das Chart die angeforderte Größe vorhandener PVCs bei. Die früheren Standard-Claims bleiben damit bei 20 GiB für SQLite und 80 GiB für Dumps. `refresh.storage.cache.initialSize` und `refresh.storage.dumps.initialSize` gelten für neue Claims. Für eine Erweiterung weiterhin `size` setzen. Dafür muss die StorageClass Erweiterungen erlauben. Einen über `existingClaim` eingebundenen Dump-PVC verwaltet ihr separat. [PVC-Erweiterung in Kubernetes](https://kubernetes.io/docs/concepts/storage/persistent-volumes/#expanding-persistent-volumes-claims)

Wer **0.4.0 neu installiert**, kann die kleineren Größen bereits in der YAML-Ansicht unter dem vorhandenen `refresh`-Block angeben.

```yaml
refresh:
  storage:
    cache:
      size: 5Gi
    dumps:
      size: 20Gi
```

**Claim wechseln.** CronJob pausieren, manuelle Läufe aussetzen und das Journal abschließen. Den alten PVC schreibgeschützt neben den neuen mounten. `rsync -aH /source/ /target/` erhält Archiv-Hardlinks und Gruppenrechte. Mit `test /target/entityfacts.ndjson.gz -ef /target/releases/<release>/entityfacts.ndjson.gz` prüfen. Den neuen PVC als `refresh.storage.dumps.existingClaim` setzen, den Zugriffsmodus passend einstellen und das Upgrade mit `--dry-run=server` prüfen. Beim Umstieg `refresh.suspend=true` setzen, manuell testen und dann den Zeitplan wieder aktivieren. Ein bestehender RWO-Claim erlaubt nur Betrieb auf einem gemeinsamen Node.

**Im Job-Log mitlesen.** Unter **Workloads → Jobs** den Job und dann seinen Pod öffnen oder per CLI `oc logs -f job/<jobname>` mitlesen. Der Runner kündigt jeden Schritt an. Dazwischen steht das Originalprotokoll des Dump-Tools mit Zeitstempel, Konfiguration, Fortschritt, Warnungen und Schlussbilanz. So sieht die Bilanz für JSON-LD mit Beispielzahlen aus.

```text
jsonld: Starting JSON-LD export from gnd-auswahl.pica.gz to entityfacts.ndjson.gz
2026-12-04T15:15:30.000Z INFO Dump complete | Written 5433 | PICA 7168 read | MySQL 10240 rows (7 queries) | Wikimedia 12 HTTP requests (2 retries, 2 failed, 0 failed batches) | Commons metadata 37 found, 1 missing | SQLite active (28 hits, 1 negative hits, 9 misses) | 30.0 s | 181.1 records/s
2026-12-04T15:15:30.001Z INFO Total elapsed time: 00:00:30.001
```

`HTTP requests` zählt alle Commons-Versuche einschließlich Wiederholungen. Im Beispiel schlugen zwei Versuche fehl. Am Ende waren alle Anfragegruppen erfolgreich. `failed batches` zählt endgültig gescheiterte Anfragegruppen. Dann bricht der Export ab. `Dump stopped` zeigt den letzten Zählerstand, `ERROR Dump aborted` die Ursache. `missing` zählt Titel ohne Metadaten.

Der Runner verlangt für jeden Schritt Exitcode `0` und die Schlussmeldung `Dump complete`. Vor dem Imagebau gleicht er die Zahl exportierter JSON-LD-Zeilen mit den gelesenen und indizierten Zeilen ab. Im Konfigurationsblock sind Eingabepfade sichtbar. Für die Datenbankverbindung meldet das Dump-Tool nur `set` oder `missing`.

Nach Export und Indexaufbau meldet der Runner den Status von Build, Rollout und Veröffentlichung.

```text
build: ef-daily-17 phase=Running | elapsed=60s
rollout: Deployment ef-daily replicas desired=1 total=2 updated=1 ready=1 available=1 | elapsed=12s
publish: Release 20261204-145429-e01ab74d041c is live | download=/dumps/authorities-gnd_entityfacts_20261204-145429.ndjson.gz
```

`download` zählt gelesene GND-Sätze und geschriebene PICA-Sätze. In die Auswahl kommen die Typen `Tp`, `Tg`, `Tb` und `Tf`. `jsonld` zählt gelesene PICA-Sätze und geschriebene JSON-LD-Sätze. Enthält die PICA-Auswahl Umlenkungen (`u`, `zu`) oder Löschungen (`d`, `zd`), überspringt `jsonld` diese vor dem Mapping. `sparkey` baut daraus den Suchindex. Alle Zähler laufen ab Schrittbeginn. In der jeweiligen `.env` steuert `DUMP_PROGRESS_INTERVAL_SECONDS` den Abstand der Zwischenstände (Standard `30`, mit `0` bleibt die Schlussbilanz).

`build` nennt den OpenShift-Build. Dessen Imagebau könnt ihr unter **Builds → Builds** im Detail verfolgen. `candidate` prüft am letzten Datensatz, ob das neue Image dieselben Bytes wie der Dump liefert. `rollout` zeigt Soll, Ist, aktualisierte, bereite und verfügbare Repliken. Während der Runner den Clusterstatus abfragt, meldet er Änderungen sofort und wiederholt einen unveränderten Stand etwa einmal pro Minute. `publish` nennt die Release-ID, sobald der Dump öffentlich ist. Bei einem Rollback steht das Wiederherstellungsziel unter `rollback`.

**Tageslauf überwachen.** Alarmieren, wenn die letzte erfolgreiche Ausführung älter als das Tagesintervall plus Toleranz ist, z. B. 30 Stunden. Nach der Erstinstallation auch einen fehlenden Erfolgszeitpunkt berücksichtigen. Bei einem Ausfall Jobs, `pending.json` und PVC-Belegung prüfen.

```bash
oc get cronjob ef-daily -o custom-columns=PLAN:.spec.schedule,ZONE:.spec.timeZone,ERFOLG:.status.lastSuccessfulTime
oc get deployment ef-daily -o json | jq '{release:.spec.template.metadata.annotations["mbuechner.github.io/release"], image:(.spec.template.spec.containers[] | select(.name=="service").image), bereit:.status.readyReplicas}'
oc get builds -l buildconfig=ef-daily
```

Die Dateisperre auf `/dumps/.refresh.lock` schützt auch vor gleichzeitigen manuellen Läufen. Die Sperrdatei auf dem PVC belassen.

## Ein Chart veröffentlichen

Im GitHub-Repository unter **Settings → Pages → Source** einmal **GitHub Actions** wählen. Für das Environment `github-pages` genügt die Freigabe des Branches `main`. Ein Tag wie `v0.4.1` startet den Software-Build. Nach erfolgreicher Prüfung veröffentlicht der Pages-Workflow auf `main` das Chart vom selben Commit. Archive und Index liegen auf `gh-pages` und lassen sich in ein internes Helm-Repository spiegeln. [Release-Schritte](https://github.com/mbuechner/entityfacts-ng#software-und-chart-veröffentlichen) · [Manueller Start](https://github.com/mbuechner/entityfacts-ng#helm-release-manuell-starten)
