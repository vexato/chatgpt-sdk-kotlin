# Orbit · SDK Kotlin pour Sign in with ChatGPT

[English](README.md) · [Faisabilité](docs/FEASIBILITY.md) · [Sécurité](docs/SECURITY.md)

Bibliothèque Android indépendante. OpenAI n’est ni affilié au projet, ni son éditeur,
ni son mainteneur. **Version de développement 0.1.0-SNAPSHOT disponible en local.**
Les coordonnées Maven proposées ne sont pas annoncées comme réservées ou publiées.

## Deux modes à distinguer

- **Offline demo**, activé au démarrage, produit un écho ou compte les mots sur l’appareil.
  Il ne nécessite ni compte ni accès réseau. Il permet de tester le flux et son annulation.
- **Experimental** ouvre le navigateur et applique le protocole public pour projets locaux
  éligibles. Sur un OPPO Find X9 Ultra sous Android 17, la connexion, la restauration
  de session, la liste des modèles et une réponse courte ont fonctionné avec un compte réel.
  La compatibilité avec les autres appareils reste à vérifier. Aucune clé API ne prend le relais.

La [connexion mobile](https://developers.openai.com/siwc/native-mobile) par lien HTTPS
vérifié exige un client enregistré. Cette variante n’est pas incluse. Le
[parcours open source](https://developers.openai.com/siwc/token-sharing-open-source)
utilise une adresse locale et des permissions distinctes. Les utilisateurs Plus ou Pro
éligibles peuvent consentir à l’utilisation du forfait ou de crédits. Aucun modèle et
aucun quota ne sont garantis. Consultez les [conditions](https://openai.com/policies/sign-in-with-chatgpt-terms/).

## Compiler et installer

Android 8.0 minimum (API 26), SDK 36, Build Tools 36.0.0, JDK 21. Le wrapper fournit
Gradle 8.14.3. Le projet utilise Kotlin 2.3.21 et AGP 8.13.2. Définissez `JAVA_HOME` et
`ANDROID_HOME` puis, à la racine du dépôt sous Windows, exécutez

```powershell
.\gradlew.bat :sample:assembleDebug :sdk:assembleRelease :sdk:publishToMavenLocal
adb install -r sample\build\outputs\apk\debug\sample-debug.apk
```

Dans `dependencyResolutionManagement.repositories` du projet consommateur, ajoutez
`mavenLocal { content { includeModule("io.github.vexato", "chatgpt-sdk-kotlin") } }`
en gardant `google()` et `mavenCentral()`. Dans les dépendances du module Android, ajoutez
`implementation("io.github.vexato:chatgpt-sdk-kotlin:0.1.0-SNAPSHOT")`. Maven Local
transmet les dépendances de l’AAR. Compose est facultatif pour l’application hôte.

## Premier essai avec l’API publique

Dans une coroutine lancée depuis une activité après une action de l’utilisateur, importez
`io.github.vexato.chatgpt.*` puis utilisez le client de démonstration.

```kotlin
val client = ChatGPTClient.demo()
client.auth.signIn(activity)
val model = client.models.list().first()
val answer = client.responses.create(model.id, "Bonjour").text
```

Pour une autre requête en streaming, collectez le flux une seule fois.

```kotlin
client.responses.stream(model.id, "Bonjour").collect { event ->
    when (event) {
        is ResponseEvent.TextDelta -> append(event.text)
        ResponseEvent.Completed -> Unit
    }
}
```

Ici `append` est la fonction d’affichage de l’application. Annulez la coroutine pour
interrompre le flux. Traitez `ChatGPTException` selon `kind.recovery`, `status` et
`retryAfterSeconds`. Une interruption peut survenir après consommation du forfait.

## Essai réel sous conditions

Après vérification de l’éligibilité de votre application, information de l’utilisateur
et consentement, créez un seul client avec
`ChatGPTClient.create(applicationContext, ChatGPTConfig("Nom réel de l’application"))`.
Appelez `auth.restore()`, observez `auth.state` et proposez `auth.accounts()`. Lancez
`auth.signIn(activity, account)` pour une connexion enregistrée ou omettez `account`
pour une nouvelle inscription. Vérifiez `session.planEnabled` avant de demander les modèles.
Dès que « Callback received » apparaît, fermez l’onglet et revenez dans l’activité
qui a lancé la connexion. Le SDK attend au maximum 60 secondes après le retour local
avant d’abandonner. Sur certains appareils Android bloque le réseau de l’application
en arrière-plan. En cas d’échec, relevez uniquement l’étape et la catégorie affichées.
Affichez [Gérer l’utilisation](https://chatgpt.com/settings/usage) près de la saisie.

La clé Android Keystore protège le stockage local chiffré, exclu des sauvegardes.
`auth.signOut()` retire les jetons et conserve les inscriptions. Si le résultat vaut
`false`, indiquez que la révocation distante reste à vérifier. `auth.forgetAll()` efface
les inscriptions locales après déconnexion. Fermez le client avec `close()`.

## Vérification et suite

Consultez [les tests sur appareil](docs/TESTING.md), [l’architecture](docs/ARCHITECTURE.md),
[les consignes de contribution](CONTRIBUTING.md) et [la préparation des versions](docs/RELEASE.md).
Les prochaines étapes sont la confirmation du parcours Android, les essais sur d’autres appareils et
la vérification du nom avant diffusion. Le code original est sous [Apache 2.0](LICENSE).
Les droits liés au service et à la marque restent distincts.
