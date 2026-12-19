# mboard

An offline English/Arabic/Spanish Android keyboard. No network permission; sound and vibration are off by default.

## Everyday typing

- Number row; English, edge-to-edge Arabic, and Spanish (dedicated `ñ` on row 2, Spanish vowel accents first on long-press, `¿`/`¡` on `?`/`!` long-press) letter layouts. Per-language enable toggles in Settings → Typing control which languages cycle on the globe key (at least one always stays on).
- Tap suggestions to complete a word. Suggestions follow the caret into earlier words and replace the whole word around it. At an empty whitespace boundary, the row predicts the next word using counted one- and two-word contexts with backoff, sentence-start counts, and local learned pairs. Learned words join the same ranking after at least two uses; private mode excludes personalization. English contractions retain their apostrophes; Spanish folds diacritics for lookup, auto-restores unambiguous accents and `ñ` (e.g. `tambien` → `también`, `espanol` → `español`), and leaves minimal pairs (`esta`/`está`, `mas`/`más`, `si`/`sí`, etc.) untouched with context-ranked alternatives in the strip; Arabic attached prefixes have fallback lookups, and a slip inside the stem after a prefix (e.g. وخياىر) still offers the intended word when no exact match exists. The optional Jordanian setting adds corpus-backed dialect vocabulary and continuations, preserves dialect surface spellings such as بدي alongside normalized canonical forms, and favors retained in-domain followers over unrelated general-Arabic table tails. Its continuation counts also use licensed Syrian, Palestinian and Lebanese Shami training blocks; Jordanian source text stays dominant by weighted token count. Spelling vocabulary and neural weights remain unchanged by this expansion. An on-device zero-copy `mmap` int8 4-word neural language model (`MRK2`, 22.3 MB combined across EN/AR/JO/ES, with hashed subword OOV buckets) scores next-word candidates, exact-prefix completions of all lengths (keeping fuzzy/typo pools separate), real-word confusions, missed-space splits, and bounded tie-breaking for already-eligible lexical corrections. Its four models and expanded continuation tables train only on the licensed corpora listed in `bench/lm/SOURCES.md` (OpenSubtitles training slices, Shami training split and project-authored synthetic Jordanian text), never benchmark text. Everything runs on-device; no cloud calls.
- Optional Arabizi suggestions (Settings → Typing, off by default) offer Arabic-script words on the English layout, such as 7abibi → حبيبي. Only shipped Arabic/Jordanian words qualify. An editable bundled Franco allowlist (arabizi_allowlist.txt) lets spellings like shu and sho offer Arabic in the last slot, retaining the typed word and best English suggestion. No other digit-free input triggers Arabizi suggestions. Tap to commit; Arabic readings are never automatic replacements. Expansion is bounded to 600 spellings and 4,096 steps for words up to 14 characters.
- Auto-correction (Settings → Typing) applies on space, punctuation, and Enter/Send/Done at a word's end in ordinary text fields. English edit choices combine sentence context and keyboard edit likelihood with a confidence margin. In normal English, Spanish, and Arabic fields (even when word learning or the privacy shield is paused), tap lift-off hysteresis, subtle border-only next-letter hitbox gravity (never overriding a key's center), and ephemeral landing-weighted tap positions on the visible keys help prevent edge slips, break or flip close neighbor ties, recover rare real-word/two-slip neighbor typos, boost missed-space splits near the space bar, stop uncertain replacements, and rank fuzzy strip choices. Tap positions survive single-character backspace within the same word, stay off in password and numeric fields, are kept only in memory while typing the current word, and are never saved; unambiguous contractions (dont → don't, hes → he's, theyll → they'll, i → I) and bounded two-edit fallback remain. Arabic keeps a conservative context- and tap-position-aware spelling/typo policy (common misspellings like لاكن → لكن, final hamza like شيئ → شيء, clear hamza/taa-marbuta forms like ادارة → إدارة and حديقه → حديقة, held letters like حلوووو → حلو, and unambiguous context-supported keyboard slips), while preserving valid morphology and leaving colloquial or ambiguous forms such as انا, مدرسه, هلأ, and علي as typed with suggestions offered for tapping rather than forced guesses. Real-word confusions (its/it's, their/there/they're, then/than, your/you're, were/we're) are only offered in the strip when context favors the alternative, never auto-applied. When English text looks like two words with the space missed (fixit, ihope, or fixxit with a key above the space bar hit instead), the split (fix it, I hope) is offered as a suggestion only and strong splits prevent wrong single-word auto-corrections; a space is never auto-inserted on space. The main suggestion sits in the middle slot of the strip, highlighted in bold accent when it will auto-correct on space. Backspace immediately after it restores your word and stops correcting it if kept. Password fields never use input-dependent prediction, key gravity, or auto-correction.
- The row explains loading, disabled, unsupported-editor, selection, and no-match states instead of silently going blank. Common English choices respect Shift/caps lock. Suggestion replacement validates the word on both sides of the caret before a batched delete/commit and restores it if the editor rejects the commit; unsupported apps receive feedback.
- Left/right thumb modes narrow the actual keys and add Full/side-switch controls. Below 300 dp, keys use full width. Optional split mode (Settings → Appearance, off by default) splits letter and symbol rows into left/right thumb halves with a centre gap when available width is at least 600 dp.
- Tap Shift for one uppercase letter; double-tap it for caps lock; tap again to unlock.
- Hold a letter for accents/Arabic variants. Slide across the strip and release to pick.
- Hold backspace to repeat a few characters, then keep holding to erase words. Password and numeric fields repeat characters only. Lift or slide off the key to stop; swipe left from backspace before it starts repeating to select words for deletion.
- Slide along the space bar to move the cursor. Use the globe key to switch language.
- Numeric fields start with a keypad. ABC returns to letters; ?123 and =\< expose two symbol pages.
- Enter follows the app's Go, Send, Search, Next, Done, or custom action.

## Toolbar

- Clipboard: pinned and recent plain-text clips, deletion undo, explicit bulk-clear confirmation.
- Emoji: type English names or common Arabic words; browse categories; hold an emoji to favorite it, or hold in Recent to pin up to 8 emoji to the edge-swipe panel.
- Text tools: arrows, line boundaries, select all, copy/cut/paste, host-app undo/redo, selected-text upper/lowercase, and Arabic mark removal.
- More tools/settings: text tools, offline calculator, saved phrases, Text Lab, settings, and system keyboard picker. In panels, Return replaces the text-tools slot instead of widening the toolbar.
- Private: pauses learning/history recording, not ordinary dictionary suggestions. Password fields offer only input-independent bundled choices and block personal phrases, history capture, and automatic correction. The user's suggestions setting controls the strip; apps' no-suggestions flags do not override it. App-requested no-learning fields prevent recording new learned words. Learned words, next-word pairs and rejected autocorrections stay on the device. Word and pair counts fade in 14-day steps when loaded; a new entry gets a full first window. Unknown words that are one keyboard slip away from a common word are not passively learned on space (mid-sentence capitalized names and explicitly tapped strip words still learn), and undoing a correction only records a rejection if you keep the restored word (obvious typos require confirming twice or tapping the typed word in the strip). Manually picking a correction clears its rejection; the learned-word protection is independent. Individual learned words can be reviewed, respelled, or deleted per language from Settings → Clipboard & privacy → Learned words (staying on device), and Delete learned words clears all three stores.
- Trackpad: replace the keys with a pointer pad. First use opens Android Accessibility settings; enable **mboard Trackpad**, return to your app, and tap the toolbar button again. The toolbar stays in place, and suggestions are hidden. Slide in the middle to move the pointer, tap (or use the left-click icon in the side rail) to click, and swipe either edge or use two fingers to scroll. The right-click icon sends a touch long-press, not a mouse right-click. The drag icon arms the next drag, which Android receives when you lift your finger. Tap the toolbar icon again to close the pad. If Android hides the toolbar, a close button appears on the pad.
- Hide: dismiss the keyboard.

Calculator supports +, -, *, /, decimal numbers (including Arabic digits), parentheses and postfix %. Percentage is mathematical division by 100: `50%` = `0.5`. It is not spreadsheet-style relative percentage. Tap an answer or Enter to insert it. Invalid/divide-by-zero expressions are not inserted. Results are rounded to eight decimal places; this is a convenience tool, not a high-precision financial calculator.

Saved phrases are explicitly added/deleted in the settings app, then inserted from the keyboard panel. Up to 40 phrases, 2,000 characters each. Nothing typed in another app is automatically turned into a phrase.

## Text Lab

Open More → Text Lab. Select text in the host app, choose a transform, check its preview, then explicitly replace the selection. Replacement checks the current editor and exact selection again; text is never added to keyboard storage. Maximum selected source: 20,000 characters. Leaving/hiding the panel clears preview views.

Transforms: title/sentence case, bullets, quote, inline/fenced code, Markdown bold/italic, whitespace cleanup, ASCII/Arabic digits, Latin↔Arabic keyboard-layout rescue, upside-down text, and fullwidth text. Keyboard rescue is approximate, especially Arabic lam–alef; check before replacing. Reversal operates on grapheme clusters, not individual emoji code points. Insertable palettes: kaomoji, symbols, Markdown snippets. Password/app no-learning fields block this panel.

## Settings

A compact home opens focused pages instead of displaying every control, playground and phrase editor in one long form:

- Appearance: theme, accent swatch/picker (including exact Crimson #990000), key height, thumb mode, opt-in wide-screen split keyboard, number row, previews, and opt-in haptics/key sounds.
- Typing: suggestions, capitalization, double-space period and an opt-in "Underline the word being typed" (off by default). When on, the word being typed is an Android composing span until a separator, pick or caret jump; auto-correction and picks replace it in place. Password, numeric, no-suggestions and non-text fields never compose, and a field that drops or rejects composing falls back to plain commits until the next field. Not yet verified on a device.
- Clipboard & privacy: history, retention and confirmed local-data deletion.
- Saved phrases: dedicated draft editor, actual saved count, explicit Save/Delete.
- Try your keyboard: separate normal/numeric/email/password playground.
- About: gestures, offline tools, credits and system keyboard management.

Native single-choice dialogs replace inline spinners. The page header stays outside scrolling content, and Back returns to the actual parent page. Setup actions appear only when mboard needs enabling/selecting. Settings and keyboard chrome are localized in English and Arabic (with Android per-app language support and RTL layout mirroring). Password samples clear on leaving the playground, changing password type or rebuilding appearance and never enter saved drafts. Unsaved phrase text remains only in the activity's memory; both editor fields opt out of normal autofill/view autosave.

## Privacy and limits

- The optional Trackpad accessibility service does not retrieve screen content. It observes window-change package names to close the pad when leaving the app and sends touchscreen gestures only in response to pad controls. It needs neither network access nor general overlay permission.

- No INTERNET or VIBRATE permission, so typed text cannot leave the device through the keyboard (cloud keyboards have repeatedly been found leaking keystrokes: Citizen Lab, 2023 and 2024). Optional key haptics and sounds (off by default) use Android's built-in view haptic feedback and system sound effects without requesting extra permissions.
- Clipboard capture runs only while mboard is visible, skips sensitive-marked clips and copies made in password, app no-learning (`IME_FLAG_NO_PERSONALIZED_LEARNING`), or manual shield sessions (recording their timestamp so exiting private mode never captures them retroactively), and reads plain text only (never resolves content URIs). Paste and Clipboard history remain usable in password fields; masked password fields also suppress key-press preview popups and avoid reading password editor text. Android's clipboard access rules still apply.
- Up to 30 unpinned and 30 pinned clips. Clips larger than 20,000 characters are skipped, never silently truncated.
- Expired clips are purged from storage when the store is opened/read or its retention changes. While the app process is stopped, expiry is enforced on the next access; this is not a background deletion scheduler.
- Pinned clips do not expire; deleting a pin is explicit. Individual deletion has undo while the panel remains open; undo cannot revive an expired clip or overwrite a newer copy of the same text.
- Recent emoji: 40; favorites: 60; pinned side-panel emoji: 8 (preserved when clearing recent; Privacy settings can erase all local emoji history). All is the default browsing category; an empty Recent tab stays empty rather than showing the whole catalogue. Private mode (manual shield for the current app, password fields, and app no-learning fields) pauses all recording and hides personal history without deleting existing history; manual shield resets automatically when switching apps.
- App data is excluded from Android cloud backup and device transfer.
- Text actions are routed through the active app's InputConnection. Some apps do not implement undo/redo or cursor key events; mboard reports unsupported context-menu actions instead of pretending success.

## Build

    nix develop -c ./gradlew assembleDebug
    nix develop -c ktlint 'app/src/main/java/**/*.kt'
    nix develop -c ./gradlew lintDebug
    nix develop -c ./gradlew assembleRelease

Debug APK: `app/build/outputs/apk/debug/app-debug.apk`.
The release task produces an unsigned local artifact; no release is published by building it.

AGENTS.md forbids unit/instrumented/screenshot test sources and test dependencies. The standalone `bench/` desktop replay tool is allowed and is not part of the app build or CI. Verification is benchmark replay plus builds/lint and physical-device acceptance. See `bench/README.md` for measurement scope and limitations.

## Bundled data

Word lists: Hermit Dave/FrequencyWords, selected entries from the 2018 50k English/Arabic lists, CC BY-SA 4.0 content (the upstream code's MIT license does not cover these lists).
Unicode emoji data: Unicode License V3.
Material Symbols: Google, Apache 2.0. The launcher mark is original mboard artwork.
Dialect continuation counts: GU-CLASP/Shami Corpus, Jordanian plus Syrian/Palestinian/Lebanese training blocks, Apache-2.0; Abu Kwaik et al. (2018). Tatoeba.org contributors, CC BY 2.0 FR, supply evaluation-only Levantine sentences and never app training.
Full notices and license texts are bundled in `app/src/main/assets/NOTICE.txt` and `assets/licenses/`.

Continuation TSVs remain the editable source of truth. `:app:compileTables` generates indexed binary
assets during each build; only those binary continuation tables enter the APK. Loading restores the
same context strings, candidate comparison keys, counts and row order before suggestions become ready.
The desktop replay can use the TSV fallback, or the generated binaries with `--assets` pointing to a
directory containing the ordinary assets plus `app/build/generated/tableAssets/`.

`:app:compileWords` also compiles `words_en.tsv` and `words_ar.tsv` into normalized word assets.
English assets include sorted entries and short-prefix indices; supplemental vocabulary still joins
at runtime. Arabic dialect merging keeps the original path. `jordanian.tsv` and known Arabic forms
remain text assets because their small load cost does not require another binary format.
