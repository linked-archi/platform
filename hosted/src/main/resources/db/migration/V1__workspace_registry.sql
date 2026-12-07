CREATE TABLE tenants (
    id text PRIMARY KEY,
    name text NOT NULL CHECK (btrim(name) <> '')
);

CREATE TABLE workspaces (
    tenant_id text NOT NULL REFERENCES tenants (id),
    id text NOT NULL,
    name text NOT NULL CHECK (btrim(name) <> '' AND char_length(name) <= 120),
    review_policy text NOT NULL DEFAULT 'four-eyes'
        CHECK (review_policy IN ('four-eyes', 'self-publish')),
    PRIMARY KEY (tenant_id, id)
);

CREATE TABLE principals (
    issuer text NOT NULL,
    subject text NOT NULL,
    PRIMARY KEY (issuer, subject)
);

CREATE TABLE workspace_memberships (
    tenant_id text NOT NULL,
    workspace_id text NOT NULL,
    issuer text NOT NULL,
    subject text NOT NULL,
    role text NOT NULL CHECK (role IN ('viewer', 'analyst', 'editor', 'curator', 'administrator')),
    PRIMARY KEY (tenant_id, workspace_id, issuer, subject),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES workspaces (tenant_id, id),
    FOREIGN KEY (issuer, subject) REFERENCES principals (issuer, subject)
);

CREATE INDEX workspace_memberships_by_principal
    ON workspace_memberships (tenant_id, issuer, subject);

CREATE TABLE audit_events (
    id bigint GENERATED ALWAYS AS IDENTITY,
    tenant_id text NOT NULL,
    workspace_id text NOT NULL,
    actor_issuer text NOT NULL,
    actor_subject text NOT NULL,
    action text NOT NULL,
    outcome text NOT NULL,
    occurred_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES workspaces (tenant_id, id),
    FOREIGN KEY (actor_issuer, actor_subject) REFERENCES principals (issuer, subject)
);
