# Android phone use — 0.1.8 alpha

Codex operates apps through Android AccessibilityService and uses Android intents for email, audio files and music apps. Model inference still uses the online AI service.

## Use

1. Install the updated APK. Open **Settings → Tools → Phone control → Accessibility settings**.
2. Enable **Mobile Codex phone control** in Android settings, then return to the app. Some sideloaded installations require the user to allow restricted settings from Android's app information screen first. The app does not bypass this OS permission.
3. Press **Enable phone control** and accept the on-device disclosure. Accessibility access alone does not arm automation. The app explains that screen text/images may be sent to the model and retained in Codex history.
4. Describe the task, for example: “Open Calculator and calculate 125 × 48. Check the result on screen.” In chat, use the control above the composer to continue a conversation with an older tool catalog. The Android voice assistant automatically starts a continuation with the current tools when you send a voice request from such a conversation. The copy preserves the visible history and includes recent text as context for the first request.
5. Use **Stop phone control** floating over the screen or the in-app stop button at any time. Drag the floating button if it covers another app's controls. Stopping control does not delete the conversation or its draft. Chat stop, engine shutdown and connection loss also disarm phone control. A process/service restart requires enabling it again.

If Android reconnects Accessibility during a voice task, Codex can ask for fresh consent in the same turn if you had granted control or the old prompt disappeared before you could answer. Reconnecting leaves control off and invalidates the previous `androidctl` session. A decline, a timed-out prompt or stopping control ends requests for permission in that turn.

If the assistant finishes while another dictation is active, its reply waits until listening ends before it is read aloud. Sending a new voice request, closing the reply card or locking the phone discards the deferred reading.

After speech ends, a system window can temporarily cover the assistant while Android finishes recognition or the account loads. The spoken request waits for the unlocked assistant card to regain focus. If you leave the assistant or lock the phone while it is still waiting, the request is discarded.

Once the assistant starts the voice task, **Stop task** on its card requests interruption. This button also works on the local voice card when Accessibility is unavailable. The floating **Stop phone control** button turns off device control and interrupts the voice task when it belongs to the selected Codex conversation. The card reports the result when the turn ends. An action already dispatched may finish.

The voice card shows short progress updates from Codex. It returns between phone actions once the current screen observation is used or expires and any active gesture finishes, even if Codex has no new update. The assistant reads the final reply aloud.

## Tools

| Tool | Result |
| --- | --- |
| `mobile_phone_status` | Connection, current consent and screenshot capability; can explain setup while disarmed |
| `mobile_phone_apps` | Launchable app labels and package names, using launcher-intent package visibility |
| `mobile_phone_screen` | Current app/window, visible node labels and ids, bounds, physical pixel size, snapshot id; optional JPEG screenshot on Android 11+ |
| `mobile_phone_wait_screen` | Wait for an exact foreground package and optional control, then return a fresh screen tree and snapshot ID |
| `mobile_phone_action` | Tap/long press by node or coordinates; replace node text, select a fragment, type or invoke an action in the focused editor; scroll or swipe; back/home/recents/notifications/quick settings; open an app, web link or workspace file; prepare a file for sharing; control playback in a specific app |
| `mobile_phone_compose_email` | Bring up a prefilled draft in an installed email app for review and sending |
| `mobile_phone_play_audio` | Play an audio file from a folder selected by the user and check playback progress |
| `mobile_phone_open_music` | Launch an Android music app |
| `mobile_phone_now_playing` | Read track metadata and optionally the playback state and controls published by active media sessions |
| `mobile_phone_send_email` | Send one email through the configured SMTP account after a native confirmation |
| `mobile_phone_recognize_music` | Identify nearby music from a short microphone recording through AudD after a native confirmation |

Use **Settings → Tools** to grant the separate Android notification access for the current-track lookup. The app reads media sessions only when requested. If several sessions report playing, it returns each candidate. To check one app, provide its exact package as `package`. When a session reports a position, `reportedPositionMs` shows the value Android supplied. The same lookup is available with the `now-playing` command in the local `androidctl` client.

Pass `includeState: true` to `mobile_phone_now_playing` or `androidctl now-playing` to include active sessions that are paused or stopped. With phone control and notification access enabled, call `mobile_phone_action` or `androidctl action` with `action: "media_control"`, the exact `package`, and one supported `mediaAction` (`play`, `pause`, `next`, or `previous`). Android directs the command to that app's single active session. Read the published playback state or title again to verify the result. For apps with several sessions or no matching control, use their visible playback controls.

For audio inside a private app such as WhatsApp, navigate to the visible message and check the same item's controls or progress after tapping Play. Some apps play audio without exposing a media session. Playback from another app gives no evidence about the requested item.

When the source app lets you share the selected audio through Android, choose **Play audio with Mobile Codex**, then tap **Play**. The card confirms that the file started or finished. Playback is local and uses the read grant from the source app for that file. The assistant can use the same controls during an authorized playback request.

For an audio file in a folder granted through Android's picker, the built-in player reports playback when its position advances or a short file completes. Stop it from the media notification or with **Stop phone control**. If Android blocks starting the built-in player or reports an unsupported format before playback, the tool can open an external player. Inspect that player after a dispatch result to check playback.

Configure an SMTP account and an AudD token in the native dialogs under **Settings → Tools**. Select STARTTLS if your SMTP server requires it, typically on port 587. For implicit TLS, typically on port 465, leave that option unchecked. Both modes validate the server certificate before sending credentials. The confirmation shows the sending account, server, TLS mode and entire email. SMTP acceptance means the server accepted the message for delivery. If the server's final answer is lost, check Sent before trying again.

In a voice task, the assistant can continue after a confirmation for a file deletion, email or music recognition. The result reaches Codex after the confirmation window closes, so it can act on the underlying app in the same turn.

For ambient recognition, grant Android microphone permission and keep the chat or the assistant's recording window visible until capture ends. The confirmation explains that the short recording goes to AudD and may use the configured account's quota. The app holds the recording in memory for this request. Use the Android media-session lookup for tracks playing through headphones.

Actions return whether Android accepted the operation. They do not claim the requested task succeeded. The agent is instructed to inspect the resulting screen and verify the outcome. These tools coexist with the existing file tools, plugins, skills, MCP and shell runtime.

For a tap on a visible label inside a clickable row, Mobile Codex can use the row from the same observation after checking that the label, parent chain and bounds still match. Take a fresh observation if the row changed before the tap.

Use `mobile_phone_wait_screen` after opening an app or starting a transition whose destination is known. Supply the exact `package`. Use `text`, `viewId` or `description` to identify a control, including icons that only expose an accessibility label. On Android 11 and later, `stateDescription` can wait for a state the app exposes on a node. All supplied filters must match the same visible control. Add `enabled: true` to wait until that control is enabled, or `enabled: false` to wait until it is disabled. The default wait is 10 seconds and the maximum is 30. The result is a screen tree without a screenshot. A timeout, revoked phone control or ended turn produces an error.

When Codex requests `mobile_delete` in a direct conversation, the app asks for approval. For a folder, it compares the names, identities and available metadata of its descendants again after approval. Detected changes require a fresh confirmation. Recursive review is limited to 10,000 entries, including the selected folder. For folders selected through Android's picker, the app needs a complete listing and the provider performs the final deletion.

On Android 13 and later, a terminal or custom editor can expose keyboard input even when it lacks an editable accessibility node. Focus the intended editor and read a fresh screen. If `focusedTextInputAvailable` is true, send `insert_text` with that `snapshotId` to insert at the cursor or replace the selection. The screen must report `focusedTextInputMultiline: true` to include LF line breaks. Other focused connections, including raw terminals, accept text without line breaks. The action commits text without invoking a submit action. A change in focus, selection or multiline capability invalidates the binding. Password editors are excluded. The same action works with the local `androidctl action` command.

To correct part of an existing text, focus an editor whose screen node reports `canSelectText`. Call `select_text` with the current `snapshotId`, the editor `nodeId` and the exact fragment as `text`. The fragment must be visible in the observation and occur once in the text Android exposes for the editor. Selection uses whole characters and reports `selectionStart` and `selectionEnd` as UTF-16 offsets. Read again and verify both the selection and the unchanged text. Then call `insert_text` with the new snapshot and the replacement. Use `androidctl action` for the same sequence from a shell.

Read the screen again after typing. If the task calls for submitting or invoking an editor action, use `editor_action` with the fresh `snapshotId` and the exact `focusedEditorAction` as `editorAction`. A raw editor can report `enter`, which delivers one newline through the captured connection. A standard editor can report an action such as `search`, `next` or `done`. Check the result on screen after dispatch. This action is also available through `androidctl action`.

For shell workflows, append `wait-screen` to the `androidctl` arguments returned by `mobile_phone_status`. It accepts the same filters as `mobile_phone_wait_screen`. The command returns a fresh screen tree and `snapshotId` for the next action. If the next action rejects the snapshot because the screen changed again, wait for the same control and use the new result. Timeout or revoked phone control returns a nonzero exit code so a dependent shell step can stop.

To inspect a screenshot in a local shell workflow, append `screen --screenshot-file ./screen.jpg` to the `androidctl` arguments from the app's private workspace. The command saves a private JPEG at the new path and returns its `screenshotFile` alongside the screen tree and matching `snapshotId`. An existing destination or an unavailable screenshot makes the command fail. The ordinary `screen` command still returns the tree, and `{"screenshot":true}` requests an image in the JSON response.

To open a requested web link from Android or from a terminal workflow, use `mobile_phone_action` or `androidctl action` with `{"action":"open_url","url":"https://example.com/path"}`. Pass the URL as data, including when it comes from SSH. Android opens the browser or app that handles the link. Inspect the screen to check the result.

To open a document or media file, use `mobile_phone_action` or `androidctl action` with `{"action":"open_file","path":"reports/result.pdf"}`. Save terminal output in the active workspace and pass the exact relative path. Android gives the chosen viewer temporary read access to that file. Inspect the viewer to check the result.

To prepare a requested attachment, use `mobile_phone_action` or `androidctl action` with `{"action":"share_file","path":"reports/result.pdf"}`. For several attachments together, pass `paths` instead of `path`, for example `{"action":"share_file","paths":["reports/result.pdf","screen.jpg"]}`. Every path must be a readable supported file in the active workspace. The list accepts up to 16 files. Android opens one Sharesheet after validating the whole selection and waits for a target, even if only one app can handle it. Inspect the screen. The chosen app handles any further steps.

To bring a file into Codex from another app, choose **Save to Mobile Codex** in Android's Sharesheet, then **Save file**. The card shows the relative path of the local copy in the default **Codex** workspace. Use that workspace to open the `shared/` path from the terminal or ask the assistant to work with it. The import accepts one granted file up to 128 MiB and gives repeated filenames distinct paths.

## Behavior and boundaries

- UI changes invalidate observations. Node/coordinate actions require the most recent snapshot, correct app/window, screen size and a capture less than 30 seconds old. Nodes must still be enabled, visible, refreshable and in the same bounds. Each action consumes its observation; the next screen action needs another observation. A stale observation reports an error rather than guessing a target.
- Coordinates use physical screen pixels, matching screenshot dimensions. Returned `stopButtonBounds` marks the emergency control's occupied area. Gestures through this area are rejected so the agent cannot operate its own stop control. Android's default display is the screenshot/gesture target; external-display automation is not implemented.
- Android actions are bound to their originating Codex turn and the phone control permission active when the request arrived. A turn that has ended or been stopped cannot dispatch new actions, and stopping and re-enabling control cancels requests queued under the earlier permission. An Android gesture already dispatched may finish its remaining duration (at most 2 seconds).
- Screen events only invalidate node references. Their contents are not logged, continuously recorded, or automatically sent anywhere. Screen data is read when the enabled agent invokes the tool.
- Visible password fields are redacted in the node tree and suppress that observation's screenshot. Protected screenshot requests follow Android's restrictions. The service never unlocks the phone. Android can decline screen capture or withhold nodes; the result explains that limitation.
- The app does not add observation screenshots to the generated-image gallery. App-server/provider history may retain tool inputs/outputs. This is disclosed before enabling and is not an ephemeral/no-retention promise.
- The selected read-only permission policy allows observation but rejects `mobile_phone_action`. Enabling control is only a native UI operation, not a model tool. Model instructions require staying within the user-requested task and confirming consequential actions unless already explicitly authorized.
- Android 10 supports node inspection and gestures. The Accessibility screenshot API is available on Android 11 and later. Apps using custom canvases may expose few usable nodes; screenshots/coordinate gestures help on supported versions.
- Device/OEM battery management and permission changes can interrupt the service. Pending requests fail and consent is revoked on disconnect. No background recorder, startup receiver, or automatically rearmed permission is installed.

## Verification

Automated coverage includes revocation/re-enable generations, actual Android global-action dispatch, cancellation before main-thread dispatch, stop/re-enable overlay cleanup, stale app/window/rotation references, coordinate bounds, password redaction, disabled-service handling, retained file tools, new-thread tool registration, old-thread messaging, screenshot-gallery separation, native consent cancellation, and the UI emergency stop preserving a draft. Native phone tests run against Android API 29 and 35 with Robolectric.

On a physical device verify: service enable/disable, consent cancellation, Calculator task, node text replacement, scroll/swipe, rotation between observation and action, Home/Back, screenshot restrictions, password fields, immediate stop during a model task, force-stop/relaunch default-off, notification shade, and Samsung background limits. Automated tests do **not** establish these real-device results.

Primary API references:
- https://developer.android.com/guide/topics/ui/accessibility/views/service
- https://developer.android.com/reference/android/accessibilityservice/AccessibilityService
- https://developer.android.com/reference/android/accessibilityservice/AccessibilityServiceInfo
