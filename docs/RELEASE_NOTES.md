# RouteForge release notes

## Unreleased: audit payload files cannot be written outside the audit folder (VAPT 151573)

- Route audit payload files are now named with a server-generated UUID (`<uuid>-request.json` / `<uuid>-response.json`) instead of the audit id, which can be the `uuid` the caller sends. The caller's uuid is still stored in `ROUTE_AUDIT.AUDIT_ID`, and the file paths are still stored on the row, so finding a request's files works as before (look up the row, follow the path).
- `AuditPayloadFileStore` refuses any partner code, category, id or suffix that is not a plain file name, and checks that the final path is inside `engine.audit.payload-dir` before writing. A refused write is logged and leaves the payload column empty; the request is not affected.
- Step-call payload files were already named with a server-generated id; they get the same checks.

## Unreleased: token requests are audited

When a call or businessLogic step with `auth` actually requests a token, a step-call audit row is written with step id `<stepId>:auth` (for example `callPartner:auth`): token URI, method, request body, response body, HTTP status, outcome (`SUCCESS`/`FAILURE`) and duration.

- A failed token request gets a `FAILURE` row with the status and response the token endpoint returned. For a call step, the call's own row is also `FAILURE` (no status, since the call was never sent).
- Secret parameters and token fields are replaced with `****`, and any secret the token endpoint echoes back is removed.
- A cached token sends no request and writes no row.
- A failed token request is now logged with its reason; the cause used to be dropped.

## Unreleased: ignoreError on steps

**`ignoreError: true` on a step.** If the step fails, the route does not stop with an error. The failure is stored in ctx under the step's `responseVariable` (or its `id`) and the next step runs:

```json
{ "success": false, "errorCode": "DOWNSTREAM_ERROR", "errorMessage": "...", "httpStatus": 500, "response": { ...partner body... } }
```

- `httpStatus` and `response` are there for call steps when the partner answered; `errorMessage` is the client-safe message.
- The response JOLT (or `responseJoltSpecRules`) builds the final response as usual. A condition can test the failure with `callPartner['success'] == false` (index syntax, so it is simply false when the call succeeded).
- Works on any step type, including a call whose token fetch fails (`errorCode` `AUTH_FAILURE`).
- The step-call audit row still records the call as `FAILURE`, now with the partner's status and response body; the route audit row is `SUCCESS` because a response was produced.
- Without `ignoreError` (or with `false`) nothing changes: a failed step fails the route.

## Unreleased: call step URL taken from the context

A call step `uri` can now contain `${ctx.<path>}`, for example a `return_url` that an earlier step put in the context:

```yaml
- id: callReturnUrl
  type: call
  method: POST
  uri: ${ctx.kyc.return_url}
```

- The value is read when the step runs and inserted as is, so it can be a whole URL or a base URL (`${ctx.partner.base_url}/status?id={{input.id}}`). `{{path}}` still URL-encodes a query value, and `${property}` placeholders are still filled from properties at start-up.
- The `ctx.` prefix is required. Start-up resolution leaves `${ctx.*}` alone; a plain `${return_url}` would be looked up as a property.
- The URL may come from partner data, so it is checked before the call: it must be http or https, have no user info, and its host must be listed in `engine.downstream.dynamic-uri-allowed-hosts` (comma-separated exact host names). The list is empty by default, so **such steps are refused until the hosts are configured**.
- A missing or blank value fails with `URI_PLACEHOLDER_UNRESOLVED`; a refused URL fails with the new `DYNAMIC_URI_NOT_ALLOWED` (500, generic message to the client, details in the log).

## Unreleased: response controls, finally steps, retries and JOLT functions

These additions let a partner API keep its own response format end to end, which is what the MIBL generateQuote route needs to replace the MiblWebService endpoint. **Every new key is optional. A route that does not use them behaves exactly as before**: same envelope, same status codes, same error body.

### New route keys

| Key | Where | What it does |
| --- | --- | --- |
| `responseEnvelope` | route | `standard` (default): `{uuid, status_code, error, data}`. `none`: the response JOLT output is the body, as it is |
| `responseHttpStatus` | route | HTTP status sent for every response of the route, success or error (for example `201`). The real outcome is still in `X-Engine-Status` |
| `errorResponseJoltSpec` | route | When a step fails, the body is this JOLT's output, built from the ctx plus `error` |
| `errorResponseJoltSpecRules` | route | `[{condition, joltSpec}]`; the first true condition picks the error JOLT. `errorResponseJoltSpec` is the fallback |
| `finallySteps` | route | Steps that run after success or failure, before the response is written |
| `retry` | call step | `{maxAttempts, when, onError, delayMs}` |
| `record` | call step | `true` keeps the request body, attempts and times under `ctx.calls.<stepId>` |

**What an error JOLT and an error rule see.** The whole ctx (`input`, `rawInput`, every step's result) plus:

```json
"error": { "code": "REQUIRED_FIELD", "message": "A is required; B is required",
           "messages": ["A is required", "B is required"], "step": "validateMandatory",
           "httpStatus": 400, "traceId": "..." }
```

- `step` is the id of the step that failed, the innermost one when steps are nested.
- `messages` holds every message of a failed validation step, in rule order. For any other failure it holds the single message.
- If the error JOLT itself fails, the standard error envelope is sent.

**Finally steps:**
- They see `ctx.response`, the body about to be sent, and on failure `ctx.error`.
- They run once, after the response body is built.
- A failure inside a finally step is logged and does not change the response.
- Typical use: saving the request and response to partner tables.

**Retry:**
- `when` is SpEL on the parsed response, written like `errorCheck.condition`, for example `"['status']['message'] == 'UNABLE TO PROCESS REQUEST'"`.
- `onError: true` also calls again after a transport failure, a timeout or an HTTP error status.
- Every attempt gets its own step-call audit row.
- `errorCheck` runs once, on the last attempt's response.

### New JOLT functions (in `modify-overwrite-beta`, `modify-default-beta`, `modify-define-beta`)

| Function | Result |
| --- | --- |
| `=dateFormat(@(1,d),'MM/dd/yyyy','dd/MM/yyyy')` | Reformatted date; field left unset when blank or not a date |
| `=now('dd/MM/yyyy')` | Current date/time in the pattern |
| `=round(@(1,x))` | `Math.round`, a whole number |
| `=decimal(@(1,x),'#.##')` | `DecimalFormat` result as a number |
| `=scale(@(1,x),5)` | Decimal with that many places |
| `=multiply(@(1,a),@(1,b))` | Product |
| `=nonZero(@(1,x),9.0,0.0)` | Second argument when x is a non-zero number, else the third |
| `=firstNonZero(@(1,a),@(1,b),0.0)` | First non-zero number, else the last argument |
| `=lookup(@(1,x),'20','0','25','20','NA')` | Value map; an odd last argument is the default |
| `=orElse(@(1,x),'600001')` | x when not blank, else the fallback |

JOLT's own functions (`concat`, `join`, `toInteger`, ...) work as before. Functions cannot be nested inside one another: use two modify operations.

### New validator: `ruleValidator`

A business rule written in the route file. The request is rejected when `failWhen` is true:

```json
{ "beanRef": "ruleValidator", "fields": ["input"],
  "params": { "failWhen": "is('Vehicle.VehicleType','PCV') and num('Vehicle.SeatingCapacity') > 6" },
  "errorCode": "RULE", "errorMessage": "Quote couldn't be given for PCV with more than 6 seats" }
```

- **Helpers:**
  - `is(path, value)` and `in(path, v1, v2, ...)` compare ignoring case.
  - `blank(path)` and `missing(path)` test for absent values.
  - `num(path)` reads a number, or null when the value is blank or not a number.
  - `s(path)` reads text; `v(path)` reads the raw value.
- **Paths** are read from `ctx.input`; `IDV.0.VehicleIDV` picks a list item.
- **Restrictions:** `T(...)` type references are refused. Write `is`, not `eq`: `eq` is a SpEL operator.

### Changed
- `ValidationException` keeps each message (`messages()`), in addition to the joined text it already had.
- `RoutesBuilder` carries every route key when it resolves `${...}` placeholders. Before, it rebuilt the route with the SOAP-era fields only.
- Each call attempt is audited separately (one row per attempt, as before when there was one attempt).

### Upgrade notes for PIE
- `new TransactionConfig(...)` with 10 or 12 arguments and `new OrchestrationStep(...)` with 19 arguments still compile.
- `responseEnvelope: none` and error response JOLTs are refused on SOAP routes at startup.

## Unreleased: SOAP channel

RouteForge can now expose **SOAP 1.1 APIs** next to its JSON APIs. A SOAP API is a route file like any other, with `"channel": "soap"` and a `soap` block; route files that share a path form one SOAP service. The work landed in four parts:

| Part | What it adds |
| --- | --- |
| 1. Inbound codec | Request parsing and response writing moved out of the engine behind `InboundCodec`; JSON behaviour unchanged |
| 2. XML core | Hardened XML reader and a SOAP 1.1 response and fault writer |
| 3. SOAP channel | `channel` and `soap` on route files, dispatch by body element, `?wsdl` |
| 4. Audit and metrics | Credentials masked in XML audit payloads; SOAP fault counter |

**Behaviour change for existing JSON routes: none.** Bima Sugam and every other JSON route keep the same request handling, response envelope, status codes, encryption and audit (one audit edge case, an XML body sent to a JSON route, is listed under Changed). SOAP is **off by default** (`routeforge.soap.enabled=false`).

### Upgrade notes for PIE

| Check | Action |
| --- | --- |
| Route JSON files | No change. `channel` defaults to `rest` |
| `application.properties` | No change needed. New optional `routeforge.soap.*` properties (below) |
| Component scan | New beans in `com.rsa.routeforge.inbound` (`JsonCodec`, `InboundCodecRegistry`) and `com.rsa.routeforge.soap` (`SoapCodec`). Scanning `com.rsa.routeforge` covers them. If PIE lists RouteForge packages one by one, add both, otherwise the engine bean fails to start with a missing `InboundCodecRegistry` |
| `new OrchestrationEngine(...)` in PIE code | Still compiles: the previous 16-argument constructor is kept and uses JSON for every route |
| `new TransactionConfig(...)` in PIE code | Still compiles: the previous 10-argument constructor is kept and builds a REST route |
| Admin reload (`/admin/routes/reload/{id}`) | Unchanged for REST routes; refuses SOAP operations (restart instead) |

### Onboarding a SOAP partner in PIE

1. Add the partner's WSDL under resources, for example `partners/mibl/MiblWebSystem.wsdl`.
2. Add one route file per operation (sample below), all with the same `path`.
3. If the partner sends a user and password in the body, start each operation with a `call` step to your credentials API and an `errorCheck` (see Partner authentication). Partners authenticated by APIM need no such step.
4. Set `routeforge.soap.enabled=true`.
5. Point APIM or the load balancer at `<path>`; partners fetch the WSDL from `<public URL>?wsdl`.

### Added

- **Part 1:** `InboundCodec`, `JsonCodec` (today's JSON behaviour, moved verbatim), `InboundCodecRegistry`, `EngineHeaders`; GitHub Actions build (`mvn verify` on JDK 25).
- **Part 2:** `SafeXmlReader`, `SoapRequest`, `SoapResponseWriter`, `SoapLimits`, `QNames`; config records `SoapRouteConfig`, `SoapResponseConfig`.
- **Part 3:** `SoapCodec`, `SoapService`, `SoapEndpoint`, `SoapExchange`; `channel` and `soap` on `TransactionConfig`; `routeforge.soap.*` properties.
- **Part 4:** XML masking in `AuditPayloadSanitizer`; `engine.soap.faults` counter.
- Error codes: `SOAP_MALFORMED`, `SOAP_VERSION_MISMATCH`, `SOAP_REQUEST_TOO_LARGE`, `SOAP_UNKNOWN_OPERATION`, `SOAP_UNSUPPORTED_MEDIA_TYPE`.

### Changed

- `OrchestrationEngine.execute` resolves a codec per request and delegates parsing and writing to it; a new `@Autowired` constructor takes an `InboundCodecRegistry`.
- `RouteConfigLoader` lets SOAP operations share a path (REST duplicate-path handling is unchanged) and reports SOAP routes as a problem while SOAP is disabled.
- `RouteConfigValidator` checks `channel` and the `soap` block. REST files are checked only for a stray `soap` block.
- `RoutesBuilder` builds one Camel route per SOAP path; REST routes are defined exactly as before.
- `AuditPayloadSanitizer`: an XML payload is now always masked (elements named `password`, plus `engine.audit.mask-fields`). Before, an XML payload was stored as is, or withheld entirely when `mask-fields` was set. JSON payloads are handled exactly as before.

### Unchanged

Step types (`call`, `businessLogic`, `conditional`, `parallel`, `validation`) and their config, the `ctx` map, JSON request handling, the JSON response envelope, `engine.http.*` status rules, payload encryption, OpenAPI validation, existing metrics.

### Known limitations

- SOAP 1.1 only; a SOAP 1.2 envelope gets a `VersionMismatch` fault. No WS-Security, MTOM or attachments (none of the current partners use them).
- Business errors (validation, downstream failures) are returned as SOAP faults for now. Partner-specific error codes inside the return string come with the error map and response builder.
- The data string (`~` for Maruti, `~~` for MIBL) reaches the steps as text in `ctx.input`; decoding it is the data dictionary handler's job.
- A SOAP operation cannot be reloaded on its own through the admin endpoint.

---

## Technical documentation

### Request lifecycle

```mermaid
flowchart TD
    A[HTTP request] --> R{Route type}
    R -->|REST path| J[RoutesBuilder REST route]
    R -->|SOAP path| S[SoapEndpoint]
    S -->|GET ?wsdl| W[WSDL with publicUrl]
    S -->|POST| D[Parse envelope, pick operation by body element]
    J --> B[Engine: trace id, MDC, audit record]
    D --> B
    B --> C[InboundCodecRegistry.resolve]
    C --> P[codec.parseRequest]
    P --> E[OpenAPI check, request JOLT, partner id, uuid]
    E --> F[Steps]
    F --> G[Response JOLT]
    G --> H[codec.writeSuccess]
    P -. error .-> X[codec.writeError]
    E -. error .-> X
    F -. error .-> X
    H --> Z[Audit write, metrics, MDC restore]
    X --> Z
```

The engine owns everything between parsing and writing; a codec only works at the two edges. The raw body is read once by the engine before the codec runs, so a request that fails to parse is still on its audit row.

### The `InboundCodec` contract

| Method | Called | Must |
| --- | --- | --- |
| `supports(cfg)` | Once per request, during codec selection | Decide from the route config alone; a thrown exception counts as "no" |
| `parseRequest(cfg, exchange, rawBody)` | Inside the engine's error boundary | Return the input map (becomes `ctx.rawInput`, then `ctx.input` after request JOLT); throw `OrchestrationException` for a bad request |
| `writeSuccess(exchange, cfg, body, uuid, traceId, audit)` | After the steps and response JOLT | Set the response body and headers; fill the audit record's response body and statuses |
| `writeError(exchange, cfg, error, traceId, failedStep, uuid, audit)` | From the error boundary | Same as `writeSuccess` for a failure; should not throw |

`InboundCodecRegistry` returns the first codec, in `@Order` order, whose `supports` is true (`SoapCodec` is order 100 and claims `channel: soap`), and falls back to the last one (`JsonCodec`). It never throws.

### SOAP route file reference

```json
{
  "routeId": "mibl-proposal",
  "path": "/ws/mibl/MiblWebSystem",
  "partnerCode": "MIBL",
  "channel": "soap",
  "soap": {
    "operation": "web:MIBLProposalInfo",
    "namespaces": { "web": "http://WebService.vam.com/" },
    "fields": {
      "data": "miblProposalData",
      "userName": "soapHeader/userName",
      "password": "soapHeader/password"
    },
    "response": {
      "element": "web:MIBLProposalInfoResponse",
      "returnElement": "return",
      "returnQualified": false,
      "prefixStyle": "defaultNamespace",
      "returnEncoding": "text"
    },
    "wsdl": "classpath:partners/mibl/MiblWebSystem.wsdl",
    "publicUrl": "${pie.public-url}/ws/mibl/MiblWebSystem"
  },
  "steps": [
    {
      "id": "verifyLogin", "type": "call", "method": "POST",
      "uri": "${pie.credentials-api}/verify",
      "responseVariable": "login",
      "errorCheck": { "condition": "['valid'] == false", "codeField": "code", "messageField": "message",
                      "defaultCode": "INVALID_CREDENTIALS", "httpStatus": 401 }
    },
    { "id": "decode", "type": "businessLogic", "beanRef": "..." }
  ]
}
```

| Field | Meaning | Default |
| --- | --- | --- |
| `channel` | `rest` or `soap` | `rest` |
| `soap.operation` | Qualified name of the body element that selects this operation | Required |
| `soap.namespaces` | Prefix to URI. Prefixes are config-only; partners may use any prefixes on the wire | None |
| `soap.lenientNamespaces` | Match fields (and, as a fallback, the operation) by local name only | `false` |
| `soap.fields` | Name in `ctx.input` to a path under the operation element. Steps are separated by `/`; an unprefixed step means "no namespace". One match gives its value, several give a list, none gives `null`. An element with children gives a map | At least one |
| `soap.response.element` | Qualified name of the response wrapper | Required |
| `soap.response.returnElement` | Local name of the single child carrying the value | Required |
| `soap.response.returnQualified` | Return element in the wrapper's namespace (Maruti) or none (MIBL, written with `xmlns=""`) | `true` |
| `soap.response.prefixStyle` | `defaultNamespace` (Axis style) or `prefixed` (`ns1:`) | `defaultNamespace` |
| `soap.response.returnEncoding` | `text` (escaped) or `cdata` (Maruti) | `text` |
| `soap.response.returnType` | `string` or `int`, informational | `string` |
| `soap.wsdl` | Resource served at `<path>?wsdl`. Placeholders allowed | None (then `?wsdl` is 404) |
| `soap.publicUrl` | Written into the served WSDL's `soap:address`. Placeholders allowed | WSDL served unchanged |

Rules checked at startup: SOAP routes are POST only and cannot use `encryptionProfile` or `openApiValidation`; every prefix must be declared; routes on one path must share `partnerCode`, `wsdl` and `publicUrl`, and each operation element may appear once; a REST route and a SOAP service cannot share a path.

### Properties

| Property | Default | Meaning |
| --- | --- | --- |
| `routeforge.soap.enabled` | `false` | SOAP route files are loaded only when true |
| `routeforge.soap.max-body-bytes` | `1048576` | Largest request accepted, in UTF-8 bytes |
| `routeforge.soap.max-depth` | `32` | Deepest element nesting, counting the Envelope as 1 |
| `routeforge.soap.max-elements` | `10000` | Most elements in one request |

### SOAP request handling

1. `SoapEndpoint` answers `GET <path>?wsdl` itself. Anything else has its `CamelHttp*` headers removed and is dispatched.
2. Dispatch checks: `POST` only; `Content-Type` containing `xml` (`text/xml` or `application/soap+xml`) when present; then parses.
3. Parsing (`SafeXmlReader`): DTDs off and any `DOCTYPE` rejected (blocks XXE and entity expansion), external entities off, size, depth and element limits. The envelope must be SOAP 1.1 with exactly one element in `Body`. The SOAP `Header` is ignored.
4. The body element's namespace and name select the operation (exact match, then lenient operations by local name).
5. A request no operation can take still runs through the engine under the service's own config (route id `soap:<path>`), so it is answered with a fault and audited.
6. `SoapCodec` reads `soap.fields` into `ctx.input`. It does not authenticate; that is a step of the route when the partner needs it.

### SOAP responses

- **Success:** HTTP 200, `Content-Type: text/xml; charset=utf-8`, the configured wrapper. The return value is `soapReturn` from the response body: the context, or the output of the route's response JOLT. A plain string or number body is used as is. Without `soapReturn` the return element is empty; the context itself is never sent to a SOAP partner.
- **Failure:** HTTP 500 (SOAP 1.1) with a fault. `X-Engine-Status` carries the logical status.

| Engine error | Fault code | Fault string |
| --- | --- | --- |
| `SOAP_VERSION_MISMATCH` | `VersionMismatch` | Only SOAP 1.1 is supported. |
| Any status below 500 (malformed XML, unknown operation, a failed login check, validation) | `Client` | The error's client-safe message, or the `errorCheck` message of the failing step |
| 500 and above (configuration, downstream, unexpected) | `Server` | The error's client-safe message, for example "An unexpected error occurred." |

The fault `detail` carries only the error code and trace id: no host name, stack trace or request content.

Sample success responses, exactly as written:

```xml
<!-- MIBL: unqualified return -->
<MIBLProposalInfoResponse xmlns="http://WebService.vam.com/"><return xmlns="">...</return></MIBLProposalInfoResponse>

<!-- Maruti: qualified return in CDATA -->
<MarutiProposalInfoNewResponse xmlns="http://proposal.maruti.royalsundaram.com"><MarutiProposalInfoNewReturn><![CDATA[...]]></MarutiProposalInfoNewReturn></MarutiProposalInfoNewResponse>
```

### Partner authentication

The engine does not check partner credentials. Partners behind APIM are authenticated there. For a partner that sends a user and password in the body, the route checks them like any other business rule: a `call` step to the credentials API, first in the route, with an `errorCheck`.

```json
{
  "id": "verifyLogin",
  "type": "call",
  "method": "POST",
  "uri": "${pie.credentials-api}/verify",
  "responseVariable": "login",
  "errorCheck": {
    "condition": "['valid'] == false",
    "codeField": "code",
    "messageField": "message",
    "defaultCode": "INVALID_CREDENTIALS",
    "httpStatus": 401
  }
}
```

- The step sends `ctx.input` (or the output of its `requestJoltSpec`) to the credentials API. Use a `requestJoltSpec` to send only `userName` and `password`.
- When the condition is true, the route stops and the partner gets a `Client` fault with the configured code and the API's message. Steps after it do not run.
- The password stays in `ctx.input` for the rest of the route. Set `engine.audit.mask-fields=password` so it is masked in the step-call audit of the JSON sent downstream; XML request audit masks it regardless. Payload logging (`engine.logging.payloads`) should stay off in production.

### Audit, logging and metrics

- The raw XML request and response are stored on the existing audit rows. Elements named `password` (any prefix, any case) and any `engine.audit.mask-fields` are masked as `***`, even in malformed XML.
- `SoapCodec` logs the operation and the number of fields, never their values.
- `engine.soap.faults` counts faults by `route`, `fault` (`Client`, `Server`, `VersionMismatch`) and `code`. Existing route and step metrics apply to SOAP routes as well.

### `JsonCodec` reference

This is the behaviour pinned by `JsonInboundBehaviourTest`, unchanged from before this release.

**Request**

- An empty or blank body is allowed; input then comes from headers only.
- A non-empty body must be a JSON object. Malformed JSON or a non-object gives `INVALID_REQUEST` with the message `"INVALID  REQUEST"` (two spaces), logical status 400.
- With an `encryptionProfile`, the body must be `{"encrypted_data": ..., "key_id": ...}`. A missing field, failed decryption or decrypted text that is not a JSON object gives `INVALID_REQUEST` / `"INVALID ENCRYPTED REQUEST"`, logical status 400.
- Request headers are merged into the input, except `Accept`, `Accept-Encoding`, `Accept-Language`, `Connection`, `Content-Type`, `Content-Length`, `Host`, `User-Agent`, `Postman-Token`, `Cache-Control`, `X-Correlation-Id`, `Authorization`, `breadcrumbId` and the `CamelHttp*` names listed in the code. A body field wins over a header with the same name.

**Response**

- Success envelope, in this field order: `uuid`, `status_code` (`"200"`), `error` (`code` and `message` both `""`), `data`.
- Error envelope: `uuid`, `status_code`, `error` (`code`, `message`, `traceId`, `step`, `details`), `data` (`null`).
- `uuid` is the audit id; `null` when the request fails before the uuid is resolved.
- Without a `responseJoltSpec`, `data` is the whole context.
- With an `encryptionProfile`, the whole envelope is encrypted as `{"encrypted_data": ..., "key_id": ...}`; the audit keeps the plaintext.

| `engine.http.propagate-status` | Route matches `engine.http.always-200-routes` (default `bimasugam-*`) | Wire status |
| --- | --- | --- |
| `false` (default) | Any | 200 |
| `true` | Yes | 200 |
| `true` | No | Logical status |

### Tests

| Test | What it covers |
| --- | --- |
| `JsonInboundBehaviourTest` | JSON behaviour before and after the refactor: body and header merge, envelopes, status rules, encryption, audit. Committed and green before part 1, unchanged since |
| `InboundCodecRegistryTest`, `InboundCodecRoutingTest` | Codec selection; a non-JSON codec end to end; other routes stay JSON |
| `SoapRequestTest` | Maruti and MIBL envelopes, namespaces strict and lenient, wire prefixes, repeated elements, nil, envelope rules, XXE, entity expansion, DOCTYPE, size, depth and element limits |
| `SoapResponseWriterTest` | Exact Maruti and MIBL response bytes, `ns1` style, escaping, CDATA splitting, faults |
| `SoapCodecEngineTest` | Through the engine: success for both partners with the login checked by a `call` step to a stand-in credentials API, a rejected login as a `Client` fault with later steps skipped, a partner with no login step, malformed XML, no context leak |
| `SoapEndpointTest` | Dispatch by body element across two operations, unknown operation, content types, GET without `?wsdl`, WSDL serving and address rewrite, 404 |
| `SoapRouteConfigTest` | Parsing old and new route files, validation errors, loading and grouping by path, REST duplicate paths still rejected, SOAP disabled |
| `AuditPayloadSanitizerXmlTest` | Password masking with and without prefixes, configured fields, malformed XML, CDATA; JSON behaviour unchanged |

Test envelopes have the same shape as the Maruti MI1.0 and MIBL UAT samples but synthetic data. Run with `mvn verify` (JDK 25).
