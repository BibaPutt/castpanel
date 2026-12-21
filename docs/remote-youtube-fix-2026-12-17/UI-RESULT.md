# UI Result — Full Toshiba remote + Pi power-off pill

Date: 2026-12-17
Agent: cp-ui
Status: code written, not compiled yet (waiting for lead to free Gradle).

## Files changed

| File | Change |
|---|---|
| `android/app/src/main/java/app/castpanel/ui/screens/TvRemoteScreen.kt` | NEW. Full Toshiba CT-90336 / URC103TSBLCD-style CEC remote. |
| `android/app/src/main/java/app/castpanel/ui/CastPanelApp.kt` | New `Remote` bottom-nav tab (`Icons.Filled.SettingsRemote`) between Live TV and Receivers; opens `TvRemoteScreen`. Passes `onOpenRemote = { tab = Tab.Remote }` to `LiveTvScreen`. |
| `android/app/src/main/java/app/castpanel/ui/screens/LiveTvScreen.kt` | `LiveTvScreen` + `PlaylistsSection` accept `onOpenRemote`; TV remote block got an "Open full remote" primary pill. Existing Vol / Mute / `tvVolume` row unchanged. |
| `android/app/src/main/java/app/castpanel/ui/screens/ReceiverSheet.kt` | Third pill "Power off TV" (Pi) below Clean memory / Reboot TV, "Shutting down…" when `systemBusy == "power_off"`, `AlertDialog` confirmation ("Power off TV?" / "The Pi will shut down safely. After it stops, you can switch off the power." / "Power off" -> `state.powerOffPi()`). Helper text mentions safe shutdown. Existing Clean memory / Reboot TV unchanged. |

## New screen entry point

`app.castpanel.ui.screens.TvRemoteScreen(state, modifier)`.
Entry: bottom navigation tab **Remote** (always visible from any tab), plus **Open full remote** button in Live TV -> Playlists -> TV remote section.

## Controls and CEC action strings

All buttons call `state.tvRemote(action)` with the agreed action names; haptic on press; no local optimistic state.

- Top: `TV off` (`tv_off`, accent-tinted label), `TV on` (`tv_on`), `Back` (`exit`), prominent white `Source / Input` pill (`input_select`) with caption "Source opens the TV input list. Pick an HDMI port with the D-pad and OK."
- Navigation card: `Menu` (`root_menu`), `Up` (`up`), `Guide` (`electronic_program_guide`), `Left` (`left`), `OK` (`select`, primary white key), `Right` (`right`), `Settings` (`setup_menu`), `Down` (`down`), `Info` (`display_information`).
- Volume & channel card: `Vol −` (`volume_down`), `Mute` (`mute`), `Vol +` (`volume_up`), `CH −` (`channel_down`), `CH +` (`channel_up`), `Prev CH` (`previous_channel`).
- Playback & extras card: rewind/play/pause/stop/fast-forward icon keys (`rewind`, `play`, `pause`, `stop`, `fast_forward`), skip back/forward (`backward`, `forward`), `Timer` (`timer_programming`), `Help` (`help`), `Page up` (`page_up`), `Page down` (`page_down`).
- Keypad: collapsible via `Show keypad` / `Hide keypad` (state saved); expanded grid has `1`-`9` (`number_1`..`number_9`), `Clear` (`clear`), `0` (`number_0`), `Enter` (`enter`).
- Status card "TV response" shows `state.cecNotice` (Pi ack / honest fallback); empty state says no key sent yet. Header shows Not paired / Connecting… / Connected from `rows` + `controlStatus`.
- Unsupported over CEC: disabled chips Subtitle, Teletext, R, G, Y, B, Picture, Aspect, Sleep, Favourites with note "CEC does not support these keys. They need an IR blaster, which the Pi does not have." Each chip has disabled semantics and content description "<key> — CEC does not support this key".

## CastPanelState APIs used

Already present in current `CastPanelState.kt` (lead's changes):
- `state.tvRemote(action: String)` (line ~1407)
- `state.cecNotice: StateFlow<String?>`
- `state.powerOffPi()` (line ~1632)
- `state.systemBusy` / `state.systemNotice` / `state.cleanPiMemory()` / `state.rebootPi()`
- `state.rows`, `state.controlStatus`

No state/protocol/build file was edited by this agent.

## Style and accessibility

- Material3 tokens only (`onSurface`, `surfaceVariant`, `outline`, `error`, `onSurfaceVariant`); no hardcoded colors, no new fonts, no animations.
- Reuses `GlassCard`, `SquirclePill` (Primary/Secondary), rounded 18 dp key surfaces matching existing app.
- Touch targets: keys min 56 dp tall; 5-across transport keys are ~57 dp wide at 390 dp; pills min 52 dp. Portrait and landscape both scroll vertically inside the existing 640 dp content cap.
- Icons have content descriptions (skip icons); text keys are self-labelled; disabled chips expose disabled + reason.

## Open issues / verification pending

1. **Not built yet** — waiting for lead to free Gradle. Static review only; watch for `Icons.Filled.SettingsRemote` (material-icons-extended) and `rememberSaveable` import.
2. Pi result (`PI-RESULT.md`) confirms every action string the UI sends is in the `CEC_UI_CMDS` whitelist, including `input_select` for Source and `exit` (mapped to `cec-ctl` `back`). `select_av_input` stays the alternate if the Toshiba source list does not open with `input_select`. No UI change needed for the mapping.
3. `tv_on` wake depends on TV accepting CEC `image-view-on`; UI label/status comes from Pi ack. At the time of the Pi test the TV did not acknowledge ANY CEC message (only the Pi LA4 in topology; HDMI connected), so real-TV remote keys, Source and `tv_off`/`tv_on` remain unverified — environment blocker, not a UI/backend defect. Volume still falls back to mpv.
4. Bottom bar now has 5 tabs; needs a quick visual check on the 1840x2944 tablet and 390 dp phone after install.
5. `state.tvRemote` ack text for non-volume actions ("Sent to TV.") depends on lead's `remoteAck`; the UI shows whatever `cecNotice` contains.
