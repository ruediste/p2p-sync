---
# Generated from web/de-de/photos.md by SwissGerman.java, do not edit
title: Kleinere Fotos
description: Vergleiche Fotos mit den kleineren Versionen, die P2P Sync speichert
permalink: /de-ch/photos
# The texts of the comparison, see _includes/compare.html and assets/compare.js
compare:
  version: Version
  zoom: Vergrösserung
  view: Ansicht
  mode: Modus
  smaller: Kein sichtbarer Unterschied (85)
  smallest: Unterschied nur vergrössert sichtbar (75)
  side: Nebeneinander
  swap: Am gleichen Ort wechseln
  test: Raten
  labels: Namen anzeigen
  score: Wert {score}
  percent: "{number}\u00a0%"
  original: Original
  loading: Wird geladen …
  failed: Dieses Foto konnte nicht geladen werden.
  question: Welches ist das Original?
  cannotTell: Weiss nicht
  right: Richtig.
  wrong: Falsch.
  none: Du hast keinen Unterschied gesehen.
  answer: Das Original ist {letter}.
  saved: "{original} → {reduced}, {percent} kleiner."
  photo: "Foto {number} von {count}: {name}"
  tap: Tippe auf das Foto, um zu wechseln.
  results: "{version}: {right} richtig, {wrong} falsch, {none} weiss nicht"
  previous: Vorheriges Foto
  next: Nächstes Foto
  noscript: Für den Vergleich wird JavaScript benötigt. Er läuft in deinem Browser, und es wird nichts gespeichert oder gesendet.
  photos:
    f008: Häuser am Fluss
    h033: Orange Blume
    v018: Spielzeugautos
    f060: Steinboden
    v055: Schneidebrett
    f031: Gitter vor einer Mauer
---
# Siehst du den Unterschied?

P2P Sync kann deine Fotos in kleineren Dateien sichern. Ohne sichtbaren Unterschied hat dies in unserem Test mit 89 Fotos rund 45&nbsp;% des Platzes gespart. Finde selbst heraus, welches das Original ist:
{: .lead}

{% include compare.html %}

## So vergleichst du

- **Ziehe** das Foto, um beide Versionen gleichzeitig zu verschieben. Bei 100&nbsp;% entspricht ein Pixel des Fotos einem Pixel deines Bildschirms. Stelle dazu auch den Zoom des Browsers auf 100&nbsp;%.
- **Am gleichen Ort wechseln** ist die strengste Art zu vergleichen: Tippe auf das Foto oder drücke die Leertaste, und achte darauf, was sich ändert.
- **Geraten ist in der Hälfte der Fälle richtig.** Wenn du keinen Unterschied siehst, wähle «Weiss nicht».

Du siehst von jedem Foto den Ausschnitt, der bei 85 den tiefsten Wert hat, also die Stelle, an der ein Unterschied am wahrscheinlichsten ist. Die Antworten werden weder gespeichert noch gesendet.

## Die beiden Versionen

Die Zahl ist der Wert, den ein kleineres Foto überall im Bild mindestens erreichen muss. 100 wäre identisch mit dem Original.

| | Gesparter Platz | In unserem Vergleich |
| --- | --- | --- |
| **Kein sichtbarer Unterschied** (85) | rund 45&nbsp;% | Nicht sichtbar, auch nicht bei einer Vergrösserung auf 400&nbsp;% |
| **Unterschied nur vergrössert sichtbar** (75) | rund 68&nbsp;%, geschätzt | Bei 100&nbsp;% nicht sichtbar, bei 400&nbsp;% aber in den meisten Fotos |

Du kannst auch einen eigenen Wert eingeben, und die Möglichkeiten in der App mit deinen eigenen Fotos vergleichen, bevor du dich entscheidest.

## So funktioniert es

- **Jedes Foto wird einzeln komprimiert.** Ein gleichmässiger Himmel braucht eine höhere Qualität als eine Wiese. Die App komprimiert ein Foto mehrmals, vergleicht das Ergebnis mit dem Original, und verwendet dazu eine [Messmethode für sichtbare Unterschiede](https://github.com/cloudinary/ssimulacra2). Sie behält die kleinste Datei, die überall im Foto gut genug ist.
- **Die Auflösung bleibt erhalten**, ebenso das Datum, der Ort und die weiteren Angaben des Fotos.
- **Die Dateien bleiben normale JPEG-Fotos**, die jedes Programm öffnen kann.
- **Du hast die Wahl.** Vorausgewählt ist _Beste Qualität_, womit deine Fotos unverändert gespeichert werden. Du kannst die Einstellung jederzeit ändern. Sie gilt für die Fotos, die danach hinzugefügt werden.

## Das solltest du wissen

- **Wie viel gespart wird, hängt vom Foto ab.** Bei den Fotos auf dieser Seite sind es zwischen 41&nbsp;% und 72&nbsp;% bei 85, und zwischen 71&nbsp;% und 87&nbsp;% bei 75. Liessen sich weniger als 20&nbsp;% sparen, wird das Foto unverändert gespeichert. Das ist oft bei Fotos der Fall, die mit einem Messenger gesendet wurden, da sie bereits komprimiert sind.
- **Es lässt sich nicht rückgängig machen.** Wenn du das Original vom Handy entfernst, bleibt nur die kleinere Version. Wähle _Beste Qualität_, wenn du deine Fotos später bearbeiten möchtest.
- **Dies ist kein Beweis.** Nur eine Person hat 12 Fotos verglichen. Bei 85 sah sie in keinem der 17 Vergleiche einen Unterschied, bei bis zu vierfacher Vergrösserung. Bei 75 sah sie in der Originalgrösse keinen, erkannte aber 10 von 12 Fotos bei vierfacher Vergrösserung. Mit deinen Augen, deinem Bildschirm oder deinen Fotos kann das Ergebnis anders sein. Die Messungen sind im [Bericht](https://github.com/ruediste/p2p-sync/blob/main/spikes/photo-reduction/report.md) beschrieben (auf Englisch).
- HDR-Fotos, Fotos mit Bewegung und Panoramen werden nicht verkleinert, Videos ebenfalls nicht. Auf dem Computer werden Fotos zurzeit nur unter Linux verkleinert.

Bisher ist noch keine Version erschienen, siehe [Download]({{ '/de-ch/' | relative_url }}#download).

## Fotos auf dieser Seite

Öffentliche Testfotos unter der Lizenz [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/). Sie wurden zugeschnitten und für die kleineren Versionen komprimiert. Die Ergebnisse stehen unter der gleichen Lizenz.

- Häuser am Fluss, Steinboden, Gitter vor einer Mauer: [FloreView](https://lesc.dinfo.unifi.it/FloreView/) von LESC, Universität Florenz (D11_L1S4C2, D46_L5S5C2, D29_L6S1C2)
- Spielzeugautos, Schneidebrett: [VISION](https://lesc.dinfo.unifi.it/VISION/) von LESC, Universität Florenz (D08_I_natWA_0114, D31_I_natWA_0002)
- Orange Blume: [HDR+](https://hdrplusdata.org) von Google (6G7M_20150321_151956_104)
