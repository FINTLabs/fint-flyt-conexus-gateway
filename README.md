# FINT Flyt Conexus Gateway

Gateway for archiving student documents from Conexus Engage and Elevate through FINT Flyt. See [FFS-2426](https://novari-iks.atlassian.net/browse/FFS-2426) for the integration scope. C4 diagrams are in
[docs/architecture.md](docs/architecture.md).

## Build

Install JDK 25 and use the included Gradle Wrapper. Dependency resolution needs access to Gradle Plugin Portal, Maven Central and the FINTLabs Maven repository. Docker is needed to build the container image.

```bash
./gradlew check bootJar
docker build -t fint-flyt-conexus-gateway:local .
```

`check` includes ktlint. The application JAR is written to `build/libs`.

## Run locally

Docker Compose provides Kafka and Postgres. Add the `tools` profile to include Kafdrop at `http://localhost:19000`.

```bash
docker compose up -d
./gradlew bootRun --args='--spring.profiles.active=local-staging'
```

The local gateway uses port 8111. The `local-staging` profile defines the addresses for other Flyt services. For authenticated API calls, use a token from Conexus' NAM client and set `fint.flyt.conexus.sso.client-id` to its client ID. The gateway calls FLYT services with `fint-flyt-authorization-oauth2-client` and file-service with `fint-flyt-file-oauth2-client`. Instance submission and metadata registration require the integration configuration service on port 8095. To submit an instance, configure an active integration for its `dokumenttype` and run the file service on port 8091 and Kafka on port 9092. Case status lookup uses the history service on port 8083.

## Conexus API

The JSON endpoints only accept tokens from Conexus' NAM client (`novari.flyt.security.external`, source application
`CONEXUS`). The client ID is read from `fint.flyt.conexus.sso.client-id`, loaded from the secret
`fint-flyt-conexus-oauth2-client`, which authorization-service owns. Each overlay sets `server.servlet.context-path`
to its prefix, for example `/beta/innlandetfylke-no`, and the paths below are inside it.

- `POST /api/conexus/instances` takes `sourceApplicationInstanceId`, `dokumenttype`, a positive integer `metadataVersion`, and a `felter` object keyed by metadata field ID. Include `hoveddokument` and a `vedlegg` array when sending documents. Both are optional.
- `POST /api/conexus/metadata` takes a `metadata` object with `dokumenttype`, `integrationDisplayName` and a positive integer `version`, plus an `elements` array. Conexus defines each field with a unique `id`, a `displayName`, a `type` (`String` or `File`) and a `required` flag. Metadata can contain zero or more file fields. Submit the full dataset with a new version when adding, removing or changing fields. Keep IDs stable for fields you retain. The gateway registers metadata synchronously through the Flyt integration configuration service.
- `GET /api/conexus/instances/{sourceApplicationInstanceId}/status` returns `200 OK` with `{"archiveCaseId":"2026/456"}` once a case number is available for that Conexus instance. It returns `404 Not Found` while no case number exists, and `502 Bad Gateway` if the history lookup fails.

Swagger UI is at `/api/conexus/swagger-ui`, with the OpenAPI document at `/api/conexus/v3/api-docs` (`.yaml` for YAML). They lie under `/api`, where flyt-security-starter only allows exact public paths, so each file the UI loads is listed in `novari.flyt.security.public-paths`. `SwaggerAccessTest` fails if a springdoc upgrade needs another. Use the configured organisation prefix when calling the gateway externally.

Both POST endpoints return `400` for invalid JSON or invalid request fields. Metadata returns `422` for invalid field definitions and `409` if the version already exists for the integration. A new version returns `202` after Flyt confirms registration. Catalog request failures and unexpected catalog responses return `502`.

Before file upload, the gateway reads the latest registered metadata version for Conexus and the document type through the internal endpoint from [FFS-2445](https://novari-iks.atlassian.net/browse/FFS-2445). It returns `409` for a version mismatch, `422` for missing metadata, unknown field IDs, incorrect field types or an unknown or deactivated integration, and `502` if the catalog lookup fails.

Send field values in `felter` using the IDs and types declared in the latest metadata. The gateway includes `sourceApplicationInstanceId`, `dokumenttype` and the standard main document fields if their IDs are declared in the metadata. The catalog provides field IDs and types for validation. The `required` flag from metadata submissions is currently omitted from the catalog response, so requiredness of dynamic fields is outside this validation.

### Documents and attachments

A document uses `tittel`, `dato`, `filnavn`, `mediatype` and `filBase64`. A `vedlegg` array contains documents with the same structure as `hoveddokument`. The gateway accepts an instance without documents. The downstream archive integration determines which documents it requires.

To send attachments, add a `vedlegg` collection next to `elements` in the metadata payload. Its `id` becomes the Flyt collection key. The example defines a file field that can be reused for every attachment.

```json
{
  "vedlegg": {
    "id": "underlag",
    "displayName": "Underlag",
    "elements": [
      { "id": "tittel", "displayName": "Tittel", "type": "String", "required": false },
      { "id": "fil", "displayName": "Vedlegg", "type": "File", "required": false }
    ]
  }
}
```

Each document can set `feltId` to the corresponding `File` field ID. The main document defaults to `hovedDokumentFil` if that file field exists. Otherwise, a document can omit `feltId` when it has exactly one matching `File` field in its metadata scope. Attachment properties `tittel`, `dato`, `filnavn` and `mediatype` map to fields with those IDs when declared as `String` in the collection.

The gateway stages each file on disk, streams it to the file service and maps its returned file ID. It removes all staged files after request processing. The gateway returns `202 Accepted` after publishing the instance for asynchronous processing and `500` if file upload fails.

The maximum decoded size per file is 200 MiB. The full JSON request, including all base64 strings, is limited to 500 MiB. Either limit can result in `413 Payload Too Large`. Configure the limits with `novari.flyt.conexus.max-file-size` and `novari.flyt.gateway-starter.max-request-size`. The gateway validates base64 encoding. PDF/A conformance is a separate contract decision.

The gateway needs a writable JVM temporary directory. The Flais manifest requests and limits ephemeral storage to 2 GiB per pod. Budget for eight concurrent 200 MiB uploads per pod, with 448 MiB left for logs and other local writes. This is a capacity estimate. Kubernetes can evict the pod if it exceeds its storage budget.

## Repository automation

CI uses the shared FINT Flyt workflow to build the application and container on pull requests and publish the image on pushes to `main`. CodeQL scans Java and Kotlin, and Dependabot updates Gradle, Docker and GitHub Actions dependencies.

The Gradle build uses dependency locking. When changing dependencies manually, update `gradle.lockfile` with:

```bash
./gradlew dependencies --write-locks
```
