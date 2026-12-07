CREATE TABLE hosted_model_bindings (
    tenant_id text NOT NULL,
    model_id text NOT NULL CHECK (model_id ~ '^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$'),
    workspace_id text NOT NULL,
    model_iri text NOT NULL CHECK (model_iri <> '' AND model_iri = btrim(model_iri)),
    backend text NOT NULL CHECK (backend IN ('git', 'rdf4j')),
    PRIMARY KEY (tenant_id, model_id),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES workspaces (tenant_id, id)
);

CREATE INDEX hosted_model_bindings_by_workspace
    ON hosted_model_bindings (tenant_id, workspace_id, model_id);
