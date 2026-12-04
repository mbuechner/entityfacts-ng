{{- /*
SPDX-License-Identifier: Apache-2.0
Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
Project development assisted by OpenAI Codex (GPT-6).
*/ -}}
{{- define "entityfacts-ng.labels" -}}
app.kubernetes.io/name: entityfacts-ng
app.kubernetes.io/instance: {{ .Release.Name | quote }}
{{- end -}}

{{- /* An installed Deployment's selector is immutable. Service and pods must match it. */ -}}
{{- define "entityfacts-ng.selectorLabels" -}}
{{- $deployment := lookup "apps/v1" "Deployment" .Release.Namespace (printf "ef-%s" .Release.Name) -}}
{{- with dig "spec" "selector" "matchLabels" (dict) $deployment -}}
{{ toYaml . }}
{{- else -}}
{{ include "entityfacts-ng.labels" . }}
{{- end -}}
{{- end -}}

{{- define "entityfacts-ng.dumpClaim" -}}
{{- default (printf "ef-%s-dumps" .Release.Name) .Values.refresh.storage.dumps.existingClaim -}}
{{- end -}}

{{- define "entityfacts-ng.runnerSource" -}}
{{- $build := .Values.refresh.runnerBuild | default dict -}}
{{- default (first .Chart.Sources) $build.gitURI -}}
{{- end -}}

{{- define "entityfacts-ng.runnerRevision" -}}
{{- default (printf "v%s" .Chart.AppVersion) (index (.Chart.Annotations | default dict) "mbuechner.github.io/source-revision") -}}
{{- end -}}

{{- define "entityfacts-ng.runnerTag" -}}
{{- $source := include "entityfacts-ng.runnerSource" . -}}
{{- $revision := include "entityfacts-ng.runnerRevision" . -}}
{{- printf "ef-%s:runner-%s-%s" .Release.Name .Chart.AppVersion (printf "%s\n%s" $source $revision | sha256sum | trunc 16) -}}
{{- end -}}

{{- define "entityfacts-ng.runnerImage" -}}
{{- if .Values.refresh.image -}}
{{- .Values.refresh.image -}}
{{- else -}}
{{- printf "image-registry.openshift-image-registry.svc:5000/%s/%s" .Release.Namespace (include "entityfacts-ng.runnerTag" .) -}}
{{- end -}}
{{- end -}}
