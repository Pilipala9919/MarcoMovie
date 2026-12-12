# Android Mobile: adaptive layout pass

This pass is for Android phones, tablets and unfolded screens in the mobile edition. It does not update the TV APK or any release channel.

## Layout behavior

The automatic mode uses the measured app window in dp, safe insets, split-window state and any fold geometry reported by the device, not a list of hardware models. Separating folds use the existing Book/Tabletop policies. A flat near-square inner screen uses the foldable layout when reported by the OS, with a size/aspect fallback when the vendor supplies no fold. Automatic navigation uses a side rail on roomy landscape tablets, a bottom dock on foldable inner windows and compact windows. A manually chosen dock edge is respected when the window can accommodate it.

- **Home:** wider tablet viewports limit the hero's vertical footprint and reveal the next shelf; the library poster grid adds columns on extra-wide viewports, honoring the existing density setting.
- **Details:** retain landscape artwork preference and the existing foldable Book/Tabletop pane policies. On a wide, flat tablet the hero uses wide art; underneath it, ratings and synopsis sit alongside lines and episodes. A narrow effective window or enlarged text returns to one reading column. Inline playback continues to use its separate posture policy.
- **Search:** size results to the measured results region instead of the nominal display. A preferred source sidebar has room-dependent width and collapses to horizontal filters when its presence would crowd results. On in-place grid reflow, restore the first visible result's row without resubmitting the search or changing its scope. Cap oversized content widths.
- **Playback:** cap the control deck and scrubber on wide screens, use compact chrome based on available height, not landscape alone. This changes HUD geometry only, not engines, selection, media timestamps or the title and buffer enhancements.

## Physical-device acceptance still required

1. Start on a narrow cover screen (about 360 dp), scroll Home, start Search, select a filter and page. Unfold while results are arriving and fold back; verify navigation, query, filter and result position. Repeat on a flat unfolded device and a tablet in split-window.
2. Open a series with wide and portrait art; verify tablet details, long synopsis, source/episode navigation and 130–200% font scale. Switch portrait/landscape and hinge postures; confirm no controls straddle the hinge.
3. Start an episode, enable/disable inline and full screen, then fold, unfold and rotate. Observe the same selected episode and playback timestamp; record any frame/audio blackout or decoder restart. Cover system insets, back/gesture navigation, and MPV and Media3 separately.
4. On tablets, verify enough information fits without oversized cards, wrapped or clipped UI, including configurations with accessibility fonts. On phones, verify compact search and playback controls remain usable.

The pure JVM checks and APK signature checks are not evidence of physical-device UI, OEM posture reporting or playback continuity.
