# qits-stt

Speech-to-text for qits: a browser-recorded WAV goes in, a transcript comes out. Transcription runs
server-side with NVIDIA Parakeet (ONNX, CPU) via [onnx-asr](https://pypi.org/project/onnx-asr/).

    mvn verify        # a clone of this repo alone builds and tests green — no monorepo, no python

## Why this is its own service

Because it is genuinely **host-side and not workspace-scoped**, which is the one thing nothing else
in the qits split is:

- `SpeechWorker` keeps a **resident host python process** alive (`<home>/venv/bin/python
  transcribe_worker.py`) with the model loaded in memory. Loading Parakeet costs seconds, so a
  python run per request would make live-ish transcription impossible; instead one worker stays up
  and requests stream over its pipes — one WAV path in, one JSON line out.
- `TranscriptionService` **bootstraps that venv on the host**, lazily and once: `python3 -m venv`
  followed by `pip install --quiet onnx-asr[cpu,hub]`, then a ~700 MB model pull from the Hugging
  Face hub on first use.

None of that belongs inside a per-workspace container, and none of it belongs in a module that has
to start fast. It wants one long-lived process with one warm model, which is exactly a service.

## Layout

| Module | What |
|---|---|
| `domain/` | `eu.wohlben.qits.stt.{control,error}` — the venv bootstrap, the resident worker, the process plumbing, and `speech/transcribe_worker.py` as a classpath resource. No web, no JAX-RS. |
| `service/` | `eu.wohlben.qits.stt.api` — `POST /stt/api/transcriptions` and the exception mapper over it. |

`domain/` is a library jar. **`service/` is the application** — it carries
`<packaging>quarkus</packaging>` and produces a process, as a JVM fast-jar or as a native binary:

    ./mvnw verify
    java -jar service/target/quarkus-app/quarkus-run.jar   # :8080, route on /stt/api/transcriptions

    ./mvnw package -Dnative
    ./service/target/qits-stt                             # same routes, ~14ms to listening

**Native is the shipping form.** `.sdkmanrc` names a GraalVM (`25.0.2-graalce`) so `sdk env` alone
is enough toolchain — the build wants a `native-image` on `GRAALVM_HOME`, `JAVA_HOME` or `PATH`, and
if it finds none it does not fail, it quietly falls back to pulling a 1.8 GB Mandrel image and
running the compile under docker. That fallback still works and is what CI without a GraalVM gets;
it is just not the intended path, and it is worth recognising by name when a build that normally
takes 40 seconds starts downloading a container image.

It was extracted as a library on the assumption that some consuming Quarkus application would pull
it in and gain the route. No such application was ever written, and under the proxy topology that
replaced it none will be — so the route had no way to be served and the proxy had nothing to route
to.

## What it owns

Nothing persistent. **No tables, no datasource, no Flyway lineage.** A transcription is a pure
request/response: the WAV is staged to `<home>/tmp/<uuid>.wav`, handed to the worker, and deleted in
a `finally` block. Everything durable about it — the venv, the pip install, the model cache — is
disk state under `qits.speech.home`, not database state.

The API is one route:

    POST /stt/api/transcriptions   { "audioBase64": "…" } -> { "text": "…" }

Everything this service serves lives under the `/stt` segment — the edge routes verbatim by
prefix, so the prefix is part of the address here, not something a proxy adds. `/stt/api` is
`quarkus.rest.path`; the framework's own surface (`/stt/q/openapi`, `/stt/q/swagger-ui`) sits under
`quarkus.http.non-application-root-path`. There is no unprefixed form.

Base64 in JSON rather than multipart, deliberately: the clips are small and it keeps the generated
client trivial. Payloads are capped at 30 MB (≈16 minutes of 16 kHz mono 16-bit WAV).

### Behind the private edge

`.config/qits/deployments.yml` declares `exposure: private` (qits-1978). Only `qits-edge-private`
routes `stt.qits.<domain>`, reached through the WireGuard tunnel or the `qits-private` overlay; the
public edge answers 404 for it. The deployer hands the service the private edge's VIP on
`qits-private` as its first resolver, then the host's upstreams (qits-1980), so a call this service
makes to another private app by its public name is answered by the private edge. Its calls to idp
and qits-observability, which stay public, resolve to the public edge as before.

## Configuration

| Property | Default | What |
|---|---|---|
| `qits.speech.home` | `data/speech` | Where the venv, the materialized worker script and the staging dir live. Relative to the process CWD. |
| `qits.speech.python` | `python3` | The interpreter used to *create* the venv. Must have the `venv` module. |
| `qits.speech.warmup-on-start` | `false` | Bootstrap the venv and spawn the worker (= download/load the model) on a virtual thread at startup, so the first real request doesn't pay for it. |

The worker script ships as a classpath resource at `/speech/transcribe_worker.py` and is
re-materialized to `<home>/transcribe_worker.py` on **every** bootstrap check, so script changes
deploy with the jar. The resource path kept its `speech/` prefix through the extraction — it is a
classpath location, not a package, and `WORKER_RESOURCE` in `TranscriptionService` names it
absolutely.

## Operating it

The first request (or the first warmup) is slow and network-bound: venv creation, `pip install`, and
a ~700 MB model download. `START_TIMEOUT` is 10 minutes for exactly that reason; steady-state
transcription is `TRANSCRIBE_TIMEOUT` = 2 minutes.

Requests are serialized — the worker is single-threaded. A dead or wedged worker is killed and
respawned once per request before the call gives up with a 500.

Clips up to 25 s go through `recognize()` directly; longer ones are segmented with a silero VAD
model (loaded alongside Parakeet at worker startup), because plain `recognize()` tops out around
30 s.

The host running this needs `python3` with `venv`, a C toolchain-free wheel path for `onnx-asr`, and
outbound access to PyPI and the Hugging Face hub. A deployment that cannot reach either must
pre-seed `qits.speech.home` with a built venv and a warm HF cache.

## Direct ingress (qits-3260)

`stt.qits.<domain>` is served by the private edge today. With `qits-ingress-core` the service takes
its callers itself, so the edge can leave. Two switches, one release each:

| `deployments.yml` | What happens |
| --- | --- |
| no `tls` key | Plain HTTP on 8080 behind the edge, no gate. |
| `tls: wildcard` (now) | The deployer hands over the platform certificate. At run time the library turns on TLS on 443 (`certificate_reload: restart`), the gate on 8080 and 443, the session gate on its paths, CORS, 421 for a TLS request to another name, and a 5 s shutdown delay. The edge still owns the name and proxies to 8080 with a bearer, which the gate accepts. |
| `tls: wildcard` and `ingress: direct` | The cutover: qits-dns points the name at the service. Nothing changes inside it. |

**The gate** accepts a `qits-platform` JWT, a `qits_tok_` (as a bearer or a Basic password,
introspected at idp with this service's own idp client), `Basic oauth2:<JWT>` and a Basic client id
and secret. The route always sees `Authorization: Bearer <JWT>`, so `@RolesAllowed` judges as
before. Without a credential only `/stt/q/health/*` answers; anything else is 401. If idp cannot be
reached, the answer is 503.

**No anonymous path; session paths for swagger-ui.** `/stt/q/swagger-ui` and `/stt/q/openapi` open
with the `qits-session` cookie alone, as the edge let them. The API needs a bearer.

**What the native image resolves.** A native image reads `application.properties` at ordinal 0;
the JVM build at 250. A line there for one of the library's keys could hold in every test and not
ship. `NativeConfigResolutionTest` resolves the configuration the way the native image does and
fails on such a line.

**Callers, proven on 8080 and 443** (`ingress/IngressCallersTest`). No deployed component calls stt
today; qits-projects-frontend's dictation is not deployed. The tests prove what any caller would
send: a page under the domain with a person's JWT (preflight and request, with CORS), a
`qits_tok_` introspected at idp, a `qits:system` bearer (passes the gate, 403 from the route), a
4 MB body through the gate, a signed-in browser on swagger-ui, and the deployer's anonymous probe.

The gate's idp calls are in `pacts/qits-stt-service_qits-idp-service.json` (`IdpPactTest`), made by
the library's own `IdpCalls` in `IngressIdpPactTest`.

**Revert:** delete `tls: wildcard`, or set `QITS_INGRESS_TLS_ENABLED=false` with `qits deployments
settings set` and deploy again.

## What is deliberately *not* here

- **The recorder.** The browser side (WAV segmentation at pauses, the live transcript UI) is
  `service/src/main/webui/` in the monorepo and stays there until the frontend is redone as
  per-service Lit components.
- **Any workspace or repository awareness.** This context never sees a workspace id. It transcribes
  bytes.
- **A `main` class or an auth variant.** Quarkus supplies the entrypoint, and authentication is
  the platform's one shape: the caller's qits-idp bearer, checked by the `quarkus-oidc` tenant
  (qits-1370; see AGENTS.md, "Authentication"). The repo has been a deployable since image publishing shipped; what
  it publishes is a released version — `.config/qits/ci-event-release.yml` pushes
  `qits/qits-stt:<version>` and qits-cd deploys that coordinate. The per-push `:<sha>` image
  retired with per-push CI on 2026-09-04.

Integrated by the release flow (AC live proof, maven reactor, 2026-07-31T21:33:42Z).
Released by the /release door (AJ live proof, 2026-08-01). The event AJ saw was named
`SoftwareRelease` and is now `SCMRelease`: it says source control has the version, and nothing
about an image. `.config/qits/ci-event-release.yml` reacts to it, builds the tagged commit and
pushes `qits/qits-stt:<version>`; qits-ci turns that green run into `SoftwareRelease`, which is the
event that means the image exists.

AT: released through the mirror substrate on 2026-08-01.

Released through the new release-request flow on 2026-09-04, verifying the deploy path end to end.
