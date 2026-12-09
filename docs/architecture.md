# Architecture

The Conexus gateway receives instances from Conexus and hands them to FINT Flyt through
[flyt-gateway-starter](https://github.com/FINTLabs/fint-flyt-gateway-starter), which does the processing; see its
[architecture](https://github.com/FINTLabs/fint-flyt-gateway-starter/blob/main/docs/architecture.md). Blue is the
gateway, turquoise is other systems.

## C4 level 1: System context

```mermaid
C4Context
    title Conexus gateway

    System_Ext(source, "Conexus", "Sends instances.")
    System_Ext(nam, "NAM", "OAuth2 tokens.")
    System(gateway, "fint-flyt-conexus-gateway", "Maps Conexus instances to Flyt.")
    System_Ext(kafka, "Kafka", "Instance and error events.")
    System_Ext(flyt, "FLYT services", "intgr-conf, file-service, history-service.")

    Rel(source, nam, "Fetches token")
    Rel(source, gateway, "HTTP")
    Rel(gateway, nam, "Validates, fetches token")
    Rel(gateway, kafka, "Publishes")
    Rel(gateway, flyt, "HTTP")

    UpdateRelStyle(source, nam, $textColor="#3B82F6", $lineColor="#3B82F6", $offsetX="-35", $offsetY="-30")
    UpdateRelStyle(source, gateway, $textColor="#3B82F6", $lineColor="#3B82F6", $offsetX="10")
    UpdateRelStyle(gateway, nam, $textColor="#3B82F6", $lineColor="#3B82F6", $offsetX="20")
    UpdateRelStyle(gateway, kafka, $textColor="#3B82F6", $lineColor="#3B82F6", $offsetX="-35", $offsetY="-30")
    UpdateRelStyle(gateway, flyt, $textColor="#3B82F6", $lineColor="#3B82F6", $offsetX="10")
    UpdateElementStyle(gateway, $bgColor="#93C5FD", $fontColor="#1F2937", $borderColor="#3B82F6")
    UpdateElementStyle(source, $bgColor="#A5F3FC", $fontColor="#1F2937", $borderColor="#06B6D4")
    UpdateElementStyle(nam, $bgColor="#A5F3FC", $fontColor="#1F2937", $borderColor="#06B6D4")
    UpdateElementStyle(kafka, $bgColor="#A5F3FC", $fontColor="#1F2937", $borderColor="#06B6D4")
    UpdateElementStyle(flyt, $bgColor="#A5F3FC", $fontColor="#1F2937", $borderColor="#06B6D4")
    UpdateLayoutConfig($c4ShapeInRow="2", $c4BoundaryInRow="1")
```

- **Security:** flyt-security-starter only lets Conexus's NAM client reach `/api/conexus/**` (`novari.flyt.security.external`,
  source application `CONEXUS`). The client ID comes from the secret `fint-flyt-conexus-oauth2-client`, which
  authorization-service owns. Internal calls use NAM client credentials.

## C4 level 3: Components

```mermaid
C4Component
    title Components of the Conexus gateway

    Component_Ext(source, "Conexus", "HTTP client", "Instances and status.")
    Component(controller, "ConexusInstanceController", "Spring MVC", "Instances, checked against the latest metadata, and status.")
    Component(metadata, "ConexusMetadataController", "Spring MVC", "Metadata versions, validated and mapped.")
    Component_Ext(processors, "InstanceProcessor", "flyt-gateway-starter", "Created in ConexusInstanceProcessorConfiguration. Validates, checks, publishes.")
    Component_Ext(services, "Kafka and services", "flyt-gateway-starter", "Events, files, history.")
    Component(mappers, "ConexusInstanceMapper", "Kotlin", "Conexus model to InstanceObject.")

    Rel(source, controller, "Posts")
    Rel(controller, processors, "Delegates")
    Rel(processors, mappers, "Maps")
    Rel(source, metadata, "Posts metadata")
    Rel(metadata, services, "Registers")
    Rel(processors, services, "Publishes")

    UpdateRelStyle(source, controller, $textColor="#3B82F6", $lineColor="#3B82F6", $offsetX="-35", $offsetY="-30")
    UpdateRelStyle(controller, processors, $textColor="#3B82F6", $lineColor="#3B82F6", $offsetX="10")
    UpdateRelStyle(processors, mappers, $textColor="#3B82F6", $lineColor="#3B82F6", $offsetX="20")
    UpdateRelStyle(source, metadata, $textColor="#3B82F6", $lineColor="#3B82F6", $offsetX="-35", $offsetY="-30")
    UpdateRelStyle(metadata, services, $textColor="#3B82F6", $lineColor="#3B82F6", $offsetX="10")
    UpdateRelStyle(processors, services, $textColor="#3B82F6", $lineColor="#3B82F6", $offsetX="20")
    UpdateElementStyle(controller, $bgColor="#93C5FD", $fontColor="#1F2937", $borderColor="#3B82F6")
    UpdateElementStyle(mappers, $bgColor="#93C5FD", $fontColor="#1F2937", $borderColor="#3B82F6")
    UpdateElementStyle(metadata, $bgColor="#93C5FD", $fontColor="#1F2937", $borderColor="#3B82F6")
    UpdateElementStyle(source, $bgColor="#A5F3FC", $fontColor="#1F2937", $borderColor="#06B6D4")
    UpdateElementStyle(processors, $bgColor="#A5F3FC", $fontColor="#1F2937", $borderColor="#06B6D4")
    UpdateElementStyle(services, $bgColor="#A5F3FC", $fontColor="#1F2937", $borderColor="#06B6D4")
    UpdateLayoutConfig($c4ShapeInRow="2", $c4BoundaryInRow="1")
```

- **ConexusInstanceController:** `POST /api/conexus/instances` takes `felter` and optional `hoveddokument` and `vedlegg`.
  `ConexusInstanceReader` streams the JSON and stages each base64 document on disk (200 MiB per file, 500 MiB per
  request). `ConexusInstanceMetadataValidator` reads the latest metadata version from intgr-conf-service through the
  starter's `intgrConfRestClient` and checks the version, field IDs and types before the files are uploaded.
  `GET /api/conexus/instances/{sourceApplicationInstanceId}/status` reads the case number from history-service through
  the starter's `HistoryClient`, always for source application `CONEXUS`.
- **ConexusInstanceProcessorConfiguration:** creates the `MultipartInstanceProcessor` with `dokumenttype` as integration
  ID and `sourceApplicationInstanceId` as instance ID, and a file client that streams to file-service. The starter's
  `fileRestClient` uses an interceptor for the token, which makes Spring buffer the whole body.
- **ConexusInstanceMapper:** maps the fields to the keys of the latest metadata and stores the main document through the
  `persistFile` callback.
- **ConexusMetadataController:** `POST /api/conexus/metadata` validates a metadata version with
  `ConexusMetadataValidator`, maps it with `ConexusMetadataMapper` and registers it directly in intgr-conf-service
  (`409` if the version exists).
- **Swagger UI:** `/api/conexus/swagger-ui`, public through the exact routes in `novari.flyt.security.public-paths`.
