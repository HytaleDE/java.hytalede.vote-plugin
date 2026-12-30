# HytaleDE Vote

Mit `/vote` stimmen Spieler im Spiel für ihren Server auf der [HytaleDE-Serverliste](https://hytalecommunity.de/) ab.
Sie können tägliche Belohnungen abholen, Meilensteine erreichen und die Rangliste öffnen.

Version **0.2.2** richtet sich an Hytale-Server der Reihe **0.5.x ab 0.5.2**.
Das [Manifest](src/main/resources/manifest.json) gibt `~0.5.2` vor. Der Build verwendet die Server-API `0.5.10`.

## Plugin bauen

Verwende ein JDK ab Version 25 und Maven 3.9 oder neuer.
Führe im Projektverzeichnis diesen Befehl aus.

```sh
mvn clean verify
```

Maven lädt die Server-API aus dem Hytale-Repository. Die Datei `target/hytalede-vote-0.2.2.jar` enthält das Plugin, die Benutzeroberfläche und Jackson.

## Server einrichten

Du brauchst einen Eintrag in der HytaleDE-Serverliste und ein API-Token für diesen Server.

1. Kopiere `hytalede-vote-0.2.2.jar` in den Ordner `mods` des Servers.
2. Starte den Server einmal und stoppe ihn wieder. Das Plugin erstellt `config.json` und `rewards.json` in seinem Datenverzeichnis.
3. Öffne dort `config.json`. Setze `bearerToken` auf das API-Token und `vanityUrl` auf den Teil der Serveradresse nach `/server/`.
4. Passe bei Bedarf die täglichen Belohnungen und Meilensteine in `rewards.json` an.
5. Starte den Server neu. Öffne als Spieler mit `/vote` das Menü.

Trage das Token nur im Datenverzeichnis des Servers ein. Maven packt die [Beispielkonfiguration](src/main/resources/config.json) in jede JAR.
Halte die Serverkonfiguration und die Datei `state.json` privat.

## Einstellungen

| Feld | Standardwert | Funktion |
| --- | --- | --- |
| `command` | `vote` | Legt den Befehl ohne Schrägstrich fest. |
| `joinPopupEnabled` | `true` | Öffnet das Menü bei Bedarf nach dem Beitritt. |
| `joinPopupDelaySeconds` | `4` | Legt die Wartezeit nach dem Beitritt in Sekunden fest. |
| `voteCooldownSeconds` | `86400` | Legt die Wartezeit in Sekunden fest, wenn der API-Status noch fehlt. |
| `streakEnabled` | `true` | Version 0.2.2 liest den Wert ein, wertet ihn aber noch nicht aus. |

Beim Beitritt fragt das Plugin den Abstimmungsstatus auch dann ab, wenn das Menü deaktiviert ist.
Es übermittelt dabei die Spieler-UUID, den Spielernamen und die Serverkennung an die konfigurierte API.
Die Standardadresse ist `https://api.hytl.de/api/v1/`.
