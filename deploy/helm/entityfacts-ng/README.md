<!--
SPDX-License-Identifier: Apache-2.0
Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
Project development assisted by OpenAI Codex (GPT-6).
-->
# entityfacts-ng auf OpenShift

Ein CronJob baut täglich um **01:00 UTC** einen GND-Datenstand. Eine BuildConfig verpackt den frischen Index mit dem vorgebauten Service-JAR. Ein Test-Pod liest den Kandidaten per Digest. Erst nach bestandener Probe und erfolgreichem Rolling Update wechselt der öffentliche Dump. [Ablaufdiagramm im Quellrepository](https://github.com/mbuechner/entityfacts-ng/blob/main/README.md#was-wird-wann-gebaut)

## Chart beziehen oder veröffentlichen

Aus dem Checkout liegt das Chart unter `deploy/helm/entityfacts-ng`. Nach der ersten Veröffentlichung lässt es sich auch von GitHub Pages beziehen.

```sh
helm repo add entityfacts-ng https://mbuechner.github.io/entityfacts-ng/
helm repo update entityfacts-ng
helm search repo entityfacts-ng/entityfacts-ng --versions
helm pull entityfacts-ng/entityfacts-ng --version 0.4.0
```

Für die erste Veröffentlichung unter **Settings → Pages → Source** einmal **GitHub Actions** wählen. Unter **Settings → Environments → github-pages** die Freigaberegeln prüfen. Erlaubt das Environment nur ausgewählte Branches und Tags, eine Regel vom Typ **Tag** mit dem Muster `chart-v*` ergänzen. [GitHub-Dokumentation zu Environments](https://docs.github.com/en/actions/how-tos/deploy/configure-and-manage-deployments/manage-environments)

Die Version in `Chart.yaml` und der Git-Tag auf dem Release-Commit müssen zusammenpassen, etwa `version: 0.4.0` und `chart-v0.4.0`. Sobald der Tag auf GitHub liegt, prüft und paketiert der Workflow das Chart. Der Branch `gh-pages` bewahrt die Archive und den `index.yaml` auf. Ein eigener Deploy-Job veröffentlicht sie unter der Repo-URL. Für geänderten Chart-Inhalt eine neue Version verwenden. [Chart-Metadaten](Chart.yaml) · [GitHub-Pages-Workflows](https://docs.github.com/en/pages/getting-started-with-github-pages/using-custom-workflows-with-github-pages)

## Runner-Image für eine Softwareversion bauen

Die Beispiele verwenden Bash, `oc`, Helm, `jq` und das OpenShift-Projekt `entityfacts-ng`. Der Cluster braucht BuildConfigs mit Docker-Strategie, ImageStreams, Registry und passende StorageClasses. Der Runner muss Datenquellen, API und Port 8080 des Kandidaten erreichen.

Im Projektstamm das OpenShift-Projekt auswählen und einmal die BuildConfig für die **Software** anlegen. Die zweite BuildConfig für die **Tagesdaten** installiert später Helm.

```bash
set -eo pipefail
oc project entityfacts-ng
oc new-build --binary --strategy=docker --name=entityfacts-ng-refresh --to=entityfacts-ng-refresh:6.0.0
```

Pro Softwareversion einmal Maven ausführen. In den Binary Build gehen fünf Dateien aus einem neuen Verzeichnis. So bleiben private Profile und lokale Dumps außerhalb des Build-Kontexts.

```bash
mvn clean verify
build=$(
  set -e
  context=$(mktemp -d)
  trap 'rm -rf -- "$context"' EXIT
  cp deploy/runner/Containerfile "$context/Dockerfile"
  for file in dump-tool/target/entityfacts-ng-dump-tool.jar service/target/entityfacts-ng-service.jar \
      refresh-runner/target/entityfacts-ng-refresh.jar deploy/container/Containerfile; do
    install -D -m 0644 "$file" "$context/$file"
  done
  oc start-build entityfacts-ng-refresh --from-dir="$context" --wait -o name
)
digest=$(oc get "$build" -o jsonpath='{.status.output.to.imageDigest}')
repository=$(oc get is/entityfacts-ng-refresh -o jsonpath='{.status.dockerImageRepository}')
[[ "$digest" =~ ^sha256:[0-9a-f]{64}$ && -n "$repository" ]]
printf '%s@%s\n' "$repository" "$digest"
```

Die [Beispielwerte](values-openshift.example.yaml) als private `release-values.yaml` kopieren und den ausgegebenen Digest-Verweis in `refresh.image` eintragen. Das Chart liest nur die Namen der drei Profil-Secrets.

## Drei Secrets anlegen und ändern

Pro Job die kommentierte UTF-8-Vorlage übernehmen. CATMIR-URL und Datenbankzugang anschließend im privaten Verzeichnis mit einem Editor setzen. Die folgenden Befehle erhalten vorhandene Profile.

```bash
umask 077
profiles="$HOME/.config/entityfacts-ng"
mkdir -p "$profiles"
for step in download jsonld sparkey; do
  test -f "$profiles/$step.env" || install -m 600 "jobs/$step/.env.example" "$profiles/$step.env"
done
```

```bash
put_profile() {
  oc create secret generic "entityfacts-ng-$1" --from-file=".env=$profiles/$1.env" \
    --dry-run=client -o json |
    oc apply --server-side --field-manager=entityfacts-ng-profiles -f -
}
put_profile download
put_profile jsonld
put_profile sparkey
```

Nach einer Änderung genügt z. B. `put_profile jsonld`. Der laufende Pod behält seine drei `subPath`-Mounts, der nächste Pod bekommt die neuen Dateien. Lokale Pfade im Profil beziehen sich auf `/work/jobs/<schritt>`. Der Runner setzt die Pfade für die laufbezogenen Ein- und Ausgaben sowie den persistenten SQLite-Cache. Der HTTP-Dienst erhält weder Jobprofile noch API-Token.

## Installieren und ersten Stand laden

Die Erstinstallation startet das Deployment mit null Repliken. Der erste freigegebene Digest startet `replicaCount` bzw. `autoscaling.minReplicas` Pods.

```bash
chart=deploy/helm/entityfacts-ng
helm lint "$chart" --strict -f release-values.yaml
helm template daily "$chart" -n entityfacts-ng -f release-values.yaml >/dev/null
helm upgrade --install daily "$chart" -n entityfacts-ng -f release-values.yaml
job="ef-manual-$(date -u +%Y%m%d%H%M%S)"
oc create job "$job" --from=cronjob/ef-daily
oc logs -f "job/$job" --pod-running-timeout=10m
oc get job "$job"
```

Für einen weiteren manuellen Lauf einen neuen Jobnamen wählen. `concurrencyPolicy: Forbid` und die exklusive POSIX-Dateisperre auf `/dumps/.refresh.lock` schützen geplante und manuelle Läufe. Die Sperrdatei dauerhaft auf dem PVC belassen.

## Was wird freigegeben?

1. Das Tagesarchiv entsteht unter `/dumps/releases/<release>/entityfacts.ndjson.gz`. Genau daraus baut der Runner ein neues Paar `records.spi` und `records.spl`.
2. Vier Dateien gehen als tar-Stream an `instantiatebinary` der BuildConfig `ef-daily`. Containerfile, Service-JAR und Indexpaar ergeben ein Image im ImageStream. Der Runner liest den Digest aus dem konkret gestarteten Build im Status `Complete`. Der Kandidatentag löst kein Deployment aus.
3. Der Runner liest die letzte Dump-Zeile und startet den Kandidaten per Digest außerhalb des Service-Selektors. Der HTTP-Test verlangt Status 200, `application/ld+json`, identische Bytes und den erwarteten ETag.
4. Vor dem Deployment-Patch hält `pending.json` den alten und neuen Stand fest. Sobald alle neuen Replikate bereit und verfügbar sind, ersetzt der Runner den öffentlichen Dump atomar durch einen Hardlink auf das Archiv. `published.json` und `releases/<release>/release.json` enthalten Release-ID und Image-Digest.

Build- und Kandidatenfehler lassen den letzten freigegebenen Stand aktiv. Bei überschrittenem Rollout-Limit rollt der Runner zurück. Beim ersten Lauf führt der Rückweg zu null Repliken. Ein Abbruch zwischen Rollout und Dateiaustausch hinterlässt das Journal. Der nächste Job schließt die offene Veröffentlichung zuerst ab.

## Wiederanlauf, Rollback und Upgrade

Ein Rollback braucht den archivierten Dump und den pullbaren Digest. Die Release-ID steht im Log des erfolgreichen Jobs. Für reinen Wiederanlauf `["--recover-only"]` als Argumentliste setzen.

```bash
release=20261203-010000-0123456789ab
oc create job "ef-rollback-$(date -u +%Y%m%d%H%M%S)" --from=cronjob/ef-daily \
  --dry-run=client -o json |
  jq --arg id "$release" '.spec.template.spec.containers[0].args=["--rollback",$id]' |
  oc create -f -
```

Ein `helm upgrade daily "$chart" -n entityfacts-ng -f release-values.yaml` zwischen den Läufen übernimmt Release-ID, Digest und die aktuelle HPA-Replikazahl aus dem Deployment. Bei Versionskonflikt erneut aufrufen. `helm template` ohne Clusterkontakt zeigt den Bootstrap-Stand. Bei aktivem HPA braucht der Cluster CPU-Metriken. `autoscaling` und `resources.requests.cpu` steuern die Skalierung. [Alle Chart-Werte](values.yaml)

## Speicher, Fristen und Monitoring

| Ressource | Richtwert und Voraussetzung |
|---|---|
| SQLite-PVC | 5 GiB, RWO. Das ganze Verzeichnis inklusive `-wal` und `-shm` sichern. Das Dateisystem muss SQLite-WAL unterstützen. |
| Dump-PVC | 20 GiB, RWX bei mehreren Nodes. Hardlinks, atomares Rename, Verzeichnis-fsync und nodeübergreifende Dateisperren sind erforderlich. Der Runner braucht Schreibrechte, der Dienst Leserechte über die Volume-Gruppe. |
| Runner und Builder | Standard je Pod 30 GiB angeforderter bzw. 40 GiB maximaler Ephemeralspeicher. Platz für Indexpaar, externe Indexsortierung, Build-Layer, Registry und zusätzliche Rollout-Replikate einplanen. |
| Zeitbudget | Upload 90 min, Build 120 min, Kandidat 20 min, Rollout 30 min, gesamter Job 22 h. Das Lesen der Vergleichszeile zählt zur Joblaufzeit vor dem Kandidatentest. |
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

**Tageslauf überwachen.** Alarmieren, wenn die letzte erfolgreiche Ausführung älter als das Tagesintervall plus Toleranz ist, z. B. 30 Stunden. Nach der Erstinstallation auch einen fehlenden Erfolgszeitpunkt berücksichtigen. Bei einem Ausfall Jobs, `pending.json` und PVC-Belegung prüfen.

```bash
oc get cronjob ef-daily -o custom-columns=PLAN:.spec.schedule,ZONE:.spec.timeZone,ERFOLG:.status.lastSuccessfulTime
oc get deployment ef-daily -o json | jq '{release:.spec.template.metadata.annotations["mbuechner.github.io/release"], image:(.spec.template.spec.containers[] | select(.name=="service").image), bereit:.status.readyReplicas}'
oc get builds -l buildconfig=ef-daily
```
