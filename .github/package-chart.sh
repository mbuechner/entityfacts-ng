#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
# Project development assisted by OpenAI Codex (GPT-6).
set -euo pipefail

chart=${1:?expected chart directory}
tag=${2:?expected chart-v<version> tag}
store=${3:?expected Helm repository directory}

helm lint "$chart" --strict
helm lint "$chart" --strict -f "$chart/values-openshift.example.yaml"
helm template smoke "$chart" > /dev/null
helm template smoke "$chart" -f "$chart/values-openshift.example.yaml" > /dev/null

scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
helm package "$chart" --destination "$scratch"
packages=("$scratch"/*.tgz)
archive=$(basename "${packages[0]}")
if [[ "$tag" != chart-v* || "$archive" != "entityfacts-ng-${tag#chart-v}.tgz" ]]; then
  echo "Tag $tag does not match packaged chart $archive" >&2
  exit 1
fi

if [[ -f "$store/$archive" ]]; then
  # Helm records file timestamps in the tar. Compare the unpacked content on retries.
  mkdir "$scratch/published" "$scratch/proposed"
  tar -xzf "$store/$archive" -C "$scratch/published"
  tar -xzf "$scratch/$archive" -C "$scratch/proposed"
  if ! diff -qr -- "$scratch/published" "$scratch/proposed"; then
    echo "Published content for $tag differs. Increment the chart version." >&2
    exit 1
  fi
else
  cp -- "$scratch/$archive" "$store/$archive"
  helm repo index "$store" --url https://mbuechner.github.io/entityfacts-ng/
fi
