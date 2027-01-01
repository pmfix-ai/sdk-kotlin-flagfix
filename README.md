# Eloko pour Kotlin

Client Kotlin des **feature flags** et de l’**analytics** Eloko, pour la JVM et Android. Le transport est `HttpURLConnection`, donc il tourne là où `java.net.http` n’existe pas.

Coordonnées Maven : `sn.pmfix:eloko-sdk-kotlin:0.1.0`. JVM 17.

Ne pas mettre ce JAR et `eloko-sdk` (Java) sur le même classpath : même rôle, deux implémentations.

Sur un téléphone, brancher [sdk-android-eloko](https://github.com/pmfix-ai/sdk-android-flagfix) : il ajoute le disque, le réseau et le cycle de vie. Le client serveur JVM Java est [sdk-java-eloko](https://github.com/pmfix-ai/sdk-java-flagfix).

## Installer

```bash
git clone https://github.com/pmfix-ai/sdk-kotlin-flagfix.git
cd sdk-kotlin-eloko
mvn install
```

```xml
<dependency>
  <groupId>com.pmfixagency</groupId>
  <artifactId>eloko-sdk-kotlin</artifactId>
  <version>0.1.0</version>
</dependency>
```

Dépendance runtime : `org.json:json`.

```bash
mvn test
```

## Choisir la clé

| Fabrique | Clé | Évaluation |
| --- | --- | --- |
| `ElokoClient.server(serverKey, apiHost)` | server | `POST /api/v1/runtime/evaluate-all` |
| `ElokoClient.client(clientKey, apiHost)` | client | `POST /api/v1/runtime/evaluate-public` |

En-tête : `X-Eloko-Sdk-Key`. `apiHost` et la clé sont obligatoires. Le port `18080` envoie l’ingest vers `18081`.

## Démarrage

```kotlin
val client = ElokoClient.client(
    "ff_development_client-sdk.xxxx",
    "https://api.eloko.app",
)
client.start()
client.identify("user_123", mapOf("plan" to "pro"))
if (client.hasFeature("new_checkout")) {
    client.track("checkout_started", mapOf("productId" to "p1"))
}
val view = client.getExperimentFlag("checkout_color")
client.flush()
client.shutdown()
```

`start`, `refreshFlags`, `identify` et `flush` bloquent sur le réseau. Sur Android, ne pas les appeler sur le thread principal.

Il n’y a pas de timer dans ce client : appeler `flush()` (le plugin Android le fait au passage en arrière-plan).

## Constructeur

```kotlin
ElokoClient(
    sdkKey = serverKey,
    apiHost = "https://api.eloko.app",
    mode = "server",          // ou "client"
    ingestHost = null,
    transport = null,         // défaut : HttpURLConnection
    maxEvents = 20,
    defaultFlags = mapOf("beta_banner" to false),
    storage = FileEventStorage(File("/var/lib/eloko/session.json")),
    connectivity = ManualConnectivity(online = true),
)
```

## Flags

L’évaluation est faite par la gateway.

- `hasFeature(key, fallback)` lit `enabled`.
- `getValue(key)` retourne la valeur, ou `enabled` si la valeur est absente.
- `refreshFlags()` envoie `If-None-Match`. Un `304` garde le snapshot.
- `defaultFlags` comble les clés absentes.

`hasFeature` et `getValue` n’envoient pas d’exposition.

`identify` oublie l’ETag, revient aux flags par défaut et ignore une évaluation encore en vol pour l’ancienne identité.

## Expériences

`getExperimentFlag(key)` envoie `$exposure` seulement si `experiment.inExperiment` et `experiment.id` sont présents. Sinon `NOT_IN_EXPERIMENT`.

`trackExperimentExposure(key, details)` a la même condition.

Déduplication : `{sujet}:exp:{experimentId}` jusqu’au prochain `identify`. Propriétés : `featureKey`, `variant`, `configurationVersion`, `experimentId`, `subjectType` (défaut `USER`), `subjectKey`.

## Analytics

- `track(name, properties)`
- `identify(userId, traits)` envoie `$identify`, ou `IDENTIFY_UNCHANGED`
- l’anonyme initial est `$device:{uuid}`
- ciblage gateway : `userId` s’il existe, sinon `anonymousId`

## File, disque et connexion

Lot de 20, 256 KiB, plafond 1000 (`QUEUE_FULL`).

| Situation | Effet |
| --- | --- |
| 202 ou 2xx | retire les événements acceptés |
| 401 ou 403 | suspend jusqu’à `resume()` |
| 5xx ou erreur réseau | remet le lot en file |
| hors ligne | `flush` ne contacte pas l’ingest |
| `track` avant `start` | `NOT_STARTED` |
| nom vide | `INVALID_EVENT` |
| après `shutdown` | `SHUTTING_DOWN` |

`MemoryEventStorage` (défaut) ne survit pas au processus. `FileEventStorage` relit l’identité et la file au `start`.

`AlwaysOnline` (défaut) envoie toujours. `ManualConnectivity` et `setOnline(false)` bloquent l’envoi. `setOnline(true)` relance `flush`.

`diagnostics()` : `started`, `queueSize`, `accepted`, `exportSuspended`, `lastError`, `configurationVersion`.

## Transport

`Transport.exchange(method, url, headers, body): HttpResult`.

## Ce que cette version ne fait pas

Pas de `bindUser`, `setTraits`, `reset`, `trackExposure` (hors expérience) ni d’abonnement aux flags. Pas de timer. Pas de SSE. Le fichier ne garde pas le snapshot de flags, seulement la file et l’identité.

Le client Java couvre la surface serveur la plus large. Le plugin Android couvre le cycle de vie mobile.

## Questionnaires in-app

`ElokoSurveys` récupère les questionnaires auxquels la personne a droit (`POST /api/v1/runtime/surveys/eligible`). Le serveur applique le ciblage (segments, plateforme, échantillon) et la pression (plafond d’affichages, délai de grâce, déjà répondu ou fermé). Le SDK choisit seulement le moment : écran courant, événement `track`, délai.

```kotlin
val surveys = ElokoSurveys(client, platform = "ANDROID", locale = "fr")
surveys.start()                 // écoute les track() du client
surveys.onSurvey { prompt ->    // appelé hors du thread UI : repasser sur le thread principal
    prompt.shown()
    // ... afficher prompt.survey.questions, puis :
    prompt.submit(listOf(SurveyAnswer("q-nps", 9)), consentAccepted = true) // bloquant
    // ou prompt.dismiss()
}
surveys.refresh()               // bloquant : hors du thread UI
surveys.setScreen("Checkout")   // à chaque changement d’écran
```

Un seul questionnaire à la fois, chacun au plus une fois par session. Les réponses ne contiennent aucune donnée personnelle : seule la clé de ciblage est envoyée, et le serveur la pseudonymise.
