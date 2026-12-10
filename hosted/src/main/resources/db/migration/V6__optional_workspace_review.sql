ALTER TABLE workspaces DROP CONSTRAINT workspaces_review_policy_check;
ALTER TABLE workspaces ADD CONSTRAINT workspaces_review_policy_check
    CHECK (review_policy IN ('four-eyes', 'self-publish', 'optional'));

ALTER TABLE audit_events ADD COLUMN details jsonb NOT NULL DEFAULT '{}'::jsonb;
