# Web Page

The web page <https://ruediste.github.io/p2p-sync/> introduces the project to users, and contains the pages required by Google Play. Its sources are in [web](../web), written in Markdown and converted by Jekyll.

After a push to `main` which changes them, the workflow [web.yml](../.github/workflows/web.yml) publishes them on GitHub Pages.

## Rules

- **Permanent addresses:** `/privacy` and `/delete` are entered in the Play Console, and the app links to `/privacy`. Do not change them. `/terms` is reserved for the terms of use ([#4](https://github.com/ruediste/p2p-sync/issues/4)).
- **No tracking:** no cookies, analytics or scripts, and no fonts or images from other servers. The privacy policy promises this.
- **Privacy policy:** [privacy.md](../web/privacy.md) is the only source of the text. The Android build converts it to plain text and includes it in the app. Only headings, lists and links are supported there, otherwise the build fails. Links have to be absolute. Adjust the date in the text with each change.
- **Screenshots:** only use invented data.

## Preview

```bash
docker run --rm -v $PWD/web:/web:ro -p 4000:4000 --entrypoint sh ghcr.io/actions/jekyll-build-pages:v1.0.13 \
  -c "cp -r /web /tmp/web && cd /tmp/web && BUNDLE_GEMFILE=\$GEM_HOME/Gemfile jekyll serve --host 0.0.0.0"
```

Then open <http://localhost:4000/p2p-sync/>.
