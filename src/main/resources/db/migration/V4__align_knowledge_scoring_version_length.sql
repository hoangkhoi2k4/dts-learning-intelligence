-- Match the source scoring identity stored by Practice without truncation.
ALTER TABLE learning_intelligence.knowledge_release
    ALTER COLUMN scoring_version TYPE varchar(128);
