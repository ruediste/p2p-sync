# Web Page

The web page <https://ruediste.github.io/p2p-sync/> introduces the project to users, and contains the pages required by Google Play. Its sources are in [web](../web), written in Markdown and converted by Jekyll.

After a push to `main` which changes them, the workflow [web.yml](../.github/workflows/web.yml) publishes them on GitHub Pages.

## Rules

- **Permanent addresses:** `/privacy` and `/delete` are entered in the Play Console, and the app links to `/privacy` and `/terms`. Do not change them.
- **No tracking:** no cookies or analytics, which the privacy policy promises, and no fonts, images or scripts from other servers. The only script is the one of the comparison of photos, which neither stores nor sends anything. The other pages work without scripts.
- **Comparison of photos:** [photos.md](../web/photos.md) shows originals and the versions reduced to the targets 85 and 75, which are the ones offered by the apps, see [Reducing the Size](photos.md#reducing-the-size). The images in `web/assets/compare` are parts of public photos with the license CC BY-SA 4.0, stored without further loss. Name the author on the page and in `LICENSE.txt` when adding one. The part shown is the one with the lowest score at 85. If a target changes, replace the images, and the sizes in `compare.js`.
- **Privacy policy and terms of use:** [privacy.md](../web/privacy.md) and [terms.md](../web/terms.md) are the only sources of the texts. The builds include them in `core`, and `LegalTexts` converts them to plain text for the Android app and the desktop application. Only headings, lists and links are supported there, otherwise `TermsServiceTest` fails. Links have to be absolute, or point to a heading of the same page. Adjust the date in the text with each change.
- **Changed terms:** if the terms of use are changed substantially, increase `TermsService.VERSION`. Both apps then ask the user to accept them again. The accepted version is stored in the database of the device.
- **Screenshots:** only use invented data.

## Preview

```bash
docker run --rm -v $PWD/web:/web:ro -p 4000:4000 --entrypoint sh ghcr.io/actions/jekyll-build-pages:v1.0.13 \
  -c "cp -r /web /tmp/web && cd /tmp/web && BUNDLE_GEMFILE=\$GEM_HOME/Gemfile jekyll serve --host 0.0.0.0"
```

Then open <http://localhost:4000/p2p-sync/>.
