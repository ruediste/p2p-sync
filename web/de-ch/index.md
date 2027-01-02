---
# Generated from web/de-de/index.md by SwissGerman.java, do not edit
title: P2P Sync
description: Nachrichten, Fotos, Kontakte und Ordner, direkt ausgetauscht zwischen deinen Geräten und denen deiner Kontakte
permalink: /de-ch/
---
# Deine Daten, auf deinen eigenen Geräten

Nachrichten, Fotos, Kontakte und Ordner, direkt ausgetauscht zwischen deinen Geräten und denen deiner Kontakte. Ohne Server, ohne Konto, ohne Werbung und ohne Tracking.
{: .lead}

<div class="screenshots">
  <figure>
    <img src="{{ '/assets/message.png' | relative_url }}" width="720" height="1000" alt="Eine erhaltene Nachricht mit einer angehängten Datei">
    <figcaption>Nachrichten mit Dateien</figcaption>
  </figure>
  <figure>
    <img src="{{ '/assets/contacts.png' | relative_url }}" width="720" height="1000" alt="Die Liste der Kontakte">
    <figcaption>Kontakte</figcaption>
  </figure>
  <figure>
    <img src="{{ '/assets/folder.png' | relative_url }}" width="720" height="1000" alt="Die Dateien eines Ordners">
    <figcaption>Geteilte Ordner</figcaption>
  </figure>
</div>

## Was die App kann

- **Nachrichten** mit Dateien jeder Grösse. Sie werden zugestellt, sobald ein Gerät der anderen Person gefunden wird.
- **Kontakte**, die auf allen deinen Geräten gleich sind.
- **Fotos** auf deinem Handy werden auf deinen anderen Geräten gesichert, und du kannst sie in Alben mit deinen Kontakten teilen. Auf Wunsch werden sie in [kleineren Dateien](#kleinere-fotos) gespeichert.
- **Geteilte Ordner:** Du bestimmst, wer die Dateien ansehen, bearbeiten oder weitere Personen einladen kann. Andere Apps können die Dateien öffnen.
- **Funktioniert offline.** Änderungen werden zusammengeführt, sobald sich die Geräte wieder erreichen.
- **Verschlüsselt.** Alle Verbindungen zwischen den Geräten sind verschlüsselt und authentifiziert.

## Kleinere Fotos

Deine Fotos können rund 45&nbsp;% weniger Platz brauchen, normalerweise ohne sichtbaren Unterschied. Die App bestimmt für jedes Foto einzeln, wie stark es komprimiert wird, und vergleicht das Ergebnis mit dem Original. Die Auflösung bleibt erhalten. Du kannst deine Fotos auch unverändert speichern.

[Vergleiche die Fotos selbst]({{ '/de-ch/photos' | relative_url }}){: .button}

## Das solltest du wissen

**Die Geräte müssen im gleichen Netzwerk sein**, zum Beispiel im WLAN zu Hause. Über das Internet oder mobile Daten erreichen sie sich nicht.
{: .note}

- **Du bist für deine Daten verantwortlich.** Niemand sonst hat eine Kopie. Wenn du nur ein einziges Gerät verwendest und es kaputtgeht, ist alles verloren. Richte deshalb ein zweites ein.
- **Niemand kann deinen Zugang wiederherstellen.** Dein Profil gehört zu einem Schlüssel, der nur auf deinen Geräten existiert.

## Download

Bisher ist noch keine Version erschienen. Sobald es eine gibt, findest du hier die Links.

### Android

Geplant für F-Droid, Google Play und als Download von [GitHub](https://github.com/ruediste/p2p-sync/releases). Die App benötigt Android 14.

Du kannst [die App schon jetzt selbst erstellen](https://github.com/ruediste/p2p-sync/blob/main/doc/android.md#building) (Anleitung auf Englisch).

### Computer

Die Anwendung für Computer wird aus dem Quellcode gestartet. Dazu brauchst du Git, Java 25 und Maven:

```bash
git clone https://github.com/ruediste/p2p-sync.git
cd p2p-sync
mvn test-compile exec:java
```

Unter Linux können die Ordner auch eingebunden werden, sodass alle Programme die Dateien verwenden können. Mehr dazu steht in der [Anleitung](https://github.com/ruediste/p2p-sync#desktop-application) (auf Englisch).

## Kontakt

Hast du eine Frage, oder funktioniert etwas nicht? Erstelle ein [Issue auf GitHub](https://github.com/ruediste/p2p-sync/issues), gerne auch auf Deutsch. Issues sind öffentlich, schreibe also keine persönlichen Daten hinein.

P2P Sync wird von Ruedi Steinmann entwickelt. Es ist freie Software unter der [Apache License 2.0](https://github.com/ruediste/p2p-sync/blob/main/LICENSE.txt).
