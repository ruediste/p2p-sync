# Web Page

The web page <https://ruediste.github.io/p2p-sync/> introduces the project to users, and contains the pages required by Google Play. Its sources are in [web](../web), written in Markdown and converted by Jekyll.

After a push to `main` which changes them, the workflow [web.yml](../.github/workflows/web.yml) publishes them on GitHub Pages.

## Languages

| Language | Pages | Addresses |
| --- | --- | --- |
| English | `web/*.md` | `/`, `/photos`, `/delete`, `/privacy`, `/terms` |
| German | `web/de-de/*.md` | `/de-de/`, `/de-de/photos` and so on |
| German for Switzerland | `web/de-ch/*.md`, [generated](ux/terminology/de-CH.md#generating-the-texts) from `web/de-de` | `/de-ch/`, `/de-ch/photos` and so on |

- **Changing a page:** change the English and the German version, following the [terminology](ux/terminology/de-DE.md). Then generate the one for Switzerland, in the root of the repository:

  ```bash
  java i18n/src/main/java/com/github/ruediste/p2psync/i18n/SwissGerman.java
  ```

  The tests in the module `i18n` (`mvn -pl i18n test`) fail if a page is missing, has other headings, lists or links than the English one, or if the version for Switzerland is outdated.
- **Layout:** there is a single one, [default.html](../web/_layouts/default.html), which takes its texts from `_data/i18n/LANGUAGE.yml`. There is one file per language, so that the one for Switzerland can be generated. `_data/languages.yml` lists the languages for the links at the top and `hreflang`. The language of a page is determined by its directory, in `_config.yml`.
- **Texts of `compare.js`:** they are in the front matter of `photos.md`. [compare.html](../web/_includes/compare.html) passes them to the script.
- **No redirect:** nobody is redirected to another language. Each page links to its other versions.
- **Links within German pages** lead to German pages: `/de-de/photos`.

## Rules

- **Permanent addresses:** `/privacy` and `/delete` are entered in the Play Console, and the app links to `/privacy` and `/terms`. Do not change them. The English pages therefore have no directory of their own.
- **No tracking:** no cookies or analytics, which the privacy policy promises, and no fonts, images or scripts from other servers. The only script is the one of the comparison of photos, which neither stores nor sends anything. The other pages work without scripts.
- **Comparison of photos:** [photos.md](../web/photos.md) shows originals and the versions reduced to the targets 85 and 75, which are the ones offered by the apps, see [Reducing the Size](photos.md#reducing-the-size). The images in `web/assets/compare` are parts of public photos with the license CC BY-SA 4.0, stored without further loss. Name the author on the page and in `LICENSE.txt` when adding one. The part shown is the one with the lowest score at 85. If a target changes, replace the images, and the sizes in `compare.js`. The names of the photos are in the front matter of each `photos.md`.
- **Privacy policy and terms of use:** [privacy.md](../web/privacy.md) and [terms.md](../web/terms.md) are the only sources of the English texts. The builds include them in `core`, and `LegalTexts` converts them to plain text for the Android app and the desktop application. Only headings, lists and links are supported there, otherwise `TermsServiceTest` fails. Links have to be absolute, or point to a heading of the same page. Adjust the date in the text with each change.
- **Binding version:** only the English privacy policy and terms of use are binding. The German ones say so at the beginning, and link to them. Change all versions together, including the date.
- **Changed terms:** if the terms of use are changed substantially, increase `TermsService.VERSION`. Both apps then ask the user to accept them again. The accepted version is stored in the database of the device.
- **Screenshots:** only use invented data. The German pages use the English ones until the apps are translated, see [#35](https://github.com/ruediste/p2p-sync/issues/35).

## Preview

```bash
docker run --rm -v $PWD/web:/web:ro -p 4000:4000 --entrypoint sh ghcr.io/actions/jekyll-build-pages:v1.0.13 \
  -c "cp -r /web /tmp/web && cd /tmp/web && BUNDLE_GEMFILE=\$GEM_HOME/Gemfile jekyll serve --host 0.0.0.0"
```

Then open <http://localhost:4000/p2p-sync/>. Without Docker, `gem install github-pages` in the same version installs Jekyll and the plugins too. Then run `jekyll serve` on a copy of `web`.
