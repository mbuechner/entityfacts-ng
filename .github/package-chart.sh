#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
# Project development assisted by OpenAI Codex (GPT-6).
set -euo pipefail

chart=${1:?expected chart directory}
tag=${2:?expected chart-v<version> tag}
store=${3:?expected Helm repository directory}

scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
version=$(yq -er '.version' "$chart/Chart.yaml")
if [[ "$tag" != "chart-v$version" ]] || ! git check-ref-format "refs/tags/$tag"; then
  echo "Tag $tag does not match chart version $version." >&2
  exit 1
fi
archive="entityfacts-ng-$version.tgz"
app_version=$(yq -r '.appVersion // ""' "$chart/Chart.yaml")
staged="$scratch/entityfacts-ng"
cp -R -- "$chart" "$staged"

if [[ -z "$app_version" ]]; then
  # 0.4.0 predates source-built runners. Only replay an identical, already published archive.
  if [[ "$tag" != chart-v0.4.0 || ! -f "$store/$archive" ]]; then
    echo "A new chart release requires appVersion and a pinned source revision." >&2
    exit 1
  fi
else
  if [[ ! "$app_version" =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]]; then
    echo "Expected a stable software version X.Y.Z in appVersion." >&2
    exit 1
  fi
  source_uri=$(yq -er '.sources[0]' "$chart/Chart.yaml")
  git -C "$chart" fetch --no-tags --depth=1 -- "$source_uri" "refs/tags/v$app_version"
  revision=$(git -C "$chart" rev-parse --verify 'FETCH_HEAD^{commit}')
  if ! git -C "$chart" cat-file -e "$revision:deploy/runner/Containerfile.source"; then
    echo "Software tag v$app_version does not contain deploy/runner/Containerfile.source." >&2
    exit 1
  fi
  REVISION="$revision" yq -i '.annotations."mbuechner.github.io/source-revision" = strenv(REVISION)' "$staged/Chart.yaml"
fi

helm lint "$staged" --strict
helm lint "$staged" --strict -f "$staged/values-openshift.example.yaml"
helm package "$staged" --destination "$scratch"
package="$scratch/$archive"
rendered="$scratch/rendered.yaml"
smoke_namespace=release-check
helm template smoke "$package" --namespace "$smoke_namespace" > "$rendered"
helm template smoke "$package" --namespace "$smoke_namespace" -f "$staged/values-openshift.example.yaml" > /dev/null
if [[ -n "$app_version" ]]; then
  # The packaged default must build the pinned Git commit in the release project.
  actual=$(yq eval-all -Nr '[select(.kind == "BuildConfig" and .spec.source.type == "Git")] | .[] |
    [.spec.source.git.uri, .spec.source.git.ref, .spec.strategy.dockerStrategy.dockerfilePath, .spec.output.to.kind] | @tsv' "$rendered")
  expected=$(printf '%s\t%s\t%s\t%s' "$source_uri" "$revision" deploy/runner/Containerfile.source ImageStreamTag)
  if [[ "$actual" != "$expected" ]]; then
    echo "The packaged runner BuildConfig does not build the pinned source $source_uri at $revision." >&2
    exit 1
  fi
  output_tag=$(yq -er 'select(.kind == "BuildConfig" and .spec.source.type == "Git") | .spec.output.to.name' "$rendered")
  runner_image="image-registry.openshift-image-registry.svc:5000/$smoke_namespace/$output_tag"
  cron_image=$(yq -er 'select(.kind == "CronJob") | .spec.jobTemplate.spec.template.spec.containers[] | select(.name == "refresh") | .image' "$rendered")
  probe_image=$(yq -er 'select(.kind == "Pod") | .spec.containers[] | select(.name == "runner-check") | .image' "$rendered")
  if [[ "$cron_image" != "$runner_image" || "$probe_image" != "$runner_image" ]]; then
    echo "The refresh CronJob and its probe must both use the BuildConfig output $runner_image." >&2
    exit 1
  fi
fi

if [[ -f "$store/$archive" ]]; then
  # Helm records file timestamps in the tar. Compare the unpacked content on retries.
  mkdir "$scratch/published" "$scratch/proposed"
  tar -xzf "$store/$archive" -C "$scratch/published"
  tar -xzf "$package" -C "$scratch/proposed"
  if ! diff -qr -- "$scratch/published" "$scratch/proposed"; then
    echo "Published content for $tag differs. Increment the chart version." >&2
    exit 1
  fi
else
  cp -- "$package" "$store/$archive"
  # Relative archive URLs also work when the Helm repository is mirrored.
  helm repo index "$store"
fi
