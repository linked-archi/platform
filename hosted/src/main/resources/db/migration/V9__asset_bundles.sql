-- Metamodel sets an administrator published for a workspace (PD-16): the sealed bundles a model version can pin
-- beside the bundled assets. The database is their record. The directory the model codec reads is a copy of it.
-- Nothing here is changed after it is written.

-- The bytes of each document, once, by their SHA-256.
CREATE TABLE hosted_asset_documents (
    sha256 text PRIMARY KEY CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    content bytea NOT NULL CHECK (octet_length(content) BETWEEN 1 AND 4194304)
);

CREATE TABLE hosted_asset_bundles (
    -- The SHA-256 of the set's entries: the same set is the same bundle.
    bundle_id text PRIMARY KEY CHECK (bundle_id ~ '^[0-9a-f]{64}$'),
    tenant_id text NOT NULL,
    workspace_id text NOT NULL,
    -- The pin a model version carries for this bundle, as the model codec computed it.
    sha256 text NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    -- The address every document of the set is under. One set for an address.
    namespace text NOT NULL UNIQUE CHECK (namespace ~ '^https?://[^[:space:]]+/$'),
    -- The index as the model codec reads it, byte for byte: the pin covers these bytes.
    index_bytes bytea NOT NULL CHECK (octet_length(index_bytes) BETWEEN 1 AND 1048576),
    -- The metamodels the kernel loaded from the set: IRI, name and language version.
    metamodels jsonb NOT NULL CHECK (jsonb_typeof(metamodels) = 'array'),
    publisher_issuer text NOT NULL,
    publisher_subject text NOT NULL,
    published_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES workspaces (tenant_id, id),
    FOREIGN KEY (publisher_issuer, publisher_subject) REFERENCES principals (issuer, subject)
);

CREATE INDEX hosted_asset_bundles_by_workspace
    ON hosted_asset_bundles (tenant_id, workspace_id, published_at, bundle_id);

CREATE TABLE hosted_asset_bundle_documents (
    bundle_id text NOT NULL REFERENCES hosted_asset_bundles (bundle_id),
    -- Where the document is answered: its IRI without a fragment. One document for an address.
    url text NOT NULL UNIQUE,
    iri text NOT NULL,
    -- Its place in the directory the model codec reads, as the index gives it.
    path text NOT NULL,
    sha256 text NOT NULL REFERENCES hosted_asset_documents (sha256),
    PRIMARY KEY (bundle_id, url),
    UNIQUE (bundle_id, path)
);
