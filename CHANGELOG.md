# Changelog

All notable changes in this fork relative to
[FliegendeWurst/TriliumDroid](https://github.com/FliegendeWurst/TriliumDroid)
`master`. Based on upstream as of 2026-12-05 (`0.108.0-alpha20`); the fork's
versions continue upstream's `alphaX` counter on upstream's current version.

## Features

### Sync status dot
- A small **colored dot in the toolbar** shows the sync state at a glance:
  green = all changes are on the server, yellow = local changes are waiting to
  be pushed, red = the last sync attempt failed (changes are not on the
  server yet), grey = sync is not configured. Tapping it shows the details.
- **Periodic background sync every 60 s while the app is in the foreground**:
  changes made on the desktop used to appear only after reopening the app or
  syncing manually. The quiet sync shows no snackbars — the dot reports the
  outcome. Skipped while locked, in a restricted quick-note session, or while
  another sync is running.

### Calendar
- **Day/month/year note titles follow the vault's locale** (synced
  `formattingLocale`/`locale` options) instead of the phone's system locale.
  Previously an offline phone would create "17 - wtorek" next to the desktop's
  "17 - Tuesday" — two notes for the same day.
- **Duplicate date notes are consolidated automatically, without deleting
  anything**: when the app finds several notes with the same
  `#dateNote`/`#monthNote`/`#yearNote` label (e.g. after the offline scenario
  above), the children of the other notes are moved into the surviving note
  and each other note is kept as an ordinary child of it, stripped of the
  date label -- so no content can be lost. The note that carries content is
  the one the calendar opens. After every sync the whole calendar is checked,
  not just the current day. Until alpha61 the duplicate was deleted outright,
  based on the in-memory cache: its own content was dropped, and when it had
  just been pulled (children not cached yet) its children were orphaned.
  **This was a data-loss bug, see alpha62 below.**
- **Day and month note titles are normalized to the vault locale** after
  every sync: bare machine-generated titles ("17 - wtorek", "11 - November")
  are renamed to the one canonical form the desktop produces. Titles with
  any extra content ("14 - sobota — zakupy") are never touched.
- Note deletion works from the database, not from the in-memory cache: a note
  whose branches were not cached was silently kept alive as a ghost row, and
  children the cache did not know about were left behind as orphans (alive,
  but reachable from nowhere -- not even in the trash).
- **Unlocked calendar**: all days are selectable (existing days are highlighted
  instead of blocking the rest). Tapping an empty day creates the
  `Year → Month → Day` structure on demand, with proper Trilium labels
  (`#yearNote`, `#monthNote`, `#dateNote`).
- Day/month/year templates (`dayTemplate`, `monthTemplate`, `yearTemplate`
  relations) are applied when creating date notes; falls back to a note titled
  "Day Note Template". Template `iconClass` is inherited in the tree and toolbar.
- Safety guards: calendar root/year/month/date notes cannot be deleted from the
  app (toast instead).

### Share into journal
- Text shared from other Android apps lands as a **child of today's calendar
  note** instead of `#inbox`. Works both when the app is cold-started and when
  it is already running (`onNewIntent`), including HTML content.
- **Images and screenshots can be shared the same way**: sharing any `image/*`
  from the Android share sheet creates a note (titled with the current time)
  under today's calendar note with the picture embedded as an **image
  attachment** — exactly how the desktop frontend stores pasted images — so it
  renders on every client and can be captioned or edited like any text note.
  Oversized images (>16 MB) and unreadable streams are rejected with a toast.

### Quick note widget
- Standalone 1×1 home screen widget: one tap opens a fresh note under today's
  journal entry, in the editor, **instantly** (no tree work on the critical path).
- Leaving the editor without typing deletes the empty stub again — safely, by
  actual content check (never by a "modified" flag), and only ever the stub's
  own branch. The deletion is synced so no orphan remains on the server.
- Leaving a quick note never closes the app: you return to what was open before,
  or to the regular home screen (tree + initial note) after a cold start.

### UI & customization
- Customizable **accent color and gradient theme engine**; modernized app styling.
- Note tree bottom bar and navigation columns (Top bar) are configurable in the
  FAB settings; multiple left/right FABs, Journal action.
- Sticky editor toolbar, code note editor, in-note content search.
- Tree action buttons (jump to note, collapse tree, …) with layout fixes.

### Security
- **Biometric app lock** (fingerprint / face / device credential, Android 10+),
  with restricted quick-note sessions: the widget can be used while locked
  without exposing other notes.

### Icons
- **Color icon packs** (in addition to boxicons): the 9 packs of
  [Aervorn/Trilium_Color-Icon-Packs](https://github.com/Aervorn/Trilium_Color-Icon-Packs),
  11,534 icons, are bundled with the app as color fonts. Icons render in color
  in the tree, toolbar, navigation, Specials and widgets on devices that paint
  COLRv1 fonts (Android 14 and 15 verified); on the others they are left out
  like unknown icons. See alpha64 below.
- The icon picker has a **search** (icon names and the packs' keywords) and a
  **pack filter**.

### Note map
- **The note map opens around the current note**: the note itself, everything
  related to it, and one level further out (bounded to 400 nodes) — readable
  and useful on a phone, unlike a full-vault graph.
- The Specials tab now bundles the "technicals" of the current note: its map,
  the whole-vault map, and the note metadata drawer.
- A "Building the map…" placeholder is shown while the graph is constructed
  in the background.
- Fixed navigation silently doing nothing in some states: fragment
  transactions were dropped when the fragment manager state was saved
  (`commitAllowingStateLoss`).
- Relations pointing to deleted notes are now reported as one summary line
  instead of one warning per relation (large vaults produced thousands of
  them).

## Sync & stability

- **TriliumNext v0.107.0 support** (sync version 41, database version 242).
- **Pull chunks are applied atomically** in a single SQLite transaction: the UI
  can never observe a half-applied batch (e.g. a deleted parent note whose
  branch is still alive). The pull cursor only advances after a chunk commits,
  so interrupted chunks are re-pulled instead of lost.
- **A local edit that lost against the server is kept as a note of its own.**
  The pull runs before the push, so a note edited on the phone while offline
  and on the desktop in the meantime came out of the next sync as the
  desktop's version: the text typed on the phone had never left the phone and
  was gone, while sync reported all is well. Now the phone's version is saved
  as a child note titled `<note> (local edit before sync conflict)`, with a
  first line saying what it is, and synced like any other note. Notes that
  are not text are kept byte for byte; nothing is kept when the local change
  had already been pushed (that is no conflict). See alpha63 below.
- **Retry and timeout handling**: up to 5 retries with backoff per request,
  HTTP status checking, 90 s read/write timeouts, keep-alive connection pool.
  Rewrote the recursive `runBlocking` pull loop into a structured suspend loop
  with proper cancellation.
- The "self-healing" pass that marked orphaned branches (whose parent or child
  note is missing locally) as deleted **after every sync, with the deletion
  pushed to the server**, was removed in alpha62. It turned any local
  inconsistency into a deletion on every device; such branches are not shown
  anyway (they are not reachable from the root).
- **Tree cache invalidation is atomic**: a full tree rebuild clears the note
  cache inside its own lock. Previously the cache was cleared after every sync
  without the lock, which raced with in-flight rebuilds and produced a tree
  collapsed to a single item on large databases.
- **Rebuild retry**: if the branch walk aborts part-way (e.g. a CursorWindow
  failure while another thread writes), the full rebuild is retried once
  instead of silently leaving a partial tree.
- Null-safety hardening: paths through deleted notes no longer crash
  (`getNotePaths`, note paths widget, `getTreeListInternal`).
- Database is no longer closed on configuration changes (screen rotation).
- Startup performance: the icon pack manifests are parsed off the main thread;
  push-only syncs no longer rebuild the note tree.
- At most one full tree rebuild per editing session: saving a note marks the
  tree as pending a rebuild instead of rebuilding immediately, and the
  auto-sync completion performs it (previously both rebuilt the tree, ~1.7 s
  each on large databases). Applies to quick notes and regular edits alike.
- **Pushes wait for server acknowledgement**: the sync push cursor is now
  only advanced after the server confirms the request. Previously the push
  was fire-and-forget: the cursor advanced immediately, so a request that
  failed in flight (app backgrounded, network drop) silently skipped those
  changes forever — the notes existed only on the phone while sync reported
  OK. On first launch of this version the cursor is rolled back once and the
  most recent changes re-sent, recovering any notes lost this way (the
  server skips changes it already has).
- Fixed a crash when tapping notes in the tree while list animations were
  still running ("Tmp detached view should be removed from RecyclerView"):
  item animations are now disabled on the note tree and the jump-to-note
  list, whose frequent refreshes raced the animator.
- Fixed a leaked ZipFile on every stylesheet request from the note editor.
- Fixed the widget configuration dialog opening (and leaking) on launch: any
  intent carrying other extras but no `appWidgetId` was misread as a widget
  launch (`Bundle.getInt` returns 0 for missing keys).
- **Note map no longer freezes the app on large databases** (the knowledge
  graph used to ANR on ~20 000 notes): graph construction and the force
  simulation now run on background threads, the O(n²) charge pass is skipped
  above 400 nodes, labels and edges are omitted above 1000 (plain dots
  instead), and repaints are throttled so the UI stays responsive.
- The database is no longer closed while a sync or background push is still
  running (e.g. the push started by sharing into a cold-started app).
- Sharing into a cold-started app no longer rebuilds the note tree it will
  never display — the share path got roughly two seconds faster.
- Quieted log noise: the blob existence probe during note creation, dangling
  branches (not reachable from the root), and deferred tree scrolls now log at
  informational level instead of warnings/errors.
- Cold start performs at most two full tree rebuilds (previously up to three:
  a late resume no longer triggers a redundant rebuild while one is already
  running).
- Sharing text into the app performs one tree rebuild instead of two,
  halving the blocking time of the cold-start share path.
- Fixes for editor race conditions (note view vs. editor), sync timing after
  edits, and the note tree rendering (padding, icon offset, fonts).

## v0.105.0-alpha62 -- calendar notes getting lost

Unattended calendar maintenance could destroy notes (reproduced with tests
running the production code on a real database, see
`CalendarDataSafetyTest`):

- The post-sync duplicate merge **deleted** the duplicate day/month/year note.
  Its own content was never carried over, the survivor was picked by the
  random order of note ids, and "children not in the cache" passed for "no
  children" -- the merge runs before the tree rebuild, so a note that had just
  been pulled lost all of its children: they stayed alive with their branches
  pointing to a deleted parent, i.e. invisible everywhere and not in the
  trash. The next sync's orphan cleanup then deleted those branches and pushed
  it to the server.
- `Notes.deleteNote` (upstream code) has the same cache problem for every
  deletion, and registered the note's deletion for sync under the id
  `DELETED` instead of the note's id. Only the branch deletion reached the
  server; the note itself stayed alive there without any parent.
- Now: the merge never deletes (children move up, the duplicate stays as a
  child without its date label), all decisions are made from the database,
  deletions cover the whole subtree and are registered under the real id, and
  the orphan cleanup is gone. Notes affected earlier can be recovered from the
  server database -- the rows are all still there.

## v0.105.0-alpha63 -- offline edits overwritten by sync

Trilium has no conflict resolution: the version pushed last wins. Since
TriliumDroid pulls before it pushes, a note that was edited on the phone while
offline **and** on another device in the meantime came out of the next sync as
the other device's version. The phone's edit had never left the phone and was
gone without a trace, with the sync dot showing green (reproduced on an
emulator against a real server; the rules are pinned down by
`SyncConflictTest`, which runs the production sync code on a real database).

- When a pulled change replaces a note that still has a local change waiting
  to be pushed, that local version is kept first: as a child of the note (of
  its former parent if the server deleted or erased the note), titled
  `<note> (local edit before sync conflict)`. Text notes get a first line
  explaining what the note is; notes that are not HTML (code, files, images)
  are copied byte for byte under their original blob. The copy is an ordinary
  note and leaves with the push of the same sync.
- Only notes with a change that never reached the server are kept. A change
  that is already on the server is no conflict, so nothing extra is created.
- A blob that the server erased is no longer deleted locally while a live
  note still uses it.

## v0.105.0-alpha64 -- color icon packs

The extra icons this fork bundled so far (Material Symbols) were monochrome.
They are removed -- font, lookup table and picker entry with it -- and
replaced by the color icon packs of
[Aervorn/Trilium_Color-Icon-Packs](https://github.com/Aervorn/Trilium_Color-Icon-Packs)
(release `2026.12.17-24`), built into the APK: the phone shows the icons
without anything installed on the server (a desktop shows the same ones
once the packs are installed there). Upstream's boxicons are untouched.

- **11,534 icons in 9 packs**: Dashboard Icons, Devicon, Extra Icons, Flat
  Color Icons, Fluent Emoji, Fluent UI System Icons, Material Icon Theme,
  selfh.st Icons, Simple Icons. They travel as color fonts (COLRv1) and cost
  about 2.3 MB more than the removed Material font.
- The color shows wherever a note icon is drawn: tree, toolbar, navigation
  columns, Specials tab, widgets and the picker. Verified on Android 14 and
  15 (emulators).
- **Android versions that do not paint COLRv1 fonts** (Android 10 measured:
  nothing is drawn) get no broken icons. The app paints one icon at startup
  to find out; where that fails, pack icons count as an unknown icon class:
  no icon in the tree and the widgets, the usual fallback in the toolbar, and
  the picker offers boxicons only. Only Android 10, 14 and 15 were measured --
  the app decides per device.
- The icon picker has a **search** (icon names and each pack's keywords --
  "rocket" finds 17 icons) and a **pack filter**.
- 753 of the Simple Icons (GitHub, Trilium, ...) are painted in the text
  color by the pack and follow the light/dark theme instead of a brand color.
- Notes that still carry an icon of the removed pack (`mat mat_...`) show no
  icon, as on a desktop without that pack -- pick a new one once.
- Fixed: the three Specials entries (note map, whole-vault map, note
  metadata) have shown no icon since alpha57.
- New packs are one command away: `scripts/update-icon-packs.py` downloads a
  release, checks the SHA-256 sums from its `release.json` and converts the
  fonts to TTF. The licenses of all collections are in
  `icon_packs_LICENSES.txt`, inside the APK as well.

## v0.108.0-alpha65 -- upstream 0.108.0-alpha20 merged

Upstream's eight commits since 2026-11-08, merged as they are except where
they met this fork's own code:

- **Login with a TOTP token**: the sync setup has an optional field for the
  token or a recovery code; a wrong token is reported as such.
- **Local network permission** (Android 17 and later): before a sync the app
  asks for access to the local network, as the platform requires; a denied
  request ends in a toast. This fork's periodic background sync does not ask
  -- only a sync started by hand does, so a denied permission cannot turn into
  a prompt or a toast every minute.
- **Help opens docs.triliumnotes.org in the browser** instead of the built-in
  help notes. The help notes are removed from the local database by the 242
  migration, which this fork had already shipped with its own 0.107 support --
  both sides had written the same statements.
- Dependencies: compile and target SDK 37, Java 11, newer androidx
  (core, appcompat, fragment, material, navigation), okhttp 5.5.1,
  BouncyCastle. Spanish translation added.
- This fork still accepts sync version 40 and database version 241 next to
  upstream's list.

## Building

See the README for the Docker-based build. The debug APK installs alongside the
original app (package id suffix `.debug`).
