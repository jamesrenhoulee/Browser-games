# Recipes (Android)

A recipe keeper: Kotlin + WebView UI, everything stored on the phone.

- **Import** a recipe from a web link, or share the page from your browser to the app. Uses the page's schema.org `Recipe` data; pages without it open in the editor to fill in by hand.
- **Scale** servings; ingredient amounts and units adjust.
- **Photos** from the camera or gallery. The first is the cover; swipe to see the rest.
- **Cook mode:** one step at a time, screen stays on, timers start in your clock app.

## Install
Download `Recipes.apk` from the `recipes-latest` release and sideload it (Android 11+). Each push to `recipe-app/` rebuilds it.

## Backup
Android's backup includes recipe text, not photos (they could exceed its size limit). Photos are included in a direct phone-to-phone transfer. Uninstalling the app deletes its data.

## Test
```
node --test test/*.test.js   # scaling and import logic
gradle assembleDebug         # needs Android SDK 34, JDK 17
```
