{{- /*
SPDX-License-Identifier: Apache-2.0
Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
Project development assisted by OpenAI Codex (GPT-6).
*/ -}}

{{- /* Kubernetes quantities can reach this template as strings or numbers.
       Compare cores (or ratios) numerically: e.g. 1500m, 1.5 and 15e-1. */ -}}
{{- define "entityfacts-ng.cpuNumber" -}}
{{- $quantity := toString . -}}
{{- $unit := regexFind "[a-zA-Z]+$" $quantity -}}
{{- $scale := dict "" 1 "n" 1e-9 "u" 1e-6 "m" 1e-3 "k" 1e3 "M" 1e6 "G" 1e9 "T" 1e12 "P" 1e15 "E" 1e18
                   "Ki" 1024 "Mi" 1048576 "Gi" 1073741824 "Ti" 1099511627776 "Pi" 1125899906842624 "Ei" 1152921504606846976 -}}
{{- $number := trimSuffix $unit $quantity -}}
{{- if not (and (hasKey $scale $unit) (regexMatch "^[+]?([0-9]+([.][0-9]*)?|[.][0-9]+)([eE][+-]?[0-9]+)?$" $number)) -}}
  {{- fail (printf "Invalid CPU quantity %q in build resources or LimitRange" $quantity) -}}
{{- end -}}
{{- mulf (float64 $number) (get $scale $unit) -}}
{{- end -}}

{{- /* Resolve CPU only for BuildConfigs. Fixed per-build limits require no policy lookup. */ -}}
{{- define "entityfacts-ng.buildResources" -}}
{{- $resources := deepCopy .resources -}}
{{- $requests := get $resources "requests" | default dict -}}
{{- $limits := get $resources "limits" | default dict -}}
{{- if eq (toString (dig "cpu" "auto" $limits)) "auto" -}}
  {{- $minRequest := 0.0 -}}
  {{- $maximum := -1.0 -}}
  {{- $ratio := -1.0 -}}
  {{- $fallback := 1.0 -}}
  {{- $ranges := lookup "v1" "LimitRange" .namespace "" -}}
  {{- range $range := $ranges.items -}}
    {{- range $rule := $range.spec.limits -}}
      {{- if has $rule.type (list "Container" "Pod") -}}
        {{- with dig "min" "cpu" nil $rule -}}
          {{- $minRequest = maxf $minRequest (include "entityfacts-ng.cpuNumber" .) -}}
        {{- end -}}
        {{- with dig "max" "cpu" nil $rule -}}
          {{- $value := include "entityfacts-ng.cpuNumber" . | float64 -}}
          {{- $maximum = ternary $value (minf $maximum $value) (lt $maximum 0.0) -}}
        {{- end -}}
        {{- with dig "maxLimitRequestRatio" "cpu" nil $rule -}}
          {{- $value := include "entityfacts-ng.cpuNumber" . | float64 -}}
          {{- $ratio = ternary $value (minf $ratio $value) (lt $ratio 0.0) -}}
        {{- end -}}
        {{- if eq $rule.type "Container" -}}
          {{- with dig "default" "cpu" nil $rule -}}
            {{- $fallback = maxf $fallback (include "entityfacts-ng.cpuNumber" .) -}}
          {{- end -}}
        {{- end -}}
      {{- end -}}
    {{- end -}}
  {{- end -}}
  {{- /* Round requests up and ceilings down to whole millicores before applying the ratio. */ -}}
  {{- $requestedCores := include "entityfacts-ng.cpuNumber" (dig "cpu" "100m" $requests) -}}
  {{- $minRequest = ceil (mulf $minRequest 1000) -}}
  {{- $request := maxf $minRequest (ceil (mulf $requestedCores 1000)) -}}
  {{- if ge $maximum 0.0 -}}
    {{- $maximum = floor (mulf $maximum 1000) -}}
    {{- if lt $maximum $minRequest -}}{{ fail "Build CPU LimitRanges have conflicting minimum and maximum values" }}{{- end -}}
    {{- $request = minf $request $maximum -}}
  {{- end -}}
  {{- if ge $ratio 0.0 -}}
    {{- if lt $ratio 1.0 -}}{{ fail "Build CPU maxLimitRequestRatio must allow a limit at least as large as the request" }}{{- end -}}
    {{- if ge $maximum 0.0 -}}
      {{- /* Reserve only what the project requires to use its hard maximum. */ -}}
      {{- $request = maxf $request (ceil (divf $maximum $ratio)) -}}
    {{- else -}}
      {{- $maximum = floor (mulf $request $ratio) -}}
    {{- end -}}
  {{- end -}}
  {{- $limit := ternary (maxf $request (floor (mulf $fallback 1000))) $maximum (lt $maximum 0.0) -}}
  {{- if or (lt $limit 1.0) (lt $limit $request) -}}
    {{- fail "The build CPU request and LimitRange cannot produce a positive CPU limit at least as large as the request" -}}
  {{- end -}}
  {{- $_ := set $requests "cpu" (printf "%.0fm" $request) -}}
  {{- $_ = set $limits "cpu" (printf "%.0fm" $limit) -}}
  {{- $_ = set $resources "requests" $requests -}}
  {{- $_ = set $resources "limits" $limits -}}
{{- end -}}
{{- toYaml $resources -}}
{{- end -}}
