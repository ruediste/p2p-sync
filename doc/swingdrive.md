# SwingDrive development server

SwingDrive is a small HTTP server, built on the JDK `HttpServer`, that exposes
the live Swing UI for inspection and automation. It is a development tool for
driving the desktop application similarly to Playwright: read the component
tree, find components by role and text, then send clicks, text, selections, and
key events directly to them, and answer dialogs.

SwingDrive binds to the loopback interface only and is intended for local
development and end-to-end checks. It is not an authentication boundary.

## Starting

Run Maven commands below from the repository root.

Options may appear before or after the positional arguments:

```bash
mvn test-compile exec:java \
  -Dexec.args="--no-network --drive 9222 /absolute/path/device.db"
```

Set `MAVEN_OPTS=--enable-native-access=ALL-UNNAMED` to avoid a warning when mounting the
shared folders.

- `--no-network` does not connect to other devices.
- `--drive PORT` or `--drive=PORT` starts SwingDrive on `PORT`.
- `--drive` without a port uses `9222`.
- `--drive-port PORT` is equivalent to `--drive PORT`.
- Port `0` asks the operating system for a random free port; the startup line
  prints the actual URL:
  `SwingDrive: http://127.0.0.1:9222/`.

The window appears as usual. Requests made before the window exists return
`503` with an error body.

## UI model

`GET /ui` returns `{"windows":[...]}` with the component tree of each open window. The
first one is the application window, followed by the open dialogs and popups. Each device
contains:

- `id`: stable path for the current tree, such as `0/0/1/2`. The first number is the
  index of the window
- `role`: normalized Swing role (`button`, `textbox`, `textarea`, `password`,
  `label`, `list`, `table`, `combobox`, `tabbedpane`, `checkbox`, `radio`,
  `window`, `dialog`, `panel`, ...)
- `class`: Java class name
- `name`: `Component.getName()` when set
- `text`: label, button text, field content, window title, and similar values
- `visible`, `showing`, `enabled`, `bounds`
- entity state where applicable: `selected`, `editable`,
  `itemCount`, `items`, `selectedIndex`, `selectedText`, `rowCount`,
  `columns`, `rows`, `tabs`
- `children`, recursively

Password fields are reported like other text components: their current text is
included and can be set through `/ui/type`. This is why SwingDrive must stay
bound to the loopback interface and should only be enabled during development.

Many components have a name for convenient selectors, for example:

| Name                                             | Component                           |
| ------------------------------------------------ | ----------------------------------- |
| `nav-messages`, `nav-contacts`, ...              | navigation buttons                  |
| `status`                                         | status bar label                    |
| `conversations`                                  | list of the conversations           |
| `newMessage`, `recipients`                       | choosing a person for a new message, by selecting it and pressing Enter |
| `recipients-search`, `contactList-search`, `invitees-search` | search field above a list of people |
| `messageText`, `messageStatus`                   | each message of the conversation    |
| `composeText`, `sendMessage`                     | form for writing a message          |
| `statusHint`, `statusAction`                     | what the user should know or do     |
| `nextSteps`, `nextSteps-addDevice`, `nextSteps-hide` | suggestions on the messages page |
| `devicesSummary`, `myDevice-0`                   | "My devices"                        |
| `syncOverview`, `devicesSyncNow`                 | current status of the synchronization |
| `devicesWarnings`                                | devices which have been missing something for too long |
| `reception-N`, `missingChangesWarning-N`         | what each device of the profile has received, and when to warn |
| `devicesDetails`                                 | opens the details of the profiles   |
| `addDevice`, `waitingDevice-0`, `shownPin`       | adding another device               |
| `acceptTerms`                                    | accepting the terms of use, required on the first start |
| `setup-useExisting`, `pin`, `enterPin`           | using the profile of another device |

`GET /state` is a compact summary: title and size of the application window, the
text of the status bar, and the open dialogs.

## Dialogs

Each entry of `dialogs` in `GET /state` describes how the dialog can be answered:

```json
{
  "id": "1",
  "title": "Delete draft",
  "modal": true,
  "type": "message",
  "message": "Delete this draft?",
  "buttons": ["OK", "Cancel"]
}
```

The `type` is `message`, `input` (with a text field), `openFile`, `saveFile` or `other`.

While a modal dialog is open, **actions only find components of this dialog**, as the user
cannot use the other windows either. Queries, screenshots and `/ui/wait` still find the
components of all windows.

An action returns as soon as it is completed or has opened a modal dialog. In the latter
case, the response contains the description of the dialog in the field `dialog`. The
application can therefore open dialogs directly in event listeners.

```bash
# returns the confirmation dialog
curl -s -X POST http://127.0.0.1:9222/ui/click -d '{"selector":{"name":"deleteDraft"}}'
curl -s -X POST http://127.0.0.1:9222/ui/click -d '{"selector":{"exactText":"OK"}}'
```

A file dialog is answered using `/ui/choose-file` with a `path`, or with `paths` if several
files can be selected:

```bash
curl -s -X POST http://127.0.0.1:9222/ui/click -d '{"selector":{"name":"attachFiles"}}'
curl -s -X POST http://127.0.0.1:9222/ui/choose-file -d '{"paths":["/tmp/a.txt","/tmp/b.txt"]}'
```

## Selectors

Selectors are JSON objects (or query parameters) with these optional fields:

| Field        | Meaning                                                                                   |
| ------------ | ----------------------------------------------------------------------------------------- |
| `id`         | exact component path from `/ui`, for example `0/0/1`                                      |
| `role`       | normalized role name; class names such as `JButton` also work                             |
| `name`       | exact `Component.getName()`                                                               |
| `text`       | case-insensitive substring of the component text                                          |
| `exactText`  | case-sensitive exact component text                                                       |
| `showing`    | `true` to only match components which are shown on the screen, `false` for the others     |
| `matchIndex` | 0-based match when several components match (inside a JSON `selector` object use `index`) |

Selectors are evaluated against the whole tree. Actions require a unique,
enabled, visible component (and a showing component once the window is showing).
If a selector matches several actionable components, those supporting the action are
preferred, for example buttons for `/ui/click`. If there are still several, the response is
`409` with the candidate paths; add `matchIndex` or make the selector more specific. Hidden
CardLayout pages are still part of the tree, so prefer role plus text/name over
raw paths when the window changes.

## Endpoints

### Inspection

```bash
curl -s http://127.0.0.1:9222/state
curl -s http://127.0.0.1:9222/ui
curl -s 'http://127.0.0.1:9222/ui/query?role=button&text=Sync%20now'
curl -s 'http://127.0.0.1:9222/ui/query?name=profiles'
```

`/ui/query` accepts the selector fields as query parameters and returns
`{"count":..., "matches":[...]}`.

### Screenshots

`GET /screenshot` renders the application window to PNG. Add any selector field
to capture one component instead:

```bash
curl -s http://127.0.0.1:9222/screenshot -o window.png
curl -s 'http://127.0.0.1:9222/screenshot?name=profiles' -o profiles.png
curl -s 'http://127.0.0.1:9222/screenshot?role=button&text=Sync%20now' -o sync.png
```

Screenshots are rendered on the Swing event thread with `printAll`, so they work
for the live window and for components that are not currently shown (as long as
they have a size). A selector that matches several components returns `409`;
add `matchIndex` to choose one. If the selected component has no drawable size,
the server returns `422`.

### Interaction

Events are dispatched on the Swing event thread, directly to the selected
component. No synthetic OS mouse movement is required.

Click a button:

```bash
curl -s -X POST http://127.0.0.1:9222/ui/click \
  -H 'Content-Type: application/json' \
  -d '{"selector":{"role":"button","text":"Sync now"}}'
```

Type into a text field, a text area or an editable combo box. `clear` defaults to `true`; `submit`
fires the field's action (Enter) and defaults to `false`:

```bash
curl -s -X POST http://127.0.0.1:9222/ui/type \
  -H 'Content-Type: application/json' \
  -d '{"selector":{"role":"textbox"},"value":"Ada","clear":true,"submit":true}'
```

Select a list, combo box, table row, or tab by zero-based item index or by the
rendered item text:

```bash
curl -s -X POST http://127.0.0.1:9222/ui/select \
  -H 'Content-Type: application/json' \
  -d '{"selector":{"name":"profiles"},"value":"alice"}'

curl -s -X POST http://127.0.0.1:9222/ui/select \
  -H 'Content-Type: application/json' \
  -d '{"selector":{"name":"workspace-sections"},"selectIndex":1}'
```

Send a key event to a selected component or to the current focus owner. Key
names follow `java.awt.event.KeyEvent` constants (`ENTER`, `TAB`, `ESCAPE`,
`DOWN`, `A`, ...); modifiers are comma/space separated (`CTRL`, `SHIFT`,
`ALT`, `META`, `ALT_GRAPH`):

```bash
curl -s -X POST http://127.0.0.1:9222/ui/key \
  -H 'Content-Type: application/json' \
  -d '{"key":"ENTER"}'
```

Every interaction returns a small JSON result such as:

```json
{
  "ok": true,
  "id": "0/1/2",
  "role": "button",
  "class": "javax.swing.JButton",
  "text": "Sync now",
  "matched": 1
}
```

Query parameters work as a fallback for selector-only requests, for example
`/ui/click?role=button&text=Sync%20now`; action values such as `value`,
`clear`, `submit`, and `selectIndex` can also be supplied as query parameters.
Form-encoded POST bodies are accepted as well.

### Waiting

`POST /ui/wait` waits until the components matching a selector fulfill a `condition`:

- `showing` (default): at least one of them is shown
- `enabled`: at least one of them is shown and enabled
- `gone`: none of them is shown

With `containsText`, only components containing this text are considered (ignoring the case).
For a list, an item has to contain it. If the condition is not fulfilled after
`timeoutMillis` (default 5000), the response is `408` with the actual texts of the
components.

```bash
curl -s -X POST http://127.0.0.1:9222/ui/wait \
  -d '{"selector":{"name":"messageList"},"containsText":"hello"}'
curl -s -X POST http://127.0.0.1:9222/ui/wait \
  -d '{"selector":{"name":"composeDetail"},"condition":"gone","timeoutMillis":1000}'
```

### Saving

`POST /save` saves unsaved input of the shown page immediately, such as the draft in the
form for writing a message. The form stays open. Without it, drafts are saved every 30
seconds. The interval can be changed using the system property
`p2psync.draftSaveIntervalMillis`.

## Typical end-to-end flow

```bash
# Write a message to oneself
curl -s -X POST http://127.0.0.1:9222/ui/click -d '{"selector":{"name":"nav-messages"}}'
curl -s -X POST http://127.0.0.1:9222/ui/click -d '{"selector":{"name":"newMessage"}}'
curl -s -X POST http://127.0.0.1:9222/ui/select -d '{"selector":{"name":"recipients"},"value":"Myself"}'
curl -s -X POST http://127.0.0.1:9222/ui/key -d '{"selector":{"name":"recipients"},"key":"ENTER"}'
curl -s -X POST http://127.0.0.1:9222/ui/type -d '{"selector":{"name":"composeText"},"value":"hello"}'
curl -s -X POST http://127.0.0.1:9222/ui/click -d '{"selector":{"name":"sendMessage"}}'

# Check the result
curl -s -X POST http://127.0.0.1:9222/ui/wait -d '{"selector":{"name":"status"},"containsText":"delivered"}'
curl -s http://127.0.0.1:9222/state
```

## UI Tests

JUnit tests use `SwingDriveClient`, see `DraftsUiIT` for an example. The test starts the
application with a temporary database and a random port. UI tests are integration tests and
are skipped if there is no display. As the windows appear on the screen, it is best to use a
virtual display:

```bash
xvfb-run -a mvn test -Pit
```

# Missing Features

If you find any missing features, feel free to improve and extend the server.
