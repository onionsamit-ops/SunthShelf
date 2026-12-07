# Synth Shelf

Ten handheld instruments in one Android app (version 2), made for the Anbernic RG406V:
Slice Club, Airway, Aether Theremin, Orbit Loom, Balkan Brass Box, Pocket Synth,
Cumulus (granular cloud), Strum (plucked strings), Patchwork (modular synth) and Acidline (acid bass).

The app reads every control straight from Android (including L2/R2, which Chrome
doesn't pass to web pages on this device) and hands them to the instruments.

## Build and install

1. Open this folder in Android Studio (File → Open). Let it finish downloading what it needs.
2. On the RG406V: Settings → About → tap Build number 7 times, then turn on
   Developer options → USB debugging.
3. Plug the RG406V in, allow USB debugging, pick it in the device list, press Run ▶.

## Using it

- Menu: D-pad or left stick to choose, A or START to open.
- In an instrument: hold SELECT + START (or press the system Back button) to return to the menu.
- Two-finger tap on the screen also opens a small menu.
- If A/B and X/Y feel backwards, use "Face buttons" on the menu to swap them.
- "Controller test" on the menu shows every button, stick and trigger the app receives,
  plus the raw Android axes. Send a photo of it if any control doesn't work.

## Where things are

- `app/src/main/java/com/synthshelf/app/MainActivity.java`: the app; controller reading is in
  `dispatchKeyEvent` and `dispatchGenericMotionEvent`.
- `app/src/main/assets/www/index.html`: the menu.
- `app/src/main/assets/www/instruments/`: the instruments, the same pages as the browser versions.

Sound goes through Android's built-in browser engine (WebView), so the delay is about the
same as in Chrome. Balkan Brass also has its own low-latency native app (the BalkanBrass project).
