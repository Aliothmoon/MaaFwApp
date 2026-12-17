# External one-shot run v1

This is a one-shot execution entry for an external owner such as phone-maa/AP, not another scheduler. It reuses `RunLauncher`, the PI V2 `RunPlanBuilder`, and the existing MaaFramework runner. It never calls `ScheduleReceiver`.

## Entry and preconditions

- Explicit component: `com.aliothmoon.maafw.external.ExternalRunActivity` in the installed MaaFwApp package (the application ID can vary by build).
- Manifest protection: `android.permission.DUMP`, exported, no display/no history. Ordinary apps without this platform permission cannot launch it; this is not a literal UID 0/2000 check.
- String extra: `phone_maa_request`, UTF-8 JSON, at most 65,536 bytes and nesting depth 32. Duplicate object keys, including equivalent escaped keys, are rejected.
- The caller must first receive a genuine AP capture-release acknowledgement. Only AP chooses when to run/retry/restart its emulator; MaaFwApp does not alter that policy.
- MaaFwApp must already have a loaded PI, a granted selected backend, and a connected Binder for that same backend. Native handles, preview, capture and both display managers must already be genuinely drained. A UI showing Idle alone does not meet this condition: an ordinary previous run may retain reusable native/display resources.
- Missing authorization, a disconnected/wrong backend, or unready capture fails once. External does not request authorization, connect/reconnect a backend, restart a service/host, or wait for a permission dialog. MainActivity alone enables interactive auto-binding; ordinary scheduled ROOT startup has a separate, bounded bootstrap described below, never used by External.
- No phone installation or device execution is part of the source/build verification described below.

### Ordinary scheduled ROOT compatibility

A fresh ordinary app process has an unknown libsu ROOT authorization cache even when the root manager has a persisted grant. Merely polling `isAppGrantedRoot()` / `getCachedShell()` cannot initialize it. Moving the old Application ROOT request to MainActivity without a schedule-specific replacement would therefore make `ScheduleReceiver → ScheduleExecutionService → RunLauncher` fail the five-second authorization precheck before its normal connect hook became reachable.

After settings and an enabled, valid strategy are loaded, the ordinary schedule service now performs a ROOT-only bootstrap before `launcher.launch`, using the existing injected access/service ports and application scope. An already-granted cache or a live service for the selected ROOT backend skips the request, including while an external run owns that service. Shizuku keeps its existing precheck/settle/connect path. No Application-level request, new manager/queue, UI auto-bind enablement, precheck relaxation or External fallback is added. A successful bootstrap is still independently revalidated by the original precheck before the existing connect hook can run.

The ROOT request is awaited for at most five seconds and never beyond the remaining trigger budget. Denial, unavailability, exceptions and timeout produce the existing backend-failure accounting without connecting or dispatching; notification cancellation has the existing no-notice cancellation outcome, and coroutine cancellation propagates. Time spent loading the PI or bootstrapping is deducted before passing the remaining queue budget to the launcher. The blocking libsu operation is not a structured child of that wait: cancellation/timeout cancels the application-scope worker without joining it. A late root grant may update the authorization cache but that worker cannot bind or dispatch a run. This restores ordinary schedule startup authorization semantics, which may involve a root-manager dialog if no grant exists; it does **not** make that behavior available to External or promise noninteractive ROOT acquisition.

### Interactive preparation and remaining UI limitation

Binding a fresh privileged process itself only sends a heartbeat; it does not create a VD or capture. However, **Home → Close all services → Reload service is not, by itself, a guaranteed ready recipe**. The pager precomposes the adjacent Tasks page, whose preview can attach a surface even while Home is selected. That creates a preview renderer; ordinary surface detachment deliberately does not join that renderer. Both the connection icon and Idle can therefore coexist with `isExternalDrained=false` without any task having run.

A source-level reachable example using only existing UI is: finish ordinary work (no pending/unknown external owner), close services from Home, exit fullscreen/PiP, then stay on the Settings tab until the Tasks preview has been disposed. If one backend is ungranted, select that backend and wait for its state to settle, then select the original already-granted backend. The existing interactive observer sees granted `false → true` and binds a fresh service while the preview surface is absent; `setMonitorSurface(null)` creates neither a capture nor a renderer. Do not return to Home/Tasks before the external lease is acquired. This is a conditional preparation example, not a universal recovery guarantee: if both backends are already granted, the boolean observer need not rebind; surface disposal and backend behavior still require device verification. There is no new automatic cleanup/restart endpoint or universal one-click UI preparation contract in v1. The external gate remains strict and reports failure if actual readiness is absent.

Manual reconnection must never be substituted for the previous unknown execution's drain acknowledgement, and does not clear the application's sticky uncertain-drain latch. Resolve unknown ownership through operator-directed recovery independently; do not automatically restore AP capture merely because a replacement process is connected.

## Request

```json
{
  "version": 1,
  "run_id": "one-unique-run-id",
  "nonce": "0123456789abcdef0123456789abcdef",
  "result_package": "org.example.phone_maa_bridge",
  "result_action": "org.maafw.phone_maa.RESULT",
  "profile": "",
  "tasks": ["进入游戏", "日常-领奖"],
  "options": {
    "进入游戏": {
      "模拟器自启动游戏": "Yes",
      "模拟器包名启动": "国服"
    }
  },
  "timeout_s": 1800
}
```

- `version` is exactly integer 1; unknown top-level fields are rejected.
- `run_id`: `[A-Za-z0-9_.:-]{1,128}`. `nonce`: `[A-Za-z0-9_-]{32,128}`. Use a fresh unpredictable nonce and fresh run ID for every new round. The run ID is a public correlation identifier and may be recorded in AP acceptance/diagnostic logs; never log the nonce. The example nonce is illustrative, not a safe production nonce.
- `result_package` is a dotted Android package, maximum 255 characters. `result_action` is fixed as shown.
- `timeout_s` is required at the top level, an integer from 1 to 86400, not a string, decimal, exponent, or option. The app computes an elapsed-realtime deadline before resolving the plan; the privileged service installs its own deadline before acquisition.
- `profile` is required. Empty selects the stored active profile; nonempty matches an exact stored ID first, otherwise a unique exact stored name. Unknown/ambiguous names fail instead of selecting another profile. Empty profile plus explicit tasks also supports an initially empty profile list.
- `tasks` is optional. When present, it replaces this round's enabled task list and order, using 1–128 distinct canonical PI names; existing matching task option values are copied. When absent, the selected profile's enabled tasks are used. Duplicate same-name instances cannot be addressed by this v1 schema and are rejected.
- `options` is optional and keyed by canonical selected task name, then PI option name. Select/switch values are case-name strings; checkbox values are arrays of distinct case-name strings; input values are objects mapping declared field names to strings. No arbitrary pipeline JSON is accepted.
- Unknown task/option/case/input-field names, wrong types, inapplicable controller/resource/task/option combinations, inactive or unrelated child options, and active stale saved selections fail closed. Child activation follows the final in-memory parent choice, independent of JSON key order. Normal PI input regex/typed substitution is still validated by `RunPlanBuilder`.
- Controller/resource/global choices come from the saved configuration, with strict validation of active saved selections. All task overrides live in an ephemeral configuration `external:<run_id>`. The configuration store is not written by this path; defaults, stored profiles, order and choices are unchanged.

## Result and ownership

A package-scoped manifest-receiver broadcast uses action `org.maafw.phone_maa.RESULT` and these extras:

| Extra | Type | Meaning |
|---|---|---|
| `run_id` | String | Original run ID |
| `nonce` | String | Original correlation capability |
| `success` | Boolean | Genuine Maa task result, true only for Completed |
| `drained` | Boolean | Independent, positively verified retirement barrier |
| `error` | String | Bounded reason code, or empty on clean success |

The bridge must validate the exact run ID, nonce, action and expected state. The nonce is an integrity capability, **not** a defense against a malicious local client that already owns the same AP shell/control channel. v1 intentionally adds no separate SEND_RESULT permission.

- Accepted start, an idle UI/state, `onFinished`, `MaaTaskerWait`, a Python timeout, Binder death, process disappearance, and swallowed cleanup errors are **not** drain evidence.
- Business success stays true if tasks completed but cleanup later failed; that produces `success=true, drained=false`. Conversely, failed/cancelled/timed-out tasks can yield `success=false, drained=true` after real retirement. AP failure counting and capture restoration must not conflate these fields.
- Busy/preempted/unready/invalid-schema requests conservatively report `drained=false`; a busy rejection never stops another execution. With a valid routing envelope, unknown profile/tasks/options yield a correlated failure rather than silently timing out. An invalid/ambiguous envelope is dropped because no trustworthy result route exists.
- Recently handled run IDs (bounded history 32, including busy rejection) and the active external run ID suppress replay. This is an in-process replay guard, not durable recovery across process death. The caller must never reissue a request whose launch acceptance is unknown (`launch_unknown`); it must await a genuine terminal result and must not restore AP capture on a local waiting timeout.

## Retirement barrier

The shared launcher gate is held from admission through the full result/drain/finalizer. External hooks are opt-in audited hooks only; interactive UI, countdown, sleep/unlock, automatic duration scheduling and ordinary call-or-restart hooks are skipped.

The privileged service retains an exact external execution lease and performs synchronous retirement:

1. Request stop for that owner; queue retirement behind its native worker.
2. PostStop and wait until MaaTaskerRunning is false; retire agent clients/children before destroying handles on which their sinks are registered, and destroy the tasker before controller/resources. Native destroy failure, a live child, or untracked exceptional preparation makes the proof uncertain.
3. Stop display/watchdog/FPS keepalive activity; synchronously join preview rendering.
4. Stop primary and virtual display managers, release native capture, detach/join image-reader callbacks, and verify no native reader/render queue/window/display references remain.
5. Only return true when all independently tracked proofs agree. Leaked-image-reader or failed display/native release latches stay uncertain rather than returning success merely because pointers were cleared.

A Binder call cannot be cancelled. App-side start/proof/drain calls run in application-scope tasks so the timeout does not accidentally join a stuck Binder child. Remote deadline fencing rejects late starts and drains an acquired owner. Native worker retirement has a 15-second wait bound and app-side owned drain a 30-second wait bound; a timed-out worker is not cancelled or treated as retired. Unconfirmed drain blocks subsequent ordinary app launches and cannot authorize AP restoration.

After a successful handoff the remote keeps the retired lease. This intentionally prevents UI/preview or ordinary starts from reacquiring capture behind AP. The next external round replaces that retired lease only after confirming all resources remain drained. There is no automatic lease reset or service restart in v1; operator-directed recovery is required after uncertain cleanup. Neither process restart nor Binder death by itself proves it is safe for AP to reacquire.

## Known conservative boundaries

- `KeepAliveHook` starts the foreground service only after acceptance, while the no-display entry immediately finishes. Long preparation can outlast Android 12/API 31+ background-start exemptions and cause FGS rejection; this requires device acceptance testing. The target phone being API 30 does not establish general API 31+ compatibility. No automatic retry or permission prompt is added.
- The AP caller's timeout plus 30-second grace can expire before MaaFwApp's 30-second owned-drain wait **and subsequent session-log finalization** return. In that boundary case AP remains fail-closed rather than treating its timeout as successful retirement. The native deadline/drain continues independently; a genuine correlated terminal result, not elapsed time, is the only handoff evidence.
- Native/capture drain is implemented and build-checked, not established by a phone-side integration test. UI readiness, driver teardown, agent ABI compatibility and FGS behavior remain device acceptance items.

## Verification

Reviewed repository contribution templates: no pull-request template is present in the reviewed source checkout. Verification below covers local source/build/unit tests only; it does not include phone installation or device execution.

Verified Gradle tasks on the local Android/JDK17 toolchain:

```text
:app:compileDebugKotlin
:app:externalNativeBuildDebug                 # arm64-v8a and x86_64
:app:testDebugUnitTest                        # complete suite
```

The complete `:app:testDebugUnitTest` suite passed after the scheduled ROOT compatibility fix: **1,303 tests, zero failures/errors, five skipped (1,298 executed)** across 171 JUnit suites. `git diff --check` passed. The earlier 1,279-test result preceded this fix and did **not** cover the cold scheduled ROOT authorization-to-connect chain.

The 24 added schedule-bootstrap regressions use the real `RunLauncher`, authorization precheck and privileged-connect hook with fake ports. In the cold ROOT fake, the grant stays false until an actual `request(ROOT)` call; tests prove schedule request → precheck Pass → connect → dispatch, while an equivalent External request fails immediately with zero permission requests and zero connects. They also cover denied/unavailable ROOT, hot/matching-connected/wrong-backend states, Shizuku compatibility, busy External isolation, independent precheck revalidation, exceptions, notification/coroutine cancellation, start-now precedence, trigger expiry/reduced queue budget, noncancellable late grant, and an actually blocking worker whose caller still times out without joining it. These are ordinary JVM chain tests, not Android alarm delivery or real su-manager integration tests.

Existing external tests cover request validation, duplicate/escaped keys, snapshot immutability, nested choices, profile ambiguity, strict option types and applicability, granted/connected/backend-matching preconditions without settling or requesting permission, replay/busy behavior, exact-owner drain after unknown start acceptance, timeout, unsafe-hook suppression, and separation of business success from failed cleanup. Source/build/unit-test verification is not a substitute for hardware acceptance testing of Android capture/driver teardown or the installed MaaFramework/agent ABI. The build has no bundled PI or downloaded MaaFramework setup in this checkout.
