# Locked profile

A private browsing space that keeps its cookies, logins and history, separate from
normal browsing and from Incognito, behind a fingerprint. It appears as a third
section of the tab switcher, next to normal and Incognito tabs, in the same window.

Decisions (Saul, 2026-12-18):

- Third section in the tab switcher, same window. Native Chrome quality UX. Not a
  separate window.
- Fingerprint (or device credential) once per app launch.
- Cookie values and saved passwords encrypted with an Android Keystore key that only
  unlocks after authentication. History and cache rely on Android's file-based
  encryption.
- Included in profile backups; the backup is encrypted with a password.
- Minimal working slice first.

## Architecture

### Profile

A second regular (on-disk, not off-the-record) `Profile` in `<user data>/Locked`.
Upstream's `kAndroidMultiprofileStartupData` supports a second regular profile on
Android; Saulium turns it on. `LockedProfile.load()` / `isLockedProfile()` (JNI).

The profile is loaded at unlock, never at startup: nothing about it is touched
before authentication, and its encryption key only exists after it.

### Tab model

A third `TabModel` in the window's `TabModelSelector`, created at unlock with the
locked profile and added to the selector then (`TabModelSelectorBase.addLockedModel`).
It is a regular model (`isIncognito() == false`, `isOffTheRecord() == false`); what
makes it the locked model is its profile.

Rules:

- `getModel(boolean incognito)` keeps its meaning: regular or Incognito. It never
  returns the locked model. Code that means "the model this tab is in" must use
  `getModelForTabId` / the tab's own model; code that means "the current model" must
  use `getCurrentModel()`.
- Selection: `selectModel(boolean)` selects regular/Incognito; `selectLockedModel()`
  selects the locked model. `isIncognitoSelected()` is false while locked is selected.
- The observer helpers (`TabModelSelectorTabModelObserver`,
  `TabModelSelectorTabObserver`) and `addObserverToAllModels` attach to the locked
  model when it is added (`TabModelSelectorObserver.onTabModelAdded`).

### Tab creation

A third `TabCreator` (a `ChromeTabCreator` bound to the locked profile).
`TabCreatorManager.getTabCreator(boolean)` keeps its meaning; locked code paths use
`getLockedTabCreator()`. Links opened from a locked tab open in the locked model.

### Persistence

Locked tabs are saved by their own store in `<tab state dir>/locked/`, so the
normal store's metadata never lists them and its orphan cleanup never sees their
files. Restored at unlock.

### UI

- Hub pane `PaneId.LOCKED_TAB_SWITCHER` after Incognito, with its own toggle icon.
- Locked pane before unlock: a lock screen with an Unlock button (pattern:
  Incognito re-auth view). After unlock: the tab grid.
- App menu: "New locked tab".
- Toolbar: regular theme, lock badge in the location bar.

### Lock

Once per app launch: the first time the locked pane or a locked tab is shown.
`BiometricPrompt` with device credential fallback (pattern:
`chrome/browser/incognito/android/.../reauth/`).

### Encryption

`OSCrypt` key for the locked profile from an Android Keystore key with
`setUserAuthenticationRequired(true)`. Cookies (`encrypted_value`) and Login Data
use it.

## Audit lists

- `getModel(<bool>)` call sites (~169): decide "regular/Incognito" vs "current"/"tab's".
- `getModels()` users (17).
- `getTabCreator(<bool>)` users (~102).
- `getLastUsedRegularProfile()` users (~84) reachable from a locked tab: must use the
  tab's profile.
- `model.getProfile()` users (~143): correct by construction when the model is the
  locked model; check the ones that pick the model by boolean.

## Audit findings (2026-12-18, read-only agents; paths under chrome/android/java/src/org/chromium/chrome/browser unless given)

Root causes: `ActivityProfileProvider.getOriginalProfile()` always returns the default
profile; `isIncognitoSelected()` is false while locked, so "incognito ? x : regular" picks
the normal model/creator; `getModels()` includes the locked model.

Profile leaks (default profile used for a locked tab):
- download/DownloadUtils.java:169,186-189,223; app/download/home/DownloadManagerCoordinatorFactoryHelper.java:50-53; download/DownloadManagerService.java:1012 (downloads UI/notifications)
- history/HistoryPane.java:99,109 (Hub history pane)
- chrome/browser/bookmarks/android/.../BookmarkPane.java:115
- tabmodel/TabModelSelectorImpl.java:154 RecentlyClosedBridge (default profile only); :543 getProfile(false)
- chrome/browser/tab/java/.../state/LevelDBPersistedTabDataStorageFactory.java:21; ShoppingPersistedTabData.java:107
- actor/ActorBackgroundActuationManager.java:395; chrome/browser/actor/android/.../ActorTaskHelper.java:160-165
- unsure: native_page/ContextMenuManager.java:269,502; offlinepages/downloads/OfflinePageDownloadBridge.java:99;
  ChromeTabbedActivity.java:1386,2986,1647,1741,2238,2727,2743,3141,3434,5221,5226 (quick delete scope);
  app/ChromeActivity.java:1508,3886; tabbed_mode/TabbedRootUiCoordinator.java:1452,2385,2764,2811;
  app/tabmodel/TabbedModeTabModelOrchestrator.java:597-603; ArchivedTabModelOrchestrator.java:794,965;
  hub HubCoordinator.java:141; app/bookmarks/BookmarkActivity.java:83; ntp/NewTabPageCoordinator.java:1532;
  native chrome/browser/android/profile_key_util.cc:22

Wrong model / creator while locked is current:
- ChromeTabbedActivity.java:1117 toolbar New tab (ChromeActivity.getCurrentTabCreator uses isIncognitoSelected)
- ChromeTabbedActivity.java:4582 menu New tab (getTabCreator(false); matches Incognito behaviour: keep)
- toolbar/ToolbarManager.java:2775-2776 new-tab action
- app/ChromeActivity.java:3338-3342 open in new tab with parent=null
- ChromeTabbedActivity.java:5398 back press backShouldCloseTab; :5455-5469 close-on-minimize
- tabmodel/TabModelSelectorImpl.java:449 moveTabToWindow; :348-358 undo/recently closed; :321 detach
- compositor/layouts/phone/NewTabAnimationLayout.java:340,811 (fixed), :733 selectModel(newIsIncognito)
- unsure: app/tabmodel/TabStateStore.java:98 + tabmodel/TabPersistentStoreImpl.java:342 willCloseAllTabs(false)
  from the locked model (could clear normal state!); UndoRefocusHelper.java:127-133,239;
  strip/StripLayoutHelperManager.java:947; tabmodel/TabbedModeTabPersistencePolicy.java:434-440
  (throws if any getModels() non-empty); multiwindow/MultiWindowUtils.java:1548;
  ChromeTabbedActivity.java:3362; tabmodel/NextTabSelectionUtil.java:298-301; hub/HubLayout.java:882;
  compositor/layouts/LayoutManagerImpl.java:296,938; toolbar/ToolbarManager.java:1339-1352;
  ChromeActivity.java:3427; tab_ui TabWindowManagerImpl.java:451-457; ToolbarSwipeLayout.java:279-284
- TabPersistentStoreImpl does not iterate getModels(): locked tabs never enter normal metadata.

## Status

- [x] 1. Second regular profile loads (chromium c3aa44a96951e).
- [x] 2. Selector: late-added locked model, selection, observer helpers (7f83dc5107f5b).
- [x] 3. Locked tab creator; links from locked tabs stay locked (7f83dc5107f5b; link-open
      path not yet exercised on device).
- [~] 4. Hub pane with lock screen and tab grid; "New locked tab" menu entry; no message
      cards in the Locked pane (e2e13ec39a850). Toolbar lock badge (todo).
- [x] 5. Persistence and restore at unlock (5052e81c55bc1). `<tab state>/locked/tab_list` +
      per-tab state files; saved on list change and on activity pause/stop.
- [x] 6. Screen lock / fingerprint once per launch (ReauthenticatorBridge, INCOGNITO source;
      refuses without a device screen lock).

Second-profile singletons fixed so far: GCMDriver (Java), Safe Browsing Android telemetry
service. Expect more as features are exercised in a locked tab. Also fixed:
ExtensionTabUtil::ForEachTab crashed on frozen tabs (no WebContents).
- [~] 7. Audit lists above. Done (e2e13ec39a850): model selection on tab select (root
      cause: TabCollectionTabModelImpl called selectModel(isIncognito())), new-tab buttons,
      back press, close on minimize, detach, move to window (refused for locked), undo and
      recently closed (locked profile's bridge), new-tab animation. Checked, not bugs:
      TabPersistentStoreImpl / TabStateStore observers (attached to normal+incognito only),
      archived tabs (normal model only). Left: PersistedTabData storage uses the default
      profile (tab-id keyed metadata such as archive time; needs a profile on
      PersistedTabDataConfiguration.getStorage); downloads UI opened from a locked tab shows
      the default profile's list; remaining unsure rows.
- [ ] 8. Keystore-backed OSCrypt key.
- [ ] 9. Backup.
