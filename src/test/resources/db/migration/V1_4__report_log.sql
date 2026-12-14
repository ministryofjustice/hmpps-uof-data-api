-- Mirrors report_log as created by the use-of-force knex migrations (20210508000000_form_db.js, 20251027000000_form_db.js).
CREATE TABLE report_log (
    id serial PRIMARY KEY,
    timestamp timestamp with time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    username character varying(50) NOT NULL,
    report_id bigint NOT NULL,
    action character varying(50) NOT NULL,
    details jsonb
);

CREATE INDEX report_log_report_id_index ON report_log (report_id);
