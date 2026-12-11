## Purpose

AES-GCM encrypted credential store with REST API and embedded React UI. Manages named credentials (key-value bundles) and credential types. Credentials are encrypted at rest with a master key. Accessed by workers on demand via `CredentialFetcherService` (`continuum-worker-springboot-starter`), called from within a node's `execute()`.

## Ownership

Core platform team. Container image: `projectcontinuum/continuum-credentials-server`. Runs on port 8080 (mapped to 38083 in docker-compose).

## Local Contracts

- Credentials are scoped to `ownerId` (from `x-continuum-user-id` header). Workers fetch by name within the owner's scope.
- Encryption: AES-GCM via `AesGcmEncryptionService`. Master key from `CREDENTIALS_ENCRYPTION_MASTER_KEY` env var — **required, no default**. Key is base64-encoded.
- Storage backend: `CREDENTIALS_STORAGE_BACKEND` (default `postgres`). Data is encrypted before writing to `credentials` table.
- Credential types define the schema (set of field keys) for credentials of that type. Built-in types are seeded at startup by `BuiltInCredentialTypeInitializer`.
- API: `GET/POST/PUT/DELETE /api/v1/credentials/{name}` and `GET/POST/DELETE /api/v1/credential-types`.
- Frontend: React + Vite built by `frontendBuild` Gradle task into `frontend/dist`, then copied into Spring Boot static resources. `processResources` depends on `copyFrontend`.
- `UiFallbackController` serves `index.html` for non-API routes (SPA fallback).
- Errors: `GlobalExceptionHandler` (a `ResponseEntityExceptionHandler`, deliberately not scoped by `basePackages` so unknown paths, 405, 406 and 415 are covered too; `exception.ProblemDetailContractTest` pins it) returns `ProblemDetail` (`application/problem+json`) for every error, with the message in `detail` **and** in the deprecated `error` property (the embedded UI and the workbench's credential picker read `.error`). Bean-validation failures also list `fieldErrors`. Status codes: not found 404, already exists / concurrent change 409, validation 400, encryption and anything unexpected 500 with a generic detail.
- NUL characters: `controller.NulCharacterRequestBodyAdvice` scans every JSON `@RequestBody` with `util.JsonNulCharacterScanner` before it is bound and throws `NulCharacterInBodyException`; `GlobalExceptionHandler` answers 400 "Invalid request body" with `pointer` (a JSON pointer, never the value, which may be a secret). PostgreSQL `jsonb`/`varchar` cannot store `\u0000`, and a NUL inside a credential value would otherwise be stored encrypted. Any new JSON body is covered automatically. The body is read in its declared charset exactly as the converter binds it (`util.JsonBodyCharsets`; a non-Unicode charset such as `ISO-8859-1` is decoded first); an undecodable body (`UndecodableRequestBodyException`) or an unknown charset name on a JSON media type (Spring's 415, turned into a 400 in `handleHttpMediaTypeNotSupported`; a non-JSON type with a bad charset keeps its 415) is the same 400 "Invalid request body" without `pointer` and without body content. The scanner, `JsonBodyCharsets` and the advice are copies of the api-server's; keep both in step until they move into `continuum-commons`. H2 accepts NUL, so the database effect is only visible in `NulCharacterRequestBodyPostgresTest` (Testcontainers).
- `config.ProblemDetailInstanceConfig` fills `ProblemDetail.instance` with the request path (Spring Framework 7.1 no longer does); the documented examples rely on it.
- Every credential read (list, by type, by name) writes `lastAccessedAt`; reads are not side-effect free.
- OpenAPI: follow `docs/api/CONVENTIONS.md` and `docs/api/ENDPOINT_INVENTORY.md`, and keep both in sync with every API change, in the same change (root `AGENTS.md`, "Rule for AI agents", steps 1 and 2). springdoc comes from `libs.springdoc.openapi.starter.webmvc.ui`, with `com.fasterxml.jackson.module:jackson-module-kotlin` at runtime so non-null Kotlin fields are `required`.
  - Settings in `application.yml`: `CONTINUUM_API_DOCS_ENABLED` (default `true`, Helm `false`), `CONTINUUM_API_DOCS_SERVER_URL`, `server.request.header.forwarded.strategy: framework` with `use-prefix: true` (Boot 4.2 renamed the old `server.forward-headers-strategy`; the prefix is honoured only with `use-prefix`).
  - `config.OpenApiConfig` owns the metadata, the single `public` group (no internal endpoints), the `continuumUserId` security scheme, the `ProblemDetail` schema and the shared 400/406/500 responses. The schema and the per-operation error-response builder live in its collaborator `config.ProblemDetailResponses`.
  - Tags: "Credentials" (user-scoped), "Credential types" (not user-scoped). Request examples live in `controller.CredentialApiExamples`. `UiFallbackController` is `@Hidden`.

## Work Guidance

- README: every change here updates the repository root `README.md` (module table, Quick Start, the OpenAPI table) in the same change (root `AGENTS.md`, "User Preferences").
- Any change to an endpoint, a request/response model or a status code follows the root `AGENTS.md` rule "Rule for AI agents: every API change updates the OpenAPI spec": inventory, annotations, regenerated `docs/api/continuum-credentials-server.openapi.yaml`, Redocly lint and release notes, in the same change.
- Frontend build is triggered automatically by `./gradlew :continuum-credentials-server:build`. To build only the frontend: `./gradlew :continuum-credentials-server:frontendBuild`.
- `CREDENTIALS_ENCRYPTION_MASTER_KEY` must be set before starting the server. In local dev, docker-compose provides a test key (`dGVzdC1tYXN0ZXIta2V5LWZvci1sb2NhbC1kZXY=`).
- Tests use H2 in-memory database. No encryption key is needed for tests — check the test `application.yml`. `controller.NulCharacterRequestBodyPostgresTest` runs the whole service against PostgreSQL 16 (Testcontainers, `postgres:16-alpine`) and is skipped without Docker; on Colima set `DOCKER_HOST=unix://$HOME/.colima/default/docker.sock TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock TESTCONTAINERS_RYUK_DISABLED=true`.

## Verification

```bash
./gradlew :continuum-credentials-server:test
# after an intended API change: regenerate docs/api/continuum-credentials-server.openapi.yaml, review, commit
./gradlew :continuum-credentials-server:generateOpenApiSpec
```

- `openapi.OpenApiSpecTest` boots the full context on H2 (`H2JdbcConfig`, the main `application.yml` imported because the test one shadows it); `exception.ProblemDetailContractTest` pins the error contract.
