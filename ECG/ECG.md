# ECG Streaming Mode Specification

## 1. Purpose

Add a dedicated ECG streaming mode for viewing and optionally recording raw
Polar H10 ECG data. ECG mode is not an HRV session and must not calculate,
store, or display HRV or other derived biofeedback metrics.

The only non-ECG value displayed is the heart rate reported natively by the
H10, received from its approximately 1 Hz heart-rate stream.

## 2. Entry Point

- Add an **ECG** button on the application's main screen.
- Reorganize the affected home-screen rows as follows:
  - current Find RF row: **Find RF** on the left and **Live Metrics** on the
    right
  - next row: **Full Report** on the left and **ECG** on the right
- The two rows use equal-width action cards with the existing home-screen
  styling, spacing, icon, and color conventions.
- Pressing **ECG** opens the dedicated ECG screen.
- ECG mode requires an available Polar H10 connection.
- If the sensor is unavailable or disconnected, the screen must present an
  actionable connection/stream error and must not display stale data as live.

Home-screen arrangement reference: `home-screen-mockup.svg`.

ECG-screen presentation references: `ecg-screen-landscape-mockup.svg` and
`ecg-screen-portrait-mockup.svg`.

## 3. Data Acquisition

- Stream raw ECG samples at the maximum Polar H10 ECG rate of 130 Hz.
- Do not feed ECG-mode samples into `HrvProcessor` and do not calculate:
  - HRV metrics
  - RR interval statistics
  - respiration
  - coherence
  - signal-quality metrics derived by the existing HRV processing pipeline
- Obtain displayed heart rate directly from the H10 heart-rate stream. Do not
  calculate heart rate from R peaks or ECG samples.
- Acquisition continues while the plot is paused, while the app is in the
  background, and while the phone is locked.
- A single ECG acquisition owner must survive ECG-screen recomposition and
  orientation changes. Rotation must not create duplicate Polar ECG stream
  subscriptions.

## 4. ECG Circular Buffer

### 4.1 Capacity

- Store ECG samples in a fixed-capacity circular buffer.
- The buffer duration must be configurable as a variable.
- Initial buffer duration: 60 seconds.
- At 130 Hz, the nominal 60-second capacity is 7,800 samples.
- The buffer stores integer sample values without an individual timestamp for
  every sample.

### 4.2 Time indexing

- Maintain compact timing metadata for each continuous data segment rather
  than timestamps for every sample.
- A segment contains, at minimum:
  - timestamp of its first retained sample
  - starting sample/sequence index
  - expected sample rate
- Calculate a sample timestamp from the segment start timestamp and its
  offset at the nominal 130 Hz rate.
- Preserve sufficient continuity metadata to locate samples and plot time
  gaps correctly as the circular buffer wraps.

### 4.3 Packet loss and discontinuities

- Compare incoming Polar sample timestamps/sequence progression with the
  expected 130 Hz progression.
- A mismatch that indicates lost samples creates a discontinuity record.
- Do not compress time across a discontinuity and do not draw a connecting
  line across the gap.
- Keep discontinuity information while any related samples remain in the
  buffer.
- If a gap extends beyond retained-buffer history, only the retained portion
  and its timing boundary need to be represented.

## 5. Plot

### 5.1 Visual design

The attached reference image is inspiration for the presentation:

- A large line graph is the dominant element, nearly edge-to-edge.
- Use a light plotting background.
- Use a fine, low-contrast ECG grid and sufficient axis/grid labeling to
  orient the viewer without clutter.
- Draw the ECG waveform in bright blue.
- Display the latest H10 heart-rate value prominently at the top-left of the
  plot in large red text.
- Do not include HRV cards or other analytics.
- Ignore the star and pencil seen in the reference image.
- A vertical-axis value scale may be fixed or autoscaled; the initial
  implementation target is a stable fixed scale unless later UX testing calls
  for autoscaling.

### 5.2 Live drawing and scrolling

- Initially draw incoming samples from left to right until the trace fills the
  allotted graph area.
- Once the plot is approximately 80% full, advance the plot in
  heartbeat-sized steps:
  1. shift the waveform left by one heartbeat;
  2. draw the next heartbeat's incoming samples;
  3. repeat for subsequent heartbeat boundaries.
- Heartbeat boundaries and scroll duration may use the native H10 HR/RR
  timing, but must not invoke the HRV processing pipeline.
- When incoming ECG data stops, continue advancing the plot in time while
  leaving the affected interval blank.
- Never fabricate waveform samples during a stream gap.
- Never connect valid samples across a detected discontinuity.

### 5.3 Lifecycle behavior

- Plot rendering stops when the app is in the background or the phone is
  locked.
- Acquisition continues in that state, and an active recording also
  continues.
- On return to the foreground, resume rendering with the latest realtime
  data.
- If plotting was paused or acquisition was stopped, foregrounding displays
  the latest retained data for that mode.

## 6. Controls and States

### 6.1 Plot/Pause control

- Provide a **Plot/Pause** control.
- When the plot is active, the control is labeled **Pause**.
- When plotting is paused, the control is labeled **Plot**.
- Pause freezes only plotting.
- ECG acquisition and active recording continue while plotting is paused.
- Samples acquired during a pause remain in the circular buffer.
- Plot resumes at the latest realtime data.

### 6.1.1 ECG and H10 stream status

- The flashing heart icon indicates native H10 heart-rate packet activity.
- The text label **ECG** indicates ECG acquisition packet status:
  - green when ECG packets have arrived within the ECG activity timeout;
  - red when no ECG packet has arrived within that timeout.
- The ECG activity timeout is 1 second.
- Pausing plotting does not change ECG streaming status when acquisition
  remains active.

### 6.2 Stop

- Provide a **Stop** control next to Plot/Pause.
- Stop:
  - ends ECG acquisition;
  - finalizes an active recording;
  - retains the circular buffer for inspection until the ECG session is
    discarded;
  - leaves the latest retained waveform visible.
- Stop is distinct from Plot/Pause and is distinct from stopping recording with
  the Record control.

### 6.3 Record

- Provide a toggle-style **Record** control.
- While not recording, pressing Record:
  - starts a new recording file;
  - retroactively writes the existing circular buffer, beginning with its
    oldest retained sample;
  - continues writing new samples as they arrive.
- Pressing Record while recording:
  - stops and safely finalizes the current file;
  - does not stop ECG acquisition or plotting.
- Pressing Record again after recording has stopped:
  - creates a new timestamped file;
  - again begins with the currently retained buffer contents;
  - does not append to a prior recording.
- Recording behavior follows transport state (no new samples while transport is paused).
- Recording continues in the background and while the phone is locked.

## 7. Recording File

### 7.1 Location and naming

- Store recordings in the app-specific external-storage directory:

  `Android/data/com.hrv.biofeedback/files/ecg_data/`

- Programmatically, this is the application's external files directory with
  the `ecg_data` child directory.
- Create the directory if necessary.
- Filename format: `yyyymmdd-hhmmss.bin`.
- Generate the filename using the device-local date and time when Record is
  pressed.
- Files are separate recordings and are never reopened for append after
  recording is stopped.

### 7.2 Binary format

Each recording contains:

1. An 8-byte signed Unix epoch timestamp in milliseconds, little-endian.
2. Consecutive 3-byte signed, two's-complement ECG samples, little-endian.

The timestamp identifies the actual timestamp of the first sample written,
which is the oldest available buffered sample when retroactive recording
begins. It is not necessarily the time when Record was pressed.

The implicit file format constants are:

- sample rate: 130 Hz
- sample type: signed 24-bit integer
- sample byte order: little-endian
- no per-sample timestamp

### 7.3 Missing data

- When writing retroactive or live data, preserve elapsed time.
- Replace every expected-but-missing sample caused by a detected
  discontinuity with a 24-bit signed zero sample.
- Large gaps therefore produce the required number of zero samples rather
  than shortening the file.
- Write and flush data incrementally rather than waiting for recording to
  finish.
- Safely finalize the file on recording stop, ECG-mode stop, controlled
  navigation away, or normal app/process shutdown where Android permits it.

## 8. Paused and Stopped Plot Inspection

Chart gestures are enabled in Live, Paused, and Stopped plot states.

- Gestures do not change ECG transport state or plot pause state.
- Entering plot Paused is done by the Plot/Pause control, not by chart
  gestures.
- While paused or stopped:
  - a two-finger pinch zooms/unzooms the X-axis;
  - a one-finger horizontal drag pans horizontally through retained data.
- In Live mode, the beginning of a pan or pinch is the user action that pauses
  plotting. The gesture then controls the same viewport in Paused state.
- In Stopped state, the gesture remains in Stopped state and does not restart
  acquisition.
- A two-finger pinch zooms/unzooms the X-axis.
- A single-finger left/right drag pans horizontally through retained data.
- Gestures affect only the viewport, not the acquisition stream, buffer, or
  recording.
- Panning is bounded by the data currently retained in the circular buffer.
- Rotation must preserve pause state, stop state, zoom, and the selected
  viewport where practical.

## 9. Orientation and Layout

- The ECG screen automatically follows portrait and landscape phone
  orientation.
- Portrait and landscape layouts share the same ECG session, acquisition
  stream, circular buffer, and recording state.
- The chart receives the dominant screen area in both orientations.
- In landscape, maximize chart width and height while keeping Plot/Pause,
  Stop, Record, and heart rate accessible.
- Orientation changes must not restart acquisition, create duplicate stream
  collectors, or interrupt recording.

## 10. Foreground Service and Notifications

- Extend the existing foreground-service architecture or provide an equivalent
  ECG-specific lifecycle owner.
- While ECG acquisition is active in the background, show an ongoing
  notification identifying active ECG streaming.
- The notification should distinguish whether recording is active.
- The notification must return the user to the ECG screen.
- The service owns background continuity; the UI observes data and renders it
  only while foregrounded.

## 11. State Model

| State | ECG acquisition | Recording | Plot rendering | Pan/zoom |
|---|---:|---:|---:|---:|
| Live | Running | As toggled | Realtime | Disabled |
| Paused | Paused | No new samples written | Frozen | Enabled |
| Stopped | Stopped | Finalized/stopped | Latest retained data | Enabled |

Background and phone-lock behavior is independent of the plot state:
acquisition and active recording continue, while rendering remains stopped.

## 12. Error Handling

- Surface ECG stream start failures and disconnects in the ECG UI.
- Continue advancing the plot's time axis after a data interruption, without
  drawing line segments through missing time.
- Surface recording creation/write/finalization failures to the user.
- A recording failure must not silently leave the user believing a valid file
  is still being written.
- Recovery and resubscription must create a discontinuity boundary rather than
  concatenate pre-disconnect and post-reconnect samples as continuous data.

## 13. Acceptance Criteria

- Pressing **ECG** opens a dedicated ECG screen.
- ECG-mode processing does not execute the HRV metrics pipeline.
- Raw ECG is consumed at 130 Hz and the displayed HR comes from the H10's
  native HR stream.
- The blue waveform, grid, and large red HR presentation resemble the supplied
  reference.
- Live scrolling advances in heartbeat-sized steps after approximately 80%
  of the plot width is occupied.
- Stream interruptions produce visible gaps and preserve elapsed-time
  alignment.
- Plot/Pause freezes or resumes plotting only; it does not stop ECG acquisition.
- Stop ends acquisition and preserves buffered data for inspection.
- Pinch zoom and horizontal pan automatically pause a live plot; they remain
  available in Paused and Stopped states.
- The 60-second circular buffer requires no per-sample timestamp and correctly
  survives wraparound and discontinuities.
- Starting recording writes the current buffer before live samples.
- Stopping recording does not stop acquisition or plotting.
- A later recording starts a new file and includes the then-current buffer.
- Files use the specified app-specific external-storage path, name, timestamp,
  24-bit sample encoding, and zero-filled gaps.
- Acquisition and active recording continue in the background/lock state.
- Returning to the foreground shows the latest data without replay lag.
- Portrait/landscape rotation preserves state and does not duplicate Polar
  subscriptions.

## 14. Staged Implementation and Test Plan

Implement and validate the feature in the following order. Each stage should
be merged or checkpointed only after its stage-specific tests pass, so later
work does not depend on an unreliable acquisition or persistence foundation.

### Stage 1 — Core ECG models and timing primitives

Implement the ECG-only domain types and pure-Kotlin time/indexing logic:

- ECG stream state and error state
- plot state: Live, Paused, Stopped
- recording state: Idle, Recording, Error
- configurable ECG buffer duration and 130 Hz sample-rate constants
- continuity segment and discontinuity metadata
- sample-index-to-timestamp and timestamp-to-index calculations

Tests:

- nominal timestamp progression at 130 Hz
- sample timing before and after a discontinuity
- large time gaps
- configuration boundaries and invalid/zero durations
- 24-bit signed value range and encoding boundaries

### Stage 2 — Circular ECG buffer

Implement a fixed-capacity circular buffer without per-sample timestamps:

- efficient append and wraparound
- compact segment metadata
- oldest/latest sample access
- immutable viewport snapshots
- retention of discontinuities intersecting buffered data
- eviction behavior when old segments or gaps leave the window

Tests:

- buffer sizes below, equal to, and above 60 seconds
- append/read correctness across multiple wraparounds
- timestamp lookup at first, middle, last, and segment-boundary samples
- gap separation and no synthetic samples for missing intervals
- memory/structure checks proving timestamps are not stored per sample

### Stage 3 — Polar ECG acquisition owner

Add the ECG-session owner independently of existing `HrvProcessor` usage:

- obtain one 130 Hz ECG stream from the Polar data source
- obtain H10-native HR separately
- feed incoming samples into the circular buffer
- detect packet/sample discontinuities
- publish throttled snapshots suitable for Compose
- stop and restart without joining disconnected periods
- expose explicit acquisition and stream-health errors

Tests:

- fake `HrDataSource` streams deliver the expected state and samples
- no call path reaches `HrvProcessor` from ECG mode
- H10 HR values are passed through unchanged
- stream completion/error enters the correct error state
- repeated start calls do not create duplicate collectors
- reconnect/restart creates a discontinuity

### Stage 4 — Recording encoder and file writer

Implement the ECG binary writer before connecting it to the foreground
screen:

- create app-specific external `ecg_data` directory
- generate `yyyymmdd-hhmmss.bin`
- write 8-byte little-endian initial timestamp
- write 3-byte little-endian signed samples
- zero-fill known missing sample slots
- copy buffered history before live appends
- flush incrementally and finalize safely
- report file creation/write/finalization errors explicitly

Tests:

- verify complete binary layout byte-for-byte
- verify positive and negative 24-bit sign encoding
- verify initial timestamp equals the oldest written sample
- verify retroactive buffer is written in chronological order
- verify live append follows retroactive output without duplication
- verify zero-fill count for packet gaps
- verify stop/start Record creates a new file
- verify failures produce Recording/Error state and an incomplete-recording
  cannot appear successful

### Stage 5 — Foreground service and lifecycle ownership

Move acquisition and recording ownership behind a lifecycle-safe foreground
service/session coordinator:

- ECG-specific notification and return-to-screen action
- stream, record, pause, and stop commands
- background/lock continuation
- foreground observer for plot rendering only
- service shutdown/finalization behavior
- restore UI state after process/activity recreation where Android permits

Tests:

- acquisition continues after `onStop`
- rendering updates cease in the background
- foreground return publishes the latest buffered data
- recording continues in background
- stop finalizes recording and terminates collection
- configuration/rotation changes do not duplicate streams

Device checks:

- phone lock/unlock
- app background/foreground
- Android notification behavior
- battery-saving/background restriction behavior on the target test phone

### Stage 6 — ECG chart renderer

Add a performant ECG chart over immutable buffer snapshots:

- light grid and bright-blue line
- red H10 HR overlay
- disconnected segments rendered as separate paths
- blank time interval during stream loss
- left-to-right initial fill
- approximately 80% live threshold
- heartbeat-sized left-scroll increments
- viewport scaling and coordinate conversion
- throttled rendering at a stable frame rate

Tests:

- x-coordinate timing is stable across discontinuities
- no connecting path across gaps
- first samples begin on the left and latest samples approach the right
- shift occurs only after the selected 80% threshold
- one scroll step consumes one heartbeat interval
- no waveform line is rendered for missing stream time
- HR overlay displays the native HR without ECG analysis

### Stage 7 — Pause, stop, zoom, and pan

Connect chart interaction state:

- Plot/Pause changes plot rendering only
- Plot restarts plotting and jumps to latest samples
- Stop freezes acquisition and leaves retained data inspectable
- gestures affect viewport only and do not change transport state
- horizontal X-axis pan is bounded by buffer history
- two-finger pinch changes X-axis scale only
- preserve viewport/zoom through rotation

Tests:

- acquisition and recording counters continue during pause
- paused chart snapshot remains unchanged
- resume selects the latest data
- Stop does not erase the buffer
- pan cannot exceed retained bounds
- pinch enforces defined minimum/maximum time windows
- beginning drag/pinch in live mode first pauses plotting, then applies the
  gesture

### Stage 8 — Home navigation and ECG screen layouts

Wire the feature into the application UI:

- add the ECG route and screen
- reorganize home cards into:
  - Find RF | Live Metrics
  - Full Report | ECG
- implement the 9:18 portrait design with controls below the plot
- implement the 18:9 landscape design with controls on the left
- preserve informational text at the bottom
- enable automatic orientation handling
- add connection-required and stream-error UI
- return to the ECG screen from its foreground notification

Tests:

- home action labels and ordering match the documented mockups
- ECG route opens only from the ECG button
- portrait control placement matches the portrait mockup
- landscape controls move to the left
- rotation preserves session state and recording
- error UI distinguishes sensor, stream, and recording failures

### Stage 9 — End-to-end integration and physical-device validation

Run the complete feature against a real Polar H10:

- sustained 130 Hz ECG acquisition
- native 1 Hz HR display
- no HRV/DSP pipeline execution
- heartbeat scrolling
- 60-second rollover
- simulated and natural packet loss
- record-on/record-off/new-record cycles
- backgrounding and lock/unlock
- portrait/landscape transitions
- chart pause, resume, zoom, and pan

File validation:

- export or access the generated test files using Android tooling
- verify directory, filename, header timestamp, 3-byte samples, and zero gaps
- compare known generated sample/gap sequences with decoder output
- confirm file duration corresponds to the acquired timeline

Performance validation:

- sustained streaming for at least 15 minutes without UI jank
- no unbounded memory growth
- no duplicate sample collectors after repeated rotations
- recording does not cause dropped plot or acquisition samples
- foreground service remains active through lock/background transitions

### Stage 10 — Final hardening and release checks

- run targeted unit/integration tests from all stages
- run the existing regression test suite
- build debug and benchmark/release variants
- inspect Android permissions and notification requirements
- verify no unrelated session export/storage behavior regressed
- remove temporary diagnostics and dead experimental code
- update project documentation if implementation choices refine this
  specification

## 15. Implementation Dependencies

- Stages 1-4 are prerequisites for the end-to-end recording feature.
- Stage 5 depends on a working acquisition and recording coordinator.
- Stage 6 depends on buffer snapshots and discontinuity metadata.
- Stage 7 depends on the chart viewport abstraction from Stage 6.
- Stage 8 can begin with presentational scaffolding, but final wiring depends on
  Stages 3, 5, and 7.
- Stage 9 must use a real Polar H10; fake streams can validate protocol logic
  but cannot validate sustained BLE behavior.

## 16. BLE Disconnect and Automatic Recovery

ECG acquisition distinguishes a temporary data-stream stall from a BLE
connection loss:

1. **Stream stalls**
   - A 5-second ECG or HR packet stall restarts only the stalled stream.
   - The BLE connection remains active.

2. **Desired-device tracking**
   - The H10 device ID is retained as the desired ECG device.
   - The desired ID is cleared only by an explicit user Disconnect.

3. **Stop button**
   - Stop cancels ECG/HR collection and stream/restart jobs.
   - Stop does not disconnect the H10 or clear the desired device.
   - The H10 remains connected and ready; app collection stays stopped.

4. **Actual BLE disconnect**
   - The ECG owner enters a reconnecting/acquisition-starting state instead of
     terminal error.
   - Active recording remains available and is finalized normally on an explicit
     Stop or app shutdown, not solely because BLE disconnected.
   - Buffer data before the disconnect remains retained.

5. **Serialized recovery**
   - Only one reconnection job and one ECG/HR collector per channel may run.
   - Pending stream-start/restart work is canceled before recovery restarts.

6. **Reconnect states**
   - UI state distinguishes reconnecting/starting from stopped and streaming.
   - Recovery warnings do not become permanent manual-reconnect requirements.

7. **Polar online-streaming readiness**
   - `FEATURE_POLAR_ONLINE_STREAMING` is the Polar SDK feature readiness state
     for live ECG/ACC-style data streams.
   - After reconnecting, the implementation waits for this feature to become
     ready for the exact H10 device ID.
   - Readiness is checked with `isFeatureReady(...)` and/or the SDK
     `bleSdkFeatureReady(...)` callback, with a bounded timeout.
   - ECG and HR collection start once readiness is confirmed.
   - Reconnection/recovery does not calculate metrics or change the 130 Hz ECG
     acquisition contract.

8. **Unsupported/Bluetooth-off states**
   - Bluetooth-off and unsupported-device states stop automatic reconnect
     retries and surface a clear warning.
   - A recovered Bluetooth state or a new explicit ECG start resumes retries
     for the retained desired device.

## 16. Implementation Deviation Log

This section records choices that differ from or refine the original plan while
Stages 1-6 are being implemented.

### Polar Timestamp Handling

- The original plan described ECG timestamps as nanoseconds but did not name
  the Polar epoch.
- Implemented timestamps retain Polar's **nanosecond representation relative
  to 2000-01-01 UTC**.
- Recording headers convert that timestamp to the 8-byte Unix epoch
  millisecond value required by the `.bin` format.
- The conversion is centralized in `EcgTimeIndex` and has unit coverage.

### State and Buffer Publishing

- Buffer snapshot publication is immediate on ECG sample arrival.
- The Stage 6 implementation uses immutable snapshots for rendering, but no
  wall-clock throttle is applied to the domain state yet.
- If UI performance requires it, throttling can be introduced at the chart
  observer or rendering layer without changing buffer contents.
- Pausing and resuming plot state does not cancel or pause either Polar stream.

### Acquisition Completion

- A normally completed ECG flow is treated as a stream ending, preserving the
  retained buffer and latest plot state.
- Throwing stream errors and sensor-disconnect states remain explicit
  acquisition errors.
- `Stop` remains a separate, intentional acquisition stop and cancels the
  ECG/HR collectors.

### Recording Location and Filename

- Save-path logic now depends on Android version:
  - **Android 10+ (API 29+)**: files are created through `MediaStore.Downloads`
    under relative path `Download/HRVBioFeedback/ecg_data/`, which makes them
    user-visible in Files.
  - **Android 8/9 (API 26-28)**: files are written to public Downloads path
    `Download/HRVBioFeedback/ecg_data/` using direct file APIs.
  - On Android 8/9, recording start requires `WRITE_EXTERNAL_STORAGE` runtime
    permission; if not granted, recording is not started until permission is
    granted.
- Files use `yyyyMMdd-HHmmss.bin`, where `yyyyMMdd` is the date and `HHmmss`
  is local record-start time.
- If the base filename already exists, recording now creates
  `yyyyMMdd-HHmmss (2).bin`, then `(3)`, and so on until an unused filename is
  found.

### Recording Writer

- When live sample indices are not consecutive, the recorder writes the larger
  of:
  - the missing-index count; and
  - the timestamp-derived missing-sample count.
- This is a conservative choice intended to preserve elapsed time if Polar
  sample indices and timestamps disagree.
- Recording start writes the complete retained snapshot first, then appends
  only later live samples.
- Recording stop flushes and syncs the file before closing it.
- A live recording write failure is surfaced in recording state, rather than
  silently continuing.

### Current Chart Viewport

- The original plan called for a live viewport without fixed durations.
- The current implementation derives live-window duration from the actual ECG
  plot width and height rather than using a fixed portrait or landscape value.
- The 1–5 ratio-based design is implemented as follows:
  1. The chart reports its live plot width and height after layout.
  2. The planner calculates `plotWidthPx / plotHeightPx`.
  3. An 8-second portrait reference window is scaled proportionally against
     the reference ECG plot aspect ratio.
  4. The resulting live-window duration is clamped to 12–30 seconds.
  5. The viewport recalculates after orientation or chart-size changes.
- The portrait reference ratio comes from the supplied portrait mockup
  (`438 / 696`, approximately `0.629`) and is not based on the phone's physical
  screen dimensions.
- The clamp deliberately removes unrealistic durations for unusually narrow
  or unusually wide devices.
- `setPlotAspectRatio()` and `setPlotSize()` are the layout-facing entry
  points. `setOrientation()` remains available for orientation-only callers,
  but actual plot dimensions should be preferred because they are more
  accurate across different phones and safe-area layouts.
- The clamp is intentionally applied after ratio scaling, so common portrait
  and landscape layouts receive useful values while extreme layouts remain
  bounded.
- Live heartbeat scrolling still uses the 80% threshold and native H10 RR
  interval when available, with native HR converted to an RR approximation as
  fallback.

### Chart Scale

- The chart now derives its Y scale from the visible in-viewport ECG samples.
- It first removes the live DC baseline by centering around the in-viewport
  mean voltage.
- It then applies autoscale with headroom: half-range is
  `max(1500 uV, maxDeviationFromBaseline * 1.15)`.
- Left-axis labels are generated from the active plotted range (in mV), so
  labels now match the real plotted values.

### Native Heart Rate

- The chart displays the latest H10-native HR notification unchanged.
- No ECG R-peak detector or calculated heart rate is used.
- HR for ECG mode is sourced from passive H10 HR notifications (callback path),
  so ECG mode does not rely on starting a separate active HR stream session.
- Each HR notification packet (including repeated unchanged BPM values) is
  propagated to ECG mode, preserving 1 Hz liveness even when BPM is stable.
- Where the H10 HR packet includes RR intervals, the latest native RR interval
  is retained for heartbeat-sized viewport scrolling. Otherwise, RR timing
  falls back to 60,000 divided by the native HR.
- HR stream startup failures now surface explicit acquisition errors (including
  "possibly in use by another device/app" for contention-like failures).
- If no HR packet is received for more than 5 seconds during collection, ECG
  mode raises an on-screen warning and retries HR collection without stopping
  ECG acquisition/plotting.
- ECG stream startup failures now surface explicit acquisition errors
  (including "possibly in use by another device/app" for contention-like
  failures).
- If no ECG packet is received for more than 5 seconds during collection, ECG
  mode shows an on-screen warning and automatically retries ECG collection.
- Auto-retry is coordinated by a shared stream restart path for both HR and ECG
  channels, with a minimum 3-second backoff before each retry attempt.
- The ECG top-bar status text is always **ECG** and is color-coded from observed ECG packet
  arrival timing:
  - green when ECG packets have arrived within the last 1 second while
    acquisition is streaming;
  - red when packet arrival is stale beyond 1 second.
- A red heart icon is shown to the left of ECG for 500 ms after each
  received HR packet, then hidden until the next HR packet.

### Stage 8 UI Integration

- The ECG route is registered at `ecg` and is opened from the main-screen ECG
  card.
- The main-screen card layout is:
  - Find RF | Live Metrics
  - Full Report | ECG
- The ECG screen has:
  - the large chart;
  - the native H10 HR/BPM overlay;
  - Plot/Pause, Stop, and Record controls;
  - recording status text with live `hh:mm:ss` duration updates at 1 Hz while
    recording;
  - portrait controls below the chart;
  - landscape controls in a left-side rail.
- A `EcgViewModel` observes the singleton `EcgSessionCoordinator`; it does not
  own or restart Polar stream subscriptions.
- Entering the ECG screen starts ECG acquisition only when the sensor is
  connected; otherwise the screen shows a connect-sensor prompt and keeps ECG
  acquisition stopped.
- The connect-sensor prompt is an explicit button that routes directly to the
  device-connection screen.
- Leaving the screen while acquisition remains active does not cancel the
  foreground service on that screen's composition-disposal callback.
- The foreground notification currently reopens `MainActivity`; direct
  notification routing to the `ecg` route is a release-hardening follow-up
  rather than a dependency of the chart-domain implementation.
- The notification text distinguishes ECG-only streaming from active recording.
- The Plot/Pause control is labeled **Pause** while plotting and **Plot** while
  plotting is paused.
- Pressing Plot from a paused state resets the live viewport to the newest
  retained buffer tail before plotting continues.
- The ECG Record control now uses a circular record icon.
- The Home screen ECG card now uses a heart icon.

### Sensor-Connection CTA Alignment Across Modes

- Connection warnings on screens launched from the Home menu now use explicit
  "Connect sensor first" buttons that navigate directly to the
  Device Connection screen.
- This behavior is now aligned across ECG, Live Metrics, RF Assessment,
  Guided Training, Advanced Training, and Morning Check entry states.

## 17. Stage 9 Validation Status

### Automated Validation Completed

- Full `debug` unit test suite: passed.
- ECG domain tests for acquisition, buffer, timing, recording, viewport, and
  gesture behavior: passed.
- Debug APK build: passed.
- Benchmark APK build: passed, including R8/minification and vital lint.
- Diff whitespace check: passed.
- Source audit confirmed that ECG-mode domain code has no reference to
  `HrvProcessor`, HRV metric calculation, or ECG-driven R-peak/HR calculation.
- App manifest and foreground-service wiring confirm:
  - `connectedDevice` foreground-service type;
  - ECG foreground start/stop actions;
  - app-specific external `ecg_data` directory resolution.

### Device Validation Still Required

Stage 9 cannot be completed without an installed app build and a real or
instrumented Polar H10. The following checks remain:

- sustained 130 Hz ECG delivery and native 1 Hz HR delivery;
- real Polar epoch timestamp and packet-gap behavior;
- 60-second circular-buffer rollover;
- natural and induced packet-loss discontinuities;
- retroactive recording, Record/Stop Record, and new-file cycles;
- app-specific external-storage file visibility and binary decoding;
- background and locked-phone acquisition/recording;
- portrait/landscape rotation and retained recording state;
- plot/pause, gesture-to-Pause, Stop, pan, pinch, and viewport bounds;
- 15-minute memory/performance and duplicate-subscription checks;
- foreground notification behavior and battery/background restrictions.

Until these checks are run on target hardware, Stage 9 is **partially
complete**: build, unit logic, and source integration are validated, while
live BLE, lock, storage-device, and sustained-performance behavior is pending.
