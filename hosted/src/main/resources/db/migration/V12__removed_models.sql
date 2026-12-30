-- A removed model is hidden from everybody and keeps its row (PD-30). Its access and its shared report definitions stay
-- with the row, so an operator can bring the model back as it was, and nobody else can take its identifier.
ALTER TABLE hosted_model_bindings
    ADD COLUMN removed_at timestamptz,
    ADD COLUMN removed_by_issuer text,
    ADD COLUMN removed_by_subject text,
    ADD FOREIGN KEY (removed_by_issuer, removed_by_subject) REFERENCES principals (issuer, subject),
    ADD CHECK ((removed_at IS NULL) = (removed_by_issuer IS NULL) AND (removed_by_issuer IS NULL) = (removed_by_subject IS NULL));
