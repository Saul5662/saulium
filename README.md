# Saulium

A fork of [Ultimatum](https://github.com/gonzazoid/Ultimatum) (itself a port of the
WebExtensions system to Chromium on Android), targeting Chromium 147.0.7727.93.

This repository holds the **patch series and tooling**. The Chromium tree itself
lives at `~/chromium/src` on the `saulium` branch — see *Repository layout* below
for why the patches are kept separately.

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
- **`tabs.duplicate`** — the desktop path needs `TabListInterface`, absent on
  Android; reimplemented over `TabModel`.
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
check is preserved as `isSigninSupportedByPlatform()` for easy revert.

### Manifest V2

Upstream disables MV2 via `kExtensionManifestV2Unsupported` and
`kExtensionManifestV2Disabled`, both defaulting to enabled, which drives
`ManifestV2ExperimentManager` to `kUnsupported`.

**The commented-out `max_manifest_version_` check in `simple_feature.cc` is not
the gate** — that misleads. The two features are.

## Repository layout

```
patches/     the fork's commits as a patch series
tools/
  apitest/   on-device WebExtensions conformance suite (144 tests)
  mv2test/   minimal MV2 extension proving MV2 still loads
  *.sh, *.py profile export/import, window pruning, result checking
docs/
```

### Publishing: fork on GitHub, push only the delta

Ultimatum keeps one branch per Chromium version in a GitHub fork of
`chromium/src` — `ultimatum_android_147.0.7727.93`,
`ultimatum_132.0.6834.46`, `ultimatum_129.0.6668.101`, alongside the inherited
upstream branches (`main`, `master`, `lkgr`, `infra/config`). This fork follows
the same convention: **`saulium_android_147.0.7727.93`**.

Publishing costs almost nothing, because a fork shares objects with its parent.
Measured against `ultimatum/ultimatum_android_147.0.7727.93`, this branch is:

```
6 commits, 66 objects, ~1 MB, 12 files changed (+363 -31)
```

That is the entire push. None of Chromium's history moves — GitHub already has
it. Do **not** create a standalone repository and push a full tree into it; fork
`gonzazoid/Ultimatum` in the GitHub UI first, then:

```bash
cd ~/chromium/src
git remote add saulium git@github.com:<you>/saulium.git
git push saulium saulium_android_147.0.7727.93
```

Per-version branches make rebasing onto a new Chromium release explicit: branch
`saulium_android_<new version>` from Ultimatum's matching branch and replay this
patch series onto it.

This repository stays useful as a compact, portable record that applies to any
fresh checkout:

```bash
cd ~/chromium/src && git am ~/saulium/patches/*.patch
```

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

Current: **144 tests, 139 pass, 0 regressions.**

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
| `action.openPopup()` | `NOTIMPLEMENTED` in the Android toolbar |
| `identity.getAuthToken` | needs OAuth plumbing that cannot work (see sign-in above) |
| `fontSettings.getFontList` | returns empty on Android |
| Google sync | blocked by Google for third-party builds; a self-hosted server via `--sync-url` is the only route |

## DevTools changes live in a submodule

`third_party/devtools-frontend/src` is a **git submodule**, so DevTools edits
cannot be part of the main patch series. `patches/devtools-*.diff` holds them
separately; apply with:

```bash
cd ~/chromium/src/third_party/devtools-frontend/src
git apply ~/saulium/patches/devtools-0001-selectable-content.diff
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
