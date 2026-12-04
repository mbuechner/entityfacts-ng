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
