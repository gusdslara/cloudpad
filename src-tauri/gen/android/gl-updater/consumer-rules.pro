-keep class pro.gustavolara.apps.** { *; }
# Provedor de cabeçalhos registrado por meta-data (HEADERS_PROVIDER) é criado por reflexão.
-keep class * implements pro.gustavolara.apps.AppUpdater$HeadersProvider { <init>(); }
