# 📢 Notification Service - API Documentation

Welcome to the **IoTMining Notification Service**. This service allows sending real-time alerts and notifications to users across multiple delivery channels:

- 🌐 WebSocket (Dashboard Notifications)
- 📲 SMS
- 🔔 Mobile push to the iOS and Android app (APNs, FCM), see [Mobile push](#mobile-push)
- 💬 Telegram

---

## 🔧 Core Features

- [x] WebSocket-based notification delivery
- [x] SMS delivery via external gateway
- [x] Mobile push for camera events (APNs, FCM HTTP v1), switched off by default
- [x] Telegram bot support
- [x] Header validation: `Correlation-ID`, `Tenant-ID`, `Authorization`
- [ ] Update URI from `/api/notifications/send` to `/api/notify`
- [ ] Add email notification support
- [ ] Add WhatsApp integration (future phase)

---

## 🧪 Testing & Validation

- [x] Unit tests for JSON schema validation
- [ ] Integration tests for retry mechanism
- [ ] Load testing for high-volume notifications
- [ ] Validate message ordering by timestamp

---

## 📦 DevOps / Deployment

- [x] Dockerize service
- [ ] Helm chart creation for Kubernetes deployment
- [ ] CI/CD pipeline for staging and production environments
- [ ] Centralized logging and alerting setup

---

## 📚 Documentation

- [x] Create README with API usage and samples
- [x] Markdown file with examples per notification type
- [x] OpenAPI / Swagger documentation
- [ ] Postman collection for quick testing

---

## 📈 Future Enhancements

- [ ] Notification tracking status via API (`delivered`, `read`, `failed`)
- [ ] WebSocket acknowledgment and receipt storage
- [ ] User preferences (e.g., opt-in/out per channel)
- [ ] Admin dashboard to monitor notifications in real-time

---

## 🧾 Required HTTP Headers

All requests to the Notification API **must** include the following headers:

| Header           | Required | Description                                           | Example Value                        |
|------------------|----------|-------------------------------------------------------|--------------------------------------|
| `Authorization`  | ✅        | Bearer token for authentication                      | `Bearer eyJhbGciOiJIUzI1NiIs...`     |
| `Correlation-ID` | ✅        | Unique identifier for tracing requests across systems| `notif-req-001`                      |
| `Tenant-ID`      | ✅        | Identifier for the tenant/org sending the request    | `tenant-iot-mining`                 |

---

## 📋 Common JSON Structure

Each notification request has a common structure regardless of delivery type:

```json
{
  "type": "<WEB|SMS|PUSH|TELEGRAM>",
  "userId": "<UUID of the user>",
  "sourceApp": "<name of the source application>",
  "priority": "<LOW|MEDIUM|HIGH>",
  "retryCount": 0,
  "timestamp": <optional epoch milliseconds>,
  "correlationId": "<optional, unique request id>",
  "payload": { ... }
}
```
---

## Examples by Notification Type

## 1. 🌐 WebSocket Notification

Used to deliver UI-based notifications on the web dashboard.

**Request Example:**

```
POST /api/notifications/send
Authorization: Bearer <your-jwt-token>
Correlation-ID: notif-web-001
Tenant-ID: tenant-iot-mining
```

```json
{
  "type": "WEB",
  "userId": "3053e368-e82b-4d49-9983-eb46e9b77c31",
  "sourceApp": "iot-dashboard",
  "priority": "MEDIUM",
  "retryCount": 0,
  "payload": {
    "title": "Information",
    "message": "Your device came back online.",
    "type": "INFO",
    "url": "/devices/1001",
    "metadata": {
      "deviceId": "1001",
      "severity": "ALERT",
      "online": true,
      "source": "monitoring-service"
    }
  }
}
```

---

## 2. 📲 SMS Notification

Used to send text-based alerts to registered mobile numbers.

**Request Example:**

```
POST /api/notifications/send
Authorization: Bearer <your-jwt-token>
Correlation-ID: notif-sms-002
Tenant-ID: tenant-iot-mining
```

```json
{
  "type": "SMS",
  "userId": "3053e368-e82b-4d49-9983-eb46e9b77c3",
  "sourceApp": "iot-dashboard",
  "priority": "HIGH",
  "retryCount": 0,
  "timestamp": 1720351872000,
  "payload": {
    "phoneNumber": "+918501507",
    "content": "Alert! Your sensor has exceeded the threshold."
  }
}
```

---

## 3. 🔔 Push Notification

`/api/notifications/send` does not deliver push: it answers with `"delivered": false` and the channel `PUSH`, and logs
only the last six characters of the device token. Phones receive alerts through [Mobile push](#mobile-push).

**Request Example:**

```
POST /api/notifications/send
Authorization: Bearer <your-jwt-token>
Correlation-ID: push-def-003
Tenant-ID: tenant-iot-mining
```

```json
{
  "type": "PUSH",
  "userId": "3053e368-e82b-4d49-9983-eb46e9b77c3",
  "correlationId": "push-def-003",
  "sourceApp": "iot-control",
  "priority": "HIGH",
  "retryCount": 0,
  "timestamp": 1720351872000,
  "payload": {
    "deviceToken": "fcm_device_token_ABC123",
    "title": "Critical Alert",
    "message": "Battery voltage low!",
    "clickActionUrl": "https://dashboard.iotmining.com/devices/103"
  }
}
```

---

## 4. 💬 Telegram Notification

Used to notify users through Telegram bots.

**Request Example:**

```
POST /api/notifications/send
Authorization: Bearer <your-jwt-token>
Correlation-ID: telegram-xyz-002
Tenant-ID: tenant-fleet-manager
```

```json
{
  "type": "TELEGRAM",
  "userId": "3053e368-e82b-4d49-9983-eb46e9b77c3",
  "correlationId": "telegram-xyz-002",
  "sourceApp": "fleet-manager",
  "priority": "MEDIUM",
  "retryCount": 0,
  "timestamp": 1720351872000,
  "payload": {
    "chatId": "123456789",
    "message": "Your delivery vehicle has arrived at its destination."
  }
}
```

---

## 🚦 Priority Levels

| Level   | Description                          |
|---------|--------------------------------------|
| LOW     | Informational or optional messages   |
| MEDIUM  | Standard alerts or system updates    |
| HIGH    | Critical alerts or emergency events  |

---

## 🛠 Error Responses

| Status Code | Meaning                                |
|-------------|----------------------------------------|
| 200         | ✅ Notification accepted               |
| 400         | ❌ Invalid or malformed request         |
| 401         | ❌ Unauthorized (invalid token)         |
| 403         | ❌ Forbidden (wrong tenant or no access)|
| 429         | ❌ Rate limit exceeded                  |
| 500         | ❌ Internal server error                |

A request refused by `/api/notifications/send` or `/api/notifications/internal/send` before it reaches the service gets
a JSON body with a fixed text, such as `{"error":"Invalid JWT"}`; nothing of the request is repeated in it.

---

## 📎 Notes

- Use unique `Correlation-ID` per request for tracking.
- `retryCount` should start from `0`; the system will increment it on failure.
- `timestamp` is optional but recommended for message ordering and audits.
- For additional integration help or webhook delivery logs, contact the **IoTMining platform team**.

---

## Mobile push

Alerts for camera events go to the phones of the users who may see the camera. The module is off unless
`PUSH_ENABLED=true`; while it is off, the service has none of its beans, endpoints or connections.

### How an event becomes an alert

1. The service subscribes to the camera event topics on the MQTT broker (shared subscription, MQTT 5). Tamper events
   use QoS 1 and wait at the broker for up to 15 minutes while the service is away; the other kinds use QoS 0.
2. Each event is checked in memory: its kind and state, its age (measured on the camera's own clock), and a gate per
   camera that alerts on the first event of an episode and keeps the rest of it quiet. At most 10 alerts per camera and
   minute, tamper aside.
3. device-management says which registered device the camera is and who may see it. Only those users' phones are
   considered, and each user's preferences and quiet hours apply. Answers are remembered for a minute (30 seconds for
   an unknown camera). At most 20 lookups per second reach device-management: 15 for cameras that were registered at
   their last lookup and 5 for all other names, so unknown names never use up the lookups of known cameras. A tamper
   event waits up to 5 seconds for a free lookup, in the order of arrival and without holding up lookups of other
   cameras. A camera not remembered as registered (after a restart, for example) queues only while fewer than 32 such
   tamper events wait; otherwise its event fails at once. Events of the other kinds do not wait. Every event is
   acknowledged, whether it led to an alert or not.
4. Every phone is claimed in Redis before the call to APNs or FCM, so an event that arrives twice, or a restart in the
   middle of a delivery, never sends the same alert to a phone twice.
5. When APNs or FCM did not take a critical or high alert, that phone gets up to 4 retries, and only while the alert
   is still useful (critical: 1 hour, high: 10 minutes). Retries follow each provider's rules: FCM `429`, `500` and
   `503` (at least 60 seconds after a `429`, otherwise at least 10 seconds), APNs `429 TooManyRequests` (at least 60
   seconds), `500` and `503` (at least 15 minutes), and requests that never left this host. A retry waits for the
   provider's `Retry-After` (at most until the alert stops being useful) or that minimum, doubled for every earlier
   retry and lengthened by up to a quarter. Retries wait apart from the delivery: the event is acknowledged once every
   phone has a result or a scheduled retry, at most 1,000 retries wait at a time, and those still waiting when the
   service stops count as failed. A retry goes only to a phone that is still registered to the same user and tenant
   with the same token; a phone that was removed, or that moved to another user or token meanwhile, gets no retry. The
   same check is made before a first attempt that waited more than a second for a free call. Every answer waits
   at most 10 seconds; a request that may have arrived is never sent again.

### Endpoints

| Method and path | Access | Answer |
|---|---|---|
| `PUT /api/notifications/push/devices/{installationId}` | user JWT of the app on that phone | `204`; registers or refreshes the phone |
| `DELETE /api/notifications/push/devices/{installationId}` | user JWT | `204`; only the caller's own phone |
| `GET /api/notifications/push/preferences` | user JWT | `200`; the stored document or the defaults |
| `PUT /api/notifications/push/preferences` | user JWT | `200`; replaces the document |
| `POST /api/notifications/push/read-all` | user JWT | `204`; the app badge starts again at zero |
| `DELETE /api/notifications/internal/push/users/{userId}/installations/{installationId}` | internal JWT | `204` |
| `DELETE /api/notifications/internal/push/users/{userId}/installations` | internal JWT | `204`; all phones of the user |

User and tenant are taken from the token, never from the body. A phone is registered only with a token that the app
received when its user signed in on that phone: `client` is `mobile` and `did` equals `{installationId}`. Any other
token, including one from the web dashboard, gets `403`. When another user signs in on the same phone, the phone moves
to that user. Removing a phone takes any valid token of its user.

Both internal deletes take an optional `registeredBefore` (milliseconds since 1970-01-01 UTC): only phones registered
or refreshed before that instant are removed, so a phone that signed in again in the meantime keeps its registration.
Without it, the phones are removed whatever their time. The answer is `204` whether or not a phone was removed, and
`400` for a value that is not a non-negative whole number.

Errors are `application/problem+json`: `400` for a request that cannot be read, `401` without a valid token, `403` for
a token of the other kind, `422` with the invalid fields, and `503` with `Retry-After` while push is starting or its
storage is unavailable.

Registration body: `{"platform":"ios","token":"…","environment":"dev","appVersion":"1.4.0","locale":"en-IN",
"timezone":"Asia/Kolkata"}`. `environment` selects the APNs sandbox (`dev`) or production (`prod`, the default). An
iPhone token is an even number of hexadecimal digits, at most 1,024; an Android token is taken as it is, 1 to 4,096
visible ASCII characters. The app registers at every start: phones that are not seen for 60 days are removed. A user
keeps the 20 phones seen last, also when several register at the same time.

### Configuration

| Variable | Default | Meaning |
|---|---|---|
| `PUSH_ENABLED` | `false` | loads the module |
| `PUSH_DRY_RUN` | `true` | does everything except the call to APNs or FCM, and logs the alert instead; needs no credentials |
| `SPRING_DATASOURCE_URL`, `_USERNAME`, `_PASSWORD` | none | PostgreSQL for phones and preferences; the tables are created when push starts |
| `JWT_SECRET` | none | verifies the user and internal tokens; the signing key must be supplied through `JWT_SECRET` for real sends (with `PUSH_DRY_RUN=false`, push stays off while the key comes from anywhere else, or while it is the key written in the bundled `application-dev.yml`) |
| `PUSH_MQTT_URL`, `PUSH_MQTT_USERNAME`, `PUSH_MQTT_PASSWORD`, `PUSH_MQTT_CLIENT_ID` | `tcp://localhost:1883`, empty, empty, `notification-push-1` | broker |
| `DMS_URL`, `DMS_INTERNAL_TOKEN` | none | camera lookup in device-management |
| `MEDIA_INTERNAL_URL`, `MEDIA_INTERNAL_TOKEN` | empty | optional image of the event |
| `PUSH_SNAPSHOT_HOST` | empty | the only host (with an optional port) an image address may point to; only `https` addresses on it are passed on, and alerts carry no image while it is empty |
| `APNS_KEY_P8_B64`, `APNS_KEY_ID`, `APNS_TEAM_ID`, `APNS_TOPIC` | none, none, none, `com.iiotedge.mobile` | APNs token authentication |
| `APNS_SANDBOX_KEY_P8_B64`, `APNS_SANDBOX_KEY_ID` | empty | a key of its own for development builds; with both empty, the key above signs for both environments; with only one of them, or a key that cannot be read, development builds get no alerts |
| `FCM_SERVICE_ACCOUNT_B64`, `FCM_PROJECT_ID` | none | FCM HTTP v1 |
| `PUSH_METRICS_CLIENTS` | `127.0.0.0/8,::1,172.16.0.0/12` | addresses and ranges that may read `/actuator/info` and `/actuator/prometheus` |
| `PUSH_MAX_AGE`, `PUSH_TAMPER_MAX_AGE`, `PUSH_GATE_*` | `60s`, `12h`, see `application.yml` | tuning |

A setting that cannot be used never stops the service: push stays unavailable and logs which setting is wrong. A
database, broker, Redis or provider that is down does not affect the other endpoints either; push retries by itself.
While push is enabled, `/actuator/prometheus` exposes these metrics:

| Metric | Meaning |
|---|---|
| `push_sent_total{platform,kind,result}` | final result of each alert, one per phone |
| `push_suppressed_total{kind,reason}` | events and alerts that were not sent, by reason |
| `push_latency_seconds{platform,kind}` | event received to alert accepted by the provider, first attempts only |
| `push_retries_total{platform,kind}` | retries made |
| `push_tokens_active{platform}` | registered phones |
| `push_claim_bypassed_total` | tamper alerts sent without a claim because Redis did not answer |
| `push_ready` | 1 while the module receives events |
| `push_alerts_inflight` | alerts being routed or delivered (at most 64) |
| `push_provider_calls_inflight` | calls to APNs and FCM without an answer yet (at most 100) |
| `push_retries_pending` | retries waiting for their time (at most 1,000) |
| `push_retries_dropped_total{reason}` | retries not scheduled or not made: `overflow` (1,000 waiting already) or `shutdown`; the alert also counts once as `failed` in `push_sent_total` |
| `push_binding_dropped_total{kind,reason,attempt}` | attempts ended because the phone was no longer registered to the same user, tenant and token (`unregistered`) or the registration could not be read (`storage_failed`); `attempt` is `first` (after a long wait for a free call) or `retry` |
| `notification_internal_token_refused_total{reason}` | internal tokens refused on `/api/notifications/internal/**` only: `no_expiry`, `too_long`, `audience`, or `invalid` (signature, format or expiry); tokens on other paths are not counted |

An attempt counted in `push_binding_dropped_total` is not counted in `push_sent_total`, and logs
`push result=dropped`. Every label combination of `push_sent_total`, `push_suppressed_total`,
`push_retries_dropped_total` and `push_binding_dropped_total` exists from start-up, at 0.

`/actuator/info` and `/actuator/prometheus` then need no token, and answer only direct connections
from `PUSH_METRICS_CLIENTS`: the address is the one of the connection itself, and a request with a proxy header
(`Forwarded`, `X-Forwarded-*`, `X-Real-IP`) gets `403`. `/actuator/health` is unchanged.

### Signing key

Every token is checked with the key in `jwt.secret` (`JWT_SECRET`; surrounding whitespace is ignored): user and
internal tokens on every endpoint and the token of the notification WebSocket.

- An internal token (`scope=internal`) must name this service in `aud` and carry an expiry no more than 11 minutes
  ahead (and no more than 11 minutes after its issue time, when it has one); others are refused.
- `/api/notifications/send` and the notification WebSocket take only user access tokens: tokens with an expiry and
  without a `scope` claim. Internal tokens are refused there, whatever their audience.

When the signing key changes, phones and preferences saved before the change are removed, once, after the service runs
with the new key and before `PUSH_DRY_RUN` is set to `false`.

What users notice:

- Muted cameras, quiet hours and the other preferences return to the defaults. Tell users before the change.
- Phones get alerts again after the app registers them. The app registers on every sign-in, every token refresh and
  every return to the foreground, so a phone comes back as soon as its user opens the app.

Before the purge:

1. Run it only while no other client than the service can write these tables, so that no row carries a time that was
   not written by the service.
2. On every instance, check that a token signed with the old key is refused by the push API (`401`). Then take
   `rotated_at` from the database clock (`SELECT now();`), not from a workstation.
3. Back up both tables first, encrypted and kept for a short time only: they hold device tokens.
4. Count the rows with the same conditions, and compare with what you expect.

```sql
-- psql, connected to the database of the service
\set rotated_at '<the result of SELECT now() from step 2>'
SELECT (SELECT count(*) FROM ntf_push_installation WHERE last_seen_at < :'rotated_at') AS phones,
       (SELECT count(*) FROM ntf_push_preference   WHERE updated_at   < :'rotated_at') AS preferences;
BEGIN;
DELETE FROM ntf_push_installation WHERE last_seen_at < :'rotated_at';
DELETE FROM ntf_push_preference   WHERE updated_at   < :'rotated_at';
COMMIT;
```

After the purge:

- Optionally clear the unread counters of the app badges (`redis-cli --scan --pattern 'ntf:push:badge:*'`, then `DEL`
  in batches); otherwise they count on from their old values.
- If the service ever goes back to the old key, purge again once the new key is back in use, with a new `rotated_at`
  taken the same way: phones registered meanwhile were registered under the old key.

### Tests

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn test                                             # unit and contract tests, no Docker needed
mvn verify -Dspring-boot.repackage.skip=true         # also the *IT tests: Mosquitto, PostgreSQL and Redis in Docker
```

The integration tests use WireMock in place of APNs, FCM and device-management, and generate every key and certificate
when they run.

