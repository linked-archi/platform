-- Revisions of a metamodel set (PD-16). The version in a set's address is the extension's language version, so
-- an address holds the revisions of one extension, numbered in the order they were published. A set published
-- before this migration is revision 1 of its address. Nothing here is changed after it is written.

ALTER TABLE hosted_asset_bundles ADD COLUMN revision integer;
UPDATE hosted_asset_bundles SET revision = 1;
ALTER TABLE hosted_asset_bundles ALTER COLUMN revision SET NOT NULL;
ALTER TABLE hosted_asset_bundles ADD CONSTRAINT hosted_asset_bundles_revision_check CHECK (revision >= 1);
ALTER TABLE hosted_asset_bundles DROP CONSTRAINT hosted_asset_bundles_namespace_key;
ALTER TABLE hosted_asset_bundles ADD CONSTRAINT hosted_asset_bundles_revision_key UNIQUE (namespace, revision);

-- An address is answered by the latest revision of its set: every revision lists the documents it has.
ALTER TABLE hosted_asset_bundle_documents DROP CONSTRAINT hosted_asset_bundle_documents_url_key;
CREATE INDEX hosted_asset_bundle_documents_by_url ON hosted_asset_bundle_documents (url);

-- The version IRI a document declares under its own address, without its fragment: it names those bytes for good,
-- whichever revision of the set is the latest.
CREATE TABLE hosted_asset_document_versions (
    url text PRIMARY KEY CHECK (url ~ '^https?://[^[:space:]#]+$'),
    sha256 text NOT NULL REFERENCES hosted_asset_documents (sha256),
    -- The revision that published it first.
    bundle_id text NOT NULL REFERENCES hosted_asset_bundles (bundle_id)
);
