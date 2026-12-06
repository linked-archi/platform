# Platform deployment proposal

V1 targets **internal Compose, DigitalOcean and AWS** using the same application images and data contracts. This is a deployment design, not a deployed platform. Existing local Compose runs the narrower prototype; complete profiles are implementation work under [milestone 8](plan.md#8-deployment-qualification-and-v1-pilot).

## Deployment profiles

| Profile | Initial topology | Persistence and secrets | Authentication |
| --- | --- | --- | --- |
| Internal | One host, Compose: ingress, portal/API, worker, MCP, PostgreSQL, private RDF4J | Separate durable SQL/RDF/artifact volumes; protected secret files or configured secret provider | One bootstrapped tenant; loopback-only anonymous development mode; OIDC or scoped service credentials for network use |
| DigitalOcean | Droplet running the same Compose services | Persistent disk/Volume, private Spaces artifacts/backups, deployment-managed secrets | OIDC; public HTTPS or controlled internal ingress |
| AWS | EC2 running the same Compose services | Dedicated EBS data volumes, private S3 artifacts/backups, workload identity and protected secret injection | OIDC; public HTTPS or internal ingress according to the target network |

These single-host profiles are the initial reproducible baseline, not high-availability architectures. Tenant repositories are provisioned separately; one RDF4J process owns each NativeStore directory. Repository/service authorization must be verified on each profile.

EBS provides persistent block storage for EC2; configure lifecycle/backup behavior explicitly and never run multiple NativeStore writers against the same files. [AWS EBS documentation](https://docs.aws.amazon.com/ebs/latest/userguide/ebs-volumes.html) Spaces exposes an S3-compatible object-storage API; qualify exact upload/download/checksum operations on both providers rather than assuming every S3 feature is identical. [DigitalOcean Spaces documentation](https://docs.digitalocean.com/products/spaces/)

A larger deployment can move PostgreSQL to a managed service and stateless API/MCP/workers to independently scaled compute. The existing MCP Fargate template is a starting point for that tier, not the full AWS platform deployment. Keep NativeStore on a separately qualified persistent host until another RDF deployment/backend is proven; its data cannot live on an ephemeral container filesystem.

Implement provider infrastructure and host bootstrap under a shared release process, with variables for networking, storage, identity, domains and secret references. No application fork per provider is required. Catalog packages remain portable and require explicit local binding to endpoints and credentials.

## Deployment acceptance

Each profile must demonstrate installation from pinned artifacts, authenticated tenant/workspace isolation, one model and one RDF import, catalog execution, MCP querying, restart, coordinated backup/restore and rollback. Test private endpoint reachability from the actual worker/query network. The full V1 acceptance matrix remains mandatory on staging, with smoke/restore evidence for each supported provider.

Cloud accounts, region, DNS, identity registration, budget and recovery objectives are inputs before provisioning. This plan does not choose a paid instance or create resources. Existing MCP cloud assets have a separate [verification record](../../../ai-enablement/linked-archi-mcp/docs/verification.md); their syntax/demo checks do not establish a cloud deployment.

## DigitalOcean pilot topology

Use one DigitalOcean Droplet for the first pilot, with Docker Compose managing the application services. RDF4J Server with NativeStore is the selected RDF backend. The server/client baseline is RDF4J 6.1.0 on Java 25. The [local runtime](local-development.md) pins the server WAR checksum and base-image digests and provides a Compose storage experiment. Production service authentication, application images and infrastructure automation still need implementation. An instance size or account has not been selected.

| Component | Placement | Persistent data |
| --- | --- | --- |
| Reverse proxy + TLS | Droplet, public HTTP/HTTPS | TLS state and routing configuration |
| Web/API + built portal | Private Compose service | None in container writable layer |
| Acquisition/execution worker | Private Compose service | Temporary workspace with a disk quota |
| MCP service | Private Compose service behind HTTPS ingress | Registry-backed configuration; expiring verification cache |
| RDF4J Server | Private Compose service; sole owner of NativeStore | Complete repository data and configuration directory |
| PostgreSQL | Private Compose service initially | Tenancy, sessions, memberships, sources, catalogs, runs, jobs and graph manifests |
| Artifact store | Protected persistent directory initially; Spaces adapter planned | Originals, canonical RDF, catalog payloads, results/reports and semantic bundles |
| Off-instance backups | Private Spaces or another verified backup destination | Coordinated data/metadata backups and retained manifests |
| Identity provider | Selected OIDC service | Credentials, MFA and identity lifecycle |

```mermaid
flowchart TB
    Browser --> HTTPS
    subgraph Droplet[DigitalOcean Droplet]
        HTTPS[Reverse proxy] --> API[Web and API]
        API --> RDF[(Private RDF4J Server / NativeStore)]
        API --> SQL[(PostgreSQL)]
        SQL <--> Worker[Acquisition and execution worker]
        HTTPS --> MCP[MCP service]
        MCP --> API
        Worker --> RDF
        API --> Files[(Persistent artifacts)]
        Worker --> Files
    end
    API <--> OIDC[Identity provider]
    Droplet --> Backup[Private off-instance backup]
```

Only the reverse proxy publishes application ports. PostgreSQL and RDF4J have no public host-port mappings. Restrict administrative SSH at the cloud firewall and host firewall. Access RDF4J Workbench, if installed, through a controlled administrative tunnel. Package servlet-container authentication and operation-specific roles with the RDF4J image; anonymous repository access must fail. The API has query access, the worker has model-data transaction access, and maintenance has repository-administration access. These service credentials are separate from the application's sessions and workspace authorization. Test query POST requests separately from writes and transaction endpoints; see the [access contract](rdf4j.md#queries-and-service-access).

## Storage and lifecycle

Use explicit persistent mounts for PostgreSQL, RDF4J and artifacts, with service-specific ownership. For example, the instance can organise deployment-owned storage under `/srv/linked-archi/` with separate `postgres`, `rdf4j`, `artifacts` and `worker-tmp` directories. These are proposed paths. Set RDF4J's `org.eclipse.rdf4j.appdata.basedir` to the mounted application directory and preserve all of it, including repository configuration, indexes and recovery files. Only the RDF4J service mounts this directory; API and worker connect through `HTTPRepository`. A detachable DigitalOcean Volume is an option; compare its measured I/O with the selected Droplet disk.

Container replacement must preserve these mounts. On host boot, required data mounts must be present before services start: fail if a volume is absent instead of silently creating an empty database on the root disk. Use service health checks and a boot supervisor for the Compose deployment. Do not mount the host Docker socket into the API or conversion worker.

Create the persistent repository from the [NativeStore configuration](../config/rdf4j-repository.ttl), which enables force sync and selects WAL `COMMIT` syncing explicitly. These settings have a write-performance cost and are not a substitute for testing clean shutdown, process interruption and host restart. Measure commit latency and recovery against the pinned release. Do not substitute a MemoryStore fixture result for NativeStore durability evidence. RDF4J's [server guide](https://rdf4j.org/documentation/tools/server-workbench/#application-directory-configuration) describes the application-data location; its [NativeStore API](https://rdf4j.org/javadoc/latest/org/eclipse/rdf4j/sail/nativerdf/NativeStore.html) describes force sync.

## Repository maintenance and upgrades

Normal imports use RDF4J repository transactions. There is no separate base-index/update-delta cutover procedure. Monitor repository growth, transaction duration and scoped query performance. Index configuration changes and RDF4J upgrades are controlled maintenance, with a verified backup and rollback path.

For the single-instance pilot:

1. Acquire a maintenance lock and pause imports, graph deletion, repository administration and publication. Keep uploads queued; drain in-flight transactions/publications and retain worker heartbeats.
2. Record a common application checkpoint and confirm sufficient space for a cold backup and isolated restore target.
3. Stop RDF4J cleanly after draining readers/writers, then back up the complete application-data directory and configuration with the corresponding PostgreSQL and artifact checkpoint. Expect a read outage and expose retryable readiness failures.
4. Rehearse the new server version or index configuration on an isolated restored copy. Check release-specific storage/API migration requirements and run fixture plus published-version queries.
5. Apply the tested change with a single repository owner. Verify graph contents, service access policies, commit/reopen behavior and authorized application queries before releasing the lock.
6. Retain the previous image/configuration and coordinated backup for the agreed retention period.

After writes resume, restoring the old repository alone would lose new work and may disagree with PostgreSQL manifests. Recovery must restore or reconcile the full checkpoint and subsequent canonical artifacts. Never run two RDF4J processes against the same NativeStore files, and never assume that an older server can open files touched by an upgrade.

The selected [6.1.0 release notes](https://rdf4j.org/release-notes/6.1.0/) include an API migration. Record exact platform-client, server, converter and semantic-bundle versions independently.

## Sizing and budget

A **4 vCPU / 8 GiB RAM** Droplet remains a provisional starting point for a small pilot benchmark, not a purchase decision or capacity promise. RDF4J query/transaction memory, Java conversion/SHACL, PostgreSQL and the API compete for the same resources. Re-measure this proposal for RDF4J. Start with one conversion job at a time and schedule repository maintenance separately.

Measure steady-state memory, query latency during import, validation peaks, commit latency, repository size, backup/restore duration and temporary-disk peaks. Set container limits with room for the OS and filesystem cache. Reserve disk for originals, canonical versions, repository files, recovery logs and restore staging. Choose a larger instance or separate RDF4J/worker hosts when measurements require it.

Before creating paid resources, record current pricing for the chosen Droplet, any Volume, backup destination/retention, outbound transfer, registry and OIDC provider. Compare a single-instance pilot with a separate staging instance and a more resilient production topology. No monthly quote is asserted here; account, region, workload and budget remain open.

## Inputs required for deployment

| Input | Use |
| --- | --- |
| DigitalOcean account/project and authorized deployment access | Create resources in the intended account |
| New or existing instance, region and budget | Choose compatible capacity and disk |
| Domain and DNS ownership | Publish HTTPS and configure OIDC callbacks |
| OIDC issuer/client registration and audience rule | Enable intended users to sign in |
| Source repository and registry | Produce and retrieve immutable images |
| Retention and recovery expectations | Configure backups, deletion and operational ownership |

The workspace has earlier nginx/deployment files. Confirm their current host, ownership and spare capacity before reusing an instance; these files do not establish a safe target for an unattended deployment.

Supply secrets through protected deployment configuration or a secret manager. Keep RDF4J service credentials in API/worker/maintenance configuration according to their roles, separate from browser sessions. Package persistent servlet security constraints rather than manually editing a running deployment's descriptor. Do not put secrets in Git, plans, command-line examples or URLs. Infrastructure state also needs protected storage if it contains sensitive provider values.

## Reproducible release

1. Complete the RDF4J NativeStore and HTTP protocol gates with the identified 6.1.0 server/client build and image digest.
2. Build the converter with Java 25 from a pinned revision and build/hash the semantic bundle.
3. Build API/worker/MCP images and pin RDF4J/PostgreSQL/proxy images plus converter, catalog and semantic bundles. Run authentication, authorization and real RDF import/query tests in CI.
4. Produce a Compose deployment, infrastructure definitions and a host bootstrap that checks mounts, starts services, configures firewall/TLS and installs backup/maintenance jobs. Parameterise resource IDs and domains.
5. Provision or inventory the chosen instance; configure protected secrets and persistent storage.
6. Provision tenant NativeStore repositories through controlled administration using the checked-in configuration. Load pinned ontology graphs transactionally and retain their manifests. Provision scoped service roles and verify anonymous/API-write/cross-tenant rejection.
7. Apply backward-compatible PostgreSQL migrations and deploy the application services.
8. Configure DNS/TLS and exact OIDC callback/logout URLs, then verify the browser journey with synthetic data and two identities.
9. Verify restart, coordinated backup restore and upgrade/rollback before admitting pilot models. Record running image/bundle digests, repository configuration and recovery checkpoint.

Application startup must not recreate, clear or change the type of an existing repository. Repository bootstrap/migration is an explicit administration step. Verify RDF4J port exposure, mounted data-directory ownership and service credential handling as part of deployment checks.

## Operations, backup and rollback

Monitor API latency/errors, queue age, worker resource use, RDF4J query latency/timeouts, transaction failures, repository growth, disk capacity, database connections and backup freshness. Log request/model/version/job IDs and error codes; avoid full SPARQL text containing private data, source documents, credentials or signed URLs.

A single Droplet is a single failure domain. Its availability target must allow maintenance and recovery downtime. Use off-instance backups; a second directory on the same disk is not an independent copy. Managed PostgreSQL, a dedicated RDF4J Droplet and separate workers remain migration options.

Back up PostgreSQL metadata, graph manifests, source/canonical artifacts, catalog definitions and dependencies, retained execution outputs, semantic bundles and the complete RDF4J application-data directory. Use the cold-backup procedure above: quiesce mutations and publication, stop the repository owner cleanly, and record a common checkpoint. Do not treat a live filesystem copy as a proven consistent backup. Verify actual cloud snapshot/volume coverage and retention rather than assuming a Droplet backup includes every attached volume.

Recovery can restore a verified repository backup or reload canonical RDF into a fresh NativeStore using published graph mappings. Reconcile metadata against graph/artifact availability before marking models ready. Restore into an isolated target and test version history, membership isolation and downloads. Reapply deletion tombstones so restoration does not expose deleted models.

API/worker rollback uses previous image digests and compatible migrations. RDF4J upgrades require a storage/client-compatibility check and a retained recoverable backup. Keep canonical RDF artifacts regardless of store format; verify RDF terms on export while preserving the original artifact bytes independently.

## Release evidence

Deployment qualification requires the profile checks above and the [full V1 acceptance journey](plan.md#v1-acceptance-journey): authenticated acquisition/RDF loading, catalogs and executions, UI/MCP agreement, isolation, restart and coordinated restore/rollback. Retain the actual target URLs and image/configuration digests in the environment's deployment record. The local storage experiment is separate evidence; it does not establish these hosted platform journeys.
