# German for Switzerland (de-CH)

Swiss Standard German, not dialect. The words and the style are those of [German](de-DE.md), with the differences listed here.

## Generating the Texts

The texts are generated from those for Germany. Never edit them, but the version for Germany. After changing it or the words below, run this in the root of the repository. It only requires Java:

```bash
java i18n/src/main/java/com/github/ruediste/p2psync/i18n/SwissGerman.java
```

Commit the generated files together with the others. `SwissGermanTest` in the module `i18n` fails if one of them is outdated, or still exists although the version for Germany was deleted.

| | Written by hand | Generated |
| --- | --- | --- |
| Web page | `web/de-de/*.md` | `web/de-ch/*.md` |
| Texts of its layout | `web/_data/i18n/de-DE.yml` | `web/_data/i18n/de-CH.yml` |
| Android | `android/app/src/main/res/values-de/*.xml` | `…/values-de-rCH/*.xml` |
| Java, in `src/main/resources` of `core` and `desktop` | `…_de.properties` | `…_de_CH.properties` |

New files are found by their names. They have to be stored as UTF-8. The store texts are not generated, see [Store Texts](../../android-release.md#store-texts-and-images).

What the script does:

- `ß` becomes `ss`, `„…“` becomes `«…»`, `‚…‘` becomes `‹…›`, and the [words](#words) are replaced.
- On the web page, links to pages in `/de-de` lead to those in `/de-ch`.
- **Not changed:** code in backticks, addresses, comments, `<script>`, HTML tags except for attributes with text such as `alt` and `title`, Liquid expressions, and the keys of bundles and resources.
- **Refused**, with the file and the line: other quotation marks or unpaired ones, and characters written as an escape, such as `\u00df` or `&szlig;`, as they would be missed.

Proper names with `ß` are converted too. There are none so far.

## Words

The script reads this table. It replaces whole words, in exactly this form and also at the beginning of a sentence. List each inflected form which is used. The gender and the case of the sentence have to remain correct, so prefer a wording which suits both countries.

| de-DE | de-CH |
| --- | --- |
| innerhalb von | innert |

## Differences in the Style

- **Quotation marks:** «…» without spaces, and ‹…› within them.
- **`ß` does not exist**, also not in names of pages or buttons.
- **Formats:** 1'240 and 7.6, formatted by the apps. Dates and times are the same as in Germany.

The same in both versions on purpose: _Handy_ instead of "Natel", and _E-Mail_, which is used without an article, as this differs ("die" in Germany, often "das" in Switzerland).
