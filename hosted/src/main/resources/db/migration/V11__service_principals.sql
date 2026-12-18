-- Service principals (TEN-03, TEN-04, PD-23): a program's identity in one workspace, with keys the workspace's
-- administrators issue. A service principal is a principal of its own issuer, which no OIDC issuer can have, so its
-- membership and grants are the rows a member's are, and every check of them applies to it as it is.
CREATE TABLE service_principals (
    tenant_id text NOT NULL,
    id uuid NOT NULL,
    -- The workspace that owns it. Not part of the key, so that a principal of a whole tenant can come later.
    workspace_id text NOT NULL,
    name text NOT NULL CHECK (char_length(name) BETWEEN 1 AND 120 AND name = btrim(name)),
    issuer text NOT NULL CHECK (issuer = 'urn:linked-archi:service-principal'),
    subject text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by_issuer text NOT NULL,
    created_by_subject text NOT NULL,
    -- A removed principal keeps its record, so that the audit trail still names it.
    removed_at timestamptz,
    removed_by_issuer text,
    removed_by_subject text,
    PRIMARY KEY (tenant_id, id),
    UNIQUE (issuer, subject),
    CHECK (subject = CAST(id AS text)),
    FOREIGN KEY (tenant_id, workspace_id) REFERENCES workspaces (tenant_id, id),
    FOREIGN KEY (issuer, subject) REFERENCES principals (issuer, subject),
    FOREIGN KEY (created_by_issuer, created_by_subject) REFERENCES principals (issuer, subject),
    FOREIGN KEY (removed_by_issuer, removed_by_subject) REFERENCES principals (issuer, subject),
    CHECK ((removed_at IS NULL) = (removed_by_issuer IS NULL) AND (removed_by_issuer IS NULL) = (removed_by_subject IS NULL))
);

-- One name once among a workspace's current service principals, whatever its case.
CREATE UNIQUE INDEX service_principals_by_name
    ON service_principals (tenant_id, workspace_id, lower(name)) WHERE removed_at IS NULL;

-- A key is shown once, in the response that issues it. The platform keeps its SHA-256, and its last four characters
-- to tell keys apart in a list.
CREATE TABLE service_keys (
    tenant_id text NOT NULL,
    principal_id uuid NOT NULL,
    id uuid NOT NULL,
    token_sha256 text NOT NULL UNIQUE CHECK (token_sha256 ~ '^[0-9a-f]{64}$'),
    hint text NOT NULL CHECK (hint ~ '^[A-Za-z0-9_-]{4}$'),
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by_issuer text NOT NULL,
    created_by_subject text NOT NULL,
    expires_at timestamptz NOT NULL,
    -- To the minute: a request records it at most once a minute.
    last_used_at timestamptz,
    revoked_at timestamptz,
    revoked_by_issuer text,
    revoked_by_subject text,
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, principal_id) REFERENCES service_principals (tenant_id, id),
    FOREIGN KEY (created_by_issuer, created_by_subject) REFERENCES principals (issuer, subject),
    FOREIGN KEY (revoked_by_issuer, revoked_by_subject) REFERENCES principals (issuer, subject),
    CHECK (expires_at > created_at),
    CHECK ((revoked_at IS NULL) = (revoked_by_issuer IS NULL) AND (revoked_by_issuer IS NULL) = (revoked_by_subject IS NULL))
);

CREATE INDEX service_keys_by_principal ON service_keys (tenant_id, principal_id, created_at);

-- A service principal is a member of its own workspace only, while it is not removed, and a viewer, an analyst or an
-- editor there: it reads and proposes, and people review, publish and administer. The service checks the same; this
-- keeps any other writer of memberships to it.
CREATE FUNCTION check_service_principal_membership() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.issuer = 'urn:linked-archi:service-principal' AND (NEW.role NOT IN ('viewer', 'analyst', 'editor') OR NOT EXISTS (
        SELECT 1 FROM service_principals s
         WHERE s.issuer = NEW.issuer AND s.subject = NEW.subject AND s.tenant_id = NEW.tenant_id
           AND s.workspace_id = NEW.workspace_id AND s.removed_at IS NULL)) THEN
        RAISE EXCEPTION 'A service principal is a viewer, an analyst or an editor of its own workspace.'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER check_service_principal_membership BEFORE INSERT OR UPDATE ON workspace_memberships
    FOR EACH ROW EXECUTE FUNCTION check_service_principal_membership();
