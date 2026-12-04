# MCP Tool Contract

The MCP server is the AI-facing interface. Tools below match the implemented Python MCP server.

## How calls are paced (important for agents)

- **One at a time per phone**: the gateway queues calls for a device and runs them in arrival order. A control followed by a capture, or two parallel calls, both complete; neither fails because of the other.
- **Capture cooldown waits instead of failing**: a capture within ~1.5 s of the previous one (or ~1 s after a failed command) waits for the remainder.
- **Flood protection**: more than 4 waiting calls, or a wait longer than the call's timeout, returns `RATE_LIMITED`. Wait for earlier results; do not retry in a loop.
- **Deadlines everywhere**: each command carries a deadline the phone enforces; a stuck camera is reopened after 20 s. The AI always gets an answer.
- **Offline / timeout**: `DEVICE_OFFLINE` or `REQUEST_TIMEOUT` means the phone is unreachable or busy; wait and call `camera_list` again.
- **Gateway down**: `GATEWAY_UNAVAILABLE` means the gateway daemon (`android-camera-mcp gateway` / `python main.py gateway`) is not running.
- **Timing line**: image and control results end with `(total … ms, queued … ms, phone … ms, transfer … ms)`.

The server's MCP `instructions` tell the agent to call one tool at a time and look at each image before deciding the next action.

## Device tools

### `camera_list`
Connected agents, online/stale status, app version, state, active camera, camera ids with facing, controls of the active camera, active stream, battery and thermal status.

### `camera_info`
Input: `device_id`
Full capabilities: per-camera zoom range, exposure range, flash, autofocus,
manual focus, focal lengths, max JPEG size, `features`; plus stream, queue,
health, pending command count and last_seen.

### `camera_status`
Input: `device_id`
Asks the phone directly: state (idle / capturing / streaming), active camera, uptime, commands handled, live-frame support, battery, charging, temperature, thermal status, stream info and (app 0.6.0+) `settings`: zoom, torch, focus mode/point, exposure mode/ISO/shutter/locks/anti-banding, plus `measured` ISO, shutter and AF/AE state from the latest frame.

## Capture tools

### `camera_capture`
Inputs:
- `device_id` (required)
- `camera_id`: switch to this camera first
- `max_dimension` (default 1600, long edge; `0` = full sensor size)
- `width`, `height`: extra upper bounds; aspect ratio is kept, never upscaled
- `jpeg_quality` (1–100)
- `zoom_ratio`, `torch`, `flash_mode` (`off|auto|on`)
- `focus_mode` (`auto|continuous`), `exposure_compensation`
- `preset` (`general|document|macro|low_light`): phone-side profile; explicit args win
- `crop_x`, `crop_y`, `crop_w`, `crop_h` (0..1, upright): ROI cropped **on the phone** before upload; `max_dimension` then applies to that ROI
- `grid` (`"auto"`, `"true"`, or `"COLSxROWS"`): label the returned image; `"false"` or `""` turns it off
- `crop_cell` (for example `"C4"` or `"C4:E6"`): phone-side crop using the named grid cells
- `focus_x`, `focus_y` (0..1, upright, same coords as `crop_*`): focus and meter on this point before the shot, then hold it (needs `focus_point`)
- `save_to` (optional JPEG path), `overwrite` (default false)
- `view` (optional saved view name): apply its camera settings and crop before capture
- `keep` (default false): cache the full-resolution phone JPEG and return a smaller display copy plus `capture_id`; `save_to` writes the untouched full-resolution JPEG when `keep=true`

Recommended framing workflow: `camera_preview` → pick ROI → `camera_capture(crop_*=..., max_dimension=1600)` (optionally with `zoom_ratio`).

Returns a text line with size, camera id and timing, plus the image.

### One shutter, many zooms

Use `camera_capture(device_id="phone-1", keep=true, grid="8x6")` once. The phone sends one full-resolution upright JPEG to the gateway; the MCP result shows a display copy (1600 px long edge by default) and reports a `capture_id` and full image dimensions. Then call `camera_zoom(capture_id="cap-…", crop_cell="C4", grid="8x6")` for a close-up. Repeat with other cells or normalized crop coordinates to inspect the same instant without another shutter, focus or exposure change. Use `tiles="2x2"` to read a whole board as separately sized A1, B1, A2 and B2 images.

Kept JPEGs live in gateway memory for up to five minutes. The cache holds at most three captures per device and 80 MiB overall, evicting least recently used captures when full. An evicted or expired ID returns `INVALID_ARGUMENT`. Keep the initial capture uncropped if later zooms need access to the whole frame; any `crop_*` or `crop_cell` on `camera_capture` is still applied on the phone before caching.

### `camera_zoom`

Inputs: `capture_id` (required), optional `crop_x`, `crop_y`, `crop_w`, `crop_h` (all four together, normalized to the cached upright JPEG), `crop_cell` with `grid` (default `8x6`; a cell is selected inside an explicit crop), `tiles` (`COLSxROWS`, up to `4x4`), `max_dimension` (default 1600, per returned image or tile), `jpeg_quality` (1–100, default 90), `save_to`, `overwrite` (default false), and `save_original` (default false).

The gateway crops at source pixel density, then downsizes only if the crop exceeds `max_dimension`. A quarter-width, quarter-height crop of a 4000 px JPEG is 1000 px wide. The result includes the zoom dimensions, source dimensions, crop box, and timing. `tiles` returns one image per tile, each preceded by its label and normalized box. With `save_to`, the selected zoomed region is saved; when `tiles` is set, the selected whole region is saved. `save_original=true` instead saves the untouched cached JPEG. Saving uses the same path and overwrite rules as other image tools.

### `camera_preview`
Inputs: `device_id`, `max_dimension` (160–1280, default 640), `jpeg_quality` (default 70), optional `crop_x`, `crop_y`, `crop_w`, `crop_h` (0..1, upright ROI cropped on the phone), `grid`, `crop_cell`, `view` (saved setup and crop), `save_to` (optional JPEG path), `overwrite` (default false).

Fast low-resolution frame. Sources, in order:
1. the newest frame of an active stream if it is under 2 s old (no phone round trip),
2. a frame from the phone's live analysis stream (no shutter sequence, typically 100–300 ms on the phone),
3. a small still capture, for older app versions or cameras without live frames.

The text line reports `source=stream|preview_frame|capture`.

### Grid and `crop_cell`

Call `camera_preview(grid="auto")` or `camera_capture(grid="auto")`, read the labels on the returned image, then use the exact `grid=COLSxROWS` value in its first text line, for example `camera_capture(crop_cell="C4", grid="8x6", max_dimension=1600)`. The grid is drawn only on the returned image; `save_to` and the archive keep the original JPEG.

Columns run `A` through at most `Z` from left to right; rows start at `1` at the top. A cell such as `C4` selects one rectangle; `C4:E6` includes both corners and every cell between them. Corner order and letter case do not matter. Explicit grids allow 2–26 columns and 2–40 rows. `"auto"` uses 8 columns and picks rows from the returned image's aspect ratio; pass the reported dimensions for later `crop_cell` calls. Without `grid`, `crop_cell` uses `8x6`. When all four `crop_x/y/w/h` values are supplied, the selected cell is inside that base crop. The resulting ROI is cropped on the phone before upload.

## Saved views

Set the lens, zoom, focus point or distance, exposure and torch for a spot on your bench. Then call `camera_view_save(device_id="phone-1", name="mcu_pins", note="MCU header", crop_cell="C4")` to store those settings, a crop and a small grayscale reference image. Names are case-insensitive, start with a letter or digit, and use up to 40 characters from `a-z`, `0-9`, `_` and `-`. Saving requires a phone app that reports `settings` in `camera_status`.

Later, call `camera_capture(device_id="phone-1", view="mcu_pins")`, `camera_preview(..., view="mcu_pins")`, or `camera_analyze(..., view="mcu_pins")`. The server applies changed settings, reapplying the saved setup after a camera switch, then uses the view's crop. A call's explicit `crop_*` replaces the view crop; `crop_cell` selects a cell inside the view crop (or inside an explicit crop). Use `camera_view_apply` to set up the camera without taking an image. Use `camera_view_list` to inspect saved settings and `camera_view_delete` to remove a view.

When an image covers the full view crop, the first text line reports `view mcu_pins match 0.93`. A score below 0.6 adds a `WARNING`: the rig may have moved or the scene may have changed. Check the framing. If the rig was deliberately moved and re-aimed, call `camera_view_save(device_id="phone-1", name="mcu_pins", refresh=true)` to replace only its reference. `camera_analyze` can report a match only when the backend returns a JPEG.

Views live in `~/.android-camera-mcp/views`, one JSON file per device. Set `ANDROID_CAMERA_MCP_VIEWS_DIR` to use another directory.

| Tool | Inputs | Result |
|------|--------|--------|
| `camera_view_save` | `device_id`, `name`, optional `note`, `crop_x/y/w/h`, `crop_cell`, `grid`, `refresh` | Saves settings, crop and reference; `refresh=true` replaces only the reference |
| `camera_view_list` | `device_id` | Names, notes, camera, zoom, focus, exposure, crop and save time |
| `camera_view_apply` | `device_id`, `name` | Applies saved camera settings without an image |
| `camera_view_delete` | `device_id`, `name` | Removes one saved view |

## Analysis tools

### `camera_analyze`
On-device OCR + barcodes + exposure/focus stats (ML Kit, offline).

Inputs: `device_id`, `max_dimension` (default 1280), `still` (default false =
live frame), `include_image` (default false), `ocr` / `barcodes` / `stats`
(default true), optional `crop_*`, `crop_cell` (uses `8x6`), `view` (saved setup and crop), `save_to` (optional JPEG path),
`overwrite` (default false).

Returns text with:
- concatenated OCR text and per-block boxes (`x,y,w,h` for `camera_capture` crop)
- barcodes with format and boxes
- `stats.exposure` (`dark|ok|bright`) and `stats.focus` (`blurry|soft|sharp`) plus hints
- a compact JSON blob for programmatic use

Prefer this over `camera_capture` when you need a meter reading, label, or QR
code — it avoids transferring a large image.

## Streaming tools

Streaming is temporary and opt-in.

### `camera_stream_start`
Inputs: `device_id`, `fps` (0.2–5, default 1), `max_dimension` (160–1280, default 640), `jpeg_quality` (default 70), `duration_s` (5–300, default 60), `idle_timeout_s` (5–120, default 30).

The stream stops by itself after `duration_s`, when no `camera_stream_frame` call arrived for `idle_timeout_s`, when the phone gets too hot (`THERMAL_LIMIT`), or when the phone disconnects.

### `camera_stream_frame`
Inputs: `device_id`, `after_sequence` (optional), `wait_s` (default 5, max 30), `grid`, `save_to` (optional JPEG path), `overwrite` (default false).

Returns the newest frame. With `after_sequence`, waits for a frame newer than that sequence (pass the `sequence` of the last frame you saw). Returns `REQUEST_TIMEOUT` if no newer frame arrived in `wait_s`, `STREAM_NOT_ACTIVE` (with the stop reason) if the stream ended.

### `camera_stream_stop`
Input: `device_id`. Idempotent.

## Saving images

Set `save_to="docs/wiring/step3.jpg"` on `camera_capture`, `camera_preview`,
`camera_stream_frame`, or `camera_analyze` to keep the JPEG from that call. The
MCP server writes relative paths under its working directory (usually the
agent's project), creates parent directories, and reports the saved path in the
first text line. Only `.jpg` and `.jpeg` are accepted. Paths escaping the
working directory are rejected unless they are inside a directory listed in
`ANDROID_CAMERA_MCP_SAVE_DIRS` (separate multiple directories with your OS path
separator). Existing files are preserved unless `overwrite=true`. A save error
is reported in the text result; any image in the tool result is still returned. For
`camera_analyze`, use `include_image=true` if the backend does not provide an
image with its text result.

For an automatic local archive, start the stdio server with `mcp --archive`
(default `~/.android-camera-mcp/captures`) or `mcp --archive DIR`. You can also
set `ANDROID_CAMERA_MCP_ARCHIVE=1` or `true` for the default directory, or set
it to a directory path. A CLI value takes precedence. Each date directory
contains the JPEGs and an `index.jsonl` with one metadata record per image.

## Camera controls

All controls apply to the active camera. Unsupported ones return `UNSUPPORTED_CONTROL`.

| Tool | Purpose |
|------|---------|
| `camera_set_zoom` | Zoom ratio, clamped to `zoom_range` (may be < 1.0 on ultra-wide capable cameras) |
| `camera_set_torch` | Continuous torch on/off |
| `camera_set_flash` | Flash mode for later captures |
| `camera_set_focus` | `continuous`, `auto` (one scan), or `manual` with `distance` 0.0 (infinity) – 1.0 (closest); `x`, `y` (0..1) focus and meter on a point and hold it (needs `focus_point`) |
| `camera_set_exposure` | EV compensation steps (omit everything to reset to 0); manual `iso` / `exposure_time_ms` (needs `manual_exposure`), `mode="auto"` to go back; `ae_lock`, `awb_lock`; `antibanding` off / 50hz / 60hz / auto |
| `camera_select_lens` | Switch active camera by id from `camera_info` |

### Reading LEDs, screens and instruments

Auto exposure is tuned for scenes, not light sources: a lit LED blows out to
white and its colour is lost, and LCD/OLED screens or LED lighting can band.
When the active camera lists `manual_exposure`:

1. `camera_status` → `settings.measured` shows what auto exposure picked.
2. `camera_set_exposure(iso=100, exposure_time_ms=2)` (try 1–10 ms) keeps LEDs
   coloured and readable; screens usually need 5–20 ms.
3. `camera_set_exposure(antibanding="50hz")` (or `60hz`) to match the mains
   frequency if the image shows bands.
4. `camera_set_focus(x=…, y=…)` to focus on the board or display instead of
   whatever is in the centre.
5. `camera_set_exposure(mode="auto")` and `camera_set_focus("continuous")` to
   go back.

The MCP server refuses these parameters with `UNSUPPORTED_CONTROL` when the
active camera does not list the control, because older app versions would
otherwise ignore them silently.

## Error codes agents should handle

- `RATE_LIMITED` – too many calls queued; wait for earlier results
- `CAMERA_BUSY` – a local test capture is running on the phone
- `DEVICE_OFFLINE` / `DEVICE_DISCONNECTED` – phone unreachable
- `REQUEST_TIMEOUT` – slow network, stuck camera, or no new stream frame
- `GATEWAY_UNAVAILABLE` – gateway daemon not running
- `STREAM_NOT_ACTIVE` – no stream; call `camera_stream_start`
- `THERMAL_LIMIT` – phone too hot to stream
- `UNSUPPORTED_CONTROL` / `INVALID_ARGUMENT`
- `CAPTURE_FAILED` / `CAMERA_UNAVAILABLE` / `CAMERA_PERMISSION_DENIED`
