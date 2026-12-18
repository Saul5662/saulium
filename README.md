# Saulium

A fork of [Ultimatum](https://github.com/gonzazoid/Ultimatum) (itself a port of the
WebExtensions system to Chromium on Android), targeting Chromium 159.0.8154.115.

This repository holds the **patch series and tooling**. The Chromium tree itself
lives at `~/chromium/src` on the `saulium_android_159.0.8154.115` branch — see
*Repository layout* below for why the patches are kept separately.

## Building from scratch

Ultimatum publishes no 159 branch, so patch 0001 is our port of Ultimatum's 151
work to 159, and the series applies to a stock tag:

```bash
cd ~/chromium/src
git checkout -b saulium_android_159.0.8154.115 159.0.8154.115 && gclient sync -D
git am ~/saulium/patches/0*.patch
python3 ~/saulium/tools/rebrand/rebrand.py ~/chromium/src   # see "Branding"
(cd third_party/devtools-frontend/src && git am ~/saulium/patches/devtools-0001-selectable-content.patch)
mkdir -p out/Dev && cp ~/saulium/build/args.gn out/Dev/ && gn gen out/Dev
autoninja -C out/Dev chrome_public_apk
```

Verified on 2026-12-18: the 35 patches apply to stock 159.0.8154.115 and, after
`rebrand.py`, reproduce the working branch exactly.

## What this fork changes

### Crash and correctness fixes

Every one of these is reachable by any installed extension; three took down the
browser process.

| Fix | Symptom before |
|---|---|
| `TabModel::CreateTabList()` null guard | `windows.getAll({populate:true})` segfaulted (`SIGSEGV`, fault addr `0x0`) |
| Skip invalid `SessionID` in `WindowsGetAllFunction` | negative window id tripped the renderer response validator (`NOTREACHED`) |
| `TabsUpdateFunction` returns an error instead of `CHECK(tab_list)` | `tabs.update(staleId)` aborted the browser |
| `TabsRemoveFunction::RemoveTab()` null check | `tabs.remove(staleId)` crashed on `contents->Close()` |
| `tabs.query({index:N})` loop bound | always returned `[]` (`from == tab_count`) |
| Omnibox bottom system inset | suggestion list covered the URL bar, hiding typed text |

Four of the six are the same underlying pattern: Android branches that assume
`GetTabAt(i)` and `web_contents()` are non-null, and that a tab id always
resolves. Android keeps uninflated and discarded tabs where neither holds.

### Features implemented

- **Zoom** — `getZoom`, `setZoom`, `getZoomSettings`, `setZoomSettings` and
  `tabs.onZoomChange`. All are implemented in terms of `ZoomController`, which
  Android never attached.
- **`tabs.duplicate`** — upstream implements it natively on Android since 159
  (`TabListInterface::DuplicateTab`), so our 151-era fallback was dropped.
- **`tabs.onHighlighted`** — nothing notified `OnHighlightedTabsChanged`.
- **`tabs.create({active:false})`** — honours `active` instead of always
  foregrounding.
- **`chrome.windows.get` / `update`** — restored by building the real window
  controller bridge instead of the null-returning stub.
- **Window bounds** — `windows.create` reported `0x0`.
- **Manifest V2** — kept working (see below).
- **Bounded waits** — `tabs.detectLanguage` and `windows.create` could leave an
  extension promise unsettled forever; both now always settle.

### Sign-in UI removed

Google withdrew account-based services from third-party Chromium builds on
2021-03-15, so sign-in and sync cannot work here regardless of API keys. Every
entry point ended in an unfixable failure, so they are hidden.
`SigninManagerImpl.isSigninSupported()` is the single chokepoint; the upstream
check is preserved as `isSigninSupportedByPlatform()` for easy revert. The
first-run screen kept its own copy of the check and still offered "Add account to
device" until 159; it now asks the chokepoint too.

First run also no longer says the browser "sends usage and crash data to
Google": builds that are not Google-branded turn that reporting off completely
(`MetricsServiceAccessor::IsMetricsReportingEnabled`), so the claim and its
toggle were both false.

### Manifest V2

Up to 151, upstream gated MV2 with the `kExtensionManifestV2Unsupported` and
`kExtensionManifestV2Disabled` features. Those are gone in 159: it hard-codes
`ShouldDisableLegacyExtensions()` in `extensions/browser/manifest_v2_handler.cc`
to `true`, and every MV2 extension failed with *"Cannot install extension because
it uses an unsupported manifest version."* That function is the single gate that
both install and enable consult, and the MV2 runtime is still in the tree, so it
now returns `false`.

**The commented-out `max_manifest_version_` check in `simple_feature.cc` is not
the gate** — that misleads.

`tools/mv2test` checks the real surfaces, not just that names exist: a blocking
`webRequest` listener cancelling a request, `tabs.executeScript`, a content script
messaging the persistent background page, `browserAction`. 7/7 pass on 159.

### Media codecs

`build/args.gn` sets `proprietary_codecs = true` and `ffmpeg_branding = "Chrome"`
so H.264, AAC and MP4 play — most sites serve video only in H.264. Open-source
Chromium leaves them off. `ffmpeg_branding` picks ffmpeg's codec set, not a name
shown anywhere; the build only accepts `"Chromium"` or `"Chrome"`. Checked by
actually playing an H.264/AAC file, not only by `MediaSource.isTypeSupported`.

### Branding

Every user-visible string says Saulium: about 1,500 messages and ~111k
translations. `tools/rebrand/rebrand.py` does this rather than a patch, because the
result touches ~1,300 translation files (a 92 MB patch) that would conflict on
every upgrade. Run it after `git am`, on every new version; it is idempotent.

A grit translation is keyed by a hash of its English text, so editing only the
English would silently drop every locale back to English; the script moves each
translation to its new key. It leaves alone names that are not this browser or
are required attribution: Chrome Web Store, Chrome Enterprise, Chrome Root
Store/Program, Chrome OS, Chrome Remote Desktop, `chrome://` URLs, and "the
Chromium open source project" / "The Chromium Authors".

App name, launcher icon (adaptive, round, legacy and Android 13 themed), the
first-run/About logo, the logo-with-wordmark image (upstream bakes "Chromium"
into it), the notification icon and the small in-app logos are in patch 0035.
The art is generated by `tools/icon/`. Patch 0037 stops the first-run screen
covering that logo with upstream's sign-in animation.

The About copyright line credits The Chromium Authors instead of Google LLC
(also done by `rebrand.py`).

### Gemini and AI Mode removed

Patch 0036 turns off the master switches `kGlic` (Gemini: toolbar and bottom-bar
button, menu, context menu, text selection, settings) and `kAimEnabled` (AI Mode
in the omnibox and new-tab page). It also stops the browser asking Google
whether AI Mode is available.

`build/args.gn` also sets `disable_fieldtrial_testing_config = true`. Without it,
non-official builds apply Google's test-bot experiment matrix at startup, which
force-enabled Gemini and the bottom toolbar with dozens of other experiments.

## Repository layout

```
patches/     the fork's commits as a patch series (0001 = Ultimatum ported to 159)
build/
  args.gn    GN args; several are required, see the file
tools/
  apitest/   on-device WebExtensions conformance suite (144 tests)
  mv2test/   MV2 extension exercising blocking webRequest, executeScript, content scripts
  rebrand/   renames the browser in all strings and translations; run after git am
  icon/      generates the launcher icon and in-app logos
  *.sh, *.py profile export/import, window pruning, result checking
docs/
```

### Publishing: fork on GitHub, push only the delta

Ultimatum keeps one branch per Chromium version in a GitHub fork of
`chromium/src` — `ultimatum_android_147.0.7727.93`,
`ultimatum_132.0.6834.46`, `ultimatum_129.0.6668.101`, alongside the inherited
upstream branches (`main`, `master`, `lkgr`, `infra/config`). This fork follows
the same convention: **`saulium_android_159.0.8154.115`**.

A fork shares objects with its parent, so a push sends only the delta and none of
Chromium's history. At 147 that was ~1 MB. The 159 branch is larger: it carries
the Ultimatum port and the rebrand commit, whose translation-file changes are
tens of MB. Do **not** create a standalone repository and push a full tree into
it; fork `gonzazoid/Ultimatum` in the GitHub UI first, then:

```bash
cd ~/chromium/src
git remote add saulium git@github.com:<you>/saulium.git
git push saulium saulium_android_159.0.8154.115
```

Per-version branches make rebasing onto a new Chromium release explicit: branch
`saulium_android_<new version>` from the new stock tag and replay this patch
series onto it (see *Building from scratch*), then run `rebrand.py`.

## Test suite

`tools/apitest` is a conformance suite that runs **inside the extension's service
worker** — not a page. Both page hosts proved fatal: the action popup is dismissed
by anything that changes the foreground activity, and a tab gets closed by
cleanup, by Android, or by a test, killing the run silently with no crash in the
log.

Each test carries `expect: 'pass'` or `'known-gap'` drawn from measured
behaviour, so results come back as **PASS / REGRESSION / KNOWN-GAP / FIXED** — a
gap that starts working is reported rather than absorbed.

```bash
python3 tools/apitest/build_suite.py          # bundle -> suite-<hash>.js
# deploy to the device, open the extension's popup, then:
python3 tools/check_results.py results.json   # exit 1 on regression
```

Current on 159 (x86_64 emulator, 2026-12-18): **144 tests, 142 pass, 2 known
gaps, 0 regressions, no leaked tabs, no crashes.** `tabs.discard`,
`action.openPopup` and `fontSettings.getFontList` started passing on 159 and are
now expected to pass.

The suite needs a listener on `localhost:8099` (test pages, `POST /results`),
reached from the device with `adb reverse tcp:8099 tcp:8099`.

A separate web-platform check (28 checks, all pass) runs each feature rather than
detecting it: WebAssembly, WebGL/WebGL2, crypto.subtle, IndexedDB, Cache Storage,
service workers, workers, fetch streams, WebRTC, MediaSource with H.264 and VP9,
real H.264 playback and AAC decoding, WebCodecs, WebAudio, OffscreenCanvas,
WebAuthn, Notifications, Permissions, Clipboard, Web Share, `:has()`, container
queries, custom elements and Shadow DOM.

Two traps worth knowing, both of which silently invalidated earlier runs:

- **Service worker scripts are cached against their URL**, and `manifest.json`
  cannot put a `?v=` on `service_worker`. Editing the bundle in place leaves the
  old worker running and every fix appears to do nothing. `build_suite.py`
  therefore emits a content-addressed filename.
- **`chrome.windows.getAll()` counts `TabModel`s, not Android windows.** It will
  report "1 window" while 21 real ones exist. Chrome caps windows at 20, and at
  the cap `windows.create()` hangs rather than failing — so a leak hides itself
  from the only API that could clean it up. Use Chrome's own *Manage windows* UI.

## Known gaps (not fixed)

| Gap | Why not |
|---|---|
| `chrome.sidePanel` | absent; needs impl, schema, permission and an Android side-panel surface |
| `identity.getAuthToken` | needs OAuth plumbing that cannot work (see sign-in above) |
| Google sync | blocked by Google for third-party builds; a self-hosted server via `--sync-url` is the only route |
| Theme sync | `ThemeSyncableService` is built, but the THEMES sync controller sits in a desktop-only block in `chrome_sync_controller_builder.cc`; moot without sync |
| Document Picture-in-Picture | `documentPictureInPicture.requestWindow()` fails: Android has no desktop window to open. Video PiP is unaffected |

## DevTools changes live in a submodule

`third_party/devtools-frontend/src` is a **git submodule**, so DevTools edits
cannot be part of the main patch series. `patches/devtools-*.patch` holds them
separately; apply with:

```bash
cd ~/chromium/src/third_party/devtools-frontend/src
git am ~/saulium/patches/devtools-0001-selectable-content.patch
```

Publishing these properly means forking `devtools-frontend` too and recording
the new submodule SHA in the parent — otherwise a fresh clone cannot resolve
the pointer.

### Status of the touch-selection change

Verified in the built bundle (`user-select:text` is present in the minified
`inspectorCommon.css.js`), but **on device long-press still does not select**
in either the Elements tree or the Console. The CSS was one blocker and is a
prerequisite; something else also suppresses touch selection — most likely
DevTools' own pointer handling calling `preventDefault()` for tree and drag
behaviour, plus panel styles inside shadow roots that these rules do not reach.

The better product answer on a phone is probably to wire long-press to
DevTools' existing context menu, which already offers "Copy element",
"Copy outerHTML", "Copy styles" and so on, rather than chasing native text
selection through a UI built for a mouse.
