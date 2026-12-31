# Custom provider (Android fork)

PhoneDive by Omar Altamimi: https://github.com/tamtom/phonedive.
Fork source: https://github.com/levanphuc342/phonedive.
This addition is distributed under the existing GPL-3.0 terms and preserves the About screen.

Open Settings, choose **Custom**, and enter:

| Field | Example |
| --- | --- |
| Base URL | `https://api.example.com/v1` |
| API key | `DAN_KEY_VAO_DAY` (replace with your own station key) |
| Model name | `your-station-model-id` (exact ID from the station) |
| Protocol | `Chat Completions`, or `Responses` if offered by the station |
| Reasoning effort | Default, Low, Medium, or High (Default leaves the station setting unchanged) |

The example host and model are placeholders. Use the API root including its version path,
not a dashboard URL or a full `/chat/completions` or `/responses` endpoint.
Custom appends the chosen endpoint to the base path. TLS certificates must be trusted by Android.
HTTP is supported only for `localhost` and `127.0.0.1`, matching the existing network policy.
For a desktop mock server, `adb reverse tcp:8765 tcp:8765` permits
`http://127.0.0.1:8765/v1` from a connected phone. LAN HTTP and self-signed TLS are unsupported.

**Save** validates and stores the fields; the API key uses the existing Android Keystore
AES-GCM storage. Leaving the key field blank keeps the stored key. **Remove** clears it.
**Test connection** uses the current fields without saving, sends a small text request
(billable at the station), and never sends a screenshot or executes phone actions.
The result verifies only text inference using the selected protocol, not vision or phone control.
Transport errors use fixed guidance without echoing station response bodies, keys or URLs.

**Reasoning effort** is saved with the Custom configuration. Existing configurations use
**Default**, which sends neither `reasoning` nor `reasoning_effort`, so the station decides.
Choosing **Low**, **Medium**, or **High** sends only the field for the selected protocol:

| Protocol | Field sent for Low (Medium/High use `medium`/`high`) |
| --- | --- |
| Responses | `"reasoning": {"effort": "low"}` |
| Chat Completions | `"reasoning_effort": "low"` |

**Save** persists the choice for sessions. **Test connection** uses the currently selected
effort even before saving it. Low may reduce reasoning latency, but the station/model must
support this parameter and value; a faster response is not guaranteed. If the station rejects
the effort setting, choose Default. Extended station-specific effort levels are not exposed.

Custom inference and **Test connection** both allow 180 seconds for response headers,
the first response bytes, or an idle gap between streamed reads, with a 300-second total
request deadline. The connection timeout remains 8 seconds and the write timeout 15 seconds.
Slow stations can take 20–60 seconds before the first token; wait for the test result rather
than starting another request. A stream that sends no bytes for 180 seconds still times out.
These timeouts apply only to Custom; the built-in provider clients are unchanged.

The model picker also lists Custom. An unconfigured Custom entry opens its full settings;
after saving, the exact configured model ID can be selected. Custom can be explicitly
selected as a backup provider using the existing failover setting. The existing automatic
backup order is unchanged.

Supported:

- OpenAI-compatible Chat Completions and Responses text generation, including SSE streaming.
- Standard JSON text responses from stations that ignore `stream: true`.
- JPEG image input as data URLs, reusing the existing screenshot and Set-of-Marks flow.
  The station and model must support vision. For text-only models set Screenshots to Never.
- The existing PhoneDive text command grammar, executor, observations and per-task history.
  Commands execute as text streams, following the same flow as OpenRouter and DeepSeek.
- Existing phone speech recognition and text-to-speech choices remain available independently.

Limits:

- No native JSON `tools`/`tool_calls` or Responses function-call execution. Models must output
  PhoneDive command text. Responses selects the text/vision wire format; it does not enable
  models that require native function calls. Tool-call-only output is reported as unsupported.
- No realtime audio, provider model catalog, station-specific parameters, custom headers,
  or automatic vision fallback.
- No identity spoofing or whitelist bypass. Custom identifies as PhoneDive/the fork.
  A station may reject that client even when its key works elsewhere. Redirects are refused.
- No phone or real API key is used in CI. Mock tests verify request/response handling;
  they cannot establish compatibility with a particular station or device.

Build and verification run in GitHub Actions using `.github/workflows/build-apk.yml`,
which runs `./gradlew testDebugUnitTest assembleRelease --stacktrace`. Without signing
secrets the existing workflow uses the Android debug signing key. This fork retains
application ID `app.phonedive`, so it cannot install alongside upstream. A differently
signed upstream installation must be uninstalled first, which removes its local data.
The CI debug key is ephemeral; later CI builds may also require uninstalling the prior
fork build. No upstream signing identity is claimed.
