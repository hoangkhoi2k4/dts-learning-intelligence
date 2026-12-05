-- Baseline V1: restored legacy DTS Learning Intelligence schema.
-- Source: local PostgreSQL 15.20 schema-only export from reviewed VPS DDL.
-- RAG definitions retained for clean installation; no data migration.

CREATE TABLE public.adaptive_session_snapshot (
    id uuid NOT NULL,
    bank_version character varying(64) NOT NULL,
    completed_at timestamp(6) with time zone,
    created_at timestamp(6) with time zone NOT NULL,
    idempotency_key character varying(128) NOT NULL,
    license_class character varying(16) NOT NULL,
    practice_session_id uuid NOT NULL,
    question_snapshot jsonb NOT NULL,
    status character varying(20) NOT NULL,
    study_plan_id uuid NOT NULL,
    user_id uuid NOT NULL
);

CREATE TABLE public.learner_skill_profile (
    id uuid NOT NULL,
    algorithm_version character varying(32) NOT NULL,
    bank_version character varying(64) NOT NULL,
    confidence_score numeric(5,4) NOT NULL,
    consecutive_correct_reviews integer NOT NULL,
    correct_attempts_count integer NOT NULL,
    distinct_questions_count integer NOT NULL,
    distinct_sessions_count integer NOT NULL,
    explanation_reason text,
    last_practiced_at timestamp(6) with time zone,
    license_class character varying(16) NOT NULL,
    mastery_score numeric(5,4) NOT NULL,
    next_review_at timestamp(6) with time zone,
    proficiency_status character varying(32) NOT NULL,
    review_interval_days integer NOT NULL,
    skill_code character varying(64) NOT NULL,
    taxonomy_version character varying(64) NOT NULL,
    total_attempts_count integer NOT NULL,
    updated_at timestamp(6) with time zone NOT NULL,
    user_id uuid NOT NULL
);

CREATE TABLE public.learning_evidence (
    id uuid NOT NULL,
    activity_type character varying(32) NOT NULL,
    attempt_number_for_question integer NOT NULL,
    bank_version character varying(64) NOT NULL,
    content_builder_question_id uuid,
    event_id uuid NOT NULL,
    evidence_identity_status character varying(20) NOT NULL,
    evidence_weight numeric(5,4) NOT NULL,
    license_class character varying(16) NOT NULL,
    occurred_at timestamp(6) with time zone NOT NULL,
    outcome character varying(20) NOT NULL,
    practice_question_id integer,
    recorded_at timestamp(6) with time zone NOT NULL,
    session_id uuid,
    source_outcome_key character varying(255) NOT NULL,
    user_id uuid NOT NULL,
    scenario_id uuid,
    scenario_number integer,
    score integer,
    first_response_ms integer,
    earned_score numeric(5,4)
);

CREATE TABLE public.legal_knowledge_chunk (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    document_title character varying(500) NOT NULL,
    document_number character varying(100),
    chapter character varying(100),
    article character varying(50),
    clause character varying(50),
    point character varying(50),
    content text NOT NULL,
    metadata jsonb,
    embedding text,
    validity_status character varying(50) DEFAULT 'VALID'::character varying,
    created_at timestamp with time zone DEFAULT CURRENT_TIMESTAMP,
    content_tsv tsvector
);

CREATE TABLE public.question_skill_mapping (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    bank_version character varying(64) NOT NULL,
    taxonomy_version character varying(64) NOT NULL,
    content_builder_question_id uuid NOT NULL,
    practice_question_id integer NOT NULL,
    source_question_id integer NOT NULL,
    applicable_licenses jsonb NOT NULL,
    is_critical boolean DEFAULT false NOT NULL,
    primary_skill_code character varying(64) NOT NULL,
    secondary_skill_codes jsonb DEFAULT '[]'::jsonb,
    status character varying(20) DEFAULT 'PUBLISHED'::character varying NOT NULL,
    checksum character varying(64),
    published_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT question_skill_mapping_status_check CHECK (((status)::text = ANY (ARRAY[('DRAFT'::character varying)::text, ('PUBLISHED'::character varying)::text, ('ARCHIVED'::character varying)::text])))
);

CREATE TABLE public.simulation_skill_mapping (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    bank_version character varying(255) NOT NULL,
    taxonomy_version character varying(255) DEFAULT 'tax-v1.0'::character varying NOT NULL,
    scenario_id uuid NOT NULL,
    scenario_number integer NOT NULL,
    chapter_id integer NOT NULL,
    primary_skill_code character varying(255) NOT NULL,
    title character varying(255),
    status character varying(255) DEFAULT 'PUBLISHED'::character varying NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);

CREATE TABLE public.skill_taxonomy (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    taxonomy_version character varying(64) NOT NULL,
    skill_code character varying(64) NOT NULL,
    skill_name character varying(255) NOT NULL,
    chapter_id integer NOT NULL,
    description text,
    status character varying(20) DEFAULT 'PUBLISHED'::character varying NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT skill_taxonomy_chapter_id_check CHECK (((chapter_id >= 1) AND (chapter_id <= 6))),
    CONSTRAINT skill_taxonomy_status_check CHECK (((status)::text = ANY (ARRAY[('DRAFT'::character varying)::text, ('PUBLISHED'::character varying)::text, ('ARCHIVED'::character varying)::text])))
);

CREATE TABLE public.study_plan (
    id uuid NOT NULL,
    algorithm_version character varying(32) NOT NULL,
    bank_version character varying(64) NOT NULL,
    created_at timestamp(6) with time zone NOT NULL,
    estimated_minutes integer NOT NULL,
    focus_skill_codes jsonb NOT NULL,
    license_class character varying(16) NOT NULL,
    recommendation_reason text NOT NULL,
    status character varying(24) NOT NULL,
    target_question_count integer NOT NULL,
    taxonomy_version character varying(64) NOT NULL,
    updated_at timestamp(6) with time zone NOT NULL,
    user_id uuid NOT NULL
);

CREATE TABLE public.user_rag_usage (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    user_id uuid NOT NULL,
    usage_date date NOT NULL,
    query_count integer DEFAULT 0,
    total_tokens_consumed integer DEFAULT 0,
    last_requested_at timestamp with time zone DEFAULT CURRENT_TIMESTAMP
);

ALTER TABLE ONLY public.adaptive_session_snapshot
    ADD CONSTRAINT adaptive_session_snapshot_idempotency_key_key UNIQUE (idempotency_key);

ALTER TABLE ONLY public.adaptive_session_snapshot
    ADD CONSTRAINT adaptive_session_snapshot_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.adaptive_session_snapshot
    ADD CONSTRAINT adaptive_session_snapshot_practice_session_id_key UNIQUE (practice_session_id);

ALTER TABLE ONLY public.adaptive_session_snapshot
    ADD CONSTRAINT adaptive_session_snapshot_study_plan_id_key UNIQUE (study_plan_id);

ALTER TABLE ONLY public.learner_skill_profile
    ADD CONSTRAINT learner_skill_profile_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.learning_evidence
    ADD CONSTRAINT learning_evidence_event_id_key UNIQUE (event_id);

ALTER TABLE ONLY public.learning_evidence
    ADD CONSTRAINT learning_evidence_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.learning_evidence
    ADD CONSTRAINT learning_evidence_source_outcome_key_key UNIQUE (source_outcome_key);

ALTER TABLE ONLY public.legal_knowledge_chunk
    ADD CONSTRAINT legal_knowledge_chunk_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.question_skill_mapping
    ADD CONSTRAINT question_skill_mapping_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.simulation_skill_mapping
    ADD CONSTRAINT simulation_skill_mapping_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.skill_taxonomy
    ADD CONSTRAINT skill_taxonomy_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.study_plan
    ADD CONSTRAINT study_plan_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.user_rag_usage
    ADD CONSTRAINT uk_user_rag_usage UNIQUE (user_id, usage_date);

ALTER TABLE ONLY public.learner_skill_profile
    ADD CONSTRAINT uq_learner_skill_profile UNIQUE (user_id, license_class, bank_version, taxonomy_version, skill_code);

ALTER TABLE ONLY public.question_skill_mapping
    ADD CONSTRAINT uq_mapping_bank_cb_id UNIQUE (bank_version, taxonomy_version, content_builder_question_id);

ALTER TABLE ONLY public.question_skill_mapping
    ADD CONSTRAINT uq_mapping_bank_practice_id UNIQUE (bank_version, taxonomy_version, practice_question_id);

ALTER TABLE ONLY public.simulation_skill_mapping
    ADD CONSTRAINT uq_sim_mapping_scenario UNIQUE (bank_version, taxonomy_version, scenario_number);

ALTER TABLE ONLY public.skill_taxonomy
    ADD CONSTRAINT uq_taxonomy_version_skill UNIQUE (taxonomy_version, skill_code);

ALTER TABLE ONLY public.user_rag_usage
    ADD CONSTRAINT user_rag_usage_pkey PRIMARY KEY (id);

CREATE INDEX idx_evidence_user_question ON public.learning_evidence USING btree (user_id, license_class, bank_version, content_builder_question_id);

CREATE INDEX idx_evidence_user_scope ON public.learning_evidence USING btree (user_id, license_class, bank_version, occurred_at);

CREATE INDEX idx_legal_doc_num ON public.legal_knowledge_chunk USING btree (document_number);

CREATE INDEX idx_legal_knowledge_tsv ON public.legal_knowledge_chunk USING gin (content_tsv);

CREATE INDEX idx_legal_validity ON public.legal_knowledge_chunk USING btree (validity_status);

CREATE INDEX idx_mapping_filter ON public.question_skill_mapping USING btree (bank_version, taxonomy_version, status, primary_skill_code);

CREATE INDEX idx_mapping_licenses ON public.question_skill_mapping USING gin (applicable_licenses);

CREATE INDEX idx_profile_user_due ON public.learner_skill_profile USING btree (user_id, license_class, next_review_at);

CREATE INDEX idx_study_plan_user ON public.study_plan USING btree (user_id, license_class, status, created_at);

CREATE INDEX idx_user_rag_usage_date ON public.user_rag_usage USING btree (user_id, usage_date);

ALTER TABLE ONLY public.question_skill_mapping
    ADD CONSTRAINT fk_mapping_primary_skill FOREIGN KEY (taxonomy_version, primary_skill_code) REFERENCES public.skill_taxonomy(taxonomy_version, skill_code);
