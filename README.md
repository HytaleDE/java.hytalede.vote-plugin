# HytaleDE Vote

Mit `/vote` stimmen Spieler im Spiel für ihren Server auf der [HytaleDE-Serverliste](https://hytalecommunity.de/) ab.
Sie können tägliche Belohnungen abholen, Meilensteine erreichen und die Rangliste öffnen.

**[HytaleDE Vote 0.3.0 herunterladen](https://github.com/HytaleDE/java.hytalede.vote-plugin/releases/download/v0.3.0/hytalede-vote-0.3.0.jar)**

Version **0.3.0** unterstützt Hytale **0.8.3**. Das Manifest erlaubt weitere Patches der Reihe 0.8 ab 0.8.3.
Vorabversionen und Hytale 0.9 sind ausgeschlossen.

## Plugin bauen

Verwende ein JDK ab Version 25 und Maven 3.9 oder neuer.
Führe im Projektverzeichnis diesen Befehl aus.

```sh
mvn clean verify
```

Maven lädt die Server-API aus dem Hytale-Repository. Die Datei `target/hytalede-vote-0.3.0.jar` enthält das Plugin, die Benutzeroberfläche und Jackson.

## Server einrichten

Du brauchst einen Eintrag in der HytaleDE-Serverliste und ein API-Token für diesen Server.

1. Stoppe den Server. Kopiere `hytalede-vote-0.3.0.jar` in den Ordner `mods`. Entferne ältere Versionen der Plugin-JAR.
2. Starte den Server einmal und stoppe ihn wieder. Das Plugin erstellt fehlende Dateien in `mods/HytaleDE_Vote/`.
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
| `streakEnabled` | `true` | Version 0.3.0 liest den Wert ein, wertet ihn aber noch nicht aus. |

Beim Beitritt fragt das Plugin den Abstimmungsstatus auch dann ab, wenn das Menü deaktiviert ist.
Es übermittelt dabei die Spieler-UUID, den Spielernamen und die Serverkennung an die konfigurierte API.
Die Standardadresse ist `https://api.hytl.de/api/v1/`.
