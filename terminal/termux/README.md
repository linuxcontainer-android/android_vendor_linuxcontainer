# Termux terminal emulator and view

`terminal-emulator` and `terminal-view` of Termux, [termux/termux-app](https://github.com/termux/termux-app)
v0.118.1 (43317b7), under the Apache License 2.0 (`LICENSE`; the rest of termux-app is GPLv3 and is not here).

Changes for the Linux Container Framework, in `terminal-emulator` only:

- `TerminalSession` works on a pseudo-terminal it is given (`TerminalSession.Pty`: the master side of a
  session that linuxcontainerd opens in a container) instead of creating a subprocess; the session ends
  when reading the master fails (the other side is gone), and `finishIfRunning()` hangs up the terminal.
- `JNI.java` and its native code are removed: the app sets the window size itself.
