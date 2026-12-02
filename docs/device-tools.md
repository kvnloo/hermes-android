# Device tools: host contract

The app serves the host's existing device tool contract: the
`hermes-mobile-device-access` Hermes plugin (plugin 1.7.2,
`protocol_version` 2). That plugin gives the host's agent the `mobile_*` tools
and queues each call for a paired phone. No host change is needed: any host
with the plugin installed and enabled works. A host without it answers 404 on
`/setup`. Settings → Device access then says the host does not offer device
access, and the app stops contacting that host.

Code: `lib/core/services/device_bridge_service.dart` (pairing, polling,
results) and `android/.../DeviceBridge.kt` (operations, alarms, receiver).

## Transport

Every route sits on the connection's dashboard origin and uses that
connection's normal dashboard auth. `?profile=<gatewayProfile>` is added when
the connection names a profile.

| Step | Request | Notes |
| --- | --- | --- |
| Discover | `GET /api/plugins/hermes-mobile-device-access/setup` | Must return `protocol_version: 2` |
| Pair or update grants | `PUT …/devices/{device_id}` with `{name, grants, token, scope, features}` | Sent when grants or scope change, and every 5 minutes |
| Claim | `POST …/devices/{device_id}/pending` with header `X-Hermes-Mobile-Device-Token` | Up to 4 requests, each on a 35 s lease |
| Answer | `POST …/devices/{device_id}/results/{request_id}` with `{lease, result}` | Same header |

`device_id` is a random UUID per connection and profile. `token` is 36 random
bytes, base64url-encoded. Both stay in Android secure storage; the host keeps
only a SHA-256 of the token.

**Capability discovery.** `grants` lists only sources that are on, supported
and allowed by Android at that moment: `health.read`, `calendar.read`,
`contacts.read`, `location.read` and `alarms.manage`. `scope` holds:

- `calendar_ids` and `calendars`: visible device calendars, read-only
- `health_metrics: ["steps"]`
- `contact_fields: ["email","phone"]`
- empty write scopes

`features` is empty. The host refuses requests outside these grants and scopes
before they reach the phone. Reminders, calendar writes and Health logging are
not granted.

**Revocation.** Turning a source off or revoking its permission drops the
grant at the next sync. Syncs run right after a settings change, on every
resume and before each poll. The host then cancels that operation's queued
requests. With nothing shared the app does not poll. A phone that was never
paired contacts no host.

## Results

`status` is `succeeded`, `unavailable` or `failed`.

- **Success** adds `observed_at` (UTC ISO 8601) and the data.
- **Failure** adds `code` and a readable `error`, never data.

Failure codes:

| Code | Status | When |
| --- | --- | --- |
| `disabled` | unavailable | Source is off in Device access |
| `permission_denied` | unavailable | Android permission or exact-alarm access is missing or revoked |
| `unavailable` | unavailable | Health Connect below Android 14, location off, or no recent fix |
| `unsupported` | unavailable | The app does not implement this operation |
| `invalid_arguments` | failed | Arguments outside the limits below |
| `too_large` | failed | Result over 120,000 characters; a write is undone |
| `failed` | failed | Any other failure |

Operations:

| Tool → operation | Arguments | Success data |
| --- | --- | --- |
| `mobile_calendar_events` → `calendar.events` | `start` and `end` (ISO with time zone, at most 31 days apart); `calendar_ids` must be shared | `events[]` with `id`, `title`, `start`, `end` (a date for all-day events), `all_day`, `calendar_id`, `calendar`, `location`. At most 200 events, plus `truncated` and `time_zone`. Never notes, attendees or links |
| `mobile_contacts_search` → `contacts.search` | `query` (name, email or phone); `limit` 1–10, default 5; `fields` ⊆ `email`, `phone` | `contacts[]` with `id`, `name`, `phones[]`, `emails[]`. Only matches are returned; there is no way to list the address book |
| `mobile_location` → `location.current` | none | `latitude` and `longitude` to 2 decimals, `accuracy_m` ≥ 1000, `timestamp`, `precision: "approximate"`. Uses a fresh coarse fix (10 s limit), else a cached fix up to 5 minutes old |
| `mobile_health_summary` → `health.summary` | `start`, `end`; `metrics = ["steps"]`; `interval` is hour (up to 4 days), day (up to 92 days), week or month (up to 2 years) | `buckets[]` aligned to the phone's time zone; `metrics.steps = {unit: "count", total, series[]}`, or `null` with no records |
| `mobile_alarms_list` → `alarms.list` | none | `alarms[]` with `id`, `kind`, `label`, `state`, `fire_at`, and `time`, `weekdays` or `duration_seconds` where set |
| `mobile_alarm_create` → `alarms.create` | `at` (future, up to 1 year ahead) or `time` (HH:MM) with optional `weekdays`; `label` up to 100 characters | `alarm` |
| `mobile_timer_start` → `timers.start` | `duration_seconds` 1–86400, `label` | `alarm` with `kind: "timer"` |
| `mobile_alarm_cancel` → `alarms.cancel` | `id` | `cancelled` |

## Cancellation and retries

- **Expiry.** The host expires requests no phone claims within the TTL
  (5 minutes by default). It cancels queued requests when a grant or scope is
  withdrawn.
- **Rollback.** If a write's completion gets a 409 back (expired, cancelled or
  re-leased), the phone undoes the write.
- **No double writes.** A write claimed again after its result was lost
  replays the result from a 24-hour on-device ledger instead of acting twice.
- **No retries.** The phone never retries a write.

## Background limits

Requests are claimed only while Hermes is in the foreground: every 3 s while
it is resumed, stopping on pause. A request made while the app is closed waits
on the host until it expires. The app has no push wake for device requests;
the host's wake relay targets the official iOS app.

## Alarms

`AlarmManager.setAlarmClock` needs exact-alarm access on Android 12+ and the
notification permission on Android 13+.

- **Ringing.** An alarm rings as an alarm-category notification on the alarm
  audio stream and repeats until dismissed. Snooze adds 10 minutes.
- **Rescheduling.** Weekly alarms reschedule after they ring. Every alarm is
  rescheduled after a reboot, an app update, a clock or time-zone change, or
  regained exact-alarm access.
- **Missed alarms.** A one-off alarm missed by more than 10 minutes is
  dropped.
- **Off.** Turning Exact alarms off cancels every alarm.

The app has no full-screen alarm UI: `USE_FULL_SCREEN_INTENT` is not
requested.

## Permissions

Each permission is requested only when its source is turned on:

- `READ_CALENDAR`
- `READ_CONTACTS`
- `ACCESS_COARSE_LOCATION` (no fine or background location)
- `android.permission.health.READ_STEPS` (Android 14+ platform Health
  Connect; the standalone provider is unsupported)
- `SCHEDULE_EXACT_ALARM`
- `POST_NOTIFICATIONS`
- `RECEIVE_BOOT_COMPLETED`

Health reads cover only the 30 days before the first grant, because
`READ_HEALTH_DATA_HISTORY` is not requested. Review the Health Connect and
exact-alarm declarations before any Play release.
