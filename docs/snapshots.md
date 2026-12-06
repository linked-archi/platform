# Graph snapshots and import-scoped exploration

Ready imports automatically gain a derived graph snapshot from retained canonical RDF. Existing ready imports are backfilled on startup. Source files, canonical TriG and RDF4J contexts are unchanged. Python/PyOxigraph is packaged inside the app image; host Python setup is only required for standalone projector development.

| GET route | Result |
| --- | --- |
| `/api/imports/{id}/snapshot` | Independent `pending`, `ready` or `failed` snapshot status and artifact links |
| `/api/imports/{id}/graph.json` | Portable graph schema 1, immutable snapshot ID, semantic IRIs, source views and available core-vis occurrences |
| `/api/imports/{id}/details.json` | Matching snapshot ID/counts, descriptions and literal attributes |
| `/api/imports/{id}/search?q=…` | Search across the selected import's semantic elements by label, IRI, source ID or type; at most 25 matches and total match count |
| `/api/imports/{id}/graph?root=…&depth=1` | Existing bounded neighbourhood API, now used by the Vue host; depth 1–3 |

Search accepts at most 256 query characters and cannot select arbitrary graphs or endpoints. The graph pair is published together via an atomic directory rename; reads before publication return 409. The worker has a 120-second timeout, 768 MiB address-space limit, 8 MiB log limit and 64 MiB per output file. Snapshot failure leaves the imported RDF available and records `snapshot.log`; restart retries missing or failed snapshots. Browser polling is bounded, so imports queued behind a large backfill may require a later refresh. These local routes add no hosted tenant authorization.

`make verify-upload` checks automatic artifacts, source coordinates, converter warnings, scoped search and recreation of a removed snapshot after restart in an isolated test volume. It compares the recreated snapshot and canonical RDF with their originals.
