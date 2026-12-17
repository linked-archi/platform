ALTER TABLE hosted_model_bindings
    ADD COLUMN source_branch_id text,
    ADD CHECK (source_branch_id ~ '^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$');
