{{/*
Expand the name of the chart.
*/}}
{{- define "rover-suite.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
Create a default fully qualified app name.
*/}}
{{- define "rover-suite.fullname" -}}
{{- if .Values.fullnameOverride }}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- $name := default .Chart.Name .Values.nameOverride }}
{{- if contains $name .Release.Name }}
{{- .Release.Name | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- printf "%s-%s" .Release.Name $name | trunc 63 | trimSuffix "-" }}
{{- end }}
{{- end }}
{{- end }}

{{/*
Create chart name and version as used by the chart label.
*/}}
{{- define "rover-suite.chart" -}}
{{- printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
Common labels
*/}}
{{- define "rover-suite.labels" -}}
helm.sh/chart: {{ include "rover-suite.chart" . }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
app.kubernetes.io/part-of: rover-suite
{{- if .Chart.AppVersion }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
{{- end }}
{{- end }}

{{/*
Component selector labels
*/}}
{{- define "rover-suite.selectorLabels" -}}
app.kubernetes.io/name: {{ include "rover-suite.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end }}

{{/*
Component fullnames
*/}}
{{- define "rover-suite.gateway.fullname" -}}
{{- printf "%s-gateway" (include "rover-suite.fullname" .) | trunc 63 | trimSuffix "-" }}
{{- end }}

{{- define "rover-suite.nameserver.fullname" -}}
{{- printf "%s-nameserver" (include "rover-suite.fullname" .) | trunc 63 | trimSuffix "-" }}
{{- end }}

{{- define "rover-suite.admin.fullname" -}}
{{- printf "%s-admin" (include "rover-suite.fullname" .) | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
ServiceAccount name for Gateway
*/}}
{{- define "rover-suite.gateway.serviceAccountName" -}}
{{- printf "%s-gateway" (include "rover-suite.fullname" .) | trunc 63 | trimSuffix "-" }}
{{- end }}

{{/*
Gateway JVM options including G1GC or Generational ZGC and reusePort/workerThreads properties
*/}}
{{- define "rover-suite.gateway.javaOpts" -}}
{{- $jvm := .Values.gateway.jvm -}}
{{- $gcFlags := "-XX:+UseG1GC -XX:MaxGCPauseMillis=20" -}}
{{- if eq $jvm.gcMode "zgc-generational" -}}
{{- $gcFlags = "-XX:+UseZGC -XX:+ZGenerational" -}}
{{- else if eq $jvm.gcMode "zgc" -}}
{{- $gcFlags = "-XX:+UseZGC" -}}
{{- end -}}
{{- $opts := printf "-XX:+UseContainerSupport -Xms%s -Xmx%s -XX:MaxDirectMemorySize=%s %s -XX:+ExitOnOutOfMemoryError -Dio.netty.tryReflectionSetAccessible=true -Djava.io.tmpdir=/tmp" $jvm.xms $jvm.xmx $jvm.maxDirectMemorySize $gcFlags -}}
{{- if gt (int .Values.gateway.server.workerThreads) 0 -}}
{{- $opts = printf "%s -Drover.gateway.workerThreads=%d" $opts (int .Values.gateway.server.workerThreads) -}}
{{- end -}}
{{- if .Values.gateway.server.reusePort -}}
{{- $opts = printf "%s -Drover.gateway.reusePort=true" $opts -}}
{{- end -}}
{{- if $jvm.extraOpts -}}
{{- $opts = printf "%s %s" $opts $jvm.extraOpts -}}
{{- end -}}
{{- $opts -}}
{{- end }}

{{/*
Gateway probe scheme (HTTP or HTTPS when inbound TLS is enabled)
*/}}
{{- define "rover-suite.gateway.probeScheme" -}}
{{- if .Values.gateway.tls.enabled -}}HTTPS{{- else -}}HTTP{{- end -}}
{{- end }}
